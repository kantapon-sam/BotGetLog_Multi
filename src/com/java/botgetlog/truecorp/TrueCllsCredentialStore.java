package com.java.botgetlog.truecorp;

import com.java.shared.AppMetadata;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.StandardOpenOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Properties;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

final class TrueCllsCredentialStore {

    private static final String STORE_FILE_NAME = "true-clls-credentials.properties";
    private static final String KEY_USERNAME = "clls.username";
    private static final String KEY_PASSWORD = "clls.password";
    private static final String ENCRYPTION_PREFIX = "v1";
    private static final int SALT_BYTES = 16;
    private static final int IV_BYTES = 16;
    private static final int ITERATION_COUNT = 65536;
    private static final int KEY_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private TrueCllsCredentialStore() {
    }

    static final class StoredCredential {

        final String username;
        final String password;

        StoredCredential(String username, String password) {
            this.username = safeValue(username);
            this.password = safeValue(password);
        }

        boolean isComplete() {
            return !username.isEmpty() && !password.isEmpty();
        }
    }

    static StoredCredential load() {
        return primary(loadProperties());
    }

    static StoredCredential readPrimaryForLoginCheck(File workbook) throws java.io.IOException {
        File store = new File(new File(workbook.getAbsoluteFile().getParentFile(), "launcher-data"), STORE_FILE_NAME);
        Properties properties = new Properties();
        if (!Files.notExists(store.toPath())) {
            try (FileInputStream input = new FileInputStream(store)) { properties.load(input); }
        }
        StoredCredential pair = primary(properties);
        if (!pair.isComplete() && (!pair.username.isEmpty() || !properties.getProperty(KEY_PASSWORD, "").trim().isEmpty()))
            throw new java.io.IOException("Configured primary CLLS account is unreadable.");
        return pair;
    }

    private static StoredCredential primary(Properties properties) {
        String username = properties.getProperty(KEY_USERNAME, "").trim();
        String encryptedPassword = properties.getProperty(KEY_PASSWORD, "").trim();
        String password = decryptPassword(encryptedPassword);
        return new StoredCredential(username, password);
    }

    static List<CllsFallback.Credential> loadBackups() {
        return loadBackups(loadProperties());
    }

    static List<CllsFallback.Credential> loadBackups(File storeFile) {
        return loadBackups(loadProperties(storeFile));
    }

    static List<CllsFallback.Credential> loadBackups(Properties properties) {
        List<CllsFallback.Credential> result = new ArrayList<>();
        for (int slot = 1; slot <= CllsFallback.MAX_BACKUPS; slot++) {
            String prefix = backupPrefix(slot);
            String username = properties.getProperty(prefix + "username", "").trim();
            String encoded = properties.getProperty(prefix + "password", "").trim();
            if (username.isEmpty() && encoded.isEmpty()) continue;
            CllsFallback.Credential credential = new CllsFallback.Credential(slot, username, decryptPassword(encoded));
            if (credential.complete()) result.add(credential);
            else System.out.println("[WARN] Ignoring incomplete CLLS backup slot " + slot + ".");
        }
        return result;
    }

    static boolean save(String username, String password) {
        return save(getStoreFile(), username, password);
    }

    static boolean save(File storeFile, String username, String password) {
        return saveAccount(storeFile, "clls.", safeValue(username), safeValue(password));
    }

    static boolean saveBackup(int slot, String username, String password) {
        return saveBackup(getStoreFile(), slot, username, password);
    }

    static boolean saveBackup(File storeFile, int slot, String username, String password) {
        CllsFallback.Credential credential = new CllsFallback.Credential(slot, username, password);
        return credential.complete() && saveAccount(storeFile, backupPrefix(slot), credential.username, credential.password);
    }

    static String backupPrefix(int slot) {
        if (slot < 1 || slot > CllsFallback.MAX_BACKUPS) throw new IllegalArgumentException("Invalid CLLS backup slot.");
        return "clls.backup." + slot + ".";
    }

    private static boolean saveAccount(File file, String prefix, String username, String password) {
        if (username.isEmpty() || password.isEmpty()) return false;
        try {
            updateStore(file, properties -> setAccount(properties, prefix, username, password));
            return true;
        } catch (IOException unavailable) {
            return false;
        }
    }

    private static void setAccount(Properties properties, String prefix, String username, String password) throws IOException {
        String encrypted = encryptPassword(password);
        if (encrypted.isEmpty()) throw new IOException("Could not encrypt the account password.");
        properties.setProperty(prefix + "username", username);
        properties.setProperty(prefix + "password", encrypted);
    }

    static Properties readForEdit(File file) throws IOException {
        Properties properties = new Properties();
        if (Files.notExists(file.toPath())) return properties;
        try (FileInputStream input = new FileInputStream(file)) {
            properties.load(input);
        } catch (IllegalArgumentException malformed) {
            throw new IOException("The local CLLS account file is unreadable.", malformed);
        }
        return properties;
    }

    private interface CredentialUpdate {
        void apply(Properties properties) throws IOException;
    }

