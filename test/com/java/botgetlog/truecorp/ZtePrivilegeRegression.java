package com.java.botgetlog.truecorp;

import com.java.shared.DeviceEnableSettings;
import com.java.shared.ZteEnableFlow;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import sun.misc.Unsafe;

/** Actual node-login/enable readers with synthetic credentials; no network. */
public final class ZtePrivilegeRegression {
    private static int checks;
    private static final String SETTING = "botgetlog.enable.settingsDir";
    private static final String CMD = "ZTE-LLDP-Link_OPTIC";
    private static final class Quiet extends Telnet_Multi {
        private Quiet() { super("", "", "", "", "", "", "", "", 0, "", ""); }
        Deque<String> replies;
        @Override public void write(String value) {
            super.write(value);
            if (replies != null) {
                String reply = replies.remove();
                try {
                    set(this, "in", new ByteArrayInputStream(reply.getBytes(StandardCharsets.UTF_8)) {
                        @Override public synchronized int read(byte[] data, int start, int length) {
                            return super.read(data, start, value.equals("enable") ? Math.min(1, length) : length);
                        }
                    });
                } catch (Exception e) { throw new AssertionError(e); }
            }
        }
        @Override public void logwork(String ignored) { }
        String failure;
        @Override public void Connection_failed(int row, String ip, String node, String set, String reason) {
            failure = reason;
        }
        @Override public void disconnect() { }
    }
    public static void main(String[] args) throws Exception {
        String previous = System.getProperty(SETTING);
        Path root = Files.createTempDirectory("zte-privilege-");
        try {
            System.setProperty(SETTING, root.toString());
            DeviceEnableSettings settings = new DeviceEnableSettings(root);
            Map<String,String> entry = new HashMap<>();entry.put("password", "synthetic-enable");
            settings.save("ZTE", "missing", Collections.singletonList(entry), 1, false);
            loginThenEnable(false, ">", "Password:\r\nQA-NODE#", true, "enable\nsynthetic-enable\n");
            loginThenEnable(true, ">", "Password:\r\nQA-NODE#", true, "enable\nsynthetic-enable\n");
            loginThenEnable(true, "#", "Password:\r\nQA-NODE#", true, "enable\nsynthetic-enable\n");
            loginThenEnable(false, "#", "", true, "");
            testPrimaryHash(root);
            loginThenEnable(true, "#", "QA-NODE#", true, "enable\n");
            loginThenEnable(true, "#", "OTHER-NODE#", false, "enable\n");
            loginThenEnable(true, "#", "%Error: Invalid command\r\nQA-NODE#", false, "enable\n");
            loginThenEnable(true, "#", "Password:\r\nIncorrect password\r\nQA-NODE#", false, "enable\nsynthetic-enable\n");
            loginThenEnable(true, ">", "Password:\r\nOTHER-NODE#", false, "enable\nsynthetic-enable\n");
            loginThenEnable(false, ">", "Account locked\r\nPassword:", false, "enable\n");
            loginThenEnable(false, ">", "Password:\r\nIncorrect password\r\nQA-NODE>", false, "enable\nsynthetic-enable\n");
            testStaleWorkbookName();
            Object[] stale = fixture("QA-NODE#");
            set(stale[0], "s", "QA-NODE#");
            invoke(stale[0], "updateRuntimeDeviceNameFromResponse", new Class[]{String.class,String.class,String.class}, "QA-NODE>","QA-NODE",CMD);
            check(Boolean.TRUE.equals(enable(stale[0])), "fresh user prompt replaces prior privileged state");
            check(writes(stale).equals("enable\n"), "stale state cannot bypass enable");
            Object[] history = fixture("");set(history[0], "s", "");set(history[0], "LOG", new StringBuilder("QA-NODE#"));
            check(Boolean.FALSE.equals(enable(history[0])) && writes(history).isEmpty(), "historical transcript is not current privilege");
            Method state = Telnet_Multi.class.getDeclaredMethod("zteEnableState",String.class,String.class);state.setAccessible(true);
            for (String bad : Arrays.asList("[TIMEOUT-READ]", "Connection closed by foreign host", "OTHER-NODE#", "#", "QA-NODE(config)#"))
                check(state.invoke(null,bad,"QA-NODE")==ZteEnableFlow.State.FAILED,"reject timeout/foreign/invalid prompt: "+bad);
            check(state.invoke(null,"\u001b[32mQA-NODE#\u001b[0m","QA-NODE")==ZteEnableFlow.State.PRIVILEGED,"ANSI same-node prompt");
            for (String node : Arrays.asList("CPE-LBR0053_(LBR8566)", "CPE-LBR0191_(LBR1504)",
                    "CPE-SBR0048_(SBR0004)", "CPE-SBR0092_(SBR1530)", "CPE-SBR7106_(SBR6701)",
                    "CPE-SPB0127_(SPB7400)", "CPE-SPB0139_(SPB8568)", "CPE-SPB0174_(SPB6019)",
                    "CPE-SRB0016_(SRB6737)", "CPE-SRB0222_(SRB1101)")) {
                loginThenEnable(false, node, "#", "", true, "");
                loginThenEnable(false, node, ">", "Password:\r\n"+node+"#", true, "enable\nsynthetic-enable\n");
                loginThenEnable(true, node, "#", node+"#", true, "enable\n");
                loginThenEnable(true, node, ">", "Password:\r\n"+node+"#", true, "enable\nsynthetic-enable\n");
                check(state.invoke(null,"\u001b[32m"+node+"#\u001b[0m",node.replace('_','-'))
                        ==ZteEnableFlow.State.PRIVILEGED,"ANSI and filename-normalized parenthesized identity");
                check(state.invoke(null,node+"(config)#",node)==ZteEnableFlow.State.FAILED,"reject appended config mode");
            }
            for (String bad : Arrays.asList("CPE-LBR0053_(OTHER)#", "CPE-LBR0053_(LBR8566#",
                    "CPE-LBR0053_LBR8566)#", "CPE-LBR0053_((LBR8566))#", "CPE-LBR0053_()#"))
                check(state.invoke(null,bad,"CPE-LBR0053_(LBR8566)")==ZteEnableFlow.State.FAILED,"reject wrong or malformed suffix");
            for (String mode : Arrays.asList("config", "config-if", "CONFIG-ROUTER")) {
                String node="QA-NODE("+mode+")";
                check(state.invoke(null,node+"#",node)==ZteEnableFlow.State.FAILED,"config remains invalid even if captured as expected node");
            }
            loginThenEnable(true,"CPE-LBR0053_(LBR8566)","#","Password:\r\nIncorrect password\r\nCPE-LBR0053_(LBR8566)#",
                    false,"enable\nsynthetic-enable\n");
            for(String secret:Arrays.asList("QA","wrong-password")) {
                entry.put("password",secret);
                settings.save("ZTE",(String)settings.status().get("revision"),Collections.singletonList(entry),1,false);
                loginThenEnable(true,"#","Password:\r\n"+secret+"\r\nQA-NODE#",true,"enable\n"+secret+"\n");
            }
            System.setProperty(SETTING, root.resolve("empty").toString());
            loginThenEnable(false, ">", "QA-NODE#", true, "enable\n");
            loginThenEnable(true, "#", "Password:", false, "enable\n");
            System.out.println("PASS ZtePrivilegeRegression checks="+checks);
        } finally {
            if(previous==null)System.clearProperty(SETTING);else System.setProperty(SETTING,previous);
            try(java.util.stream.Stream<Path> paths=Files.walk(root)) {
                for(Path path:(Iterable<Path>)paths.sorted(Comparator.reverseOrder())::iterator)Files.delete(path);
            }
        }
    }
    private static void loginThenEnable(boolean backup,String suffix,String enableResponse,boolean expected,String sent) throws Exception {
        loginThenEnable(backup,"QA-NODE",suffix,enableResponse,expected,sent);
    }
    private static void loginThenEnable(boolean backup,String node,String suffix,String enableResponse,boolean expected,String sent) throws Exception {
        Object[] fixture=fixture("Password:\r\n"+node+suffix+"\r\n"+enableResponse);
        Object collector=fixture[0];String response;
        if(backup) {
            response=(String)invoke(collector,"loginCllsBackup",new Class[]{CllsFallback.Credential.class,String.class},
                    new CllsFallback.Credential(1,"synthetic-backup","synthetic-login"),"Authentication failed\r\nUsername:");
        } else {
            response=(String)invoke(collector,"completeSshNodeLogin",new Class[]{String.class,String.class,String.class,String.class,String.class,String.class},
                    "192.0.2.1",node,CMD,"Username:","clls","synthetic-login");
        }
        set(collector,"nodeUsesBackupCredentials",backup);
        invoke(collector,"updateRuntimeDeviceNameFromResponse",new Class[]{String.class,String.class,String.class},response,node,CMD);
        ((ByteArrayOutputStream)fixture[1]).reset();
        check(expected == enable(collector,node,response),
                "privilege result primary/backup="+backup+" prompt="+node+suffix);
        check(sent.equals(writes(fixture)),"only expected enable/password writes");
        check(!get(collector,"LOG").toString().contains("synthetic-enable"),"enable secret excluded from transcript");
    }
    private static void testPrimaryHash(Path root) throws Exception {
        Path file = root.resolve("zte-explicit-enable.tsv");
        Files.write(file, Collections.singletonList("192.0.2.1\tQA-NODE"), StandardCharsets.UTF_8);
        try {
            loginThenEnable(false, "#", "", true, "");
            loginThenEnable(false, ">", "QA-NODE#", true, "enable\n");
            loginThenEnable(true, "#", "QA-NODE#", true, "enable\n");
            for (String login : Arrays.asList("", "OTHER-QA-NODE#", "Access denied\r\nQA-NODE#")) {
                Object[] f = fixture("");
                set(f[0], "s", "QA-NODE#");
                check(!enable(f[0], "QA-NODE", login) && writes(f).isEmpty(), "reject stale or failed login");
            }
            Object[] reconnect = fixture("");
            set(reconnect[0], "s", "QA-NODE#");
            check(enable(reconnect[0], "QA-NODE", "QA-NODE#")
                    && enable(reconnect[0], "QA-NODE", "QA-NODE#")
                    && writes(reconnect).isEmpty(), "fresh hash login never forces Enable from the legacy list");
            checkPaging("QA-NODE", "QA-NODE#", true, "terminal length 0\n");
            checkPaging("QA-OTHER", "QA-OTHER#", true, "terminal length 0\n");
            checkPaging("QA-NODE", "OTHER-NODE#", false, "terminal length 0\n");
            testShowRecovery(root);
        } finally {
            Files.delete(file);
        }
    }

