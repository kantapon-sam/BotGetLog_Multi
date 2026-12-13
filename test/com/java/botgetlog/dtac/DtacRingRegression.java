package com.java.botgetlog.dtac;

import com.java.botgetlog.dtac.BotGetLog_DTAC.DeviceTask;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** No SSH connections. Exercises the same spreadsheet, LLDP and export code as the desktop JAR. */
public final class DtacRingRegression {
    private static final String HW = "HW-LLDP-Link_OPTIC";
    private static final String ZTE = "ZTE-LLDP-Link_OPTIC";

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("dtac-ring-test-");
        try (Workbook book = new XSSFWorkbook()) {
            Sheet devices = book.createSheet("deviceList_DTAC");
            row(devices, 1, "Run", "Group", "Device", "IP", "Command");
            row(devices, 2, "Y", "", "ABC1234-AC-01", "10.0.0.1", HW);
            row(devices, 3, "N", "", "abc1234-ag-02", "10.0.0.2", "ZTE-ARP");
            row(devices, 4, "", "", "ABC1234-CO-03", "", "");
            row(devices, 5, "Y", "", "CPE-ABC1234", "10.0.0.9", HW);
            row(devices, 6, "", "", "XYZ0001-AC-01", "10.0.0.6", "");
            row(devices, 7, "", "", "XYZ0001-AC-01", "10.0.0.7", "");
            row(devices, 10000, "Y", "", "ZZZ0001-AG-01", "10.0.0.8", "ZTE-ARP");
            Sheet commands = book.createSheet("cmdSet");
            row(commands, 1, HW, ZTE);
            row(commands, 2, "screen-length 0 temporary", "terminal length 0");
            row(commands, 3, "display lldp neighbor", "show lldp neighbor brief");
            row(commands, 4, "quit", "quit");
            Path csv = root.resolve(DtacDatabase.FILE);
            DtacDatabase.ensureTemplate(csv);
            check(read(csv).trim().equals("Device Name,IP"), "template must have two columns");
            String data = "\uFEFFDevice Name,IP\nABC1234-AG-02,10.0.0.22\n\"ABC1234-CO-03\",\"10.0.0.3\"\n"
                    + "ABC1234-AC-04,10.0.0.4\nABC1234-AC-04,10.0.0.4\nXYZ0001-AC-01,10.0.0.11\n"
                    + "ABC1234-AG-05,10.0.0.2\nABC1234-AG-06,10.0.0.256\nABC1234-AG-07,10.0.0.17\n"
                    + "ABC1234-AG-07,10.0.0.18\nABC1234-AC-08,10.0.0.8\n";
            Files.write(csv, data.getBytes(StandardCharsets.UTF_8));
            DtacDatabase.ensureTemplate(csv);
            LocalDate day = LocalDate.of(2026, 12, 13);
            Path runs = root.resolve("DTAC_Ring");
            Path shared = root.resolve("Total_Log");
            DtacRing ring = new DtacRing(csv, book, day);
            DeviceTask first = only(ring.begin(runs));
            check(first == only(ring.begin(runs)), "credential retry must keep the original queue");
            check(first.rowNum == 2 && first.deviceName.equals("ABC1234-AC-01"), "selected seed");
            File log = log(first, HW, huawei(first, "abc1234-ag-02.example", "ABC1234-AG-02", "CPE-AG-FOO-AC-02",
                    "CPE-ABC1234", "XYZ0001-AC-01", "ABC1234-AG-06", "ABC1234-AG-07", "ABC1234-AG-05"));
            check(log.getParentFile().toPath().equals(first.logDirectory), "dedicated log folder");
            Method find = BotGetLog_DTAC.class.getDeclaredMethod("findLatestMatchingLogFile", DeviceTask.class);
            find.setAccessible(true);
            check(log.equals(find.invoke(null, first)), "DTAC completion check sees ring logs");
            DeviceTask second = only(completed(ring, first, log));
            check(second.rowNum == 3 && "10.0.0.2".equals(second.ip) && HW.equals(second.cmdSet),
                    "unselected Excel address wins over CSV and ARP must not propagate");
            DeviceTask third = only(completed(ring, second, log(second, ZTE, zte(second, first.deviceName,
                    "ABC1234-CO-03", "ABC1234-AG-09"))));
            check(third.rowNum == 10003 && "10.0.0.3".equals(third.ip), "blank Excel IP falls back to CSV");
            DeviceTask fourth = only(completed(ring, third, log(third, HW, huawei(third, second.deviceName,
                    "ABC1234-AC-04", first.deviceName))));
            check(fourth.rowNum == 10004 && "10.0.0.4".equals(fourth.ip), "CSV-only peer");
            check(completed(ring, fourth, log(fourth, ZTE, zte(fourth, first.deviceName, third.deviceName))).isEmpty(),
                    "loop must stop");
            Path out = first.logDirectory.getParent();
            check(ring.needsReview() && ring.finish(false).contains("Collected 4"), "export summary");
            String members = read(out.resolve("Ring_Members.csv"));
            check(members.contains("deviceList_DTAC,3,3,COLLECTED"), "Excel attribution");
            check(members.contains("DTAC_Database.csv,3,10003,COLLECTED,[10003]10.0.0.3_ABC1234-CO-03_HW-LLDP-Link_OPTIC_"),
                    "CSV attribution and log identity");
            check(!members.contains("CPE-") && !members.contains("AC-08"), "role filter and command boundary");
            String missing = read(out.resolve("Unknown_Neighbor.csv"));
            for (String reason : Arrays.asList("AG-09,NO_IP", "AC-01,CONFLICTING_IP", "AG-05,DUPLICATE_IP",
                    "AG-06,INVALID_IP", "AG-07,CONFLICTING_IP")) check(missing.contains(reason), reason);
            check(read(out.resolve("Ring_Links.csv")).contains("ABC1234-AC-01,ABC1234-AG-02,Y"), "reciprocal link");
            try (Stream<Path> files = Files.list(out.resolve("LLDP_Neighbor"))) {
                check(files.filter(p -> p.toString().endsWith(".csv")).count() >= 5, "combined optical export");
            }
            Files.write(first.logDirectory.resolve("extra_HW-LLDP-Link_OPTIC_2026-12-13.txt"),
                    Arrays.asList("unrelated"), StandardCharsets.UTF_8);
            Path repeat = DtacRingExport.export(out);
            check(!repeat.equals(out.resolve("LLDP_Neighbor")) && Files.isDirectory(repeat), "export must be isolated");
            check(data.equals(read(csv)) && devices.getPhysicalNumberOfRows() == 8, "source files unchanged");
            check(DtacDatabase.device("CPE-ABC1234-AC-01").isEmpty(), "no embedded names");
            check(DtacDatabase.device("ABC1234-AGG-01").isEmpty(), "no prefix matches");
            DtacRing warm = new DtacRing(csv, book, day);
            check(warm.begin(runs).isEmpty() && warm.reusedCount() == 4, "complete ring needs no login or SSH");
            check(warm.finish(false).contains("Reused 4 | New 0"), "only reachable cached logs count");
            Path original = shared.resolve(log.getName());
            String valid = read(original);
            Path legacy = Files.createDirectories(runs.resolve("20261213_080000_001/Total_Log"));
            Path old = legacy.resolve(log.getName().replace("[2]", "[500]"));
            Files.move(original, old);
            Files.write(legacy.getParent().resolve("Ring_Members.csv"), Arrays.asList(
                    "ABC1234-AC-01,10.0.0.1,SEED,deviceList_DTAC,500,500,COLLECTED," + old.getFileName()), StandardCharsets.UTF_8);
            check(Files.isDirectory(DtacRingExport.export(legacy.getParent())), "legacy export");
            Path secondLog;
            try (Stream<Path> paths = Files.list(shared)) {
                secondLog = paths.filter(p -> p.getFileName().toString().startsWith("[3]")).findFirst().get();
            }
            String zteText = read(secondLog);
            Files.write(secondLog, zteText.replace("show lldp neighbor brief", "show clock").getBytes(StandardCharsets.UTF_8));
            devices.getRow(2).getCell(0).setCellValue("Y");
            devices.getRow(2).getCell(4).setCellValue(ZTE);
            DtacRing partial = new DtacRing(csv, book, day);
            DeviceTask missingTask = only(partial.begin(runs));
            check(partial.reusedCount() == 1 && missingTask.ip.equals(second.ip), "reuse legacy seed and run only incomplete seed");
            check(Files.exists(old) && Files.exists(shared.resolve(old.getFileName())), "import without moving previous log");
            check(completed(partial, missingTask, log(missingTask, ZTE, zteText)).isEmpty(), "reuse all further neighbors");
            check(partial.finish(false).contains("Reused 3 | New 1"), "partial restart");
            Path partialOutput = missingTask.logDirectory.getParent();
            String report = read(partialOutput.resolve("Ring_Members.csv"));
            check(report.contains("deviceList_DTAC,2,500,COLLECTED") && report.contains(",REUSED,")
                    && report.contains("_run") && report.contains(",NEW,"), "old row number and collision-safe filename");
            check(!read(secondLog).contains("show lldp neighbor brief") && Files.isDirectory(DtacRingExport.export(partialOutput)),
                    "preserve original and re-export the replacement");
            Files.write(shared.resolve(old.getFileName()), Arrays.asList("changed"), StandardCharsets.UTF_8);
            try {
                DtacRingExport.export(partialOutput);
                throw new AssertionError("changed shared log should fail verification");
            } catch (java.io.IOException expected) {
                check(expected.getMessage().contains("changed"), "detect changed log");
            }
            Files.delete(old);
            Files.write(original, valid.replace(first.deviceName, "ABC1234-AG-11").getBytes(StandardCharsets.UTF_8));
            Files.write(shared.resolve(log.getName().replace("10.0.0.1_", "10.0.0.9_")), valid.getBytes(StandardCharsets.UTF_8));
            Files.write(shared.resolve(log.getName().replace(first.deviceName, "ABC1234-AG-11")), valid.getBytes(StandardCharsets.UTF_8));
            Files.write(shared.resolve(log.getName().replace("[2]", "[7]")), valid.replace("quit", "").getBytes(StandardCharsets.UTF_8));
            Files.write(shared.resolve(log.getName().replace("[2]", "[8]")), (valid + "[ERROR] incomplete\n").getBytes(StandardCharsets.UTF_8));
            devices.getRow(2).getCell(0).setCellValue("N");
            DtacRing reject = new DtacRing(csv, book, day);
            check(only(reject.begin(runs)).ip.equals(first.ip) && reject.reusedCount() == 0,
                    "skip wrong prompt, device, IP, truncated and failed logs");
            devices.getRow(1).getCell(0).setCellValue("N");
            devices.getRow(3).getCell(0).setCellValue("Y");
            devices.getRow(3).getCell(4).setCellValue("LLDP-Link_OPTIC");
            DtacRing backupSeed = new DtacRing(csv, book, day.plusDays(1));
            DeviceTask csvSeed = only(backupSeed.begin(runs));
            check("10.0.0.3".equals(csvSeed.ip), "CSV resolves selected blank IP");
            check(csvSeed.rowNum == 10003 && find.invoke(null, csvSeed) == null, "previous runs cannot satisfy a new task");
            backupSeed.failed(csvSeed, "NETWORK_FAILED");
            check(backupSeed.finish(false).contains("Collected 0"), "failed task must not expand from old logs");
            System.out.println("PASS DTAC LLDP ring");
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }

