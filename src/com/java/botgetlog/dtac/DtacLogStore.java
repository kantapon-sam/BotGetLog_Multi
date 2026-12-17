package com.java.botgetlog.dtac;

import com.java.botgetlog.dtac.BotGetLog_DTAC.DeviceTask;
import com.java.tools.linkoptical.Check_Link_Optical;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Index by device identity once. Row numbers can change between workbook versions. */
final class DtacLogStore {
    private static final Pattern FILE = Pattern.compile(
            "^\\[(\\d+)\\]([0-9.]+)_([A-Za-z0-9_.-]+)_(HW|ZTE)-LLDP-Link_OPTIC_(\\d{4}-\\d{2}-\\d{2})(?:_run\\d+)?\\.txt$");
    private static final Pattern ANSI = Pattern.compile("\\x1b\\[[;\\d]*[ -/]*[@-~]");
    private static final Pattern ECHO = Pattern.compile(
            "^(?:(?:HRP_[MS])?<([^>]+)>|\\[[~*]?([^]]+)\\]|([A-Za-z0-9._:;-]+)[>#])\\s*(.*)$");
    private static final Pattern FAILED = Pattern.compile(
            "(?im)^\\s*(?:\\[(?:ERROR|TIMEOUT|BOT-COLLECTION-INCOMPLETE)\\]|\\[WARN\\] (?:no output|prompt wait exceeded)|CONNECT_FAIL\\b)");
    private static final class Candidate {
        final File file;
        final LocalDate day;
        final long modified;

        Candidate(File file, LocalDate day) {
            this.file = file;
            this.day = day;
            this.modified = file.lastModified();
        }
    }

    private final Map<String, List<Candidate>> index = new HashMap<>();
    private final Map<String, List<String>> commands = new HashMap<>();
    private final LocalDate date;
    private final DtacDatabase database;
    private Path shared;

    static final class Capture {
        final File file;
        final Set<String> peers;
        final String digest;
        final String row;
        final boolean reused;
        final String name;

        Capture(File file, Set<String> peers, String digest, String row, boolean reused, String name) {
            this.file = file;
            this.peers = peers;
            this.digest = digest;
            this.row = row;
            this.reused = reused;
            this.name = name;
        }
    }

    DtacLogStore(Workbook workbook, LocalDate date, DtacDatabase database) throws IOException {
        this.date = date;
        this.database = database;
        Sheet sheet = workbook.getSheet("cmdSet");
        if (sheet == null || sheet.getRow(0) == null) throw new IOException("Missing cmdSet sheet");
        for (int c = 0; c < sheet.getRow(0).getLastCellNum(); c++) {
            String header = DtacDatabase.value(sheet.getRow(0), c);
            if (!header.matches("(?i)(HW|ZTE)-LLDP-Link_OPTIC")) continue;
            List<String> sequence = new ArrayList<>();
            for (Row row : sheet) {
                if (row.getRowNum() == 0) continue;
                String command = DtacDatabase.value(row, c).toLowerCase(Locale.ROOT);
                if (!command.isEmpty()) sequence.add(command);
            }
            if (sequence.size() >= 2 && sequence.stream().anyMatch(s -> s.contains("lldp neighbor"))) {
                commands.put(header.substring(0, header.indexOf('-')).toUpperCase(Locale.ROOT), sequence);
            }
        }
        if (commands.isEmpty()) throw new IOException("Missing DTAC LLDP commands in cmdSet");
    }

