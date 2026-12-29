package com.java.tools.linkoptical;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Offline export and Live parity, using only generated device transcripts. */
public final class VendorLldpIntegrityRegression {
    private static final String HW = "HW-LLDP-Link_OPTIC";
    private static final String FIRST = "100GE1/1/1", SECOND = "100GE1/1/2";
    private static final String BASE = "<CPE-TEST1>screen-length 0 temporary\n<CPE-TEST1>display lldp neighbor\n";
    private static final String INTERFACES = "<CPE-TEST1>display version\n<CPE-TEST1>display interface\n";
    private static Path root;

    private static void eq(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual))
            throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    private static String iface(String port, String desc, String details) {
        return port + " current state : UP (ifindex: 12)\nDescription:" + desc
                + "\nPort BW: 100G, Current BW: 100G\n" + details + "CRC: 17 packets\n";
    }

    private static String lane(int id, String rx, String tx) {
        return "Rx" + id + " Power: " + rx + "dBm, Tx" + id + " Power: " + tx + "dBm\n";
    }

    private static File input(String command, String log) throws Exception {
        return Files.write(root.resolve("[1]192.0.2.1_CPE-TEST1_" + command + "_test.txt"),
                log.getBytes(StandardCharsets.UTF_8)).toFile();
    }

    private static Map<String,String[]> export(String command, String log) throws Exception {
        Link_Optical.ProcessResult result = Link_Optical.processFiles(new File[]{input(command, log)},
                Files.createTempDirectory(root, "out").toFile(), false);
        eq(5, result.getOutputFiles().size());
        List<String> csv = Files.readAllLines(result.getFullLldpFile().toPath());
        Map<String,String[]> rows = new LinkedHashMap<>();
        for (String row : csv.subList(1, csv.size())) {
            String[] f = Link_Optical.splitCsvLineSimple(row);
            eq(22, f.length);
            eq(null, rows.put(f[2], f));
        }
        return rows;
    }

    private static LiveNodeHealthParser.PortSnapshot live(String command, String log, String port) {
        for (LiveNodeHealthParser.PortSnapshot row :
                LiveNodeHealthParser.parsePorts("CPE-TEST1", "192.0.2.1", command, log)) {
            if (row.port.equals(port)) return row;
        }
        throw new AssertionError("Missing live port " + port);
    }

    private static void lanes() throws Exception {
        String warning = "Rx Warning range: [-10.604, 4.499]dBm\n";
        String normal = lane(0, "-5", "-2") + lane(1, "-6", "-3")
                + lane(2, "-6", "-2") + lane(3, "-7", "-1");
        String alarms = lane(0, "-15", "+1") + lane(1, "-6", "-2")
                + lane(2, "+5", "1") + lane(3, "-7", "2");
        String log = BASE + INTERFACES
                + iface(FIRST, " Normal", warning + normal)
                + iface(SECOND, " Alarm", alarms + warning)
                + iface("100GE1/1/3", " High", warning + lane(0, "-11", "2") + lane(1, "8", "+2"))
                + iface("100GE1/1/4", " Missing", warning + lane(0, "N/A", "2") + lane(1, "-5", "+2"))
                + iface("100GE1/1/5", " No limits", normal)
                + iface("100GE1/1/6", " Scalar", "Tx Power: -2.40dBm\nRx Power: -5.11dBm, Working range: [-14.400,0.499]dBm\n")
                + iface("100GE1/1/7", " Limit", warning + lane(0, "-10.604", "-1") + lane(1, "4.499", "1"))
                + iface("100GE1/1/8", " Bad plus missing", warning + lane(0, "N/A", "2") + lane(1, "-17", "2"));
        Map<String,String[]> rows = export(HW, log);
        eq(8, rows.size());
        String[] expected = {"-6.00", "-15.00", "8.00", "", "-6.00", "-5.11", "-3.05", "-17.00"};
        for (int i=0; i<expected.length; i++) {
            String port = "100GE1/1/" + (i+1);
            String[] f = rows.get(port);
            eq(expected[i], f[15]);
            LiveNodeHealthParser.PortSnapshot s = live(HW, log, port);
            eq(f[15].isEmpty() ? null : Double.valueOf(f[15]), s.rxPowerDbm);
            eq(f[14].isEmpty() ? null : Double.valueOf(f[14]), s.txPowerDbm);
            eq(f[16], s.rxWarningRange);
            eq(i == 3 ? "NO_DATA" : i == 1 || i == 2 || i == 7 ? "ALARM" : "NORMAL", s.opticalStatus);
        }
        eq("-2.00", rows.get(FIRST)[14]);
        String both = "Rx Warning range: [-10.599,  4.500]dBm, Tx Warning range: [-4.300,  4.500]dBm\n";
        String edge = BASE + INTERFACES + iface(FIRST, " Edge",
                both + lane(0, "-10.600", "-5.50") + lane(1, "0.53", "3.43"));
        String[] selected = export(HW, edge).get(FIRST);
        eq("-10.60", selected[15]);
        eq("-5.50", selected[14]);
        eq("[-10.599<>4.500]", selected[16]);
        eq("ALARM", live(HW, edge, FIRST).opticalStatus);
        eq("[-10.604<>4.499]", rows.get(FIRST)[16]);
        eq("", rows.get("100GE1/1/5")[16]);
        eq("[-14.400<>0.499]", rows.get("100GE1/1/6")[16]);
        String unitBounds = BASE + INTERFACES + iface(FIRST, " Units",
                "Rx Power: -11.47dBm, Warning range: [-14.40dBm,  0.49dBm]\n");
        eq("[-14.40<>0.49]", export(HW, unitBounds).get(FIRST)[16]);
        eq("[-14.40<>0.49]", live(HW, unitBounds, FIRST).rxWarningRange);
    }

    private static void neighbors() throws Exception {
        String peer = "Neighbor index :1\nPort ID type :interfaceName\nPort ID :100GE1/2/1\nSystem name :CPE-TEST2\n";
        String log = BASE + FIRST + " has 2 neighbor(s):\n" + peer
                + "Neighbor index :2\nPort ID type :interfaceName\nPort ID :100GE2/2/1\n"
                + SECOND + " has 1 neighbor(s):\nNeighbor index :1\nPort ID type :interfaceName\nSystem name :CPE-TEST3\n"
                + INTERFACES + iface(FIRST, "", "") + iface(SECOND, " Keep Description: and, commas", "");
        Map<String,String[]> rows = export(HW, log);
        eq("", rows.get(FIRST)[4]);
        eq("Keep Description: and, commas", rows.get(SECOND)[4]);
        eq("CPE-TEST2", rows.get(FIRST)[5]);
        eq("100GE1/2/1", rows.get(FIRST)[6]);
        eq("CPE-TEST3", rows.get(SECOND)[5]);
        eq("", rows.get(SECOND)[6]);
    }

    private static void interfaces() throws Exception {
        List<String> types = Arrays.asList("10GE","25GE","40GE","50GE","100GE","XGigabitEthernet",
                "GigabitEthernet","50|100GE");
        StringBuilder log = new StringBuilder(BASE + INTERFACES);
        for (String t : types) log.append(iface(t + "1/1/1", " Physical", ""));
        for (String p : new String[]{"GigabitEthernet0/0/0","Ethernet0/0/0","10GE1/1/1.5","Eth-Trunk2"})
            log.append(iface(p, " Omit", ""));
        Map<String,String[]> rows = export(HW, log.toString());
        eq(types.size(), rows.size());
        for (String t : types) eq("Physical", rows.get(t + "1/1/1")[4]);
    }

    private static void huaweiFreePorts() throws Exception {
        String[] ports = {"50GE1/1/1", "50GE8/1/1", "50|100GE1/1/0", "50|100GE8/1/0",
                "50|100GE1/1/2", "50|100GE3/1/6", "50GE0/2/0", "40GE0/3/0", "GigabitEthernet0/1/1"};
        String[] speeds = {"50G", "50G", "50G", "50G", "100G", "100G", "30G", "40G", "1G"};
        StringBuilder log = new StringBuilder(BASE + INTERFACES);
        for (int i = 0; i < ports.length; i++) {
            log.append(ports[i]).append(" current state : DOWN (ifindex: ").append(i + 1)
                    .append(")\nDescription:").append(i == 1 ? " Reserved" : "")
                    .append("\nPort BW: ").append(speeds[i]);
            if (ports[i].contains("|")) log.append(", Transceiver max BW: 100G");
            log.append("\nCRC: 0 packets\n");
        }
        for (boolean dtac : new boolean[]{false, true}) {
            Map<String,String> names = new LinkedHashMap<>();
            if (dtac) names.put("CPE-TEST1", "DTAC-TEST1");
            Link_Optical.ProcessResult result = Link_Optical.processFiles(new File[]{input(HW, log.toString())},
                    Files.createTempDirectory(root, "ports").toFile(), false, names);
            List<String> lldp = Files.readAllLines(result.getFullLldpFile().toPath());
            eq(ports.length + 1, lldp.size());
            for (int i = 0; i < ports.length; i++) {
                String[] row = Link_Optical.splitCsvLineSimple(lldp.get(i + 1));
                eq(ports[i], row[2]);
                eq(speeds[i], row[7]);
            }
            List<String> counts = Files.readAllLines(result.getPortFile().toPath());
            eq(2, counts.size());
            String[] row = Link_Optical.splitCsvLineSimple(counts.get(1));
            eq(dtac ? "DTAC-TEST1" : "CPE-TEST1", row[1]);
            // Total, used, free and reserved in each of the 1G, 10G and 100G groups.
            eq(Arrays.asList("1","0","1","0", "6","1","5","1", "2","0","2","0"),
                    Arrays.asList(row).subList(3, 15));
        }
    }

    private static void nokia() throws Exception {
        String log = "A:TEST#environment no more\nA:TEST#show port 1/1/c33/1 ethernet lldp remote-info\n"
                + "Remote Peer Index 1 at timestamp 1:\nChassis Id : 00:11:22:33:44:55\n"
                + "Port Id : \"PCI-E Slot 1, Port 2\"\nSystem Name : CPE-TEST2\nSystem Description : Nokia\n";
        eq("PCI-E Slot 1, Port 2", export("N-LLDP-Link_OPTIC", log).values().iterator().next()[6]);
        eq("1/1/24", Check_Link_Optical.cleanNokiaNeighborPort("1/1/24, 1-Gig/10-Gig Ethernet", ""));
    }

    private static void zte() throws Exception {
        String cmd = "ZTE-LLDP-Link_OPTIC", port = "xxvgei-1/1/0/13";
        String log = "CPE-TEST1#terminal length 0\nCPE-TEST1#show lldp neighbor\n"
                + "Local Interface Scope Chassis ID Port ID Holdtime System Name\n"
                + port + " NB aabb.ccdd.eeff 9/2/5 120 DN-TEST2\nCPE-TEST1#show version\nZXCTN 6120H-S\n"
                + "CPE-TEST1#show opt brief\n" + port + " 10G-40km-SFP+ 1550nm -9.4/[-15.8,-1.0]\n"
                + "0.6/[-4.7,5.0] Normal\nCPE-TEST1#show interface\n" + port
                + " is up, ifindex: 8200\n  BW 10 Gbit/s\n  In_CRC_ERROR 2\n  Description: To_DN-TEST2\nCPE-TEST1#quit\n";
        String[] row = export(cmd, log).get(port);
        eq("0.60", row[14]);
        eq("-9.40", row[15]);
        eq("0.000000", row[8]);
        eq(-9.4, live(cmd, log, port).rxPowerDbm);
    }

    public static void main(String[] args) throws Exception {
        Locale original = Locale.getDefault();
        root = Files.createTempDirectory("vendor-lldp-");
        try {
            Locale.setDefault(Locale.GERMANY);
            lanes();
            neighbors();
            interfaces();
            huaweiFreePorts();
            nokia();
            zte();
        } finally {
            Locale.setDefault(original);
        }
        System.out.println("PASS VendorLldpIntegrityRegression");
    }
}
