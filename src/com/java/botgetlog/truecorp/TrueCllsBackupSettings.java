package com.java.botgetlog.truecorp;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JTextField;

public final class TrueCllsBackupSettings {
    private static final String TITLE = "Bot Settings - TRUE CLLS Backups";

    private TrueCllsBackupSettings() { }

    public static void showDialog(Component parent) {
        File file = TrueCllsCredentialStore.getStoreFile();
        try {
            Properties original = TrueCllsCredentialStore.readForEdit(file);
            JPanel form = new JPanel(new BorderLayout(0, 10));
            form.add(new JLabel("<html>After a node rejects the primary CLLS login, the Bot tries saved accounts in slot order.<br>"
                    + "Leave a saved password blank to keep it. Enter a new password when changing the username.</html>"), BorderLayout.NORTH);
            JPanel grid = new JPanel(new GridBagLayout());
            String[] headings = {"Backup", "Username", "Password", "Remove"};
            for (int col = 0; col < headings.length; col++) addCell(grid, new JLabel(headings[col]), col, 0);
            List<AccountRow> rows = new ArrayList<>();
            for (int slot = 1; slot <= CllsFallback.MAX_BACKUPS; slot++) {
                AccountRow row = new AccountRow(slot, original);
                rows.add(row);
                addCell(grid, new JLabel(String.valueOf(slot)), 0, slot);
                addCell(grid, row.username, 1, slot);
                addCell(grid, row.password, 2, slot);
                addCell(grid, row.remove, 3, slot);
            }
            form.add(grid, BorderLayout.CENTER);
            Object[] choices = {"Save", "Cancel"};
            try {
                while (JOptionPane.showOptionDialog(parent, form, TITLE, JOptionPane.DEFAULT_OPTION,
                        JOptionPane.PLAIN_MESSAGE, null, choices, choices[0]) == 0) {
                    try {
                        List<CllsFallback.Credential> edits = new ArrayList<>();
                        for (AccountRow row : rows) {
                            CllsFallback.Credential edit = row.edit();
                            if (edit != null) edits.add(edit);
                        }
                        TrueCllsCredentialStore.saveBackupChanges(file, original, edits);
                        return;
                    } catch (IllegalArgumentException invalid) {
                        JOptionPane.showMessageDialog(parent, invalid.getMessage(), TITLE, JOptionPane.WARNING_MESSAGE);
                    }
                }
            } finally {
                for (AccountRow row : rows) row.password.setText("");
            }
        } catch (IOException unavailable) {
            JOptionPane.showMessageDialog(parent, unavailable.getMessage(), TITLE, JOptionPane.ERROR_MESSAGE);
        }
    }

    private static void addCell(JPanel grid, Component field, int x, int y) {
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = x;
        c.gridy = y;
        c.anchor = GridBagConstraints.WEST;
        c.insets = new Insets(3, 5, 3, 5);
        if (x == 1 || x == 2) {
            c.weightx = 1;
            c.fill = GridBagConstraints.HORIZONTAL;
        }
        grid.add(field, c);
    }

    private static final class AccountRow {
        final int slot;
        final String originalUser;
        final JTextField username = new JTextField(18);
        final JPasswordField password = new JPasswordField(18);
        final JCheckBox remove = new JCheckBox();

        AccountRow(int slot, Properties saved) {
            this.slot = slot;
            String prefix = TrueCllsCredentialStore.backupPrefix(slot);
            originalUser = saved.getProperty(prefix + "username", "").trim();
            username.setText(originalUser);
            username.getAccessibleContext().setAccessibleName("Backup " + slot + " username");
            password.getAccessibleContext().setAccessibleName("Backup " + slot + " password");
            remove.getAccessibleContext().setAccessibleName("Remove Backup " + slot);
            remove.setEnabled(saved.containsKey(prefix + "username") || saved.containsKey(prefix + "password"));
            remove.addActionListener(event -> {
                username.setEnabled(!remove.isSelected());
                password.setEnabled(!remove.isSelected());
            });
        }

        CllsFallback.Credential edit() {
            if (remove.isSelected()) return new CllsFallback.Credential(slot, "", "");
            String user = username.getText().trim();
            char[] typed = password.getPassword();
            try {
                if (typed.length == 0 && user.equals(originalUser)) return null;
                CllsFallback.Credential pair = new CllsFallback.Credential(slot, user, new String(typed));
                if (!pair.complete()) throw new IllegalArgumentException("Enter both a username and password for Backup "
                        + slot + ", or select Remove to clear a saved account.");
                return pair;
            } finally {
                Arrays.fill(typed, '\0');
            }
        }
    }
}
