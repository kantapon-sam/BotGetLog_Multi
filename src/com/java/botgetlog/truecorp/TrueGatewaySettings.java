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

/** Local TRUE gateway fallback shared by the launcher and the collector. */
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

    public static void showDialog(Component parent) {
        edit(parent, "", "Used when gateway credentials are missing from the TRUE workbook.");
    }

    static boolean edit(Component parent, String requiredUser, String explanation) {
        final String title = "Bot Settings - TRUE Gateway";
        File file = storeFile();
        try {
            TrueCllsCredentialStore.StoredCredential current = load(file);
            JTextField username = new JTextField(requiredUser.isEmpty() ? current.username : requiredUser, 24);
            username.setEditable(requiredUser.isEmpty());
            JPasswordField password = new JPasswordField(24);
            JPanel form = new JPanel(new GridLayout(0, 1, 0, 4));
            form.add(new JLabel(explanation));
            form.add(new JLabel("Gateway username"));
            form.add(username);
            form.add(new JLabel(current.isComplete() ? "Gateway password (leave blank to keep)" : "Gateway password"));
            form.add(password);
            Object[] choices = {"Save", "Clear saved account", "Cancel"};
            while (true) {
                int choice = JOptionPane.showOptionDialog(parent, form, title, JOptionPane.DEFAULT_OPTION,
                        JOptionPane.PLAIN_MESSAGE, null, choices, choices[0]);
                if (choice == 1) {
                    if (JOptionPane.showConfirmDialog(parent, "Clear the saved TRUE gateway account?", title,
                            JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) Files.deleteIfExists(file.toPath());
                    return false;
                }
                if (choice != 0) return false;
                char[] typed = password.getPassword();
                try {
                    String user = username.getText().trim();
                    String secret = typed.length == 0 && user.equals(current.username) ? current.password : new String(typed);
                    save(file, user, secret);
                    return true;
                } catch (IllegalArgumentException invalid) {
                    JOptionPane.showMessageDialog(parent, invalid.getMessage(), title, JOptionPane.WARNING_MESSAGE);
                } finally {
                    Arrays.fill(typed, '\0');
                    password.setText("");
                }
            }
        } catch (IOException | IllegalArgumentException ex) {
            JOptionPane.showMessageDialog(parent, "Unable to access local TRUE gateway settings.", title,
                    JOptionPane.ERROR_MESSAGE);
            return false;
        }
    }
}
