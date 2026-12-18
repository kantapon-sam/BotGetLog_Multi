package com.java.updater;

import com.java.shared.AppMetadata;
import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public final class AutoUpdateManager {

    private static final String DEFAULT_MANIFEST_URL =
            "https://raw.githubusercontent.com/kantapon-sam/BotGetLog_Multi/master/update/version.json";
    private static final String MANIFEST_URL_PROPERTY = "botgetlog.update.manifestUrl";
    private static final Pattern JSON_TEXT_PATTERN =
            // Possessive repetition keeps Java 8 from recursing for every character
            // in a long GitHub release body before the launcher window is shown.
            Pattern.compile("\"%s\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*+)\"");
    private static final Pattern GITHUB_RELEASE_DOWNLOAD_PATTERN =
            Pattern.compile("https?://github\\.com/([^/]+)/([^/]+)/releases/download/([^/]+)/.+");
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int DOWNLOAD_ATTEMPTS_PER_SOURCE = 3;
    private static final long DOWNLOAD_RETRY_DELAY_MS = 1500L;
    private static final String BINARY_ACCEPT_HEADER = "application/octet-stream";
    private static final DateTimeFormatter LOG_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private AutoUpdateManager() {
    }

    public static boolean checkForUpdatesAtStartup() {
        try {
            String manifestUrl = getManifestUrl();
            if (manifestUrl.contains("YOUR_GITHUB_USERNAME") || manifestUrl.contains("YOUR_REPOSITORY")) {
                logUpdate("Manifest URL is still using the template placeholder. Update check skipped.");
                return false;
            }

            UpdateManifest manifest = fetchManifest(manifestUrl);
            if (manifest == null || !manifest.isValid()) {
                logUpdate("No valid update manifest found.");
                return false;
            }

            String currentVersion = AppMetadata.getCurrentVersion();
            if (compareVersions(manifest.getVersion(), currentVersion) <= 0) {
                logUpdate("Already on the latest version (" + currentVersion + ").");
                return false;
            }

            manifest = enrichManifestWithReleaseNotes(manifest);
            boolean confirmed = UpdatePromptDialog.showUpdatePrompt(currentVersion, manifest);
            if (!confirmed) {
                logUpdate("User postponed the update.");
                return false;
            }

            UpdatePromptDialog.ProgressHandle progress =
                    UpdatePromptDialog.showProgress("Preparing Update", "Downloading version " + manifest.getVersion());
            File downloadedZip = null;
            try {
                downloadedZip = downloadUpdatePackage(manifest);
                progress.updateMessage("Launching updater...");
                launchUpdater(downloadedZip);
            } finally {
                progress.close();
            }
            return true;
        } catch (Exception e) {
            String message = "Update could not start.\n" + e.getMessage()
                    + "\n\nSee _output\\System_Log\\update.log for details.";
            logUpdate("Update flow failed: " + e.getMessage(), e);
            UpdatePromptDialog.showError("Update Error", message);
            return false;
        }
    }

    static UpdateManifest fetchManifest(String manifestUrl) throws IOException {
        HttpURLConnection connection = openConnection(buildManifestRequestUrl(manifestUrl));
        try (InputStream input = new BufferedInputStream(connection.getInputStream())) {
            String json = readFullyAsUtf8(input);
            String version = unescapeJson(extractJsonString(json, "version"));
            String downloadUrl = unescapeJson(extractJsonString(json, "url"));
            String sha256 = unescapeJson(extractJsonString(json, "sha256"));
            String fallbackNotes = unescapeJson(extractJsonString(json, "notes"));
            UpdateManifest manifest = new UpdateManifest(version, downloadUrl, sha256, fallbackNotes);
            return manifest.isValid() ? manifest : null;
        }
    }

    private static String getManifestUrl() {
        String configured = System.getProperty(MANIFEST_URL_PROPERTY, DEFAULT_MANIFEST_URL);
        return configured == null ? DEFAULT_MANIFEST_URL : configured.trim();
    }

    private static File downloadUpdatePackage(UpdateManifest manifest) throws Exception {
        logUpdate("Downloading update package from " + manifest.getDownloadUrl());
        File tempZip = File.createTempFile("botgetlog-update-", ".zip");
        List<String> sources = new ArrayList<String>();
        sources.add(manifest.getDownloadUrl());
        String githubAssetApiUrl = tryResolveGitHubAssetApiUrl(manifest.getDownloadUrl());
        if (!githubAssetApiUrl.isEmpty() && !sources.contains(githubAssetApiUrl)) {
            sources.add(githubAssetApiUrl);
        }

        Exception lastError = null;
        int totalAttempts = 0;
        for (int sourceIndex = 0; sourceIndex < sources.size(); sourceIndex++) {
            String sourceUrl = sources.get(sourceIndex);
            String sourceLabel = sourceIndex == 0 ? "release URL" : "GitHub Asset API";
            for (int attempt = 1; attempt <= DOWNLOAD_ATTEMPTS_PER_SOURCE; attempt++) {
                totalAttempts++;
                try {
                    downloadToFile(sourceUrl, tempZip);
                    verifyDownloadedPackage(manifest, tempZip);
                    if (sourceIndex > 0) {
                        logUpdate("Direct release download was unavailable; GitHub Asset API fallback succeeded.");
                    }
                    logUpdate("Update package downloaded successfully to " + tempZip.getAbsolutePath());
                    return tempZip;
                } catch (Exception ex) {
                    lastError = ex;
                    logUpdate("Download attempt " + attempt + "/" + DOWNLOAD_ATTEMPTS_PER_SOURCE
                            + " via " + sourceLabel + " failed: " + safeMessage(ex));
                    if (attempt < DOWNLOAD_ATTEMPTS_PER_SOURCE) {
                        waitBeforeDownloadRetry();
                    }
                }
            }
        }

        Files.deleteIfExists(tempZip.toPath());
        String detail = lastError == null ? "unknown error" : safeMessage(lastError);
        throw new IOException("Update download failed after " + totalAttempts
                + " attempts: " + detail, lastError);
    }

    private static void downloadToFile(String url, File destination) throws IOException {
        HttpURLConnection connection = openConnection(url, BINARY_ACCEPT_HEADER);
        connection.setInstanceFollowRedirects(true);
        try (InputStream input = new BufferedInputStream(connection.getInputStream());
                FileOutputStream output = new FileOutputStream(destination, false)) {
            byte[] buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = input.read(buffer)) != -1) {
                output.write(buffer, 0, bytesRead);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void verifyDownloadedPackage(UpdateManifest manifest, File tempZip) throws Exception {
        if (!manifest.getSha256().isEmpty()) {
            String actualHash = sha256(tempZip);
            if (!manifest.getSha256().equalsIgnoreCase(actualHash)) {
                throw new IOException("SHA-256 mismatch. Expected " + manifest.getSha256() + " but got " + actualHash);
            }
        }
    }

    private static void waitBeforeDownloadRetry() throws IOException {
        try {
            Thread.sleep(DOWNLOAD_RETRY_DELAY_MS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Update download retry was interrupted.", ex);
        }
    }

    private static String safeMessage(Exception error) {
        if (error == null || error.getMessage() == null || error.getMessage().trim().isEmpty()) {
            return error == null ? "unknown error" : error.getClass().getSimpleName();
        }
        return error.getMessage().trim();
    }

    static String tryResolveGitHubAssetApiUrl(String downloadUrl) {
        Matcher releaseMatcher = GITHUB_RELEASE_DOWNLOAD_PATTERN.matcher(
                downloadUrl == null ? "" : downloadUrl.trim());
        if (!releaseMatcher.matches()) {
            return "";
        }

        String fileName;
        try {
            String path = new URL(downloadUrl).getPath();
            fileName = URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1), "UTF-8");
        } catch (Exception ex) {
            return "";
        }

        String apiUrl = buildGitHubReleaseApiUrl(downloadUrl);
        try {
            HttpURLConnection connection = openConnection(apiUrl, "application/vnd.github+json");
            try (InputStream input = new BufferedInputStream(connection.getInputStream())) {
                String json = readFullyAsUtf8(input);
                return findGitHubAssetApiUrl(json, fileName);
            } finally {
                connection.disconnect();
            }
        } catch (IOException ex) {
            logUpdate("Unable to resolve GitHub Asset API fallback: " + safeMessage(ex));
        }
        return "";
    }

    static String findGitHubAssetApiUrl(String releaseJson, String fileName) {
        if (releaseJson == null || releaseJson.isEmpty()
                || fileName == null || fileName.isEmpty()) {
            return "";
        }
        Pattern assetPattern = Pattern.compile(
                "\\\"url\\\"\\s*:\\s*\\\"(https://api\\.github\\.com/repos/[^\\\"]+/releases/assets/\\d+)\\\""
                + "[\\s\\S]*?\\\"name\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*+)\\\"");
        Matcher assetMatcher = assetPattern.matcher(releaseJson);
        while (assetMatcher.find()) {
            if (fileName.equals(unescapeJson(assetMatcher.group(2)))) {
                return unescapeJson(assetMatcher.group(1));
            }
        }
        return "";
    }

    private static String buildManifestRequestUrl(String manifestUrl) {
        if (manifestUrl == null || manifestUrl.trim().isEmpty()) {
            return manifestUrl;
        }

        String separator = manifestUrl.contains("?") ? "&" : "?";
        return manifestUrl + separator + "ts=" + System.currentTimeMillis();
    }

    private static void launchUpdater(File downloadedZip) throws IOException {
        File appDir = AppMetadata.getAppDirectory();
        File updaterRuntimeDir = extractUpdaterRuntime(downloadedZip);
        File tempUpdaterJar = new File(updaterRuntimeDir,
                "updater" + File.separator + "BotGetLog_Updater.jar");

        File runningLocation = AppMetadata.getRunningLocation();
        List<String> command = new ArrayList<String>();
        command.add(AppMetadata.getJavaExecutable());
        command.add("-cp");
        command.add(tempUpdaterJar.getAbsolutePath()
                + File.pathSeparator
                + new File(updaterRuntimeDir, "lib" + File.separator + "*").getAbsolutePath());
        command.add("com.java.updater.UpdaterMain");
        command.add("--zip");
        command.add(downloadedZip.getAbsolutePath());
        command.add("--target");
        command.add(appDir.getAbsolutePath());
        command.add("--launch");
        command.add(runningLocation.getAbsolutePath());
        command.add("--java");
        command.add(AppMetadata.getJavaExecutable());
        command.add("--cleanup");
        command.add(updaterRuntimeDir.getAbsolutePath());

        new ProcessBuilder(command)
                .directory(appDir)
                .start();

        logUpdate("Updater launched from " + tempUpdaterJar.getAbsolutePath());
        System.exit(0);
    }

    private static File extractUpdaterRuntime(File downloadedZip) throws IOException {
        File runtimeDir = Files.createTempDirectory("botgetlog-updater-runtime-").toFile();
        Path runtimeRoot = runtimeDir.toPath().toAbsolutePath().normalize();
        boolean updaterFound = false;
        try (InputStream input = new BufferedInputStream(new FileInputStream(downloadedZip));
                ZipInputStream zipInput = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zipInput.getNextEntry()) != null) {
                String entryName = entry.getName().replace('\\', '/');
                if (!entryName.equals("updater/BotGetLog_Updater.jar")
                        && !entryName.startsWith("lib/")) {
                    zipInput.closeEntry();
                    continue;
                }

                Path destination = runtimeRoot.resolve(entryName).normalize();
                if (!destination.startsWith(runtimeRoot)) {
                    throw new IOException("Blocked updater runtime entry: " + entryName);
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(destination);
                    zipInput.closeEntry();
                    continue;
                }

                Files.createDirectories(destination.getParent());
                try (FileOutputStream output = new FileOutputStream(destination.toFile())) {
                    byte[] buffer = new byte[8192];
                    int bytesRead;
                    while ((bytesRead = zipInput.read(buffer)) != -1) {
                        output.write(buffer, 0, bytesRead);
                    }
                }
                if (entryName.equals("updater/BotGetLog_Updater.jar")) {
                    updaterFound = true;
                }
                zipInput.closeEntry();
            }
        } catch (IOException e) {
            deleteDirectory(runtimeRoot);
            throw e;
        }
        if (!updaterFound) {
            deleteDirectory(runtimeRoot);
            throw new IOException("Updater jar is missing from the downloaded update package.");
        }
        return runtimeDir;
    }

    private static void deleteDirectory(Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (java.util.stream.Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static HttpURLConnection openConnection(String urlValue) throws IOException {
        return openConnection(urlValue, "application/json, text/plain, */*");
    }

    private static HttpURLConnection openConnection(String urlValue, String acceptHeader) throws IOException {
        URL url = new URL(urlValue);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setUseCaches(false);
        connection.setDefaultUseCaches(false);
        connection.setRequestProperty("Accept", acceptHeader);
        connection.setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate");
        connection.setRequestProperty("Pragma", "no-cache");
        connection.setRequestProperty("Expires", "0");
        connection.setRequestProperty("User-Agent", AppMetadata.getAppName() + "-auto-updater");
        return connection;
    }

    private static String readFullyAsUtf8(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int bytesRead;
        while ((bytesRead = input.read(buffer)) != -1) {
            output.write(buffer, 0, bytesRead);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String extractJsonString(String json, String key) {
        Pattern pattern = Pattern.compile(String.format(JSON_TEXT_PATTERN.pattern(), Pattern.quote(key)));
        Matcher matcher = pattern.matcher(json);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static UpdateManifest enrichManifestWithReleaseNotes(UpdateManifest manifest) {
        if (manifest == null || !manifest.isValid()) {
            return manifest;
        }

        String resolvedNotes = resolveReleaseNotes(manifest, manifest.getNotes());
        return new UpdateManifest(
                manifest.getVersion(),
                manifest.getDownloadUrl(),
                manifest.getSha256(),
                resolvedNotes
        );
    }

    private static String resolveReleaseNotes(UpdateManifest manifest, String fallbackNotes) {
        String githubReleaseNotes = tryFetchGitHubReleaseNotes(manifest);
        if (githubReleaseNotes != null && !githubReleaseNotes.trim().isEmpty()) {
            return githubReleaseNotes.trim();
        }
        return fallbackNotes == null ? "" : fallbackNotes.trim();
    }

    private static String tryFetchGitHubReleaseNotes(UpdateManifest manifest) {
        if (manifest == null || manifest.getDownloadUrl().isEmpty()) {
            return "";
        }

        String apiUrl = buildGitHubReleaseApiUrl(manifest.getDownloadUrl());
        if (apiUrl.isEmpty()) {
            return "";
        }

        try {
            HttpURLConnection connection = openConnection(apiUrl, "application/vnd.github+json");
            try (InputStream input = new BufferedInputStream(connection.getInputStream())) {
                String json = readFullyAsUtf8(input);
                String body = unescapeJson(extractJsonString(json, "body"));
                if (!body.trim().isEmpty()) {
                    logUpdate("Loaded release notes from GitHub release API.");
                }
                return body;
            }
        } catch (IOException ex) {
            logUpdate("Unable to load release notes from GitHub release API. Falling back to manifest notes: "
                    + ex.getMessage());
            return "";
        }
    }

    private static String buildGitHubReleaseApiUrl(String downloadUrl) {
        Matcher matcher = GITHUB_RELEASE_DOWNLOAD_PATTERN.matcher(downloadUrl == null ? "" : downloadUrl.trim());
        if (!matcher.matches()) {
            return "";
        }

        String owner = matcher.group(1);
        String repo = matcher.group(2);
        String tag = matcher.group(3);
        return "https://api.github.com/repos/" + owner + "/" + repo + "/releases/tags/" + tag;
    }

    private static String unescapeJson(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        return value
                .replace("\\n", "\n")
                .replace("\\r", "\r")
                .replace("\\t", "\t")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\");
    }

    static int compareVersions(String left, String right) {
        String[] leftParts = normalizeVersion(left);
        String[] rightParts = normalizeVersion(right);
        int max = Math.max(leftParts.length, rightParts.length);
        for (int i = 0; i < max; i++) {
            int leftValue = i < leftParts.length ? parsePart(leftParts[i]) : 0;
            int rightValue = i < rightParts.length ? parsePart(rightParts[i]) : 0;
            if (leftValue != rightValue) {
                return leftValue - rightValue;
            }
        }
        return 0;
    }

    private static String[] normalizeVersion(String version) {
        String safe = version == null ? "" : version.trim();
        if (safe.isEmpty()) {
            return new String[]{"0"};
        }
        // Compare the numeric release only. Digits in a hotfix or build label
        // must never turn a patch like 51-zte1 into 511.
        safe = safe.replaceFirst("^[vV]", "").split("[-+]", 2)[0];
        return safe.split("\\.");
    }

    private static int parsePart(String value) {
        String digitsOnly = value == null ? "" : value.replaceAll("[^0-9]", "");
        if (digitsOnly.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(digitsOnly);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file.toPath())) {
            byte[] buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = input.read(buffer)) != -1) {
                digest.update(buffer, 0, bytesRead);
            }
        }
        byte[] hash = digest.digest();
        StringBuilder hex = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    private static void logUpdate(String message) {
        logUpdate(message, null);
    }

    private static void logUpdate(String message, Exception error) {
        String timestamp = LocalDateTime.now().format(LOG_TIME_FORMAT);
        String line = "[" + timestamp + "] " + message;
        System.out.println("[UPDATE] " + message);

        File logFile = AppMetadata.getUpdateLogFile();
        File parentDir = logFile.getParentFile();
        if (parentDir != null) {
            parentDir.mkdirs();
        }
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(logFile, true))) {
            writer.write(line);
            writer.newLine();
            if (error != null) {
                writer.write(error.toString());
                writer.newLine();
            }
        } catch (IOException ignored) {
        }
    }
}



