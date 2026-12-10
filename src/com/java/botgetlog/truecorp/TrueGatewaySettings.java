package com.java.botgetlog.truecorp;

import com.java.shared.AppMetadata;
import java.awt.Component;
import java.awt.GridLayout;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Properties;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JTextField;

/** SAM-BB gateway account for this Bot installation. */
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

    static TrueCllsCredentialStore.StoredCredential resolve(File file, String workbookUser,
            String workbookPassword, boolean preferLocal) {
        if (preferLocal && !Files.notExists(file.toPath())) {
            TrueCllsCredentialStore.StoredCredential local = load(file);
            if (!local.isComplete()) {
                throw new IllegalArgumentException("Open Bot Settings - SAM-BB to replace or clear the incomplete saved account.");
            }
            return local;
        }
        if (!preferLocal && (workbookUser.isEmpty() || workbookPassword.isEmpty())) {
            TrueCllsCredentialStore.StoredCredential fallback = load(file);
            if (workbookUser.isEmpty()) workbookUser = fallback.username;
            if (workbookPassword.isEmpty() && workbookUser.equals(fallback.username)) workbookPassword = fallback.password;
        }
        TrueCllsCredentialStore.StoredCredential workbook = new TrueCllsCredentialStore.StoredCredential(workbookUser, workbookPassword);
        if (!workbook.isComplete()) {
            throw new IllegalArgumentException(preferLocal
                    ? "Enter your gateway username and password in Bot Settings - SAM-BB, or set gatewayUsername and gatewayPassword in the TRUE workbook."
                    : "Missing gateway login. Check gatewayUsername and gatewayPassword in the TRUE workbook.");
        }
        return workbook;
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
                throw new IllegalArgumentException("Unable to read the saved SAM-BB account. Check local file access or replace the account in Bot Settings - SAM-BB.", ex);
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

    public static void showDialog(Component parent) {
        final String title = "Bot Settings - SAM-BB";
        File file = storeFile();
        TrueCllsCredentialStore.StoredCredential current;
        String help = "Run uses this account before the gateway login in Excel.";
        try {
            current = load(file);
        } catch (IllegalArgumentException unreadable) {
            current = new TrueCllsCredentialStore.StoredCredential("", "");
            help = "The saved SAM-BB account could not be read. Replace it or clear it.";
        }
        JTextField username = new JTextField(current.username, 24);
        JPasswordField password = new JPasswordField(24);
        JPanel form = new JPanel(new GridLayout(0, 1, 0, 4));
        form.add(new JLabel(help));
        JLabel userLabel = new JLabel("SAM-BB username");
        userLabel.setLabelFor(username);
        form.add(userLabel);
        form.add(username);
        JLabel passwordLabel = new JLabel(current.isComplete() ? "SAM-BB password (leave blank to keep)" : "SAM-BB password");
        passwordLabel.setLabelFor(password);
        form.add(passwordLabel);
        form.add(password);
        Object[] choices = {"Save", "Clear saved account", "Cancel"};
        try {
            while (true) {
                int choice = JOptionPane.showOptionDialog(parent, form, title, JOptionPane.DEFAULT_OPTION,
                        JOptionPane.PLAIN_MESSAGE, null, choices, choices[0]);
                if (choice == 1) {
                    if (JOptionPane.showConfirmDialog(parent, "Clear this SAM-BB account and use the TRUE workbook?",
                            title, JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) Files.deleteIfExists(file.toPath());
                    return;
                }
                if (choice != 0) return;
                char[] typed = password.getPassword();
                try {
                    String user = username.getText().trim();
                    String secret = typed.length == 0 && user.equals(current.username) ? current.password : new String(typed);
                    save(file, user, secret);
                    return;
                } catch (IllegalArgumentException invalid) {
                    JOptionPane.showMessageDialog(parent, invalid.getMessage(), title, JOptionPane.WARNING_MESSAGE);
                } finally {
                    Arrays.fill(typed, '\0');
                }
            }
        } catch (IOException unavailable) {
            JOptionPane.showMessageDialog(parent, "Could not update the saved SAM-BB account. Check local file access.", title,
                    JOptionPane.ERROR_MESSAGE);
        } finally {
            password.setText("");
        }
    }
}
