package com.java.botgetlog.truecorp;

import com.java.shared.HuaweiInterfaceCommands;
import com.java.shared.DeviceEnableSettings;
import com.java.shared.ZteEnableFlow;
import com.java.shared.AppMetadata;
import com.java.shared.DeviceCommandFallback;
import com.jcraft.jsch.ChannelShell;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Logger;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.UIKeyboardInteractive;
import com.jcraft.jsch.UserInfo;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.commons.net.telnet.TelnetClient;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

public class Telnet_Multi {

    private static final String NO_LOGIN_PROMPT_REASON = "No login prompt before credentials";
    private static final Pattern HUAWEI_OPTIONAL_PASSWORD_CHANGE = Pattern.compile(
            "(?im)^\\h*The password needs to be changed\\.\\h+Change now\\?\\h*\\[Y/N\\]\\h*:\\z");

    private enum GatewayProtocol {
        AUTO,
        TELNET,
        SSH
    }

    private static final class GatewayEndpoint {

        final GatewayProtocol protocol;
        final String host;
        final int port;
        final String rawValue;

        GatewayEndpoint(GatewayProtocol protocol, String host, int port, String rawValue) {
            this.protocol = protocol;
            this.host = safeTrim(host);
            this.port = port;
            this.rawValue = safeTrim(rawValue);
        }

        String displayTarget() {
            if (protocol == GatewayProtocol.AUTO) {
                if (port > 0) {
                    return "AUTO " + host + ":" + port + " (SSH -> TELNET)";
                }
                return "AUTO " + host + " (SSH:" + DEFAULT_SSH_PORT + " -> TELNET:" + DEFAULT_TELNET_PORT + ")";
            }
            return protocol.name() + " " + host + ":" + port;
        }
    }

    private static final class SshAuthMode {

        final String label;
        final String preferredAuthentications;

        SshAuthMode(String label, String preferredAuthentications) {
            this.label = safeTrim(label);
            this.preferredAuthentications = safeTrim(preferredAuthentications);
        }
    }

    private static final class SshConnectionHandles {

        final Session session;
        final ChannelShell channel;
        final InputStream inputStream;
        final PrintStream outputStream;

        SshConnectionHandles(Session session, ChannelShell channel, InputStream inputStream, PrintStream outputStream) {
            this.session = session;
            this.channel = channel;
            this.inputStream = inputStream;
            this.outputStream = outputStream;
        }
    }

    private static final class SshPasswordUserInfo implements UserInfo, UIKeyboardInteractive {

        private final String password;

        SshPasswordUserInfo(String password) {
            this.password = password == null ? "" : password;
        }

        @Override
        public String getPassword() {
            return password;
        }

        @Override
        public boolean promptYesNo(String str) {
            return true;
        }

        @Override
        public String getPassphrase() {
            return null;
        }

        @Override
        public boolean promptPassphrase(String message) {
            return false;
        }

        @Override
        public boolean promptPassword(String message) {
            return true;
        }

        @Override
        public void showMessage(String message) {
        }

        @Override
        public String[] promptKeyboardInteractive(String destination, String name,
                String instruction, String[] prompt, boolean[] echo) {
            String[] responses = new String[prompt == null ? 0 : prompt.length];
            for (int i = 0; i < responses.length; i++) {
                responses[i] = password;
            }
            return responses;
        }
    }

    private static final class SshTraceCollector {

        private final List<String> lines = new ArrayList<>();

        void add(String message) {
            String normalized = safeTrim(message);
            if (normalized.isEmpty()) {
                return;
            }

            String lower = normalized.toLowerCase(Locale.ROOT);
            if (!(lower.contains("connecting to")
                    || lower.contains("connection established")
                    || lower.contains("remote version string")
                    || lower.contains("local version string")
                    || lower.contains("authentications that can continue")
                    || lower.contains("next authentication method")
                    || lower.contains("disconnecting from")
                    || lower.contains("service_accept")
                    || lower.contains("userauth")
                    || lower.contains("ssh_msg_disconnect"))) {
                return;
            }

            if (lines.size() >= 8) {
                return;
            }
            lines.add(normalized);
        }

        String summarize() {
            return lines.isEmpty() ? "" : String.join(" || ", lines);
        }
    }

    private static final class ThreadAwareJschLogger implements Logger {

        @Override
        public boolean isEnabled(int level) {
            return true;
        }

        @Override
        public void log(int level, String message) {
            SshTraceCollector collector = SSH_TRACE_COLLECTOR.get();
            if (collector != null) {
                collector.add(message);
            }
        }
    }

    private static final class CommandReadResult {

        final boolean promptDetected;
        final boolean remoteClosed;
        final boolean recovered;
        final boolean timedOut;
        final boolean ioError;
        final String detail;
        final String responseTail;

        private CommandReadResult(boolean promptDetected, boolean remoteClosed, boolean recovered,
                boolean timedOut, boolean ioError, String detail) {
            this(promptDetected, remoteClosed, recovered, timedOut, ioError, detail, "");
        }

        private CommandReadResult(boolean promptDetected, boolean remoteClosed, boolean recovered,
                boolean timedOut, boolean ioError, String detail, String responseTail) {
            this.promptDetected = promptDetected;
            this.remoteClosed = remoteClosed;
            this.recovered = recovered;
            this.timedOut = timedOut;
            this.ioError = ioError;
            this.detail = safeTrim(detail);
            this.responseTail = responseTail;
        }

        static CommandReadResult prompt() {
            return new CommandReadResult(true, false, false, false, false, "");
        }

        static CommandReadResult prompt(String response) {
            return new CommandReadResult(true, false, false, false, false, "", response);
        }

        static CommandReadResult remoteClosed(String detail) {
            return new CommandReadResult(false, true, false, false, false, detail);
        }

        static CommandReadResult remoteClosedRecovered(String detail) {
            return new CommandReadResult(false, true, true, false, false, detail);
        }

        static CommandReadResult timeout(String detail) {
            return new CommandReadResult(false, false, false, true, false, detail);
        }

        static CommandReadResult ioError(String detail) {
            return new CommandReadResult(false, false, false, false, true, detail);
        }
    }

    // Get the current date and time
    LocalDateTime now = LocalDateTime.now();
    boolean failedAfterPassword = false;

    //  Semaphore  Telnet 
    public static final int NORMAL_TELNET_LIMIT = 6;
    private static final int DEFAULT_TELNET_PORT = 23;
    private static final int DEFAULT_SSH_PORT = 22;
    private static final int CONNECT_TIMEOUT_MS = 20000;
    private static final int SOCKET_TIMEOUT_MS = 30000;
    // Slow AAA can reject CLLS well after the ordinary transport read timeout.
    private static final int NODE_AUTH_TIMEOUT_MS = 120000;
    private static final long DEFAULT_COMMAND_MAX_WAIT_MS = 60L * 60L * 1000L;
    private static final long DEFAULT_COMMAND_IDLE_TIMEOUT_MS = 3L * 60L * 1000L;
    private static final long COMMAND_WAIT_LOG_INTERVAL_MS = 30L * 1000L;
    private static final long DEFAULT_COMMAND_PROMPT_SETTLE_MS = 2500L;
    private static final SshAuthMode[] SSH_AUTH_MODES = new SshAuthMode[]{
        new SshAuthMode("password-only", "password"),
        new SshAuthMode("keyboard-interactive", "keyboard-interactive"),
        new SshAuthMode("password-then-keyboard-interactive", "password,keyboard-interactive")
    };
    private static final ThreadLocal<SshTraceCollector> SSH_TRACE_COLLECTOR = new ThreadLocal<>();
    private static volatile int configuredNormalTelnetLimit = NORMAL_TELNET_LIMIT;
    private static volatile int currentTelnetLimit = NORMAL_TELNET_LIMIT;
    public static final AdjustableSemaphore TELNET_LIMIT
            = new AdjustableSemaphore(NORMAL_TELNET_LIMIT);

    static {
        JSch.setLogger(new ThreadAwareJschLogger());
        appendJschConfigValue("server_host_key", "ssh-rsa");
        appendJschConfigValue("PubkeyAcceptedAlgorithms", "ssh-rsa");
    }

    public static int getTurboTelnetLimit() {
        return Math.max(getNormalTelnetLimit(), Runtime.getRuntime().availableProcessors() / 2);
    }

    public static int getNormalTelnetLimit() {
        return configuredNormalTelnetLimit;
    }

    public static int getCurrentTelnetLimit() {
        return currentTelnetLimit;
    }

    public static synchronized void configureNormalTelnetLimit(int normalLimit) {
        int safeLimit = Math.max(1, normalLimit);
        int previousNormal = configuredNormalTelnetLimit;
        configuredNormalTelnetLimit = safeLimit;
        if (currentTelnetLimit == previousNormal) {
            applyTelnetLimit(safeLimit);
        }
    }

    private static void appendJschConfigValue(String key, String value) {
        try {
            String current = JSch.getConfig(key);
            if (current == null || current.trim().isEmpty()) {
                JSch.setConfig(key, value);
                return;
            }

            List<String> parts = Arrays.asList(current.split("\\s*,\\s*"));
            if (parts.contains(value)) {
                return;
            }
            JSch.setConfig(key, current + "," + value);
        } catch (Exception ignore) {
        }
    }

    private static String mergeJschConfigValue(String current, String value) {
        String normalizedValue = safeTrim(value);
        if (normalizedValue.isEmpty()) {
            return safeTrim(current);
        }

        String normalizedCurrent = safeTrim(current);
        if (normalizedCurrent.isEmpty()) {
            return normalizedValue;
        }

        List<String> parts = Arrays.asList(normalizedCurrent.split("\\s*,\\s*"));
        if (parts.contains(normalizedValue)) {
            return normalizedCurrent;
        }
        return normalizedCurrent + "," + normalizedValue;
    }

    public static final class AdjustableSemaphore extends java.util.concurrent.Semaphore {

        private AdjustableSemaphore(int permits) {
            super(permits);
        }

        private void shrinkPermits(int reduction) {
            super.reducePermits(reduction);
        }
    }

    // Format the date and time
    DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss");
    private String formattedDateTime = now.format(formatter);
    DateTimeFormatter formatterLOG = DateTimeFormatter.ofPattern("yyyyMMdd");
    private String formattedDateTimeLOG = now.format(formatterLOG);
    //private String LOG = "";
    private String s = "";
    private TelnetClient telnet = new TelnetClient();
    private Session sshSession;
    private ChannelShell sshChannel;
    private InputStream in;
    private PrintStream out;
    private String prompt = "";
    private String Card = "";
    private String Port_Nokia = "";
    private String Bas_Interface = "";
    private String Loopback = "";
    private String runtimeDeviceName = "";
    private String confirmedZteName = "";
    private boolean ztePrimaryHash;
    private boolean freshZteTranscript;
    private String gatewayServerAddress = "";
    private String gatewayUsername = "";
    private String gatewayPassword = "";
    private String nodeUsername = "";
    private boolean nodeUsesBackupCredentials;
    private int nodeCredentialSlot;
    private boolean nodeLoginCredentialSubmitted;
    private String nodePassword = "";
    private String l2Username = "";
    private String l2Password = "";
    private GatewayEndpoint gatewayEndpoint;
    PathFile FileInput = new PathFile();

    StringBuilder LOG = new StringBuilder();
    private boolean vendorMismatch = false;
    private boolean sessionFailureRecorded = false;
    private String completedExitWarning = "";
    private final String collectionAttemptId = java.util.UUID.randomUUID().toString();
    private boolean unverifiedCollectionResponse = false;
    private String[] expectedCollectionCommands;
    private boolean retryableNetworkFailureRecorded = false;
    private boolean nodeLoginPathFailed;

    boolean nodeLoginPathFailed() { return nodeLoginPathFailed; }

    static boolean isNodeLoginPathFailure(String reason) {
        return reason.equals("[" + NO_LOGIN_PROMPT_REASON + "]")
                || reason.equals("[" + NO_LOGIN_PROMPT_REASON + " - connection timed out]")
                || reason.equals("[Connection failed after login prompt]")
                || reason.equals("[Connection failed after login prompt - no password prompt]")
                || reason.equals("[Connection failed - Timeout Limit]")
                || reason.equals("[Connection failed after password]");
    }

    public boolean hasSessionFailureRecorded() {
        return sessionFailureRecorded;
    }

    public boolean hasRetryableNetworkFailureRecorded() {
        return retryableNetworkFailureRecorded;
    }

    //   log 
    private String preparedLogSessionKey = null;
    private String activeLogSessionPath = null;
    private String activeLogSessionIdentity = null;
    private String activeLogDateTag = null;
    private static final int READ_MATCH_WINDOW_CHARS = 4096;
    private static final int READ_CHECK_INTERVAL_CHARS = 8;
    private static final String[] READ_PAGINATION_MARKERS = new String[]{
        "--more--", "more?", "---- more ----", "--- more ---", "-- more --"
    };
    private static final String[] READ_AUTH_PROMPTS = new String[]{"username:", "login:", "password:"};
    private static final String[] GATEWAY_READY_PATTERNS = new String[]{
        "enter ip address [press q/q to quit]:",
        "enter ip address [press q to quit]:",
        "enter ip address:"
    };
    private static final int LOGIN_PROMPT_DELAY_BASE_MS = 200;
    private static final int LOGIN_PROMPT_DELAY_JITTER_MS = 400;
    private static final int CHECKLOGIN_DELAY_BASE_MS = 200;
    private static final int CHECKLOGIN_DELAY_JITTER_MS = 300;
    private static final int PROMPT_RETRY_DELAY_BASE_MS = 1500;
    private static final int PROMPT_RETRY_DELAY_JITTER_MS = 500;
    private static final int NOKIA_POST_LOGIN_DELAY_BASE_MS = 500;
    private static final int NOKIA_POST_LOGIN_DELAY_JITTER_MS = 500;
    private static final int NOKIA_BETWEEN_COMMAND_DELAY_BASE_MS = 200;
    private static final int NOKIA_BETWEEN_COMMAND_DELAY_JITTER_MS = 100;
    private static final int PROMPT_STABILIZE_DELAY_MS = 150;
    private static final int POST_LOGIN_FINAL_DELAY_MS = 500;
    private static final String[] PRELOGIN_STOP_TOKENS = new String[]{"username:", "user name:", "login:", "password:", "ogin:"};
    private static DeviceEnableSettings enableSettings() {
        String override = System.getProperty("botgetlog.enable.settingsDir", "");
        return new DeviceEnableSettings(override.isEmpty() ? AppMetadata.getLauncherDataDirectory().toPath() : java.nio.file.Paths.get(override));
    }
    private static ZteEnableFlow.State zteEnableState(String response, String expectedNode) {
        return zteEnableState(response, expectedNode, null);
    }
    private static ZteEnableFlow.State zteEnableState(String response, String expectedNode,
            DeviceEnableSettings.Snapshot settings) {
        if (response == null) return ZteEnableFlow.State.FAILED;
        String clean = stripTerminalControlSequences(response);
        String prompt = cleanPromptToken(extractPromptToken(clean));
        boolean interactive = isInteractivePromptToken(prompt);
        String body = interactive ? clean.substring(0, clean.lastIndexOf(prompt)) : clean;
        if (settings != null) body = settings.redact(body);
        String failureText = body + (interactive ? prompt : "");
        if (isTimeoutResponse(failureText) || containsTransportFailureText(failureText)
                || CllsFallback.authenticationBlocked(failureText)) return ZteEnableFlow.State.FAILED;
        if (interactive) {
            // Parenthesized site aliases are part of real ZTE hostnames. Keep
            // their balanced suffix and same-node check, but never accept a
            // configuration-mode prompt as operational privilege.
            if (!prompt.matches("[A-Za-z0-9_][A-Za-z0-9_.-]*(?:\\([A-Za-z0-9_.-]+\\))?[>#]")
                    || prompt.matches("(?i).*\\(config(?:-[A-Za-z0-9_.-]+)?\\)[>#]"))
                return ZteEnableFlow.State.FAILED;
            String actual = extractNodeNameFromPromptToken(prompt);
            if (safeTrim(expectedNode).isEmpty() || !matchesDeviceForLogComparison(expectedNode, actual))
                return ZteEnableFlow.State.FAILED;
            if (prompt.endsWith("#")) {
                if (containsLoginFailureText(body) || body.toLowerCase(Locale.ROOT).matches("(?s).*(?:error|invalid|denied|incorrect|wrong|bad password|failed).*"))
                    return ZteEnableFlow.State.FAILED;
                return ZteEnableFlow.State.PRIVILEGED;
            }
            if (prompt.endsWith(">")) return ZteEnableFlow.State.USER;
        }
        if (clean.trim().toLowerCase(Locale.ROOT).matches("(?s).*(?:password|ssword)\\s*:$")) return ZteEnableFlow.State.PASSWORD;
        return ZteEnableFlow.State.FAILED;
    }
    private static final String[] CHECKLOGIN_BANNER_NOISE_TOKENS = new String[]{
        "authorised users only", "prohibited", "monitored", "stelnet",
        "protocol", "escape character", "press any key", "banner", "device is prohibited"
    };
    private static final String[] CHECKLOGIN_WARNING_BANNER_TOKENS = new String[]{
        "unauthorised", "unauthorized", "warning", "access to this system",
        "access to this", "confidential", "telnet is not a secure"
    };
    private static final String[] CHECKLOGIN_PROMPT_TOKENS = new String[]{"username", "user name", "login", "ogin"};
    private static final String[] CHECKLOGIN_FAIL_TOKENS = new String[]{"unreachable", "connection timed out"};
    private static final long DEFAULT_MONITOR_SAFETY_IDLE_MS = 10L * 60L * 1000L;
    private static final long LOG_SAFE_DELETE_RECENT_THRESHOLD_MS = 10L * 60L * 1000L;
    private static final DateTimeFormatter DELETED_LOG_TIMESTAMP_FORMATTER
            = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmssSSS");
    private static final Pattern DAILY_LOG_FILE_PATTERN
            = Pattern.compile("\\[(\\d+)](.*?)_(.*?)_(.*?)_(\\d{4}-\\d{2}-\\d{2})\\.txt");
    private static final Pattern WRONG_VENDOR_SIGNAL_PATTERN
            = Pattern.compile(".*(%error\\s*[0-9:]*|invalid input detected|bad command|unrecognized command|unknown command|syntax error|command not found|invalid command).*");
    private static final Pattern ANSI_CURSOR_LEFT_PATTERN = Pattern.compile("([0-9]+)?D");
    private static final Pattern READ_PAGINATION_PATTERN
            = Pattern.compile("-+\\s*more(?:\\s*\\([^\\r\\n]{0,80}\\))?\\s*-+|more\\?"
                    + "|-+\\s*\\(more(?:\\s+\\d{1,3}%)?\\)\\s*-+");
    private static final String[] REMOTE_SESSION_CLOSE_MARKERS = new String[]{
        "script done",
        "enter ip address [press q",
        "logout"
    };

    private static GatewayEndpoint parseGatewayEndpoint(String server) {
        String raw = safeTrim(server);
        String hostPort = raw;
        GatewayProtocol protocol = GatewayProtocol.AUTO;
        int port = 0;

        int schemeIndex = raw.indexOf("://");
        if (schemeIndex > 0) {
            String scheme = raw.substring(0, schemeIndex).trim().toLowerCase(Locale.ROOT);
            hostPort = raw.substring(schemeIndex + 3).trim();
            if ("ssh".equals(scheme)) {
                protocol = GatewayProtocol.SSH;
                port = DEFAULT_SSH_PORT;
            } else if ("telnet".equals(scheme)) {
                protocol = GatewayProtocol.TELNET;
                port = DEFAULT_TELNET_PORT;
            }
        }

        String host = hostPort;
        int colonIndex = hostPort.lastIndexOf(':');
        if (colonIndex > 0 && hostPort.indexOf(':') == colonIndex) {
            String maybePort = hostPort.substring(colonIndex + 1).trim();
            if (maybePort.matches("\\d+")) {
                try {
                    port = Integer.parseInt(maybePort);
                    host = hostPort.substring(0, colonIndex).trim();
                } catch (NumberFormatException ignored) {
                }
            }
        }

        return new GatewayEndpoint(protocol, host, port, raw);
    }

    private static List<GatewayEndpoint> buildGatewayCandidates(GatewayEndpoint requestedEndpoint) {
        List<GatewayEndpoint> candidates = new ArrayList<>();
        if (requestedEndpoint == null || requestedEndpoint.host.isEmpty()) {
            return candidates;
        }

        if (requestedEndpoint.protocol != GatewayProtocol.AUTO) {
            candidates.add(requestedEndpoint);
            return candidates;
        }

        if (requestedEndpoint.port > 0) {
            candidates.add(new GatewayEndpoint(GatewayProtocol.SSH, requestedEndpoint.host, requestedEndpoint.port, requestedEndpoint.rawValue));
            candidates.add(new GatewayEndpoint(GatewayProtocol.TELNET, requestedEndpoint.host, requestedEndpoint.port, requestedEndpoint.rawValue));
            return candidates;
        }

        candidates.add(new GatewayEndpoint(GatewayProtocol.SSH, requestedEndpoint.host, DEFAULT_SSH_PORT, requestedEndpoint.rawValue));
        candidates.add(new GatewayEndpoint(GatewayProtocol.TELNET, requestedEndpoint.host, DEFAULT_TELNET_PORT, requestedEndpoint.rawValue));
        return candidates;
    }

    private static String summarizeGatewayAttemptError(Exception e) {
        if (e == null) {
            return "Unknown error";
        }

        List<String> parts = new ArrayList<>();
        Throwable current = e;
        int depth = 0;
        while (current != null && depth < 3) {
            String message = safeTrim(current.getMessage());
            if (message.isEmpty()) {
                message = current.getClass().getSimpleName();
            }
            if (!parts.contains(message)) {
                parts.add(message);
            }
            current = current.getCause();
            depth++;
        }

        if (!parts.isEmpty()) {
            return String.join(" <- ", parts);
        }
        return e.getClass().getSimpleName();
    }

    private static String buildGatewayFailureMessage(GatewayEndpoint requestedEndpoint, List<String> errors) {
        String host = requestedEndpoint == null ? "" : safeTrim(requestedEndpoint.host);
        String details = errors == null || errors.isEmpty() ? "No connection attempts were made." : String.join(" | ", errors);
        if (requestedEndpoint != null && requestedEndpoint.protocol == GatewayProtocol.AUTO) {
            return "Gateway auto-detect failed for " + host + ": " + details;
        }
        String target = requestedEndpoint == null ? host : requestedEndpoint.displayTarget();
        return "Gateway connection failed for " + target + ": " + details;
    }

    private static void beginSshTrace() {
        SSH_TRACE_COLLECTOR.set(new SshTraceCollector());
    }

    private static String endSshTrace() {
        SshTraceCollector collector = SSH_TRACE_COLLECTOR.get();
        SSH_TRACE_COLLECTOR.remove();
        return collector == null ? "" : collector.summarize();
    }

    private static String formatSshAttemptError(SshAuthMode authMode, Exception e, String traceSummary) {
        StringBuilder sb = new StringBuilder();
        String summary = summarizeGatewayAttemptError(e);
        sb.append(authMode.label).append(" -> ").append(summary);
        String lower = summary.toLowerCase(Locale.ROOT);
        if (lower.contains("too many authentication failures")) {
            sb.append(" | hint: server may be cutting the session before password auth completes");
        } else if (lower.contains("auth fail")) {
            sb.append(" | hint: server rejected this auth mode");
        }
        if (traceSummary != null && !traceSummary.isEmpty()) {
            sb.append(" | trace: ").append(traceSummary);
        }
        return sb.toString();
    }

    private static void appendResponseChunk(StringBuilder transcript, String response) {
        if (transcript == null || response == null || response.isEmpty()) {
            return;
        }
        transcript.append(response);
    }

    private static boolean containsGatewayMenuPrompt(String text) {
        if (text == null) {
            return false;
        }
        String low = text.toLowerCase(Locale.ROOT);
        for (String pattern : GATEWAY_READY_PATTERNS) {
            if (low.contains(pattern)) {
                return true;
            }
        }
        return low.contains("ip address [press q");
    }

    private static boolean containsGatewayUsernamePrompt(String text) {
        if (text == null) {
            return false;
        }
        String low = text.toLowerCase(Locale.ROOT);
        if (low.contains("username:") || low.contains("user name:")) {
            return true;
        }
        if (low.contains("last login:")) {
            return false;
        }
        return low.contains("login:") || low.contains("ogin:");
    }

    private static boolean containsGatewayPasswordPrompt(String text) {
        if (text == null) {
            return false;
        }
        String low = text.toLowerCase(Locale.ROOT);
        return low.contains("password:") || low.contains("ssword:");
    }

    private static boolean containsGatewayAuthPromptText(String text) {
        return containsGatewayUsernamePrompt(text) || containsGatewayPasswordPrompt(text);
    }

    private static boolean isGatewayConfirmationRetryableMessage(String message) {
        if (message == null) {
            return false;
        }
        String low = message.trim().toLowerCase(Locale.ROOT);
        if (low.isEmpty()) {
            return false;
        }
        if (low.contains("gateway ssh login failed")
                || low.contains("could not connect to the gateway")
                || low.contains("but user_server is empty")
                || low.contains("but pw_server is empty")) {
            return false;
        }
        return low.contains("gateway login could not be confirmed")
                || low.contains("gateway menu did not appear")
                || low.contains("gateway menu or login prompt did not appear")
                || low.contains("gateway menu state could not be determined")
                || low.contains("gateway menu state could not be confirmed")
                || (low.contains("shell prompt") && low.contains("before gateway menu"))
                || low.contains("unexpected gateway login state after ssh login");
    }

    private static String readSshBootstrapResponse(InputStream input, PrintStream output,
            int timeoutMs, String... patterns) {
        return readLoginResponse(input, output, timeoutMs, false, null, patterns);
    }

    private static String readNodeLoginResponse(InputStream input, PrintStream output,
            int timeoutMs, String... patterns) {
        return readLoginResponse(input, output, timeoutMs, true, null, patterns);
    }

    private static String readLoginResponse(InputStream input, PrintStream output,
            int timeoutMs, boolean nodeAuthentication, Runnable declinePasswordChange, String... patterns) {
        if (input == null) {
            return "[TIMEOUT-READ]";
        }

        StringBuilder sb = new StringBuilder(4096);
        StringBuilder lowerTail = new StringBuilder(256);
        String[] safePatterns = patterns == null ? new String[0] : patterns;
        String[] normalizedPatterns = normalizePatterns(safePatterns);
        long lastData = System.currentTimeMillis();
        long started = lastData;
        boolean rejected = false;
        final int rejectionSettleMs = Math.min(350, Math.max(10, timeoutMs / 4));
        final int pollDelayMs = 10;

        try {
            while (true) {
                if (Thread.currentThread().isInterrupted()) return sb + "[INTERRUPTED][TIMEOUT-READ]";
                long now = System.currentTimeMillis();
                if (nodeAuthentication && now - started > timeoutMs) return sb + "[TIMEOUT-READ]";
                if (input.available() <= 0) {
                    // Read the entire rejection (including lock details or a
                    // following disconnect), even without another login prompt.
                    if (nodeAuthentication && rejected && now - lastData >= rejectionSettleMs)
                        return sb.toString();
                    if (System.currentTimeMillis() - lastData > timeoutMs) {
                        return sb + "[TIMEOUT-READ]";
                    }
                    sleepQuietly(pollDelayMs);
                    continue;
                }

                int c = input.read();
                if (c == -1) {
                    return sb + "[EOF]";
                }

                char ch = (char) c;
                sb.append(ch);
                appendLowerTail(lowerTail, ch, READ_MATCH_WINDOW_CHARS);
                lastData = System.currentTimeMillis();

                if (shouldInspectReadBuffer(ch, sb.length())) {
                    if (nodeAuthentication) {
                        rejected = rejected || CllsFallback.explicitRejection(sb.toString())
                                || CllsFallback.authenticationBlocked(sb.toString())
                                || containsTransportFailureText(sb.toString());
                        if (rejected) {
                            if (sb.length() > 12000) return sb + "[TIMEOUT-READ]";
                            continue;
                        }
                    }
                    if (containsPaginationMarker(lowerTail)) {
                        sendPaginationSpace(output, lowerTail);
                    }

                    if (declinePasswordChange != null && ch == ':'
                            && HUAWEI_OPTIONAL_PASSWORD_CHANGE.matcher(stripTerminalControlSequences(sb.toString())).find()) {
                        declinePasswordChange.run();
                        if (output.checkError()) return sb + "[TIMEOUT-READ]";
                        declinePasswordChange = null;
                        continue;
                    }

                    if (containsGatewayAuthPromptText(sb.toString())) {
                        return sb.toString();
                    }

                    if (matchesAnyPattern(lowerTail, extractPromptToken(lowerTail),
                            safePatterns, normalizedPatterns)) {
                        return sb.toString();
                    }
                }

                if (sb.length() > 12000) {
                    sb.delete(0, sb.length() - 8000);
                }
            }
        } catch (Exception e) {
            return sb + "[TIMEOUT-READ]";
        }
    }

    private static boolean containsPreLoginReadyPrompt(CharSequence text) {
        if (text == null) {
            return false;
        }
        String promptToken = extractPromptToken(text);
        if (promptToken == null || promptToken.isEmpty()) {
            return false;
        }
        if (promptToken.matches("[#>\\]]+")) {
            return false;
        }
        return promptToken != null
                && promptToken.length() > 1
                && hasInteractivePromptToken(text.toString());
    }

    private static SshConnectionHandles openSshGatewayAttempt(GatewayEndpoint endpoint, String userServer,
            String pwServer, SshAuthMode authMode) throws Exception {
        com.truelinkoptical.shared.GatewayConnectionPacer pacer =
                com.truelinkoptical.shared.GatewayConnectionPacer.fromEnvironment(endpoint.host, endpoint.port, userServer);
        pacer.awaitStart();
        try {
            return openPacedSshGatewayAttempt(endpoint, userServer, pwServer, authMode);
        } catch (Exception failure) {
            try { pacer.gatewayFailed(); }
            catch (Exception pacingFailure) { failure.addSuppressed(pacingFailure); }
            throw failure;
        }
    }

    /** Lets adapters avoid applying a second delay around an already paced core. */
    public static boolean managesGatewayPacing() { return true; }

    private static SshConnectionHandles openPacedSshGatewayAttempt(GatewayEndpoint endpoint, String userServer,
            String pwServer, SshAuthMode authMode) throws Exception {
        JSch jsch = new JSch();
        try {
            jsch.removeAllIdentity();
        } catch (JSchException ignore) {
        }

        Session session = jsch.getSession(userServer, endpoint.host, endpoint.port);
        session.setPassword(pwServer);
        session.setUserInfo(new SshPasswordUserInfo(pwServer));

        java.util.Properties config = new java.util.Properties();
        config.put("StrictHostKeyChecking", "no");
        config.put("PreferredAuthentications", authMode.preferredAuthentications);
        config.put("NumberOfPasswordPrompts", "1");
        config.put("server_host_key", mergeJschConfigValue(JSch.getConfig("server_host_key"), "ssh-rsa"));
        config.put("PubkeyAcceptedAlgorithms", mergeJschConfigValue(JSch.getConfig("PubkeyAcceptedAlgorithms"), "ssh-rsa"));
        session.setConfig(config);
        return openSshGatewaySession(session);
    }

    private static SshConnectionHandles openSshGatewaySession(Session session) throws Exception {
        ChannelShell channel = null;
        InputStream inputStream = null;
        OutputStream outputStream = null;
        boolean handedOff = false;
        try {
            session.connect(CONNECT_TIMEOUT_MS);
            channel = (ChannelShell) session.openChannel("shell");
            channel.setPty(true);
            channel.setPtyType("vt100");
            inputStream = channel.getInputStream();
            outputStream = channel.getOutputStream();
            channel.connect(CONNECT_TIMEOUT_MS);

            PrintStream printStream = new PrintStream(outputStream, true);
            SshConnectionHandles handles = new SshConnectionHandles(session, channel, inputStream, printStream);
            handedOff = true;
            return handles;
        } finally {
            if (!handedOff) {
                // The caller cannot reset handles that have not been returned yet.
                // Disconnect before closing streams so an output close cannot flush to a live socket.
                try {
                    if (channel != null) {
                        channel.disconnect();
                    }
                } catch (Exception ignore) {
                }
                try {
                    session.disconnect();
                } catch (Exception ignore) {
                }
                try {
                    if (outputStream != null) {
                        outputStream.close();
                    }
                } catch (Exception ignore) {
                }
                try {
                    if (inputStream != null) {
                        inputStream.close();
                    }
                } catch (Exception ignore) {
                }
            }
        }
    }

    public static String extractGatewayHost(String server) {
        GatewayEndpoint endpoint = parseGatewayEndpoint(server);
        return endpoint.host.isEmpty() ? safeTrim(server) : endpoint.host;
    }

    public static final class LoginValidationResult {

        public enum Status {
            SUCCESS,
            INVALID_CREDENTIALS,
            GATEWAY_REJECTED,
            RETRYABLE_FAILURE
        }

        public final Status status;
        public final String message;

        private LoginValidationResult(Status status, String message) {
            this.status = status;
            this.message = message == null ? "" : message.trim();
        }

        public static LoginValidationResult success(String message) {
            return new LoginValidationResult(Status.SUCCESS, message);
        }

        public static LoginValidationResult invalidCredentials(String message) {
            return new LoginValidationResult(Status.INVALID_CREDENTIALS, message);
        }

        public static LoginValidationResult retryableFailure(String message) {
            return new LoginValidationResult(Status.RETRYABLE_FAILURE, message);
        }

        static LoginValidationResult fromGatewaySshFailure(JSchException error, String target) {
            // SSH negotiation wraps every transport failure. Only a real authentication rejection
            // from the SSH library identifies a bad gateway account.
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                String message = safeTrim(cause.getMessage()).toLowerCase(Locale.ROOT);
                if (cause instanceof JSchException && (message.startsWith("auth fail")
                        || message.startsWith("userauth fail") || message.startsWith("too many authentication failures"))) {
                    return new LoginValidationResult(Status.GATEWAY_REJECTED, "The SSH gateway rejected the SAM login.");
                }
            }
            return retryableFailure("Gateway SSH connection failed while validating " + target + ".");
        }

        public boolean isSuccess() {
            return status == Status.SUCCESS;
        }

        public boolean isInvalidCredentials() {
            return status == Status.INVALID_CREDENTIALS;
        }

        public boolean isRetryableFailure() {
            return status == Status.RETRYABLE_FAILURE;
        }

        public boolean isGatewayConfirmationRetryable() {
            return status == Status.RETRYABLE_FAILURE
                    && isGatewayConfirmationRetryableMessage(message);
        }
    }

    public static LoginValidationResult validateCllsCredentials(String server, String userServer, String pwServer,
            String loopback, String userCLLS, String pwCLLS, String cmdSet, String device) {
        try ( CredentialProbe probe = new CredentialProbe()) {
            return probe.validate(server, userServer, pwServer, loopback, userCLLS, pwCLLS, cmdSet, device);
        } catch (Exception e) {
            String target = describeValidationTarget(loopback, device, cmdSet);
            return LoginValidationResult.retryableFailure("Could not validate " + target + ": " + e.getMessage());
        }
    }

    /**
     * Login to one node and run a small read-only command set in memory.
     * No Total_Log or work-log file is created by this path.
     */
    public static LiveProbeResult runLiveProbe(String server, String userServer, String pwServer,
            String loopback, String userCLLS, String pwCLLS, String cmdSet, String device,
            List<String> commands) {
        return runLiveProbe(server, userServer, pwServer, loopback, userCLLS, pwCLLS,
                cmdSet, device, commands, false);
    }

    public static LiveProbeResult runLiveProbe(String server, String userServer, String pwServer,
            String loopback, String userCLLS, String pwCLLS, String cmdSet, String device,
            List<String> commands, boolean includeActivePortDetails) {
        return runLiveProbeInternal(server, userServer, pwServer, loopback, userCLLS, pwCLLS,
                cmdSet, device, commands, null, includeActivePortDetails);
    }

    /** Select only an approved command snapshot after checking the authenticated node prompt. */
    public static LiveProbeResult runLiveProbeAutoVendor(String server, String userServer, String pwServer,
            String loopback, String userCLLS, String pwCLLS, String cmdSet, String device,
            Map<String, List<String>> commandSets, boolean includeActivePortDetails) {
        return runLiveProbeInternal(server, userServer, pwServer, loopback, userCLLS, pwCLLS,
                cmdSet, device, java.util.Collections.<String>emptyList(), commandSets, includeActivePortDetails);
    }

    private static LiveProbeResult runLiveProbeInternal(String server, String userServer, String pwServer,
            String loopback, String userCLLS, String pwCLLS, String cmdSet, String device,
            List<String> commands, Map<String, List<String>> commandSets, boolean includeActivePortDetails) {
        long startedAt = System.currentTimeMillis();
        try (CredentialProbe probe = new CredentialProbe()) {
            LoginValidationResult login = probe.validateWithControlBackups(server, userServer, pwServer,
                    loopback, userCLLS, pwCLLS, cmdSet, device);
            if (!login.isSuccess()) {
                return LiveProbeResult.failure(login.status.name(), login.message,
                        System.currentTimeMillis() - startedAt);
            }
            String effectiveCmdSet = cmdSet;
            if (commandSets != null) {
                effectiveCmdSet = commandSetForPrompt(probe.lastPromptToken, cmdSet);
                commands = commandSets.get(effectiveCmdSet.toUpperCase(Locale.ROOT));
                if (commands == null || commands.isEmpty()) {
                    return LiveProbeResult.failure("UNSUPPORTED_VENDOR",
                            "No approved " + effectiveCmdSet + " commands in the job workbook. Device prompt: " + probe.lastPromptToken,
                            System.currentTimeMillis() - startedAt);
                }
                if (effectiveCmdSet.startsWith("ZTE-") && !probe.ensureZtePrivilegedMode()) {
                    return LiveProbeResult.failure("PRIVILEGE_FAILED",
                            "ZTE enable did not reach privileged (#) mode. Collection stopped before log commands.",
                            System.currentTimeMillis() - startedAt);
                }
            }
            String transcript = probe.executeCommands(commands, includeActivePortDetails);
            transcript = probe.redactControlBackups(transcript);
            if (probe.enableSnapshot != null) transcript = probe.enableSnapshot.redact(transcript);
            if (isTimeoutResponse(transcript)) {
                return LiveProbeResult.failure("COMMAND_TIMEOUT",
                        "Timed out while reading live commands on " + describeValidationTarget(loopback, device, cmdSet) + ".",
                        System.currentTimeMillis() - startedAt);
            }
            return new LiveProbeResult(true, "OK", "Live commands completed.", transcript,
                    System.currentTimeMillis() - startedAt, effectiveCmdSet, commands);
        } catch (Exception e) {
            String message = e.getMessage();
            if (message == null || message.trim().isEmpty()) {
                message = e.toString();
            }
            return LiveProbeResult.failure("PROBE_ERROR", message,
                    System.currentTimeMillis() - startedAt);
        }
    }

    public static final class LiveProbeResult {

        public final boolean success;
        public final String status;
        public final String message;
        public final String transcript;
        public final long elapsedMs;
        public final String effectiveCmdSet;
        public final List<String> executedCommands;

        private LiveProbeResult(boolean success, String status, String message,
                String transcript, long elapsedMs) {
            this(success, status, message, transcript, elapsedMs, "", java.util.Collections.<String>emptyList());
        }

        private LiveProbeResult(boolean success, String status, String message,
                String transcript, long elapsedMs, String effectiveCmdSet, List<String> commands) {
            this.success = success;
            this.status = safeTrim(status);
            this.message = safeTrim(message);
            this.transcript = transcript == null ? "" : transcript;
            this.elapsedMs = Math.max(0L, elapsedMs);
            this.effectiveCmdSet = safeTrim(effectiveCmdSet);
            this.executedCommands = java.util.Collections.unmodifiableList(new ArrayList<String>(commands == null ? java.util.Collections.<String>emptyList() : commands));
        }

        static LiveProbeResult success(String transcript, long elapsedMs) {
            return new LiveProbeResult(true, "OK", "Live commands completed.", transcript, elapsedMs);
        }

        static LiveProbeResult failure(String status, String message, long elapsedMs) {
            return new LiveProbeResult(false, status, message, "", elapsedMs);
        }
    }

    static String commandSetForPrompt(String prompt, String cmdSet) {
        String token = extractPromptToken(prompt);
        if (token.isEmpty() || !(token.endsWith("#") || token.endsWith(">"))) return cmdSet;
        int dash = cmdSet.indexOf('-');
        return dash > 0 ? detectVendorFromPrompt(token, extractVendorPrefix(cmdSet), false) + cmdSet.substring(dash) : cmdSet;
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private static long getPositiveLongProperty(String propertyName, long defaultValue, long minValue) {
        String configured = safeTrim(System.getProperty(propertyName));
        if (!configured.isEmpty()) {
            try {
                long value = Long.parseLong(configured);
                if (value >= minValue) {
                    return value;
                }
            } catch (NumberFormatException ignore) {
            }
        }
        return defaultValue;
    }

    private static long getCommandMaxWaitMs() {
        long minutes = getPositiveLongProperty("botgetlog.command.maxWait.minutes",
                DEFAULT_COMMAND_MAX_WAIT_MS / (60L * 1000L), 1L);
        return minutes * 60L * 1000L;
    }

    private static long getCommandIdleTimeoutMs() {
        long seconds = getPositiveLongProperty("botgetlog.command.idleTimeout.seconds",
                DEFAULT_COMMAND_IDLE_TIMEOUT_MS / 1000L, 30L);
        return seconds * 1000L;
    }

    private static long getCommandPromptSettleMs() {
        return getPositiveLongProperty("botgetlog.command.promptSettle.ms",
                DEFAULT_COMMAND_PROMPT_SETTLE_MS, 100L);
    }

    private static long getMonitorSafetyIdleMs() {
        return DEFAULT_MONITOR_SAFETY_IDLE_MS;
    }

    private static String formatDurationSeconds(long milliseconds) {
        long seconds = Math.max(1L, milliseconds / 1000L);
        if (seconds < 60L) {
            return seconds + "s";
        }
        long minutes = seconds / 60L;
        long remainingSeconds = seconds % 60L;
        if (remainingSeconds == 0L) {
            return minutes + "m";
        }
        return minutes + "m " + remainingSeconds + "s";
    }

    private static String describeValidationTarget(String loopback, String device, String cmdSet) {
        String safeLoopback = safeTrim(loopback);
        String safeDevice = safeTrim(device);
        String safeCmdSet = safeTrim(cmdSet);

        StringBuilder sb = new StringBuilder();
        if (!safeDevice.isEmpty()) {
            sb.append(safeDevice);
        }
        if (!safeLoopback.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append('[').append(safeLoopback).append(']');
        }
        if (!safeCmdSet.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append('(').append(safeCmdSet).append(')');
        }
        return sb.length() == 0 ? "selected node" : sb.toString();
    }

    static boolean containsTransportFailureText(String text) {
        if (text == null) {
            return false;
        }
        String low = text.toLowerCase(Locale.ROOT);
        return low.contains("connection timed out")
                || low.contains("timed out")
                || low.contains("unreachable")
                || low.contains("no route to host")
                || low.contains("host is down")
                || low.contains("connection reset")
                || low.contains("closed by foreign host")
                || low.contains("refused")
                || low.contains("network is unreachable");
    }

    static boolean isTransportFailureBeforeAuthPrompt(String text) {
        return containsTransportFailureText(text) && !containsAuthPromptText(text);
    }

    private static boolean containsRemoteSessionClosedText(String text) {
        if (text == null) {
            return false;
        }
        String low = text.toLowerCase(Locale.ROOT);
        if (containsTransportFailureText(low) || containsGatewayMenuPrompt(low)) {
            return true;
        }
        for (String marker : REMOTE_SESSION_CLOSE_MARKERS) {
            if (low.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String summarizeRemoteSessionCloseReason(String text) {
        if (text == null) {
            return "remote session closed";
        }
        String low = text.toLowerCase(Locale.ROOT);
        if (low.contains("closed by foreign host")) {
            return "closed by foreign host";
        }
        if (low.contains("connection reset")) {
            return "connection reset";
        }
        if (low.contains("connection timed out") || low.contains("timed out")) {
            return "connection timed out";
        }
        if (low.contains("script done")) {
            return "script done";
        }
        if (low.contains("enter ip address [press q")) {
            return "gateway menu returned";
        }
        if (low.contains("logout")) {
            return "logout";
        }
        if (low.contains("unreachable")) {
            return "unreachable";
        }
        return "remote session closed";
    }

    private static boolean isTimeoutResponse(String text) {
        if (text == null) {
            return true;
        }
        return text.contains("[TIMEOUT-READ]")
                || text.contains("[TIMEOUT]")
                || text.contains("[TIMEOUT-READ-LIMIT]")
                || text.contains("[TIMEOUT-Checklogin]");
    }

    static List<String> selectNokiaSpeedVerificationPorts(
            String summaryResponse, String descriptionResponse,
            LinkedHashSet<String> alreadyExpanded, int maxPorts) {
        return CredentialProbe.extractNokiaSpeedVerificationPorts(
                summaryResponse, descriptionResponse, alreadyExpanded, maxPorts);
    }

    static List<String> selectHuaweiActivePorts(String response, int maxPorts) {
        return CredentialProbe.extractHuaweiActivePorts(response, maxPorts);
    }

    static class CredentialProbe implements AutoCloseable {

        private final TelnetClient telnet = new TelnetClient();
        private Session sshSession;
        private ChannelShell sshChannel;
        private InputStream in;
        private PrintStream out;
        private String lastPromptToken = "";
        private boolean forceZteEnableAfterLogin;
        private String lastAuthenticationResponse = "";
        private boolean personalCredentialSubmitted;
        private List<CllsFallback.Credential> controlBackups = java.util.Collections.emptyList();
        private com.truelinkoptical.shared.SharedConnectionBudget.Lease controlBackupLease;
        private DeviceEnableSettings.Snapshot enableSnapshot;
        private GatewayEndpoint gatewayEndpoint;
        private int liveProgressCompleted = -1;
        private int liveProgressExpected = -1;
        private String liveProgressCommand = "";
        private long liveProgressLastActivityAt;
        private long liveProgressLastWriteAt;

        TrueCllsLoginCheck.Status checkPrimary(String gateway, BotGetLog_TrueCorp.LiveProbeConfig config,
                String ip, String node) {
            String menu;
            try {
                menu = connectGateway(gateway, config.gatewayUsername, config.gatewayPassword, ip);
            } catch (Exception unavailable) {
                return TrueCllsLoginCheck.Status.GATEWAY_UNAVAILABLE;
            }
            if (isTimeoutResponse(menu) || !containsGatewayMenuPrompt(menu))
                return TrueCllsLoginCheck.Status.GATEWAY_UNAVAILABLE;
            write(ip);
            return checkPrimaryAtNode(node, config.nodeUsername, config.nodePassword);
        }

        TrueCllsLoginCheck.Status checkPrimaryAtNode(String node, String user, String password) {
            String login = readPreLoginBanner(12000);
            if (CllsFallback.hardStop(login) || containsLoginFailureText(login) || !endsWithUsernamePrompt(login))
                return TrueCllsLoginCheck.Status.UNCONFIRMED;
            writeNoShow(user);
            if (out.checkError()) return TrueCllsLoginCheck.Status.UNCONFIRMED;
            String challenge = readNodeAuthentication("ssword:");
            if (containsLoginFailureText(challenge) || CllsFallback.authenticationBlocked(challenge))
                return TrueCllsLoginCheck.Status.REJECTED;
            if (CllsFallback.hardStop(challenge) || !safeTrim(challenge).toLowerCase(Locale.ROOT).endsWith("ssword:"))
                return TrueCllsLoginCheck.Status.UNCONFIRMED;
            writeNoShow(password);
            if (out.checkError()) return TrueCllsLoginCheck.Status.UNCONFIRMED;
            String reply = readPostPasswordResponse();
            if (containsLoginFailureText(reply) || CllsFallback.authenticationBlocked(reply) || endsWithUsernamePrompt(reply))
                return TrueCllsLoginCheck.Status.REJECTED;
            String prompt = extractPromptToken(stripTerminalControlSequences(reply));
            if (CllsFallback.hardStop(reply) || !isInteractivePromptToken(prompt)
                    || !node.equalsIgnoreCase(extractNodeNameFromPromptToken(prompt, false)))
                return TrueCllsLoginCheck.Status.UNCONFIRMED;
            return TrueCllsLoginCheck.Status.VERIFIED;
        }

        LoginValidationResult validate(String server, String userServer, String pwServer,
                String loopback, String userCLLS, String pwCLLS, String cmdSet, String device) {

            String safeUserServer = safeTrim(userServer);
            String safePwServer = safeTrim(pwServer);
            String safeLoopback = safeTrim(loopback);
            String safeUserCLLS = safeTrim(userCLLS);
            String safePwCLLS = safeTrim(pwCLLS);
            lastAuthenticationResponse = "";
            personalCredentialSubmitted = false;
            // ZTE's local who account can display '#' before enabling its
            // operational commands. Personal TrueLogs has no backup-slot flag.
            forceZteEnableAfterLogin = "who".equalsIgnoreCase(safeUserCLLS);
            String safeCmdSet = safeTrim(cmdSet);
            String target = describeValidationTarget(loopback, device, cmdSet);

            try {
                String gatewayReady = connectGateway(server, safeUserServer, safePwServer, target);
                if (isTimeoutResponse(gatewayReady)
                        || (containsAuthPromptText(gatewayReady) && gatewayReady.toLowerCase(Locale.ROOT).indexOf("enter ip address") < 0)) {
                    return LoginValidationResult.retryableFailure("Gateway login could not be confirmed while validating " + target + ".");
                }

                write(safeLoopback);
                String preLoginOut = readPreLoginBanner(12000);
                if (isTransportFailureBeforeAuthPrompt(preLoginOut)) {
                    return LoginValidationResult.retryableFailure("Node did not answer login on " + target + ".");
                }

                boolean preLoginNokia = preLoginOut != null && preLoginOut.toLowerCase(Locale.ROOT).contains("ogin:");
                String fallbackVendor = extractVendorPrefix(safeCmdSet);
                String detectedVendor = preLoginNokia ? fallbackVendor : detectVendorFromText(preLoginOut, fallbackVendor);
                String effectiveCmdSet = safeCmdSet;
                int dashIndex = safeCmdSet.indexOf('-');
                if (dashIndex > 0 && detectedVendor != null && !detectedVendor.isEmpty()) {
                    effectiveCmdSet = detectedVendor + safeCmdSet.substring(dashIndex);
                }

                if (effectiveCmdSet.isEmpty()) {
                    effectiveCmdSet = "HW";
                }

                char family = Character.toUpperCase(effectiveCmdSet.charAt(0));
                if (!(family == 'H' || family == 'N' || family == 'Z' || family == 'J')) {
                    return LoginValidationResult.retryableFailure("Immediate login validation is not supported for " + target + ".");
                }

                char loginVendorFamily = preLoginNokia ? 'N' : (family == 'N' ? 'H' : family);
                sleepQuietly(randomDelayMs(
                        LOGIN_PROMPT_DELAY_BASE_MS,
                        LOGIN_PROMPT_DELAY_JITTER_MS));

                String usernamePrompt = containsAuthPromptText(preLoginOut)
                        ? preLoginOut
                        : ((loginVendorFamily == 'H' || loginVendorFamily == 'Z')
                        ? readUntil("Username:")
                        : readUntil("ogin:"));

                if (isTimeoutResponse(usernamePrompt) || !containsAuthPromptText(usernamePrompt)) {
                    return LoginValidationResult.retryableFailure("Login prompt did not appear on " + target + ".");
                }
                if (containsLoginFailureText(usernamePrompt)) {
                    return LoginValidationResult.invalidCredentials("Username or password was rejected on " + target + ".");
                }

                String usernamePromptLow = usernamePrompt.toLowerCase(Locale.ROOT);
                boolean waitingForPassword = usernamePromptLow.indexOf("password:") >= 0
                        || usernamePromptLow.indexOf("ssword:") >= 0;
                if (!waitingForPassword) {
                    writeNoShow(safeUserCLLS);
                    personalCredentialSubmitted = true;
                }

                String passwordPrompt = waitingForPassword
                        ? usernamePrompt
                        : readNodeAuthentication("ssword:");
                lastAuthenticationResponse = passwordPrompt;
                if (containsLoginFailureText(passwordPrompt)) {
                    return LoginValidationResult.invalidCredentials("Username or password was rejected on " + target + ".");
                }
                if (isTimeoutResponse(passwordPrompt)) {
                    return LoginValidationResult.retryableFailure("Password prompt did not appear on " + target + ".");
                }

                String passwordPromptLow = passwordPrompt.toLowerCase(Locale.ROOT);
                if (containsAuthPromptText(passwordPrompt)
                        && passwordPromptLow.indexOf("password:") < 0
                        && passwordPromptLow.indexOf("ssword:") < 0) {
                    return LoginValidationResult.invalidCredentials("Username or password was rejected on " + target + ".");
                }

                writeNoShow(safePwCLLS);
                personalCredentialSubmitted = true;
                String postPassword = (family == 'J')
                        ? readNodeAuthentication(">", "#")
                        : waitForPostPasswordPrompt(safeUserCLLS, safePwCLLS);
                lastAuthenticationResponse = postPassword;

                if (postPassword == null || postPassword.isEmpty()) {
                    return LoginValidationResult.retryableFailure("No response after password on " + target + ".");
                }
                if (containsLoginFailureText(postPassword)
                        || (containsAuthPromptText(postPassword) && !hasInteractivePromptToken(postPassword))) {
                    return LoginValidationResult.invalidCredentials("Username or password was rejected on " + target + ".");
                }
                if (isTimeoutResponse(postPassword) || containsTransportFailureText(postPassword)) {
                    return LoginValidationResult.retryableFailure("No usable response after password on " + target + ".");
                }
                if (!hasInteractivePromptToken(postPassword)) {
                    return LoginValidationResult.retryableFailure("Login could not be confirmed on " + target + ".");
                }

                return LoginValidationResult.success("Validated login on " + target + ".");
            } catch (ConnectException e) {
                return LoginValidationResult.retryableFailure("Could not connect to the gateway while validating " + target + ".");
            } catch (JSchException e) {
                return LoginValidationResult.fromGatewaySshFailure(e, target);
            } catch (java.net.SocketTimeoutException e) {
                return LoginValidationResult.retryableFailure("Timed out while validating " + target + ".");
            } catch (Exception e) {
                String message = e.getMessage();
                if (message == null || message.trim().isEmpty()) {
                    message = e.toString();
                }
                return LoginValidationResult.retryableFailure("Validation error on " + target + ": " + message);
            }
        }

        private LoginValidationResult validateWithControlBackups(String server, String samUser, String samPassword,
                String ip, String personalUser, String personalPassword, String cmdSet, String device) throws Exception {
            // The job's personal login always runs first; gateway failures never
            // borrow Control SAM credentials. Only explicitly rejected node auth
            // may consult the trusted worker-configured backup store.
            LoginValidationResult primary = validate(server, samUser, samPassword, ip,
                    personalUser, personalPassword, cmdSet, device);
            if (primary.isSuccess() || !personalCredentialSubmitted
                    || !CllsFallback.retryableRejection(lastAuthenticationResponse)) return primary;
            String store = System.getProperty("botgetlog.live.cllsBackupStore", "");
            if (store.isEmpty() || System.getProperty("true.log.progress.file", "").isEmpty()) return primary;
            controlBackups = TrueCllsCredentialStore.loadBackups(new File(store));
            if (controlBackups.isEmpty()) return primary;
            String rejected = lastAuthenticationResponse;
            resetGatewayConnection();
            if (!acquireControlBackupLease())
                return LoginValidationResult.retryableFailure("Waiting for Control backup connection capacity.");
            CllsFallback.Result result = CllsFallback.attempt(rejected, personalUser, personalPassword, controlBackups,
                    (credential, previous) -> {
                        resetGatewayConnection();
                        System.out.println("[TRUELOGS-CLLS-BACKUP] " + ip + " slot=" + credential.slot + " username=" + credential.username);
                        LoginValidationResult next = validate(server, samUser, samPassword, ip,
                                credential.username, credential.password, cmdSet, device);
                        if (next.isSuccess()) return lastAuthenticationResponse;
                        return personalCredentialSubmitted && !lastAuthenticationResponse.isEmpty()
                                ? lastAuthenticationResponse : "[TIMEOUT-READ]";
                    }, response -> !CllsFallback.hardStop(response) && !containsLoginFailureText(response)
                            && hasInteractivePromptToken(response)
                            && matchesDeviceForLogComparison(device, extractNodeNameFromPromptToken(lastPromptToken)));
            if (result.successful != null) {
                forceZteEnableAfterLogin = true;
                System.out.println("[TRUELOGS-CLLS-BACKUP-SUCCESS] " + ip + " slot=" + result.successful.slot
                        + " username=" + result.successful.username);
                return LoginValidationResult.success("Validated node login with a configured Control backup.");
            }
            return LoginValidationResult.invalidCredentials("Personal and configured Control logins did not verify the expected node.");
        }

        private boolean acquireControlBackupLease() throws IOException {
            String shared = System.getProperty("botgetlog.live.cllsBackupBudgetDir", "");
            String held = System.getProperty("true.shared.connectionBudget.dir", "");
            if (shared.isEmpty() || held.isEmpty()) return false;
            if (java.nio.file.Paths.get(shared).toRealPath().equals(java.nio.file.Paths.get(held).toRealPath())) return true;
            // Separate personal accounts retain their web permit and acquire a
            // shared Bot permit before any connection using Control credentials.
            com.truelinkoptical.shared.SharedConnectionBudget budget = new com.truelinkoptical.shared.SharedConnectionBudget(
                    java.nio.file.Paths.get(shared), Integer.parseInt(System.getProperty("botgetlog.live.cllsBackupBudgetTotal", "20")),
                    Integer.parseInt(System.getProperty("botgetlog.live.cllsBackupBudgetMaxLive", "5")));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
            do {
                if (Thread.currentThread().isInterrupted()) return false;
                controlBackupLease = budget.tryAcquireBot();
                if (controlBackupLease != null) return true;
                sleepQuietly(200);
            } while (System.nanoTime() < deadline);
            return false;
        }

        private String redactControlBackups(String text) {
            if (text == null) return "";
            for (CllsFallback.Credential credential : controlBackups)
                if (!credential.password.isEmpty()) text = text.replace(credential.password, "[REDACTED]");
            return text;
        }

        private boolean ensureZtePrivilegedMode() {
            try {
                enableSnapshot = enableSettings().loadZte();
                final String expectedNode = extractNodeNameFromPromptToken(lastPromptToken);
                return ZteEnableFlow.enter(new ZteEnableFlow.Session() {
                    public ZteEnableFlow.State current() { return zteEnableState(lastPromptToken, expectedNode); }
                    public void command(String value) { write(value); }
                    public void password(String value) { writeNoShow(value); }
                    public ZteEnableFlow.State read() { return zteEnableState(readUntilAny("ssword:", "#", ">"), expectedNode, enableSnapshot); }
                    public void attempt(int number, boolean success) {
                        System.out.println("[ZTE-ENABLE] Live credential slot " + number + (success ? " accepted" : " not accepted"));
                    }
                }, enableSnapshot.candidates(), forceZteEnableAfterLogin);
            } catch (IOException ex) {
                System.out.println("[ZTE-ENABLE-FAIL] Enable settings unavailable or empty. Save ZTE Enable passwords in Bot Settings before collecting logs.");
                return false;
            }
        }

        private String executeCommands(List<String> commands) throws IOException {
            return executeCommands(commands, false);
        }

        private String executeCommands(List<String> commands, boolean includeActivePortDetails) throws IOException {
            if (out == null || in == null) {
                throw new IOException("Live node session is not connected.");
            }
            StringBuilder transcript = new StringBuilder(8192);
            String nokiaPortSummaryResponse = "";
            LinkedHashSet<String> expandedNokiaPorts = new LinkedHashSet<String>();
            Pattern nokiaDetailCommand = Pattern.compile(
                    "(?i)^show\\s+port\\s+([A-Za-z0-9]+(?:/[A-Za-z0-9]+){1,4})$");
            if (commands == null || commands.isEmpty()) {
                return transcript.toString();
            }
            beginLiveProgress(commands);
            // Some devices expose the operational prompt before their CLI is fully
            // ready.  A short settle prevents the first live-only command (for
            // example "display interface") from returning an empty response.
            sleepQuietly(500);
            for (String command : commands) {
                String safeCommand = safeTrim(command);
                if (safeCommand.isEmpty()) {
                    continue;
                }
                Matcher nokiaDetailMatcher = nokiaDetailCommand.matcher(safeCommand);
                if (includeActivePortDetails && nokiaDetailMatcher.matches()
                        && expandedNokiaPorts.contains(
                                nokiaDetailMatcher.group(1).toLowerCase(Locale.ROOT))) {
                    continue;
                }
                startLiveProgressCommand(safeCommand, false);
                transcript.append(liveTranscriptCommand(safeCommand)).append('\n');
                write(safeCommand);
                // Live probes run in the normal exec view (# or >).  Do not accept
                // a bare ']' as a prompt terminator: ZTE optical rows end their
                // threshold ranges with ']' and would otherwise stop after the
                // first port, leaving the following command out of sync.
                String response = readUntilPromptOnlyLarge("#", ">");
                transcript.append(response == null ? "" : response).append('\n');
                if (isTimeoutResponse(response)) {
                    return response;
                }
                finishLiveProgressCommand(safeCommand);
                String fallbackVendor = HUAWEI_COMMAND_BOUNDARY.matcher(safeTrim(lastPromptToken)).matches()
                        ? "HW" : "";
                String fallback = commandFallback(fallbackVendor, safeCommand, response);
                if (!fallback.isEmpty()) {
                    startLiveProgressCommand(fallback, true);
                    transcript.append(liveTranscriptCommand(fallback)).append('\n');
                    write(fallback);
                    String memoryResponse = readUntilPromptOnlyLarge("#", ">");
                    transcript.append(memoryResponse == null ? "" : memoryResponse).append('\n');
                    if (isTimeoutResponse(memoryResponse)) return memoryResponse;
                    if (!hasValidFallbackResponse(fallbackVendor, memoryResponse)) {
                        throw new IOException("Command fallback returned no valid measurements: " + fallback);
                    }
                    finishLiveProgressCommand(fallback);
                }
                if (includeActivePortDetails && nokiaDetailMatcher.matches()) {
                    expandedNokiaPorts.add(
                            nokiaDetailMatcher.group(1).toLowerCase(Locale.ROOT));
                }
                if (includeActivePortDetails && "show port".equalsIgnoreCase(safeCommand)) {
                    nokiaPortSummaryResponse = response == null ? "" : response;
                    for (String port : extractNokiaActivePorts(response, 64)) {
                        expandedNokiaPorts.add(port.toLowerCase(Locale.ROOT));
                        String detailCommand = "show port " + port;
                        startLiveProgressCommand(detailCommand, true);
                        transcript.append(liveTranscriptCommand(detailCommand)).append('\n');
                        write(detailCommand);
                        String detailResponse = readUntilPromptOnlyLarge("#", ">");
                        transcript.append(detailResponse == null ? "" : detailResponse).append('\n');
                        if (isTimeoutResponse(detailResponse)) {
                            return detailResponse;
                        }
                        finishLiveProgressCommand(detailCommand);
                        sleepQuietly(50);
                    }
                }
                if (includeActivePortDetails
                        && "show port description".equalsIgnoreCase(safeCommand)
                        && !nokiaPortSummaryResponse.isEmpty()) {
                    int remaining = Math.max(0, 64 - expandedNokiaPorts.size());
                    for (String port : extractNokiaSpeedVerificationPorts(
                            nokiaPortSummaryResponse, response, expandedNokiaPorts, remaining)) {
                        expandedNokiaPorts.add(port.toLowerCase(Locale.ROOT));
                        String detailCommand = "show port " + port;
                        startLiveProgressCommand(detailCommand, true);
                        transcript.append(liveTranscriptCommand(detailCommand)).append('\n');
                        write(detailCommand);
                        String detailResponse = readUntilPromptOnlyLarge("#", ">");
                        transcript.append(detailResponse == null ? "" : detailResponse).append('\n');
                        if (isTimeoutResponse(detailResponse)) {
                            return detailResponse;
                        }
                        finishLiveProgressCommand(detailCommand);
                        sleepQuietly(50);
                    }
                }
                if (includeActivePortDetails
                        && "display interface description".equalsIgnoreCase(safeCommand)) {
                    // Huawei aggregation nodes can expose hundreds of logical
                    // interfaces.  The compact inventory is complete, while the
                    // detail expansion is bounded to physical ports only.  A
                    // 64-port ceiling covers the supported chassis while keeping
                    // a live request within the MapViewer probe timeout.
                    for (String port : extractHuaweiActivePorts(response, 64)) {
                        String detailCommand = "display interface "
                                + com.java.tools.linkoptical.HuaweiLivePort.commandArgument(port);
                        startLiveProgressCommand(detailCommand, true);
                        transcript.append(liveTranscriptCommand(detailCommand)).append('\n');
                        write(detailCommand);
                        String detailResponse = readUntilPromptOnlyLarge("#", ">");
                        if (isTimeoutResponse(detailResponse)) {
                            // Keep the complete compact port inventory plus all
                            // details already collected instead of failing the
                            // whole node because one port did not return a prompt.
                            break;
                        }
                        transcript.append(detailResponse == null ? "" : detailResponse).append('\n');
                        finishLiveProgressCommand(detailCommand);
                        sleepQuietly(35);
                    }
                }
                sleepQuietly(100);
            }
            return transcript.toString();
        }

        private static boolean isLiveDataCommand(String command) {
            String value = safeTrim(command).toLowerCase(Locale.ROOT);
            return value.startsWith("show ") || value.startsWith("display ")
                    || value.equals("admin display-config") || value.startsWith("admin display-config ");
        }

        private static int liveProgressProperty(String name, int fallback) {
            try {
                return Math.max(0, Integer.parseInt(safeTrim(System.getProperty(name))));
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }

        private void beginLiveProgress(List<String> commands) {
            int dataCommands = 0;
            for (String command : commands) if (isLiveDataCommand(command)) dataCommands++;
            liveProgressCompleted = liveProgressProperty("true.log.progress.offset", 0);
            liveProgressExpected = Math.max(liveProgressCompleted + dataCommands,
                    liveProgressProperty("true.log.progress.total", 0));
            liveProgressCommand = "";
            publishLiveProgress("COLLECTING", true);
        }

        private void startLiveProgressCommand(String command, boolean dynamic) {
            if (!isLiveDataCommand(command)) return;
            if (liveProgressCompleted < 0) beginLiveProgress(java.util.Collections.singletonList(command));
            if (dynamic) liveProgressExpected++;
            liveProgressCommand = safeTrim(command);
            publishLiveProgress("COLLECTING", true);
        }

        private void finishLiveProgressCommand(String command) {
            if (!isLiveDataCommand(command)) return;
            liveProgressCompleted++;
            liveProgressExpected = Math.max(liveProgressExpected, liveProgressCompleted);
            liveProgressCommand = safeTrim(command);
            publishLiveProgress("COLLECTING", true);
        }

        private void recordLiveProgressActivity() {
            if (safeTrim(System.getProperty("true.log.progress.file")).isEmpty()) return;
            liveProgressLastActivityAt = System.currentTimeMillis();
            if (liveProgressLastActivityAt - liveProgressLastWriteAt >= 1000L) {
                publishLiveProgress("COLLECTING", false);
            }
        }

        private void publishLiveProgress(String state, boolean force) {
            String configured = safeTrim(System.getProperty("true.log.progress.file"));
            if (configured.isEmpty()) return;
            long now = System.currentTimeMillis();
            if (!force && now - liveProgressLastWriteAt < 1000L) return;
            try {
                Path file = new File(configured).toPath().toAbsolutePath().normalize();
                Path parent = file.getParent();
                if (parent == null || !Files.isDirectory(parent)) return;
                Properties progress = new Properties();
                progress.setProperty("state", safeTrim(state));
                progress.setProperty("phase", safeTrim(System.getProperty("true.log.progress.phase")));
                progress.setProperty("completed", String.valueOf(Math.max(0, liveProgressCompleted)));
                progress.setProperty("total", String.valueOf(Math.max(0, liveProgressExpected)));
                progress.setProperty("currentCommand", safeTrim(liveProgressCommand));
                progress.setProperty("updatedAt", String.valueOf(now));
                progress.setProperty("lastActivityAt", String.valueOf(liveProgressLastActivityAt));
                Path temporary = parent.resolve(file.getFileName().toString() + ".tmp");
                try (OutputStream output = Files.newOutputStream(temporary)) {
                    progress.store(output, "TRUE live collection progress");
                }
                try {
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
                liveProgressLastWriteAt = now;
            } catch (Exception ignored) {
                // Progress reporting must never interrupt collection.
            }
        }

        private String liveTranscriptCommand(String command) {
            String prompt = cleanPromptToken(lastPromptToken);
            if (prompt.isEmpty() || !(prompt.endsWith("#") || prompt.endsWith(">") || prompt.endsWith("]"))) {
                prompt = "LIVE#";
            }
            return prompt + safeTrim(command);
        }

        private static List<String> extractNokiaActivePorts(String response, int maxPorts) {
            LinkedHashSet<String> ports = new LinkedHashSet<String>();
            if (response == null || response.isEmpty()) {
                return new ArrayList<String>(ports);
            }
            Pattern row = Pattern.compile(
                    "(?m)^\\s*([0-9]+/[0-9]+/(?:c[0-9]+(?:/[0-9]+)?|[0-9]+(?:/[0-9]+)?))\\s+"
                    + "(Up|Down)\\s+(Yes|No)\\s+(Up|Down)\\b.*$",
                    Pattern.CASE_INSENSITIVE);
            Matcher matcher = row.matcher(response);
            while (matcher.find() && ports.size() < Math.max(1, maxPorts)) {
                // Read DDM only for operationally Up ports.  Admin Up can still
                // have Port State Down and must remain status-only.
                if ("up".equalsIgnoreCase(matcher.group(4))) {
                    ports.add(matcher.group(1));
                }
            }
            return new ArrayList<String>(ports);
        }

        private static List<String> extractNokiaSpeedVerificationPorts(
                String summaryResponse, String descriptionResponse,
                LinkedHashSet<String> alreadyExpanded, int maxPorts) {
            LinkedHashMap<String, String> ambiguousPorts = new LinkedHashMap<String, String>();
            List<String> ports = new ArrayList<String>();
            if (summaryResponse == null || summaryResponse.isEmpty()
                    || descriptionResponse == null || descriptionResponse.isEmpty()
                    || maxPorts <= 0) {
                return ports;
            }
            Pattern summaryRow = Pattern.compile(
                    "(?m)^\\s*([A-Za-z0-9]+(?:/[A-Za-z0-9]+){1,4})\\s+"
                    + "(Up|Down)\\s+(Yes|No)\\s+(Up|Down)\\b.*$",
                    Pattern.CASE_INSENSITIVE);
            Pattern genericPortType = Pattern.compile("\\b(?:gige|xcme)\\b",
                    Pattern.CASE_INSENSITIVE);
            Matcher summaryMatcher = summaryRow.matcher(summaryResponse);
            while (summaryMatcher.find()) {
                String line = summaryMatcher.group(0);
                if (genericPortType.matcher(line).find()) {
                    String port = summaryMatcher.group(1);
                    ambiguousPorts.put(port.toLowerCase(Locale.ROOT), port);
                }
            }
            if (ambiguousPorts.isEmpty()) {
                return ports;
            }
            Pattern descriptionRow = Pattern.compile(
                    "(?m)^\\s*([A-Za-z0-9]+(?:/[A-Za-z0-9]+){1,4})\\s{2,}(.+?)\\s*$");
            Pattern explicitCapacity = Pattern.compile(
                    ".*\\b(?:400|100|50|40|25|10)"
                    + "(?:GBASE|GE|[ -]?GIG(?:ABIT)?|[ -]?G)\\b.*",
                    Pattern.CASE_INSENSITIVE);
            Matcher descriptionMatcher = descriptionRow.matcher(descriptionResponse);
            while (descriptionMatcher.find() && ports.size() < maxPorts) {
                String key = descriptionMatcher.group(1).toLowerCase(Locale.ROOT);
                String port = ambiguousPorts.get(key);
                if (port == null
                        || (alreadyExpanded != null && alreadyExpanded.contains(key))
                        || !explicitCapacity.matcher(descriptionMatcher.group(2)).matches()) {
                    continue;
                }
                ports.add(port);
            }
            return ports;
        }

        private static List<String> extractHuaweiActivePorts(String response, int maxPorts) {
            LinkedHashSet<String> ports = new LinkedHashSet<String>();
            if (response == null || response.isEmpty()) {
                return new ArrayList<String>(ports);
            }
            Pattern row = Pattern.compile(
                    "(?m)^\\s*(" + com.java.tools.linkoptical.HuaweiLivePort.NAME_PATTERN
                    + ")(?:\\([^)]*\\))?\\s+"
                    + "(up|down|\\*down)\\s+\\S+.*$",
                    Pattern.CASE_INSENSITIVE);
            Matcher matcher = row.matcher(response);
            while (matcher.find() && ports.size() < Math.max(1, maxPorts)) {
                if ("up".equalsIgnoreCase(matcher.group(2))) {
                    String port = matcher.group(1);
                    if (!com.java.tools.linkoptical.HuaweiLivePort.isPhysicalPort(port)) continue;
                    if (port.matches("(?i)^GE[0-9].*")) {
                        port = "GigabitEthernet" + port.substring(2);
                    }
                    ports.add(port);
                }
            }
            return new ArrayList<String>(ports);
        }

        private String connectGateway(String server, String userServer, String pwServer, String target) throws Exception {
            GatewayEndpoint requestedEndpoint = parseGatewayEndpoint(server);
            List<GatewayEndpoint> candidates = buildGatewayCandidates(requestedEndpoint);
            List<String> errors = new ArrayList<>();

            for (GatewayEndpoint candidate : candidates) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Gateway connection interrupted");
                try {
                    String gatewayReady;
                    if (candidate.protocol == GatewayProtocol.SSH) {
                        gatewayReady = connectSshGateway(candidate, userServer, pwServer, target);
                    } else {
                        gatewayReady = connectTelnetGateway(candidate, userServer, pwServer, target);
                    }
                    gatewayEndpoint = candidate;
                    return gatewayReady;
                } catch (Exception e) {
                    errors.add(candidate.displayTarget() + " -> " + summarizeGatewayAttemptError(e));
                    resetGatewayConnection();
                }
            }

            throw new IOException(buildGatewayFailureMessage(requestedEndpoint, errors));
        }

        private String connectTelnetGateway(GatewayEndpoint endpoint, String userServer, String pwServer, String target) throws Exception {
            telnet.setConnectTimeout(CONNECT_TIMEOUT_MS);
            telnet.connect(endpoint.host, endpoint.port);
            telnet.setSoTimeout(SOCKET_TIMEOUT_MS);
            in = telnet.getInputStream();
            out = new PrintStream(telnet.getOutputStream(), true);

            String loginPrompt = readUntil("login: ");
            if (isTimeoutResponse(loginPrompt)) {
                loginPrompt = readUntil("login: ");
            }
            if (isTimeoutResponse(loginPrompt)) {
                throw new IOException("Gateway login prompt did not appear for " + target + ".");
            }

            writeNoShow(userServer);
            String gatewayPasswordPrompt = readUntil("Password: ");
            if (isTimeoutResponse(gatewayPasswordPrompt)) {
                throw new IOException("Gateway password prompt did not appear for " + target + ".");
            }

            writeNoShow(pwServer);
            return readUntilPromptOnly(GATEWAY_READY_PATTERNS);
        }

        private String connectSshGateway(GatewayEndpoint endpoint, String userServer, String pwServer, String target) throws Exception {
            List<String> authErrors = new ArrayList<>();
            Exception lastFailure = null;

            for (SshAuthMode authMode : SSH_AUTH_MODES) {
                beginSshTrace();
                try {
                    SshConnectionHandles handles = openSshGatewayAttempt(endpoint, userServer, pwServer, authMode);
                    sshSession = handles.session;
                    sshChannel = handles.channel;
                    in = handles.inputStream;
                    out = handles.outputStream;

                    if (in == null || out == null) {
                        throw new IOException("SSH shell streams not initialized for " + endpoint.displayTarget());
                    }

                    String gatewayReady = waitForSshGatewayMenu(target, userServer, pwServer);
                    String traceSummary = endSshTrace();
                    return gatewayReady;
                } catch (Exception e) {
                    String traceSummary = endSshTrace();
                    authErrors.add(formatSshAttemptError(authMode, e, traceSummary));
                    lastFailure = e;
                    resetGatewayConnection();
                }
            }

            throw new JSchException("SSH auth failed for " + endpoint.displayTarget() + ": "
                    + String.join(" | ", authErrors), lastFailure);
        }

        private String waitForSshGatewayMenu(String target, String userServer, String pwServer) throws Exception {
            StringBuilder transcript = new StringBuilder();
            String firstResponse = "";

            for (int attempt = 0; attempt < 2; attempt++) {
                writeNoShow("");
                String response = readSshBootstrapResponse(in, out, SOCKET_TIMEOUT_MS,
                        GATEWAY_READY_PATTERNS);
                appendResponseChunk(transcript, response);
                if (response != null && !response.isEmpty() && !isTimeoutResponse(response)) {
                    firstResponse = response;
                    break;
                }
            }

            if (firstResponse == null || firstResponse.isEmpty() || isTimeoutResponse(firstResponse)) {
                throw new IOException("Gateway menu or login prompt did not appear after SSH login for " + target + ".");
            }

            if (containsGatewayMenuPrompt(firstResponse)) {
                return transcript.toString();
            }

            if (containsLoginFailureText(firstResponse)) {
                throw new IOException("Gateway username or password was rejected after SSH login for " + target + "."
                        + " | response: " + summarizeResponseForLog(firstResponse, userServer, pwServer));
            }

            if (containsGatewayAuthPromptText(firstResponse)) {
                return finishSshGatewayAuthPrompt(target, userServer, pwServer, transcript, firstResponse);
            }

            if (hasInteractivePromptToken(firstResponse)) {
                String promptToken = extractPromptToken(firstResponse);
                throw new IOException("SSH session reached shell prompt " + promptToken
                        + " before gateway menu for " + target + "."
                        + " A shell-side command may be required after SSH login."
                        + " | response: " + summarizeResponseForLog(firstResponse, userServer, pwServer));
            }

            throw new IOException("Gateway menu state could not be determined after SSH login for " + target + "."
                    + " | response: " + summarizeResponseForLog(firstResponse, userServer, pwServer));
        }

        private String finishSshGatewayAuthPrompt(String target, String userServer, String pwServer,
                StringBuilder transcript, String firstResponse) throws Exception {
            String low = firstResponse == null ? "" : firstResponse.toLowerCase(Locale.ROOT);

            if (low.contains("login incorrect") || containsGatewayUsernamePrompt(firstResponse)) {
                if (userServer == null || userServer.trim().isEmpty()) {
                    throw new IOException("Gateway asked for username after SSH login for " + target
                            + " but User_server is empty.");
                }
                writeNoShow(userServer);
                String passwordPrompt = readSshBootstrapResponse(in, out, SOCKET_TIMEOUT_MS, "ssword:");
                appendResponseChunk(transcript, passwordPrompt);

                if (containsLoginFailureText(passwordPrompt)) {
                    throw new IOException("Gateway username or password was rejected after SSH username for " + target + "."
                            + " | response: " + summarizeResponseForLog(passwordPrompt, userServer, pwServer));
                }
                if (isTimeoutResponse(passwordPrompt)) {
                    throw new IOException("Gateway password prompt did not appear after SSH username for " + target + ".");
                }

                String passwordPromptLow = passwordPrompt == null ? "" : passwordPrompt.toLowerCase(Locale.ROOT);
                if (containsGatewayAuthPromptText(passwordPrompt)
                        && passwordPromptLow.indexOf("password:") < 0
                        && passwordPromptLow.indexOf("ssword:") < 0) {
                    throw new IOException("Gateway username or password was rejected after SSH username for " + target + "."
                            + " | response: " + summarizeResponseForLog(passwordPrompt, userServer, pwServer));
                }
            } else if (containsGatewayPasswordPrompt(firstResponse)) {
                // Gateway is already waiting for the password, continue below.
            } else {
                throw new IOException("Unexpected gateway login state after SSH login for " + target + "."
                        + " | response: " + summarizeResponseForLog(firstResponse, userServer, pwServer));
            }

            if (pwServer == null || pwServer.trim().isEmpty()) {
                throw new IOException("Gateway asked for password after SSH login for " + target
                        + " but PW_server is empty.");
            }

            writeNoShow(pwServer);
            String gatewayReady = readSshBootstrapResponse(in, out, SOCKET_TIMEOUT_MS,
                    GATEWAY_READY_PATTERNS);
            appendResponseChunk(transcript, gatewayReady);

            if (containsGatewayMenuPrompt(gatewayReady)) {
                return transcript.toString();
            }
            if (containsLoginFailureText(gatewayReady)
                    || (containsGatewayAuthPromptText(gatewayReady) && !containsGatewayMenuPrompt(gatewayReady))) {
                throw new IOException("Gateway username or password was rejected after SSH password for " + target + "."
                        + " | response: " + summarizeResponseForLog(gatewayReady, userServer, pwServer));
            }
            if (isTimeoutResponse(gatewayReady)) {
                throw new IOException("Gateway menu did not appear after SSH password for " + target + ".");
            }
            if (hasInteractivePromptToken(gatewayReady)) {
                String promptToken = extractPromptToken(gatewayReady);
                throw new IOException("SSH session reached shell prompt " + promptToken
                        + " before gateway menu for " + target + "."
                        + " A shell-side command may be required after SSH login."
                        + " | response: " + summarizeResponseForLog(gatewayReady, userServer, pwServer));
            }

            throw new IOException("Gateway menu state could not be confirmed after SSH password for " + target + "."
                    + " | response: " + summarizeResponseForLog(gatewayReady, userServer, pwServer));
        }

        private void resetGatewayConnection() {
            try {
                if (out != null) {
                    out.flush();
                    out.close();
                }
            } catch (Exception ignore) {
            }
            out = null;

            try {
                if (in != null) {
                    in.close();
                }
            } catch (Exception ignore) {
            }
            in = null;

            try {
                if (telnet != null && telnet.isConnected()) {
                    telnet.disconnect();
                }
            } catch (Exception ignore) {
            }

            try {
                if (sshChannel != null && sshChannel.isConnected()) {
                    sshChannel.disconnect();
                }
            } catch (Exception ignore) {
            }
            sshChannel = null;

            try {
                if (sshSession != null && sshSession.isConnected()) {
                    sshSession.disconnect();
                }
            } catch (Exception ignore) {
            }
            sshSession = null;
        }

        private void write(String value) {
            if (out == null) {
                return;
            }
            if (sshSession != null && sshSession.isConnected()) {
                out.print(normalizeSshInteractiveInput(value));
            } else {
                out.println(value == null ? "" : value);
            }
            out.flush();
        }

        private void writeNoShow(String value) {
            write(value);
        }

        private String readUntil(String pattern) {
            return readUntilInternal(new String[]{pattern}, true);
        }

        private String readUntilAny(String... patterns) {
            return readUntilInternal(patterns, true);
        }

        private String readUntilPromptOnly(String... patterns) {
            return readUntilInternal(patterns, false);
        }

        private String readUntilPromptOnlyLarge(String... patterns) {
            if (Boolean.parseBoolean(System.getProperty("true.log.bufferedRead", "true"))) {
                return readBufferedCommandResponse(patterns);
            }
            return readUntilInternal(patterns, false, 2_000_000, lastPromptToken);
        }

        /** Read command output in blocks, retaining unread bytes after the prompt.
         * Login readers and the scheduled collector keep their existing paths. */
        private String readBufferedCommandResponse(String[] patterns) {
            try {
                if (in == null) return "";
                if (!(in instanceof java.io.PushbackInputStream)) {
                    in = new java.io.PushbackInputStream(in, 8192);
                }
                java.io.PushbackInputStream input = (java.io.PushbackInputStream) in;
                byte[] block = new byte[8192];
                StringBuilder response = new StringBuilder(8192);
                LiveReadWindow window = new LiveReadWindow(READ_MATCH_WINDOW_CHARS);
                String established = lastPromptToken;
                boolean exactPrompt = hasUsableEstablishedPrompt(established);
                String expected = normalizeEstablishedPrompt(established);
                String[] safePatterns = patterns == null ? new String[0] : patterns;
                String[] normalizedPatterns = normalizePatterns(safePatterns);
                long lastData = System.currentTimeMillis();
                while (true) {
                    int available = input.available();
                    if (available <= 0) {
                        if (System.currentTimeMillis() - lastData > SOCKET_TIMEOUT_MS) return "[TIMEOUT-READ]";
                        sleepQuietly(25);
                        continue;
                    }
                    int length = input.read(block, 0, Math.min(block.length, available));
                    if (length < 0) return "";
                    if (length == 0) continue;
                    lastData = System.currentTimeMillis();
                    recordLiveProgressActivity();
                    for (int i = 0; i < length; i++) {
                        char ch = (char) (block[i] & 255);
                        response.append(ch);
                        window.append(ch);
                        // Prompt tokens can only complete at these terminators.
                        // Avoid regex/string scans on ordinary interface output.
                        if (ch == '#' || ch == '>' || ch == ']') {
                            StringBuilder tail = window.snapshot();
                            String prompt = extractPromptToken(tail);
                            boolean matched = exactPrompt
                                    ? !prompt.isEmpty() && normalizeEstablishedPrompt(prompt).equals(expected)
                                    : matchesAnyPattern(tail, prompt, safePatterns, normalizedPatterns);
                            if (matched && established.indexOf('@') >= 0) {
                                int start = tail.lastIndexOf(prompt);
                                matched = start > 0 && tail.charAt(start - 1) == '\n';
                            }
                            if (matched) {
                                // The next command must still see bytes read ahead
                                // in this block, including CR/LF and trailing output.
                                input.unread(block, i + 1, length - i - 1);
                                String data = response.toString();
                                lastPromptToken = extractPromptToken(data);
                                return data;
                            }
                        }
                        // Every supported pagination form contains "more" and
                        // finishes with '-' or '?'. Preserve the existing matcher
                        // and send the space at the same first complete marker.
                        if ((ch == '-' || ch == '?') && window.hasMore()) {
                            StringBuilder tail = window.snapshot();
                            if (containsPaginationMarker(tail)) {
                                sendPaginationSpace(out, tail);
                                if (out != null) window.clear();
                            }
                        }
                        // Preserve the legacy transcript retention bound exactly.
                        if (response.length() > 2_000_000) response.delete(0, response.length() - 1_500_000);
                    }
                }
            } catch (Exception failure) {
                return "[TIMEOUT-READ]";
            }
        }

        /** Constant-time sliding tail; no 4 KB array shift for every input byte. */
        private static final class LiveReadWindow {
            private final char[] data;
            private int start, size, moreCount;
            LiveReadWindow(int capacity) { data = new char[capacity]; }
            private char at(int offset) { return data[(start + offset) % data.length]; }
            private boolean moreAt(int offset) {
                return at(offset) == 'm' && at(offset + 1) == 'o'
                        && at(offset + 2) == 'r' && at(offset + 3) == 'e';
            }
            void append(char ch) {
                if (size == data.length) {
                    if (moreAt(0)) moreCount--;
                    start = (start + 1) % data.length;
                    size--;
                }
                data[(start + size) % data.length] = Character.toLowerCase(ch);
                size++;
                if (size >= 4 && moreAt(size - 4)) moreCount++;
            }
            boolean hasMore() { return moreCount > 0; }
            void clear() { start = size = moreCount = 0; }
            StringBuilder snapshot() {
                StringBuilder result = new StringBuilder(size);
                for (int i = 0; i < size; i++) result.append(at(i));
                return result;
            }
        }

        private String readUntilInternal(String[] patterns, boolean stopOnAuthPrompt) {
            return readUntilInternal(patterns, stopOnAuthPrompt, 12000);
        }

        private String readUntilInternal(String[] patterns, boolean stopOnAuthPrompt, int maxBufferChars) {
            return readUntilInternal(patterns, stopOnAuthPrompt, maxBufferChars, "");
        }

        private String readUntilInternal(String[] patterns, boolean stopOnAuthPrompt, int maxBufferChars,
                String establishedPrompt) {
            try {
                StringBuilder sb = new StringBuilder(4096);
                StringBuilder lowerTail = new StringBuilder(256);
                long lastData = System.currentTimeMillis();
                String[] safePatterns = patterns == null ? new String[0] : patterns;
                String[] normalizedPatterns = normalizePatterns(safePatterns);
                while (true) {
                    if (in == null) {
                        break;
                    }
                    if (in.available() <= 0) {
                        if (System.currentTimeMillis() - lastData > SOCKET_TIMEOUT_MS) {
                            return "[TIMEOUT-READ]";
                        }
                        sleepQuietly(25);
                        continue;
                    }

                    int c = in.read();
                    if (c == -1) {
                        break;
                    }
                    recordLiveProgressActivity();
                    char ch = (char) c;
                    sb.append(ch);
                    appendLowerTail(lowerTail, ch, READ_MATCH_WINDOW_CHARS);
                    lastData = System.currentTimeMillis();

                    if (shouldInspectReadBuffer(ch, sb.length())) {
                        String promptToken = extractPromptToken(lowerTail);
                        boolean promptMatched = hasUsableEstablishedPrompt(establishedPrompt)
                                ? matchesEstablishedPrompt(promptToken, establishedPrompt)
                                : matchesAnyPattern(lowerTail, promptToken, safePatterns, normalizedPatterns);
                        // Junos redraws its prompt while echoing a command. A
                        // carriage-return redraw is not the final CLI prompt;
                        // the completed response ends with a prompt on a new
                        // line. Without this check live probes advance before
                        // optics or extensive output has even started.
                        if (promptMatched && establishedPrompt.indexOf('@') >= 0) {
                            int start = lowerTail.lastIndexOf(promptToken);
                            promptMatched = start > 0 && lowerTail.charAt(start - 1) == '\n';
                        }
                        if (promptMatched) {
                            String data = sb.toString();
                            lastPromptToken = extractPromptToken(data);
                            return data;
                        }

                        if (containsPaginationMarker(lowerTail)) {
                            sendPaginationSpace(out, lowerTail);
                        }

                        if (stopOnAuthPrompt && containsAny(lowerTail, READ_AUTH_PROMPTS)) {
                            String data = sb.toString();
                            lastPromptToken = extractPromptToken(data);
                            return data;
                        }
                    }

                    int safeMaxBufferChars = Math.max(12000, maxBufferChars);
                    if (sb.length() > safeMaxBufferChars) {
                        sb.delete(0, sb.length() - (safeMaxBufferChars * 3 / 4));
                    }
                }
            } catch (Exception e) {
                return "[TIMEOUT-READ]";
            }
            return "";
        }

        private static boolean hasUsableEstablishedPrompt(String prompt) {
            return normalizeEstablishedPrompt(prompt).matches(".*[a-z0-9].*");
        }

        private static boolean matchesEstablishedPrompt(String candidate, String expected) {
            String normalizedCandidate = normalizeEstablishedPrompt(candidate);
            String normalizedExpected = normalizeEstablishedPrompt(expected);
            return !normalizedCandidate.isEmpty() && normalizedCandidate.equals(normalizedExpected);
        }

        private static String normalizeEstablishedPrompt(String prompt) {
            String value = stripHuaweiHrpPrefix(cleanPromptToken(prompt)).toLowerCase(Locale.ROOT);
            while (value.startsWith("*")) value = value.substring(1);
            if (value.matches("^[ab]:.+[>#]$")) value = value.substring(2);
            return value;
        }

        private String readPreLoginBanner(int totalTimeoutMs) {
            StringBuilder sb = new StringBuilder(4096);
            StringBuilder lowerTail = new StringBuilder(256);
            long start = System.currentTimeMillis();

            try {
                while (System.currentTimeMillis() - start < totalTimeoutMs) {
                    try {
                        if (in == null) {
                            break;
                        }
                        if (in.available() <= 0) {
                            sleepQuietly(25);
                            continue;
                        }

                        int c = in.read();
                        if (c == -1) {
                            break;
                        }

                        char ch = (char) c;
                        sb.append(ch);
                        appendLowerTail(lowerTail, ch, READ_MATCH_WINDOW_CHARS);

                        if (shouldInspectReadBuffer(ch, sb.length())) {
                            if (containsAny(lowerTail, PRELOGIN_STOP_TOKENS)
                                    || containsPreLoginReadyPrompt(sb)) {
                                return sb.toString();
                            }
                        }

                        if (sb.length() > 12000) {
                            sb.delete(0, sb.length() - 8000);
                        }
                    } catch (java.net.SocketTimeoutException ignored) {
                    }
                }
            } catch (Exception ignored) {
            }
            return sb.toString();
        }

        private String waitForPostPasswordPrompt(String username, String password) {
            String firstRead = readPostPasswordResponse();
            if (firstRead == null || firstRead.isEmpty()) {
                return firstRead;
            }
            if (!containsAuthPromptText(firstRead) || hasInteractivePromptToken(firstRead)
                    || containsLoginFailureText(firstRead) || CllsFallback.hardStop(firstRead)) {
                return firstRead;
            }

            String combined = firstRead;
            // Personal Live/TrueLogs accounts never borrow scheduled backups or
            // blindly resend a rejected password. Their job owns retry policy.
            String secondRead = readPostPasswordResponse();
            if (secondRead == null || secondRead.isEmpty()) {
                return combined;
            }
            return combined + secondRead;
        }

        private String readPostPasswordResponse() {
            String response = readLoginResponse(in, out, NODE_AUTH_TIMEOUT_MS, true,
                    () -> writeNoShow("N"), ">", "#");
            lastPromptToken = extractPromptToken(response);
            return response;
        }

        private String readNodeAuthentication(String... patterns) {
            String response = readNodeLoginResponse(in, out, NODE_AUTH_TIMEOUT_MS, patterns);
            lastPromptToken = extractPromptToken(response);
            return response;
        }

        @Override
        public void close() throws IOException {
            resetGatewayConnection();
            if (controlBackupLease != null) { controlBackupLease.close(); controlBackupLease = null; }
        }
    }

    private String connectGateway(String server, String userServer, String pwServer) throws Exception {
        GatewayEndpoint requestedEndpoint = parseGatewayEndpoint(server);
        String connectionInfo = requestedEndpoint.displayTarget();
        logwork("[INFO] Gateway transport request: " + connectionInfo + "\n");
        System.out.println("[INFO] Gateway transport request: " + connectionInfo);

        List<GatewayEndpoint> candidates = buildGatewayCandidates(requestedEndpoint);
        List<String> errors = new ArrayList<>();

        for (GatewayEndpoint candidate : candidates) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Gateway connection interrupted");
            logwork("[INFO] Gateway attempt: " + candidate.displayTarget() + "\n");
            System.out.println("[INFO] Gateway attempt: " + candidate.displayTarget());
            try {
                String gatewayReady;
                if (candidate.protocol == GatewayProtocol.SSH) {
                    gatewayReady = connectSshGateway(candidate, userServer, pwServer);
                } else {
                    gatewayReady = connectTelnetGateway(candidate, userServer, pwServer);
                }
                gatewayEndpoint = candidate;
                logwork("[INFO] Gateway selected: " + candidate.displayTarget() + "\n");
                System.out.println("[INFO] Gateway selected: " + candidate.displayTarget());
                return gatewayReady;
            } catch (Exception e) {
                String summary = summarizeGatewayAttemptError(e);
                errors.add(candidate.displayTarget() + " -> " + summary);
                logwork("[WARN] Gateway attempt failed: " + candidate.displayTarget() + " -> " + summary + "\n");
                System.out.println("[WARN] Gateway attempt failed: " + candidate.displayTarget() + " -> " + summary);
                resetGatewayConnection();
            }
        }

        throw new IOException(buildGatewayFailureMessage(requestedEndpoint, errors));
    }

    private String connectTelnetGateway(GatewayEndpoint endpoint, String userServer, String pwServer) throws Exception {
        telnet.setConnectTimeout(CONNECT_TIMEOUT_MS);
        telnet.connect(endpoint.host, endpoint.port);
        if (telnet == null || !telnet.isConnected()) {
            throw new ConnectException("Telnet connection not established properly for " + endpoint.displayTarget());
        }

        int baseTimeout = SOCKET_TIMEOUT_MS;
        try {
            telnet.setSoTimeout(baseTimeout);
            logwork("[INFO] Fixed Socket Timeout = " + baseTimeout + " ms\n");
        } catch (Exception e) {
            logwork("[WARN] Failed to set socket timeout: " + e + "\n");
        }

        in = telnet.getInputStream();
        out = new PrintStream(telnet.getOutputStream(), true);
        if (in == null || out == null) {
            throw new IOException("Telnet streams not initialized for " + endpoint.displayTarget());
        }

        String loginPrompt = readUntil("login: ");
        if (isTimeoutResponse(loginPrompt)) {
            logwork("[RETRY] Retrying gateway login prompt for " + endpoint.displayTarget() + "\n");
            loginPrompt = readUntil("login: ");
        }
        if (isTimeoutResponse(loginPrompt)) {
            throw new IOException("Gateway login prompt did not appear for " + endpoint.displayTarget());
        }

        write_NoShow(userServer);
        String passwordPrompt = readUntil("Password: ");
        if (isTimeoutResponse(passwordPrompt)) {
            throw new IOException("Gateway password prompt did not appear for " + endpoint.displayTarget());
        }

        write_NoShow(pwServer);
        return readUntilPromptOnly(GATEWAY_READY_PATTERNS);
    }

    private String connectSshGateway(GatewayEndpoint endpoint, String userServer, String pwServer) throws Exception {
        List<String> authErrors = new ArrayList<>();
        Exception lastFailure = null;

        for (SshAuthMode authMode : SSH_AUTH_MODES) {
            beginSshTrace();
            try {
                SshConnectionHandles handles = openSshGatewayAttempt(endpoint, userServer, pwServer, authMode);
                sshSession = handles.session;
                sshChannel = handles.channel;
                in = handles.inputStream;
                out = handles.outputStream;

                if (in == null || out == null) {
                    throw new IOException("SSH shell streams not initialized for " + endpoint.displayTarget());
                }

                String traceSummary = endSshTrace();
                String authInfo = "[INFO] SSH auth selected: " + authMode.label
                        + (traceSummary.isEmpty() ? "" : " | " + traceSummary);
                logwork(authInfo + "\n");
                System.out.println(authInfo);
                return waitForSshGatewayMenu(endpoint, userServer, pwServer);
            } catch (Exception e) {
                String traceSummary = endSshTrace();
                authErrors.add(formatSshAttemptError(authMode, e, traceSummary));
                lastFailure = e;
                resetGatewayConnection();
            }
        }

        throw new JSchException("SSH auth failed for " + endpoint.displayTarget() + ": "
                + String.join(" | ", authErrors), lastFailure);
    }

    private String waitForSshGatewayMenu(GatewayEndpoint endpoint, String userServer, String pwServer) throws Exception {
        StringBuilder transcript = new StringBuilder();
        String firstResponse = "";

        for (int attempt = 0; attempt < 2; attempt++) {
            write_NoShow("");
            String response = readSshBootstrapResponse(in, out, SOCKET_TIMEOUT_MS,
                    GATEWAY_READY_PATTERNS);
            appendResponseChunk(transcript, response);
            if (response != null && !response.isEmpty() && !isTimeoutResponse(response)) {
                firstResponse = response;
                break;
            }
        }

        if (firstResponse == null || firstResponse.isEmpty() || isTimeoutResponse(firstResponse)) {
            throw new IOException("Gateway menu or login prompt did not appear after SSH login for "
                    + endpoint.displayTarget() + ".");
        }

        if (containsGatewayMenuPrompt(firstResponse)) {
            return transcript.toString();
        }

        if (containsLoginFailureText(firstResponse)) {
            throw new IOException("Gateway username or password was rejected after SSH login for "
                    + endpoint.displayTarget() + "."
                    + " | response: " + summarizeResponseForLog(firstResponse, userServer, pwServer));
        }

        if (containsGatewayAuthPromptText(firstResponse)) {
            return finishSshGatewayAuthPrompt(endpoint, userServer, pwServer, transcript, firstResponse);
        }

        if (hasInteractivePromptToken(firstResponse)) {
            String promptToken = extractPromptToken(firstResponse);
            throw new IOException("SSH session reached shell prompt " + promptToken
                    + " before gateway menu for " + endpoint.displayTarget() + "."
                    + " A shell-side command may be required after SSH login."
                    + " | response: " + summarizeResponseForLog(firstResponse, userServer, pwServer));
        }

        throw new IOException("Gateway menu state could not be determined after SSH login for "
                + endpoint.displayTarget() + "."
                + " | response: " + summarizeResponseForLog(firstResponse, userServer, pwServer));
    }

    private String finishSshGatewayAuthPrompt(GatewayEndpoint endpoint, String userServer, String pwServer,
            StringBuilder transcript, String firstResponse) throws Exception {
        String low = firstResponse == null ? "" : firstResponse.toLowerCase(Locale.ROOT);

        if (low.contains("login incorrect") || containsGatewayUsernamePrompt(firstResponse)) {
            if (userServer == null || userServer.trim().isEmpty()) {
                throw new IOException("Gateway asked for username after SSH login for "
                        + endpoint.displayTarget() + " but User_server is empty.");
            }
            write_NoShow(userServer);
            String passwordPrompt = readSshBootstrapResponse(in, out, SOCKET_TIMEOUT_MS, "ssword:");
            appendResponseChunk(transcript, passwordPrompt);

            if (containsLoginFailureText(passwordPrompt)) {
                throw new IOException("Gateway username or password was rejected after SSH username for "
                        + endpoint.displayTarget() + "."
                        + " | response: " + summarizeResponseForLog(passwordPrompt, userServer, pwServer));
            }
            if (isTimeoutResponse(passwordPrompt)) {
                throw new IOException("Gateway password prompt did not appear after SSH username for "
                        + endpoint.displayTarget() + ".");
            }

            String passwordPromptLow = passwordPrompt == null ? "" : passwordPrompt.toLowerCase(Locale.ROOT);
            if (containsGatewayAuthPromptText(passwordPrompt)
                    && passwordPromptLow.indexOf("password:") < 0
                    && passwordPromptLow.indexOf("ssword:") < 0) {
                throw new IOException("Gateway username or password was rejected after SSH username for "
                        + endpoint.displayTarget() + "."
                        + " | response: " + summarizeResponseForLog(passwordPrompt, userServer, pwServer));
            }
        } else if (containsGatewayPasswordPrompt(firstResponse)) {
            // Gateway is already waiting for the password, continue below.
        } else {
            throw new IOException("Unexpected gateway login state after SSH login for "
                    + endpoint.displayTarget() + "."
                    + " | response: " + summarizeResponseForLog(firstResponse, userServer, pwServer));
        }

        if (pwServer == null || pwServer.trim().isEmpty()) {
            throw new IOException("Gateway asked for password after SSH login for "
                    + endpoint.displayTarget() + " but PW_server is empty.");
        }

        write_NoShow(pwServer);
        String gatewayReady = readSshBootstrapResponse(in, out, SOCKET_TIMEOUT_MS,
                GATEWAY_READY_PATTERNS);
        appendResponseChunk(transcript, gatewayReady);

        if (containsGatewayMenuPrompt(gatewayReady)) {
            return transcript.toString();
        }
        if (containsLoginFailureText(gatewayReady)
                || (containsGatewayAuthPromptText(gatewayReady) && !containsGatewayMenuPrompt(gatewayReady))) {
            throw new IOException("Gateway username or password was rejected after SSH password for "
                    + endpoint.displayTarget() + "."
                    + " | response: " + summarizeResponseForLog(gatewayReady, userServer, pwServer));
        }
        if (isTimeoutResponse(gatewayReady)) {
            throw new IOException("Gateway menu did not appear after SSH password for "
                    + endpoint.displayTarget() + ".");
        }
        if (hasInteractivePromptToken(gatewayReady)) {
            String promptToken = extractPromptToken(gatewayReady);
            throw new IOException("SSH session reached shell prompt " + promptToken
                    + " before gateway menu for " + endpoint.displayTarget() + "."
                    + " A shell-side command may be required after SSH login."
                    + " | response: " + summarizeResponseForLog(gatewayReady, userServer, pwServer));
        }

        throw new IOException("Gateway menu state could not be confirmed after SSH password for "
                + endpoint.displayTarget() + "."
                + " | response: " + summarizeResponseForLog(gatewayReady, userServer, pwServer));
    }

    private void resetGatewayConnection() {
        try {
            if (out != null) {
                out.flush();
                out.close();
            }
        } catch (Exception ignore) {
        }
        out = null;

        try {
            if (in != null) {
                in.close();
            }
        } catch (Exception ignore) {
        }
        in = null;

        try {
            if (telnet != null && telnet.isConnected()) {
                telnet.disconnect();
            }
        } catch (Exception ignore) {
        }

        try {
            if (sshChannel != null && sshChannel.isConnected()) {
                sshChannel.disconnect();
            }
        } catch (Exception ignore) {
        }
        sshChannel = null;

        try {
            if (sshSession != null && sshSession.isConnected()) {
                sshSession.disconnect();
            }
        } catch (Exception ignore) {
        }
        sshSession = null;
    }

    public Telnet_Multi(String server, String User_server, String PW_server, String Loopback, String User_CLLS, String PW_CLLS, String cmdSet, String Device, int Num_row, String User_L2, String PW_L2) {
        final String configuredCmdSet = cmdSet;
        NodeCollectionLease nodeLease = null;
        //   background monitor  ()
        startWrongVendorMonitor(new PathFile());
        startCommandCompletionMonitor(new PathFile());
        startConnectionFailMonitor(new PathFile());
        this.Loopback = Loopback;   //   IP node
        this.gatewayServerAddress = safeTrim(server);
        this.gatewayUsername = User_server == null ? "" : User_server;
        this.gatewayPassword = PW_server == null ? "" : PW_server;
        this.nodeUsername = User_CLLS == null ? "" : User_CLLS;
        this.nodePassword = PW_CLLS == null ? "" : PW_CLLS;
        this.l2Username = User_L2 == null ? "" : User_L2;
        this.l2Password = PW_L2 == null ? "" : PW_L2;
        this.sessionFailureRecorded = false;
        this.retryableNetworkFailureRecorded = false;
        try {
            //  - Telnet  Semaphore

            nodeLease = NodeCollectionLease.acquire(new File(FileInput.getLog()).toPath(),
                    Loopback, BotGetLog_TrueCorp::isShutdownRequested);

            //  START log  - Node
            String startTime = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
            logwork("[START] " + Loopback + " (" + Device + ", " + cmdSet + ") at " + startTime + "\n");
            System.out.println("[START] " + Loopback + " (" + Device + ", " + cmdSet + ") at " + startTime);

            String cmd = "";
            String[] command = new String[100];
            int r = reloadCommandsFromExcel(FileInput, cmdSet, command);
            if (r == 0) {
                logwork("[ERROR] No commands found for cmdSet: " + cmdSet + "\n");
                Connection_failed(Num_row, Loopback, Device, cmdSet, "_[CmdSet missing]");
                return;
            }

            File completedEquivalentLog = findEquivalentCompletedLog(Loopback, Device, cmdSet, Num_row);
            if (completedEquivalentLog != null) {
                recordVendorAdjustmentFromVerifiedLog(completedEquivalentLog,
                        Num_row, Loopback, Device, configuredCmdSet, cmdSet);
                String skipMsg = String.format("[SKIP] Completed equivalent log already exists for %s (%s) [%s] -> %s",
                        Device, Loopback, cmdSet, completedEquivalentLog.getName());
                System.out.println(skipMsg);
                logwork(skipMsg + "\n");
                return;
            }

            String gatewayReady = connectGateway(server, User_server, PW_server);
            if (gatewayReady != null && !gatewayReady.isEmpty()) {
                LOG.append(gatewayReady);
            }
            writeLoopBack(Loopback);

            // ===================== AUTO Vendor detect (after enter Loopback, before user/pass) =====================
            String preLoginOut = readPreLoginBanner(12000); // 12s  ()
            if (preLoginOut != null && !preLoginOut.isEmpty()) {
                LOG.append(preLoginOut);
            }
            // System.out.println(preLoginOut);
            //  normalize  lower-case  banner 
            String beforeCmdSet = cmdSet;
            boolean preLoginNokia = preLoginOut != null && preLoginOut.toLowerCase().contains("ogin:");
            String fallbackVendor = extractVendorPrefix(beforeCmdSet);
            String vendor = preLoginNokia ? fallbackVendor : detectVendorFromText(preLoginOut, fallbackVendor);
            if (!HuaweiInterfaceCommands.permitsVendor(configuredCmdSet, vendor)) {
                logwork("[SKIP] HW-Interface is Huawei-only; detected " + vendor + "\n");
                disconnect();
                return;
            }
            cmdSet = vendor + beforeCmdSet.substring(beforeCmdSet.indexOf("-"));

            //   Auto Vendor Detect  vendor ( N-PTP -> HW-PTP)  reload command  Excel  cmdSet 
            if (!cmdSet.equalsIgnoreCase(beforeCmdSet)) {
                try {
                    String[] newCommand = new String[100];
                    int newR = reloadCommandsFromExcel(FileInput, cmdSet, newCommand);

                    if (newR > 0) {
                        command = newCommand;
                        r = newR;
                        logwork("[INFO] Auto vendor detect adjusted cmdSet: " + beforeCmdSet + " -> " + cmdSet
                                + " (reloaded commands rows=" + r + ")\n");
                        System.out.println("[INFO] Auto vendor detect adjusted cmdSet: " + beforeCmdSet + " -> " + cmdSet
                                + " (reloaded commands rows=" + r + ")");
                        TrueDeviceInventoryUpdater.recordVendorAdjustment(Num_row, Loopback, Device, beforeCmdSet, cmdSet);
                    } else {
                        logwork("[WARN] Auto vendor detect adjusted cmdSet: " + beforeCmdSet + " -> " + cmdSet
                                + " but no cmdSet column found; keep original command list\n");
                        System.out.println("[WARN] Auto vendor detect adjusted cmdSet: " + beforeCmdSet + " -> " + cmdSet
                                + " but no cmdSet column found; keep original command list");
                    }
                } catch (Exception e) {
                    logwork("[WARN] Failed to reload commands after vendor detect: " + e + "\n");
                }
            }

            // ===============================================================================================
            File completedEquivalentLogAfterVendor = findEquivalentCompletedLog(Loopback, Device, cmdSet, Num_row);
            if (completedEquivalentLogAfterVendor != null) {
                recordVendorAdjustmentFromVerifiedLog(completedEquivalentLogAfterVendor,
                        Num_row, Loopback, Device, configuredCmdSet, cmdSet);
                String skipMsg = String.format("[SKIP] Completed equivalent log already exists after vendor adjust for %s (%s) [%s] -> %s",
                        Device, Loopback, cmdSet, completedEquivalentLogAfterVendor.getName());
                System.out.println(skipMsg);
                logwork(skipMsg + "\n");
                disconnect();
                return;
            }

            // ===============================================================================================
//   SAM gateway  (Connection timed out)
            if (isTransportFailureBeforeAuthPrompt(preLoginOut)) {
                System.out.println("[ERROR] SAM-BB connection to node timed out: " + Loopback);
                logwork("[ERROR] SAM-BB connection to node failed before login prompt: " + Loopback
                        + " | response: " + summarizeResponseForLog(preLoginOut) + "\n");
                Connection_failed(Num_row, Loopback, Device, cmdSet,
                        "_[" + NO_LOGIN_PROMPT_REASON + " - connection timed out]");
                disconnect();
                return; //   constructor --
            }

            while (true) {
                nodeLoginCredentialSubmitted = false;
                char loginVendorFamily = preLoginNokia ? 'N' : (cmdSet.charAt(0) == 'N' ? 'H' : cmdSet.charAt(0));
                boolean sshNodeLoginFlow = isSshGatewayConnection()
                        && (cmdSet.charAt(0) == 'H' || cmdSet.charAt(0) == 'N' || cmdSet.charAt(0) == 'Z');

                if (sshNodeLoginFlow) {
                    String resp = completeSshNodeLogin(Loopback, Device, cmdSet, preLoginOut, User_CLLS, PW_CLLS);
                    resp = tryOptionalCllsBackup(resp, Device, cmdSet);
                    User_CLLS = this.nodeUsername;
                    PW_CLLS = this.nodePassword;
                    appendLoginTranscriptDelta(LOG, preLoginOut, resp);
                    if (CllsFallback.authenticationBlocked(resp)) {
                        Connection_failed(Num_row, Loopback, Device, cmdSet, "_[Auth failed - account or IP blocked]");
                        failedAfterPassword = true;
                        disconnect();
                        return;
                    }
                    if (resp == null || resp.isEmpty()
                            || CllsFallback.hardStop(resp)
                            || resp.contains("[TIMEOUT-READ]")
                            || resp.contains("[TIMEOUT]")
                            || !hasNodeLoginSignal(resp)
                            || containsTransportFailureText(resp)) {
                        System.out.println("[ERROR] SSH node login did not return a usable response at " + Loopback);
                        logwork("[ERROR] SSH node login did not return a usable response at " + Loopback
                                + " | response: " + summarizeResponseForLog(resp, User_CLLS, PW_CLLS) + "\n");
                        boolean loginPromptSeen = containsAuthPromptText(preLoginOut)
                                || containsAuthPromptText(resp);
                        Connection_failed(Num_row, Loopback, Device, cmdSet,
                                loginPromptSeen
                                        ? "_[Connection failed after login prompt]"
                                        : "_[" + NO_LOGIN_PROMPT_REASON + "]");
                        failedAfterPassword = true;
                        disconnect();
                        return;
                    }
                    if (containsLoginFailureText(resp)
                            || (containsAuthPromptText(resp) && !hasInteractivePromptToken(resp))) {
                        System.out.println("\n[ERROR] Username or password rejected at " + Loopback);
                        logwork("\n[ERROR] Username or password rejected at " + Loopback
                                + " | response: " + summarizeResponseForLog(resp, User_CLLS, PW_CLLS) + "\n");
                        Connection_failed(Num_row, Loopback, Device, cmdSet, "_[Auth failed - username or password rejected]");
                        failedAfterPassword = true;
                        disconnect();
                        return;
                    }

                    String detectedVendorAfterPassword = detectVendorFromPrompt(resp, extractVendorPrefix(cmdSet), preLoginNokia);
                    if (!HuaweiInterfaceCommands.permitsVendor(configuredCmdSet, detectedVendorAfterPassword)) {
                        logwork("[SKIP] HW-Interface is Huawei-only; detected " + detectedVendorAfterPassword + "\n");
                        disconnect();
                        return;
                    }
                    if (cmdSet.indexOf("-") > 0) {
                        String adjustedCmdSet = detectedVendorAfterPassword + cmdSet.substring(cmdSet.indexOf("-"));
                        if (!adjustedCmdSet.equalsIgnoreCase(cmdSet)) {
                            int newR = reloadCommandsFromExcel(FileInput, adjustedCmdSet, command);
                            if (newR > 0) {
                                logwork("[INFO] Prompt vendor detect adjusted cmdSet: " + cmdSet + " -> " + adjustedCmdSet
                                        + " (reloaded commands rows=" + newR + ")\n");
                                System.out.println("[INFO] Prompt vendor detect adjusted cmdSet: " + cmdSet + " -> " + adjustedCmdSet
                                        + " (reloaded commands rows=" + newR + ")");
                                TrueDeviceInventoryUpdater.recordVendorAdjustment(
                                        Num_row, Loopback, Device, cmdSet, adjustedCmdSet);
                                cmdSet = adjustedCmdSet;
                                r = newR;
                            } else {
                                logwork("[WARN] Prompt vendor detect adjusted cmdSet: " + cmdSet + " -> " + adjustedCmdSet
                                        + " but no cmdSet column found; keep original command list\n");
                                System.out.println("[WARN] Prompt vendor detect adjusted cmdSet: " + cmdSet + " -> " + adjustedCmdSet
                                        + " but no cmdSet column found; keep original command list");
                                cmdSet = adjustedCmdSet;
                            }
                        }
                    }

                    updateRuntimeDeviceNameFromResponse(resp, Device, cmdSet);

                    recordVerifiedCllsSuccess(resp, Device, cmdSet);
                    if (!checkEnvCommand(cmdSet, Loopback, Device, Num_row, resp)) {
                        return;
                    }
                } else if (loginVendorFamily == 'H' || loginVendorFamily == 'Z') {
                    sleepQuietly(randomDelayMs(
                            LOGIN_PROMPT_DELAY_BASE_MS,
                            LOGIN_PROMPT_DELAY_JITTER_MS));

                    if (!checkVendorLoginPrompt("Username:", "ogin:", "H/Z", Loopback, Device, cmdSet,
                            Num_row, LOG, preLoginOut, false)) {
                        return;
                    }
                    writeNodeLoginCredential(User_CLLS);
                } else if (loginVendorFamily == 'N') {
                    sleepQuietly(randomDelayMs(
                            LOGIN_PROMPT_DELAY_BASE_MS,
                            LOGIN_PROMPT_DELAY_JITTER_MS));

                    if (!checkVendorLoginPrompt("ogin:", "Username:", "N", Loopback, Device, cmdSet,
                            Num_row, LOG, preLoginOut, false)) {
                        return;
                    }
                    writeNodeLoginCredential(User_CLLS);
                } else if (cmdSet.charAt(0) == 'J') {
                    LOG.append(Checklogin("ogin:"));
                    if (LOG.toString().contains("Login_failed")) {
                        Connection_failed(Num_row, Loopback, Device, cmdSet,
                                "_[" + NO_LOGIN_PROMPT_REASON + "]");
                        break;
                    }
                    writeNodeLoginCredential(User_CLLS);
                } else if (cmdSet.charAt(0) == 'O') {
                    LOG.append(Checklogin(":"));
                    if (LOG.toString().contains("Login_failed")) {
                        Connection_failed(Num_row, Loopback, Device, cmdSet,
                                "_[" + NO_LOGIN_PROMPT_REASON + "]");
                        break;
                    }
                    writeNodeLoginCredential(User_CLLS);
                } else if (cmdSet.charAt(0) == 'L') {
                    LOG.append(Checklogin("Username:"));
                    if (LOG.toString().contains("Login_failed")) {
                        Connection_failed(Num_row, Loopback, Device, cmdSet,
                                "_[" + NO_LOGIN_PROMPT_REASON + "]");
                        break;
                    }
                    write_NoShow(User_L2);
                }
                String earlyCllsResponse = null;
                if (!sshNodeLoginFlow) {
                    if (cmdSet.charAt(0) == 'L') {
                        LOG.append(readUntil("ssword:"));
                        write_NoShow(PW_L2);
                    } else if (cmdSet.charAt(0) == 'O') {
                        LOG.append(readUntil(":"));
                        writeNodeLoginCredential(PW_CLLS);
                    } else {
                        String passwordPrompt = readUntil("ssword:");
                        LOG.append(passwordPrompt);
                        if (CllsFallback.retryableRejection(passwordPrompt)) {
                            earlyCllsResponse = tryOptionalCllsBackup(passwordPrompt, Device, cmdSet);
                            User_CLLS = this.nodeUsername;
                            PW_CLLS = this.nodePassword;
                        }
                        if (earlyCllsResponse == null
                                && (cmdSet.charAt(0) == 'H' || cmdSet.charAt(0) == 'N' || cmdSet.charAt(0) == 'Z')
                                && (isTimeoutResponse(passwordPrompt)
                                || containsTransportFailureText(passwordPrompt)
                                || !containsPasswordPromptText(passwordPrompt))) {
                            System.out.println("[ERROR] Node did not present a password prompt at " + Loopback);
                            logwork("[ERROR] Node did not present a password prompt at " + Loopback
                                    + " | response: " + summarizeResponseForLog(passwordPrompt, User_CLLS, PW_CLLS) + "\n");
                            Connection_failed(Num_row, Loopback, Device, cmdSet,
                                    "_[Connection failed after login prompt - no password prompt]");
                            failedAfterPassword = true;
                            disconnect();
                            return;
                        }
                        if (earlyCllsResponse == null) writeNodeLoginCredential(PW_CLLS);
                    }
                    if (cmdSet.charAt(0) == 'J') {
                        String resp = earlyCllsResponse == null
                                ? tryOptionalCllsBackup(readUntil(">"), Device, cmdSet) : earlyCllsResponse;
                        User_CLLS = this.nodeUsername;
                        PW_CLLS = this.nodePassword;
                        LOG.append(resp);
                        if (resp == null
                                || CllsFallback.hardStop(resp)
                                || containsLoginFailureText(resp)
                                || !hasInteractivePromptToken(resp)
                                || resp.contains("[TIMEOUT-READ]")
                                || resp.contains("[TIMEOUT]")
                                || resp.contains("[TIMEOUT-READ-LIMIT]")) {

                            System.out.println("\n[ERROR] Login prompt detected but no response after password at " + Loopback);
                            logwork("\n[ERROR] Login prompt detected but no response after password at " + Loopback + "\n");

                            //  - Connection Failed
                            Connection_failed(Num_row, Loopback, Device, cmdSet,
                                    containsLoginFailureText(resp) || CllsFallback.authenticationBlocked(resp)
                                            || (containsAuthPromptText(resp) && !hasInteractivePromptToken(resp))
                                            ? "_[Auth failed - username or password rejected]"
                                            : "_[Connection failed - Timeout Limit]");
                            failedAfterPassword = true;
                            disconnect();
                            return;
                        }

                        if ("lldp-link_optic".equals(normalizeCmdSetFamily(cmdSet))
                                && !acceptJuniperLoginPrompt(resp, Device)) {
                            Connection_failed(Num_row, Loopback, Device, cmdSet,
                                    "_[Connection failed - unexpected Juniper node prompt]");
                            failedAfterPassword = true;
                            disconnect();
                            return;
                        }
                        recordVerifiedCllsSuccess(resp, Device, cmdSet);
                        write("");
                    } else if (cmdSet.charAt(0) == 'H' || cmdSet.charAt(0) == 'N' || cmdSet.charAt(0) == 'Z') {
                        String resp = earlyCllsResponse == null
                                ? tryOptionalCllsBackup(waitForPostPasswordPrompt(Loopback, User_CLLS, PW_CLLS), Device, cmdSet)
                                : earlyCllsResponse;
                        User_CLLS = this.nodeUsername;
                        PW_CLLS = this.nodePassword;
                        LOG.append(resp);
                        if (resp == null
                                || CllsFallback.hardStop(resp)
                                || resp.contains("[TIMEOUT-READ]")
                                || resp.contains("[TIMEOUT]")
                                || containsTransportFailureText(resp)
                                || containsLoginFailureText(resp)
                                || (containsAuthPromptText(resp) && !hasInteractivePromptToken(resp))) {
                            boolean invalidCredentials = containsLoginFailureText(resp) || CllsFallback.authenticationBlocked(resp)
                                    || (containsAuthPromptText(resp) && !hasInteractivePromptToken(resp));
                            if (invalidCredentials) {
                                System.out.println("\n[ERROR] Username or password rejected at " + Loopback);
                                logwork("\n[ERROR] Username or password rejected at " + Loopback
                                        + " | response: " + summarizeResponseForLog(resp, User_CLLS, PW_CLLS) + "\n");
                            } else {
                                System.out.println("\n[ERROR] Login prompt detected but no response after password at " + Loopback);
                                logwork("\n[ERROR] Login prompt detected but no response after password at " + Loopback + "\n");
                            }
                            Connection_failed(Num_row, Loopback, Device, cmdSet,
                                    invalidCredentials
                                            ? "_[Auth failed - username or password rejected]"
                                            : "_[Connection failed after password]");
                            failedAfterPassword = true;
                            disconnect();
                            return; //   constructor --  save log,  END
                        }

                        String detectedVendorAfterPassword = detectVendorFromPrompt(resp, extractVendorPrefix(cmdSet), preLoginNokia);
                        if (!HuaweiInterfaceCommands.permitsVendor(configuredCmdSet, detectedVendorAfterPassword)) {
                            logwork("[SKIP] HW-Interface is Huawei-only; detected " + detectedVendorAfterPassword + "\n");
                            disconnect();
                            return;
                        }
                        if (cmdSet.indexOf("-") > 0) {
                            String adjustedCmdSet = detectedVendorAfterPassword + cmdSet.substring(cmdSet.indexOf("-"));
                            if (!adjustedCmdSet.equalsIgnoreCase(cmdSet)) {
                                int newR = reloadCommandsFromExcel(FileInput, adjustedCmdSet, command);
                                if (newR > 0) {
                                    logwork("[INFO] Prompt vendor detect adjusted cmdSet: " + cmdSet + " -> " + adjustedCmdSet
                                            + " (reloaded commands rows=" + newR + ")\n");
                                    System.out.println("[INFO] Prompt vendor detect adjusted cmdSet: " + cmdSet + " -> " + adjustedCmdSet
                                            + " (reloaded commands rows=" + newR + ")");
                                    TrueDeviceInventoryUpdater.recordVendorAdjustment(
                                            Num_row, Loopback, Device, cmdSet, adjustedCmdSet);
                                    cmdSet = adjustedCmdSet;
                                    r = newR;
                                } else {
                                    logwork("[WARN] Prompt vendor detect adjusted cmdSet: " + cmdSet + " -> " + adjustedCmdSet
                                            + " but no cmdSet column found; keep original command list\n");
                                    System.out.println("[WARN] Prompt vendor detect adjusted cmdSet: " + cmdSet + " -> " + adjustedCmdSet
                                            + " but no cmdSet column found; keep original command list");
                                    cmdSet = adjustedCmdSet;
                                }
                            }
                        }

                        updateRuntimeDeviceNameFromResponse(resp, Device, cmdSet);

                        recordVerifiedCllsSuccess(resp, Device, cmdSet);
                        if (!checkEnvCommand(cmdSet, Loopback, Device, Num_row, resp)) {
                            return;
                        }
                        write("");
                    } else if (cmdSet.charAt(0) == 'O') {
                        String loginResponse = readUntil(">");
                        LOG.append(loginResponse);
                        recordVerifiedCllsSuccess(loginResponse, Device, cmdSet);
                        write("enable");
                        LOG.append(readUntil("#"));
                        write("configure terminal");
                        LOG.append(readUntil("#"));
                        write("");
                    } else if (cmdSet.charAt(0) == 'L') {
                        LOG.append(readUntil(">"));
                        write("system-view");
                        readUntil("]");
                        write("user-interface vty 0 4");
                        readUntil("]");
                        write("screen-length 0");
                        readUntil("]");
                        write("q");
                        readUntil("]");
                        write("q");
                        readUntil(">");
                        write("");
                    }
                }
                if (cmdSet.charAt(0) == 'N') {
                    sleepQuietly(randomDelayMs(
                            NOKIA_POST_LOGIN_DELAY_BASE_MS,
                            NOKIA_POST_LOGIN_DELAY_JITTER_MS));
                }

                //
                if (!HuaweiInterfaceCommands.permitsVendor(configuredCmdSet, extractVendorPrefix(cmdSet))) {
                    disconnect();
                    return;
                }
                expectedCollectionCommands = Arrays.copyOf(command, r);
                if (ztePrimaryHash && "ZTE-LLDP-Link_OPTIC".equalsIgnoreCase(cmdSet)
                        && com.java.shared.ZtePartialLog.isStandardCollection(expectedCollectionCommands)) {
                    if (!collectZteShows(Loopback, Device, cmdSet, Num_row)) return;
                } else for (int i = 1; i < r; i++) {
                    if (cmdSet.charAt(0) == 'N' && i > 1) {
                        sleepQuietly(randomDelayMs(
                                NOKIA_BETWEEN_COMMAND_DELAY_BASE_MS,
                                NOKIA_BETWEEN_COMMAND_DELAY_JITTER_MS));
                    }

                    System.out.println("[CMD]" + buildConsoleNodePrefix(Num_row, Loopback, Device)
                            + " " + summarizeCommandForConsole(command[i]));
                    if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, command[i], i == r - 1)) {
                        return;
                    }

                    //  - (r-2)  N-OPTICAL_LLDP  N-LLDP-Link_OPTIC
                    if (i == r - 2 && (cmdSet.equals("N-OPTICAL_LLDP") || cmdSet.equals("N-LLDP-Link_OPTIC") || cmdSet.equals("N-OPTICAL") || cmdSet.equals("N-LLDP"))) {
                        try {
                            Thread.sleep(300); //  log 

                            //   log 
                            String fileName = buildDailyLogFileName(Loopback, Device, cmdSet, Num_row);
                            File logFile = new File(FileInput.getLog(), fileName);

                            if (!logFile.exists()) {
                                System.out.println("[PORT-SCAN] Log file not found: " + logFile.getAbsolutePath());
                                continue;
                            }

                            //  - show port
                            StringBuilder sb = new StringBuilder();
                            boolean startCapture = false;

                            try ( BufferedReader br = new BufferedReader(new FileReader(logFile))) {
                                String line;
                                while ((line = br.readLine()) != null) {
                                    //  show port
                                    if (line.toLowerCase().contains("show port")) {
                                        startCapture = true;
                                        continue;
                                    }
                                    if (startCapture) {
                                        sb.append(line).append("\n");
                                    }
                                }
                            }

                            String portSection = sb.toString();

                            //   (Port ID  1/1/5)
                            //  -- port ( 1/1/1, 2/1/c1, 2/1/c1/1)
                            Pattern portPattern = Pattern.compile("^\\s*(\\d+/\\d+/(?:[a-zA-Z]\\d+|\\d+)(?:/\\d+)?)\\b", Pattern.MULTILINE);

                            Matcher matcher = portPattern.matcher(portSection);

                            LinkedHashSet<String> uniquePorts = new LinkedHashSet<>();
                            while (matcher.find()) {
                                uniquePorts.add(matcher.group(1).trim());
                            }

                            if (uniquePorts.isEmpty()) {
                                System.out.println("[PORT-SCAN] No ports found after show port section.");
                                continue;
                            }

                            System.out.println("[PORT-SCAN] Found " + uniquePorts.size() + " ports -> sending LLDP commands...");

                            //   show port <port> -
                            for (String port : uniquePorts) {
                                String cmd1 = "show port " + port + " ethernet lldp remote-info";
                                System.out.println("[PORT CMD] " + cmd1);
                                if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, cmd1)) {
                                    return;
                                }

                                String cmd2 = "show port " + port;
                                System.out.println("[PORT CMD] " + cmd2);
                                if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, cmd2)) {
                                    return;
                                }
                            }

                        } catch (Exception e) {
                            System.out.println("[ERROR] Port-scan phase failed: " + e.getMessage());
                        }
                    } else if (i == r - 2 && (cmdSet.equals("HW-Config_PORT_Reserved"))) {
                        try {
                            Thread.sleep(300);

                            String fileName = buildDailyLogFileName(Loopback, Device, cmdSet, Num_row);
                            File logFile = new File(FileInput.getLog(), fileName);

                            if (!logFile.exists()) {
                                System.out.println("[PORT-CONFIG] Log file not found: " + logFile.getAbsolutePath());
                                continue;
                            }

                            //   interface  log
                            StringBuilder section = new StringBuilder();
                            boolean inInterface = false;
                            try ( BufferedReader br = new BufferedReader(new FileReader(logFile))) {
                                String line;
                                while ((line = br.readLine()) != null) {
                                    if (line.contains("Interface                     PHY     Protocol Description")) {
                                        inInterface = true;
                                        continue;
                                    }
                                    if (line.trim().startsWith(">quit")) {
                                        break;
                                    }
                                    if (inInterface) {
                                        section.append(line).append("\n");
                                    }
                                }
                            }
                            String content = section.toString();

                            // === 1  10G - undo ===
                            // === 1  10G - undo ===
                            Pattern freePattern = Pattern.compile(
                                    "^(?:GE|10GE|XGE)\\S*\\(10G\\)\\s+\\*?down\\s+down\\s*$",
                                    Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);

                            List<String> beforeFreePorts = new ArrayList<>();
                            Matcher mBefore = freePattern.matcher(content);
                            while (mBefore.find()) {
                                String line = mBefore.group(0).trim();

                                //   (Interface / PHY / Protocol / Description?)
                                String[] cols = line.split("\\s+");

                                //   3  ( description -)
                                if (cols.length <= 3) {
                                    String port = cols[0].trim();
                                    if (!port.contains(".")) {
                                        beforeFreePorts.add(port);
                                    }
                                }
                            }

                            // === 2  description - Reserved_For_Rehoming  Reserved_For_OLT ===
                            Pattern reservedPattern = Pattern.compile(
                                    "^(?<port>(?:10GE|GE)\\S*\\(10G\\))\\s+\\S+\\s+\\S+.*(Reserved[_ ]For[_ ]Rehoming|Reserved[_ ]For[_ ]OLT).*",
                                    Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);
                            Matcher mOld = reservedPattern.matcher(content);
                            List<String> afterUndoPorts = new ArrayList<>();
                            if (!content.isEmpty()) {
                                boolean hasUndo = false;

                                List<String> undoBatch = new ArrayList<>();
                                int batchSize = 5;

                                while (mOld.find()) {
                                    String port = mOld.group("port").trim();
                                    if (port.contains(".")) {
                                        System.out.println("[SKIP] Skip port with '.' -> " + port);
                                        continue;
                                    }
                                    undoBatch.add(port);

                                    //   5 port  port -   block command 
                                    if (undoBatch.size() >= batchSize) {
                                        if (!sendUndoBatch(this, Loopback, Device, cmdSet, Num_row, undoBatch, afterUndoPorts)) {
                                            return;
                                        }

                                        undoBatch.clear();
                                    }
                                }

//  - 5
                                if (!undoBatch.isEmpty()) {
                                    if (!sendUndoBatch(this, Loopback, Device, cmdSet, Num_row, undoBatch, afterUndoPorts)) {
                                        return;
                                    }

                                }

                                if (hasUndo) {
                                    if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, "commit")) {
                                        return;
                                    }
                                    if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, "quit")) {
                                        return;
                                    }
                                }
                            }

                            //  --
                            if (afterUndoPorts.isEmpty()) {
                                System.out.println("[INFO]  No ports were undone  Proceeding to reserve ports directly.");
                                //    
                                afterUndoPorts.addAll(beforeFreePorts);
                            } else {
                                System.out.println("\n=============================");
                                System.out.println("[SUMMARY] Ports removed:");
                                afterUndoPorts.forEach(p -> System.out.println(" - " + p));
                                System.out.println("=============================\n");
                            }

                            // === 3  undo ===
                            Set<String> allFreeSet = new LinkedHashSet<>(beforeFreePorts);
                            allFreeSet.addAll(afterUndoPorts);

                            //   port - "." 
                            List<String> allFreePorts = allFreeSet.stream()
                                    .filter(p -> !p.contains("."))
                                    .collect(Collectors.toList());

                            if (allFreePorts.isEmpty()) {
                                System.out.println("[WARN] No free ports found!");
                                return;
                            }

                            // === 4  card/slot/port ===
                            Comparator<String> portComparator = Comparator.comparingInt(p -> {
                                Matcher m = Pattern.compile("(\\d+)/(\\d+)/(\\d+)").matcher(p);
                                if (m.find()) {
                                    int card = Integer.parseInt(m.group(1));
                                    int slot = Integer.parseInt(m.group(2));
                                    int portNo = Integer.parseInt(m.group(3));
                                    return card * 10000 + slot * 100 + portNo;
                                }
                                return Integer.MAX_VALUE;
                            });
                            allFreePorts.sort(portComparator);

                            System.out.println("[INFO] Sorted free ports -> " + allFreePorts);

// === 5 - Rehoming / OLT ===
                            int totalFree = allFreePorts.size();
                            int rehomingCount;
                            int oltCount;

//   15 port
                            final int TARGET_TOTAL = 15;
                            final int TARGET_REHOMING = 10;
                            final int TARGET_OLT = 5;

                            if (totalFree >= TARGET_TOTAL) {
                                rehomingCount = TARGET_REHOMING;
                                oltCount = TARGET_OLT;
                            } else {
                                //  15   2:1
                                rehomingCount = (int) Math.round(totalFree * (2.0 / 3.0));
                                oltCount = totalFree - rehomingCount;
                            }

                            System.out.println("[INFO] totalFree=" + totalFree
                                    + ", Rehoming=" + rehomingCount + ", OLT=" + oltCount);

                            // === 6  card/slot  slot - ===
                            Map<String, List<String>> slotMap = new LinkedHashMap<>();
                            for (String port : allFreePorts) {
                                Matcher m = Pattern.compile("(\\d+/\\d+)/").matcher(port);
                                if (m.find()) {
                                    String slotKey = m.group(1); //  2/1
                                    slotMap.computeIfAbsent(slotKey, k -> new ArrayList<>()).add(port);
                                }
                            }

//   slot   
                            List<Map.Entry<String, List<String>>> sortedSlots = new ArrayList<>(slotMap.entrySet());
                            sortedSlots.sort((a, b) -> Integer.compare(b.getValue().size(), a.getValue().size()));

//   port  slot - (card/slot - port )
                            List<String> interleavedPorts = new ArrayList<>();

//   slot  card  slot --
                            int index = 0;
                            while (true) {
                                boolean added = false;
                                for (Map.Entry<String, List<String>> entry : sortedSlots) {
                                    List<String> ports = entry.getValue();
                                    if (index < ports.size()) {
                                        interleavedPorts.add(ports.get(index));
                                        added = true;
                                    }
                                }
                                if (!added) {
                                    break;
                                }
                                index++;
                            }

//  card/slot -
                            System.out.println("[INFO] Slot availability (descending):");
                            for (Map.Entry<String, List<String>> entry : sortedSlots) {
                                System.out.printf("  - %-5s : %d free ports%n", entry.getKey(), entry.getValue().size());
                            }

                            //  -
                            System.out.println("\n=============================");
                            System.out.println("[SUMMARY] Ports to be reserved:");
                            for (int idx = 0; idx < interleavedPorts.size(); idx++) {
                                String port = interleavedPorts.get(idx);
                                String type = (idx < rehomingCount) ? "Rehoming"
                                        : (idx < rehomingCount + oltCount) ? "OLT" : "Skip";
                                System.out.printf(" - %-20s -> %s%n", port, type);
                            }
                            System.out.println("=============================\n");

                            // === 7  ===
                            System.out.println("[ACTION] Start reserving ports...");

//   system-view  config  ( undo)
                            if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, "system-view")) {
                                return;
                            }

                            boolean startedReserve = false;

                            List<String> reserveBatch = new ArrayList<>();
                            int batchSize = 5;

                            for (int idx = 0; idx < interleavedPorts.size(); idx++) {
                                String port = interleavedPorts.get(idx);
                                String intf = port.replace("(10G)", "")
                                        .replaceAll("(?i)(?:10)?GE", "GigabitEthernet ")
                                        .trim();

                                String desc;
                                if (idx < rehomingCount) {
                                    desc = "description Reserved_For_Rehoming";
                                } else if (idx < rehomingCount + oltCount) {
                                    desc = "description Reserved_For_OLT";
                                } else {
                                    break;
                                }

                                reserveBatch.add("interface " + intf + "\n" + desc + "\nquit\n");

                                //   block - 5 port
                                if (reserveBatch.size() >= batchSize) {
                                    if (!sendReserveBatch(this, Loopback, Device, cmdSet, Num_row, reserveBatch)) {
                                        return;
                                    }

                                    reserveBatch.clear();
                                }
                            }
//  - <5
                            if (!reserveBatch.isEmpty()) {
                                if (!sendReserveBatch(this, Loopback, Device, cmdSet, Num_row, reserveBatch)) {
                                    return;
                                }

                            }

//  Commit  system-view 
                            if (startedReserve) {
                                if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, "commit")) {
                                    return;
                                }
                                if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, "quit")) {
                                    return;
                                }
                            }

                            logwork(String.format(
                                    "[AUTO-CONFIG] %s - %d ports rehoming, %d ports OLT (%s)%n",
                                    LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                                    rehomingCount, oltCount, Loopback));

                        } catch (Exception e) {
                            System.out.println("[ERROR] HW-Config_PORT_Reserved: " + e.getMessage());
                        }
                    } else if (i == r - 2 && (cmdSet.equals("N-ISIS_Cost"))) {
                        try {
                            Thread.sleep(300); //  log 

                            //   log 
                            String fileName = buildDailyLogFileName(Loopback, Device, cmdSet, Num_row);
                            File logFile = new File(FileInput.getLog(), fileName);

                            if (!logFile.exists()) {
                                System.out.println("[ISIS-COST] Log file not found: " + logFile.getAbsolutePath());
                                continue;
                            }

                            //  -
                            StringBuilder sb = new StringBuilder();
                            try ( BufferedReader br = new BufferedReader(new FileReader(logFile))) {
                                String line;
                                while ((line = br.readLine()) != null) {
                                    sb.append(line).append("\n");
                                }
                            }

                            String content = sb.toString();

                            //   pattern "isis <number>"
                            Pattern isisPattern = Pattern.compile("^\\s*isis\\s+(\\d+)\\b", Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);
                            Matcher m = isisPattern.matcher(content);

                            LinkedHashSet<String> isisNumbers = new LinkedHashSet<>();
                            while (m.find()) {
                                isisNumbers.add(m.group(1).trim());
                            }

                            if (isisNumbers.isEmpty()) {
                                System.out.println("[ISIS-COST] No ISIS instances found in log file.");
                                continue;
                            }

                            System.out.println("[ISIS-COST] Found ISIS instances: " + isisNumbers);

                            //   show router isis <number> interface -
                            for (String num : isisNumbers) {
                                cmd = "show router isis " + num + " interface";
                                System.out.println("[ISIS CMD] " + cmd);
                                if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, cmd)) {
                                    return;
                                }
                            }

                        } catch (Exception e) {
                            System.out.println("[ERROR] ISIS-cost phase failed: " + e.getMessage());
                        }
                    } else if (i == r - 2 && BotGetLog_TrueCorp.isNokiaMplsLspCmdSet(cmdSet)) {
                        if (!executeNokiaMplsLspPathDetailCommands(Loopback, Device, cmdSet, Num_row)) {
                            return;
                        }
                    } else if (i == r - 2 && (cmdSet.equals("N-ARP"))) {
                        try {
                            Thread.sleep(300); //  log 

                            String fileName = buildDailyLogFileName(Loopback, Device, cmdSet, Num_row);
                            File logFile = new File(FileInput.getLog(), fileName);

                            if (!logFile.exists()) {
                                System.out.println("[N-ARP] Log file not found: " + logFile.getAbsolutePath());
                                continue;
                            }

                            StringBuilder sb = new StringBuilder();
                            try ( BufferedReader br = new BufferedReader(new FileReader(logFile))) {
                                String line;
                                while ((line = br.readLine()) != null) {
                                    sb.append(line).append("\n");
                                }
                            }

                            List<String> arpCommands = buildNokiaVprnArpCommands(sb.toString());
                            if (arpCommands.isEmpty()) {
                                System.out.println("[N-ARP] No VPRN service ID found after 'show service service-using vprn'.");
                                continue;
                            }

                            System.out.println("[N-ARP] Found " + (arpCommands.size() / 2)
                                    + " VPRN services -> sending ARP and interface commands...");

                            for (String arpCmd : arpCommands) {
                                System.out.println("[N-ARP CMD] " + arpCmd);
                                if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, arpCmd)) {
                                    return;
                                }
                            }

                        } catch (Exception e) {
                            System.out.println("[ERROR] N-ARP phase failed: " + e.getMessage());
                        }
                    }

                }

                if (failedAfterPassword) {
                    disconnect();
                    return; //   constructor -- -  END
                }

                disconnect(); //  Telnet -

                break;
            }
//   fail  password  TIMEOUT  log   save log
            if (failedAfterPassword || isTimeoutLog()) {
                System.out.println("[FAIL] Connection lost or no response after password at " + Loopback);
                logwork("[FAIL] Connection lost or no response after password at " + Loopback + "\n");

                //  - ConnectionFailed log
                Connection_failed(Num_row, Loopback, Device, cmdSet, "_[Connection failed - no response after password]");

                disconnect();
                return; //   constructor  save node log
            }

//   readStreamToFile ()
            String fileName = buildDailyLogFileName(Loopback, Device, cmdSet, Num_row);

//  
            File logDir = new File(FileInput.getLog());
            File logFile = new File(logDir, fileName);
            if (!validateCollectedCommands(logFile, Num_row, Loopback, Device, cmdSet)) {
                disconnect();
                return;
            }
            recordVendorAdjustmentFromVerifiedLog(logFile,
                    Num_row, Loopback, Device, configuredCmdSet, cmdSet);
            double fileSizeKB = logFile.exists() ? (logFile.length() / 1024.0) : 0.0;

//  -
            String saveLog = String.format("[SAVE][%d] %s (%.1f KB)", Num_row, fileName, fileSizeKB);
            System.out.println("\n" + saveLog);
            logwork(saveLog + "\n");

//  END log   node
            String endTime = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
            com.java.shared.ZtePartialLog.Result partial = com.java.shared.ZtePartialLog.inspect(logFile);
            String endLog = String.format("[%s] %s (%s, %s) at %s",
                    partial.isPartial() ? "PARTIAL" : "END", Loopback, Device, cmdSet, endTime);
            if (partial.isPartial()) endLog += " - " + partial.detail();
            if (!completedExitWarning.isEmpty()) {
                endLog += " - Completed; session close warning: " + completedExitWarning;
            }
            System.out.println(endLog);
            logwork(endLog + "\n");

            //    readUntil("[press q/Q to quit]:");
            //    write_NoShow("q");
        } catch (java.net.SocketTimeoutException e) {
            String timeoutTime = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
            logwork("[TIMEOUT] Telnet read timed out on " + Loopback + " (" + Device + ") at " + timeoutTime + "\n");
            System.out.println("[TIMEOUT] " + Loopback + " timed out at " + timeoutTime + " - skipping node.");
            disconnect();
            Connection_failed(Num_row, Loopback, Device, cmdSet, "_[Connection failed]");
            return;
        } catch (ConnectException ex) {

            //    Node offline   log  return
            System.out.println("[WARN] Connection failed: " + ex);
            logwork("[WARN] Connection failed: " + ex + "\n");
            Connection_failed(Num_row, Loopback, Device, cmdSet, "_[Connection failed - connect exception]");
            return;

        } catch (JSchException ex) {
            String detail = summarizeGatewayAttemptError(ex);
            System.out.println("[WARN] SSH gateway failed: " + detail);
            logwork("[WARN] SSH gateway failed: " + detail + "\n");
            String reason = detail.toLowerCase(Locale.ROOT).contains("auth")
                    ? "_[Auth failed - SSH gateway]"
                    : "_[Connection failed - SSH gateway]";
            Connection_failed(Num_row, Loopback, Device, cmdSet, reason);
            return;

        } catch (Exception ex) {
            System.out.println("[ERROR] Telnet_Multi: " + ex);
            //  FAIL log  -- Node 
            String failTime = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
            logwork("[FAIL] " + Loopback + " (" + Device + ", " + cmdSet + ") at " + failTime + " - " + ex + "\n");
            System.out.println("[FAIL] " + Loopback + " (" + Device + ", " + cmdSet + ") at " + failTime);

            logwork("[ERROR] Telnet_Multi: " + ex + "\n");

            //   Excel lock  restart -
            if (ex instanceof org.apache.poi.ooxml.POIXMLException || ex instanceof java.util.zip.ZipException) {
                logwork("[ZIP_ERROR] Excel corrupted or locked: " + ex + "\n");
                System.out.println("[RESTART] Restarting BotGetLog_TrueCorp due to Excel lock...");
                BotGetLog_TrueCorp.RunBatch(FileInput.getCurrentFolder());
                return;
            }

            Connection_failed(Num_row, Loopback, Device, cmdSet, "_[Connection failed - " + ex.getClass().getSimpleName() + "]");

        } finally {
            disconnect();
            clearActiveLogSession();
            if (nodeLease != null) nodeLease.close();
        }

    }

    public String readUntil(String pattern) {
        return readUntilInternal(
                new String[]{pattern},
                "[TIMEOUT-READ] waiting for '" + pattern + "' (30000ms)\n",
                "[ERROR-readUntil] ",
                true);
    }

    private String readUntilInternal(String[] patterns, String timeoutLog, String errorLogPrefix, boolean stopOnAuthPrompt) {
        try {
            StringBuilder sb = new StringBuilder(4096); //  buffer 
            StringBuilder lowerTail = new StringBuilder(256);
            long lastData = System.currentTimeMillis();
            int timeoutMs = 30000; // 30s 
            String[] safePatterns = patterns == null ? new String[0] : patterns;
            String[] normalizedPatterns = normalizePatterns(safePatterns);
            while (true) {
                if (in == null) {
                    break;
                }
                if (in.available() <= 0) {
                    if (System.currentTimeMillis() - lastData > timeoutMs) {
                        logwork(timeoutLog);
                        return "[TIMEOUT-READ]";
                    }
                    sleepQuietly(currentReadPollDelayMs());
                    continue;
                }

                int c = in.read();
                if (c == -1) {
                    break;
                }
                char ch = (char) c;
                sb.append(ch);
                appendLowerTail(lowerTail, ch, READ_MATCH_WINDOW_CHARS);
                lastData = System.currentTimeMillis();

                if (shouldInspectReadBuffer(ch, sb.length())) {
                    String promptToken = extractPromptToken(lowerTail);

                    //   pattern
                    if (matchesAnyPattern(lowerTail, promptToken, safePatterns, normalizedPatterns)) {
                        String data = sb.toString();
                        s = extractPromptToken(data);
                        return data;
                    }

                    //  Pagination auto skip
                    if (containsPaginationMarker(lowerTail)) {
                        sendPaginationSpace(out, lowerTail);
                    }

                    //  Username / password / login prompt
                    if (stopOnAuthPrompt && containsAny(lowerTail, READ_AUTH_PROMPTS)) {
                        String data = sb.toString();
                        s = extractPromptToken(data);
                        return data;
                    }
                }

                //   CPU
                if (sb.length() % 512 == 0) {
                    Thread.yield();
                }
                if (sb.length() > 12000) {
                    sb.delete(0, sb.length() - 8000);
                }
            }
        } catch (Exception e) {
            logwork(errorLogPrefix + e + "\n");
            return "[TIMEOUT-READ]";
        }
        return "";
    }

    private static String extractPromptToken(String data) {
        if (data == null) {
            return "";
        }

        return extractPromptToken((CharSequence) data);
    }

    private static String cleanPromptToken(String text) {
        if (text == null) {
            return "";
        }
        String cleaned = text.replaceAll("[\\p{Cntrl}&&[^\r\n\t]]", "").trim();
        return cleaned;
    }

    private static String extractPromptToken(CharSequence data) {
        if (data == null) {
            return "";
        }

        int end = data.length() - 1;
        while (end >= 0 && Character.isWhitespace(data.charAt(end))) {
            end--;
        }
        if (end < 0) {
            return "";
        }

        int start = end;
        while (start >= 0 && !Character.isWhitespace(data.charAt(start))) {
            start--;
        }

        int tokenStart = start + 1;
        for (int i = tokenStart - 1; i >= 0; i--) {
            char ch = data.charAt(i);
            if (ch == '\n' || ch == '\r') {
                break;
            }
            if (!Character.isWhitespace(ch) && !Character.isISOControl(ch)) {
                return "";
            }
        }
        return data.subSequence(tokenStart, end + 1).toString().trim();
    }

    private static boolean isPromptTerminatorPattern(String pattern) {
        return ">".equals(pattern) || "#".equals(pattern) || "]".equals(pattern);
    }

    private static boolean hasUnclosedBracketPrompt(String promptToken) {
        if (promptToken == null || promptToken.isEmpty()) {
            return false;
        }
        return (promptToken.startsWith("<") && promptToken.indexOf('>') < 0)
                || (promptToken.startsWith("[") && promptToken.indexOf(']') < 0);
    }

    private static boolean isStablePromptTokenForPattern(String promptToken, String pattern) {
        if (promptToken == null || promptToken.isEmpty() || pattern == null || pattern.isEmpty()) {
            return false;
        }
        if (!promptToken.endsWith(pattern)) {
            return false;
        }
        // A banner border (including its first streamed character) is not a
        // device prompt. Keep supported hostname/configuration punctuation.
        if (!promptToken.matches(".*[A-Za-z0-9].*")
                || promptToken.matches(".*\\s.*")) {
            return false;
        }
        if (">".equals(pattern) && promptToken.matches("(?i)^\\*?[ab]:.*")) {
            return false; // Nokia hierarchy separators precede the final '#'.
        }

        if ("#".equals(pattern) && hasUnclosedBracketPrompt(promptToken)) {
            return false;
        }
        if ("]".equals(pattern) && promptToken.startsWith("[") && promptToken.indexOf(']') < 0) {
            return false;
        }
        if (">".equals(pattern) && promptToken.startsWith("<") && promptToken.indexOf('>') < 0) {
            return false;
        }
        return true;
    }

    private static String extractPromptCandidateFromLine(String line, String vendor, String device) {
        String safeLine = cleanPromptToken(line);
        if (safeLine.isEmpty()) {
            return "";
        }

        if ("HW".equals(vendor)) {
            String huaweiLine = stripHuaweiHrpPrefix(safeLine);
            if (huaweiLine.startsWith("<")) {
                int end = huaweiLine.indexOf('>');
                if (end > 0) {
                    return safeLine.substring(0, safeLine.length() - huaweiLine.length() + end + 1);
                }
            }
        } else if ("N".equals(vendor)) {
            Matcher matcher = Pattern.compile("(\\*?A:[^\\s#]+#)").matcher(safeLine);
            if (matcher.find()) {
                return matcher.group(1);
            }
        } else if ("J".equals(vendor)) {
            Matcher matcher = Pattern.compile(
                    "(?i)((?:[A-Za-z0-9_.-]+@)+[A-Za-z0-9_.-]+[>#])").matcher(safeLine);
            if (matcher.find()) {
                return matcher.group(1);
            }
        } else if ("ZTE".equals(vendor)) {
            String safeDevice = device == null ? "" : device.trim();
            Matcher matcher = Pattern.compile("([^\\s<>:#][^\\s#]*#)").matcher(safeLine);
            String firstCandidate = "";
            while (matcher.find()) {
                String candidate = matcher.group(1);
                if (firstCandidate.isEmpty()) {
                    firstCandidate = candidate;
                }
                String candidateNodeName = extractNodeNameFromPromptToken(candidate);
                if (safeDevice.isEmpty() || matchesDeviceForLogComparison(safeDevice, candidateNodeName)) {
                    return candidate;
                }
            }
            return firstCandidate;
        }

        return "";
    }

    private static String extractPromptCandidateFromText(String text, String vendor, String device) {
        if (text == null || text.isEmpty()) {
            return "";
        }

        String safeVendor = safeTrim(vendor).toUpperCase(Locale.ROOT);
        if (!"HW".equals(safeVendor) && !"N".equals(safeVendor)
                && !"J".equals(safeVendor) && !"ZTE".equals(safeVendor)) {
            return "";
        }

        String[] lines = text.split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String candidate = extractPromptCandidateFromLine(lines[i], vendor, device);
            if (!candidate.isEmpty()) {
                return cleanPromptToken(candidate);
            }
        }
        return "";
    }

    private static boolean isIgnoredPromptCandidate(String candidate, String vendor) {
        String value = stripHuaweiHrpPrefix(cleanPromptToken(candidate));
        if (value.isEmpty()) {
            return true;
        }

        if ("HW".equals(vendor) && value.startsWith("<") && value.endsWith(">") && value.length() > 2) {
            String inner = value.substring(1, value.length() - 1).trim().toLowerCase(Locale.ROOT);
            if (inner.equals("active")
                    || inner.equals("inactive")
                    || inner.equals("up")
                    || inner.equals("down")
                    || inner.equals("enable")
                    || inner.equals("enabled")
                    || inner.equals("disable")
                    || inner.equals("disabled")
                    || inner.equals("ready")
                    || inner.equals("success")) {
                return true;
            }
        }

        return false;
    }

    private static String sanitizeFileNameComponent(String value) {
        String cleaned = safeTrim(value);
        if (cleaned.isEmpty()) {
            return "";
        }

        cleaned = cleaned.replaceAll("[\\\\/:*?\"<>|]+", "_");
        cleaned = cleaned.replaceAll("\\s+", " ").trim();
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1).trim();
        }
        while (cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        return cleaned;
    }

    private static String sanitizeDeviceNameForFileName(String value) {
        return sanitizeFileNameComponent(value).replace('_', '-');
    }

    // HRP is a Huawei HA role decoration, not part of the device identity.
    // Strip only known roles directly before a complete Huawei prompt shape;
    // ordinary hostnames and arbitrary prefixes must retain their old meaning.
    private static final Pattern HUAWEI_HRP_PREFIX = Pattern.compile(
            "^HRP_[MS](?=(?:<[A-Za-z0-9_][A-Za-z0-9_.:/()-]*>"
            + "|\\[[~*]?[A-Za-z0-9_][A-Za-z0-9_.:/()-]*\\]))", Pattern.CASE_INSENSITIVE);

    static String stripHuaweiHrpPrefix(String text) {
        return text == null ? "" : HUAWEI_HRP_PREFIX.matcher(text).replaceFirst("");
    }

    static String extractNodeNameFromPromptToken(String promptToken) {
        return extractNodeNameFromPromptToken(promptToken, true);
    }

    private static String extractNodeNameFromPromptToken(String promptToken, boolean forLogFile) {
        String token = stripHuaweiHrpPrefix(cleanPromptToken(promptToken));
        if (token.isEmpty()) {
            return "";
        }

        if (token.startsWith("*")) {
            token = token.substring(1).trim();
        }

        if (token.startsWith("<") && token.endsWith(">") && token.length() > 2) {
            token = token.substring(1, token.length() - 1).trim();
        } else {
            while (!token.isEmpty() && (token.endsWith("#") || token.endsWith(">") || token.endsWith("]"))) {
                token = token.substring(0, token.length() - 1).trim();
            }
        }

        if (token.matches("^[A-Za-z]:.+")) {
            token = token.substring(token.indexOf(':') + 1).trim();
        }

        // Junos prompts may include multiple login qualifiers. Keep the RE
        // suffix because it is part of the reported node name.
        if (token.indexOf('@') >= 0) {
            token = token.substring(token.lastIndexOf('@') + 1);
            return forLogFile ? sanitizeFileNameComponent(token) : token;
        }

        return forLogFile ? sanitizeDeviceNameForFileName(token) : token;
    }

    private String resolveLogDeviceName(String configuredDevice) {
        String runtimeName = sanitizeDeviceNameForFileName(runtimeDeviceName);
        if (!runtimeName.isEmpty()) {
            return runtimeName;
        }

        String configuredName = sanitizeDeviceNameForFileName(configuredDevice);
        return configuredName.isEmpty() ? "UNKNOWN_DEVICE" : configuredName;
    }

    private void updateRuntimeDeviceNameFromResponse(String response, String configuredDevice, String vendorOrCmdSet) {
        String vendor = extractVendorPrefix(vendorOrCmdSet);
        // SSH bootstrap reads return a response without updating the instance
        // read state. In particular a reconnect may retain an earlier '#'.
        // Privilege negotiation must use this new authenticated prompt.
        if ("ZTE".equals(vendor)) {
            rememberPromptTokenFromResponse(response);
            // A '>' is provisional. An earlier '#' in the banner is not the login prompt.
            if (s.endsWith(">") || !safeTrim(confirmedZteName).isEmpty()) return;
        }
        String promptToken = extractPromptCandidateFromText(response, vendor, configuredDevice);
        updateRuntimeDeviceNameFromPromptToken(promptToken, configuredDevice);
    }

    /** Capture the authenticated Junos RE before opening a collection log.
     * Only the same chassis may switch between re0/re1 at login; subsequent
     * prompts must keep the captured identity, including after reconnect.
     */
    private boolean acceptJuniperLoginPrompt(String response, String configuredDevice) {
        if (response == null || isTimeoutResponse(response) || containsTransportFailureText(response)
                || containsLoginFailureText(response)) return false;
        String token = extractPromptToken(stripTerminalControlSequences(response));
        if (!isInteractivePromptToken(token) || !token.endsWith(">")
                || !token.matches("(?:[A-Za-z0-9_.-]+@)*[A-Za-z0-9_][A-Za-z0-9_.-]*>")) return false;
        String actual = sanitizeDeviceNameForFileName(extractNodeNameFromPromptToken(token));
        String captured = sanitizeDeviceNameForFileName(runtimeDeviceName);
        String expected = captured.isEmpty() ? sanitizeDeviceNameForFileName(configuredDevice) : captured;
        if (expected.isEmpty() || actual.isEmpty()) return false;
        if (!expected.equalsIgnoreCase(actual)) {
            if (!captured.isEmpty() || !expected.matches("(?i).+-re[01]")
                    || !actual.matches("(?i).+-re[01]")
                    || !expected.substring(0, expected.length() - 4).equalsIgnoreCase(
                            actual.substring(0, actual.length() - 4))) return false;
        }
        updateRuntimeDeviceNameFromPromptToken(token, configuredDevice);
        return true;
    }

    private void updateRuntimeDeviceNameFromLogFile(File logFile, String configuredDevice, String vendorOrCmdSet) {
        if (!safeTrim(confirmedZteName).isEmpty()) return;
        // Junos identity is pinned at authenticated login, never learned again
        // from an interrupted command or a different RE in a saved transcript.
        if ("J".equals(extractVendorPrefix(vendorOrCmdSet))
                && "lldp-link_optic".equals(normalizeCmdSetFamily(vendorOrCmdSet))) return;
        List<String> promptCandidates = readPromptCandidatesFromLog(logFile, configuredDevice, vendorOrCmdSet);
        for (String promptToken : promptCandidates) {
            String actualNodeName = extractNodeNameFromPromptToken(promptToken);
            if (!actualNodeName.isEmpty()
                    && matchesDeviceForLogComparison(configuredDevice, actualNodeName)) {
                updateRuntimeDeviceNameFromPromptToken(promptToken, configuredDevice);
                return;
            }
        }
    }

    private void updateRuntimeDeviceNameFromPromptToken(String promptToken, String configuredDevice) {
        String actualNodeName = extractNodeNameFromPromptToken(promptToken);
        if (actualNodeName.isEmpty()) {
            return;
        }

        String currentName = resolveLogDeviceName(configuredDevice);
        if (!actualNodeName.equals(runtimeDeviceName)) {
            runtimeDeviceName = actualNodeName;
        }

        if (!actualNodeName.equals(currentName)) {
            logwork("[INFO] Using actual node name for log file: " + currentName + " -> " + actualNodeName + "\n");
            System.out.println("[INFO] Using actual node name for log file: " + currentName + " -> " + actualNodeName);
        }
    }

    private static boolean matchesDailyLogTarget(String fileName, int numRow, String loopback, String cmdSet) {
        return matchesDailyLogTargetForDate(fileName, numRow, loopback, cmdSet, null);
    }

    private static boolean matchesDailyLogTargetForDate(String fileName, int numRow, String loopback, String cmdSet, String requiredDateTag) {
        if (fileName == null || fileName.isEmpty()) {
            return false;
        }

        Matcher matcher = DAILY_LOG_FILE_PATTERN.matcher(fileName);
        if (!matcher.matches()) {
            return false;
        }

        String fileRow = safeTrim(matcher.group(1));
        String fileLoopback = safeTrim(matcher.group(2));
        String fileCmdSet = safeTrim(matcher.group(4));
        String fileDateTag = safeTrim(matcher.group(5));
        boolean targetMatches = String.valueOf(numRow).equals(fileRow)
                && safeTrim(loopback).equals(fileLoopback)
                && isEquivalentCmdSet(cmdSet, fileCmdSet);
        if (!targetMatches) {
            return false;
        }
        String dateTag = safeTrim(requiredDateTag);
        return dateTag.isEmpty() || dateTag.equals(fileDateTag);
    }

    private static String currentDailyLogDateTag() {
        return CollectionCycle.currentDay();
    }

    private static List<String> readPromptCandidatesFromLog(File logFile, String device, String cmdSet) {
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        if (logFile == null || !logFile.exists()) {
            return new ArrayList<>();
        }

        String vendor = extractVendorPrefix(cmdSet);
        try ( java.io.RandomAccessFile raf = new java.io.RandomAccessFile(logFile, "r")) {
            long fileLength = raf.length();
            long seekPos = Math.max(0, fileLength - 8192);
            raf.seek(seekPos);
            byte[] buf = new byte[(int) (fileLength - seekPos)];
            raf.readFully(buf);
            String tail = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
            String[] lines = tail.split("\\r?\\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String candidate = extractPromptCandidateFromLine(lines[i], vendor, device);
                if (!candidate.isEmpty() && !isIgnoredPromptCandidate(candidate, vendor)) {
                    candidates.add(cleanPromptToken(candidate));
                    if (candidate.startsWith("*")) {
                        candidates.add(candidate.substring(1));
                    }
                }
            }
        } catch (IOException e) {
            System.out.println("[PROMPT-LOG] Failed to read prompt from log: " + logFile.getName() + " -> " + e.getMessage());
        }

        return new ArrayList<>(candidates);
    }

    private static List<String> buildPromptCandidates(File logFile, String device, String cmdSet, String lastPromptToken) {
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        List<String> promptFromLog = readPromptCandidatesFromLog(logFile, device, cmdSet);
        for (String candidate : promptFromLog) {
            if (candidate != null && !candidate.isEmpty()) {
                candidates.add(candidate);
            }
        }

        String safeDevice = device == null ? "" : device.trim();
        String vendor = extractVendorPrefix(cmdSet);

        if (!safeDevice.isEmpty()) {
            if ("HW".equals(vendor)) {
                candidates.add("<" + safeDevice + ">");
            } else if ("N".equals(vendor)) {
                candidates.add("*A:" + safeDevice + "#");
                candidates.add("A:" + safeDevice + "#");
                candidates.add(safeDevice + "#");
            } else if ("ZTE".equals(vendor)) {
                candidates.add(safeDevice + "#");
            }
        }

        String promptFromState = cleanPromptToken(extractPromptToken(lastPromptToken));
        if (!promptFromState.isEmpty() && !isIgnoredPromptCandidate(promptFromState, vendor)) {
            candidates.add(promptFromState);
            if (promptFromState.startsWith("*")) {
                candidates.add(promptFromState.substring(1));
            }
        }

        List<String> cleaned = new ArrayList<>();
        for (String candidate : candidates) {
            String value = cleanPromptToken(candidate);
            if (!value.isEmpty()
                    && !isIgnoredPromptCandidate(value, vendor)
                    && !cleaned.contains(value)) {
                cleaned.add(value);
            }
        }
        return cleaned;
    }

    private static boolean isStandaloneNodeExitCommand(String command) {
        if (command == null) {
            return false;
        }

        String normalized = command.replace('\r', '\n');
        String[] lines = normalized.split("\n");
        String lastNonEmpty = "";
        int nonEmptyCount = 0;
        for (String line : lines) {
            String trimmed = safeTrim(line);
            if (!trimmed.isEmpty()) {
                lastNonEmpty = trimmed;
                nonEmptyCount++;
            }
        }

        if (nonEmptyCount != 1) {
            return false;
        }

        String low = lastNonEmpty.toLowerCase(Locale.ROOT);
        return "quit".equals(low) || "exit".equals(low) || "logout".equals(low);
    }

    private static List<String> expandStreamPromptCandidates(List<String> promptCandidates, boolean sshGatewayConnection, String command) {
        LinkedHashSet<String> expanded = new LinkedHashSet<>();
        if (promptCandidates != null) {
            expanded.addAll(promptCandidates);
        }
        if (isStandaloneNodeExitCommand(command)) {
            expanded.add("Enter IP address [press q/Q to quit]:");
            expanded.add("Enter IP address [press q/Q to quit]");
            expanded.add("Please Enter IP address");
        }
        return new ArrayList<>(expanded);
    }

    private static String canonicalGatewayMenuPrompt() {
        return "Enter IP address [press q/Q to quit]:";
    }

    private String buildConsoleNodePrefix(int numRow, String loopback, String device) {
        return String.format("[%d|%s|%s]",
                numRow,
                sanitizeFileNameComponent(loopback),
                resolveLogDeviceName(device));
    }

    private static String summarizeCommandForConsole(String command) {
        if (command == null) {
            return "";
        }

        String normalized = command.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (normalized.isEmpty()) {
            return "";
        }

        String[] lines = normalized.split("\n");
        String firstLine = safeTrim(lines[0]);
        if (lines.length <= 1) {
            return firstLine;
        }

        return firstLine + " ... (+" + (lines.length - 1) + " lines)";
    }

    private static String summarizePromptForConsole(String promptCandidate, String responseText,
            String device, String cmdSet) {
        String cleaned = cleanPromptToken(promptCandidate);
        if (containsGatewayMenuPrompt(cleaned) || containsGatewayMenuPrompt(responseText)) {
            return canonicalGatewayMenuPrompt();
        }
        if (!cleaned.isEmpty()) {
            return cleaned;
        }

        String vendor = extractVendorPrefix(cmdSet);
        String extracted = extractPromptCandidateFromText(responseText, vendor, device);
        if (!extracted.isEmpty()) {
            return extracted;
        }

        if (responseText != null && hasInteractivePromptToken(responseText)) {
            String fallbackToken = cleanPromptToken(extractPromptToken(responseText));
            if (!fallbackToken.isEmpty()) {
                return fallbackToken;
            }
            return "interactive prompt";
        }
        return "<prompt detected>";
    }
    private String formatPromptWaitMessage(int numRow, String loopback, String device,
            List<String> promptCandidates, String command) {
        LinkedHashSet<String> nodePrompts = new LinkedHashSet<>();
        boolean hasGatewayMenuPrompt = false;

        if (promptCandidates != null) {
            for (String candidate : promptCandidates) {
                String cleaned = cleanPromptToken(candidate);
                if (cleaned.isEmpty()) {
                    continue;
                }
                if (containsGatewayMenuPrompt(cleaned)) {
                    hasGatewayMenuPrompt = true;
                    continue;
                }
                nodePrompts.add(cleaned);
            }
        }

        StringBuilder message = new StringBuilder("[PROMPT-WAIT]");
        message.append(buildConsoleNodePrefix(numRow, loopback, device)).append(" ");
        List<String> orderedNodePrompts = new ArrayList<>(nodePrompts);

        if (!orderedNodePrompts.isEmpty()) {
            int primaryIndex = 0;
            for (int i = 0; i < orderedNodePrompts.size(); i++) {
                if (!orderedNodePrompts.get(i).startsWith("*")) {
                    primaryIndex = i;
                    break;
                }
            }

            String primaryPrompt = orderedNodePrompts.get(primaryIndex);
            message.append("prompt=\"").append(primaryPrompt).append("\"");
        } else if (hasGatewayMenuPrompt) {
            message.append("prompt=\"").append(canonicalGatewayMenuPrompt()).append("\"");
        } else {
            message.append("prompt=<none>");
        }

        if (hasGatewayMenuPrompt && !nodePrompts.isEmpty()) {
            message.append(isStandaloneNodeExitCommand(command) ? " | after-exit=" : " | gateway-menu=");
            message.append("\"").append(canonicalGatewayMenuPrompt()).append("\"");
        }

        return message.toString();
    }

    private CommandReadResult readStreamToFileSsh(BufferedOutputStream outFile, List<String> promptCandidates,
            long startTime, long maxWaitMs, long idleTimeoutMs, String consolePrefix) throws IOException {
        return readStreamToFileSsh(outFile, promptCandidates, startTime, maxWaitMs, idleTimeoutMs, consolePrefix, "", false);
    }

    private CommandReadResult readStreamToFileSsh(BufferedOutputStream outFile, List<String> promptCandidates,
            long startTime, long maxWaitMs, long idleTimeoutMs, String consolePrefix,
            String requiredNode, boolean exitCommand) throws IOException {
        StringBuilder response = new StringBuilder(4096);
        CredentialProbe.LiveReadWindow window = new CredentialProbe.LiveReadWindow(READ_MATCH_WINDOW_CHARS);
        byte[] block = new byte[8192];
        long lastDataAt = startTime;
        long lastNoticeAt = startTime;
        boolean tailAtPrompt = false;
        String[] safePatterns = promptCandidates == null ? new String[0] : promptCandidates.toArray(new String[0]);
        String[] normalizedPatterns = normalizePatterns(safePatterns);
        final long PROMPT_SETTLE_MS = getCommandPromptSettleMs();
        final int pollDelayMs = 10;

        while (true) {
            if (in == null) {
                return CommandReadResult.ioError("SSH input stream unavailable");
            }

            int available = in.available();
            if (available <= 0) {
                long now = System.currentTimeMillis();
                if (tailAtPrompt && now - lastDataAt >= PROMPT_SETTLE_MS) {
                    return CommandReadResult.prompt(response.toString());
                }
                if (now - lastNoticeAt >= COMMAND_WAIT_LOG_INTERVAL_MS) {
                    System.out.println("[WAITING]" + consolePrefix + " prompt elapsed="
                            + formatDurationSeconds(now - startTime)
                            + " idle=" + formatDurationSeconds(now - lastDataAt));
                    lastNoticeAt = now;
                }
                if (now - lastDataAt > idleTimeoutMs) {
                    String detail = "no output for " + formatDurationSeconds(idleTimeoutMs)
                            + " while waiting for prompt";
                    System.out.println("[END STREAM]" + consolePrefix + " " + detail);
                    return CommandReadResult.timeout(detail);
                }
                if (now - startTime > maxWaitMs) {
                    String detail = "prompt wait exceeded " + formatDurationSeconds(maxWaitMs);
                    System.out.println("[END STREAM]" + consolePrefix + " " + detail);
                    return CommandReadResult.timeout(detail);
                }
                sleepQuietly(pollDelayMs);
                continue;
            }

            int length = in.read(block, 0, Math.min(block.length, available));
            if (length == -1) {
                String snapshot = response.toString();
                if (containsRemoteSessionClosedText(snapshot)) {
                    return CommandReadResult.remoteClosed(summarizeRemoteSessionCloseReason(snapshot));
                }
                return CommandReadResult.ioError("SSH stream ended before prompt");
            }

            if (length == 0) continue;
            outFile.write(block, 0, length);
            tailAtPrompt = false;
            lastDataAt = System.currentTimeMillis();
            // Match the legacy unsigned byte-to-char conversion for diagnostics;
            // the log itself always receives the original bytes unchanged.
            String chunk = new String(block, 0, length, StandardCharsets.ISO_8859_1);
            String closeSnapshot = window.snapshot().append(chunk).toString();
            response.append(chunk);
            if (response.length() > 4096) {
                response.delete(0, response.length() - 4096);
            }
            // Include the whole new block and the prior tail: a split close
            // marker or one followed by a long line must not be truncated away.
            if (containsRemoteSessionClosedText(closeSnapshot)) {
                return CommandReadResult.remoteClosed(summarizeRemoteSessionCloseReason(closeSnapshot));
            }
            for (int i = 0; i < length; i++) {
                char ch = (char) (block[i] & 255);
                window.append(ch);
                // Keep fragmented pagers visible across reads, but scan only
                // where a supported pagination marker can finish.
                if ((ch == '-' || ch == '?') && window.hasMore()) {
                    StringBuilder tail = window.snapshot();
                    if (containsPaginationMarker(tail)) {
                        sendPaginationSpace(out, tail);
                        if (out != null) window.clear();
                    }
                }
            }
            // Only the end of received output can be a completed command.
            // Preserve the quiet settle interval, including split prompts and
            // trailing CR/LF, without rescanning or yielding after every byte.
            // ANSI instructions are case-sensitive: the pager's CSI D erases
            // More before the final prompt. The lowercased pagination window
            // turns it into CSI d and cannot be used to interpret that redraw.
            if (safePatterns.length > 0) {
                tailAtPrompt = matchesCollectionPrompt(response, safePatterns, normalizedPatterns, requiredNode, exitCommand);
            }
        }
    }

    private String resolveSshCommandLogPrompt(String device, String cmdSet) {
        String promptToken = cleanPromptToken(extractPromptToken(s));
        if (!promptToken.isEmpty()) {
            return promptToken;
        }

        String safeDevice = resolveLogDeviceName(device);
        if (safeDevice.isEmpty()) {
            return "";
        }

        String vendor = extractVendorPrefix(cmdSet);
        if ("HW".equals(vendor)) {
            return "<" + safeDevice + ">";
        }
        if ("N".equals(vendor) || "ZTE".equals(vendor)) {
            return safeDevice + "#";
        }
        return "";
    }

    private static void appendSentCommandToStreamLog(BufferedOutputStream outFile, String promptToken, String command) throws IOException {
        if (outFile == null || command == null) {
            return;
        }

        String normalized = command.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.trim().isEmpty()) {
            return;
        }

        String transcriptBody = normalized;
        String cleanPrompt = safeTrim(promptToken);
        if (!cleanPrompt.isEmpty() && normalized.indexOf('\n') < 0) {
            transcriptBody = cleanPrompt + normalized;
        }
        String transcript = "\r\n" + transcriptBody.replace("\n", "\r\n");
        if (!transcript.endsWith("\r\n")) {
            transcript = transcript + "\r\n";
        }
        outFile.write(transcript.getBytes(StandardCharsets.UTF_8));
    }

    private void drainPendingSshStreamToLog(BufferedOutputStream outFile) throws IOException {
        if (outFile == null || in == null) {
            return;
        }

        final long maxDrainMs = 120L;
        final long quietMs = 30L;
        long start = System.currentTimeMillis();
        long lastReadAt = -1L;
        boolean drainedAny = false;

        while (true) {
            int available = in.available();
            if (available > 0) {
                int next = in.read();
                if (next == -1) {
                    break;
                }
                outFile.write(next);
                lastReadAt = System.currentTimeMillis();
                drainedAny = true;
                continue;
            }

            long now = System.currentTimeMillis();
            if (!drainedAny) {
                break;
            }
            if (lastReadAt >= 0L && now - lastReadAt >= quietMs) {
                break;
            }
            if (now - start >= maxDrainMs) {
                break;
            }
            sleepQuietly(10);
        }
    }

    private static boolean isPromptOnlyLine(String line) {
        String trimmed = safeTrim(line);
        if (trimmed.isEmpty()) {
            return false;
        }

        String promptToken = extractLeadingPromptToken(trimmed);
        return !promptToken.isEmpty() && trimmed.equals(promptToken);
    }

    private static String extractLeadingPromptToken(String line) {
        String trimmed = safeTrim(line);
        if (trimmed.isEmpty()) {
            return "";
        }

        if (trimmed.startsWith("<")) {
            int close = trimmed.indexOf('>');
            if (close > 0) {
                return trimmed.substring(0, close + 1);
            }
        }

        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            if (close > 0) {
                return trimmed.substring(0, close + 1);
            }
        }

        int hash = trimmed.indexOf('#');
        if (hash > 0) {
            return trimmed.substring(0, hash + 1);
        }

        return "";
    }
    private static boolean isPromptWithBodyLine(String line) {
        String trimmed = safeTrim(line);
        if (trimmed.isEmpty()) {
            return false;
        }

        String promptToken = extractLeadingPromptToken(trimmed);
        return !promptToken.isEmpty()
                && trimmed.startsWith(promptToken)
                && trimmed.length() > promptToken.length()
                && !safeTrim(trimmed.substring(promptToken.length())).isEmpty();
    }

    private static boolean isPromptedCommandLineLoose(String line, String command) {
        String trimmed = safeTrim(line);
        String normalizedCommand = safeTrim(command);
        if (trimmed.isEmpty() || normalizedCommand.isEmpty()) {
            return false;
        }

        String promptToken = extractLeadingPromptToken(trimmed);
        if (promptToken.isEmpty() || !trimmed.startsWith(promptToken) || trimmed.length() <= promptToken.length()) {
            return false;
        }

        String body = safeTrim(trimmed.substring(promptToken.length()));
        return normalizedCommand.equals(body);
    }

    private static String normalizePromptCommandSpacing(String line, String command) {
        String trimmed = safeTrim(line);
        String normalizedCommand = safeTrim(command);
        if (trimmed.isEmpty() || normalizedCommand.isEmpty()) {
            return trimmed;
        }

        String promptToken = extractLeadingPromptToken(trimmed);
        if (promptToken.isEmpty() || !trimmed.startsWith(promptToken) || trimmed.length() <= promptToken.length()) {
            return trimmed;
        }

        String body = safeTrim(trimmed.substring(promptToken.length()));
        if (normalizedCommand.equals(body)) {
            return promptToken + normalizedCommand;
        }
        return trimmed;
    }

    private static String collapseRepeatedCommandEcho(String line, String command) {
        String trimmed = safeTrim(line);
        String normalizedCommand = safeTrim(command);
        if (trimmed.isEmpty() || normalizedCommand.isEmpty()) {
            return trimmed;
        }

        String promptToken = extractLeadingPromptToken(trimmed);
        String prefix = "";
        String body = trimmed;
        if (!promptToken.isEmpty() && trimmed.startsWith(promptToken) && trimmed.length() > promptToken.length()) {
            prefix = promptToken;
            body = trimmed.substring(promptToken.length());
        }

        int index = 0;
        int repeatCount = 0;
        while (body.startsWith(normalizedCommand, index)) {
            repeatCount++;
            index += normalizedCommand.length();
        }

        if (repeatCount >= 2 && index == body.length()) {
            return prefix + normalizedCommand;
        }
        return trimmed;
    }

    private static void normalizeSshCommandTranscript(File logFile, String command) {
        if (logFile == null || !logFile.exists()) {
            return;
        }

        String normalizedCommand = safeTrim(command);
        if (normalizedCommand.isEmpty()
                || normalizedCommand.indexOf('\n') >= 0
                || normalizedCommand.indexOf('\r') >= 0) {
            return;
        }

        try {
            byte[] rawBytes = Files.readAllBytes(logFile.toPath());
            String original = new String(rawBytes, StandardCharsets.ISO_8859_1);
            String sanitizedOriginal = stripTerminalControlSequences(original);
            String newline = original.contains("\r\n") ? "\r\n" : "\n";
            String normalized = sanitizedOriginal.replace("\r\n", "\n").replace('\r', '\n');
            List<String> lines = new ArrayList<>(Arrays.asList(normalized.split("\n", -1)));

            boolean changed = !original.equals(sanitizedOriginal);
            while (lines.size() > 1
                    && safeTrim(lines.get(0)).isEmpty()
                    && isPromptWithBodyLine(lines.get(1))) {
                lines.remove(0);
                changed = true;
            }

            for (int i = 0; i < lines.size(); i++) {
                String normalizedLine = normalizePromptCommandSpacing(lines.get(i), normalizedCommand);
                if (!safeTrim(lines.get(i)).equals(normalizedLine)) {
                    lines.set(i, normalizedLine);
                    changed = true;
                }
            }

            for (int i = 1; i < lines.size(); i++) {
                if (safeTrim(lines.get(0)).equals(normalizedCommand)
                        && isPromptedCommandLineLoose(lines.get(i), normalizedCommand)) {
                    for (int removeIdx = i - 1; removeIdx >= 0; removeIdx--) {
                        lines.remove(removeIdx);
                    }
                    changed = true;
                    break;
                }
            }

            for (int i = 0; i < lines.size() - 1; i++) {
                String collapsedCurrent = collapseRepeatedCommandEcho(lines.get(i), normalizedCommand);
                if (!safeTrim(lines.get(i)).equals(collapsedCurrent)) {
                    lines.set(i, collapsedCurrent);
                    changed = true;
                }

                String collapsedNext = collapseRepeatedCommandEcho(lines.get(i + 1), normalizedCommand);
                if (!safeTrim(lines.get(i + 1)).equals(collapsedNext)) {
                    lines.set(i + 1, collapsedNext);
                    changed = true;
                }

                String currentLine = safeTrim(lines.get(i));
                String nextLine = safeTrim(lines.get(i + 1));

                if (isPromptOnlyLine(lines.get(i)) && isPromptWithBodyLine(lines.get(i + 1))) {
                    lines.remove(i);
                    changed = true;
                    i = Math.max(-1, i - 1);
                    continue;
                }

                if (isPromptOnlyLine(lines.get(i)) && normalizedCommand.equals(nextLine)) {
                    lines.set(i, currentLine + normalizedCommand);
                    lines.remove(i + 1);
                    changed = true;

                    while (i + 1 < lines.size() && normalizedCommand.equals(safeTrim(lines.get(i + 1)))) {
                        lines.remove(i + 1);
                        changed = true;
                    }
                    continue;
                }

                if (!currentLine.isEmpty()
                        && currentLine.endsWith(normalizedCommand)
                        && normalizedCommand.equals(nextLine)) {
                    lines.remove(i + 1);
                    changed = true;
                }
            }

            if (!changed) {
                return;
            }

            String rebuilt = String.join(newline, lines);
            Files.write(logFile.toPath(), rebuilt.getBytes(StandardCharsets.ISO_8859_1));
        } catch (IOException e) {
            System.out.println("[WARN] normalizeSshCommandTranscript failed: " + e.getMessage());
        }
    }

    private static String stripTerminalControlSequences(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }

        StringBuilder cleaned = new StringBuilder(text.length());
        int length = text.length();
        int index = 0;
        while (index < length) {
            char ch = text.charAt(index);
            if (ch == '\u001B') {
                index = consumeTerminalEscapeSequence(text, index, cleaned);
                continue;
            }
            if (ch == '\b') {
                removeLastLogCharacter(cleaned);
                index++;
                continue;
            }
            if (Character.isISOControl(ch) && ch != '\r' && ch != '\n' && ch != '\t') {
                index++;
                continue;
            }
            cleaned.append(ch);
            index++;
        }
        return cleaned.toString();
    }

    private static int consumeTerminalEscapeSequence(String text, int start, StringBuilder cleaned) {
        int length = text.length();
        if (start + 1 >= length) {
            return length;
        }

        char type = text.charAt(start + 1);
        if (type == '[') {
            int cursor = start + 2;
            while (cursor < length) {
                char terminator = text.charAt(cursor);
                if (terminator >= '@' && terminator <= '~') {
                    applyAnsiCursorCommand(text.substring(start + 2, cursor + 1), cleaned);
                    return cursor + 1;
                }
                cursor++;
            }
            return length;
        }

        if (type == ']') {
            int cursor = start + 2;
            while (cursor < length) {
                char current = text.charAt(cursor);
                if (current == '\u0007') {
                    return cursor + 1;
                }
                if (current == '\u001B' && cursor + 1 < length && text.charAt(cursor + 1) == '\\') {
                    return cursor + 2;
                }
                cursor++;
            }
            return length;
        }

        return Math.min(start + 2, length);
    }

    private static void applyAnsiCursorCommand(String sequence, StringBuilder cleaned) {
        if (sequence == null || sequence.isEmpty()) {
            return;
        }

        Matcher matcher = ANSI_CURSOR_LEFT_PATTERN.matcher(sequence);
        if (!matcher.matches()) {
            return;
        }

        String digits = matcher.group(1);
        int count = 1;
        if (digits != null && !digits.isEmpty()) {
            try {
                count = Integer.parseInt(digits);
            } catch (NumberFormatException ignored) {
                count = 1;
            }
        }

        for (int i = 0; i < count; i++) {
            removeLastLogCharacter(cleaned);
        }
    }

    private static void removeLastLogCharacter(StringBuilder cleaned) {
        if (cleaned == null || cleaned.length() == 0) {
            return;
        }

        char last = cleaned.charAt(cleaned.length() - 1);
        if (last != '\n' && last != '\r') {
            cleaned.deleteCharAt(cleaned.length() - 1);
        }
    }

    // Match prompt terminators only when they are at the end of the prompt token.
    private static boolean matchesAnyPattern(StringBuilder lowerTail, String promptToken, String[] patterns, String[] normalizedPatterns) {
        if (lowerTail == null || patterns == null || patterns.length == 0) {
            return false;
        }

        for (int i = 0; i < patterns.length; i++) {
            String pattern = patterns[i];
            if (pattern == null || pattern.isEmpty()) {
                continue;
            }
            if (isPromptTerminatorPattern(pattern)) {
                if (isStablePromptTokenForPattern(promptToken, pattern)) {
                    return true;
                }
            } else if (lowerTail.indexOf(normalizedPatterns[i]) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInteractivePromptToken(String promptToken) {
        String token = cleanPromptToken(promptToken);
        if (token.isEmpty()) {
            return false;
        }
        char lastChar = token.charAt(token.length() - 1);
        return (lastChar == '>' && isStablePromptTokenForPattern(token, ">"))
                || (lastChar == '#' && isStablePromptTokenForPattern(token, "#"))
                || (lastChar == ']' && isStablePromptTokenForPattern(token, "]"));
    }

    private static boolean matchesCollectionPrompt(StringBuilder tail, String[] patterns,
            String[] normalizedPatterns, String requiredNode, boolean exitCommand) {
        String text = stripTerminalControlSequences(tail.toString());
        String token = extractPromptToken(text);
        if (requiredNode.isEmpty()) {
            return matchesAnyPattern(new StringBuilder(text.toLowerCase(Locale.ROOT)), token, patterns, normalizedPatterns)
                    || isInteractivePromptToken(token) || containsGatewayMenuPrompt(text);
        }
        if (exitCommand && containsGatewayMenuPrompt(text)) return true;
        // A command echo, another device's prompt or a description ending in #
        // is not evidence that this device has finished its response.
        return isInteractivePromptToken(token)
                && sanitizeDeviceNameForFileName(requiredNode).equalsIgnoreCase(
                        sanitizeDeviceNameForFileName(extractNodeNameFromPromptToken(token)));
    }

    public String readUntilAny(String... patterns) {
        return readUntilInternal(
                patterns,
                "[TIMEOUT-READ] waiting for any prompt (30000ms)\n",
                "[ERROR-readUntilAny] ",
                true);
    }

    private String readUntilPromptOnly(String... patterns) {
        return readUntilInternal(
                patterns,
                "[TIMEOUT-READ] waiting for actual prompt only (30000ms)\n",
                "[ERROR-readUntilPromptOnly] ",
                false);
    }

    private static String[] normalizePatterns(String[] patterns) {
        if (patterns == null || patterns.length == 0) {
            return new String[0];
        }

        String[] normalized = new String[patterns.length];
        for (int i = 0; i < patterns.length; i++) {
            normalized[i] = patterns[i] == null ? "" : patterns[i].toLowerCase();
        }
        return normalized;
    }

    private static void appendLowerTail(StringBuilder lowerTail, char ch, int maxChars) {
        if (lowerTail == null) {
            return;
        }

        lowerTail.append(Character.toLowerCase(ch));
        if (lowerTail.length() > maxChars) {
            lowerTail.delete(0, lowerTail.length() - maxChars);
        }
    }

    private static void appendLowerTail(StringBuilder lowerTail, CharSequence text, int maxChars) {
        if (lowerTail == null || text == null || text.length() == 0) {
            return;
        }

        String chunk = text.toString().toLowerCase(Locale.ROOT);
        if (chunk.length() >= maxChars) {
            lowerTail.setLength(0);
            lowerTail.append(chunk, chunk.length() - maxChars, chunk.length());
            return;
        }

        lowerTail.append(chunk);
        if (lowerTail.length() > maxChars) {
            lowerTail.delete(0, lowerTail.length() - maxChars);
        }
    }

    private static int randomDelayMs(int baseMs, int jitterMs) {
        int safeBase = Math.max(0, baseMs);
        int safeJitter = Math.max(0, jitterMs);
        if (safeJitter == 0) {
            return safeBase;
        }
        return safeBase + java.util.concurrent.ThreadLocalRandom.current().nextInt(safeJitter + 1);
    }

    private static void sleepQuietly(int delayMs) {
        if (delayMs <= 0) {
            return;
        }
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ignored) {
        }
    }

    private int currentReadPollDelayMs() {
        return isSshGatewayConnection() ? 10 : 25;
    }

    private static boolean shouldInspectReadBuffer(char ch, int length) {
        if (length <= 32 || length % READ_CHECK_INTERVAL_CHARS == 0) {
            return true;
        }
        if (Character.isWhitespace(ch)) {
            return true;
        }
        switch (ch) {
            case ':':
            case '>':
            case '#':
            case ']':
            case '?':
            case '-':
                return true;
            default:
                return false;
        }
    }

    private static boolean containsAny(StringBuilder lowerTail, String... markers) {
        if (lowerTail == null || markers == null || markers.length == 0) {
            return false;
        }

        for (String marker : markers) {
            if (marker != null && !marker.isEmpty() && lowerTail.indexOf(marker) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsPaginationMarker(StringBuilder lowerTail) {
        if (lowerTail == null || lowerTail.length() == 0) {
            return false;
        }
        if (containsAny(lowerTail, READ_PAGINATION_MARKERS)) {
            return true;
        }
        return READ_PAGINATION_PATTERN.matcher(lowerTail).find();
    }

    private static void sendPaginationSpace(PrintStream output, StringBuilder lowerTail) {
        if (output == null) {
            return;
        }
        output.print(" ");
        output.flush();
        if (lowerTail != null) {
            lowerTail.setLength(0);
        }
        sleepQuietly(50);
    }

    static boolean containsAuthPromptText(String text) {
        if (text == null) {
            return false;
        }
        String low = text.toLowerCase();
        return low.contains("username:")
                || low.contains("user name:")
                || low.contains("login:")
                || low.contains("ogin:")
                || low.contains("password:");
    }

    static boolean containsLoginFailureText(String text) {
        if (text == null) {
            return false;
        }
        String low = text.toLowerCase();
        return low.contains("login incorrect")
                || low.contains("authentication failed")
                || low.contains("invalid password")
                || low.contains("access denied")
                || low.contains("username or password error")
                || low.contains("password error")
                || low.contains("user was locked")
                || low.contains("the ip has been blocked")
                || low.contains("cannot log on it");
    }

    private static boolean hasInteractivePromptToken(String text) {
        String promptToken = extractPromptToken(text);
        return isInteractivePromptToken(promptToken);
    }

    private static String summarizeResponseForLog(String text, String... secrets) {
        if (text == null) {
            return "<null>";
        }
        String normalized = text
                .replace("\r", "\\r")
                .replace("\n", "\\n");
        if (secrets != null) {
            for (String secret : secrets) {
                if (secret != null && !secret.isEmpty()) {
                    normalized = normalized.replace(secret, "<redacted>");
                }
            }
        }
        if (normalized.length() > 400) {
            return normalized.substring(0, 400) + "...";
        }
        return normalized;
    }

    private static String normalizeSshInteractiveInput(String value) {
        String safe = value == null ? "" : value;
        safe = safe.replace("\r\n", "\r").replace("\n", "\r");
        if (!safe.endsWith("\r")) {
            safe = safe + "\r";
        }
        return safe;
    }

    private boolean isSshGatewayConnection() {
        return gatewayEndpoint != null
                && gatewayEndpoint.protocol == GatewayProtocol.SSH
                && sshSession != null
                && sshSession.isConnected();
    }

    private static void appendLoginTranscriptDelta(StringBuilder log, String initialResponse, String combinedResponse) {
        if (log == null || combinedResponse == null || combinedResponse.isEmpty()) {
            return;
        }

        String base = initialResponse == null ? "" : initialResponse;
        if (!base.isEmpty() && combinedResponse.startsWith(base)) {
            log.append(combinedResponse.substring(base.length()));
        } else {
            log.append(combinedResponse);
        }
    }

    private static boolean hasNodeLoginSignal(String text) {
        if (text == null) {
            return false;
        }
        if (containsGatewayMenuPrompt(text)
                && !containsAuthPromptText(text)
                && !containsLoginFailureText(text)
                && !containsTransportFailureText(text)) {
            return false;
        }
        return containsAuthPromptText(text)
                || hasInteractivePromptToken(text)
                || containsLoginFailureText(text)
                || containsTransportFailureText(text);
    }

    private static boolean isGatewayMenuEchoOnly(String text) {
        return text != null
                && containsGatewayMenuPrompt(text)
                && !containsAuthPromptText(text)
                && !containsLoginFailureText(text)
                && !containsTransportFailureText(text);
    }

    private static String[] buildSshNodePromptPatterns(String device, String cmdSet) {
        LinkedHashSet<String> patterns = new LinkedHashSet<>();
        String safeDevice = safeTrim(device);
        if (!safeDevice.isEmpty()) {
            patterns.add("<" + safeDevice + ">");
            patterns.add("*A:" + safeDevice + "#");
            patterns.add("A:" + safeDevice + "#");
            patterns.add(safeDevice + "#");
        }
        patterns.add(">");
        patterns.add("#");
        return patterns.toArray(new String[0]);
    }

    static boolean containsPasswordPromptText(String text) {
        if (text == null) {
            return false;
        }
        String low = text.toLowerCase(Locale.ROOT);
        return low.contains("password:") || low.contains("ssword:");
    }

    private String completeSshNodeLogin(String loopback, String device, String cmdSet,
            String initialResponse, String username, String password) {
        nodeLoginCredentialSubmitted = false;
        StringBuilder combined = new StringBuilder();
        String current = initialResponse == null ? "" : initialResponse;
        String[] promptPatterns = buildSshNodePromptPatterns(device, cmdSet);

        if (!current.isEmpty()) {
            logwork("[SSH-NODE-RAW-0] " + loopback + " => "
                    + summarizeResponseForLog(current, username, password) + "\n");
            if (!isGatewayMenuEchoOnly(current)) {
                combined.append(current);
            }
        }

        int settleRead = 1;
        while (!hasNodeLoginSignal(combined.toString()) && settleRead <= 3) {
            current = readNodeLoginResponse(in, out, SOCKET_TIMEOUT_MS, promptPatterns);
            logwork("[SSH-NODE-RAW-" + settleRead + "] " + loopback + " => "
                    + summarizeResponseForLog(current, username, password) + "\n");
            if (current == null || current.isEmpty()) {
                break;
            }
            if (isTimeoutResponse(current)) {
                if (combined.length() == 0 && settleRead < 3) {
                    logwork("[SSH-NODE-NUDGE] Sending Enter to continue node login for " + loopback + "\n");
                    write_NoShow("");
                    settleRead++;
                    continue;
                }
                combined.append(current);
                break;
            }
            if (!isGatewayMenuEchoOnly(current)) {
                combined.append(current);
            }
            settleRead++;
        }

        String transcript = combined.toString();
        if (containsLoginFailureText(transcript) || hasInteractivePromptToken(transcript)) {
            return transcript;
        }

        String loginState = transcript;
        if (containsGatewayUsernamePrompt(loginState) && username != null && !username.trim().isEmpty()) {
            logwork("[SSH-NODE] Sending username for " + loopback + "\n");
            writeNodeLoginCredential(username);
            current = readNodeLoginResponse(in, out, NODE_AUTH_TIMEOUT_MS, promptPatterns);
            logwork("[SSH-NODE-RAW-USER] " + loopback + " => "
                    + summarizeResponseForLog(current, username, password) + "\n");
            if (current != null && !current.isEmpty()) {
                combined.append(current);
                loginState = current;
            }
        }

        transcript = combined.toString();
        if (containsLoginFailureText(transcript) || hasInteractivePromptToken(transcript)) {
            return transcript;
        }

        if (containsGatewayPasswordPrompt(loginState) && password != null && !password.trim().isEmpty()) {
            logwork("[SSH-NODE] Sending password for " + loopback + "\n");
            writeNodeLoginCredential(password);
            current = readPostPasswordResponse(promptPatterns);
            logwork("[SSH-NODE-RAW-PASS] " + loopback + " => "
                    + summarizeResponseForLog(current, username, password) + "\n");
            if (current != null && !current.isEmpty()) {
                combined.append(current);
            }
        }

        return combined.toString();
    }

    private String readPostPasswordResponse(String... patterns) {
        return readLoginResponse(in, out, NODE_AUTH_TIMEOUT_MS, true, () -> write_NoShow("N"), patterns);
    }

    private String waitForPostPasswordPrompt(String loopback, String username, String password) {
        // Read the full rejection through its next login prompt. Stopping at
        // Huawei's bare "Error:" prefix hides the actual credential rejection.
        String firstRead = readPostPasswordResponse(">", "#");
        if (firstRead == null || firstRead.isEmpty()) {
            return firstRead;
        }
        logwork("[LOGIN-RAW-1] " + loopback + " => " + summarizeResponseForLog(firstRead, username, password) + "\n");
        if (!containsAuthPromptText(firstRead) || hasInteractivePromptToken(firstRead)
                || containsLoginFailureText(firstRead) || CllsFallback.hardStop(firstRead)) {
            return firstRead;
        }

        logwork("[LOGIN-WAIT] Auth prompt still visible after password for " + loopback
                + ", waiting for actual prompt\n");
        String combined = firstRead;
        // An echoed/stale prompt may need another read, never another blind
        // submission of the same credentials. Explicit rejection owns fallback.

        String secondRead = readPostPasswordResponse(">", "#");
        logwork("[LOGIN-RAW-2] " + loopback + " => " + summarizeResponseForLog(secondRead, username, password) + "\n");
        if (secondRead == null || secondRead.isEmpty()) {
            return combined;
        }
        return combined + secondRead;
    }

    private String tryOptionalCllsBackup(String response, String device, String cmdSet) {
        if (!CllsFallback.retryableRejection(response)) return response;
        List<CllsFallback.Credential> backups = TrueCllsCredentialStore.loadBackups();
        CllsFallback.Result result = CllsFallback.attempt(response, nodeUsername, nodePassword, backups,
                (credential, rejected) -> loginCllsBackup(credential, rejected),
                candidate -> verifiedFallbackNodePrompt(candidate, device, cmdSet));
        if (result.successful != null) {
            nodeUsername = result.successful.username;
            nodePassword = result.successful.password;
            nodeUsesBackupCredentials = true;
            nodeCredentialSlot = result.successful.slot;
            String event = CllsFallback.successEvent(Loopback, device, result.successful);
            if (!event.isEmpty()) {
                try {
                    CllsFallback.appendEvent(new File(com.java.shared.AppMetadata.getUpdateLogDirectory(),
                            "clls-fallback-events.jsonl").toPath(), event);
                } catch (IOException error) {
                    logwork("[WARN] Unable to persist the CLLS fallback success note.\n");
                }
                System.out.println("[CLLS-FALLBACK-SUCCESS] " + event);
                logwork("[CLLS-FALLBACK-SUCCESS] " + event + "\n");
            }
            return result.response.replace(result.successful.password, "<redacted>");
        }
        if (result.attempts > 0 && hasInteractivePromptToken(result.response))
            return "Authentication failed - unexpected node prompt";
        String safeResponse = result.response;
        // A failed device may echo a submitted secret. Never return it to the
        // generic diagnostics, which only know the active primary credential.
        if (safeResponse != null) for (CllsFallback.Credential credential : backups)
            if (!credential.password.isEmpty()) safeResponse = safeResponse.replace(credential.password, "<redacted>");
        return safeResponse;
    }

    private String loginCllsBackup(CllsFallback.Credential credential, String rejectedResponse) {
        String prompt = rejectedResponse;
        if (CllsFallback.reconnectableRejection(prompt)) {
            prompt = reconnectForCllsBackup();
            if (!endsWithUsernamePrompt(prompt)) return prompt + "[TIMEOUT-READ]";
        }
        if (CllsFallback.hardStop(prompt)) return prompt;
        if (!endsWithUsernamePrompt(prompt)) {
            String next = readNodeLoginResponse(in, out, NODE_AUTH_TIMEOUT_MS, "username:", "user name:", "login:", "ogin:");
            if (CllsFallback.reconnectableRejection(rejectedResponse + next)) {
                prompt = reconnectForCllsBackup();
                if (!endsWithUsernamePrompt(prompt)) return prompt + "[TIMEOUT-READ]";
            } else prompt = next;
        }
        if (CllsFallback.hardStop(prompt) || !endsWithUsernamePrompt(prompt)) return prompt;
        writeNodeLoginCredential(credential.username);
        String passwordPrompt = readNodeLoginResponse(in, out, NODE_AUTH_TIMEOUT_MS, "ssword:");
        if (CllsFallback.hardStop(passwordPrompt) || containsLoginFailureText(passwordPrompt)
                || !containsPasswordPromptText(passwordPrompt)) return passwordPrompt;
        writeNodeLoginCredential(credential.password);
        String response = readPostPasswordResponse(">", "#");
        s = extractPromptToken(response);
        return response;
    }

    /** Replace a rejected node connection while retaining the collector's
     * existing shared lease and daily admission. One reconnect per backup slot. */
    String reconnectForCllsBackup() {
        if (safeTrim(Loopback).isEmpty() || safeTrim(gatewayServerAddress).isEmpty()
                || Thread.currentThread().isInterrupted()) return "[TIMEOUT-READ]";
        logwork("[CLLS-FALLBACK-RECONNECT] Reopening rejected node login for " + Loopback + "\n");
        try {
            resetGatewayConnection();
            s = "";
            nodeLoginCredentialSubmitted = false;
            connectGateway(gatewayServerAddress, gatewayUsername, gatewayPassword);
            writeLoopBack(Loopback);
            // Only a fresh node username prompt may receive a backup. An
            // auto-login, gateway menu, failure or arbitrary shell sends none.
            return readNodeLoginResponse(in, out, NODE_AUTH_TIMEOUT_MS, ">", "#");
        } catch (Exception failure) {
            logwork("[CLLS-FALLBACK-RECONNECT-FAILED] " + Loopback + "\n");
            return "[TIMEOUT-READ]";
        }
    }

    private static boolean endsWithUsernamePrompt(String response) {
        return response != null && response.matches("(?is).*(?:username|user name|login|ogin):\\s*$");
    }

    private void writeNodeLoginCredential(String value) {
        nodeLoginCredentialSubmitted = false;
        if (out == null || value == null || value.isEmpty() || Thread.currentThread().isInterrupted()) return;
        try {
            if (isSshGatewayConnection()) out.print(normalizeSshInteractiveInput(value));
            else out.println(value);
            out.flush();
            nodeLoginCredentialSubmitted = !out.checkError();
        } catch (RuntimeException failure) {
            // Failed output is never evidence of a submitted node credential.
        }
    }

    private String verifiedCllsSuccessEvent(String response, String device, String cmdSet) {
        if (!nodeLoginCredentialSubmitted
                || !verifiedFallbackNodePrompt(response, device, cmdSet)) return "";
        return CllsFallback.cllsSuccessEvent(Loopback, device, nodeUsername, nodeCredentialSlot);
    }

    private void recordVerifiedCllsSuccess(String response, String device, String cmdSet) {
        String event = verifiedCllsSuccessEvent(response, device, cmdSet);
        if (event.isEmpty()) return;
        try {
            CllsFallback.appendEvent(new File(com.java.shared.AppMetadata.getUpdateLogDirectory(),
                    "clls-fallback-events.jsonl").toPath(), event);
            // One outcome per fresh authenticated exchange. Reconnect resets it.
            nodeLoginCredentialSubmitted = false;
            System.out.println("[CLLS-PRIMARY-SUCCESS] " + event);
            logwork("[CLLS-PRIMARY-SUCCESS] " + event + "\n");
        } catch (IOException error) {
            logwork("[WARN] Unable to persist the verified CLLS recovery event.\n");
        }
    }

    private boolean verifiedFallbackNodePrompt(String response, String device, String cmdSet) {
        if (CllsFallback.hardStop(response) || containsLoginFailureText(response)
                || !hasInteractivePromptToken(response)) return false;
        if (cmdSet != null && cmdSet.startsWith("J")) return acceptJuniperLoginPrompt(response, device);
        String actual = extractNodeNameFromPromptToken(extractPromptToken(stripTerminalControlSequences(response)));
        return !safeTrim(device).isEmpty() && matchesDeviceForLogComparison(device, actual);
    }

    public void write(String value) {
        try {
            if (isSshGatewayConnection()) {
                out.print(normalizeSshInteractiveInput(value));
            } else {
                out.println(value);
            }
            out.flush();

            //   IP node --
            String target = (Loopback != null && !Loopback.isEmpty()) ? Loopback : "Unknown-IP";

            //System.out.println("[CMD -> " + target + "] " + value);
            logwork("[CMD -> " + target + "] " + value + "\n");

        } catch (Exception e) {
            System.out.println("[ERROR] Failed to send command: " + e.getMessage());
        }
    }

    public void writeLoopBack(String value) {
        try {
            if (isSshGatewayConnection()) {
                out.print(normalizeSshInteractiveInput(value));
            } else {
                out.println(value);
            }
            out.flush();

            System.out.println("\n[Entering node] " + value);
            logwork("\n[Entering node] " + value + "\n");

        } catch (Exception e) {
            System.out.println(e.toString());
        }
    }

    public void write_NoShow(String value) {
        try {
            if (isSshGatewayConnection()) {
                out.print(normalizeSshInteractiveInput(value));
            } else {
                out.println(value);
            }
            out.flush();

        } catch (Exception e) {
            System.out.println(e.toString());
        }
    }

    public String sendCommand(String command) {
        try {
            write(command);
            return readUntil(prompt + " ");
        } catch (Exception e) {
            System.out.println(e.toString());
        }
        return null;
    }

    public void disconnect() {
        try {
            resetGatewayConnection();
            System.out.println("\n[INFO] Disconnected from node");
            logwork("\n[INFO] Disconnected from node\n");
        } catch (Exception e) {
            System.out.println("\n[WARN] Disconnect error: " + e);
            logwork("\n[WARN] Disconnect error: " + e + "\n");
        } finally {
            clearActiveLogSession();
        }
    }

    public void Connection_failed(int Num_row, String Loopback, String Device, String cmdSet, String reason) {
        try {
            sessionFailureRecorded = true;
            String cleanReason = reason.startsWith("_") ? reason.substring(1) : reason;
            nodeLoginPathFailed = isNodeLoginPathFailure(cleanReason);
            String normalizedReason = cleanReason.toLowerCase(Locale.ROOT);
            retryableNetworkFailureRecorded = isRetryableNetworkFailureReason(normalizedReason);
            String timeNow = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            String dateTag = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));

            String ip = "";
            String dev = Device;
            if (Loopback.matches(".*\\d+\\.\\d+\\.\\d+\\.\\d+.*")) {
                ip = Loopback;
            } else if (Device.contains("_")) {
                String[] parts = Device.split("_");
                if (parts.length >= 2) {
                    ip = parts[0];
                    dev = parts[1];
                }
            }

            //  -
            String logType = failureLogFileNameForReason(cleanReason, dateTag);

            //   timestamp  Wrong Vendor format
            String message = String.format(
                    "[AUTO]%s,[%d]%s_%s_%s_%s.txt,[%s],[PHASE=%s]",
                    LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")), // 
                    Num_row,
                    Loopback,
                    Device,
                    cmdSet,
                    LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd")), // --
                    cleanReason,
                    failurePhaseTag(System.getenv("TRUE_LINKOPTICAL_FAILURE_PHASE"))
            );

            String collectionDay = System.getenv("TRUE_COLLECTION_DAY");
            if (collectionDay != null && collectionDay.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                message += ",[CYCLE=" + collectionDay + "]";
            }
            System.out.println(message);

            String failLogPath = FileInput.getLogWork() + "\\" + logType;
            synchronized (LOG_LOCK) {
                BufferedWriter nodeFail = getTelnetLogWriter(failLogPath);
                nodeFail.write(message);
                nodeFail.newLine();
                flushTelnetLogIfNeeded(failLogPath, nodeFail, message, true);
            }

            logwork("[FAIL] " + message + "\n");
            String reasonLower = normalizedReason;
            if (reasonLower.contains("wrong vendor")) {
                BotGetLog_TrueCorp.recordVendorFailure();
            } else if (reasonLower.contains("auth") || reasonLower.contains("password rejected")
                    || reasonLower.contains("login failed")) {
                BotGetLog_TrueCorp.recordAuthFailure();
            } else if (reasonLower.contains("cmdset") || reasonLower.contains("cmd set")) {
                BotGetLog_TrueCorp.recordCmdSetFailure();
            } else if (reasonLower.contains("log missing") || reasonLower.contains("missing log")) {
                BotGetLog_TrueCorp.recordLogMissingFailure();
            } else if (reasonLower.contains("incomplete") || reasonLower.contains("missing last command")
                    || reasonLower.contains("missing session end")) {
                BotGetLog_TrueCorp.recordIncompleteFailure();
            } else {
                BotGetLog_TrueCorp.recordNetworkFailure();
            }

        } catch (IOException ex) {
            System.out.println(ex.toString());
        }
    }

    static boolean isRetryableNetworkFailureReason(String reason) {
        if (reason == null) {
            return false;
        }
        String lower = reason.toLowerCase(Locale.ROOT);
        if (lower.contains("auth") || lower.contains("password rejected")
                || lower.contains("login failed") || lower.contains("wrong vendor")
                || lower.contains("cmdset") || lower.contains("cmd set")) {
            return false;
        }
        return lower.contains("connection failed")
                || lower.contains("incomplete command responses")
                || lower.contains("connection timed out")
                || lower.contains("no login prompt")
                || lower.contains("no response after password")
                || lower.contains("remote closed")
                || lower.contains("command timeout")
                || lower.contains("stream error")
                || lower.contains("connect exception")
                || lower.contains("ssh gateway");
    }

    private static final Object LOG_LOCK = new Object();
    private static final int TELNET_LOG_BUFFER_SIZE = 16 * 1024;
    private static final long TELNET_LOG_FLUSH_INTERVAL_MS = 1500L;
    private static final java.util.Map<String, BufferedWriter> TELNET_LOG_WRITERS = new java.util.HashMap<>();
    private static final java.util.concurrent.ConcurrentMap<String, Long> TELNET_LOG_LAST_FLUSH_MS
            = new java.util.concurrent.ConcurrentHashMap<>();

    private static BufferedWriter getTelnetLogWriter(String filePath) throws IOException {
        BufferedWriter writer = TELNET_LOG_WRITERS.get(filePath);
        if (writer == null) {
            writer = new BufferedWriter(new FileWriter(filePath, true), TELNET_LOG_BUFFER_SIZE);
            TELNET_LOG_WRITERS.put(filePath, writer);
        }
        return writer;
    }

    private static boolean shouldForceTelnetLogFlush(String text) {
        String normalized = text == null ? "" : text.trim().toLowerCase();
        return normalized.contains("[error]")
                || normalized.contains("[fail]")
                || normalized.contains("[warn]")
                || normalized.contains("[timeout")
                || normalized.contains("[auto]")
                || normalized.contains("[summary]");
    }

    private static void flushTelnetLogIfNeeded(String filePath, BufferedWriter writer, String text, boolean force) throws IOException {
        long now = System.currentTimeMillis();
        long lastFlush = TELNET_LOG_LAST_FLUSH_MS.getOrDefault(filePath, 0L);
        if (force || shouldForceTelnetLogFlush(text) || now - lastFlush >= TELNET_LOG_FLUSH_INTERVAL_MS) {
            writer.flush();
            TELNET_LOG_LAST_FLUSH_MS.put(filePath, now);
        }
    }

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            synchronized (LOG_LOCK) {
                for (BufferedWriter writer : TELNET_LOG_WRITERS.values()) {
                    try {
                        writer.flush();
                        writer.close();
                    } catch (IOException ignore) {
                    }
                }
                TELNET_LOG_WRITERS.clear();
                TELNET_LOG_LAST_FLUSH_MS.clear();
            }
        }));
    }

    static String withAttemptId(String event, String attemptId) {
        if (event == null || !(event.startsWith("[START] ") || event.startsWith("[END] ")
                || event.startsWith("[FAIL] ") || event.startsWith("[TIMEOUT] ") || event.startsWith("[PARTIAL] ")
                || event.startsWith("[SKIP] Completed equivalent log"))) return event;
        String suffix = event.endsWith("\n") ? "\n" : "";
        return event.trim() + " [ATTEMPT=" + attemptId + "]" + suffix;
    }

    public synchronized void logwork(String logWork) {
        logWork = withAttemptId(logWork, collectionAttemptId);
        synchronized (LOG_LOCK) {
            try {
                String logPath = FileInput.getLogWork() + "\\" + formattedDateTimeLOG + ".txt";
                BufferedWriter log = getTelnetLogWriter(logPath);
                log.write(logWork);
                if (!logWork.endsWith("\n")) {
                    log.newLine();
                }
                flushTelnetLogIfNeeded(logPath, log, logWork, false);
            } catch (IOException ex) {
                System.out.println(ex.toString());
            }
        }
    }

//   Banner - (Huawei, ZTE, Nokia, Juniper, Raisecom)
    private String Checklogin(String pattern) {
        try {
            StringBuilder sb = new StringBuilder(4096);
            StringBuilder lowerTail = new StringBuilder(256);
            long startTime = System.currentTimeMillis();

            //  Adaptive timeout  threads 
            int threadCount = Thread.activeCount();
            int maxWait = 45000 + (threadCount * 500); //  0.5s  thread

            sleepQuietly(randomDelayMs(
                    CHECKLOGIN_DELAY_BASE_MS,
                    CHECKLOGIN_DELAY_JITTER_MS));

            while (true) {
                if (in == null) {
                    break;
                }
                if (in.available() <= 0) {
                    if (System.currentTimeMillis() - startTime > maxWait) {
                        logwork("[TIMEOUT-Checklogin] Exceeded " + maxWait + "ms waiting for prompt '" + pattern + "'\n");
                        return "[TIMEOUT-Checklogin]";
                    }
                    sleepQuietly(25);
                    continue;
                }

                int c = in.read();
                if (c == -1) {
                    break;
                }
                char ch = (char) c;
                sb.append(ch);
                appendLowerTail(lowerTail, ch, READ_MATCH_WINDOW_CHARS);

                if (shouldInspectReadBuffer(ch, sb.length())) {
                    boolean warningBanner = containsAny(lowerTail, CHECKLOGIN_WARNING_BANNER_TOKENS);

                    if (warningBanner) {
                        if (containsAny(lowerTail, READ_AUTH_PROMPTS) || lowerTail.indexOf("user name:") >= 0) {
                            logwork("[BANNER-DETECTED] Found login prompt after warning banner\n");
                            return sb.toString();
                        }
                        continue;
                    }

                    if (containsAny(lowerTail, CHECKLOGIN_BANNER_NOISE_TOKENS)) {
                        continue;
                    }

                    if (containsAny(lowerTail, CHECKLOGIN_PROMPT_TOKENS)) {
                        if (sb.length() > 20) {
                            sleepQuietly(PROMPT_STABILIZE_DELAY_MS);
                        }
                        return sb.toString();
                    }

                    //   node  error 
                    if (containsAny(lowerTail, CHECKLOGIN_FAIL_TOKENS)) {
                        return "Login_failed";
                    }
                }

                if (sb.length() > 12000) {
                    sb.delete(0, sb.length() - 8000);
                }
            }
        } catch (java.net.SocketTimeoutException e) {
            logwork("[TIMEOUT-Checklogin] Socket timeout while waiting for '" + pattern + "'\n");
            return "[TIMEOUT-Checklogin]";
        } catch (Exception e) {
            logwork("[ERROR-Checklogin] " + e + "\n");
        }
        return null;
    }

    static String failureLogFileNameForReason(String reason, String dateTag) {
        String cleanReason = reason == null ? "" : reason.trim();
        String reasonLower = cleanReason.toLowerCase(Locale.ROOT);
        if (reasonLower.contains(NO_LOGIN_PROMPT_REASON.toLowerCase(Locale.ROOT))) {
            return "Node_NoLoginPrompt_" + dateTag + ".txt";
        }
        if (reasonLower.contains("wrong vendor")) {
            return "Node_WrongVendor_" + dateTag + ".txt";
        }
        if (reasonLower.contains("auth") || reasonLower.contains("password rejected")
                || reasonLower.contains("login failed")) {
            return "Node_AuthFailed_" + dateTag + ".txt";
        }
        if (reasonLower.contains("cmdset") || reasonLower.contains("cmd set")
                || reasonLower.contains("incomplete") || reasonLower.contains("file too small")) {
            return "Node_IncompleteLog_" + dateTag + ".txt";
        }
        return "Node_ConnectionFailed_" + dateTag + ".txt";
    }

    static String failurePhaseTag(String value) {
        String phase = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        phase = phase.replaceAll("[^A-Z0-9_]+", "_");
        phase = phase.replaceAll("^_+|_+$", "");
        return phase.isEmpty() ? "MANUAL" : phase;
    }

    static String loginPromptFailureReason(boolean sessionRecovery) {
        return sessionRecovery
                ? "Connection failed during session recovery before login prompt"
                : NO_LOGIN_PROMPT_REASON;
    }

    private String currentPromptTokenFromState() {
        String promptToken = cleanPromptToken(extractPromptToken(s));
        if (isInteractivePromptToken(promptToken)) {
            return promptToken;
        }

        // Never infer current privilege from an older transcript after a read
        // returned no usable prompt.
        return "";
    }

    private void rememberPromptTokenFromResponse(String response) {
        String promptToken = cleanPromptToken(extractPromptToken(stripTerminalControlSequences(response)));
        s = isInteractivePromptToken(promptToken) ? promptToken : "";
    }

    private boolean failZteEnable(String Loopback, String Device, String cmdSet, int Num_row, String reason) {
        return failZteCollection(Loopback, Device, cmdSet, Num_row, "ZTE enable failed", reason);
    }

    private boolean failZteCollection(String Loopback, String Device, String cmdSet, int Num_row,
            String detail, String reason) {
        String consolePrefix = buildConsoleNodePrefix(Num_row, Loopback, Device);
        String tag = "ZTE enable failed".equals(detail) ? "[ZTE-ENABLE-FAIL]" : "[ZTE-SHOW-FAIL]";
        String message = tag + consolePrefix + " " + reason;
        System.out.println(message);
        logwork(message + "\n");
        recordSessionFailureOnce(Num_row, Loopback, Device, cmdSet, "_[" + detail + "]");
        failedAfterPassword = true;
        disconnect();
        return false;
    }

    // A stale workbook row is not sufficient authority to enable a different node.
    // Use only the current authenticated banner, never the saved or gateway log.
    private static boolean confirmsZteTarget(String login, String ip, String name) {
        if (login == null || safeTrim(ip).isEmpty()) return false;
        String clean = stripTerminalControlSequences(login);
        Matcher loopback = Pattern.compile("(?im)^\\h*IP\\h+Loopback\\h*:\\h*([^\\r\\n]*)").matcher(clean);
        Matcher site = Pattern.compile("(?im)^\\h*Site\\h+name\\h*:\\h*([^\\r\\n]*)").matcher(clean);
        if (!loopback.find() || !ip.equals(loopback.group(1).trim()) || loopback.find()
                || !site.find()) return false;
        String siteName = site.group(1).trim();
        return !siteName.isEmpty() && !site.find()
                && (name.equalsIgnoreCase(siteName)
                    || name.toUpperCase(Locale.ROOT).endsWith("-" + siteName.toUpperCase(Locale.ROOT)));
    }

    private boolean ensureZtePrivilegedMode(String cmdSet, String Loopback, String Device, int Num_row,
            String loginResponse) {
        try {
            ztePrimaryHash = false;
            String initial = currentPromptTokenFromState();
            String actual = extractNodeNameFromPromptToken(initial);
            String configured = resolveLogDeviceName(Device);
            boolean renamed = initial.endsWith(">") && !matchesDeviceForLogComparison(configured, actual);
            if (renamed && (!"lldp-link_optic".equals(normalizeCmdSetFamily(cmdSet))
                    || !nodeLoginCredentialSubmitted || !safeTrim(runtimeDeviceName).isEmpty()
                    || zteEnableState(initial, actual) != ZteEnableFlow.State.USER
                    || !confirmsZteTarget(loginResponse, Loopback, actual))) {
                return failZteEnable(Loopback, Device, cmdSet, Num_row, "Unverified ZTE login name mismatch");
            }
            if (!nodeUsesBackupCredentials && "ZTE-LLDP-Link_OPTIC".equalsIgnoreCase(cmdSet)
                    && initial.endsWith("#") && (Device + "#").equalsIgnoreCase(initial)) {
                String fresh = cleanPromptToken(extractPromptToken(stripTerminalControlSequences(loginResponse)));
                if (!initial.equalsIgnoreCase(fresh) || !verifiedFallbackNodePrompt(loginResponse, Device, cmdSet)
                        || zteEnableState(initial, Device) != ZteEnableFlow.State.PRIVILEGED
                        || (!safeTrim(confirmedZteName).isEmpty() && !confirmedZteName.equalsIgnoreCase(Device))) {
                    return failZteEnable(Loopback, Device, cmdSet, Num_row, "Unverified ZTE primary prompt");
                }
                // The list of forced primary targets is obsolete. Verify access
                // from this session's real show responses before sending Enable.
                confirmedZteName = Device;
                ztePrimaryHash = true;
                return true;
            }
            final String pinned = renamed ? initial.substring(0, initial.length() - 1) : safeTrim(confirmedZteName);
            final String expectedNode = renamed ? actual : configured;
            if (!pinned.isEmpty() && !(pinned + ">").equalsIgnoreCase(initial)
                    && !(pinned + "#").equalsIgnoreCase(initial)) {
                return failZteEnable(Loopback, Device, cmdSet, Num_row, "ZTE node changed on reconnect");
            }
            boolean success = enterZteEnable(Loopback, Device, Num_row, expectedNode, pinned, nodeUsesBackupCredentials);
            if (success && renamed) {
                confirmedZteName = pinned;
                updateRuntimeDeviceNameFromPromptToken(currentPromptTokenFromState(), Device);
                recordVerifiedCllsSuccess(loginResponse, actual, cmdSet);
            }
            return success || failZteEnable(Loopback, Device, cmdSet, Num_row, "Configured attempts did not reach privileged mode");
        } catch (IOException ex) {
            return failZteEnable(Loopback, Device, cmdSet, Num_row, "Enable settings unavailable or empty. Save ZTE Enable passwords in Bot Settings before collecting logs.");
        }
    }

    private boolean enterZteEnable(String Loopback, String Device, int Num_row, String expectedNode,
            String pinned, boolean explicit) throws IOException {
        final DeviceEnableSettings.Snapshot settings = enableSettings().loadZte();
        return ZteEnableFlow.enter(new ZteEnableFlow.Session() {
            public ZteEnableFlow.State current() { return zteEnableState(currentPromptTokenFromState(), expectedNode); }
            public void command(String value) { write(value); }
            public void password(String value) { write_NoShow(value); }
            public ZteEnableFlow.State read() {
                String response = readUntilAny("ssword:", "#", ">");
                LOG.append(settings.redact(response));
                rememberPromptTokenFromResponse(response);
                ZteEnableFlow.State state = zteEnableState(response, expectedNode, settings);
                // The primary show recovery may issue Enable only once. A
                // return to user mode must not start a second transition.
                if (explicit && !nodeUsesBackupCredentials && state == ZteEnableFlow.State.USER)
                    return ZteEnableFlow.State.FAILED;
                if (!pinned.isEmpty() && (state == ZteEnableFlow.State.USER
                        || state == ZteEnableFlow.State.PRIVILEGED)
                        && !(pinned + (state == ZteEnableFlow.State.USER ? ">" : "#"))
                                .equalsIgnoreCase(currentPromptTokenFromState())) return ZteEnableFlow.State.FAILED;
                return state;
            }
            public void attempt(int number, boolean accepted) {
                String line = "[ZTE-ENABLE]" + buildConsoleNodePrefix(Num_row, Loopback, Device)
                        + " credential slot " + number + (accepted ? " accepted" : " not accepted");
                System.out.println(line); logwork(line + "\n");
            }
        }, settings.candidates(), explicit);
    }

    private boolean collectZteShows(String ip, String node, String cmdSet, int row) {
        ZteShowRecovery recovery = new ZteShowRecovery(confirmedZteName);
        for (int index = 1; index < expectedCollectionCommands.length; index++) {
            String command = expectedCollectionCommands[index];
            System.out.println("[CMD]" + buildConsoleNodePrefix(row, ip, node) + " " + command);
            CommandReadResult reply = readStreamToFile(ip, node, cmdSet, row, command,
                    index == expectedCollectionCommands.length - 1);
            if (!acceptCommandResult(ip, node, cmdSet, row, command, reply)) return false;
            if (unverifiedCollectionResponse || !reply.promptDetected) continue;
            ZteShowRecovery.Decision next = recovery.observe(index, command,
                    stripTerminalControlSequences(reply.responseTail));
            if (next == ZteShowRecovery.Decision.PROMPT_CHANGED) {
                return failZteCollection(ip, node, cmdSet, row, "ZTE prompt changed",
                        "Unexpected prompt after " + command);
            }
            if (next == ZteShowRecovery.Decision.REJECTED_AGAIN) {
                return failZteCollection(ip, node, cmdSet, row, "ZTE show rejected after Enable",
                        "Show rejected again after verified Enable: " + command);
            }
            if (next != ZteShowRecovery.Decision.CONTINUE) {
                if (!retryZteShows(ip, node, cmdSet, row, next)) return false;
                index = 0; // Replay from paging setup in the same session and budget admission.
            }
        }
        return true;
    }

    private boolean retryZteShows(String ip, String node, String cmdSet, int row, ZteShowRecovery.Decision reason) {
        if (!ztePrimaryHash || nodeUsesBackupCredentials || unverifiedCollectionResponse
                || !freshZteTranscript || activeLogSessionPath == null
                || !activeLogSessionPath.equals(preparedLogSessionKey)
                || !node.equalsIgnoreCase(confirmedZteName)
                || !(node + "#").equalsIgnoreCase(currentPromptTokenFromState())) {
            return failZteCollection(ip, node, cmdSet, row, "ZTE show retry blocked",
                    "Cannot verify original ZTE session for show retry");
        }
        ztePrimaryHash = false;
        File transcript = new File(activeLogSessionPath);
        try {
            // The writer is closed and the node lease stays held. Preserve the
            // rejected output separately, even under the incomplete-log policy.
            if (!Files.isRegularFile(transcript.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Missing transcript");
            }
            ExistingLogPreservation.archive(transcript.toPath(), resolveDeletedLogDir(transcript).toPath(),
                    buildArchivedLogName(transcript.getName(), "before_zte_enable"));
        } catch (IOException ex) {
            return failZteCollection(ip, node, cmdSet, row, "ZTE log archive failed",
                    "Could not isolate rejected ZTE command log");
        }
        String event = "[ZTE-ENABLE]" + buildConsoleNodePrefix(row, ip, node)
                + " Primary show retry reason=" + reason;
        System.out.println(event);
        logwork(event + "\n");
        try {
            return enterZteEnable(ip, node, row, node, confirmedZteName, true)
                    || failZteEnable(ip, node, cmdSet, row, "Enable rejected after show denial");
        } catch (IOException ex) {
            return failZteEnable(ip, node, cmdSet, row, "Enable settings unavailable during show retry");
        }
    }

    private boolean checkEnvCommand(String cmdSet, String Loopback, String Device, int Num_row, String loginResponse) {
        boolean vendorError = false;
        String promptChar = "#";
        String envCmd = "";

        //   prefix
        if (cmdSet.charAt(0) == 'H') {
            promptChar = ">";
            envCmd = "screen-length 0 temporary";
        } else if (cmdSet.charAt(0) == 'N') {
            promptChar = "#";
            envCmd = "environment no more";
        } else if (cmdSet.charAt(0) == 'Z') {
            if (!ensureZtePrivilegedMode(cmdSet, Loopback, Device, Num_row, loginResponse)) {
                return false;
            }
            promptChar = "#";
            envCmd = "terminal length 0";
        } else {
            return true; //  vendor H/N/Z  
        }

        try {

            write(envCmd);
            String resp = readUntil(promptChar);
            logwork("[ENV SET] " + envCmd + " response: " + resp + "\n");
            if (resp == null) {
                resp = "";
            }

            updateRuntimeDeviceNameFromResponse(resp, Device, cmdSet);
            if (!safeTrim(confirmedZteName).isEmpty()
                    && !(confirmedZteName + "#").equalsIgnoreCase(currentPromptTokenFromState())) {
                return failZteEnable(Loopback, Device, cmdSet, Num_row, "ZTE node changed during paging setup");
            }

            //   tolerance   WrongVendor --
            //  resp.contains("^")  
            if (resp.toLowerCase().contains("invalid") || resp.toLowerCase().contains("unknown")) {
                logwork("[WARN] '" + envCmd + "' might not be supported, skipping vendor check\n");
                System.out.println("[WARN] '" + envCmd + "' might not be supported, continue execution...");
                //   wrong vendor  
                return true;
            }

        } catch (Exception e) {
            logwork("[ERROR] checkEnvCommand: " + e + "\n");
            System.out.println("[ERROR] checkEnvCommand: " + e);
            return true; // 
        }

        return true; // 
    }

    private boolean checkVendorLoginPrompt(String expectedPrompt, String wrongPrompt,
            String vendorName, String Loopback,
            String Device, String cmdSet,
            int Num_row, StringBuilder LOG, String initialNodeResponse,
            boolean sessionRecovery) {
        // Only inspect data received after the target IP was submitted. LOG also contains
        // the gateway login transcript and must never be used as proof that the node replied.
        // A real Login/Username/Password prompt always wins over transport words that may
        // be present elsewhere in a gateway/banner transcript.
        if (containsAuthPromptText(initialNodeResponse)) {
            return true;
        }
        if (isTransportFailureBeforeAuthPrompt(initialNodeResponse)) {
            logwork("[ERROR] Node transport failed before login prompt at " + Loopback
                    + " | response: " + summarizeResponseForLog(initialNodeResponse) + "\n");
            Connection_failed(Num_row, Loopback, Device, cmdSet,
                    "_[" + loginPromptFailureReason(sessionRecovery) + "]");
            disconnect();
            return false;
        }

        sleepQuietly(randomDelayMs(
                CHECKLOGIN_DELAY_BASE_MS,
                CHECKLOGIN_DELAY_JITTER_MS));

        String checkResult = Checklogin(expectedPrompt);

        //  retry  3  ( 2)
        int retryCount = 0;
        while ((checkResult == null || checkResult.contains("[TIMEOUT-Checklogin]")) && retryCount < 3) {
            retryCount++;
            logwork("[RETRY] Prompt not detected (" + retryCount + "/3) for " + Loopback + "\n");
            sleepQuietly(randomDelayMs(
                    PROMPT_RETRY_DELAY_BASE_MS,
                    PROMPT_RETRY_DELAY_JITTER_MS));
            checkResult = Checklogin(expectedPrompt);
        }

        if ("Login_failed".equals(checkResult) || isTransportFailureBeforeAuthPrompt(checkResult)) {
            Connection_failed(Num_row, Loopback, Device, cmdSet,
                    "_[" + loginPromptFailureReason(sessionRecovery) + "]");
            disconnect();
            return false;
        }

        //   retry
        if (checkResult == null || checkResult.contains("[TIMEOUT-Checklogin]")) {
            //  retry - force read
            logwork("[FORCE-RETRY] Second layer check for " + Loopback + "\n");
            String force = readUntil("ogin:");
            if (isTransportFailureBeforeAuthPrompt(force)) {
                Connection_failed(Num_row, Loopback, Device, cmdSet,
                        "_[" + loginPromptFailureReason(sessionRecovery) + "]");
                disconnect();
                return false;
            }
            if (containsAuthPromptText(force)) {
                logwork("[FORCE-RETRY] Prompt found on force read  continue " + Loopback + "\n");
                LOG.append(force);
                return true;
            }
//  -  prompt - (ZTE / Huawei banner)
            if (force == null || !force.toLowerCase().contains("ogin:")) {
                String all = readUntilStable(":");
                if (isTransportFailureBeforeAuthPrompt(all)) {
                    Connection_failed(Num_row, Loopback, Device, cmdSet,
                            "_[" + loginPromptFailureReason(sessionRecovery) + "]");
                    disconnect();
                    return false;
                }
                if (containsAuthPromptText(all)) {
                    logwork("[RECOVER] Prompt recovered in second read for " + Loopback + "\n");
                    LOG.append(all);
                    return true;
                }
            }

            System.out.println("\n[ERROR] Wrong vendor or no prompt: Expected " + vendorName
                    + " but got none/timeout from " + Loopback);
            logwork("\n[ERROR] Wrong vendor or no prompt: Expected " + vendorName
                    + " but got none/timeout from " + Loopback + "\n");
            Connection_failed(Num_row, Loopback, Device, cmdSet,
                    "_[" + loginPromptFailureReason(sessionRecovery) + "]");
            disconnect();
            return false;
        }

        //   prompt - critical ( login: vs Username:)
        if (checkResult.toLowerCase().contains(wrongPrompt.toLowerCase())
                && !checkResult.toLowerCase().contains(expectedPrompt.toLowerCase())) {
            System.out.println("\n[WARN] Prompt mismatch (continue): Expected "
                    + vendorName + " found " + wrongPrompt + " at " + Loopback);
            logwork("\n[WARN] Prompt mismatch but continuing: " + checkResult + "\n");
        }

        LOG.append(checkResult);

        //   login fail 
        if (checkResult.contains("Login_failed")) {
            Connection_failed(Num_row, Loopback, Device, cmdSet,
                    "_[" + loginPromptFailureReason(sessionRecovery) + "]");
            disconnect();
            return false;
        }

        sleepQuietly(POST_LOGIN_FINAL_DELAY_MS); //  delay  login
        return true;
    }

//   LOG  TIMEOUT 
    private boolean isTimeoutLog() {
        if (LOG == null) {
            return false;
        }
        String log = LOG.toString();
        return log.contains("[TIMEOUT]")
                || log.contains("[TIMEOUT-READ]")
                || log.contains("[TIMEOUT-READ-LIMIT]");
    }
//   output  

    public String readUntilStable(String pattern) {
        StringBuilder all = new StringBuilder();
        String lastChunk;
        int idleCount = 0;
        int maxIdle = 3; //   3 

        do {
            lastChunk = readUntil(pattern);
            if (lastChunk != null) {
                all.append(lastChunk);
            }

            if (lastChunk == null || lastChunk.contains("[TIMEOUT-READ]")) {
                idleCount++;
            } else {
                idleCount = 0;
            }

            try {
                Thread.sleep(100); //   node 
            } catch (InterruptedException ignored) {
            }

        } while (idleCount < maxIdle);

        return all.toString();
    }

    //   Banner/Prompt  Enter Loopback ( user/pass) 
    // -  (username/login/password) -
    private String readPreLoginBanner(int totalTimeoutMs) {
        StringBuilder sb = new StringBuilder(4096);
        StringBuilder lowerTail = new StringBuilder(256);
        long start = System.currentTimeMillis();

        try {
            while (System.currentTimeMillis() - start < totalTimeoutMs) {
                try {
                    if (in == null) {
                        break;
                    }
                    if (in.available() <= 0) {
                        sleepQuietly(currentReadPollDelayMs());
                        continue;
                    }

                    int c = in.read(); //  telnet.setSoTimeout(...)  throw SocketTimeoutException
                    if (c == -1) {
                        break;
                    }

                    char ch = (char) c;
                    sb.append(ch);
                    appendLowerTail(lowerTail, ch, READ_MATCH_WINDOW_CHARS);

                    if (shouldInspectReadBuffer(ch, sb.length())
                            && (containsAny(lowerTail, PRELOGIN_STOP_TOKENS)
                            || containsPreLoginReadyPrompt(sb))) {
                        return sb.toString();
                    }

                    //  buffer 
                    if (sb.length() > 12000) {
                        sb.delete(0, sb.length() - 8000);
                    }
                } catch (java.net.SocketTimeoutException ste) {
                    //   
                }
            }
        } catch (Exception e) {
            logwork("[WARN-readPreLoginBanner] " + e + "\n");
        }
        return sb.toString();
    }

//   Telnet  Dynamic  Turbo/Normal
//   Telnet  Dynamic  Turbo/Normal
    public static synchronized void updateTelnetLimit(boolean turboMode) {
        int cpu = Runtime.getRuntime().availableProcessors();
        int previousLimit = currentTelnetLimit;
        int newLimit = turboMode ? getTurboTelnetLimit() : getNormalTelnetLimit();
        applyTelnetLimit(newLimit);
        int active = getActivePermits();

        //  log -
        System.out.printf("[%s]  Telnet limit adjusted: %d -> %d (%s mode) | CPU: %d cores | Active permits: %d%n",
                java.time.LocalTime.now().withNano(0),
                previousLimit, newLimit,
                turboMode ? "TURBO" : "NORMAL",
                cpu,
                active);
    }

    private static void applyTelnetLimit(int newLimit) {
        int safeLimit = Math.max(1, newLimit);
        int diff = safeLimit - currentTelnetLimit;

        if (diff > 0) {
            TELNET_LIMIT.release(diff);
        } else if (diff < 0) {
            TELNET_LIMIT.shrinkPermits(-diff);
        }

        currentTelnetLimit = safeLimit;
    }

    private static int getActivePermits() {
        return Math.max(0, currentTelnetLimit - TELNET_LIMIT.availablePermits());
    }

    private String buildDailyLogFileName(String Loopback, String Device, String cmdSet, int Num_row) {
        String dateTag = resolveActiveLogDateTag(Loopback, Device, cmdSet, Num_row);
        return buildDailyLogFileName(Loopback, Device, cmdSet, Num_row, dateTag);
    }

    private String resolveActiveLogDateTag(String Loopback, String Device, String cmdSet, int Num_row) {
        String identity = buildActiveLogSessionIdentity(Loopback, resolveLogDeviceName(Device), cmdSet, Num_row);
        if (!identity.equals(activeLogSessionIdentity) || activeLogDateTag == null || activeLogDateTag.isEmpty()) {
            activeLogSessionIdentity = identity;
            activeLogDateTag = CollectionCycle.currentDay();
        }
        return activeLogDateTag;
    }

    private String buildActiveLogSessionIdentity(String Loopback, String logDeviceName, String cmdSet, int Num_row) {
        return Num_row + "|"
                + sanitizeFileNameComponent(Loopback) + "|"
                + sanitizeDeviceNameForFileName(logDeviceName) + "|"
                + sanitizeFileNameComponent(cmdSet);
    }

    private String buildDailyLogFileName(String Loopback, String Device, String cmdSet, int Num_row, String dateTag) {
        return buildDailyLogFileNameForDeviceName(Loopback, resolveLogDeviceName(Device), cmdSet, Num_row, dateTag);
    }

    private String buildDailyLogFileNameForDeviceName(String Loopback, String logDeviceName, String cmdSet, int Num_row, String dateTag) {
        DateTimeFormatter dtf = DateTimeFormatter.ofPattern("yyyy-MM-dd");
        String safeDateTag = dateTag == null || dateTag.trim().isEmpty()
                ? CollectionCycle.currentDay()
                : dateTag.trim();
        return String.format("[%d]%s_%s_%s_%s.txt",
                Num_row,
                sanitizeFileNameComponent(Loopback),
                sanitizeDeviceNameForFileName(logDeviceName),
                sanitizeFileNameComponent(cmdSet),
                safeDateTag);
    }

    private File renameLogToRuntimeDeviceNameIfNeeded(File logFile, String Loopback, String Device, String cmdSet, int Num_row) {
        if (logFile == null || !logFile.exists()) {
            return logFile;
        }

        String configuredName = sanitizeDeviceNameForFileName(Device);
        String runtimeName = resolveLogDeviceName(Device);
        if (runtimeName.isEmpty()
                || configuredName.isEmpty()
                || runtimeName.equals(configuredName)) {
            return logFile;
        }
        TrueDeviceInventoryUpdater.recordDeviceName(Num_row, Loopback, configuredName, runtimeName);

        Matcher matcher = DAILY_LOG_FILE_PATTERN.matcher(logFile.getName());
        String dateTag = activeLogDateTag;
        if (matcher.matches()) {
            dateTag = matcher.group(5);
        }

        File parent = logFile.getParentFile();
        if (parent == null) {
            return logFile;
        }

        String targetName = buildDailyLogFileNameForDeviceName(Loopback, runtimeName, cmdSet, Num_row, dateTag);
        File target = new File(parent, targetName);
        if (target.getAbsolutePath().equals(logFile.getAbsolutePath())) {
            return logFile;
        }

        if (target.exists()) {
            System.out.println("[LOG-RENAME-SKIP] Target log already exists: "
                    + logFile.getName() + " -> " + target.getName());
            return logFile;
        }

        try {
            String oldPath = logFile.getAbsolutePath();
            Files.move(logFile.toPath(), target.toPath());

            if (oldPath.equals(activeLogSessionPath)) {
                activeLogSessions.remove(oldPath);
                activeLogSessionPath = target.getAbsolutePath();
                activeLogSessions.add(activeLogSessionPath);
            }
            if (oldPath.equals(preparedLogSessionKey)) {
                preparedLogSessionKey = target.getAbsolutePath();
            }
            activeLogSessionIdentity = buildActiveLogSessionIdentity(Loopback, runtimeName, cmdSet, Num_row);

            System.out.println("[LOG-RENAME] Using actual node name: "
                    + logFile.getName() + " -> " + target.getName());
            return target;
        } catch (Exception e) {
            System.out.println("[LOG-RENAME-FAIL] Cannot rename log to actual node name: "
                    + logFile.getName() + " -> " + targetName + " : " + e.getMessage());
            return logFile;
        }
    }

    private static String normalizeCmdSetFamily(String cmdSet) {
        if (cmdSet == null) {
            return "";
        }
        String value = cmdSet.trim();
        int dash = value.indexOf('-');
        return (dash >= 0 && dash < value.length() - 1)
                ? value.substring(dash + 1).trim().toLowerCase()
                : value.toLowerCase();
    }

    private static String extractVendorPrefix(String cmdSet) {
        if (cmdSet == null) {
            return "HW";
        }
        String value = cmdSet.trim();
        int dash = value.indexOf('-');
        if (dash > 0) {
            value = value.substring(0, dash).trim();
        }
        if (value.isEmpty()) {
            return "HW";
        }
        return value.toUpperCase();
    }

    private static boolean isHuaweiAnglePromptToken(String promptToken) {
        String token = stripHuaweiHrpPrefix(cleanPromptToken(promptToken));
        return token.length() > 2 && token.startsWith("<") && token.endsWith(">");
    }

    private static boolean isSingleSidedGreaterPromptToken(String promptToken) {
        String token = cleanPromptToken(promptToken);
        if (token.length() < 2 || !token.endsWith(">") || token.startsWith("<")) {
            return false;
        }

        String nodeName = token.substring(0, token.length() - 1).trim();
        return nodeName.matches("[A-Za-z0-9._:-]+");
    }

    private static boolean containsSingleSidedGreaterPromptLine(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }

        String[] lines = text.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line == null ? "" : line.trim();
            if (trimmed.matches("(?i)^[A-Za-z0-9._:-]+>.*")) {
                return true;
            }
        }
        return false;
    }

    private static String detectVendorFromText(String text, String fallbackVendor) {
        String fallback = (fallbackVendor == null || fallbackVendor.trim().isEmpty())
                ? "HW"
                : fallbackVendor.trim().toUpperCase();

        if (text == null || text.trim().isEmpty()) {
            return fallback;
        }

        String promptVendor = detectVendorFromPrompt(text, fallback, false);
        if (!promptVendor.equals(fallback)) {
            return promptVendor;
        }

        return fallback;
    }

    static String detectVendorFromPrompt(String text, String fallbackVendor, boolean preLoginNokia) {
        String fallback = (fallbackVendor == null || fallbackVendor.trim().isEmpty())
                ? "HW"
                : fallbackVendor.trim().toUpperCase();

        if (text == null || text.trim().isEmpty()) {
            return fallback;
        }

        String promptToken = extractPromptToken(text);
        String detected = detectVendorFromLogLine(promptToken);
        if (!detected.isEmpty()) {
            return detected;
        }
        String[] lines = text.split("[\\r\\n]+");
        for (int i = lines.length - 1; i >= 0; i--) {
            detected = detectVendorFromLogLine(lines[i]);
            if (!detected.isEmpty()) {
                return detected;
            }
        }
        if (preLoginNokia) {
            return "N";
        }
        return fallback;
    }

    private static String detectVendorFromLogLine(String line) {
        if (line == null) {
            return "";
        }

        String trimmed = stripHuaweiHrpPrefix(line.trim());
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.matches("(?i)^\\*?[ab]:[A-Za-z0-9_][A-Za-z0-9_.:/()>*=-]*#.*")) {
            return "N";
        }
        if (trimmed.matches("^<[A-Za-z0-9_][A-Za-z0-9_.:/()-]*>.*")
                || trimmed.matches("^\\[[~*]?[A-Za-z0-9_][A-Za-z0-9_.:/()-]*\\].*")) {
            return "HW";
        }
        if (trimmed.matches("(?i)^(?:[A-Za-z0-9_.-]+@)+[A-Za-z0-9_.-]+[>#].*")) {
            return "J";
        }
        if (trimmed.matches("^[A-Za-z0-9_][A-Za-z0-9_.:/-]*(?:\\([A-Za-z0-9_.:/-]+\\))?[#>].*")) {
            return "ZTE";
        }
        return "";
    }

    private static String detectVendorFromLog(File logFile, String fallbackCmdSet) {
        String fallbackVendor = extractVendorPrefix(fallbackCmdSet);
        if (fallbackVendor == null || fallbackVendor.trim().isEmpty()) {
            fallbackVendor = "HW";
        }
        if (logFile == null || !logFile.exists()) {
            return fallbackVendor;
        }

        StringBuilder sample = new StringBuilder(2048);
        try ( BufferedReader br = new BufferedReader(new FileReader(logFile))) {
            String line;
            int lineCount = 0;
            while ((line = br.readLine()) != null && lineCount < 200 && sample.length() < 16384) {
                String detected = detectVendorFromLogLine(line);
                if (!detected.isEmpty()) {
                    return detected;
                }
                if (!line.trim().isEmpty()) {
                    sample.append(line).append('\n');
                }
                lineCount++;
            }
        } catch (IOException e) {
            System.out.println("[MONITOR]  Failed to detect vendor from log: " + logFile.getName() + " -> " + e.getMessage());
            return fallbackVendor;
        }

        String sampleText = sample.toString();
        String low = sampleText.toLowerCase();
        if (low.contains("environment no more")) {
            return "N";
        }
        if (low.contains("screen-length 0")) {
            return "HW";
        }
        if (low.contains("terminal length 0")) {
            return "ZTE";
        }
        return detectVendorFromPrompt(sampleText, fallbackVendor, false);
    }

    static String adjustCmdSetVendorFromLog(File logFile, String cmdSet) {
        if (cmdSet == null || cmdSet.trim().isEmpty() || cmdSet.indexOf('-') < 0) {
            return cmdSet == null ? "" : cmdSet.trim();
        }
        String detectedVendor = detectVendorFromLog(logFile, cmdSet);
        return detectedVendor + cmdSet.substring(cmdSet.indexOf('-'));
    }

    private static void recordVendorAdjustmentFromVerifiedLog(File logFile,
            int rowNum, String loopback, String device,
            String configuredCmdSet, String runtimeCmdSet) {
        if (logFile == null || !logFile.isFile()) {
            return;
        }
        String verifiedCmdSet = adjustCmdSetVendorFromLog(logFile, runtimeCmdSet);
        if (verifiedCmdSet.isEmpty() || verifiedCmdSet.equalsIgnoreCase(configuredCmdSet)) {
            return;
        }
        TrueDeviceInventoryUpdater.recordVendorAdjustment(
                rowNum, loopback, device, configuredCmdSet, verifiedCmdSet);
        System.out.println("[AUTO-INPUT] Completed log verified vendor cmdSet: "
                + configuredCmdSet + " -> " + verifiedCmdSet
                + " (" + logFile.getName() + ")");
    }

    private int reloadCommandsFromExcel(PathFile fileInput, String cmdSet, String[] targetCommand) {
        int newR = BotGetLog_TrueCorp.copyCachedCommands(cmdSet, targetCommand);
        if (newR > 0) {
            return newR;
        }

        try ( Workbook wb = openWorkbookReadOnly(new File(fileInput.getUserInterface_Input()))) {
            Sheet sheet = wb.getSheet("cmdSet");
            if (sheet != null && sheet.getRow(0) != null) {
                for (int j = 0; j < sheet.getRow(0).getLastCellNum(); j++) {
                    if (sheet.getRow(0).getCell(j) == null) {
                        continue;
                    }
                    String header = BotGetLog_TrueCorp.getCellValue(sheet.getRow(0).getCell(j));
                    if (header != null && cmdSet.equalsIgnoreCase(header.trim())) {
                        Arrays.fill(targetCommand, null);
                        for (int rowIdx = 0; rowIdx <= sheet.getLastRowNum(); rowIdx++) {
                            Row currentRow = sheet.getRow(rowIdx);
                            if (currentRow != null && currentRow.getCell(j) != null) {
                                String cellValue = BotGetLog_TrueCorp.getCellValue(currentRow.getCell(j));
                                if (cellValue != null && !cellValue.trim().isEmpty() && newR < targetCommand.length) {
                                    targetCommand[newR] = cellValue;
                                    newR++;
                                }
                            }
                        }
                        break;
                    }
                }
            }
        } catch (Exception e) {
            logwork("[WARN] Reload cmdSet from Excel failed: " + e + "\n");
        }

        return newR;
    }

    private static Workbook openWorkbookReadOnly(File excelFile) throws IOException {
        return WorkbookFactory.create(new BufferedInputStream(new FileInputStream(excelFile)));
    }

    private static boolean isEquivalentCmdSet(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return normalizeCmdSetFamily(left).equals(normalizeCmdSetFamily(right));
    }

    private static String extractCmdSetFromLogName(String fileName) {
        if (fileName == null) {
            return "";
        }
        Matcher matcher = DAILY_LOG_FILE_PATTERN.matcher(fileName);
        if (matcher.find()) {
            return matcher.group(4);
        }
        return "";
    }
    private static boolean isExpectedStandaloneExitCompletion(File logFile, String command, String detail) {
        if (!isStandaloneNodeExitCommand(command)) {
            return false;
        }

        String normalizedDetail = safeTrim(detail).toLowerCase(Locale.ROOT);
        if (normalizedDetail.contains("timed out")
                || normalizedDetail.contains("unreachable")
                || normalizedDetail.contains("refused")
                || normalizedDetail.contains("network is unreachable")
                || normalizedDetail.contains("connection reset")) {
            return false;
        }

        if (logFile == null || !logFile.exists()) {
            return false;
        }

        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(logFile, "r")) {
            long fileLength = raf.length();
            long seekPos = Math.max(0, fileLength - 4096);
            raf.seek(seekPos);
            byte[] buf = new byte[(int) (fileLength - seekPos)];
            raf.readFully(buf);
            String tail = new String(buf, java.nio.charset.StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);

            if (tail.contains("enter ip address")) {
                return true;
            }

            boolean hasClose = tail.contains("foreign host")
                    || tail.contains("connection closed")
                    || tail.contains("logout");
            boolean hasExitSignal = tail.contains("script done") || tail.contains("quit");
            return hasClose && hasExitSignal;
        } catch (Exception e) {
            System.out.println("[EXIT-CHECK-FAIL] Cannot inspect exit tail: " + logFile.getName() + " -> " + e.getMessage());
            return false;
        }
    }

    private static boolean containsWrongVendorSignal(String text) {
        if (text == null) {
            return false;
        }
        return WRONG_VENDOR_SIGNAL_PATTERN.matcher(text.toLowerCase()).matches();
    }

    private static final Pattern HUAWEI_COMMAND_BOUNDARY = Pattern.compile(
            "^\\s*((?:HRP_[MS])?<[A-Za-z0-9_][A-Za-z0-9_.:/()-]*>)\\s*(.*?)\\s*$",
            Pattern.CASE_INSENSITIVE);
    static boolean shouldFallbackHuaweiMemory(String command, String response) {
        return DeviceCommandFallback.shouldFallbackHuaweiMemory(command, response);
    }

    static String commandFallback(String vendor, String command, String response) {
        return DeviceCommandFallback.commandFallback(vendor, command, response);
    }

    private static boolean hasValidFallbackResponse(String vendor, String response) {
        return DeviceCommandFallback.hasValidFallbackResponse(vendor, response);
    }

    // Inspect only the immediately following fallback, on the same node. Keep
    // the original rejection in the raw log; every unrelated error still fails.
    private static boolean hasSuccessfulCommandFallback(BufferedReader reader, String node,
            String vendor, String fallback) throws IOException {
        boolean started = false;
        StringBuilder output = new StringBuilder();
        int chars = 0;
        String raw;
        Pattern prompt = HUAWEI_COMMAND_BOUNDARY;
        while ((raw = reader.readLine()) != null && (chars += raw.length() + 1) < 2000000) {
            String line = stripTerminalControlSequences(raw).trim();
            Matcher boundary = prompt.matcher(line);
            if (boundary.matches()) {
                if (!node.equalsIgnoreCase(extractNodeNameFromPromptToken(boundary.group(1)))) return false;
                String command = boundary.group(2).trim();
                if (started) {
                    // SSH may record both a synthetic header and the echoed header.
                    if (fallback.equalsIgnoreCase(command) && output.toString().trim().isEmpty()) continue;
                    return hasValidFallbackResponse(vendor, output.toString());
                }
                if (command.isEmpty()) continue;
                if (!fallback.equalsIgnoreCase(command)) return false;
                started = true;
            } else if (started) {
                // Do not let a later valid row conceal an earlier fallback error.
                if (containsWrongVendorSignal(line) || line.matches("(?i)^(?:%Error|Error:).*")) return false;
                if (!fallback.equalsIgnoreCase(line)) output.append(line).append('\n');
                if (output.length() > 8192) output.delete(0, output.length() - 8192);
            } else if (!line.isEmpty()) {
                return false;
            }
        }
        return false;
    }

    static boolean hasWrongVendorSignal(File logFile) {
        if (logFile == null || !logFile.exists()) return false;
        try (BufferedReader br = new BufferedReader(new FileReader(logFile))) {
            Matcher file = DAILY_LOG_FILE_PATTERN.matcher(logFile.getName());
            boolean named = file.matches();
            String vendor = named ? extractVendorPrefix(file.group(4)) : "";
            String expectedNode = named ? sanitizeDeviceNameForFileName(file.group(3)) : "";
            Pattern prompt = HUAWEI_COMMAND_BOUNDARY;
            String node = "", command = "";
            String line;
            while ((line = br.readLine()) != null) {
                Matcher boundary = prompt.matcher(stripTerminalControlSequences(line).trim());
                if (boundary.matches()) {
                    node = extractNodeNameFromPromptToken(boundary.group(1));
                    command = boundary.group(2).trim();
                }
                if (containsWrongVendorSignal(line)) {
                    // A rejected display preference is harmless only when a
                    // finished same-node capture proves every data response.
                    if ("ZTE".equals(vendor)
                            && com.java.shared.ZtePartialLog.inspect(logFile).isCompleteWithPagingFallback()) continue;
                    String fallback = commandFallback(vendor, command, line);
                    if (!fallback.isEmpty() && expectedNode.equalsIgnoreCase(node)) {
                        br.mark(2100000);
                        boolean recovered;
                        try {
                            recovered = hasSuccessfulCommandFallback(br, node, vendor, fallback);
                            br.reset();
                        } catch (IOException e) { return true; }
                        if (recovered) continue;
                    }
                    return true;
                }
            }
        } catch (IOException e) {
            System.out.println("[MONITOR] Failed to inspect wrong-vendor signal: " + logFile.getName() + " -> " + e.getMessage());
        }
        return false;
    }

    private File findEquivalentCompletedLog(String loopback, String device, String cmdSet, int numRow) {
        try {
            File logDir = new File(FileInput.getLog());
            if (!logDir.exists() || !logDir.isDirectory()) {
                return null;
            }

            File[] files = logDir.listFiles((dir, name)
                    -> name != null
                    && name.startsWith("[" + numRow + "]")
                    && name.contains(loopback + "_")
                    && name.endsWith(".txt"));

            if (files == null || files.length == 0) {
                return null;
            }

            Arrays.sort(files, new Comparator<File>() {
                @Override
                public int compare(File f1, File f2) {
                    return Long.compare(f2.lastModified(), f1.lastModified());
                }
            });

            for (File file : files) {
                if (!matchesDailyLogTargetForDate(file.getName(), numRow, loopback, cmdSet, currentDailyLogDateTag())) {
                    continue;
                }
                if (isCompleteExistingLog(file)) {
                    return file;
                }
            }
        } catch (Exception e) {
            System.out.println("[PRE-CHECK-FAIL] Cannot search equivalent completed log: " + e.getMessage());
        }
        return null;
    }

    private boolean isCompleteExistingLog(File logFile) {
        if (logFile == null || !logFile.exists()) {
            return false;
        }
        String cmdSet = extractCmdSetFromLogName(logFile.getName());
        return BotGetLog_TrueCorp.isLogCompleteForCmdSet(logFile, cmdSet);
    }

    private static String readLogHead(File logFile, int maxLines) {
        if (logFile == null || !logFile.exists()) {
            return "";
        }
        try ( BufferedReader br = new BufferedReader(new FileReader(logFile))) {
            String line;
            int count = 0;
            while ((line = br.readLine()) != null && count < maxLines) {
                String trimmed = line == null ? "" : line.trim();
                if (!trimmed.isEmpty()) {
                    return trimmed;
                }
                count++;
            }
        } catch (Exception e) {
            System.out.println("[HEAD-CHECK-FAIL] Cannot read log head: " + logFile.getName() + " -> " + e.getMessage());
        }
        return "";
    }

    private static boolean isValidLogHead(File logFile, String device, String cmdSet) {
        if (JuniperLogValidation.isJuniper(cmdSet)) {
            return JuniperLogValidation.hasValidHead(logFile, device);
        }
        String head = readLogHead(logFile, 20);
        if (head.isEmpty()) {
            return false;
        }

        String safeHead = head.toLowerCase();
        String safeCmdSet = cmdSet == null ? "" : cmdSet.trim().toLowerCase();

        if (safeHead.contains("enter ip address") || safeHead.contains("connection closed") || safeHead.contains("script done")) {
            return false;
        }

        if (safeCmdSet.startsWith("zte-")) {
            String promptDevice = extractHashPromptDevice(head);
            return safeHead.contains("#")
                    && safeHead.contains("terminal length 0")
                    && matchesDeviceForLogComparison(device, promptDevice);
        }
        if (safeCmdSet.startsWith("n-")) {
            String promptDevice = extractNokiaPromptDevice(head);
            boolean hasNokiaPrompt = safeHead.startsWith("a:")
                    || safeHead.startsWith("b:")
                    || safeHead.startsWith("*a:")
                    || safeHead.startsWith("*b:");
            return hasNokiaPrompt
                    && safeHead.contains("#")
                    && safeHead.contains("environment no more")
                    && matchesDeviceForLogComparison(device, promptDevice);
        }
        if (safeCmdSet.startsWith("hw-")) {
            String promptDevice = extractAnglePromptDevice(head);
            return stripHuaweiHrpPrefix(safeHead).startsWith("<")
                    && safeHead.contains(">")
                    && safeHead.contains("screen-length 0")
                    && matchesDeviceForLogComparison(device, promptDevice);
        }

        String safeDevice = device == null ? "" : device.trim().toLowerCase();
        String comparableHead = safeHead.replace('_', '-');
        String comparableDevice = safeDevice.replace('_', '-');
        return (comparableHead.contains(comparableDevice) && (safeHead.contains("#") || safeHead.contains(">")));
    }

    private static String extractHashPromptDevice(String line) {
        if (line == null) {
            return "";
        }
        Matcher matcher = Pattern.compile("^([^#>\\r\\n]+)#").matcher(line.trim());
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    private static String extractNokiaPromptDevice(String line) {
        if (line == null) {
            return "";
        }
        Matcher matcher = Pattern.compile("^\\*?[A-Za-z]:([^#\\r\\n]+)#").matcher(line.trim());
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    private static String extractAnglePromptDevice(String line) {
        if (line == null) {
            return "";
        }
        Matcher matcher = Pattern.compile("^<([^>\\r\\n]+)>").matcher(stripHuaweiHrpPrefix(line.trim()));
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    private static String normalizeDeviceForLogComparison(String value) {
        if (value == null) {
            return "";
        }
        return value.trim()
                .toLowerCase(Locale.ROOT)
                .replace('_', '-')
                .replaceAll("\\s+", "");
    }

    private static boolean matchesDeviceForLogComparison(String expectedDevice, String promptDevice) {
        String expected = normalizeDeviceForLogComparison(expectedDevice);
        String actual = normalizeDeviceForLogComparison(promptDevice);
        if (expected.isEmpty()) {
            return true;
        }
        if (actual.isEmpty()) {
            return false;
        }
        return expected.equals(actual)
                || actual.endsWith("-" + expected)
                || expected.endsWith("-" + actual);
    }

    private File prepareFreshLogFile(String Loopback, String Device, String cmdSet, int Num_row) {
        File logDir = new File(FileInput.getLog());
        if (!logDir.exists()) {
            logDir.mkdirs();
        }

        String fileName = buildDailyLogFileName(Loopback, Device, cmdSet, Num_row);
        File logFile = new File(logDir, fileName);
        String sessionKey = logFile.getAbsolutePath();

        //  
        if (!sessionKey.equals(preparedLogSessionKey)) {
            boolean owned;
            try { owned = NodeCollectionLease.ownedByCurrentThread(logDir.toPath(), Loopback); }
            catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
            if (ExistingLogPreservation.enabled()) {
                if (logFile.exists()) {
                    if (!owned || isCompleteExistingLog(logFile)) {
                        throw new IllegalStateException("Preserved existing log cannot be modified by this session");
                    }
                    if (!moveLogToArchiveIfInactive(logFile, "preserved previous incomplete attempt")) {
                        throw new IllegalStateException("Cannot retain previous transcript; node collection stopped");
                    }
                }
            } else {
            if (owned && logFile.exists() && !isCompleteExistingLog(logFile)) {
                // A previous failed attempt can be only seconds old. Once we
                // own the IP, archive it before writing this new transcript.
                if (!moveLogToArchiveIfInactive(logFile, "previous incomplete attempt")) {
                    throw new IllegalStateException("Cannot isolate previous incomplete transcript");
                }
            }
            if (logFile.exists() && !isValidLogHead(logFile, resolveLogDeviceName(Device), cmdSet)) {
                System.out.println("[PRE-HEAD-INVALID] Invalid log head, delete before new session: " + logFile.getName());
                deleteLogIfSafe(logFile, "invalid-head before new session");
            }

            if (logFile.exists()) {
                if (isCompleteExistingLog(logFile)) {
                    System.out.println("[PRE-SKIP] Keep completed log file: " + logFile.getName());
                } else if (deleteLogIfSafe(logFile, "existing incomplete before new run")) {
                    System.out.println("[PRE-CLEAR] Removed existing incomplete log before new run: " + logFile.getName());
                }
            }

            File[] duplicateFiles = logDir.listFiles((dir, name)
                    -> name != null
                    && name.endsWith(".txt")
                    && matchesDailyLogTarget(name, Num_row, Loopback, cmdSet));

            if (duplicateFiles != null) {
                for (File oldFile : duplicateFiles) {
                    if (!oldFile.getAbsolutePath().equals(logFile.getAbsolutePath())) {
                        if (isCompleteExistingLog(oldFile)) {
                            boolean deleted = deleteLogIfSafe(oldFile, "old completed duplicate before new run");
                            if (deleted) {
                                System.out.println("[PRE-DELETE] Removed old completed duplicate: " + oldFile.getName());
                            }
                            continue;
                        }

                        boolean deleted = deleteLogIfSafe(oldFile, "old incomplete duplicate before new run");
                        if (deleted) {
                            System.out.println("[PRE-DELETE] Removed old incomplete duplicate: " + oldFile.getName());
                        }
                    }
                }
            }

            }
            freshZteTranscript = ztePrimaryHash && !logFile.exists();
            preparedLogSessionKey = sessionKey;
        }

        if (activeLogSessionPath != null && !activeLogSessionPath.equals(sessionKey)) {
            activeLogSessions.remove(activeLogSessionPath);
        }
        activeLogSessionPath = sessionKey;
        activeLogSessions.add(sessionKey);

        return logFile;
    }
//   ( RAM) 

    public CommandReadResult readStreamToFile(String Loopback, String Device, String cmdSet, int Num_row, String command) {
        return readStreamToFile(Loopback, Device, cmdSet, Num_row, command, false);
    }

    private CommandReadResult readStreamToFile(String Loopback, String Device, String cmdSet,
            int Num_row, String command, boolean finalCollectionCommand) {
        return readStreamToFile(Loopback, Device, cmdSet, Num_row, command, finalCollectionCommand, true);
    }

    private CommandReadResult readStreamToFile(String Loopback, String Device, String cmdSet,
            int Num_row, String command, boolean finalCollectionCommand, boolean allowFallback) {
        byte[] buffer = new byte[8192]; // buffer 8KB
        int bytesRead;
        boolean sshGatewayConnection = isSshGatewayConnection();
        String consolePrefix = buildConsoleNodePrefix(Num_row, Loopback, Device);
        CommandReadResult result = CommandReadResult.prompt();
        String requiredNode = "lldp-link_optic".equals(normalizeCmdSetFamily(cmdSet))
                ? resolveLogDeviceName(Device) : "";
        boolean exitCommand = isStandaloneNodeExitCommand(command);

        File logFile = prepareFreshLogFile(Loopback, Device, cmdSet, Num_row);
        System.out.println("[LOG]" + consolePrefix + " " + logFile.getName());

        try ( BufferedOutputStream outFile = new BufferedOutputStream(new FileOutputStream(logFile, true))) {
            long startTime = System.currentTimeMillis();
            long lastData = startTime;
            final long maxWaitMs = getCommandMaxWaitMs();
            final long idleTimeoutMs = getCommandIdleTimeoutMs();
            final long promptSettleMs = getCommandPromptSettleMs();

            List<String> promptCandidates = expandStreamPromptCandidates(
                    buildPromptCandidates(logFile, Device, cmdSet, s),
                    sshGatewayConnection,
                    command);
            String[] safePatterns = promptCandidates.toArray(new String[0]);
            String[] normalizedPatterns = normalizePatterns(safePatterns);
            System.out.println(formatPromptWaitMessage(Num_row, Loopback, Device, promptCandidates, command));

            //  
            if (sshGatewayConnection) {
                drainPendingSshStreamToLog(outFile);
                appendSentCommandToStreamLog(outFile, resolveSshCommandLogPrompt(Device, cmdSet), command);
            }
            write(command);
            sleepQuietly(sshGatewayConnection ? 15 : 150);

            StringBuilder response = new StringBuilder(1024);
            StringBuilder lowerTail = new StringBuilder(512);
            boolean waitForPrompt = !promptCandidates.isEmpty();

            if (sshGatewayConnection) {
                result = readStreamToFileSsh(outFile, promptCandidates, startTime, maxWaitMs, idleTimeoutMs,
                        consolePrefix, requiredNode, exitCommand);
                if (result.promptDetected) {
                    System.out.println("[PROMPT-OK]" + consolePrefix + " SSH prompt/menu");
                }
            } else {
                result = CommandReadResult.ioError("stream ended before prompt");
                while ((bytesRead = in.read(buffer)) != -1) {
                    if (bytesRead > 0) {
                        outFile.write(buffer, 0, bytesRead);

                        String chunk = new String(buffer, 0, bytesRead);
                        appendLowerTail(lowerTail, chunk, READ_MATCH_WINDOW_CHARS);

                        if (waitForPrompt) {
                            response.append(chunk);
                            if (response.length() > 4096) {
                                response.delete(0, response.length() - 4096);
                            }
                        }
                        lastData = System.currentTimeMillis();

                        String lowerSnapshot = lowerTail.toString();
                        if (containsRemoteSessionClosedText(lowerSnapshot)) {
                            result = CommandReadResult.remoteClosed(summarizeRemoteSessionCloseReason(lowerSnapshot));
                            break;
                        }

                        if (containsPaginationMarker(lowerTail)) {
                            sendPaginationSpace(out, lowerTail);
                        }

                        //   prompt   
                        char inspectChar = chunk.charAt(chunk.length() - 1);
                        if (waitForPrompt && shouldInspectReadBuffer(inspectChar, response.length())) {
                            String promptToken = extractPromptToken(lowerTail);
                            if (matchesCollectionPrompt(lowerTail, safePatterns, normalizedPatterns, requiredNode, exitCommand)) {
                                outFile.flush();
                                if (waitForStablePromptAndDrain(outFile, buffer, lowerTail, response,
                                        safePatterns, normalizedPatterns, promptSettleMs, requiredNode, exitCommand)) {
                                    System.out.println("[PROMPT-OK]" + consolePrefix + " "
                                            + summarizePromptForConsole(promptToken, response.toString(), Device, cmdSet));
                                    waitForPrompt = false;
                                    result = CommandReadResult.prompt(response.toString());
                                    break;
                                }
                                lastData = System.currentTimeMillis();
                                System.out.println("[PROMPT-WAIT]" + consolePrefix
                                        + " extra output arrived after prompt candidate; continue reading");
                            }
                        }
                    }

                    //  prompt   
                    long now = System.currentTimeMillis();
                    if (now - lastData > COMMAND_WAIT_LOG_INTERVAL_MS) {
                        System.out.println("[WAITING]" + consolePrefix + " prompt "
                                + formatDurationSeconds(now - startTime));
                        lastData = now;
                    }

                    if (now - startTime > maxWaitMs) {
                        String detail = "prompt wait exceeded " + formatDurationSeconds(maxWaitMs);
                        System.out.println("[END STREAM]" + consolePrefix + " " + detail);
                        result = CommandReadResult.timeout(detail);
                        break;
                    }
                }
            }

            double fileSizeKB = logFile.length() / 1024.0;
            System.out.printf("[LOG-SAVE]%s %s (%.1f KB)%n", consolePrefix, logFile.getName(), fileSizeKB);

        } catch (IOException e) {
            System.out.println("[ERROR-stream]" + consolePrefix + " " + e.getMessage());
            result = containsRemoteSessionClosedText(e.getMessage())
                    ? CommandReadResult.remoteClosed(summarizeRemoteSessionCloseReason(e.getMessage()))
                    : CommandReadResult.ioError(e.getMessage());
        }

        updateRuntimeDeviceNameFromLogFile(logFile, Device, cmdSet);
        logFile = renameLogToRuntimeDeviceNameIfNeeded(logFile, Loopback, Device, cmdSet, Num_row);
        normalizeSshCommandTranscript(logFile, command);
        String vendor = extractVendorPrefix(cmdSet);
        String fallback = allowFallback && result.promptDetected
                ? commandFallback(vendor, command, result.responseTail) : "";
        if (!fallback.isEmpty()) {
            System.out.println("[COMMAND-FALLBACK]" + consolePrefix + " " + command + " -> " + fallback);
            CommandReadResult recovered = readStreamToFile(Loopback, Device, cmdSet, Num_row,
                    fallback, finalCollectionCommand, false);
            if (recovered.promptDetected && !hasValidFallbackResponse(vendor, recovered.responseTail)) {
                return CommandReadResult.ioError("Command fallback returned no valid measurements: " + fallback);
            }
            return recovered;
        }
        if (finalCollectionCommand && exitCommand && !requiredNode.isEmpty()
                && (unverifiedCollectionResponse
                    || !hasCompleteCollectionTranscript(logFile, cmdSet, expectedCollectionCommands))) {
            // Persist the evidence so a later checkpoint cannot mistake first+quit
            // for a complete log and skip the retry.
            try {
                Files.write(logFile.toPath(), "\n[BOT-COLLECTION-INCOMPLETE] Command responses were not verified\n".getBytes(StandardCharsets.UTF_8),
                        java.nio.file.StandardOpenOption.APPEND);
            } catch (IOException e) {
                System.out.println("[WARN] Cannot mark incomplete collection: " + e.getMessage());
            }
            return CommandReadResult.ioError("incomplete command responses before exit");
        }
        if (result.remoteClosed && isExpectedStandaloneExitCompletion(logFile, command, result.detail)) {
            System.out.println("[EXIT-OK]" + consolePrefix + " "
                    + summarizeCommandForConsole(command) + " -> " + result.detail);
            return CommandReadResult.prompt();
        }
        // Check a verified final exit before remote-close recovery opens another session.
        if ((result.ioError || result.remoteClosed) && !sessionFailureRecorded && !failedAfterPassword
                && !unverifiedCollectionResponse
                && isCompleteLogAfterExitClose(logFile, cmdSet, command, finalCollectionCommand,
                        result.detail, expectedCollectionCommands)) {
            completedExitWarning = summarizeCommandForConsole(command) + " -> " + result.detail
                    + " (log verified complete)";
            return CommandReadResult.prompt();
        }
        if (result.remoteClosed) {
            if (!requiredNode.isEmpty() && !exitCommand) unverifiedCollectionResponse = true;
            if ("J".equals(vendor) && !requiredNode.isEmpty() && !exitCommand) {
                // Reconnecting is not completion of the interrupted command.
                // Let the bounded node retry start a fresh transcript from the
                // paging setup command instead of mixing partial sessions.
                String message = "[RECOVER-DEFER]" + consolePrefix + " "
                        + summarizeCommandForConsole(command) + " -> full collection retry required";
                System.out.println(message);
                logwork(message + "\n");
                return result;
            }
            boolean recovered = recoverRemoteClosedSession(Loopback, Device, cmdSet, Num_row, command, result.detail);
            return recovered
                    ? CommandReadResult.remoteClosedRecovered(result.detail)
                    : result;
        }
        return result;
    }

    private boolean waitForStablePromptAndDrain(BufferedOutputStream outFile,
            byte[] buffer,
            StringBuilder lowerTail,
            StringBuilder response,
            String[] safePatterns,
            String[] normalizedPatterns,
            long promptSettleMs, String requiredNode, boolean exitCommand) throws IOException {
        long stableStart = System.currentTimeMillis();
        long settleMs = Math.max(100L, promptSettleMs);

        while (System.currentTimeMillis() - stableStart < settleMs) {
            boolean gotMore = false;
            while (in != null && in.available() > 0) {
                int bytesRead = in.read(buffer);
                if (bytesRead <= 0) {
                    break;
                }

                outFile.write(buffer, 0, bytesRead);
                String chunk = new String(buffer, 0, bytesRead, StandardCharsets.UTF_8);
                appendLowerTail(lowerTail, chunk, READ_MATCH_WINDOW_CHARS);
                if (response != null) {
                    response.append(chunk);
                    if (response.length() > 4096) {
                        response.delete(0, response.length() - 4096);
                    }
                }
                if (containsPaginationMarker(lowerTail)) {
                    sendPaginationSpace(out, lowerTail);
                }
                gotMore = true;
            }

            if (gotMore) {
                outFile.flush();
                stableStart = System.currentTimeMillis();
            } else {
                sleepQuietly(25);
            }
        }

        String promptToken = extractPromptToken(lowerTail);
        String lowerSnapshot = lowerTail == null ? "" : lowerTail.toString();
        return matchesCollectionPrompt(lowerTail, safePatterns, normalizedPatterns, requiredNode, exitCommand);
    }

    static List<String> buildNokiaVprnArpCommands(String fullLog) {
        List<String> commands = new ArrayList<>();
        String marker = "show service service-using vprn";
        String log = fullLog == null ? "" : fullLog;
        int markerIndex = log.toLowerCase(Locale.ROOT).lastIndexOf(marker);
        if (markerIndex < 0) {
            return commands;
        }
        String section = log.substring(markerIndex + marker.length());
        LinkedHashSet<String> serviceIds = new LinkedHashSet<>();
        Pattern serviceRow = Pattern.compile("^\\s*(\\d+)\\s+VPRN\\b", Pattern.CASE_INSENSITIVE);
        for (String row : section.split("\\r?\\n")) {
            String trimmed = row.trim();
            if (trimmed.matches("^\\*?[A-Za-z]:.*#.*$")
                    || trimmed.startsWith("Matching Services")
                    || trimmed.startsWith("Connection closed by foreign host")) {
                break;
            }
            Matcher matcher = serviceRow.matcher(row);
            if (matcher.find()) {
                serviceIds.add(matcher.group(1));
            }
        }
        for (String serviceId : serviceIds) {
            commands.add("show router " + serviceId + " arp");
            commands.add("show router " + serviceId + " interface");
        }
        return commands;
    }

    private boolean executeCommandWithReconnect(String Loopback, String Device, String cmdSet, int Num_row, String command) {
        return executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, command, false);
    }

    private boolean executeCommandWithReconnect(String Loopback, String Device, String cmdSet,
            int Num_row, String command, boolean finalCollectionCommand) {
        CommandReadResult result = readStreamToFile(Loopback, Device, cmdSet, Num_row, command, finalCollectionCommand);
        return acceptCommandResult(Loopback, Device, cmdSet, Num_row, command, result);
    }

    private boolean acceptCommandResult(String Loopback, String Device, String cmdSet, int Num_row,
            String command, CommandReadResult result) {
        if (result == null) {
            return true;
        }
        if (result.promptDetected || (result.remoteClosed && result.recovered)) {
            return true;
        }

        String consolePrefix = buildConsoleNodePrefix(Num_row, Loopback, Device);
        String commandSummary = summarizeCommandForConsole(command);
        String detail = result.detail.isEmpty() ? "unknown error" : result.detail;

        if (result.remoteClosed) {
            String message = "[FAIL-REMOTE]" + consolePrefix + " " + commandSummary + " -> " + detail;
            System.out.println(message);
            logwork(message + "\n");
            recordSessionFailureOnce(Num_row, Loopback, Device, cmdSet, "_[Connection failed - remote closed]");
        } else if (result.timedOut) {
            String message = "[FAIL-TIMEOUT]" + consolePrefix + " " + commandSummary + " -> " + detail;
            System.out.println(message);
            logwork(message + "\n");
            recordSessionFailureOnce(Num_row, Loopback, Device, cmdSet, "_[Connection failed - command timeout]");
        } else if (result.ioError) {
            String message = "[FAIL-STREAM]" + consolePrefix + " " + commandSummary + " -> " + detail;
            System.out.println(message);
            logwork(message + "\n");
            recordSessionFailureOnce(Num_row, Loopback, Device, cmdSet,
                    "incomplete command responses before exit".equals(result.detail)
                            ? "_[Log validation failed - incomplete command responses]"
                            : "_[Connection failed - stream error]");
        }

        failedAfterPassword = true;
        disconnect();
        return false;
    }

    static boolean isCompleteLogAfterExitClose(File logFile, String cmdSet, String command,
            boolean finalCollectionCommand, String detail) {
        return isCompleteLogAfterExitClose(logFile, cmdSet, command, finalCollectionCommand, detail, null);
    }

    private static boolean isCompleteLogAfterExitClose(File logFile, String cmdSet, String command,
            boolean finalCollectionCommand, String detail, String[] expectedCommands) {
        if (!finalCollectionCommand || !isStandaloneNodeExitCommand(command)
                || !"lldp-link_optic".equals(normalizeCmdSetFamily(cmdSet))) {
            return false;
        }
        // Accept only explicit EOF or the logout echo misread as a remote close.
        // Timeouts, resets and arbitrary IO errors remain failures.
        if (!"stream ended before prompt".equals(detail)
                && !"SSH stream ended before prompt".equals(detail)
                && !("logout".equals(detail) && "logout".equalsIgnoreCase(safeTrim(command)))) {
            return false;
        }
        return BotGetLog_TrueCorp.isLogCompleteForCmdSet(logFile, cmdSet)
                && hasCompleteCollectionTranscript(logFile, cmdSet, expectedCommands);
    }

    static boolean hasCompleteCollectionTranscript(File logFile, String cmdSet) {
        return hasCompleteCollectionTranscript(logFile, cmdSet, null);
    }

    private static boolean hasCompleteCollectionTranscript(File logFile, String cmdSet, String[] expectedCommands) {
        String[] configured = expectedCommands == null ? new String[1024] : expectedCommands;
        int count = expectedCommands == null ? BotGetLog_TrueCorp.copyCachedCommands(cmdSet, configured) : configured.length;
        if (count < 3 || (expectedCommands == null && count >= configured.length) || logFile == null) return false;
        Matcher name = DAILY_LOG_FILE_PATTERN.matcher(logFile.getName());
        if (!name.matches()) return false;
        String device = name.group(3);
        List<String> commands = new ArrayList<>();
        List<StringBuilder> outputs = new ArrayList<>();
        List<Boolean> completedResponses = new ArrayList<>();
        // A description such as L2LINK#1 or Description:ME60E#3 is output,
        // not a command boundary. Match only the selected vendor's prompt
        // shape; still reject a genuine prompt naming a different device.
        String vendor = extractVendorPrefix(cmdSet);
        String promptPattern = "N".equals(vendor) ? "\\*?[AB]:[^\\s<>#]+#"
                : "HW".equals(vendor) ? "(?:HRP_[MS])?<[^<>\\s]+>"
                : "J".equals(vendor) ? "(?:[^\\s@>#]+@)*[A-Za-z0-9_.:-]+>"
                : "<[^<>\\s]+>|\\*?(?:[AB]:)?[^\\s<>#]+#|(?:[^\\s@]+@)+[^\\s>]+>";
        Pattern boundary = Pattern.compile("^\\s*(" + promptPattern + ")\\s*(.*?)\\s*$",
                Pattern.CASE_INSENSITIVE);
        // Device descriptions may contain truncated or legacy-encoded characters.
        // Replace undecodable bytes only while reading; retain the original log
        // and still require the exact device, command order and command output.
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                Files.newInputStream(logFile.toPath()), StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPLACE)
                        .onUnmappableCharacter(CodingErrorAction.REPLACE)))) {
            String raw;
            while ((raw = reader.readLine()) != null) {
                String line = stripTerminalControlSequences(raw).trim();
                Matcher match = boundary.matcher(line);
                if (match.matches()) {
                    if (!sanitizeDeviceNameForFileName(device).equalsIgnoreCase(
                            sanitizeDeviceNameForFileName(extractNodeNameFromPromptToken(match.group(1))))) return false;
                    String command = match.group(2).trim().toLowerCase(Locale.ROOT);
                    // Junos redraws a long echoed command as a shortened suffix.
                    // Keep the response attached to the full command we recorded.
                    if ("J".equals(vendor) && command.startsWith("...") && !commands.isEmpty()
                            && command.length() > 3
                            && commands.get(commands.size() - 1).endsWith(command.substring(3).trim())) {
                        continue;
                    }
                    if (!completedResponses.isEmpty()) {
                        completedResponses.set(completedResponses.size() - 1, true);
                    }
                    if ("J".equals(vendor) && command.matches("(?:quit|exit|logout)\\s*connection closed by foreign host\\.?")) {
                        command = command.replaceFirst("\\s*connection closed by foreign host\\.?$", "");
                    }
                    if (!command.isEmpty()) {
                        commands.add(command);
                        outputs.add(new StringBuilder());
                        completedResponses.add(false);
                    }
                } else if (!outputs.isEmpty()) {
                    outputs.get(outputs.size() - 1).append(line).append('\n');
                }
            }
        } catch (IOException e) { return false; }
        int next = 1;
        for (int i = 0; i < commands.size(); i++) {
            String command = commands.get(i);
            if (next < count && command.equals(safeTrim(configured[next]).toLowerCase(Locale.ROOT))) next++;
            if ((command.startsWith("display ") || command.startsWith("show "))
                    && outputs.get(i).toString().trim().isEmpty()) {
                // ZTE legitimately returns no rows when no LACP members or LLDP
                // neighbors exist. Require the same device's next verified prompt.
                boolean emptyTable = "ZTE".equals(vendor)
                        && ("show lacp internal".equals(command) || "show lldp neighbor brief".equals(command));
                if (!emptyTable || !completedResponses.get(i)) return false;
            }
        }
        if (next != count) return false;
        // Nokia adds two detail commands for every port discovered by show port.
        if ("N".equals(extractVendorPrefix(cmdSet))) {
            int ports = commands.indexOf("show port");
            if (ports < 0) return false;
            Matcher port = Pattern.compile("(?m)^\\s*(\\d+/\\d+/(?:[a-zA-Z]\\d+|\\d+)(?:/\\d+)?)\\b").matcher(outputs.get(ports));
            while (port.find()) {
                String prefix = "show port " + port.group(1).toLowerCase(Locale.ROOT);
                if (!commands.contains(prefix) || !commands.contains(prefix + " ethernet lldp remote-info")) return false;
            }
        }
        return true;
    }

    private boolean executeNokiaMplsLspPathDetailCommands(String Loopback, String Device, String cmdSet, int Num_row) {
        try {
            Thread.sleep(300);

            String fileName = buildDailyLogFileName(Loopback, Device, cmdSet, Num_row);
            File logFile = new File(FileInput.getLog(), fileName);

            if (!logFile.exists()) {
                System.out.println("[N-MPLS_LSP] Log file not found: " + logFile.getAbsolutePath());
                return true;
            }

            List<String> lspNames = BotGetLog_TrueCorp.extractNokiaMplsLspNamesFromLog(logFile);
            if (lspNames.isEmpty()) {
                System.out.println("[N-MPLS_LSP] No LSP name found after 'show router mpls lsp'.");
                return true;
            }

            System.out.println("[N-MPLS_LSP] Found " + lspNames.size() + " LSPs -> sending path detail commands...");
            for (String lspName : lspNames) {
                String detailCmd = BotGetLog_TrueCorp.buildNokiaMplsLspPathDetailCommand(lspName);
                System.out.println("[N-MPLS_LSP CMD] " + detailCmd);
                if (!executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, detailCmd)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            System.out.println("[ERROR] N-MPLS_LSP phase failed: " + e.getMessage());
            return true;
        }
    }

    private void recordSessionFailureOnce(int Num_row, String Loopback, String Device, String cmdSet, String reason) {
        if (sessionFailureRecorded) {
            return;
        }
        sessionFailureRecorded = true;
        Connection_failed(Num_row, Loopback, Device, cmdSet, reason);
    }

    private boolean validateCollectedCommands(File logFile, int row, String ip, String device, String cmdSet) {
        if ("ZTE-LLDP-Link_OPTIC".equalsIgnoreCase(cmdSet)
                && com.java.shared.ZtePartialLog.inspect(logFile).isPartial()) return true;
        if (!hasWrongVendorSignal(logFile)) {
            return true;
        }
        recordSessionFailureOnce(row, ip, device, cmdSet,
                "_[CmdSet rejected - device reported command error]");
        // Emit the existing terminal failure contract, never END/SUCCESS, even
        // when all commands returned a prompt and the session exited normally.
        String event = String.format("[FAIL] %s (%s, %s) at %s - Device rejected one or more commands",
                ip, device, cmdSet, LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")));
        System.out.println(event);
        logwork(event + "\n");
        return false;
    }

    private boolean recoverRemoteClosedSession(String Loopback, String Device, String cmdSet,
            int Num_row, String command, String detail) {
        String consolePrefix = buildConsoleNodePrefix(Num_row, Loopback, Device);
        String reason = detail == null || detail.isEmpty() ? "remote session closed" : detail;
        String summary = summarizeCommandForConsole(command);

        System.out.println("[RECOVER]" + consolePrefix + " " + summary + " -> " + reason + " | reconnecting");
        logwork("[RECOVER] " + Loopback + " (" + Device + ", " + cmdSet + ") after "
                + summary + " -> " + reason + "\n");

        try {
            resetGatewayConnection();
            String gatewayReady = connectGateway(gatewayServerAddress, gatewayUsername, gatewayPassword);
            if (gatewayReady != null && !gatewayReady.isEmpty()) {
                LOG.append(gatewayReady);
            }

            writeLoopBack(Loopback);
            String preLoginOut = readPreLoginBanner(12000);
            if (preLoginOut != null && !preLoginOut.isEmpty()) {
                LOG.append(preLoginOut);
            }

            if (!restoreNodeSessionAfterReconnect(Loopback, Device, cmdSet, Num_row, preLoginOut)) {
                System.out.println("[RECOVER-FAIL]" + consolePrefix + " session restore failed after " + summary);
                logwork("[RECOVER-FAIL] Session restore failed after " + summary + " on " + Loopback + "\n");
                return false;
            }

            System.out.println("[RECOVER-OK]" + consolePrefix + " session restored after " + summary);
            logwork("[RECOVER-OK] Session restored after " + summary + " on " + Loopback + "\n");
            return true;
        } catch (Exception e) {
            System.out.println("[RECOVER-FAIL]" + consolePrefix + " reconnect error: " + e.getMessage());
            logwork("[RECOVER-FAIL] Reconnect error on " + Loopback + " -> " + e + "\n");
            return false;
        }
    }

    private boolean restoreNodeSessionAfterReconnect(String Loopback, String Device, String cmdSet,
            int Num_row, String preLoginOut) {
        nodeLoginCredentialSubmitted = false;
        boolean preLoginNokia = preLoginOut != null && preLoginOut.toLowerCase(Locale.ROOT).contains("ogin:");
        char loginVendorFamily = preLoginNokia ? 'N' : (cmdSet.charAt(0) == 'N' ? 'H' : cmdSet.charAt(0));
        boolean sshNodeLoginFlow = isSshGatewayConnection()
                && (cmdSet.charAt(0) == 'H' || cmdSet.charAt(0) == 'N' || cmdSet.charAt(0) == 'Z');

        if (sshNodeLoginFlow) {
            String resp = completeSshNodeLogin(Loopback, Device, cmdSet, preLoginOut, nodeUsername, nodePassword);
            appendLoginTranscriptDelta(LOG, preLoginOut, resp);
            if (resp == null || resp.isEmpty()
                    || resp.contains("[TIMEOUT-READ]")
                    || resp.contains("[TIMEOUT]")
                    || !hasNodeLoginSignal(resp)
                    || containsTransportFailureText(resp)) {
                logwork("[RECOVER-FAIL] SSH node login did not return a usable response at "
                        + Loopback + " | response: " + summarizeResponseForLog(resp, nodeUsername, nodePassword) + "\n");
                return false;
            }
            if (containsLoginFailureText(resp)
                    || (containsAuthPromptText(resp) && !hasInteractivePromptToken(resp))) {
                logwork("[RECOVER-FAIL] Username or password rejected during reconnect at "
                        + Loopback + " | response: " + summarizeResponseForLog(resp, nodeUsername, nodePassword) + "\n");
                return false;
            }
            updateRuntimeDeviceNameFromResponse(resp, Device, cmdSet);
            recordVerifiedCllsSuccess(resp, Device, cmdSet);
            if (!checkEnvCommand(cmdSet, Loopback, Device, Num_row, resp)) return false;
            return true;
        }

        if (loginVendorFamily == 'H' || loginVendorFamily == 'Z') {
            sleepQuietly(randomDelayMs(LOGIN_PROMPT_DELAY_BASE_MS, LOGIN_PROMPT_DELAY_JITTER_MS));
            if (!checkVendorLoginPrompt("Username:", "ogin:", "H/Z", Loopback, Device, cmdSet,
                    Num_row, LOG, preLoginOut, true)) {
                return false;
            }
            writeNodeLoginCredential(nodeUsername);
        } else if (loginVendorFamily == 'N') {
            sleepQuietly(randomDelayMs(LOGIN_PROMPT_DELAY_BASE_MS, LOGIN_PROMPT_DELAY_JITTER_MS));
            if (!checkVendorLoginPrompt("ogin:", "Username:", "N", Loopback, Device, cmdSet,
                    Num_row, LOG, preLoginOut, true)) {
                return false;
            }
            writeNodeLoginCredential(nodeUsername);
        } else if (cmdSet.charAt(0) == 'J') {
            LOG.append(Checklogin("ogin:"));
            if (LOG.toString().contains("Login_failed")) {
                return false;
            }
            writeNodeLoginCredential(nodeUsername);
        } else if (cmdSet.charAt(0) == 'O') {
            LOG.append(Checklogin(":"));
            if (LOG.toString().contains("Login_failed")) {
                return false;
            }
            writeNodeLoginCredential(nodeUsername);
        } else if (cmdSet.charAt(0) == 'L') {
            LOG.append(Checklogin("Username:"));
            if (LOG.toString().contains("Login_failed")) {
                return false;
            }
            write_NoShow(l2Username);
        }

        if (!sshNodeLoginFlow) {
            if (cmdSet.charAt(0) == 'L') {
                LOG.append(readUntil("ssword:"));
                write_NoShow(l2Password);
            } else if (cmdSet.charAt(0) == 'O') {
                LOG.append(readUntil(":"));
                writeNodeLoginCredential(nodePassword);
            } else {
                String passwordPrompt = readUntil("ssword:");
                LOG.append(passwordPrompt);
                if ((cmdSet.charAt(0) == 'H' || cmdSet.charAt(0) == 'N' || cmdSet.charAt(0) == 'Z')
                        && (isTimeoutResponse(passwordPrompt)
                        || containsTransportFailureText(passwordPrompt)
                        || !containsPasswordPromptText(passwordPrompt))) {
                    logwork("[RECOVER-FAIL] Node did not present a password prompt at " + Loopback
                            + " | response: " + summarizeResponseForLog(passwordPrompt, nodeUsername, nodePassword) + "\n");
                    return false;
                }
                writeNodeLoginCredential(nodePassword);
            }

            if (cmdSet.charAt(0) == 'J') {
                String resp = readUntil(">");
                LOG.append(resp);
                if (resp == null
                        || resp.contains("[TIMEOUT-READ]")
                        || resp.contains("[TIMEOUT]")
                        || resp.contains("[TIMEOUT-READ-LIMIT]")) {
                    return false;
                }
                if ("lldp-link_optic".equals(normalizeCmdSetFamily(cmdSet))
                        && !acceptJuniperLoginPrompt(resp, Device)) return false;
                recordVerifiedCllsSuccess(resp, Device, cmdSet);
                write("");
            } else if (cmdSet.charAt(0) == 'H' || cmdSet.charAt(0) == 'N' || cmdSet.charAt(0) == 'Z') {
                String resp = waitForPostPasswordPrompt(Loopback, nodeUsername, nodePassword);
                LOG.append(resp);
                if (resp == null
                        || resp.contains("[TIMEOUT-READ]")
                        || resp.contains("[TIMEOUT]")
                        || containsLoginFailureText(resp)
                        || (containsAuthPromptText(resp) && !hasInteractivePromptToken(resp))) {
                    return false;
                }

                updateRuntimeDeviceNameFromResponse(resp, Device, cmdSet);
                recordVerifiedCllsSuccess(resp, Device, cmdSet);
                if (!checkEnvCommand(cmdSet, Loopback, Device, Num_row, resp)) {
                    return false;
                }
                write("");
            } else if (cmdSet.charAt(0) == 'O') {
                String loginResponse = readUntil(">");
                LOG.append(loginResponse);
                recordVerifiedCllsSuccess(loginResponse, Device, cmdSet);
                write("enable");
                LOG.append(readUntil("#"));
                write("configure terminal");
                LOG.append(readUntil("#"));
                write("");
            } else if (cmdSet.charAt(0) == 'L') {
                LOG.append(readUntil(">"));
                write("system-view");
                readUntil("]");
                write("user-interface vty 0 4");
                readUntil("]");
                write("screen-length 0");
                readUntil("]");
                write("q");
                readUntil("]");
                write("q");
                readUntil(">");
                write("");
            }
        }

        if (cmdSet.charAt(0) == 'N') {
            sleepQuietly(randomDelayMs(
                    NOKIA_POST_LOGIN_DELAY_BASE_MS,
                    NOKIA_POST_LOGIN_DELAY_JITTER_MS));
        }
        return true;
    }

//  Background Thread  Wrong Vendor - 2 -
    private static volatile boolean backgroundMonitorsActive = true;
    private static volatile boolean backgroundMonitorsSuppressed = false;
    private static Thread wrongVendorMonitorThread = null;
    private static final Map<String, Long> completedLogCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<String> activeLogSessions = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.ConcurrentMap<String, MonitorScanState> wrongVendorScanCache
            = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentMap<String, MonitorScanState> commandMonitorScanCache
            = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentMap<String, MonitorScanState> connFailMonitorScanCache
            = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class MonitorScanState {

        final long lastModified;
        final long fileSize;
        final long nextCheckAtMs;

        MonitorScanState(long lastModified, long fileSize, long nextCheckAtMs) {
            this.lastModified = lastModified;
            this.fileSize = fileSize;
            this.nextCheckAtMs = nextCheckAtMs;
        }
    }

    private void clearActiveLogSession() {
        if (activeLogSessionPath != null) {
            activeLogSessions.remove(activeLogSessionPath);
            activeLogSessionPath = null;
        }
        activeLogSessionIdentity = null;
        activeLogDateTag = null;
    }

    public static boolean isActiveLogSession(File file) {
        return file != null && activeLogSessions.contains(file.getAbsolutePath());
    }

    public static boolean hasActiveLogSessionFor(int rowNum, String loopback, String cmdSet) {
        for (String path : activeLogSessions) {
            if (path == null) {
                continue;
            }
            File file = new File(path);
            if (matchesDailyLogTarget(file.getName(), rowNum, loopback, cmdSet)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isRecentlyWrittenLog(File file) {
        return file != null
                && file.exists()
                && System.currentTimeMillis() - file.lastModified() < LOG_SAFE_DELETE_RECENT_THRESHOLD_MS;
    }

    public static boolean isProtectedLogFile(File file) {
        return isActiveLogSession(file) || isRecentlyWrittenLog(file);
    }

    public static boolean moveLogToArchiveIfSafe(File file, String reason) {
        return archiveWithNodeOwnership(file, reason, true);
    }

    public static boolean moveLogToArchiveIfInactive(File file, String reason) {
        return archiveWithNodeOwnership(file, reason, false);
    }

    private static boolean archiveWithNodeOwnership(File file, String reason, boolean protectRecent) {
        if (file == null || !file.exists()) return false;
        Matcher name = DAILY_LOG_FILE_PATTERN.matcher(file.getName());
        if (!name.matches()) return false;
        try (NodeCollectionLease lease = NodeCollectionLease.tryAcquire(file.getParentFile().toPath(), name.group(2))) {
            if (lease == null) {
                System.out.println("[DELETE-SKIP] Node collection owns log: " + file.getName());
                return false;
            }
            return protectRecent ? moveOwnedLogToArchiveIfSafe(file, reason)
                    : moveOwnedLogToArchiveIfInactive(file, reason);
        } catch (IOException failure) {
            System.out.println("[DELETE-SKIP] Cannot claim node log: " + failure.getMessage());
            return false;
        }
    }

    private static boolean moveOwnedLogToArchiveIfSafe(File file, String reason) {
        if (file == null || !file.exists()) {
            return false;
        }
        if (isActiveLogSession(file)) {
            System.out.println("[DELETE-SKIP] Active log is still running (" + reason + "): " + file.getName());
            return false;
        }
        if (isRecentlyWrittenLog(file)) {
            System.out.println("[DELETE-SKIP] Recently written log is protected (" + reason + "): " + file.getName());
            return false;
        }
        return moveLogToArchive(file, reason);
    }

    private static boolean moveOwnedLogToArchiveIfInactive(File file, String reason) {
        if (file == null || !file.exists()) {
            return false;
        }
        if (isActiveLogSession(file)) {
            System.out.println("[DELETE-SKIP] Active log is still running (" + reason + "): " + file.getName());
            return false;
        }
        return moveLogToArchive(file, reason);
    }

    private static boolean deleteLogIfSafe(File file, String reason) {
        return moveLogToArchiveIfSafe(file, reason);
    }

    private static boolean moveLogToArchive(File file, String reason) {
        try {
            if (ExistingLogPreservation.enabled()) {
                String cmdSet = extractCmdSetFromLogName(file.getName());
                if (BotGetLog_TrueCorp.isLogCompleteForCmdSet(file, cmdSet)) {
                    System.out.println("[LOG-PRESERVE] Complete log retained: " + file.getName());
                    return false;
                }
                if (ExistingLogPreservation.discardIncomplete() && isVerifiedIncompleteForRemoval(file)) {
                    Files.delete(file.toPath());
                    System.out.println("[INCOMPLETE-REMOVE] Verified incomplete log removed before replacement: " + file.getName());
                    return true;
                }
            }
            File archiveDir = resolveDeletedLogDir(file);
            if (!archiveDir.exists()) {
                archiveDir.mkdirs();
            }

            String archiveName = buildArchivedLogName(file.getName(), reason);
            Path target = new File(archiveDir, archiveName).toPath();
            if (ExistingLogPreservation.enabled()) {
                target = ExistingLogPreservation.archive(file.toPath(), archiveDir.toPath(), archiveName);
            } else {
                Files.move(file.toPath(), target, StandardCopyOption.REPLACE_EXISTING);
            }
            System.out.println("[DELETE-MOVE] Moved log to Deleted_Log (" + reason + "): " + target.toString());
            return true;
        } catch (Exception e) {
            System.out.println("[DELETE-FAIL] Cannot move log to Deleted_Log (" + reason + "): "
                    + file.getAbsolutePath() + " -> " + e.getMessage());
            return false;
        }
    }

    static boolean isVerifiedIncompleteForRemoval(File file) {
        // Completion=false also covers missing command metadata and I/O errors.
        // Removal therefore requires independent positive incomplete evidence.
        try {
            Path path = file.toPath();
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) return false;
            Matcher name = DAILY_LOG_FILE_PATTERN.matcher(file.getName());
            if (!name.matches()) return false;
            String cmdSet = name.group(4);
            String first = BotGetLog_TrueCorp.getCachedFirstCommand(cmdSet).trim();
            String last = BotGetLog_TrueCorp.getCachedLastCommand(cmdSet).trim();
            if (first.isEmpty() || !last.matches("(?i)quit|exit|logout")) return false;
            java.nio.file.attribute.BasicFileAttributes before = Files.readAttributes(path,
                    java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            byte[] bytes = Files.readAllBytes(path);
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            if (!isValidLogHead(file, name.group(3), cmdSet)) return false;
            String lower = stripTerminalControlSequences(text).toLowerCase(Locale.ROOT);
            if (!lower.contains(first.toLowerCase(Locale.ROOT))) return false;
            boolean incomplete = lower.contains("[bot-collection-incomplete]")
                    || !lower.contains(last.toLowerCase(Locale.ROOT));
            java.nio.file.attribute.BasicFileAttributes after = Files.readAttributes(path,
                    java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return incomplete && before.isRegularFile() && after.isRegularFile()
                    && before.size() == bytes.length && before.size() == after.size()
                    && before.lastModifiedTime().equals(after.lastModifiedTime())
                    && java.util.Objects.equals(before.fileKey(), after.fileKey());
        } catch (IOException | RuntimeException unknown) {
            return false; // Unknown/unreadable/changed files are retained, never removed.
        }
    }

    private static File resolveDeletedLogDir(File file) {
        File parent = file == null ? null : file.getParentFile();
        File outputDir = parent == null ? null : parent.getParentFile();
        if (outputDir == null) {
            outputDir = new File("_output");
        }
        return new File(outputDir, "Deleted_Log");
    }

    private static String buildArchivedLogName(String originalName, String reason) {
        String safeReason = reason == null ? "unknown" : reason.trim();
        if (safeReason.isEmpty()) {
            safeReason = "unknown";
        }
        safeReason = safeReason.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (safeReason.length() > 60) {
            safeReason = safeReason.substring(0, 60);
        }

        String ts = LocalDateTime.now().format(DELETED_LOG_TIMESTAMP_FORMATTER);
        if (originalName != null && originalName.toLowerCase(Locale.ROOT).endsWith(".txt")) {
            return originalName.substring(0, originalName.length() - 4)
                    + "_deleted_" + ts + "_" + safeReason + ".txt";
        }
        return String.valueOf(originalName) + "_deleted_" + ts + "_" + safeReason;
    }

    private static boolean isCachedCompletedLog(File file) {
        if (file == null) {
            return false;
        }
        String key = file.getAbsolutePath();
        Long cachedLastModified = completedLogCache.get(key);
        if (cachedLastModified == null) {
            return false;
        }
        if (!file.exists() || file.lastModified() != cachedLastModified.longValue()) {
            completedLogCache.remove(key);
            return false;
        }
        if (hasWrongVendorSignal(file)) {
            completedLogCache.remove(key);
            return false;
        }
        return true;
    }

    private static void markCompletedLog(File file) {
        if (file != null && file.exists() && !hasWrongVendorSignal(file)) {
            completedLogCache.put(file.getAbsolutePath(), file.lastModified());
        }
    }

    private static void rememberMonitorScan(java.util.concurrent.ConcurrentMap<String, MonitorScanState> cache, File file, long nextCheckAtMs) {
        if (cache == null || file == null || !file.exists()) {
            return;
        }
        cache.put(file.getAbsolutePath(),
                new MonitorScanState(file.lastModified(), file.length(), nextCheckAtMs));
    }

    private static void clearMonitorScan(java.util.concurrent.ConcurrentMap<String, MonitorScanState> cache, File file) {
        if (cache == null || file == null) {
            return;
        }
        cache.remove(file.getAbsolutePath());
    }

    private static boolean shouldSkipMonitorScan(java.util.concurrent.ConcurrentMap<String, MonitorScanState> cache, File file, long now) {
        if (cache == null || file == null || !file.exists()) {
            return false;
        }
        MonitorScanState state = cache.get(file.getAbsolutePath());
        if (state == null) {
            return false;
        }
        if (state.lastModified != file.lastModified() || state.fileSize != file.length()) {
            cache.remove(file.getAbsolutePath(), state);
            return false;
        }
        return now < state.nextCheckAtMs;
    }

    private static void pruneMonitorScanCache(java.util.concurrent.ConcurrentMap<String, MonitorScanState> cache, File[] logs) {
        if (cache == null || cache.isEmpty()) {
            return;
        }
        Set<String> livePaths = new HashSet<>();
        if (logs != null) {
            for (File log : logs) {
                if (log != null) {
                    livePaths.add(log.getAbsolutePath());
                }
            }
        }
        for (String path : new ArrayList<>(cache.keySet())) {
            if (!livePaths.contains(path)) {
                cache.remove(path);
            }
        }
    }

    private static boolean shouldBackgroundMonitorsRun() {
        return backgroundMonitorsActive && BotGetLog_TrueCorp.shouldBackgroundWorkersRun();
    }

    public static synchronized void stopBackgroundMonitors() {
        backgroundMonitorsActive = false;
        interruptMonitorThread(wrongVendorMonitorThread);
        interruptMonitorThread(commandMonitorThread);
        interruptMonitorThread(connFailMonitorThread);
        wrongVendorMonitorThread = null;
        commandMonitorThread = null;
        connFailMonitorThread = null;
    }

    public static synchronized void setBackgroundMonitorsSuppressed(boolean suppressed) {
        backgroundMonitorsSuppressed = suppressed;
        if (suppressed) {
            stopBackgroundMonitors();
        }
    }

    private static void interruptMonitorThread(Thread thread) {
        if (thread != null && thread.isAlive()) {
            thread.interrupt();
        }
    }

    public static synchronized void startWrongVendorMonitor(PathFile fileInput) {
        if (backgroundMonitorsSuppressed || ExistingLogPreservation.enabled()) {
            return;
        }
        backgroundMonitorsActive = true;
        if (wrongVendorMonitorThread != null && wrongVendorMonitorThread.isAlive()) {
            return;
        }

        wrongVendorMonitorThread = new Thread(() -> {
            System.out.println("[MONITOR]  Wrong Vendor Monitor started (every 60 sec, safety idle "
                    + formatDurationSeconds(getMonitorSafetyIdleMs()) + ")");
            DateTimeFormatter timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
            DateTimeFormatter dateFmt = DateTimeFormatter.ofPattern("yyyyMMdd");

            while (shouldBackgroundMonitorsRun()) {
                try {
                    Thread.sleep(60 * 1000); //  - 2 -

                    File logDir = new File(fileInput.getLog());
                    if (!logDir.exists()) {
                        System.out.println("[MONITOR]  Log directory not found: " + logDir.getAbsolutePath());
                        continue;
                    }

                    File[] logs = logDir.listFiles((dir, name) -> name.endsWith(".txt"));
                    if (logs == null || logs.length == 0) {
                        continue;
                    }
                    pruneMonitorScanCache(wrongVendorScanCache, logs);

                    long now = System.currentTimeMillis();
                    long safetyIdleMs = getMonitorSafetyIdleMs();
                    String today = LocalDateTime.now().format(dateFmt);
                    File wrongVendorLog = new File(fileInput.getLogWork(), "Node_WrongVendor_" + today + ".txt");

                    int checked = 0;
                    int deleted = 0;
                    int rerunTriggered = 0;

                    for (File f : logs) {
                        if (isCachedCompletedLog(f)) {
                            continue;
                        }
                        if (isActiveLogSession(f)) {
                            continue;
                        }
                        // Keep usable device-timeout captures. Strict validators still select daily repairs.
                        if (com.java.shared.ZtePartialLog.inspect(f).isPartial()) continue;
                        if (shouldSkipMonitorScan(wrongVendorScanCache, f, now)) {
                            continue;
                        }
                        long idleTime = now - f.lastModified();
                        if (idleTime < safetyIdleMs) {
                            rememberMonitorScan(wrongVendorScanCache, f, f.lastModified() + safetyIdleMs);
                            continue;
                        }
                        checked++;
                        boolean isWrongVendor = hasWrongVendorSignal(f);
                        if (!isWrongVendor && hasCompletedSessionTail(f)) {
                            markCompletedLog(f);
                            clearMonitorScan(wrongVendorScanCache, f);
                            continue;
                        }

                        if (isWrongVendor) {
                            deleted++;
                            BotGetLog_TrueCorp.recordVendorFailure();
                            String timestamp = LocalDateTime.now().format(timeFmt);
                            Matcher matcher = DAILY_LOG_FILE_PATTERN.matcher(f.getName());
                            boolean parsed = matcher.find();
                            int numRow = parsed ? Integer.parseInt(matcher.group(1)) : -1;
                            String loopback = parsed ? matcher.group(2) : "";
                            String device = parsed ? matcher.group(3) : "";
                            String cmdSet = parsed ? matcher.group(4) : "";
                            String rerunCmdSet = parsed ? adjustCmdSetVendorFromLog(f, cmdSet) : cmdSet;
                            boolean groupEligible = parsed && getRetryFlagFromExcelStatic(fileInput, numRow);
                            String action = groupEligible
                                    ? "Wrong vendor detected - auto deleted and node re-executed as " + rerunCmdSet
                                    : "Wrong vendor detected - auto deleted";

                            //  - log wrong vendor
                            try ( FileWriter fw = new FileWriter(wrongVendorLog, true)) {
                                fw.write(String.format("[AUTO]%s,%s,[%s]\n",
                                        timestamp, f.getName(), action));
                            }

                            // - 
                            boolean removedWrongVendor = deleteLogIfSafe(f, "wrong vendor monitor");
                            if (removedWrongVendor) {
                                System.out.println("[MONITOR] - Deleted wrong vendor file: " + f.getName());
                                clearMonitorScan(wrongVendorScanCache, f);
                            } else {
                                rememberMonitorScan(wrongVendorScanCache, f, f.lastModified() + LOG_SAFE_DELETE_RECENT_THRESHOLD_MS);
                            }

                            if (!removedWrongVendor) {
                                System.out.printf("[MONITOR]  Skip wrong-vendor re-run because log is protected: %s%n", f.getName());
                            } else if (!parsed) {
                                System.out.printf("[MONITOR]  Skip wrong-vendor re-run because filename cannot be parsed: %s%n", f.getName());
                            } else if (!groupEligible) {
                                System.out.printf("[MONITOR]  Skip wrong-vendor re-run because Group != Y: %s%n", f.getName());
                            } else {
                                rerunTriggered++;
                                BotGetLog_TrueCorp.RerunNode(numRow, loopback, device, rerunCmdSet);
                                System.out.printf("[MONITOR]  Wrong-vendor recheck triggered for %s (%s, %s -> %s)%n",
                                        loopback, device, cmdSet, rerunCmdSet);
                            }
                        } else {
                            rememberMonitorScan(wrongVendorScanCache, f, Long.MAX_VALUE);
                        }
                    }

                    //   summary log -
                    String summary = String.format("[MONITOR]  %s - Checked: %d, WrongVendorDeleted: %d, Rechecked: %d",
                            LocalDateTime.now().format(timeFmt), checked, deleted, rerunTriggered);
                    System.out.println(summary);

                    try ( FileWriter fw = new FileWriter(fileInput.getLogWork() + "\\MonitorLog.txt", true)) {
                        fw.write(summary + "\n");
                    }

                } catch (InterruptedException e) {
                    System.out.println("[MONITOR]  Stopped Wrong Vendor Monitor.");
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    if (!shouldBackgroundMonitorsRun()) {
                        break;
                    }
                    System.out.println("[MONITOR]  Unexpected error: " + e.getMessage());
                }
            }
        });

        wrongVendorMonitorThread.setDaemon(true); // - background
        wrongVendorMonitorThread.start();
    }
//  Background Thread  Command Completion - 2 -
//  Background Thread  Command Completion - 2 -
//  Background Thread  Command Completion - 2 -

    private static boolean hasCompletedSessionTail(File file) {
        if (file == null || !file.exists()) {
            return false;
        }
        String cmdSet = extractCmdSetFromLogName(file.getName());
        return BotGetLog_TrueCorp.isLogCompleteForCmdSet(file, cmdSet);
    }

    private static Thread commandMonitorThread = null;

    public static synchronized void startCommandCompletionMonitor(PathFile fileInput) {
        if (backgroundMonitorsSuppressed || ExistingLogPreservation.enabled()) {
            return;
        }
        backgroundMonitorsActive = true;
        if (commandMonitorThread != null && commandMonitorThread.isAlive()) {
            return;
        }

        commandMonitorThread = new Thread(() -> {
            System.out.println("[MONITOR]  Command Completion Monitor started (every 60 sec, safety idle "
                    + formatDurationSeconds(getMonitorSafetyIdleMs()) + ")");
            DateTimeFormatter timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
            DateTimeFormatter dateFmt = DateTimeFormatter.ofPattern("yyyyMMdd");

            while (shouldBackgroundMonitorsRun()) {
                try {
                    Thread.sleep(60 * 1000); //  - 2 -

                    File logDir = new File(fileInput.getLog());
                    if (!logDir.exists()) {
                        System.out.println("[MONITOR]  Log directory not found: " + logDir.getAbsolutePath());
                        continue;
                    }

                    File[] logs = logDir.listFiles((dir, name) -> name.endsWith(".txt"));
                    if (logs == null || logs.length == 0) {
                        continue;
                    }
                    pruneMonitorScanCache(commandMonitorScanCache, logs);

                    String today = LocalDateTime.now().format(dateFmt);
                    File recheckFile = new File(fileInput.getLogWork(), "Node_Recheck_" + today + ".txt");
                    long now = System.currentTimeMillis();
                    long safetyIdleMs = getMonitorSafetyIdleMs();

                    int checked = 0, rechecked = 0;

                    for (File f : logs) {
                        if (isCachedCompletedLog(f)) {
                            continue;
                        }
                        if (isActiveLogSession(f)) {
                            continue;
                        }
                        // Keep usable device-timeout captures. Strict validators still select daily repairs.
                        if (com.java.shared.ZtePartialLog.inspect(f).isPartial()) continue;
                        if (shouldSkipMonitorScan(commandMonitorScanCache, f, now)) {
                            continue;
                        }
                        checked++;

                        long idleTime = now - f.lastModified();
                        if (idleTime < safetyIdleMs) {
                            rememberMonitorScan(commandMonitorScanCache, f, f.lastModified() + safetyIdleMs);
                            continue;
                        }

                        //  
                        Matcher matcher = DAILY_LOG_FILE_PATTERN.matcher(f.getName());
                        if (!matcher.find()) {
                            rememberMonitorScan(commandMonitorScanCache, f, Long.MAX_VALUE);
                            continue;
                        }

                        int numRow = Integer.parseInt(matcher.group(1));
                        String loopback = matcher.group(2);
                        String device = matcher.group(3);
                        String cmdSet = matcher.group(4);
                        boolean groupEligible = getRetryFlagFromExcelStatic(fileInput, numRow);

                        boolean validHead = isValidLogHead(f, device, cmdSet);
                        if (!validHead) {
                            if (!groupEligible) {
                                System.out.printf("[MONITOR]  Skip invalid-head auto action because Group != Y: %s%n", f.getName());
                                rememberMonitorScan(commandMonitorScanCache, f, Long.MAX_VALUE);
                                continue;
                            }
                            System.out.printf("[MONITOR]  Invalid log head for %s%n", f.getName());
                            boolean shouldRerun = !hasConnectionFailureLog(f);
                            boolean removedInvalidHead = deleteLogIfSafe(f, "invalid-head monitor");
                            if (removedInvalidHead) {
                                System.out.println("[MONITOR] - Deleted invalid-head file: " + f.getName());
                            }
                            clearMonitorScan(commandMonitorScanCache, f);
                            if (removedInvalidHead && shouldRerun) {
                                BotGetLog_TrueCorp.RerunNode(numRow, loopback, device, cmdSet);
                            } else if (!removedInvalidHead) {
                                rememberMonitorScan(commandMonitorScanCache, f, f.lastModified() + LOG_SAFE_DELETE_RECENT_THRESHOLD_MS);
                            }
                            Thread.sleep(1000);
                            continue;
                        }

                        //   session   rerun  vendor/cmdSet 
                        if (hasCompletedSessionTail(f)) {
                            markCompletedLog(f);
                            clearMonitorScan(commandMonitorScanCache, f);
                            System.out.printf("[MONITOR]  Completed log cached, skipping future checks: %s%n", f.getName());
                            continue;
                        }

                        String lastCmd = getLastCommandFromExcelStatic(fileInput, cmdSet);
                        if (lastCmd == null || lastCmd.isEmpty()) {
                            BotGetLog_TrueCorp.recordCmdSetFailure();
                            rememberMonitorScan(commandMonitorScanCache, f, Long.MAX_VALUE);
                            continue;
                        }

                        //  -
                        boolean found = false;
                        boolean connectionFailureLog = false;
                        String lastLine = "";
                        String cleanCmd = lastCmd.replaceAll("[^a-zA-Z0-9#:/\\- ]", "").toLowerCase();
                        try ( BufferedReader br = new BufferedReader(new FileReader(f))) {
                            String line;
                            while ((line = br.readLine()) != null) {
                                lastLine = line.trim();
                                String cleanLine = line.replaceAll("[^a-zA-Z0-9#:/\\- ]", "").toLowerCase();
                                if (cleanLine.contains(cleanCmd)) {
                                    found = true;
                                }
                                if (containsConnectionFailureSignal(line)) {
                                    connectionFailureLog = true;
                                }
                            }
                        }

                        //   command incomplete -> classify rerun type
                        String incompleteReason = found
                                ? "missing session end"
                                : "missing '" + lastCmd + "'";
                        if (!found || groupEligible) {
                            if (!groupEligible) {
                                System.out.printf("[MONITOR]  Skip incomplete auto action because Group != Y: %s%n", f.getName());
                                rememberMonitorScan(commandMonitorScanCache, f, Long.MAX_VALUE);
                                continue;
                            }
                            System.out.printf("[MONITOR]  Incomplete log for %s (%s) - %s - last line='%s'%n",
                                    device, loopback, incompleteReason, lastLine);
                            if (!connectionFailureLog) {
                                BotGetLog_TrueCorp.recordIncompleteFailure();
                            }

                            boolean removedIncomplete = deleteLogIfSafe(f, "incomplete command monitor");
                            if (removedIncomplete) {
                                System.out.println("[MONITOR] - Deleted incomplete file: " + f.getName());
                            } else {
                                rememberMonitorScan(commandMonitorScanCache, f, f.lastModified() + LOG_SAFE_DELETE_RECENT_THRESHOLD_MS);
                                System.out.println("[MONITOR]  Skip incomplete re-run because log is protected: " + f.getName());
                                continue;
                            }
                            clearMonitorScan(commandMonitorScanCache, f);

                            String ts = LocalDateTime.now().format(timeFmt);
                            try ( FileWriter fw = new FileWriter(fileInput.getLogWork() + "\\MonitorLog.txt", true)) {
                                fw.write(String.format("[MONITOR] %s - Deleted incomplete log %s (%s)\n",
                                        ts, f.getName(), incompleteReason));
                            }

                            if (connectionFailureLog) {
                                System.out.println("[MONITOR]  Skip re-run because monitor determined this as connection failure.");
                            } else if (groupEligible) {
                                rechecked++;
                                String timestamp = LocalDateTime.now().format(timeFmt);

                                try ( FileWriter fw = new FileWriter(recheckFile, true)) {
                                    fw.write(String.format("[AUTO]%s,%s,[Incomplete log: %s - Node re-executed]\n",
                                            timestamp, f.getName(), incompleteReason));
                                }

                                BotGetLog_TrueCorp.RerunNode(numRow, loopback, device, cmdSet);
                                System.out.printf("[MONITOR]  Recheck triggered for %s (%s, %s)%n", loopback, device, cmdSet);

                                try ( FileWriter fw = new FileWriter(fileInput.getLogWork() + "\\MonitorLog.txt", true)) {
                                    fw.write(String.format("[MONITOR]  %s - Recheck node %s (%s, %s)\n",
                                            LocalDateTime.now().format(timeFmt), loopback, device, cmdSet));
                                }
                            } else {
                                //  Re-run node now
                                System.out.printf("[MONITOR]  Immediate re-run node %s (%s, %s)%n", loopback, device, cmdSet);
                                try {
                                    BotGetLog_TrueCorp.RerunNode(numRow, loopback, device, cmdSet);
                                } catch (Exception e) {
                                    System.out.println("[MONITOR]  Immediate re-run error: " + e.getMessage());
                                }

                                try ( FileWriter fw = new FileWriter(fileInput.getLogWork() + "\\MonitorLog.txt", true)) {
                                    fw.write(String.format("[MONITOR] %s - Triggered immediate re-run for %s (%s, %s)\n",
                                            LocalDateTime.now().format(timeFmt), loopback, device, cmdSet));
                                }
                            }

                            Thread.sleep(1000); //  thread
                            continue;
                        }

                        rememberMonitorScan(commandMonitorScanCache, f, Long.MAX_VALUE);
                    }

                    //  
                    String summary = String.format("[MONITOR] %s - Checked:%d | Rechecked:%d",
                            LocalDateTime.now().format(timeFmt), checked, rechecked);
                    System.out.println(summary);
                    try ( FileWriter fw = new FileWriter(fileInput.getLogWork() + "\\MonitorLog.txt", true)) {
                        fw.write(summary + "\n");
                    }

                } catch (InterruptedException e) {
                    System.out.println("[MONITOR]  Command Completion Monitor stopped.");
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    if (!shouldBackgroundMonitorsRun()) {
                        break;
                    }
                    System.out.println("[MONITOR]  Unexpected error: " + e.getMessage());
                }
            }
        });

        commandMonitorThread.setDaemon(true);
        commandMonitorThread.start();
    }

//  - sheet cmdSet
    private static String getLastCommandFromExcelStatic(PathFile fileInput, String cmdSet) {
        String cached = BotGetLog_TrueCorp.getCachedLastCommand(cmdSet);
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }
        try {
            File excelFile = new File(fileInput.getUserInterface_Input());
            try ( Workbook workbook = openWorkbookReadOnly(excelFile)) {
                Sheet sheet = workbook.getSheet("cmdSet");
                for (int j = 0; j < sheet.getRow(0).getLastCellNum(); j++) {
                    String name = BotGetLog_TrueCorp.getCellValue(sheet.getRow(0).getCell(j));
                    if (cmdSet.equalsIgnoreCase(name)) {
                        String lastCmd = "";
                        Iterator<Row> rows = sheet.rowIterator();
                        while (rows.hasNext()) {
                            Row r = rows.next();
                            if (r.getCell(j) != null) {
                                String val = BotGetLog_TrueCorp.getCellValue(r.getCell(j));
                                if (val != null && !val.trim().isEmpty()) {
                                    lastCmd = val.trim();
                                }
                            }
                        }
                        return lastCmd;
                    }
                }
            }
        } catch (Exception e) {
            System.out.println("[MONITOR]  Error reading Excel cmdSet: " + e.getMessage());
        }
        return null;
    }

//   Group = Y  sheet deviceList
    private static boolean getRetryFlagFromExcelStatic(PathFile fileInput, int rowNum) {
        if (BotGetLog_TrueCorp.isRetryEnabledForRow(rowNum)) {
            return true;
        }
        try {
            File excelFile = new File(fileInput.getUserInterface_Input());
            try ( Workbook workbook = openWorkbookReadOnly(excelFile)) {
                Sheet sheet = BotGetLog_TrueCorp.getSheetAny(workbook, "deviceList_TRUE", "deviceList");
                if (sheet == null) {
                    return false;
                }
                Row row = sheet.getRow(rowNum);
                if (row == null) {
                    return false;
                }

                if (row.getCell(0) != null) { //   Group
                    String retry = BotGetLog_TrueCorp.getCellValue(row.getCell(0));
                    return retry != null && retry.trim().equalsIgnoreCase("Y");
                }
            }
        } catch (Exception e) {
            System.out.println("[MONITOR]  Error reading Excel deviceList: " + e.getMessage());
        }
        return false;
    }

    private static boolean hasConnectionFailureLog(File logFile) {
        try ( BufferedReader br = new BufferedReader(new FileReader(logFile))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (containsConnectionFailureSignal(line)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private static boolean containsConnectionFailureSignal(String text) {
        if (text == null) {
            return false;
        }
        String line = text.toLowerCase();
        return line.contains("connection failed")
                || line.contains("connection timed out")
                || line.contains("unable to connect")
                || line.contains("cannot connect")
                || line.contains("connection refused")
                || line.contains("sam-bb connection to node timed out")
                || line.contains("no response after password")
                || line.contains("telnet read timed out")
                || line.contains("connectexception")
                || line.contains("[error] telnet");
    }
    //  Background Thread  Connection Fail - 2 -
//  Background Thread  Connection Fail  ( < 3KB  fail)
    private static Thread connFailMonitorThread = null;

    public static synchronized void startConnectionFailMonitor(PathFile fileInput) {
        if (backgroundMonitorsSuppressed || ExistingLogPreservation.enabled()) {
            return;
        }
        backgroundMonitorsActive = true;
        //  
        if (connFailMonitorThread != null && connFailMonitorThread.isAlive()) {
            return;
        }

        connFailMonitorThread = new Thread(() -> {

            DateTimeFormatter timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
            DateTimeFormatter dateFmt = DateTimeFormatter.ofPattern("yyyyMMdd");

            while (shouldBackgroundMonitorsRun()) {
                try {
                    Thread.sleep(60 * 1000); //  - 2 -

                    File logDir = new File(fileInput.getLog());
                    if (!logDir.exists()) {
                        continue;
                    }

                    File[] logs = logDir.listFiles((dir, name) -> name.endsWith(".txt"));
                    if (logs == null || logs.length == 0) {
                        continue;
                    }
                    pruneMonitorScanCache(connFailMonitorScanCache, logs);

                    String today = LocalDateTime.now().format(dateFmt);
                    File incompleteLog = new File(fileInput.getLogWork(), "Node_IncompleteLog_" + today + ".txt");
                    long now = System.currentTimeMillis();
                    long safetyIdleMs = getMonitorSafetyIdleMs();

                    int checked = 0;
                    int deleted = 0;

                    for (File f : logs) {
                        if (isCachedCompletedLog(f)) {
                            continue;
                        }
                        if (isActiveLogSession(f)) {
                            continue;
                        }
                        // Keep usable device-timeout captures. Strict validators still select daily repairs.
                        if (com.java.shared.ZtePartialLog.inspect(f).isPartial()) continue;
                        if (shouldSkipMonitorScan(connFailMonitorScanCache, f, now)) {
                            continue;
                        }
                        checked++;

                        long idleTime = now - f.lastModified();
                        if (idleTime < safetyIdleMs) {
                            rememberMonitorScan(connFailMonitorScanCache, f, f.lastModified() + safetyIdleMs);
                            continue;
                        }
                        if (hasCompletedSessionTail(f)) {
                            markCompletedLog(f);
                            clearMonitorScan(connFailMonitorScanCache, f);
                            continue;
                        }

                        //   cmdSet
                        long fileSize = f.length();
                        double perCommandKB = 0.15;
                        int commandCount = 1; // default = 1

//   cmdSet   [5]10.167.1.1_NODEX_N-OPTICAL_2025-11-03.txt
                        Matcher matcher = DAILY_LOG_FILE_PATTERN.matcher(f.getName());
                        String cmdSet = "";
                        if (matcher.find()) {
                            cmdSet = matcher.group(4);
                        }

                        int cachedCommandCount = BotGetLog_TrueCorp.getCachedCommandCount(cmdSet);
                        if (cachedCommandCount > 0) {
                            commandCount = cachedCommandCount;
                        } else {
                            try {
                                File excelFile = new File(fileInput.getUserInterface_Input());
                                try ( Workbook workbook = openWorkbookReadOnly(excelFile)) {
                                    Sheet sheet = workbook.getSheet("cmdSet");
                                    for (int j = 0; j < sheet.getRow(0).getLastCellNum(); j++) {
                                        String header = BotGetLog_TrueCorp.getCellValue(sheet.getRow(0).getCell(j));
                                        if (cmdSet.equalsIgnoreCase(header)) {
                                            int count = 0;
                                            Iterator<Row> rows = sheet.rowIterator();
                                            while (rows.hasNext()) {
                                                Row r = rows.next();
                                                if (r.getCell(j) != null) {
                                                    String val = BotGetLog_TrueCorp.getCellValue(r.getCell(j));
                                                    if (val != null && !val.trim().isEmpty()) {
                                                        count++;
                                                    }
                                                }
                                            }
                                            commandCount = Math.max(1, count);
                                            break;
                                        }
                                    }
                                }
                            } catch (Exception e) {
                                System.out.println("[MONITOR]  Error reading Excel for " + cmdSet + ": " + e.getMessage());
                            }
                        }

//   (0.15 KB )
                        double sizeLimitKB = perCommandKB * commandCount;

                        if (fileSize == 0L) {
                            // Keep 0KB files for command completion monitor to re-run.
                            rememberMonitorScan(connFailMonitorScanCache, f, Long.MAX_VALUE);
                            continue;
                        }

                        if (fileSize < sizeLimitKB * 1024) {
                            String timestamp = LocalDateTime.now().format(timeFmt);
                            try ( FileWriter fw = new FileWriter(incompleteLog, true)) {
                                fw.write(String.format("[AUTO]%s,%s,[File too small (%.2f KB < %.2f KB; %d cmds) - auto deleted as incomplete log]\n",
                                        timestamp, f.getName(), fileSize / 1024.0, sizeLimitKB, commandCount));
                            }

                            if (deleteLogIfSafe(f, "small connection-fail monitor")) {
                                deleted++;
                                System.out.printf("[MONITOR]  Deleted small log: %s (%.2f KB < %.2f KB; %d cmds)%n",
                                        f.getName(), fileSize / 1024.0, sizeLimitKB, commandCount);
                                clearMonitorScan(connFailMonitorScanCache, f);
                            } else {
                                rememberMonitorScan(connFailMonitorScanCache, f, f.lastModified() + LOG_SAFE_DELETE_RECENT_THRESHOLD_MS);
                            }
                        } else {
                            rememberMonitorScan(connFailMonitorScanCache, f, Long.MAX_VALUE);
                        }

                    }

                    //  
                    String summary = String.format("[MONITOR]  %s - Checked:%d | SmallFilesDeleted:%d",
                            LocalDateTime.now().format(timeFmt), checked, deleted);
                    System.out.println(summary);

                    try ( FileWriter fw = new FileWriter(fileInput.getLogWork() + "\\MonitorLog.txt", true)) {
                        fw.write(summary + "\n");
                    }

                } catch (InterruptedException e) {
                    System.out.println("[MONITOR]  ConnectionFail Monitor stopped.");
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    if (!shouldBackgroundMonitorsRun()) {
                        break;
                    }
                    System.out.println("[MONITOR]  ConnectionFail Monitor error: " + e.getMessage());
                }
            }
        });

        connFailMonitorThread.setDaemon(true);
        connFailMonitorThread.start();
    }
//  Utility function - Random ports from each slot
//  - slot 

    //  - slot 
//   2   card/slot  round-robin
//   block  1  card-slot
    private static boolean sendUndoBatch(Telnet_Multi self, String Loopback, String Device, String cmdSet, int Num_row,
            List<String> ports, List<String> afterUndoPorts) {
        StringBuilder sb = new StringBuilder();
        sb.append("system-view\n");
        for (String p : ports) {
            String intf = p.replace("(10G)", "")
                    .replaceAll("(?i)(?:10)?GE", "GigabitEthernet ")
                    .trim();
            sb.append("interface ").append(intf).append("\n");
            sb.append("undo description\nquit\n");
            afterUndoPorts.add(p);
        }
        sb.append("commit\nquit\n");
        System.out.println("[BATCH-UNDO] Sending batch of " + ports.size() + " ports...");
        return self.executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, sb.toString());
    }

    private static boolean sendReserveBatch(Telnet_Multi self, String Loopback, String Device, String cmdSet, int Num_row,
            List<String> cmds) {
        StringBuilder sb = new StringBuilder();
        sb.append("system-view\n");
        for (String c : cmds) {
            sb.append(c);
        }
        sb.append("commit\nquit\n");
        System.out.println("[BATCH-RESERVE] Sending " + cmds.size() + " ports...");
        return self.executeCommandWithReconnect(Loopback, Device, cmdSet, Num_row, sb.toString());
    }

}

