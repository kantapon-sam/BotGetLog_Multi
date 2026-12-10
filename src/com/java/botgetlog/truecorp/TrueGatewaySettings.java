package com.java.botgetlog.truecorp;

import com.java.shared.AppMetadata;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Properties;

/** Read gateway accounts saved locally by previous desktop versions. */
public final class TrueGatewaySettings {
    private TrueGatewaySettings() { }

    static File storeFile(File launcherData) {
        return new File(launcherData, "true-gateway.properties");
    }

    static File storeFile() {
        return storeFile(AppMetadata.getLauncherDataDirectory());
    }

    static TrueCllsCredentialStore.StoredCredential load(File file) {
        Properties properties = readProperties(file);
        return new TrueCllsCredentialStore.StoredCredential(properties.getProperty("username"),
                TrueCllsCredentialStore.decryptPassword(properties.getProperty("password")));
    }

    static String savedUsername() {
        try {
            return readProperties(storeFile()).getProperty("username", "").trim();
        } catch (IllegalArgumentException unreadable) {
            return "";
        }
    }

    private static Properties readProperties(File file) {
        Properties properties = new Properties();
        if (!Files.notExists(file.toPath())) {
            try (InputStream input = Files.newInputStream(file.toPath())) {
                properties.load(input);
            } catch (IOException | IllegalArgumentException ex) {
                throw new IllegalArgumentException("Unable to read local TRUE gateway settings.", ex);
            }
        }
        return properties;
    }

    static void save(File file, String username, String password) throws IOException {
        if (username.trim().isEmpty() || password.trim().isEmpty()) {
            throw new IllegalArgumentException("Enter both the gateway username and password.");
        }
        String encrypted = TrueCllsCredentialStore.encryptPassword(password);
        Properties properties = new Properties();
        properties.setProperty("username", username.trim());
        properties.setProperty("password", encrypted);
        if (encrypted.isEmpty() || !TrueCllsCredentialStore.writeProperties(file, properties)) {
            throw new IOException("Unable to save local TRUE gateway settings.");
        }
    }
}
