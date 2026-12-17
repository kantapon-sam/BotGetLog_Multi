package com.java.botgetlog.dtac;

import org.apache.poi.ss.usermodel.*;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One coordinator writes the verified changes after collection, never an SSH worker. */
final class DtacInventory {
    private final Path excel;
    private final Path csv;
    private final String initialExcel;
    private final String initialCsv;
    private final DtacDatabase database;
    private static final Pattern LINE = Pattern.compile("[^\\r\\n]+");

    DtacInventory(Path file, DtacDatabase database) throws IOException {
        this.database = database;
        csv = file.toAbsolutePath();
        excel = csv.resolveSibling("UserInterface_Input.xlsx");
        initialExcel = Files.isRegularFile(excel) ? hash(excel) : "";
        initialCsv = hash(csv);
    }

    private static String hash(Path path) throws IOException {
        return DtacLogStore.digest(Files.readAllBytes(path));
    }

    private void unchanged() throws IOException {
        for (Path path : Arrays.asList(excel, csv)) {
            String name = path.getFileName().toString();
            if (Files.exists(path.resolveSibling("~$" + name)) || Files.exists(path.resolveSibling("~$" + name.substring(2)))
                    || Files.isSymbolicLink(path)) throw new IOException("Input open or linked: " + name);
        }
        if (!initialExcel.equals(hash(excel)) || !initialCsv.equals(hash(csv))) {
            throw new IOException("Inventory changed during collection");
        }
    }

    void save(Map<String, String> changes, Path output) throws IOException {
        if (changes.isEmpty()) return;
        Path lock = csv.resolveSibling(".dtac-inventory.lock");
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock held = channel.tryLock()) {
            if (held == null) throw new IOException("Another DTAC job is saving inventory");
            unchanged();
            Map<String, String> sheetChanges = new LinkedHashMap<>();
            Map<String, String> csvChanges = new LinkedHashMap<>();
            for (Map.Entry<String, String> edit : changes.entrySet()) {
                String ip = edit.getKey(), name = edit.getValue();
                if (database.excelName(ip) != null && !name.equals(database.excelName(ip))) sheetChanges.put(ip, name);
                if (database.csvName(ip) != null && !name.equals(database.csvName(ip))) csvChanges.put(ip, name);
            }
            Map<Path, Path> staged = new LinkedHashMap<>();
            try {
                if (!sheetChanges.isEmpty()) {
                    staged.put(excel, Files.createTempFile(excel.getParent(), ".dtac-", ".xlsx"));
                    stageExcel(sheetChanges, staged.get(excel));
                }
                if (!csvChanges.isEmpty()) {
                    staged.put(csv, Files.createTempFile(csv.getParent(), ".dtac-", ".csv"));
                    stageCsv(csvChanges, staged.get(csv));
                }
                Path backups = output.getParent().resolveSibling("System_Log").resolve("Input_Backup");
                Files.createDirectories(backups);
                Path backup = Files.createDirectory(backups.resolve("DTAC_" + output.getFileName()));
                for (Path source : staged.keySet()) {
                    Path saved = Files.copy(source, backup.resolve(source.getFileName()));
                    if (!hash(saved).equals(source.equals(excel) ? initialExcel : initialCsv)) {
                        throw new IOException("Backup mismatch");
                    }
                }
                unchanged();
                replace(staged, backup);
            } finally {
                for (Path tmp : staged.values()) Files.deleteIfExists(tmp);
            }
        }
    }

    private static void move(Path from, Path to) throws IOException {
        Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static void replace(Map<Path, Path> staged, Path backup) throws IOException {
        Path installed = null;
        String installedHash = null;
        try {
            for (Map.Entry<Path, Path> edit : staged.entrySet()) {
                Path target = edit.getKey();
                if (!hash(target).equals(hash(backup.resolve(target.getFileName())))) throw new IOException("Input changed");
                String next = hash(edit.getValue());
                move(edit.getValue(), target);
                installed = target;
                installedHash = next;
            }
        } catch (IOException failure) {
            // At most two files. Restore the first only if nobody edited it after our replacement.
            if (installed != null) {
                if (!hash(installed).equals(installedHash)) throw new IOException("Concurrent edit during rollback", failure);
                Path restore = Files.createTempFile(installed.getParent(), ".dtac-restore-", ".tmp");
                try {
                    Files.copy(backup.resolve(installed.getFileName()), restore, StandardCopyOption.REPLACE_EXISTING);
                    move(restore, installed);
                } finally {
                    Files.deleteIfExists(restore);
                }
            }
            throw failure;
        }
    }

    private void stageExcel(Map<String, String> changes, Path temp) throws IOException {
        try (InputStream in = Files.newInputStream(excel); Workbook book = WorkbookFactory.create(in)) {
            Sheet sheet = book.getSheet(DtacDatabase.EXCEL);
            Set<String> found = new HashSet<>();
            for (Row row : sheet) {
                if (row.getRowNum() == 0) continue;
                String ip = DtacDatabase.value(row, 3);
                if (!changes.containsKey(ip)) continue;
                Cell cell = row.getCell(2);
                if (cell == null || cell.getCellType() != CellType.STRING || row.getCell(3).getCellType() != CellType.STRING
                        || !database.excelName(ip).equals(DtacDatabase.device(cell.getStringCellValue()))) {
                    throw new IOException("Excel row changed or contains a formula");
                }
                cell.setCellValue(changes.get(ip));
                found.add(ip);
            }
            if (!found.equals(changes.keySet())) throw new IOException("Missing Excel IP");
            try (OutputStream out = Files.newOutputStream(temp)) { book.write(out); }
        }
        try (InputStream in = Files.newInputStream(temp); Workbook book = WorkbookFactory.create(in)) {
            Set<String> verified = new HashSet<>();
            for (Row row : book.getSheet(DtacDatabase.EXCEL)) {
                String ip = DtacDatabase.value(row, 3);
                if (!changes.containsKey(ip)) continue;
                if (!changes.get(ip).equals(DtacDatabase.value(row, 2))) throw new IOException("Excel verification failed");
                verified.add(ip);
            }
            if (!verified.equals(changes.keySet())) throw new IOException("Missing saved Excel IP");
        }
    }

    private void stageCsv(Map<String, String> changes, Path temp) throws IOException {
        String text = new String(Files.readAllBytes(csv), StandardCharsets.UTF_8);
        Matcher lines = LINE.matcher(text);
        Set<String> found = new HashSet<>();
        StringBuilder result = new StringBuilder();
        int last = 0;
        while (lines.find()) {
            int start = lines.start() == 0 && text.startsWith("\uFEFF") ? 1 : lines.start();
            Matcher pair = DtacDatabase.PAIR.matcher(text.substring(start, lines.end()));
            if (!pair.matches()) continue;
            String ip = pair.group(pair.group(3) == null ? 4 : 3).trim();
            if (!changes.containsKey(ip)) continue;
            int group = pair.group(1) == null ? 2 : 1;
            if (!database.csvName(ip).equals(DtacDatabase.device(pair.group(group)))) throw new IOException("CSV row changed");
            String field = pair.group(group);
            int begin = start + pair.start(group) + field.indexOf(field.trim());
            result.append(text, last, begin).append(changes.get(ip));
            last = begin + field.trim().length();
            found.add(ip);
        }
        if (!found.equals(changes.keySet())) throw new IOException("Missing CSV IP");
        byte[] bytes = result.append(text.substring(last)).toString().getBytes(StandardCharsets.UTF_8);
        Files.write(temp, bytes);
        if (!Arrays.equals(bytes, Files.readAllBytes(temp))) throw new IOException("CSV verification failed");
    }
}