    private static synchronized void updateStore(File file, CredentialUpdate change) throws IOException {
        Path target = file.toPath().toAbsolutePath();
        Files.createDirectories(target.getParent());
        Path lockFile = target.resolveSibling(target.getFileName() + ".lock");
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock = channel.lock()) {
            Properties properties = readForEdit(file);
            change.apply(properties);
            if (!writeProperties(file, properties)) throw new IOException("Could not save the local CLLS accounts.");
        }
    }

    static void saveBackupChanges(File file, Properties original, List<CllsFallback.Credential> edits) throws IOException {
        if (edits.isEmpty()) return;
        updateStore(file, properties -> {
            for (CllsFallback.Credential edit : edits) {
                String prefix = backupPrefix(edit.slot);
                String userKey = prefix + "username";
                String passwordKey = prefix + "password";
                if (!Objects.equals(original.getProperty(userKey), properties.getProperty(userKey))
                        || !Objects.equals(original.getProperty(passwordKey), properties.getProperty(passwordKey))) {
                    throw new IOException("Backup " + edit.slot + " changed. Reopen the settings and try again.");
                }
                if (edit.username.isEmpty() && edit.password.isEmpty()) {
                    properties.remove(userKey);
                    properties.remove(passwordKey);
                } else {
                    if (!edit.complete()) throw new IllegalArgumentException("Enter a username and password for Backup " + edit.slot + ".");
                    setAccount(properties, prefix, edit.username, edit.password);
                }
            }
        });
    }

    static boolean writeProperties(File storeFile, Properties properties) {
        Path temporary = null;
        try {
            Path target = storeFile.toPath().toAbsolutePath();
            Files.createDirectories(target.getParent());
            temporary = Files.createTempFile(target.getParent(), ".true-clls-", ".tmp");
            try (FileOutputStream output = new FileOutputStream(temporary.toFile())) {
                properties.store(output, "Local TRUE credentials");
                output.getChannel().force(true);
            }
            try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Exception e) {
            System.out.println("[WARN] Cannot save local TRUE credentials.");
            return false;
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (Exception ignored) { }
        }
    }

    static File getStoreFile() {
        return new File(AppMetadata.getLauncherDataDirectory(), STORE_FILE_NAME);
    }

    private static Properties loadProperties() {
        return loadProperties(getStoreFile());
    }

    private static Properties loadProperties(File storeFile) {
        Properties properties = new Properties();
        if (!storeFile.isFile()) {
            return properties;
        }

        try (FileInputStream input = new FileInputStream(storeFile)) {
            properties.load(input);
        } catch (Exception e) {
            System.out.println("[WARN] Cannot load TRUE CLLS credential store: " + e.getMessage());
        }
        return properties;
    }

    static String encryptPassword(String plainText) {
        try {
            byte[] salt = new byte[SALT_BYTES];
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(salt);
            RANDOM.nextBytes(iv);

            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, deriveKey(salt), new IvParameterSpec(iv));
            byte[] encrypted = cipher.doFinal(plainText.getBytes("UTF-8"));

            return ENCRYPTION_PREFIX + ":"
                    + Base64.getEncoder().encodeToString(salt) + ":"
                    + Base64.getEncoder().encodeToString(iv) + ":"
                    + Base64.getEncoder().encodeToString(encrypted);
        } catch (Exception e) {
            System.out.println("[WARN] Cannot encrypt the local password: " + e.getMessage());
            return "";
        }
    }

    static String decryptPassword(String encryptedValue) {
        String value = safeValue(encryptedValue);
        if (value.isEmpty()) {
            return "";
        }

        try {
            String[] parts = value.split(":", 4);
            if (parts.length != 4 || !ENCRYPTION_PREFIX.equals(parts[0])) {
                return "";
            }

            byte[] salt = Base64.getDecoder().decode(parts[1]);
            byte[] iv = Base64.getDecoder().decode(parts[2]);
            byte[] encrypted = Base64.getDecoder().decode(parts[3]);

            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(salt), new IvParameterSpec(iv));
            byte[] decrypted = cipher.doFinal(encrypted);
            return new String(decrypted, "UTF-8");
        } catch (Exception e) {
            System.out.println("[WARN] Cannot decrypt the local password. Please re-enter it.");
            return "";
        }
    }

    private static SecretKeySpec deriveKey(byte[] salt) throws GeneralSecurityException {
        SecretKeyFactory factory;
        try {
            factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        } catch (NoSuchAlgorithmException e) {
            factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
        }
        PBEKeySpec keySpec = new PBEKeySpec(buildMachineSeed().toCharArray(), salt, ITERATION_COUNT, KEY_BITS);
        byte[] keyBytes = factory.generateSecret(keySpec).getEncoded();
        return new SecretKeySpec(keyBytes, "AES");
    }

    private static String buildMachineSeed() {
        String computerName = safeValue(System.getenv("COMPUTERNAME"));
        String userDomain = safeValue(System.getenv("USERDOMAIN"));
        String userName = safeValue(System.getProperty("user.name", ""));
        return userName + "|" + userDomain + "|" + computerName + "|" + AppMetadata.getAppName() + "|TRUE-CLLS";
    }

    private static String safeValue(String value) {
        return value == null ? "" : value.trim();
    }
}
