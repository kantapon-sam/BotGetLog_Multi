package com.java.tools.linkoptical;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Test Huawei rows flushed by a new interface and at EOF, without a collector or workbook. */
public final class HuaweiLldpCsvRegression {
    private static final String FIRST = "GigabitEthernet2/1/12", LAST = "GigabitEthernet9/1/12";
    private static final String PEER = "CPE-ABC0001";
    private static final String ID1 = "PCI-E Slot 1, Port 2", ID2 = "PCI-E Slot \"1\", Port 1";

    private static String peer(String port, String id, String sysName) {
        return port + " has 1 neighbor(s):\nNeighbor index :1\nPort ID type :interfaceName\n"
                + "Port ID :" + id + "\nSystem name :" + sysName + "\n";
    }

    private static String iface(String name, String rx) {
        return name + " current state : UP (ifindex: 12)\nDescription: Radio, \"primary\"\n"
                + "Port BW: 10G, Current BW: 10G\nWaveLength: 1310nm, Transmission Distance: 10km\n"
                + "Tx Power: -2.40dBm\nRx Power: " + rx + "dBm, Warning range: [-14.400,0.499]dBm\n"
                + "Input peak rate 120000000 bits/sec, Record time: 2026-01-01 12:00:01\n"
                + "Output peak rate 210000000 bits/sec, Record time: 2026-01-01 12:00:02\n"
                + "CRC: 17 packets\n";
    }

    private static String transcript(String firstName) {
        return "<AGN-TEST>screen-length 0 temporary\n<AGN-TEST>display lldp neighbor\n"
                + peer(FIRST, ID1, firstName) + peer(LAST, ID2, PEER)
                + "<AGN-TEST>display version\nVRP Version 8.210 (CX600 V800R013C00SPC200)\n"
                + "HUAWEI CX600-X16A uptime is 10 days\n<AGN-TEST>display interface\n"
                + "Eth-Trunk115 current state : UP\nDescription: To WLAN, \"bundle\"\n"
                + "PortName Status Weight\n" + FIRST + " UP 1\n" + LAST + " UP 1\n"
                + iface(FIRST, "-5.22") + iface(LAST, "-5.11");
    }

    private static void row(String line, boolean compact, boolean first, String name) {
        String[] fields = Link_Optical.splitCsvLineSimple(line);
        String[] expected = {"AGN-TEST", "192.0.2.7", first ? FIRST : LAST, "UP", "Radio, \"primary\"",
                name, first ? ID1 : ID2, "10G", "0.12", "2026-01-01 12:00:01", "0.21",
                "2026-01-01 12:00:02", "1310nm", "10km", "-2.40", first ? "-5.22" : "-5.11",
                "[-14.400<>0.499]", "17", "8.210 (CX600 V800R013C00SPC200)", "CX600-X16A"};
        if (fields.length != (compact ? 23 : 22)
                || !Arrays.equals(expected, Arrays.copyOf(fields, 20))
                || compact && !PEER.equals(fields[20])
                || !"Eth-Trunk115".equals(fields[fields.length - 2])
                || !"To WLAN, \"bundle\"".equals(fields[fields.length - 1])) {
            throw new AssertionError(Arrays.toString(fields));
        }
        String encoded = first ? "\"PCI-E Slot 1, Port 2\"" : "\"PCI-E Slot \"\"1\"\", Port 1\"";
        if (!line.contains("," + encoded + ",10G,")) throw new AssertionError(line);
    }

    private static void verify(String firstName, boolean dtac) throws Exception {
        Path dir = Files.createTempDirectory("lldp-csv-");
        String text = transcript(firstName);
        File[] logs = {Files.write(dir.resolve("[1]192.0.2.7_AGN-TEST_HW-LLDP-Link_OPTIC_test.txt"),
                text.getBytes(StandardCharsets.UTF_8)).toFile()};
        Link_Optical.ProcessResult result = dtac
                ? Link_Optical.processFiles(logs, dir.toFile(), false, Collections.emptyMap())
                : Link_Optical.processFiles(logs, dir.toFile(), false);
        List<String> full = Files.readAllLines(result.getFullLldpFile().toPath());
        List<String> compact = Files.readAllLines(result.getNeighborFile().toPath());
        if (full.size() != 3 || compact.size() != (PEER.equals(firstName) ? 3 : 2))
            throw new AssertionError("Unexpected LLDP row counts " + full + compact);
        row(full.get(1), false, true, firstName);
        row(full.get(2), false, false, PEER);
        if (PEER.equals(firstName)) row(compact.get(1), true, true, PEER);
        row(compact.get(compact.size() - 1), true, false, PEER);
        List<String> ports = Files.readAllLines(result.getPortFile().toPath());
        if (ports.size() != 2 || !"2".equals(Link_Optical.splitCsvLineSimple(ports.get(1))[7]))
            throw new AssertionError("Wrong 10G count " + ports);
        List<LiveNodeHealthParser.PortSnapshot> live = LiveNodeHealthParser.parsePorts(
                "AGN-TEST", "192.0.2.7", "HW-LLDP-Link_OPTIC", text);
        for (String port : new String[]{FIRST, LAST}) {
            if (live.stream().noneMatch(v -> port.equals(v.port) && "10G".equals(v.speed)
                    && Double.valueOf(FIRST.equals(port) ? -5.22 : -5.11).equals(v.rxPowerDbm)))
                throw new AssertionError("Lost live speed or Rx for " + port);
        }
    }

    public static void main(String[] args) throws Exception {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.US);
            verify("--", false);
            verify(PEER, true);
            Locale.setDefault(Locale.GERMANY);
            verify(PEER, false);
        } finally {
            Locale.setDefault(original);
        }
        System.out.println("PASS HuaweiLldpCsvRegression");
    }
}