    private static final String[] SHOWS = {CMD, "terminal length 0", "show processor", "show lldp neighbor brief",
        "show version", "show opt brief", "show interface", "show lacp internal", "quit"};
    private static final String INVALID = "      ^\r\n%Error 140303: Invalid input detected at '^' marker.";
    private static String reply(int i, String body) {
        return (i == 1 ? "QA-NODE#" : "") + SHOWS[i] + "\r\n" + body + "\r\nQA-NODE#";
    }

    private static void testShowRecovery(Path root) throws Exception {
        check(com.java.shared.ZtePartialLog.isStandardCollection(SHOWS), "standard workbook sequence");
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook book = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            org.apache.poi.ss.usermodel.Sheet sheet = book.createSheet("cmdSet");
            for (int i = 0; i < SHOWS.length; i++)
                sheet.createRow(i).createCell(0).setCellValue(SHOWS[i] + (i == 6 ? " " : ""));
            Method rebuild = BotGetLog_TrueCorp.class.getDeclaredMethod("rebuildExcelCache",
                    org.apache.poi.ss.usermodel.Workbook.class);
            rebuild.setAccessible(true);
            rebuild.invoke(null, book);
            String[] cached = new String[SHOWS.length];
            check(BotGetLog_TrueCorp.copyCachedCommands(CMD, cached) == SHOWS.length
                    && com.java.shared.ZtePartialLog.isStandardCollection(cached), "trim workbook cell padding");
        }
        String[] changed = SHOWS.clone();
        changed[6] = "custom command";
        check(!com.java.shared.ZtePartialLog.isStandardCollection(changed), "never replay custom commands");

