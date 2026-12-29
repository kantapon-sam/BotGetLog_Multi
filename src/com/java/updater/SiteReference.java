package com.java.updater;

import com.java.shared.AppMetadata;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/** Reconcile the approved site reference on first launch of each desktop release. */
public final class SiteReference {
    // Pin the already published CSV. Verify the CRLF digest against the scheduled Bot before release.
    static final String URL = "https://raw.githubusercontent.com/kantapon-sam/BotGetLog_Multi/"
            + "d6262bcdd8d8c435dbf4c968aa79a1d8a04c9f0e/defaults/NEW_Site.csv";
    static final String SHA256 = "6d1676dcab29a3b2f1e0273ed41b9e484d16ad8b9a8dae7c7b1e543e566f69f9";
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    private SiteReference() { }

    public static void refresh() {
        try {
            Path root = AppMetadata.getAppDirectory().toPath();
            Path site = root.resolve("defaults/NEW_Site.csv");
            Path stamp = root.resolve("launcher-data/site-reference.txt");
            byte[] version = (AppMetadata.getCurrentVersion() + " " + SHA256).getBytes(StandardCharsets.UTF_8);
            if (Files.isRegularFile(site) && Files.size(site) > 33 && Files.isRegularFile(stamp)
                    && Arrays.equals(version, Files.readAllBytes(stamp))) {
                return;
            }
            if (!Files.isRegularFile(site) || !SHA256.equals(AutoUpdateManager.sha256(site.toFile()))) {
                byte[] snapshot = download();
                install(root, snapshot);
                AutoUpdateManager.logUpdate("Updated defaults/NEW_Site.csv from verified reference.");
            }
            Files.createDirectories(stamp.getParent());
            Files.write(stamp, version);
        } catch (Exception e) {
            AutoUpdateManager.logUpdate("NEW_Site.csv sync pending, retry on next launch: " + e.getMessage());
        }
    }

    private static byte[] download() throws IOException {
        HttpURLConnection connection = AutoUpdateManager.openConnection(URL, "text/plain, text/csv, */*");
        connection.setInstanceFollowRedirects(false);
        try {
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > MAX_BYTES) {
                throw new IOException("Unexpected site response");
            }
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int count;
                while ((count = input.read(buf)) != -1) {
                    if (data.size() + count > MAX_BYTES) throw new IOException("Site file too large");
                    data.write(buf, 0, count);
                }
                return data.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    static void install(Path root, byte[] snapshot) throws Exception {
        Path site = root.resolve("defaults/NEW_Site.csv");
        Files.createDirectories(site.getParent());
        Path staged = Files.createTempFile(site.getParent(), "site-", ".tmp");
        try {
            String csv = new String(snapshot, StandardCharsets.UTF_8).replace("\r\n", "\n").replace("\n", "\r\n");
            Files.write(staged, csv.getBytes(StandardCharsets.UTF_8));
            if (!SHA256.equals(AutoUpdateManager.sha256(staged.toFile()))) {
                throw new IOException("Site checksum mismatch");
            }
            if (Files.exists(site)) {
                Path backups = root.resolve("_output/System_Log/Input_Backup");
                Files.createDirectories(backups);
                Path backup = Files.createTempFile(backups, "NEW_Site_before_update_", ".csv");
                Files.copy(site, backup, StandardCopyOption.REPLACE_EXISTING);
                if (!AutoUpdateManager.sha256(backup.toFile()).equals(AutoUpdateManager.sha256(site.toFile()))) {
                    throw new IOException("Site changed while backing up");
                }
            }
            Files.move(staged, site, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }
}