    void index(Path runs) throws IOException {
        shared = Files.createDirectories(runs.resolveSibling("Total_Log"));
        scan(shared);
        // Read valid captures from interrupted 1.2.46 jobs, including sessions crossing midnight.
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(runs)) {
            for (Path run : stream) {
                if (run.getFileName().toString().matches("\\d{8}_\\d{6}_\\d{3}")
                        && Files.isDirectory(run, LinkOption.NOFOLLOW_LINKS)) scan(run.resolve("Total_Log"));
            }
        }
        // Importing or copying an old capture can make its modification time newer than today's log.
        Comparator<Candidate> newest = Comparator.comparing((Candidate c) -> c.day)
                .thenComparingLong(c -> c.modified).reversed().thenComparing(c -> c.file.getName());
        for (List<Candidate> files : index.values()) files.sort(newest);
        System.out.printf("[RING] %s  %d local identities in %s and previous runs%n", date, index.size(), shared);
    }

    private LocalDate reusableDay(Matcher match) {
        try {
            LocalDate day = LocalDate.parse(match.group(5));
            return day.isAfter(date) ? null : day;
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    private void scan(Path dir) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.txt")) {
            for (Path path : stream) {
                Matcher m = FILE.matcher(path.getFileName().toString());
                if (!m.matches()) continue;
                LocalDate day = reusableDay(m);
                if (day == null) continue;
                String name = database.logDeviceName(DtacDatabase.device(m.group(3)), m.group(2));
                if (!name.isEmpty() && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    index.computeIfAbsent(name + "|" + m.group(2), k -> new ArrayList<>())
                            .add(new Candidate(path.toFile(), day));
                }
            }
        }
    }

    Capture existing(DeviceTask task) throws IOException {
        List<Candidate> candidates = index.get(task.deviceName + "|" + task.ip);
        if (candidates == null) return null;
        for (Candidate candidate : candidates) {
            Capture capture = inspect(task, candidate.file, true);
            if (capture != null) return capture;
        }
        return null;
    }

    // Fresh writes stay in the run's private directory until complete. Failed retries can
    // never archive an unrelated device or day in the shared Total_Log.
    Capture inspect(DeviceTask task, File file, boolean reused) throws IOException {
        if (!reused) {
            task.observedName = "";
            task.renameIssue = "";
        }
        Matcher m = FILE.matcher(file.getName());
        if (!m.matches() || !task.ip.equals(m.group(2))
                || (reused && reusableDay(m) == null) || SSH_Multi.isActiveLogSession(file)) return null;
        String recorded = DtacDatabase.device(m.group(3));
        String filename = file.getName();
        if (!task.deviceName.equals(recorded)) {
            // Recover a pre-rename capture only for the old Excel name at this IP.
            // The command prompts must already contain the current database name.
            if (!reused || !task.deviceName.equals(database.logDeviceName(recorded, task.ip))) return null;
            filename = filename.substring(0, m.start(3)) + task.deviceName + filename.substring(m.end(3));
        }
        String vendor = m.group(4);
        List<String> sequence = commands.get(vendor);
        if (sequence == null) return null;
        long size = file.length(), modified = file.lastModified();
        if (size <= 0) return null;
        byte[] bytes = Files.readAllBytes(file.toPath());
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.indexOf('\033') >= 0) text = ANSI.matcher(text).replaceAll("");
        DtacIdentity identity = new DtacIdentity(task.ip);
        if (!complete(text, sequence, identity, vendor)) return null;
        boolean different = !task.deviceName.equals(identity.name);
        if (reused && (different || identity.mixed || identity.conflict)) return null;
        if (!reused && (different || identity.mixed || identity.conflict || database.needsUpdate(task.ip, identity.name))) {
            task.observedName = identity.name;
            task.renameIssue = identity.problem();
            if (task.renameIssue.isEmpty()) task.renameIssue = database.renameConflict(task.ip, identity.name);
            if (identity.mixed || identity.conflict || (different && !task.renameIssue.isEmpty())) return null;
        }
        Set<String> peers = new LinkedHashSet<>();
        try (BufferedReader reader = new BufferedReader(new StringReader(text))) {
            for (String raw : Check_Link_Optical.dtacNeighbors(reader, filename)) {
                String name = DtacDatabase.device(raw);
                if (!name.isEmpty() && !name.equals(task.deviceName) && !name.equals(identity.name)) peers.add(name);
            }
        }
        if (bytes.length != size || file.length() != size || file.lastModified() != modified) return null;
        Capture capture = new Capture(file, peers, digest(bytes), m.group(1), reused, identity.name);
        // The coordinator checks for two IPs claiming the same new name before publishing either.
        if (different || (!task.observedName.isEmpty() && task.renameIssue.isEmpty())) return capture;
        return publish(capture, filename, bytes);
    }

    Capture publishRenamed(Capture capture) throws IOException {
        String old = capture.file.getName();
        Matcher m = FILE.matcher(old);
        if (!m.matches() || capture.reused || SSH_Multi.isActiveLogSession(capture.file)) {
            throw new IOException("Invalid pending rename");
        }
        byte[] bytes = Files.readAllBytes(capture.file.toPath());
        if (!capture.digest.equals(digest(bytes))) throw new IOException("Log changed before rename");
        return publish(capture, old.substring(0, m.start(3)) + capture.name + old.substring(m.end(3)), bytes);
    }

    private Capture publish(Capture capture, String filename, byte[] bytes) throws IOException {
        File file = capture.file;
        Path path = file.toPath();
        if (!shared.equals(path.getParent()) || !filename.equals(file.getName())) {
            Path dest = shared.resolve(filename);
            if (Files.exists(dest)) {
                String base = filename.replaceFirst("(?:_run\\d+)?\\.txt$", "");
                dest = shared.resolve(base + "_run" + System.currentTimeMillis() + ".txt");
            }
            if (capture.reused) {
                // Keep the old run and its manual re-export intact.
                Files.write(dest, bytes, StandardOpenOption.CREATE_NEW);
            } else {
                Files.move(path, dest);
            }
            file = dest.toFile();
        }
        return new Capture(file, capture.peers, capture.digest, capture.row, capture.reused, capture.name);
    }

    private static boolean complete(String text, List<String> commands, DtacIdentity identity, String vendor) throws IOException {
        if (FAILED.matcher(text).find() || BotGetLog_DTAC.containsConnectFailureText(text)) return false;
        int step = 0;
        boolean identified = false;
        boolean closingEcho = false;
        List<String> closingLines = new ArrayList<>(6);
        try (BufferedReader reader = new BufferedReader(new StringReader(text))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (step == commands.size()) {
                    if (!closingEcho && closingLines.size() < 6) closingLines.add(line);
                    continue;
                }
                String expected = commands.get(step);
                identity.line(line, step == 0);
                if (!line.regionMatches(true, Math.max(0, line.length() - expected.length()), expected, 0, expected.length())) continue;
                Matcher echo = ECHO.matcher(line);
                if (echo.matches() && expected.equalsIgnoreCase(echo.group(4))) {
                    boolean zte = echo.group(3) != null;
                    if (zte != "ZTE".equals(vendor)) return false;
                    String prompt = zte ? echo.group(3) : echo.group(1) != null ? echo.group(1) : echo.group(2);
                    identity.prompt(prompt, !zte || line.charAt(prompt.length()) == '#');
                    identified = true;
                    closingEcho = true;
                } else if (expected.equalsIgnoreCase(line)) {
                    closingEcho = false;
                    if (step == commands.size() - 1) closingLines.add(line);
                } else continue;
                identity.command(expected);
                step++;
            }
        }
        return identified && step == commands.size() && (closingEcho
                || BotGetLog_DTAC.matchesCommandCompletionFallback(closingLines, 0, commands.get(step - 1)));
    }

    static String digest(byte[] data) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
