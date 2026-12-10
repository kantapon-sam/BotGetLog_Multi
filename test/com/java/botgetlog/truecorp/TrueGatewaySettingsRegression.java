package com.java.botgetlog.truecorp;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

public final class TrueGatewaySettingsRegression {
    public static void main(String[] args) throws Exception {
        // Existing TrueLogs worker versions look up this name in the scheduled Bot at runtime.
        if (BotGetLog_TrueCorp.class.getDeclaredField("DEFAULT_GATEWAY_USERNAME").getType() != String.class)
            throw new AssertionError("Incompatible TrueLogs gateway account lookup");
        com.jcraft.jsch.JSchException auth = new com.jcraft.jsch.JSchException("Auth fail for methods 'password'");
        if (Telnet_Multi.LoginValidationResult.fromGatewaySshFailure(
                new com.jcraft.jsch.JSchException("SSH auth failed for the gateway", auth), "test").status
                != Telnet_Multi.LoginValidationResult.Status.GATEWAY_REJECTED) throw new AssertionError("Gateway login rejection hidden");
        if (!Telnet_Multi.LoginValidationResult.fromGatewaySshFailure(
                new com.jcraft.jsch.JSchException("SSH auth failed for the gateway", new java.net.SocketTimeoutException()), "test")
                .isRetryableFailure()) throw new AssertionError("Timeout reported as credential rejection");
        Path dir = Files.createTempDirectory("true-gateway-test");
        File store = TrueGatewaySettings.storeFile(dir.resolve("launcher-data").toFile());
        File book = dir.resolve("UserInterface_Input.xlsx").toFile();
        write(book, "", "");
        expectMissing(book);
        TrueGatewaySettings.save(store, "sample-user", "sample-backup-secret");
        if (new String(Files.readAllBytes(store.toPath()), StandardCharsets.UTF_8).contains("sample-backup-secret"))
            throw new AssertionError("Gateway password persisted as plaintext");
        check(book, "sample-user", "sample-backup-secret");
        write(book, "sample-user", "");
        check(book, "sample-user", "sample-backup-secret");
        boolean windows = System.getProperty("os.name", "").startsWith("Windows");
        write(book, "", "sample-sheet-password");
        check(book, "sample-user", windows ? "sample-backup-secret" : "sample-sheet-password");
        write(book, "different-user", "");
        if (windows) check(book, "sample-user", "sample-backup-secret");
        else expectMissing(book);
        write(book, "different-user", "sample-primary");
        check(book, windows ? "sample-user" : "different-user", windows ? "sample-backup-secret" : "sample-primary");
        TrueCllsCredentialStore.StoredCredential local = TrueGatewaySettings.resolve(store, "excel-user", "excel-password", true);
        if (!"sample-user".equals(local.username) || !"sample-backup-secret".equals(local.password))
            throw new AssertionError("Windows must select the entire SAM-BB pair");
        TrueCllsCredentialStore.StoredCredential scheduled = TrueGatewaySettings.resolve(store, "excel-user", "excel-password", false);
        if (!"excel-user".equals(scheduled.username) || !"excel-password".equals(scheduled.password))
            throw new AssertionError("Scheduled workbook precedence changed");
        Files.write(store.toPath(), "username=incomplete".getBytes(StandardCharsets.UTF_8));
        try {
            TrueGatewaySettings.resolve(store, "excel-user", "excel-password", true);
            throw new AssertionError("Incomplete SAM-BB account silently used workbook credentials");
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().contains("SAM-BB")) throw expected;
        }
        Files.delete(store.toPath());
        check(book, "different-user", "sample-primary");
        write(book, "", "");
        expectMissing(book);
        System.out.println("SAM-BB and workbook precedence, encryption, incomplete profile and clear passed.");
    }

    private static void check(File book, String user, String password) throws Exception {
        BotGetLog_TrueCorp.LiveProbeConfig config = read(book);
        if (!user.equals(config.gatewayUsername) || !password.equals(config.gatewayPassword))
            throw new AssertionError("Unexpected gateway credential selection");
    }

    private static BotGetLog_TrueCorp.LiveProbeConfig read(File book) throws Exception {
        return BotGetLog_TrueCorp.loadLiveProbeConfig(book, new TrueCllsCredentialStore.StoredCredential("", ""));
    }

    private static void expectMissing(File book) throws Exception {
        try { read(book); } catch (IllegalArgumentException expected) {
            if (expected.getMessage().contains("gatewayUsername and gatewayPassword")) return;
            throw expected;
        }
        throw new AssertionError("Missing or mismatched gateway account accepted");
    }

    private static void write(File file, String user, String password) throws Exception {
        try (Workbook book = new XSSFWorkbook(); OutputStream out = Files.newOutputStream(file.toPath())) {
            Sheet sheet = book.createSheet("_setting_TRUE");
            for (String[] pair : new String[][]{{"gatewayHost", "example.invalid"}, {"gatewayUsername", user}, {"gatewayPassword", password}}) {
                Row row = sheet.createRow(sheet.getPhysicalNumberOfRows());
                row.createCell(0).setCellValue(pair[0]);
                row.createCell(1).setCellValue(pair[1]);
            }
            book.write(out);
        }
    }
}
