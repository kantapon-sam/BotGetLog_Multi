package com.java.botgetlog.dtac;

import com.java.botgetlog.dtac.BotGetLog_DTAC.DeviceTask;
import com.java.botgetlog.dtac.BotGetLog_DTAC.TaskValidationInfo;
import com.java.botgetlog.dtac.DtacDatabase.Address;
import com.java.botgetlog.dtac.DtacLogStore.Capture;
import com.java.tools.linkoptical.Link_Optical;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Only the coordinator expands the queue, after each batch and its network retries. */
final class DtacRing {
    private static final String HW = "HW-LLDP-Link_OPTIC";
    private static final String ZTE = "ZTE-LLDP-Link_OPTIC";
    final int threads;
    DtacRingLogin login;
    private final Map<String, String> seeds = new LinkedHashMap<>();
    private final DtacDatabase database;
    private final DtacRenames renames;
    private final TaskValidationInfo validation;
    private final Map<String, String> status = new LinkedHashMap<>();
    private final Map<String, String> parents = new LinkedHashMap<>();
    private final Set<String> scheduledIps = new HashSet<>();
    private final Map<String, Set<String>> links = new LinkedHashMap<>();
    private final Map<String, Capture> logs = new LinkedHashMap<>();
    private final DtacLogStore store;
    private final List<DeviceTask> merged = new ArrayList<>();
    private List<DeviceTask> initial;
    private int reused;
    private Path output;
    private int unresolved;

    DtacRing(Path file, Workbook workbook) throws IOException {
        this(file, workbook, LocalDate.now());
    }

