package com.java.tools.linkoptical;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

/** Offline exports only. Inputs are synthetic Huawei command transcripts. */
public final class HuaweiLldpPairsRegression {
    private static final String A = "CPE-AAA0001", B = "DN1-BBB0002", C = "CPE-CCC0003";
    private static final String X = "GigabitEthernet0/2/12", Y = "GigabitEthernet0/1/0";
    private static final String RADIO = "external-radio", Z = "Gig0/32";

    private static String peer(int index, String node, String port) {
        return "Neighbor index :" + index + "\nPort ID type :interfaceName\nPort ID :" + port
                + "\nSystem name :" + node + "\n";
    }

    private static File log(Path dir, int ip, String name, String port, String state, int count,
                            String peers) throws Exception {
        String prompt = "<" + name + ">";
        String data = prompt + "screen-length 0 temporary\n" + prompt + "display lldp neighbor\n"
                + port + " has " + count + " neighbor(s):\n" + peers
                + prompt + "display version\n" + prompt + "display interface\n"
                + port + " current state : " + state + " (ifindex: 8)\nDescription: preserved, note\n"
                + "Port BW: 1G, Current BW: 1G\nCRC: 0 packets\n";
        return Files.write(dir.resolve("[1]192.0.2." + ip + "_" + name + "_HW-LLDP-Link_OPTIC_test.txt"),
                data.getBytes(StandardCharsets.UTF_8)).toFile();
    }

    private static List<String> export(Path dir, boolean dtac, File... files) throws Exception {
        File output = Files.createTempDirectory(dir, "csv").toFile();
        Link_Optical.ProcessResult data = dtac
                ? Link_Optical.processFiles(files, output, false, Collections.emptyMap())
                : Link_Optical.processFiles(files, output, false);
        List<String> rows = Files.readAllLines(data.getFullLldpFile().toPath());
        if (data.getOutputFiles().size() != 5 || rows.size() < files.length + 1
                || dtac && rows.size() != files.length + 1) throw new AssertionError(rows);
        if (!dtac && rows.stream().anyMatch(line -> line.startsWith(A + ",") && line.contains("," + B + "," + Y + ","))) {
            if (Files.readAllLines(data.getNeighborFile().toPath()).stream()
                    .noneMatch(line -> line.startsWith(A + ",") && line.contains("," + B + "," + Y + ",")))
                throw new AssertionError("Missing filtered link");
        }
        return rows;
    }

    private static void check(List<String> rows, String device, String name, String port) {
        for (String line : rows) {
            if (!line.startsWith(device + ",")) continue;
            String[] row = Link_Optical.splitCsvLineSimple(line);
            if (row.length == 22 && row[4].equals("preserved, note")
                    && row[5].equals(name) && row[6].equals(port)) return;
        }
        throw new AssertionError(device + " expected " + name + " " + port + " in " + rows);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("lldp-pair-test-");
        String radio = peer(8, RADIO, Z);
        File a = log(dir, 1, A, X, "UP", 2, peer(2, B, Y) + radio);
        File b = log(dir, 2, B, Y, "UP", 2, peer(1, A, X) + radio);
        List<String> both = export(dir, false, b, a);
        if (both.size() != 5) throw new AssertionError(both);
        check(both, A, B, Y);
        check(both, B, A, X);
        check(both, A, RADIO, Z);
        check(both, B, RADIO, Z);
        check(export(dir, true, a, b), A, B, Y);
        java.util.Map<String, String> names = new java.util.HashMap<>();
        names.put(A, "CPE-MappedA");
        names.put(B, "DN-MappedB");
        Link_Optical.ProcessResult dtac = Link_Optical.processFiles(new File[]{a,b},
                Files.createTempDirectory(dir, "dtac").toFile(), false, names);
        List<String> mapped = Files.readAllLines(dtac.getFullLldpFile().toPath());
        check(mapped, "CPE-MappedA", "DN-MappedB", Y);
        check(mapped, "DN-MappedB", "CPE-MappedA", X);
        check(export(dir, true, a), A, RADIO, Z);
        List<String> oneWay = export(dir, false, a);
        check(oneWay, A, RADIO, Z);
        check(oneWay, A, B, Y);
        File alias = log(dir, 4, B, Y, "UP", 1, peer(1, A, X));
        check(export(dir, true, a, b, alias), A, RADIO, Z);
        b = log(dir, 2, B, Y, "UP", 2, radio + peer(9, A, X));
        check(export(dir, false, a, b), A, B, Y);
        b = log(dir, 2, B, Y, "UP", 1, peer(1, A, X));
        List<String> single = export(dir, false, b);
        List<String> mixed = export(dir, false, a, b);
        check(mixed, A, B, Y);
        check(mixed, B, A, X);
        if (!mixed.contains(single.get(1))) throw new AssertionError("Single-neighbor row changed");
        File control = log(dir, 5, "CPE-DDD0004", X, "UP", 1, peer(1, RADIO, Z));
        List<String> untouched = export(dir, false, control);
        if (!export(dir, false, a, control, b).contains(untouched.get(1)))
            throw new AssertionError("Unrelated single-neighbor row changed");
        b = log(dir, 2, B, Y, "DOWN", 1, peer(1, A, X));
        check(export(dir, true, a, b), A, RADIO, Z);
        b = log(dir, 2, B, Y, "UP", 1, peer(1, A, Y));
        check(export(dir, true, a, b), A, RADIO, Z);
        b = log(dir, 2, B, Y, "UP", 2, peer(1, A, X) + "Neighbor index :2\nSystem name :other\n");
        check(export(dir, true, a, b), A, RADIO, Z);
        b = log(dir, 2, B, Y, "UP", 2, peer(1, A, X) + peer(2, C, X));
        File c = log(dir, 3, C, X, "UP", 1, peer(1, B, Y));
        List<String> ambiguous = export(dir, false, a, b, c);
        if (ambiguous.size() != 6) throw new AssertionError(ambiguous);
        check(ambiguous, A, RADIO, Z);
        check(ambiguous, A, B, Y);
        check(ambiguous, B, A, X);
        check(ambiguous, B, C, X);
        check(export(dir, true, a, b, c), A, RADIO, Z);
        System.out.println("PASS HuaweiLldpPairsRegression");
    }
}
