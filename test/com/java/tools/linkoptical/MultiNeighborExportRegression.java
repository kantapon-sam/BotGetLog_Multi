package com.java.tools.linkoptical;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Offline TRUE export with shared ports. No inventory or connections required. */
public final class MultiNeighborExportRegression {
    private static final String SITE = "CPE-AAA0001-02";
    private static final String CPE = "CPE-BBB0002", OTHER = "CPE-AAA0001_(AAA0003)";
    private static final String LOCAL = "GigabitEthernet0/2/7", REMOTE = "GigabitEthernet0/2/13";
    private static final String RADIO = "rn-t15u-ac-r700-1";

    private static void eq(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError(expected + " != " + actual);
    }

    private static Link_Optical.ProcessResult export(String vendor, String text) throws Exception {
        Path dir = Files.createTempDirectory("lldp-multiple-");
        File input = Files.write(dir.resolve("[1]192.0.2.1_" + SITE + "_" + vendor + "-LLDP-Link_OPTIC_test.txt"),
                text.getBytes(StandardCharsets.UTF_8)).toFile();
        return Link_Optical.processFiles(new File[]{input}, dir.toFile(), false);
    }

    private static List<String> peers(File file, int width) throws Exception {
        List<String> result = new ArrayList<>();
        List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        String[] first = null;
        for (String line : lines.subList(1, lines.size())) {
            String[] row = Link_Optical.splitCsvLineSimple(line);
            eq(width, row.length);
            result.add(row[5] + "@" + row[6]);
            row[5] = row[6] = "";
            if (width == 23) row[20] = "";
            if (first == null) first = row;
            else eq(Arrays.asList(first), Arrays.asList(row));
        }
        return result;
    }

    private static String huaweiPeer(int id, String name, String port) {
        return "Neighbor index :" + id + "\nPort ID :" + port + "\nSystem name :" + name + "\n";
    }

    private static void huawei() throws Exception {
        String prompt = "<" + SITE + ">";
        String text = prompt + "screen-length 0 temporary\n" + prompt + "display lldp neighbor\n"
                + LOCAL + " has 6 neighbor(s):\n"
                + huaweiPeer(1, CPE, REMOTE) + huaweiPeer(2, OTHER, REMOTE)
                + huaweiPeer(3, CPE, REMOTE) + huaweiPeer(4, CPE, "PCI-E Slot 1, Port 4")
                + huaweiPeer(5, "RN-CCC0004", "1/2/3") + huaweiPeer(6, RADIO, "gigaethernet1/1")
                + prompt + "display version\n" + prompt + "display interface\n"
                + LOCAL + " current state : UP (ifindex: 8)\nDescription: AAA0001_LTE, \"shared\"\n"
                + "Port BW: 10G, Current BW: 10G\nRx Power: -5.22dBm, Warning range: [-14.400,0.499]dBm\n"
                + "CRC: 7 packets\n";
        Link_Optical.ProcessResult out = export("HW", text);
        List<String> expected = Arrays.asList(CPE + "@" + REMOTE, OTHER + "@" + REMOTE,
                CPE + "@PCI-E Slot 1, Port 4", "RN-CCC0004@'1/2/3", RADIO + "@gigaethernet1/1");
        eq(expected, peers(out.getFullLldpFile(), 22));
        eq(expected.subList(0, 4), peers(out.getNeighborFile(), 23));
        List<String> capacity = Files.readAllLines(out.getPortFile().toPath());
        eq(2, capacity.size());
        eq("1", Link_Optical.splitCsvLineSimple(capacity.get(1))[7]);
        eq(2, Files.readAllLines(out.getDescriptionFile().toPath()).size());
    }

    private static void zte() throws Exception {
        String p = SITE + "#", local = "xgei-1/1/0/26";
        String text = p + "terminal length 0\n" + p + "show lldp neighbor brief\n"
                + "Local Interface Scope Chassis ID Port ID Holdtime System Name\n"
                + local + " NB aabb.ccdd.ee01 9/2/5 120 " + CPE + "\n"
                + local + " NB aabb.ccdd.ee02 9/2/6 120 " + OTHER + "\n"
                + p + "show version\nZXCTN 6120H-S\n" + p + "show interface\n"
                + local + " is up, ifindex: 123\n  BW 10 Gbit/s\n" + p + "quit\n";
        Link_Optical.ProcessResult out = export("ZTE", text);
        List<String> expected = Arrays.asList(CPE + "@'9/2/5", OTHER + "@'9/2/6");
        eq(expected, peers(out.getFullLldpFile(), 22));
        eq(expected, peers(out.getNeighborFile(), 23));
    }

    private static void nokia() throws Exception {
        String p = "A:" + SITE + "#";
        String text = p + "environment no more\n" + p + "show port 1/1/24 ethernet lldp remote-info\n"
                + "Remote Peer Index 1 at timestamp 12/01/2026 10:00:00:\n"
                + "Port Id : 31:2F:31:2F:32:34\nSystem Name : " + CPE + "\n"
                + "Remote Peer Index 2 at timestamp 12/01/2026 10:00:00:\n"
                + "System Name : incomplete\n"
                + "Remote Peer Index 3 at timestamp 12/01/2026 10:00:00:\n"
                + "Port Id : 31:2F:31:2F:32:35\nSystem Name : " + OTHER + "\n"
                + p + "show port 1/1/24\nEthernet Interface\nDescription : Test\n"
                + "Interface : 1/1/24\nAdmin State : up\nOper State : up\nPhysical Link : Yes\n" + p + "logout\n";
        Link_Optical.ProcessResult out = export("N", text);
        List<String> expected = Arrays.asList(CPE + "@'1/1/24", OTHER + "@'1/1/25");
        eq(expected, peers(out.getFullLldpFile(), 22));
        eq(expected, peers(out.getNeighborFile(), 23));
    }

    public static void main(String[] args) throws Exception {
        huawei();
        zte();
        nokia();
        System.out.println("PASS MultiNeighborExportRegression");
    }
}
