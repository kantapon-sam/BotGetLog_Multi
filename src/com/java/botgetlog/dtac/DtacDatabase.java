package com.java.botgetlog.dtac;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read-only address book. An Excel address always has priority over the CSV. */
final class DtacDatabase {
    static final String FILE = "DTAC_Database.csv";
    static final String EXCEL = "deviceList_DTAC";
    private static final Pattern NAME = Pattern.compile("[A-Z0-9]+-(?:AC|AG|CO)-[0-9]+(?:_[A-Z0-9]+)*");
    private static final Pattern PAIR = Pattern.compile(
            "\\s*(?:\"([^\"]*)\"|([^,\"]*))\\s*,\\s*(?:\"([^\"]*)\"|([^,\"]*))\\s*");

    static final class Address {
        final String ip;
        final String source;
        final int row;
        final int logNumber;
        final String error;

        Address(String ip, String source, int row, int logNumber, String error) {
            this.ip = ip;
            this.source = source;
            this.row = row;
            this.logNumber = logNumber;
            this.error = error;
        }
    }

    private final Map<String, Address> excel = new HashMap<>();
    private final Map<String, Address> backup = new HashMap<>();

    static void ensureTemplate(Path file) throws IOException {
        if (Files.exists(file)) return;
        try {
            Files.write(file, "Device Name,IP\r\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
        } catch (FileAlreadyExistsException ignored) {
            // Another DTAC window created it first.
        }
    }

    static String device(String raw) {
        String name = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        int dot = name.indexOf('.');
        if (dot > 0 && name.substring(dot).matches("(?:\\.[A-Z0-9-]+)+\\.?")) name = name.substring(0, dot);
        return NAME.matcher(name).matches() ? name : "";
    }

    static String value(Row row, int col) {
        String text = BotGetLog_DTAC.getCellString(row.getCell(col));
        return text == null ? "" : text.trim();
    }

    DtacDatabase(Sheet sheet, Path file) throws IOException {
        int lastExcelRow = sheet.getLastRowNum() + 1;
        for (Row row : sheet) {
            if (row.getRowNum() == 0) continue;
            int number = row.getRowNum() + 1;
            add(excel, device(value(row, 2)), value(row, 3), EXCEL, number, number);
        }
        ensureTemplate(file);
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            int row = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                row++;
                if (row == 1) line = line.replaceFirst("^\\uFEFF", "");
                if (line.trim().isEmpty()) continue;
                Matcher pair = PAIR.matcher(line);
                if (!pair.matches()) throw new IOException("Expected Device Name,IP in " + FILE + " row " + row);
                String raw = (pair.group(1) == null ? pair.group(2) : pair.group(1)).trim();
                String ip = (pair.group(3) == null ? pair.group(4) : pair.group(3)).trim();
                if (row == 1 && raw.equalsIgnoreCase("Device Name") && ip.equalsIgnoreCase("IP")) continue;
                add(backup, device(raw), ip, FILE, row, lastExcelRow + row);
            }
        }
    }

    private static void add(Map<String, Address> map, String name, String ip, String source, int row, int logNumber) {
        if (name.isEmpty() || ip.isEmpty()) return;
        Address previous = map.get(name);
        if (previous != null && previous.ip.equals(ip)) return;
        String error = previous != null ? "CONFLICTING_IP" : validIp(ip) ? "" : "INVALID_IP";
        map.put(name, new Address(error.isEmpty() ? ip : "", source, row, logNumber, error));
    }

    Address lookup(String name) {
        Address address = excel.get(name);
        if (address == null) address = backup.get(name);
        return address == null ? new Address("", "", 0, 0, "NO_IP") : address;
    }

    private static boolean validIp(String ip) {
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255) return false;
        }
        int first = Integer.parseInt(parts[0]);
        return first > 0 && first != 127 && first < 224;
    }
}
