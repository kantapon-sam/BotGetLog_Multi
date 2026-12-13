package com.java.botgetlog.dtac;

import com.java.botgetlog.dtac.BotGetLog_DTAC.DeviceTask;
import com.java.botgetlog.dtac.BotGetLog_DTAC.TaskValidationInfo;
import com.java.botgetlog.dtac.DtacDatabase.Address;
import com.java.tools.linkoptical.Check_Link_Optical;
import com.java.tools.linkoptical.Link_Optical;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Only the coordinator expands the queue, after each batch and its network retries. */
final class DtacRing {
    private static final String HW = "HW-LLDP-Link_OPTIC";
    private static final String ZTE = "ZTE-LLDP-Link_OPTIC";
    final int threads;
    private final Map<String, String> seeds = new LinkedHashMap<>();
    private final DtacDatabase database;
    private final TaskValidationInfo validation;
    private final Map<String, String> status = new LinkedHashMap<>();
    private final Map<String, String> parents = new LinkedHashMap<>();
    private final Set<String> scheduledIps = new HashSet<>();
    private final Map<String, Set<String>> links = new LinkedHashMap<>();
    private final Map<String, File> logs = new LinkedHashMap<>();
    private Path output;
    private int unresolved;

    DtacRing(Path file, Workbook workbook) throws IOException {
        Sheet sheet = workbook.getSheet(DtacDatabase.EXCEL);
        if (sheet == null) throw new IOException("Missing deviceList_DTAC");
        database = new DtacDatabase(sheet, file);
        for (Row row : sheet) {
            if (row.getRowNum() == 0 || !BotGetLog_DTAC.shouldRunDeviceRow(row)) continue;
            String name = DtacDatabase.device(DtacDatabase.value(row, 2));
            if (name.isEmpty()) continue;
            for (int i = 4; i < row.getLastCellNum(); i++) {
                String cmd = DtacDatabase.value(row, i);
                if (HW.equalsIgnoreCase(cmd) || ZTE.equalsIgnoreCase(cmd) || "LLDP-Link_OPTIC".equalsIgnoreCase(cmd)) {
                    seeds.putIfAbsent(name, ZTE.equalsIgnoreCase(cmd) ? ZTE : HW);
                    break;
                }
            }
        }
        if (seeds.isEmpty()) throw new IOException("Select Y for an AG / CO / AC with HW-LLDP-Link_OPTIC or ZTE-LLDP-Link_OPTIC.");
        // DTAC's existing prompt detection selects HW or ZTE per connection.
        validation = BotGetLog_DTAC.buildTaskValidationInfo(HW, workbook);
        if (validation.firstCommands.isEmpty() || validation.lastCommands.isEmpty()) {
            throw new IOException("LLDP-Link_OPTIC commands missing from cmdSet.");
        }
        threads = BotGetLog_DTAC.readThreadCount(workbook);
    }

    String firstSeedIp() throws IOException {
        for (String name : seeds.keySet()) {
            Address address = database.lookup(name);
            if (address.error.isEmpty()) return address.ip;
        }
        throw new IOException("No unique valid IP for any selected seed. Check deviceList_DTAC and DTAC_Database.csv.");
    }

    List<DeviceTask> begin(Path root) throws IOException {
        Files.createDirectories(root);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"));
        output = Files.createDirectory(root.resolve(stamp));
        Files.createDirectory(output.resolve("Total_Log"));
        System.out.println("[RING] Output " + output);
        List<DeviceTask> batch = new ArrayList<>();
        for (Map.Entry<String, String> entry : seeds.entrySet()) {
            schedule(batch, entry.getKey(), "SEED", entry.getValue());
        }
        return batch;
    }

    private void schedule(List<DeviceTask> batch, String name, String parent, String command) {
        if (status.containsKey(name)) return;
        parents.put(name, parent);
        Address address = database.lookup(name);
        String error = address.error;
        if (error.isEmpty() && !scheduledIps.add(address.ip)) error = "DUPLICATE_IP";
        if (!error.isEmpty()) {
            status.put(name, error);
            unresolved++;
            return;
        }
        status.put(name, "QUEUED");
        batch.add(new DeviceTask(address.logNumber, "DTAC Ring", name, address.ip, command,
                validation.cmdSetCandidates, validation.firstCommands, validation.lastCommands,
                output.resolve("Total_Log")));
        System.out.printf("[RING] %s -> %s [%d] from %s row %d%n",
                parent, name, address.logNumber, address.source, address.row);
    }