        ZteShowRecovery policy = new ZteShowRecovery("QA-NODE");
        for (int i = 1; i <= 4; i++) {
            String body = i == 3 ? "Total neighbors: 0" : INVALID;
            check(policy.observe(i, SHOWS[i], reply(i, body)) == ZteShowRecovery.Decision.CONTINUE,
                    "paging and non-consecutive invalid replies do not count");
        }
        for (String body : Arrays.asList("Description: Permission denied", "ordinary output\nPermission denied",
                "%Error 141365: The current operation timeout.", "show version unsupported", "Invalid input here")) {
            check(policy.observe(5, SHOWS[5], reply(5, body)) == ZteShowRecovery.Decision.CONTINUE,
                    "no false positive for " + body);
        }
        check(policy.observe(5, SHOWS[5], "value\r\n  QA-NODE# ") == ZteShowRecovery.Decision.CONTINUE,
                "consistent with whitespace accepted by the prompt reader");
        for (String end : Arrays.asList("OTHER-QA-NODE#", "QA-NODE(config)#", "QA-NODE>", "Password:", "")) {
            check(policy.observe(2, SHOWS[2], "Permission denied\r\n" + end) == ZteShowRecovery.Decision.PROMPT_CHANGED,
                    "reject foreign, absent or unsafe prompt");
        }
        // Replay actual stream reads, node ownership, archive and final transcript checks.
        replay(root, "normal", 0, "", true);
        replay(root, "ssh-normal", 0, "", true);
        replay(root, "ssh-three-invalid", 3, "QA-NODE#", true);
        replay(root, "three-invalid", 3, "Password:\r\nQA-NODE#", true);
        replay(root, "denial", 1, "QA-NODE#", true);
        replay(root, "foreign", 1, "OTHER-QA-NODE#", false);
        replay(root, "bad-enable", 1, "%Error: Invalid command\r\nQA-NODE#", false);
        replay(root, "repeat", 1, "QA-NODE#", false);
    }

    private static void replay(Path root, String label, int rejects, String enableReply, boolean success) throws Exception {
        Path output = Files.createDirectories(root.resolve(label).resolve("Total_Log"));
        Object[] f = fixture("");
        Quiet collector = (Quiet) f[0];
        boolean ssh = label.startsWith("ssh-");
        if (ssh) {
            // Select the buffered SSH reader without opening any network connection.
            com.jcraft.jsch.Session session = new com.jcraft.jsch.JSch().getSession("fixture", "192.0.2.1");
            Field connected = session.getClass().getDeclaredField("isConnected");
            connected.setAccessible(true);
            connected.setBoolean(session, true);
            set(collector, "sshSession", session);
            set(collector, "gatewayEndpoint", invoke(null, "parseGatewayEndpoint",
                    new Class[]{String.class}, "ssh://192.0.2.1"));
        }
        Field field = Unsafe.class.getDeclaredField("theUnsafe"); field.setAccessible(true);
        PathFile paths = (PathFile)((Unsafe)field.get(null)).allocateInstance(PathFile.class);
        Field dir = PathFile.class.getDeclaredField("Log"); dir.setAccessible(true); dir.set(paths, output.toString());
        set(collector, "FileInput", paths);
        set(collector, "runtimeDeviceName", "");
        set(collector, "expectedCollectionCommands", SHOWS);
        set(collector, "s", "QA-NODE#");
        check(enable(collector, "QA-NODE", "QA-NODE#") && writes(f).isEmpty(), label + " authenticated");
        collector.replies = new ArrayDeque<>();
        if (rejects > 0) {
            collector.replies.add(reply(1, ""));
            for (int i = 2; i < rejects + 2; i++)
                collector.replies.add(reply(i, rejects == 1 ? "% Permission denied" : INVALID));
            collector.replies.add(enableReply);
        }
        if (label.equals("repeat")) {
            collector.replies.add(reply(1, ""));
            collector.replies.add(reply(2, "Permission denied"));
        }
        if (success) {
            for (int i = 1; i <= 7; i++) collector.replies.add(reply(i, i == 1 ? "" : "output " + i));
            collector.replies.add("quit\r\nEnter IP address [press q/Q to quit]:");
        }
        if (ssh) {
            Deque<String> noEcho = new ArrayDeque<>();
            for (String response : collector.replies)
                noEcho.add(response.replaceFirst("^(?:QA-NODE#)?(?:terminal length 0|show [^\\r\\n]*|quit)\\r\\n", ""));
            collector.replies = noEcho;
        }
        boolean ok = (Boolean) invoke(collector, "collectZteShows",
                new Class[]{String.class, String.class, String.class, int.class}, "192.0.2.1", "QA-NODE", CMD, 1);
        check(ok == success && collector.replies.isEmpty(), label + " completion");
        String expectedFailure = success ? null : label.equals("repeat")
                ? "_[ZTE show rejected after Enable]" : "_[ZTE enable failed]";
        check(Objects.equals(expectedFailure, collector.failure), label + " distinguishes show and enable errors");
        check(Collections.frequency(Arrays.asList(f[1].toString().split("[\\r\\n]+")), "enable") == (rejects == 0 ? 0 : 1),
                label + " bounded enable");
        if (rejects > 0) {
            try (java.util.stream.Stream<Path> archived = Files.list(output.getParent().resolve("Deleted_Log"))) {
                Path rejected = archived.findFirst().get();
                String text = new String(Files.readAllBytes(rejected), StandardCharsets.UTF_8);
                check(text.contains(rejects == 1 ? "Permission denied" : "140303"), label + " preserved rejection");
            }
        }
        if (success) {
            Path log = Paths.get((String)get(collector, "activeLogSessionPath"));
            String text = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
            check(!text.contains("140303") && !text.contains("denied") && !text.contains("synthetic-enable")
                    && text.trim().startsWith("QA-NODE#terminal length 0") && text.contains("QA-NODE#quit"),
                    label + " clean verified replay");
        }
        invoke(collector, "clearActiveLogSession", new Class[]{});
    }

    private static void checkPaging(String node, String reply, boolean ok, String sent) throws Exception {
        String login = "Site name:" + node + "\r\nIP Loopback :192.0.2.1\r\n"
                + "Afterwards, 0 authentication failure occurred.\r\n" + node + "#";
        Object[] f = fixture(reply);
        invoke(f[0], "updateRuntimeDeviceNameFromResponse",
                new Class[]{String.class,String.class,String.class}, login, node, CMD);
        boolean result = (Boolean) invoke(f[0], "checkEnvCommand",
                new Class[]{String.class,String.class,String.class,int.class,String.class},
                CMD, "192.0.2.1", node, 1, login);
        check(result == ok && sent.equals(writes(f)), "verify Enable before paging for " + node);
    }

    private static void testStaleWorkbookName() throws Exception {
        String banner = "Site name:QA-10\r\nIP Loopback :192.0.2.1\r\nCPE-QA-10>";
        String accepted = "Password:\r\nCPE-QA-10#";
        String writes = "enable\nsynthetic-enable\n";
        Object[] ok = staleWorkbook(banner, accepted, true, writes);
        staleWorkbook(banner, "CPE-QA-10#", true, "enable\n");
        staleWorkbook(banner, "Password:\r\nIncorrect password\r\nCPE-QA-10>", false, writes);
        staleWorkbook(banner, "Password:\r\nCPE-QA-09#", false, writes);
        staleWorkbook(banner, "Password:\r\nOTHER-CPE-QA-10#", false, writes);
        staleWorkbook(banner, "Account locked\r\nPassword:", false, "enable\n");
        staleWorkbook(banner, "CPE-QA-10(config)#", false, "enable\n");
        staleWorkbook(banner.replace("192.0.2.1", "192.0.2.10"), accepted, false, "");
        staleWorkbook(banner.replace("name:QA-10", "name:QA-09"), accepted, false, "");
        staleWorkbook("IP Loopback :192.0.2.2\r\n" + banner, accepted, false, "");
        staleWorkbook("CPE-QA-10>", accepted, false, "");
        // On reconnect neither a different '#' nor a suffix match may replace the captured name.
        for (String other : Arrays.asList("CPE-QA-09#", "OTHER-CPE-QA-10>")) {
            invoke(ok[0], "updateRuntimeDeviceNameFromResponse", new Class[]{String.class,String.class,String.class},
                    other, "CPE-QA-09", CMD);
            check(!enable(ok[0], "CPE-QA-09", other) && writes(ok).equals(writes), "reconnect stays pinned");
            check("CPE-QA-10".equals(get(ok[0],"runtimeDeviceName")), "keep verified identity");
        }
    }

    private static Object[] staleWorkbook(String banner, String reply, boolean expected, String sent) throws Exception {
        String old = "CPE-QA-09";
        Object[] f = fixture("Password:\r\n" + banner + "\r\n" + reply);
        String login = (String) invoke(f[0], "completeSshNodeLogin",
                new Class[]{String.class,String.class,String.class,String.class,String.class,String.class},
                "192.0.2.1", old, CMD, "Username:", "clls", "synthetic-login");
        invoke(f[0], "updateRuntimeDeviceNameFromResponse", new Class[]{String.class,String.class,String.class},
                login, old, CMD);
        check(get(f[0],"runtimeDeviceName") == null, "user prompt is provisional");
        ((ByteArrayOutputStream)f[1]).reset();
        check(enable(f[0], old, login) == expected, "stale row result");
        check(sent.equals(writes(f)), "stale row enable writes");
        check(expected ? "CPE-QA-10".equals(get(f[0],"runtimeDeviceName"))
                : get(f[0],"runtimeDeviceName") == null, "commit name only after confirmation");
        check(!get(f[0],"LOG").toString().contains("synthetic-enable"), "redacted enable");
        return f;
    }

    private static boolean enable(Object c, String name, String login) throws Exception {
        return (Boolean)invoke(c,"ensureZtePrivilegedMode",new Class[]{String.class,String.class,String.class,int.class,String.class},
                CMD,"192.0.2.1",name,1,login);
    }
    private static Object enable(Object c)throws Exception{return enable(c,"QA-NODE","");}
    private static Object[] fixture(String input)throws Exception {
        Field field=Unsafe.class.getDeclaredField("theUnsafe");field.setAccessible(true);
        Object c=((Unsafe)field.get(null)).allocateInstance(Quiet.class);
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        set(c,"in",new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)) {
            @Override public synchronized int read(byte[] data,int start,int length){return super.read(data,start,Math.min(1,length));}
        });
        set(c,"out",new PrintStream(output,true,"UTF-8"));set(c,"LOG",new StringBuilder());set(c,"Loopback","192.0.2.1");
        return new Object[]{c,output};
    }
    private static String writes(Object[] f){return f[1].toString().replace("\r","");}
    private static Object invoke(Object c,String name,Class<?>[] types,Object...args)throws Exception{Method m=Telnet_Multi.class.getDeclaredMethod(name,types);m.setAccessible(true);return m.invoke(c,args);}
    private static void set(Object c,String name,Object value)throws Exception{Field f=Telnet_Multi.class.getDeclaredField(name);f.setAccessible(true);f.set(c,value);}
    private static Object get(Object c,String name)throws Exception{Field f=Telnet_Multi.class.getDeclaredField(name);f.setAccessible(true);return f.get(c);}
    private static void check(boolean condition,String message){checks++;if(!condition)throw new AssertionError(message);}
}
