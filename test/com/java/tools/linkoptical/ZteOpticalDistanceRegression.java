package com.java.tools.linkoptical;

import java.io.BufferedReader;
import java.io.File;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Run the native ZTE parser, live view and CSV writer against the same port records. */
public final class ZteOpticalDistanceRegression {
    private static final String FILE = "[1]192.0.2.1_CPE-TEST0001_ZTE-LLDP-Link_OPTIC_2027-01-01.txt";
    private static final String PROMPT = "CPE-TEST0001#";
    private static final String GE = "gei-1/1/0/";

    private static String optics(String port, String type, String wave, String rx, String tx) {
        return port + "  " + type + "  " + wave + "  " + rx + "/[-22.0,0.0]  " + tx + "/[-8.0,-4.0] Normal\n";
    }

    private static String log(String opticalRows, String... ports) {
        StringBuilder text = new StringBuilder(PROMPT + "terminal length 0\n" + PROMPT + "show lldp neighbor\n"
                + "Local Interface Scope Chassis ID Port ID Holdtime System Name\n"
                + GE + "20 NB aabb.ccdd.eeff 1/1/22 120 CPE-TEST0002\n"
                + PROMPT + "show version\nZXCTN 6120H-SC\n" + PROMPT + "show opt brief\n" + opticalRows
                + PROMPT + "show interface\n");
        for (String port : ports) text.append(port).append(" is up, ifindex: 8219\n  BW 1 Gbit/s\n");
        return text.append(PROMPT).append("quit\n").toString();
    }

    private static Map<String, String[]> parse(String input) throws Exception {
        String csv = Check_Link_Optical.Sub(new BufferedReader(new StringReader(input)), FILE);
        Map<String, String[]> rows = new LinkedHashMap<>();
        for (String line : csv.split("\\r?\\n")) {
            String[] row = line.split(",", -1);
            if (row.length != 20 || rows.put(row[2], row) != null) throw new AssertionError(line);
        }
        return rows;
    }

    private static void field(Map<String, String[]> rows, String port, int column, String expected) {
        if (!rows.containsKey(port) || !expected.equals(rows.get(port)[column])) {
            throw new AssertionError(port + " column " + column + " expected '" + expected + "', found "
                    + (rows.containsKey(port) ? "'" + rows.get(port)[column] + "'" : "no row"));
        }
    }

    private static void distanceAndExport() throws Exception {
        String input = log(optics(GE + "18", "1G-40km-SFP", "1550nm", "-12.0", "-4.0")
                + GE + "19  0M-0m-SFP  Unsupported N/A/[-34.0,5.0]\n  N/A/[-20.0,20.0] Unknown\n"
                + GE + "20  1G-550m-SFP  1310nm  -14.6/[-22.0,0.0]\n  -6.0/[-8.0,-4.0] Normal\n"
                + optics(GE + "21", "1G-0.55km-SFP", "1310nm", "-10.0", "-3.0")
                + optics(GE + "22", "1G-SFP", "1310nm", "-9.0", "-3.0")
                + optics(GE + "23", "100M-100.50m-SFP", "850nm", "-6.0", "-1.0")
                + optics(GE + "24", "10G-0.00km-SFP", "1310nm", "-5.0", "-2.0")
                + optics(GE + "25", "1G-40km-SFP", "Unsupported", "-5.0", "-2.0")
                + optics(GE + "26", "1G--5km-SFP", "1310nm", "-5.0", "-2.0")
                + optics(GE + "27", "1G-0.5.9km-SFP", "1310nm", "-5.0", "-2.0"),
                GE + "20", GE + "21", GE + "22");
        Map<String, String[]> rows = parse(input);
        for (int p : new int[] {19, 22, 24, 25, 26, 27}) field(rows, GE + p, 13, "");
        field(rows, GE + "18", 13, "40km");
        field(rows, GE + "20", 12, "1310nm");
        field(rows, GE + "20", 13, "550m");
        field(rows, GE + "20", 14, "-6.00");
        field(rows, GE + "20", 15, "-14.60");
        field(rows, GE + "20", 16, "[-22.0<>0.0]");
        field(rows, GE + "21", 13, "0.55km");
        field(rows, GE + "23", 13, "100.50m");
        boolean live = false;
        for (LiveNodeHealthParser.PortSnapshot p : LiveNodeHealthParser.parsePorts(
                "CPE-TEST0001", "192.0.2.1", "ZTE-LLDP-Link_OPTIC", input)) {
            if ((GE + "20").equals(p.port)) live = "550m".equals(p.distance);
        }
        if (!live) throw new AssertionError("Missing live meter distance");
        Path dir = Files.createTempDirectory("zte-distance-");
        Path file = Files.write(dir.resolve(FILE), input.getBytes(StandardCharsets.UTF_8));
        Link_Optical.ProcessResult out = Link_Optical.processFiles(new File[] {file.toFile()}, dir.toFile(), false);
        for (File report : new File[] {out.getFullLldpFile(), out.getNeighborFile()}) {
            boolean found = false;
            int width = report.equals(out.getFullLldpFile()) ? 22 : 23;
            for (String line : Files.readAllLines(report.toPath(), StandardCharsets.UTF_8)) {
                String[] f = line.split(",", -1);
                if (f.length == width && (GE + "20").equals(f[2]) && "550m".equals(f[13])) found = true;
            }
            if (!found) throw new AssertionError("Missing 550m in " + report);
        }
    }

    private static void isolatedPortsAndLanes() throws Exception {
        String parent = "cgei-1/1/0/3";
        String input = log(optics(parent + "/1", "10G-80km-SFP", "1550nm", "-16", "-4")
                + optics(parent, "100G-10km-QSFP", "1310nm", "-10", "-2")
                + "  -8/[-22.0,0.0]  -4/[-8.0,-4.0] Normal\n"
                + optics(GE + "20.100", "1G-90km-SFP", "1550nm", "-11", "-7")
                + GE + "20 1G-\n   250.5M-SFP 850nm -9/[-22,0] -5.1/\n   [-8,-4] Normal\n"
                + optics("FEI-1/1/0/9", "1G-60km-SFP", "1310nm", "-17", "-1")
                + optics("XGEI-1/1/0/10", "10G-2.5KM-SFP", "1310nm", "-7", "-4"),
                parent, parent + "/1", parent + "/2", "cgei-1/1/0", GE + "20", GE + "20.100", "xgei-1/1/0/10");
        Map<String, String[]> rows = parse(input);
        field(rows, parent + "/1", 13, "80km");
        field(rows, parent, 13, "10km");
        field(rows, parent, 14, "-3.00");
        field(rows, parent, 15, "-9.00");
        for (String port : new String[] {parent + "/2", "cgei-1/1/0"}) {
            for (int field = 12; field <= 16; field++) field(rows, port, field, "");
        }
        if (rows.containsKey(GE + "20.100")) throw new AssertionError("Logical unit leaked");
        field(rows, GE + "20", 12, "850nm");
        field(rows, GE + "20", 13, "250.5m");
        field(rows, GE + "20", 14, "-5.10");
        field(rows, GE + "20", 15, "-9.00");
        field(rows, "xgei-1/1/0/10", 13, "2.5km");
    }

    public static void main(String[] args) throws Exception {
        distanceAndExport();
        isolatedPortsAndLanes();
        System.out.println("PASS ZteOpticalDistanceRegression");
    }
}