    void failed(DeviceTask task, String reason) {
        status.put(task.deviceName, reason);
    }

    List<DeviceTask> completed(DeviceTask task, File log) {
        Set<String> peers = new LinkedHashSet<>();
        try (BufferedReader reader = Files.newBufferedReader(log.toPath(), StandardCharsets.UTF_8)) {
            for (String raw : Check_Link_Optical.dtacNeighbors(reader, log.getName())) {
                String name = DtacDatabase.device(raw);
                if (!name.isEmpty() && !name.equals(task.deviceName)) peers.add(name);
            }
        } catch (IOException | RuntimeException e) {
            System.out.println("[RING] Cannot read LLDP for " + task.deviceName + " " + e.getMessage());
            failed(task, "LLDP_READ_ERROR");
            return Collections.emptyList();
        }
        logs.put(task.deviceName, log);
        links.put(task.deviceName, peers);
        status.put(task.deviceName, peers.isEmpty() ? "NO_RING_NEIGHBOR" : "COLLECTED");
        List<DeviceTask> next = new ArrayList<>();
        for (String name : peers) schedule(next, name, task.deviceName, task.cmdSet);
        return next;
    }

    boolean needsReview() {
        return unresolved > 0 || logs.size() != status.size() || status.containsValue("NO_RING_NEIGHBOR");
    }

    String finish(boolean stopped) throws Exception {
        List<String> members = new ArrayList<>();
        List<String> edges = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        members.add("Device Name,IP,Found From,IP Source,Source Row,Log Number,Status,Log File");
        edges.add("Device Name,Neighbor,Reciprocal");
        missing.add("Device Name,Neighbor,Reason");
        for (String name : status.keySet()) {
            Address a = database.lookup(name);
            String result = status.get(name);
            members.add(String.join(",", name, a.ip, parents.get(name), a.source,
                    a.row == 0 ? "" : String.valueOf(a.row), scheduledNumber(a, result), result,
                    logs.containsKey(name) ? logs.get(name).getName() : ""));
            if ("SEED".equals(parents.get(name)) && (!a.error.isEmpty() || "DUPLICATE_IP".equals(result))) {
                missing.add("SEED," + name + "," + result);
            }
            for (String peer : links.getOrDefault(name, Collections.emptySet())) {
                edges.add(name + "," + peer + "," + (links.containsKey(peer)
                        && links.get(peer).contains(name) ? "Y" : "N"));
                if (!database.lookup(peer).error.isEmpty() || "DUPLICATE_IP".equals(status.get(peer))) {
                    missing.add(name + "," + peer + "," + status.get(peer));
                }
            }
        }
        Files.write(output.resolve("Ring_Members.csv"), members, StandardCharsets.UTF_8);
        Files.write(output.resolve("Ring_Links.csv"), edges, StandardCharsets.UTF_8);
        Files.write(output.resolve("Unknown_Neighbor.csv"), missing, StandardCharsets.UTF_8);
        String summary = (stopped ? "Stopped" : "LLDP discovery finished")
                + " | Collected " + logs.size() + " | Unresolved " + unresolved
                + " | Other failures " + (status.size() - logs.size() - unresolved) + "\n" + output;
        Files.write(output.resolve("Summary.txt"), Collections.singletonList(summary), StandardCharsets.UTF_8);
        if (!logs.isEmpty()) {
            Link_Optical.processFiles(logs.values().toArray(new File[0]), output.resolve("LLDP_Neighbor").toFile(), false);
        }
        return summary;
    }

    private static String scheduledNumber(Address address, String result) {
        return address.error.isEmpty() && !"DUPLICATE_IP".equals(result) ? String.valueOf(address.logNumber) : "";
    }
}
