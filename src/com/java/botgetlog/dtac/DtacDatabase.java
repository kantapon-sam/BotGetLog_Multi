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

/** Excel supplies the selected IP and log row. A unique CSV pair supplies its current name. */
final class DtacDatabase {
    static final String FILE = "DTAC_Database.csv";
    static final String EXCEL = "deviceList_DTAC";
    private static final Pattern NAME = Pattern.compile("[A-Z0-9]+-(?:AC|AG|CO)-[0-9]+(?:_[A-Z0-9]+)*");
    static final Pattern PAIR = Pattern.compile(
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
    private final Map<String, Address> csv = new HashMap<>();
    private final Map<String, String> namesByIp = new HashMap<>();
    private final Map<String, Address> previousNames = new HashMap<>();
    private final Map<String, String> excelNames = new HashMap<>();
    private final Map<String, String> csvNames = new HashMap<>();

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
        readCsv(file, sheet.getLastRowNum() + 1);
        for (Row row : sheet) {
            if (row.getRowNum() == 0) continue;
            int number = row.getRowNum() + 1;
            String old = device(value(row, 2));
            String ip = value(row, 3);
            remember(excelNames, ip, old);
            if (old.isEmpty()) continue;
            String name = namesByIp.getOrDefault(ip, old);
            add(excel, name, ip, EXCEL, number, number);
            if (!name.equals(old)) add(previousNames, old, ip, EXCEL, number, number);
        }
    }

    private void readCsv(Path file, int lastExcelRow) throws IOException {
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
                String name = device(raw);
                remember(csvNames, ip, name);
                add(csv, name, ip, FILE, row, lastExcelRow + row);
                if (!name.isEmpty() && !ip.isEmpty()) {
                    namesByIp.merge(ip, name, (a, b) -> a.equals(b) ? a : "");
                }
            }
        }
        // Only one-to-one pairs may rename an Excel target. Never change its IP.
        namesByIp.entrySet().removeIf(e -> e.getValue().isEmpty() || !csv.get(e.getValue()).ip.equals(e.getKey()));
    }

    // Empty marks an ambiguous or unsupported row. Such rows must never be rewritten.
    private static void remember(Map<String, String> names, String ip, String name) {
        if (!ip.isEmpty()) names.merge(ip, name, (a, b) -> a.equals(b) ? a : "");
    }

    String excelName(String ip) { return excelNames.get(ip); }
    String csvName(String ip) { return csvNames.get(ip); }

    boolean needsUpdate(String ip, String name) {
        return (excelNames.containsKey(ip) && !name.equals(excelName(ip)))
                || (csvNames.containsKey(ip) && !name.equals(csvName(ip)));
    }

    String renameConflict(String ip, String name) {
        if ("".equals(excelName(ip)) || "".equals(csvName(ip))) return "AMBIGUOUS_IP";
        for (Address owner : new Address[]{excel.get(name), previousNames.get(name), csv.get(name)}) {
            if (owner != null && !ip.equals(owner.ip)) return "NAME_IN_USE";
        }
        return "";
    }

    String seedName(Row row) {
        String name = device(value(row, 2));
        if (name.isEmpty()) return "";
        String ip = value(row, 3);
        return ip.isEmpty() ? peerName(name) : namesByIp.getOrDefault(ip, name);
    }

    // LLDP may still advertise the old spelling. A current name at another IP
    // must remain a separate peer, even if it used to label this Excel row.
    String peerName(String name) {
        Address previous = previousNames.get(name);
        if (previous == null || excel.containsKey(name) || csv.containsKey(name)) return name;
        return namesByIp.getOrDefault(previous.ip, name);
    }

    String logDeviceName(String name, String ip) {
        Address previous = previousNames.get(name);
        return previous != null && previous.ip.equals(ip) ? namesByIp.getOrDefault(ip, name) : name;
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
        if (address == null) address = csv.get(name);
        if (address == null) address = previousNames.get(name);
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
