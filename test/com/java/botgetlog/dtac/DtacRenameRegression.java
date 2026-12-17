package com.java.botgetlog.dtac;

import com.java.botgetlog.dtac.BotGetLog_DTAC.DeviceTask;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Stream;

/** End-to-end coordinator and real POI files with synthetic command results, never a login. */
public final class DtacRenameRegression {
    private static final String HW = "HW-LLDP-Link_OPTIC", ZTE = "ZTE-LLDP-Link_OPTIC";
    private static final String CSV = "\uFEFFDevice Name,IP\r\n\"OLD1-AC-01\",\"192.0.2.1\"\r\n"
            + "OLD2-AG-01,192.0.2.2\r\nKEEP3-CO-01,192.0.2.3\r\n";
    private static Path book, csv, root;
    private static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }
    private static void row(Sheet s, int num, String... values) {
        Row r = s.createRow(num);
        for (int i = 0; i < values.length; i++) r.createCell(i).setCellValue(values[i]);
    }

    private static DtacRing start(String test, String data) throws Exception {
        Path dir = Files.createDirectory(root.resolve(test));
        csv = Files.write(dir.resolve(DtacDatabase.FILE), data.getBytes(StandardCharsets.UTF_8));
        book = dir.resolve("UserInterface_Input.xlsx");
        try (Workbook w = new XSSFWorkbook()) {
            Sheet s = w.createSheet(DtacDatabase.EXCEL);
            row(s, 0, "Y", "Group", "Device Name", "IP", "cmdSet");
            row(s, 1, "Y", "group", "OLD1-AC-01", "192.0.2.1", ZTE);
            row(s, 2, "Y", "group", "OLD2-AG-01", "192.0.2.2", HW);
            row(s, 3, "N", "group", "KEEP3-CO-01", "192.0.2.3", HW);
            row(w.createSheet("Custom"), 0, "KEEP");
            Sheet c = w.createSheet("cmdSet");
            row(c, 0, HW, ZTE);
            row(c, 1, "screen-length 0 temporary", "terminal length 0");
            row(c, 2, "display lldp neighbor", "show lldp neighbor brief");
            row(c, 3, "display interface", "show interface");
            row(c, 4, "quit", "quit");
            try (OutputStream out = Files.newOutputStream(book)) { w.write(out); }
            return new DtacRing(csv, w, LocalDate.of(2026, 12, 17));
        }
    }

    private static List<DeviceTask> begin(DtacRing ring) throws Exception {
        return ring.begin(book.getParent().resolve("_output/DTAC_Ring"));
    }

    private static String zte(String name) {
        String p = name + "#";
        return "IP Loopback :192.0.2.1\n" + p + "terminal length 0\n" + p + "show lldp neighbor brief\n"
                + "Local Interface Scope Chassis ID Port ID Holdtime System Name\n"
                + "  gei-0/0/0/1 NB aabb.ccdd.eeff 9/2/5 120 OLD2-AG-01\n"
                + p + "show interface\n" + p + "quit\n";
    }

    private static String hw(String name) {
        String p = "<" + name + ">";
        return p + "screen-length 0 temporary\n" + p + "display lldp neighbor\n"
                + "GigabitEthernet0/0/1 has 1 neighbor(s):\nSystem name : NEW1-AC-01\nPort ID : GE1/0/1\n"
                + p + "display interface\nGigabitEthernet0/0/1 current state : UP\n"
                + "LoopBack0 current state : UP\nLine protocol current state : UP (spoofing)\n"
                + "Internet Address is 192.0.2.2/32\n" + p + "quit\n";
    }

    private static Path log(DeviceTask task, String body) throws Exception {
        return Files.write(task.logDirectory.resolve("[" + task.rowNum + "]" + task.ip + "_" + task.deviceName
                + "_" + task.cmdSet + "_2026-12-17.txt"), body.getBytes(StandardCharsets.UTF_8));
    }

    private static Path collect(DtacRing ring, DeviceTask task, String body) throws Exception {
        Path path = log(task, body);
        DtacLogStore.Capture capture = task.ringStore.inspect(task, path.toFile(), false);
        if (capture == null) ring.failed(task, "COMMAND_INCOMPLETE");
        else ring.completed(task, capture);
        return path;
    }

    private static String read(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static void success() throws Exception {
        DtacRing ring = start("verified", CSV);
        byte[] before = Files.readAllBytes(book);
        List<DeviceTask> tasks = begin(ring);
        Path out = tasks.get(0).logDirectory.getParent();
        Path a = collect(ring, tasks.get(0), zte("NEW1-AC-01"));
        String huawei = hw("NEW2-AG-01").replace("NEW1-AC-01", "OLD1-AC-01");
        Path b = collect(ring, tasks.get(1), huawei);
        check(ring.nextBatch().isEmpty(), "old and new peer aliases deduplicated");
        check(ring.finish(false).contains("Names updated 2") && !ring.needsReview(), "verified updates");
        check(!Files.exists(a) && !Files.exists(b), "fresh logs moved");
        Path shared = out.getParent().resolveSibling("Total_Log");
        check(read(shared.resolve(a.getFileName().toString().replace("OLD1", "NEW1"))).equals(zte("NEW1-AC-01")), "ZTE log unchanged");
        check(read(shared.resolve(b.getFileName().toString().replace("OLD2", "NEW2"))).equals(huawei), "Huawei log unchanged");
        Path backup = shared.resolveSibling("System_Log/Input_Backup/DTAC_" + out.getFileName());
        check(Arrays.equals(before, Files.readAllBytes(backup.resolve(book.getFileName()))) && read(backup.resolve(csv.getFileName())).equals(CSV), "backups");
        check(read(csv).equals(CSV.replace("OLD", "NEW")), "CSV quoting, BOM, CRLF preserved");
        try (InputStream in = Files.newInputStream(book); Workbook saved = WorkbookFactory.create(in)) {
            Sheet s = saved.getSheet(DtacDatabase.EXCEL);
            check(s.getRow(1).getCell(2).toString().equals("NEW1-AC-01") && s.getRow(2).getCell(2).toString().equals("NEW2-AG-01"), "names in C");
            check(s.getRow(1).getCell(3).toString().equals("192.0.2.1") && s.getRow(1).getCell(4).toString().equals(ZTE)
                    && s.getRow(3).getCell(0).toString().equals("N") && saved.getSheet("Custom").getRow(0).getCell(0).toString().equals("KEEP"), "unrelated data");
            // Keep the history only under an earlier run date, independent of the test machine's clock.
            String yesterday = LocalDate.now().minusDays(1).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
            Path archived = Files.createDirectory(out.getParent().resolve(yesterday + "_080000_000"));
            Files.move(out.resolve("Name_Updates.csv"), archived.resolve("Name_Updates.csv"));
            DtacRing next = new DtacRing(csv, saved, LocalDate.of(2026, 12, 18));
            check(begin(next).isEmpty() && next.reusedCount() == 2, "next run reuses new names");
            check(next.finish(false).contains("Unresolved 0") && !next.needsReview(), "cached neighbor names stay resolved");
            Files.move(archived.resolve("Name_Updates.csv"), out.resolve("Name_Updates.csv"));
        }
        check(read(out.resolve("Name_Updates.csv")).contains("OLD1-AC-01,NEW1-AC-01,UPDATED"), "history");
        check(!read(out.resolve("Ring_Members.csv")).contains("OLD") && read(out.resolve("Ring_Links.csv")).contains("NEW1-AC-01,NEW2-AG-01,Y"), "current Ring names");
        for (Path report : Arrays.asList(out.resolve("LLDP_Neighbor"), DtacRingExport.export(out))) {
            boolean found = false;
            try (DirectoryStream<Path> files = Files.newDirectoryStream(report, "DataLLDP_Neighbor_*.csv")) {
                for (Path file : files) {
                    String rows = read(file);
                    check(!rows.contains("OLD1-AC-01"), "stale optical neighbor");
                    if (rows.contains("NEW1-AC-01") && rows.contains("NEW2-AG-01")) found = true;
                }
            }
            check(found, "optical local and remote names in export");
        }
    }

    private static void syncExcel() throws Exception {
        String data = CSV.replace("OLD1", "NEW1");
        DtacRing ring = start("database-first", data);
        List<DeviceTask> tasks = begin(ring);
        check(tasks.get(0).deviceName.equals("NEW1-AC-01"), "CSV first");
        Path file = collect(ring, tasks.get(0), zte("NEW1-AC-01"));
        check(ring.finish(false).contains("Names updated 1") && data.equals(read(csv)), "only Excel changed");
        try (InputStream in = Files.newInputStream(book); Workbook w = WorkbookFactory.create(in)) {
            check(w.getSheet(DtacDatabase.EXCEL).getRow(1).getCell(2).toString().equals("NEW1-AC-01"), "Excel matches CSV");
        }
        check(Files.exists(file.getParent().getParent().getParent().resolveSibling("Total_Log").resolve(file.getFileName())), "matching log moved");
    }

    private static void interrupted(boolean stop) throws Exception {
        DtacRing ring = start(stop ? "stop" : "changed-log", CSV);
        byte[] before = Files.readAllBytes(book);
        DeviceTask task = begin(ring).get(0);
        Path log = collect(ring, task, zte("NEW1-AC-01"));
        if (!stop) Files.write(log, new byte[]{1}, StandardOpenOption.APPEND);
        Path run = task.logDirectory.getParent();
        ring.finish(stop);
        check(read(run.resolve("Name_Updates.csv")).contains(stop ? "NOT_COMPLETED" : "LOG_RENAME_FAILED"), "held rename");
        check(!read(run.resolve("Ring_Links.csv")).contains("OLD") && Files.exists(log), "exclude unverified links");
        check(Arrays.equals(before, Files.readAllBytes(book)) && read(csv).equals(CSV), "interrupted input retained");
    }

    private static void reject(String test, String first, String second, String issue) throws Exception {
        DtacRing ring = start(test, CSV);
        byte[] before = Files.readAllBytes(book);
        List<DeviceTask> tasks = begin(ring);
        Path a = collect(ring, tasks.get(0), first);
        Path b = collect(ring, tasks.get(1), second);
        ring.finish(false);
        check(ring.needsReview() && Files.exists(a) && Files.exists(b), test + " holds logs");
        check(Arrays.equals(before, Files.readAllBytes(book)) && read(csv).equals(CSV), test + " inputs unchanged");
        check(read(a.getParent().getParent().resolve("Name_Updates.csv")).contains(issue), test + " review");
    }

    private static void unavailable(boolean locked) throws Exception {
        DtacRing ring = start(locked ? "lock" : "concurrent", CSV);
        List<DeviceTask> tasks = begin(ring);
        byte[] before = Files.readAllBytes(book);
        Path a = collect(ring, tasks.get(0), zte("NEW1-AC-01"));
        if (locked) Files.createFile(book.resolveSibling("~$UserInterface_Input.xlsx"));
        else Files.write(csv, "EXTRA-CO-01,192.0.2.99\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        String expected = read(csv);
        ring.finish(false);
        check(Arrays.equals(before, Files.readAllBytes(book)) && read(csv).equals(expected), "edited/locked inventory preserved");
        check(!Files.exists(a) && read(a.getParent().getParent().resolve("Name_Updates.csv")).contains("INPUT_SAVE_FAILED"), "verified log retained");
    }

    private static void rollback() throws Exception {
        Path dir = Files.createDirectory(root.resolve("rollback"));
        Path backup = Files.createDirectory(dir.resolve("saved"));
        Map<Path, Path> edits = new LinkedHashMap<>();
        for (String name : Arrays.asList("one", "two")) {
            Path f = Files.write(dir.resolve(name), new byte[]{1});
            Files.copy(f, backup.resolve(name));
            edits.put(f, dir.resolve(name + ".tmp"));
        }
        Files.write(dir.resolve("one.tmp"), new byte[]{2});
        try {
            DtacInventory.replace(edits, backup);
            throw new AssertionError("missing second staging file");
        } catch (IOException expected) {
            for (Path file : edits.keySet()) check(Files.readAllBytes(file)[0] == 1, "first file rolled back");
        }
    }

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("dtac-rename-");
        try {
            success();
            syncExcel();
            interrupted(true);
            interrupted(false);
            String noIp = hw("NEW2-AG-01").replace("LoopBack0", "GigabitEthernet0/0/2");
            reject("no-ip", zte("NEW1-AC-01").replace("IP Loopback", "Neighbor IP"), noIp, "LOOPBACK_NOT_VERIFIED");
            reject("wrong-ip", zte("NEW1-AC-01").replace("192.0.2.1", "192.0.2.11"), noIp, "LOOPBACK_MISMATCH");
            reject("mixed", zte("NEW1-AC-01").replace("NEW1-AC-01#quit", "OTHER-AC-01#quit"), noIp, "CONFLICTING_PROMPTS");
            reject("busy", zte("KEEP3-CO-01"), noIp, "NAME_IN_USE");
            reject("duplicate", zte("SAME-AC-01"), hw("SAME-AC-01"), "MULTIPLE_LIVE_IPS");
            unavailable(true);
            unavailable(false);
            rollback();
            System.out.println("PASS DTAC live rename, identity guards, logs, backups, concurrency and rollback");
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(p);
            }
        }
    }
}
