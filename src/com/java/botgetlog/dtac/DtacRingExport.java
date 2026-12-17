package com.java.botgetlog.dtac;

import com.java.shared.AppMetadata;
import com.java.tools.linkoptical.Link_Optical;

import javax.swing.JOptionPane;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

/** Regenerate an optical report without starting the collector or opening the workbook. */
public final class DtacRingExport {
    private DtacRingExport() { }

    public static void main(String[] args) {
        if (Arrays.asList(args).contains("--version")) {
            System.out.println("DTAC Link Optical " + AppMetadata.getCurrentVersion());
            return;
        }
        Dialog.setLAF();
        Dialog dialog = new Dialog();
        File root = new File(AppMetadata.getOutputDirectory(), "DTAC_Ring");
        String[] runs = root.list((folder, name) ->
                new File(new File(folder, name), "Ring_Members.csv").isFile());
        if (runs == null || runs.length == 0) {
            dialog.showInfo("No LLDP Auto reports in " + root);
            return;
        }
        Arrays.sort(runs, Collections.reverseOrder());
        Object selected = JOptionPane.showInputDialog(null, "Select a saved LLDP Auto run",
                "DTAC Link Optical v" + AppMetadata.getCurrentVersion(),
                JOptionPane.QUESTION_MESSAGE, null, runs, runs[0]);
        if (selected == null) return;
        try {
            Path output = export(root.toPath().resolve(selected.toString()));
            dialog.showInfo("Link Optical export saved in\n" + output);
        } catch (Exception ex) {
            dialog.showError("Link Optical export failed. " + ex.getMessage());
            System.exit(1);
        }
    }

    static Path export(Path run) throws Exception {
        List<File> logs = new ArrayList<>();
        // Ring_Members fields are restricted to validated names, IPv4 addresses and fixed labels.
        for (String line : Files.readAllLines(run.resolve("Ring_Members.csv"), StandardCharsets.UTF_8)) {
            String[] fields = line.split(",", -1);
            if ((fields.length != 8 && fields.length != 10) || !("COLLECTED".equals(fields[6]) || "NO_RING_NEIGHBOR".equals(fields[6]))) continue;
            String file = fields[7];
            if (!file.matches("\\[\\d+\\][0-9.]+_[A-Za-z0-9_.-]+_(?:HW|ZTE)-LLDP-Link_OPTIC_\\d{4}-\\d{2}-\\d{2}(?:_run\\d+)?\\.txt")) {
                throw new IOException("Invalid log name in Ring_Members.csv");
            }
            // 1.2.46 kept logs in the run. New reports pin the shared file by hash.
            Path directory = fields.length == 8 ? run.resolve("Total_Log") : run.getParent().resolveSibling("Total_Log");
            File log = directory.resolve(file).toFile();
            if (!log.isFile()) throw new IOException("Missing log " + file);
            if (fields.length == 10 && !DtacLogStore.digest(Files.readAllBytes(log.toPath())).equals(fields[9])) {
                throw new IOException("Log changed since this run " + file);
            }
            logs.add(log);
        }
        if (logs.isEmpty()) throw new IOException("No collected logs in this run.");
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"));
        Path output = Files.createDirectory(run.resolve("LLDP_Neighbor_" + stamp));
        Link_Optical.processFiles(logs.toArray(new File[0]), output.toFile(), false, names(run));
        return output;
    }

    // Use this run's decisions for manual re-export even after a later inventory change.
    private static Map<String, String> names(Path run) throws IOException {
        Map<String, String> names = new HashMap<>();
        Path history = run.resolve("Name_Aliases.csv");
        if (!Files.isRegularFile(history)) return names;
        for (String line : Files.readAllLines(history, StandardCharsets.UTF_8)) {
            String[] fields = line.split(",", -1);
            if (fields.length != 2) continue;
            String previous = DtacDatabase.device(fields[0]);
            String name = DtacDatabase.device(fields[1]);
            if (!previous.isEmpty() && !name.isEmpty() && !previous.equals(name)) names.put(previous, name);
        }
        return names;
    }
}