    private static void row(Sheet sheet, int number, String... cells) {
        Row row = sheet.createRow(number - 1);
        for (int i = 0; i < cells.length; i++) row.createCell(i).setCellValue(cells[i]);
    }

    private static String huawei(DeviceTask task, String... peers) {
        String p = "<" + task.deviceName + ">";
        StringBuilder log = new StringBuilder(p + "screen-length 0 temporary\n" + p + "display lldp neighbor\n");
        for (int i = 0; i < peers.length; i++) {
            log.append("GigabitEthernet0/0/").append(i + 1).append(" has 1 neighbor(s):\n")
                    .append("System name : ").append(peers[i]).append("\nPort ID : GE1/0/1\n");
        }
        return log + p + "display version\nSystem name : ABC1234-AC-08\n" + p
                + "display interface\nGigabitEthernet0/0/1 current state : UP\n" + p + "quit\n";
    }

    private static String zte(DeviceTask task, String... peers) {
        String p = task.deviceName + "#";
        StringBuilder log = new StringBuilder(p + "terminal length 0\n" + p + "show lldp neighbor brief\n"
                + "Local Interface Scope Chassis ID Port ID Holdtime System Name\n");
        for (int i = 0; i < peers.length; i++) {
            log.append("  gei-0/0/0/").append(i + 1).append(" NB aabb.ccdd.eeff 9/2/5 120 ").append(peers[i]).append("\n");
        }
        return log + p + "show version\nZXCTN 6120H-S\n" + p + "quit\n";
    }

    private static File log(DeviceTask task, String command, String body) throws Exception {
        String name = "[" + task.rowNum + "]" + task.ip + "_" + task.deviceName + "_" + command + "_2026-12-13.txt";
        return Files.write(task.logDirectory.resolve(name), body.getBytes(StandardCharsets.UTF_8)).toFile();
    }

    private static List<DeviceTask> completed(DtacRing ring, DeviceTask task, File file) throws Exception {
        DtacLogStore.Capture capture = task.ringStore.inspect(task, file, false);
        check(capture != null && capture.file.isFile(), "accepted fresh log");
        ring.completed(task, capture);
        return ring.nextBatch();
    }

    private static DeviceTask only(List<DeviceTask> batch) {
        check(batch.size() == 1, "Expected one task, got " + batch.size());
        return batch.get(0);
    }

    private static String read(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
