package com.java.botgetlog.dtac;

import com.java.botgetlog.dtac.BotGetLog_DTAC.DeviceTask;
import com.java.botgetlog.dtac.DtacLogStore.Capture;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Keep stable queue keys during collection, then commit each unambiguous live identity once. */
final class DtacRenames {
    private final DtacDatabase database;
    private final DtacInventory inventory;
    private final Map<String, DeviceTask> observed = new LinkedHashMap<>();
    private final Map<String, String> owners = new HashMap<>();
    private final Set<String> pending = new HashSet<>();
    private final Map<String, String> names = new LinkedHashMap<>();
    private final Map<String, String> cachedPeers = new HashMap<>();
    private int updated, review;

    DtacRenames(Path file, DtacDatabase database) throws IOException {
        this.database = database;
        inventory = new DtacInventory(file, database);
    }

    void record(DeviceTask task, boolean collected) {
        if (task.observedName.isEmpty() && task.renameIssue.isEmpty()) return;
        observed.put(task.deviceName, task);
        if (!collected || !task.renameIssue.isEmpty()) return;
        pending.add(task.deviceName);
        String previous = owners.putIfAbsent(task.observedName, task.deviceName);
        if (previous != null && !previous.equals(task.deviceName)) {
            observed.get(previous).renameIssue = "MULTIPLE_LIVE_IPS";
            task.renameIssue = "MULTIPLE_LIVE_IPS";
        }
    }

    // A reused neighbor table can still contain yesterday's spelling after both inputs changed.
    // A prior correction still needs a unique current IP and an unused old name.
    void loadAliases(Path run) throws IOException {
        try (DirectoryStream<Path> runs = Files.newDirectoryStream(run.getParent())) {
            for (Path previous : runs) {
                String stamp = previous.getFileName().toString();
                if (!stamp.matches("\\d{8}_\\d{6}_\\d{3}") || stamp.compareTo(run.getFileName().toString()) >= 0) continue;
                Path history = previous.resolve("Name_Updates.csv");
                if (!Files.isDirectory(previous, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(history, LinkOption.NOFOLLOW_LINKS)) continue;
                for (String line : Files.readAllLines(history, StandardCharsets.UTF_8)) {
                    String[] fields = line.split(",", -1);
                    if (fields.length != 6 || !"UPDATED".equals(fields[5])) continue;
                    String current = DtacDatabase.device(fields[4]);
                    if (current.isEmpty() || fields[0].isEmpty() || !database.lookup(current).ip.equals(fields[0])
                            || database.needsUpdate(fields[0], current) || !database.renameConflict(fields[0], current).isEmpty()) continue;
                    for (String old : new String[]{fields[1], fields[3]}) {
                        if (!DtacDatabase.device(old).isEmpty() && "NO_IP".equals(database.lookup(old).error)) {
                            cachedPeers.merge(old, current, (a, b) -> a.equals(b) ? a : "");
                        }
                    }
                }
            }
        }
    }

    String key(String raw, boolean reused) {
        String peer = database.peerName(raw);
        String owner = owners.get(peer);
        if (owner != null && observed.get(owner).renameIssue.isEmpty()) return owner;
        String cached = reused ? cachedPeers.get(peer) : null;
        return cached == null || cached.isEmpty() ? peer : cached;
    }

    String display(String key) { return names.getOrDefault(key, key); }

    boolean needsReview() { return review != 0; }

    String summary() {
        return observed.isEmpty() ? "" : " | Names updated " + updated + " | Review " + review + " (Name_Updates.csv)";
    }

    void finish(Path output, boolean stopped, DtacLogStore store, Map<String, Capture> logs,
                Map<String, String> status) throws IOException {
        if (observed.isEmpty()) return;
        Map<String, String> edits = new LinkedHashMap<>();
        for (DeviceTask task : observed.values()) {
            String key = task.deviceName;
            Capture capture = logs.get(key);
            if (task.renameIssue.isEmpty() && (stopped || capture == null)) task.renameIssue = "NOT_COMPLETED";
            if (capture != null && pending.contains(key)) {
                if (task.renameIssue.isEmpty()) {
                    try {
                        logs.put(key, store.publishRenamed(capture));
                        names.put(key, capture.name);
                    } catch (IOException e) {
                        task.renameIssue = "LOG_RENAME_FAILED";
                        System.out.println("[RING] Cannot publish " + key + " " + e.getMessage());
                    }
                }
                if (!task.renameIssue.isEmpty()) {
                    logs.remove(key);
                    status.put(key, "NAME_REVIEW");
                }
            }
            if (task.renameIssue.isEmpty()) edits.put(task.ip, task.observedName);
        }
        writeHistory(output, "PENDING");
        try {
            inventory.save(edits, output);
            updated = edits.size();
        } catch (IOException | RuntimeException ex) {
            System.out.println("[RING] Check input files and backups. " + ex.getMessage());
            for (DeviceTask task : observed.values()) {
                if (edits.containsKey(task.ip)) task.renameIssue = "INPUT_SAVE_FAILED";
            }
        }
        review = observed.size() - updated;
        writeHistory(output, "UPDATED");
    }

    private void writeHistory(Path output, String success) throws IOException {
        List<String> rows = new ArrayList<>();
        rows.add("IP,Excel Name,CSV Name,Planned Name,Prompt Name,Result");
        for (DeviceTask task : observed.values()) {
            rows.add(String.join(",", task.ip, Objects.toString(database.excelName(task.ip), ""),
                    Objects.toString(database.csvName(task.ip), ""), task.deviceName, task.observedName,
                    task.renameIssue.isEmpty() ? success : task.renameIssue));
        }
        Path history = output.resolve("Name_Updates.csv");
        Path staged = Files.createTempFile(output, ".names-", ".tmp");
        try {
            Files.write(staged, rows, StandardCharsets.UTF_8);
            Files.move(staged, history, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }
}