    DtacRing(Path file, Workbook workbook, LocalDate date) throws IOException {
        Sheet sheet = workbook.getSheet(DtacDatabase.EXCEL);
        if (sheet == null) throw new IOException("Missing deviceList_DTAC");
        database = new DtacDatabase(sheet, file);
        renames = new DtacRenames(file, database);
        for (Row row : sheet) {
            if (row.getRowNum() == 0 || !BotGetLog_DTAC.shouldRunDeviceRow(row)) continue;
            String name = database.seedName(row);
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
        store = new DtacLogStore(workbook, date, database);
        threads = BotGetLog_DTAC.readThreadCount(workbook);
    }

    List<DeviceTask> begin(Path root) throws IOException {
        if (initial != null) return initial;
        Files.createDirectories(root);
        BotGetLog_DTAC.ringProgress = "Checking today's LLDP logs";
        store.index(root);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"));
        output = Files.createDirectory(root.resolve(stamp));
        renames.loadAliases(output);
        Files.createDirectory(output.resolve("Total_Log"));
        System.out.println("[RING] Output " + output);
        List<DeviceTask> batch = new ArrayList<>();
        for (Map.Entry<String, String> entry : seeds.entrySet()) {
            schedule(batch, entry.getKey(), "SEED", entry.getValue());
        }
        initial = missing(batch);
        return initial;
    }

    int reusedCount() { return reused; }

    // Resolve a complete layer before expanding it. A cached peer can lead to further
    // cached peers without consuming a worker slot or initiating an SSH session.
    private List<DeviceTask> missing(List<DeviceTask> batch) throws IOException {
        while (!batch.isEmpty()) {
            List<DeviceTask> pending = new ArrayList<>();
            int checked = 0;
            for (DeviceTask task : batch) {
                if (BotGetLog_DTAC.isStopRequested()) return Collections.emptyList();
                if (checked++ % 50 == 0) {
                    BotGetLog_DTAC.ringProgress = "Checking logs " + checked + " / " + batch.size()
                            + "   |   Reused " + reused;
                }
                Capture existing = store.existing(task);
                if (existing == null) pending.add(task);
                else {
                    reused++;
                    completed(task, existing);
                }
            }
            System.out.printf("[RING] Checked %d | Reused %d | Need collection %d%n",
                    batch.size(), batch.size() - pending.size(), pending.size());
            if (!pending.isEmpty()) return pending;
            batch = expandMergedLinks();
        }
        return Collections.emptyList();
    }

    List<DeviceTask> nextBatch() throws IOException {
        return missing(expandMergedLinks());
    }

    private List<DeviceTask> expandMergedLinks() throws IOException {
        if (merged.isEmpty()) return Collections.emptyList();
        BotGetLog_DTAC.ringProgress = "Merging LLDP links from " + logs.size() + " logs";
        resolveLinks();
        // Keep the cumulative link table available between rounds. The five full
        // optical reports only need to parse the entire data set once, at the end.
        writeLinks();
        List<DeviceTask> next = new ArrayList<>();
        for (DeviceTask task : merged) {
            for (String name : links.get(task.deviceName)) schedule(next, name, task.deviceName, task.cmdSet);
        }
        merged.clear();
        return next;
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
                output.resolve("Total_Log"), store));
    }

    void failed(DeviceTask task, String reason) {
        renames.record(task, false);
        status.put(task.deviceName, task.renameIssue.isEmpty() ? reason : "NAME_REVIEW");
    }

    void completed(DeviceTask task, Capture capture) {
        renames.record(task, true);
        logs.put(task.deviceName, capture);
        links.put(task.deviceName, capture.peers);
        status.put(task.deviceName, capture.peers.isEmpty() ? "NO_RING_NEIGHBOR" : "COLLECTED");
        merged.add(task);
    }

    private void resolveLinks() {
        links.keySet().retainAll(logs.keySet());
        for (Map.Entry<String, Capture> entry : logs.entrySet()) {
            String source = entry.getKey();
            Set<String> peers = new LinkedHashSet<>();
            for (String raw : entry.getValue().peers) {
                String key = renames.key(raw, entry.getValue().reused);
                if (!key.equals(source)) peers.add(key);
                if (!key.equals(raw) && "NO_IP".equals(status.get(raw))) {
                    status.remove(raw);
                    parents.remove(raw);
                    unresolved--;
                }
            }
            links.put(source, peers);
            status.put(source, peers.isEmpty() ? "NO_RING_NEIGHBOR" : "COLLECTED");
        }
    }

    private void writeLinks() throws IOException {
        List<String> edges = new ArrayList<>();
        edges.add("Device Name,Neighbor,Reciprocal");
        for (Map.Entry<String, Set<String>> entry : links.entrySet()) {
            for (String peer : entry.getValue()) {
                boolean reciprocal = links.getOrDefault(peer, Collections.emptySet()).contains(entry.getKey());
                edges.add(renames.display(entry.getKey()) + "," + renames.display(peer) + "," + (reciprocal ? "Y" : "N"));
            }
        }
        Files.write(output.resolve("Ring_Links.csv"), edges, StandardCharsets.UTF_8);
    }

    boolean needsReview() {
        return renames.needsReview() || unresolved > 0 || logs.size() != status.size() || status.containsValue("NO_RING_NEIGHBOR");
    }

    String finish(boolean stopped) throws Exception {
        renames.finish(output, stopped, store, logs, status);
        resolveLinks();
        Map<String, String> aliases = new LinkedHashMap<>();
        for (Capture capture : logs.values()) {
            for (String raw : capture.peers) {
                String name = renames.display(renames.key(raw, capture.reused));
                if (!raw.equals(name)) aliases.put(raw, name);
            }
        }
        if (!aliases.isEmpty()) {
            List<String> rows = new ArrayList<>();
            rows.add("Reported Name,Current Name");
            aliases.forEach((old, current) -> rows.add(old + "," + current));
            Files.write(output.resolve("Name_Aliases.csv"), rows, StandardCharsets.UTF_8);
        }
        List<String> members = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        members.add("Device Name,IP,Found From,IP Source,Source Row,Log Number,Status,Log File,Log Source,SHA256 Base64URL");
        missing.add("Device Name,Neighbor,Reason");
        for (String name : status.keySet()) {
            Address a = database.lookup(name);
            String result = status.get(name);
            Capture capture = logs.get(name);
            members.add(String.join(",", renames.display(name), a.ip, renames.display(parents.get(name)), a.source,
                    a.row == 0 ? "" : String.valueOf(a.row), capture == null ? scheduledNumber(a, result) : capture.row, result,
                    capture == null ? "" : capture.file.getName(),
                    capture == null ? "" : capture.reused ? "REUSED" : "NEW",
                    capture == null ? "" : capture.digest));
            if ("SEED".equals(parents.get(name)) && (!a.error.isEmpty() || "DUPLICATE_IP".equals(result))) {
                missing.add("SEED," + name + "," + result);
            }
            for (String peer : links.getOrDefault(name, Collections.emptySet())) {
                if (!database.lookup(peer).error.isEmpty() || "DUPLICATE_IP".equals(status.get(peer))) {
                    missing.add(renames.display(name) + "," + peer + "," + status.get(peer));
                }
            }
        }
        Files.write(output.resolve("Ring_Members.csv"), members, StandardCharsets.UTF_8);
        writeLinks();
        Files.write(output.resolve("Unknown_Neighbor.csv"), missing, StandardCharsets.UTF_8);
        String summary = (login != null && login.rejected() ? "DTAC login rejected. Check credentials before restarting."
                : stopped ? "Stopped" : "LLDP discovery finished")
                + " | Collected " + logs.size() + " | Reused " + reused + " | New " + (logs.size() - reused)
                + " | Unresolved " + unresolved
                + " | Other failures " + (status.size() - logs.size() - unresolved) + renames.summary() + "\n" + output;
        Files.write(output.resolve("Summary.txt"), Collections.singletonList(summary), StandardCharsets.UTF_8);
        if (!logs.isEmpty()) {
            File[] files = logs.values().stream().map(c -> c.file).toArray(File[]::new);
            Link_Optical.processFiles(files, output.resolve("LLDP_Neighbor").toFile(), false, aliases);
        }
        return summary;
    }

    private static String scheduledNumber(Address address, String result) {
        return address.error.isEmpty() && !"DUPLICATE_IP".equals(result) ? String.valueOf(address.logNumber) : "";
    }
}
