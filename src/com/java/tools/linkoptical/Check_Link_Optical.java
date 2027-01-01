package com.java.tools.linkoptical;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Check_Link_Optical {

    private static final Pattern ZTE_INTERFACE_BANDWIDTH = Pattern.compile(
            "^BW\\s+([0-9]+(?:\\.[0-9]+)?)\\s*([GMK]?)bit/s\\b", Pattern.CASE_INSENSITIVE);
    // Unsupported interfaces and logical units also end the previous port's readings.
    private static final Pattern ZTE_OPTICAL_ROW = Pattern.compile(
            "^(?:[a-z0-9_-]+/\\d+\\S*|[a-z]+-\\d+|smartgroup\\d+|loopback\\d+)(?=\\s|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ZTE_DISTANCE = Pattern.compile(
            "(?:(?<=\\w-)|(?<!\\S))([0-9]+(?:\\.[0-9]+)?)\\s*(km|m)(?=$|[-\\s])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ZTE_MODULE_CONTINUATION = Pattern.compile(
            "^\\d+(?:\\.\\d+)?(?:[GM]-|\\s*(?:km|m|nm)\\b)", Pattern.CASE_INSENSITIVE);

    private static String zteOpticalDistance(String module) {
        if (module.toLowerCase(Locale.ROOT).contains("unsupported")) return "";
        // The leading 100M in 100M-550m-SFP is the module speed, not metres.
        String type = module.replaceFirst("^[0-9]+(?:\\.[0-9]+)?M(?=-)", "BW");
        Matcher match = ZTE_DISTANCE.matcher(type);
        if (!match.find() || !match.group(1).matches(".*[1-9].*")) return "";
        return match.group(1) + match.group(2).toLowerCase(Locale.ROOT);
    }

    public static String Sub(BufferedReader br, String path) throws IOException {
        return parse(br, path, null, null, null);
    }

    /** Use the exporter's LLDP sections, before the optical port join can omit peers. */
    public static Set<String> dtacNeighbors(BufferedReader br, String path) throws IOException {
        if (!path.contains("_HW-LLDP-Link_OPTIC_") && !path.contains("_ZTE-LLDP-Link_OPTIC_")) {
            throw new IOException("Unsupported DTAC LLDP log " + path);
        }
        Set<String> peers = new LinkedHashSet<>();
        parse(br, path, peers, null, null);
        return peers;
    }

    /** Complete LLDP observations from one TRUE transcript, in advertisement order. */
    static final class ExportPeers {
        private final Map<String, Map<String, String[]>> byPort = new HashMap<>();

        void add(String local, String name, String port) {
            if (local == null || local.isEmpty() || name == null || name.isEmpty()
                    || port == null || port.isEmpty()) return;
            String key = name.toUpperCase(Locale.ROOT) + "\0" + port.toUpperCase(Locale.ROOT);
            byPort.computeIfAbsent(local, k -> new LinkedHashMap<>())
                    .putIfAbsent(key, new String[]{name, formatNeighborPort(port)});
        }

        Iterable<String[]> at(String local) {
            Map<String, String[]> records = byPort.get(local);
            return records == null ? java.util.Collections.emptyList() : records.values();
        }
    }

    static String parse(BufferedReader br, String path, Set<String> peers, HuaweiLldpPairs pairs,
                        ExportPeers exportPeers) throws IOException {
        String line;
        String Str_LLDP_all = "";
        List<String> lines = new ArrayList<>();
        while ((line = br.readLine()) != null) {
            lines.add(line);
        }
        com.java.shared.ZtePartialLog.Result partial = com.java.shared.ZtePartialLog.inspect(lines, path);
        if (partial.isPartial()) lines = partial.safeLines();

        if (path.contains("_J-LLDP-Link_OPTIC_")) {
            return JuniperExportParser.parse(lines, path);
        }
        if (path.contains("_HW-LLDP-Link_OPTIC_")) {

            String fileName = new File(path).getName();
            String ipLoopback = "";
            try {
                // ex: [13969]10.85.160.102_AGN-BGC-2_BKK10AGNS01_HW-LLDP-Link_OPTIC_2025-10-29
                String part = fileName.substring(fileName.indexOf("]") + 1);
                ipLoopback = part.split("_")[0].trim();
            } catch (Exception e) {
                System.out.println("Cannot parse IP from filename: " + fileName);
            }

            String siteCode = "";
            Pattern sitePattern = Pattern.compile("<([^>]+)>\\s*screen-length", Pattern.CASE_INSENSITIVE);
            for (String l : lines) {
                Matcher m = sitePattern.matcher(l);
                if (m.find()) {
                    siteCode = m.group(1).trim();
                    break;
                }
            }

            String equipment = "";
            String version = "";

            for (String l : lines) {

                if (l.toLowerCase().contains("vrp") && l.toLowerCase().contains("version")) {
                    Matcher m = Pattern.compile(
                            "Version\\s*:?\\s*([0-9\\.]+)\\s*\\(([^\\)]+)\\)",
                            Pattern.CASE_INSENSITIVE
                    ).matcher(l);
                    if (m.find()) {
                        String verNum = m.group(1).trim();
                        String model = m.group(2).trim();
                        version = verNum + " (" + model + ")";
                    }
                }

                if (l.contains("HUAWEI") && l.contains("uptime")) {
                    try {
                        String part = l.substring(l.indexOf("HUAWEI") + 7, l.indexOf("uptime")).trim();
                        equipment = part;
                        break;
                    } catch (Exception e) {
                        equipment = "";
                    }
                }
            }

            Map<String, String[]> lldpMap = new HashMap<>();
            boolean inLLDP = false;

            String currentLocalPort = null;
            boolean singlePeer = false;
            String neighborName = null;
            String neighborPort = null;
            HuaweiLldpPairs.Block block = null;
            if (pairs != null) pairs.beginDevice(siteCode, ipLoopback);

Pattern pHasNeighbor = Pattern.compile(
    "^\\s*([^\\s]+)\\s+has\\s+(\\d+)\\s+neighbor(?:\\(s\\)|s)?\\s*:?\\s*$",
    Pattern.CASE_INSENSITIVE
);

            for (String l : lines) {

                if (!inLLDP) {
                    if (l.contains("display lldp neighbor")) {
                        inLLDP = true;
                    }
                    continue;
                }

                if (peers != null && l.trim().matches("^<[^>]+>.*")) break;
                if (l.contains("display version")) {
                    inLLDP = false;
                    break;
                }

                String t = l.trim();
                if (t.isEmpty()) {
                    continue;
                }

                // Example: GigabitEthernet0/6/0 has 1 neighbor(s):
                Matcher mHas = pHasNeighbor.matcher(t);
                if (mHas.find()) {
                    recordHuaweiPeer(lldpMap, currentLocalPort, neighborName, neighborPort, singlePeer, exportPeers);

                    currentLocalPort = mHas.group(1).trim();
                    singlePeer = "1".equals(mHas.group(2));
                    if (pairs != null) block = pairs.beginPort(currentLocalPort, mHas.group(2));
                    neighborName = null;
                    neighborPort = null;
                    continue;
                }

                if (currentLocalPort == null) {
                    continue;
                }

                if (block != null) block.accept(t);
                int colon = t.indexOf(':');
                if (colon < 0) continue;
                String field = t.substring(0, colon).trim();
                if (field.equalsIgnoreCase("Neighbor index")) {
                    // Never combine one peer's name with the next peer's port.
                    // If the last block is incomplete retain the last complete one.
                    recordHuaweiPeer(lldpMap, currentLocalPort, neighborName, neighborPort, false, exportPeers);
                    neighborName = neighborPort = null;
                } else if (field.equalsIgnoreCase("Sysname") || field.equalsIgnoreCase("System name")) {
                    neighborName = t.substring(colon + 1).trim();
                    if (peers != null) peers.add(neighborName);
                } else if (field.equalsIgnoreCase("PortID") || field.equalsIgnoreCase("Port ID")) {
                    neighborPort = t.substring(colon + 1).trim();
                }
            }

            if (peers != null) return "";
            recordHuaweiPeer(lldpMap, currentLocalPort, neighborName, neighborPort, singlePeer, exportPeers);
            boolean inIntf = false;
            String currentIntf = "";
            String currentState = "";
            String desc = "";
            String bw = "";
            String distance = "";
            String wavelength = "";
            HuaweiOpticalMetrics optical = new HuaweiOpticalMetrics();
            String inRate = "0", outRate = "0";
            String inTime = "", outTime = "";
            String crc = "0";
            boolean distanceCaptured = false;
            boolean prevWasOpticLine = false;
            String prevLine = "";
            for (String l : lines) {

                if (l.contains("display interface")) {
                    inIntf = true;
                    continue;
                }
                if (!inIntf) {
                    continue;
                }

                String nextHuaweiIntf = getHuaweiInterfaceName(l);
                if (!nextHuaweiIntf.isEmpty()) {
                    if (!currentIntf.isEmpty()) {
                        String nName = "", nIf = "";
                        if (lldpMap.containsKey(currentIntf)) {
                            nName = lldpMap.get(currentIntf)[0];
                            nIf = lldpMap.get(currentIntf)[1];
                        }

                        double inGb = safeParseToGbps(inRate);
                        double outGb = safeParseToGbps(outRate);
                        if (isHuaweiPhysicalOpticalInterface(currentIntf)) {

                            Str_LLDP_all += huaweiCsvRow(siteCode, ipLoopback, currentIntf, currentState,
                                    desc, nName, formatNeighborPort(nIf), bw, decimal(inGb), inTime,
                                    decimal(outGb), outTime, wavelength, distance, optical.tx(),
                                    optical.rx(), optical.warningRange(), crc, version, equipment);

                        }

                    }

                    // reset
                    currentIntf = nextHuaweiIntf;
                    currentState = getValueAfter(l, "current state :", "\\(");
                    desc = bw = distance = wavelength = "";
                    optical = new HuaweiOpticalMetrics();
                    inRate = outRate = "0";
                    inTime = outTime = "";
                    crc = "0";
                    distanceCaptured = false;
                }

                if (l.contains("Description:")) {
                    desc = l.substring(l.indexOf("Description:") + "Description:".length()).trim();
                }
                if (l.contains("Port BW:")) {
                    bw = getValueAfter(l, "Port BW:", ",").trim();

                    bw = bw.replace(",", "").trim();

                    if (bw.contains(" ")) {
                        bw = bw.split("\\s+")[0].trim();
                    }
                }

                if (l.toLowerCase().contains("wavelength")) {
                    int idx = l.toLowerCase().indexOf("wavelength:");
                    if (idx >= 0) {
                        String wavePart = l.substring(idx + "wavelength:".length()).trim();
                        if (wavePart.contains(",")) {
                            wavePart = wavePart.split(",")[0].trim();
                        }
                        wavelength = wavePart;
                    }

                    Matcher m = Pattern.compile("transmission distance[:\\s]*([0-9]+(?:\\.[0-9]+)?)\\s*(km|m)\\b", Pattern.CASE_INSENSITIVE).matcher(l);
                    if (m.find() && !distanceCaptured) {
                        distance = m.group(1).trim() + m.group(2).toLowerCase();
                        distanceCaptured = true;
                    }

                } else if (l.toLowerCase().contains("connector type")) {
                    Matcher m = Pattern.compile("transmission distance[:\\s]*([0-9]+(?:\\.[0-9]+)?)\\s*(km|m)\\b", Pattern.CASE_INSENSITIVE).matcher(l);
                    if (m.find() && !distanceCaptured) {
                        distance = m.group(1).trim() + m.group(2).toLowerCase();
                        distanceCaptured = true;
                    }
                    continue;

                } else if (l.trim().toLowerCase().startsWith("transmission distance")) {
                    if (!prevLine.toLowerCase().contains("wavelength") && !distanceCaptured) {
                        Matcher m = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*(km|m)\\b", Pattern.CASE_INSENSITIVE).matcher(l);
                        if (m.find()) {
                            distance = m.group(1).trim() + m.group(2).toLowerCase();
                            distanceCaptured = true;
                        }
                    }
                }

                optical.accept(l);

                if (l.contains("Input peak rate") && l.contains("Record time")) {
                    inRate = getSafePart(l, "Input peak rate", "bits/sec").trim();

                    int idx = l.indexOf("Record time:");
                    if (idx >= 0) {
                        String t = l.substring(idx + "Record time:".length()).trim().replaceAll(",", "");
                        t = t.replaceAll("\\+\\d{2}:\\d{2}", "").trim();
                        inTime = t;
                    }
                }

                if (l.contains("Output peak rate") && l.contains("Record time")) {
                    outRate = getSafePart(l, "Output peak rate", "bits/sec").trim();

                    int idx2 = l.indexOf("Record time:");
                    if (idx2 >= 0) {
                        String t2 = l.substring(idx2 + "Record time:".length()).trim().replaceAll(",", "");
                        t2 = t2.replaceAll("\\+\\d{2}:\\d{2}", "").trim();
                        outTime = t2;
                    }
                }

                if (l.contains("CRC:")) {
                    String val = getValueAfter(l, "CRC:", "packets").trim();
                    crc = val.replaceAll("[^0-9]", "").trim();
                }
                prevLine = l;
            }

            if (!currentIntf.isEmpty()) {
                String nName = "", nIf = "";
                if (lldpMap.containsKey(currentIntf)) {
                    nName = lldpMap.get(currentIntf)[0];
                    nIf = lldpMap.get(currentIntf)[1];
                }
                double inGb = safeParseToGbps(inRate);
                double outGb = safeParseToGbps(outRate);

                if (isHuaweiPhysicalOpticalInterface(currentIntf)) {

                    Str_LLDP_all += huaweiCsvRow(siteCode, ipLoopback, currentIntf, currentState,
                            desc, nName, formatNeighborPort(nIf), bw, decimal(inGb), inTime,
                            decimal(outGb), outTime, wavelength, distance, optical.tx(),
                            optical.rx(), optical.warningRange(), crc, version, equipment);

                }
            }

        }
        else if (path.contains("_ZTE-LLDP-Link_OPTIC_")) {

            Map<String, String[]> powerMap = new HashMap<>();
            String siteCode = "";
            String ipLoopback = "";
            String equipment = "";
            String version = "";

            try {
                String fileName = new File(path).getName();
                String part = fileName.substring(fileName.indexOf("]") + 1);
                ipLoopback = part.split("_")[0].trim();
            } catch (Exception e) {
                System.out.println("Cannot parse IP from filename: " + path);
            }

            Pattern sitePatternZTE = Pattern.compile("^(\\S+)#terminal length", Pattern.CASE_INSENSITIVE);
            for (String l : lines) {
                Matcher m = sitePatternZTE.matcher(l);
                if (m.find()) {
                    siteCode = m.group(1).trim();
                    break;
                }
            }

            for (String l : lines) {
                if (l.contains("ZTE ZXCTN Software")) {
                    Matcher m = Pattern.compile("Version:\\s*([^,]+),\\s*Release", Pattern.CASE_INSENSITIVE).matcher(l);
                    if (m.find()) {
                        version = m.group(1).trim();
                    }
                }
                if (l.startsWith("ZXCTN")) {
                    equipment = l.trim();
                }
            }
// =====================================================
// =====================================================
            Map<String, String[]> lldpMap = new LinkedHashMap<>();
            boolean inLLDP = false;

            for (int i = 0; i < lines.size(); i++) {

                String l = lines.get(i);
                if (l.contains("Local Interface") && l.contains("System Name")) {
                    inLLDP = true;
                    continue;
                }

                if (inLLDP && l.matches("(?i).+#\\s*show\\s*version.*")) {
                    inLLDP = false;
                    break;
                }

                if (!inLLDP) {
                    continue;
                }

                if (peers != null && l.trim().matches("^[A-Za-z0-9._:;-]+[>#].*")) break;
                if (l.contains("---") || l.trim().isEmpty()) {
                    continue;
                }

                String fullLine = l.trim();
                if (i + 1 < lines.size() && lines.get(i + 1).startsWith(" ")
                        && lines.get(i + 1).trim().split("\\s+").length < 6) {
                    fullLine += " " + lines.get(i + 1).trim();
                    i++;
                }

                fullLine = fullLine.replaceAll("\\s{2,}", " ").trim();
                String[] parts = fullLine.split("\\s+");
                if (parts.length < 6) {
                    continue;
                }
                String localIf = parts[0];
                String portId = "";
                String sysName = "";

// gei-0/0/0/2 NB ... GigabitEthernet 104 AYAAYA060CW
//                                  7/0/0
                if ("GigabitEthernet".equals(parts[3])
                        && parts[parts.length - 1].matches("\\d+/\\d+/\\d+")) {

                    portId = "GigabitEthernet" + parts[parts.length - 1];  // GigabitEthernet7/0/0
                    sysName = parts[parts.length - 2];                     // AYAAYA060CW

                } else if (parts[3].equals("GigabitEthernet") && parts.length == 9) {
                    portId = parts[3] + parts[7];               // GigabitEthernet0/0/11
                    sysName = parts[5] + parts[6] + parts[8];   // NMANMADN00W_S5320_WIFI1G

                } else if (parts[3].equals("GigabitEthernet") && parts.length == 8) {
                    portId = parts[3] + parts[6];               // GigabitEthernet0/0/11
                    sysName = parts[5] + parts[7];              // NMANMADN00W_S5320_WIFI1G

                } else if (parts[3].equals("port")) {
                    portId = parts[3] + parts[4];
                    sysName = parts.length > 6 ? parts[6] : "";

                } else if (parts.length == 7) {
                    portId = parts[3];
                    sysName = parts[5] + parts[6];

                } else {
                    portId = parts[3];
                    sysName = parts[5];
                }

                if (i + 1 < lines.size() && lines.get(i + 1).trim().matches("^[0-9]+$")) {
                    sysName = sysName + lines.get(i + 1).trim();
                    i++;
                }

                portId = portId.replace(" ", "");

                lldpMap.put(localIf, new String[]{sysName.trim(), portId.trim()});
                if (exportPeers != null) exportPeers.add(localIf, sysName.trim(), portId.trim());
                if (peers != null) peers.add(sysName.trim());
            }
            if (peers != null) return "";

// =====================================================
// =====================================================
            List<String> opticalLines = new ArrayList<>();
            boolean inOpticalSection = false;

            for (String l : lines) {
                if (l.contains("#show opt brief")) {
                    inOpticalSection = true;
                    continue;
                }
                if (inOpticalSection && l.matches("^\\s*\\S+#.*")) {
                    inOpticalSection = false;
                    break;
                }

                if (inOpticalSection) {
                    opticalLines.add(l);
                }
            }

            //   System.out.println("===== OPTICAL SECTION EXTRACTED =====");
            //      System.out.println("===== TOTAL OPTICAL LINES: " + opticalLines.size() + " =====");
// =====================================================
// =====================================================
            List<Map<String, String>> opticalRecords = new ArrayList<>();

            String currentPort = "";
            String bw = "", wavelength = "", warn = "", status = "", distance = "";
            String optDistance = "";
            List<Float> rxVals = new ArrayList<>();
            List<Float> txVals = new ArrayList<>();
            String pendingTxValue = null;
            boolean rxWasNa = false;
            for (int i = 0; i < opticalLines.size(); i++) {
                String l = opticalLines.get(i).trim();
                if (l.isEmpty() || l.startsWith("Interface") || l.startsWith("TxPower") || l.startsWith("02:")) {
                    continue;
                }

                if (ZTE_OPTICAL_ROW.matcher(l).find()) {

                    if (!currentPort.isEmpty()) {

                        float rxAvg = rxVals.isEmpty() ? 0f : (float) rxVals.stream().mapToDouble(Float::doubleValue).average().orElse(0);
                        float txAvg = txVals.isEmpty() ? 0f : (float) txVals.stream().mapToDouble(Float::doubleValue).average().orElse(0);

                        //   System.out.println("   Rx lanes = " + rxVals);
                        // System.out.println("   Tx lanes = " + txVals);
                        Map<String, String> rec = new LinkedHashMap<>();
                        rec.put("Port", currentPort.toLowerCase(Locale.ROOT));

                        rec.put("MaxBW", bw);
                        rec.put("Wavelength", wavelength);
                        rec.put("Distance", optDistance);

                        rec.put("RxPower", String.format(Locale.ROOT, "%.2f", rxAvg));
                        rec.put("TxPower", String.format(Locale.ROOT, "%.2f", txAvg));
                        rec.put("WarningRange", warn);
                        rec.put("Status", status);

                        opticalRecords.add(rec);

                        rxVals.clear();
                        txVals.clear();
                    }

                    // A narrow terminal may wrap the module after the port or
                    // speed. Rejoin only a module fragment, never another port.
                    while (i + 1 < opticalLines.size()) {
                        String fragment = opticalLines.get(i + 1).trim();
                        if (ZTE_OPTICAL_ROW.matcher(fragment).find()
                                || !ZTE_MODULE_CONTINUATION.matcher(fragment).find()) break;
                        l += (l.endsWith("-") ? "" : " ") + fragment;
                        i++;
                    }
                    String[] parts = l.split("\\s+");
                    currentPort = parts[0];

                    bw = "";
                    wavelength = "";
                    optDistance = "";
                    pendingTxValue = null;
                    rxWasNa = false;
                    if (parts.length > 1 && parts[1].matches("^[0-9]+G.*")) {
                        bw = parts[1].split("-")[0].replaceAll("[^0-9G]", "").trim();
                    }

                    Matcher mOpt = Pattern.compile(
                            "^(gei|xgei|xxvgei|cgei|ptp)-[0-9/]+\\s+([^\\s]+)\\s+([0-9]+nm)",
                            Pattern.CASE_INSENSITIVE
                    ).matcher(l);

                    if (mOpt.find()) {
                        String bwRaw = mOpt.group(2).trim();
                        if (bwRaw.contains("-")) {
                            bwRaw = bwRaw.split("-")[0];
                        }
                        bw = bwRaw.replaceAll("[^0-9G]", "").trim();
                        wavelength = mOpt.group(3).trim();
                    }

                    StringBuilder module = new StringBuilder(l.substring(currentPort.length()).trim());

                    warn = "";
                    status = "";
                    Matcher mNaRx = Pattern.compile("N/?A\\s*/\\s*\\[\\s*([-0-9\\.]+)\\s*[,<>]\\s*([-0-9\\.]+)\\s*\\]", Pattern.CASE_INSENSITIVE).matcher(l);
                    if (Pattern.compile("N/?A\\s*/", Pattern.CASE_INSENSITIVE).matcher(l).find()) {
                        rxWasNa = true;
                        if (rxVals.isEmpty()) {
                            rxVals.add(0f);
                        }
                    }
                    if (mNaRx.find()) {
                        warn = "[" + mNaRx.group(1).trim() + "<>" + mNaRx.group(2).trim() + "]";
                    }

                    Matcher m = Pattern.compile("([-0-9.]+)/\\[([-0-9.,]+)]").matcher(l);
                    int idx = 0;
                    while (m.find()) {
                        float val = 0f;
                        try {
                            val = Float.parseFloat(m.group(1));
                        } catch (Exception e) {
                            val = 0f;
                        }
                        if (idx % 2 == 0) {
                            rxVals.add(val);
                            if (idx == 0) warn = "[" + m.group(2).replaceAll("\\s*,\\s*", "<>") + "]";
                        } else {
                            txVals.add(val);
                        }
                        idx++;
                    }

                    if (pendingTxValue == null) {
                        Matcher tailNumWithSlash = Pattern.compile("(-?[0-9]+(?:\\.[0-9]+)?)/\\s*$").matcher(l);
                        if (tailNumWithSlash.find()) {
                            pendingTxValue = tailNumWithSlash.group(1);
                        } else {
                            Matcher tailNum = Pattern.compile("(-?[0-9]+(?:\\.[0-9]+)?)\\s*$").matcher(l);
                            if (tailNum.find()) {
                                String lastNum = tailNum.group(1);
                                try {
                                    float numVal = Float.parseFloat(lastNum);
                                    if (!rxVals.isEmpty()) {
                                        float lastRx = rxVals.get(rxVals.size() - 1);
                                        if (Math.abs(numVal - lastRx) > 0.0001f) {
                                            pendingTxValue = lastNum;
                                        }
                                    } else {
                                        pendingTxValue = lastNum;
                                    }
                                } catch (NumberFormatException ex) {
                                    // ignore
                                }
                            }
                        }
                    }

                    int j = i + 1;
                    while (j < opticalLines.size()) {
                        String next = opticalLines.get(j).trim();

                        if (next.matches("^[0-9.]+\\s+[0-9.]+$")) {
                            j++;
                            continue;
                        }

                        if (next.isEmpty()) {
                            j++;
                            continue;
                        }

                        if (ZTE_OPTICAL_ROW.matcher(next).find()) {
                            i = j - 1;
                            break;
                        }
                        module.append(' ').append(next);

                        if (pendingTxValue != null && (next.startsWith("/[") || next.startsWith("["))) {
                            String combined = pendingTxValue + (next.startsWith("/[") ? "" : "/") + next;
                            Matcher mVal2 = Pattern.compile("([-0-9.]+)/\\[([-0-9.,]+)]").matcher(combined);
                            if (mVal2.find()) {
                                float val2 = 0f;
                                try {
                                    val2 = Float.parseFloat(mVal2.group(1));
                                } catch (Exception e) {
                                    val2 = 0f;
                                }
                                txVals.add(val2);
                                if (warn.isEmpty()) {
                                    warn = "[" + mVal2.group(2).replaceAll("\\s*,\\s*", "<>") + "]";
                                }
                            }
                            pendingTxValue = null;
                        } else {
                            Matcher mVal = Pattern.compile("([-0-9.]+)/\\[([-0-9.,]+)]").matcher(next);
                            while (mVal.find()) {
                                float val = 0f;
                                try {
                                    val = Float.parseFloat(mVal.group(1));
                                } catch (Exception e) {
                                    val = 0f;
                                }

                                if (rxWasNa && txVals.isEmpty()) {
                                    txVals.add(val);
                                } else if (rxVals.size() > txVals.size()) {
                                    txVals.add(val);
                                } else {
                                    rxVals.add(val);
                                }
                                if (warn.isEmpty()) {
                                    warn = "[" + mVal.group(2).replaceAll("\\s*,\\s*", "<>") + "]";
                                }
                            }
                        }

                        if (status.isEmpty() && next.matches(".*\\s+(Normal|Abnormal|Unknown)\\s*$")) {
                            status = next.replaceAll(".*\\s+(Normal|Abnormal|Unknown)\\s*$", "$1");
                        }

                        j++;
                    }
                    optDistance = zteOpticalDistance(module.toString().trim());

                } else if (currentPort != null && l.toLowerCase().contains("unknown")) {
                    Matcher m2 = Pattern.compile("N/?A\\s*/\\s*\\[\\s*([-0-9\\.]+)\\s*[,<>]\\s*([-0-9\\.]+)\\s*\\]", Pattern.CASE_INSENSITIVE).matcher(l);
                    if (m2.find()) {
                        float rx = 0f, tx = 0f;
                        try {
                            rx = Float.parseFloat(m2.group(1));
                            tx = Float.parseFloat(m2.group(2));
                        } catch (Exception e) {
                            rx = 0f;
                            tx = 0f;
                        }
                        rxVals.add(rx);
                        txVals.add(tx);
                    }

                    if (status.isEmpty()) {
                        status = "Unknown";
                    }
                }

                if (i == opticalLines.size() - 1 && !currentPort.isEmpty() && (!rxVals.isEmpty() || !txVals.isEmpty())) {
                    float rxAvg = (float) rxVals.stream().mapToDouble(Float::doubleValue).average().orElse(0);
                    float txAvg = (float) txVals.stream().mapToDouble(Float::doubleValue).average().orElse(0);

                    Map<String, String> rec = new LinkedHashMap<>();
                    rec.put("Port", currentPort.toLowerCase(Locale.ROOT));
                    rec.put("MaxBW", bw);
                    rec.put("Wavelength", wavelength);
                    rec.put("Distance", optDistance);
                    rec.put("RxPower", String.format(Locale.ROOT, "%.2f", rxAvg));
                    rec.put("TxPower", String.format(Locale.ROOT, "%.2f", txAvg));
                    rec.put("WarningRange", warn);
                    rec.put("Status", status);
                    opticalRecords.add(rec);
                }

            }

            if (!currentPort.isEmpty() && (!rxVals.isEmpty() || !txVals.isEmpty())) {
                float rxAvg = (float) rxVals.stream().mapToDouble(Float::doubleValue).average().orElse(0);
                float txAvg = (float) txVals.stream().mapToDouble(Float::doubleValue).average().orElse(0);

                //       System.out.println("   Rx lanes = " + rxVals);
                //     System.out.println("   Tx lanes = " + txVals);
                Map<String, String> rec = new LinkedHashMap<>();
                rec.put("Port", currentPort.toLowerCase(Locale.ROOT));

                rec.put("MaxBW", bw);
                rec.put("Wavelength", wavelength);
                rec.put("Distance", optDistance);

                rec.put("RxPower", String.format(Locale.ROOT, "%.2f", rxAvg));
                rec.put("TxPower", String.format(Locale.ROOT, "%.2f", txAvg));
                if (warn != null && warn.contains(",")) {
                    warn = warn.replaceAll("\\s*,\\s*", "<>");
                }

                rec.put("WarningRange", warn);
                rec.put("Status", status);
                opticalRecords.add(rec);
            }

            /*     System.out.println("===== PARSED ZTE OPTICAL RECORDS =====");
            for (Map<String, String> o : opticalRecords) {
                System.out.printf("%-15s | BW=%-4s | WL=%-7s | Rx=%-6s | Tx=%-6s | Range=%-15s | %-10s%n",
                        o.get("Port"), o.get("MaxBW"), o.get("Wavelength"),
                        o.get("RxPower"), o.get("TxPower"),
                        o.get("WarningRange"), o.get("Status"));
            }
            System.out.println("===== TOTAL OPTICAL PORTS: " + opticalRecords.size() + " =====");*/
            // =====================================================
// =====================================================
            List<String> interfaceLines = new ArrayList<>();
            boolean inInterface = false;

            for (String l : lines) {
                if (l.contains("#show interface")) {
                    inInterface = true;
                    continue;
                }
                if (l.contains("#quit")) {
                    inInterface = false;
                    break;
                }

                if (inInterface) {
                    interfaceLines.add(l);
                }
            }

            // System.out.println("===== INTERFACE SECTION EXTRACTED =====");
            /*for (String s : interfaceLines) {
    System.out.println(s);
}*/
            //    System.out.println("===== TOTAL INTERFACE LINES: " + interfaceLines.size() + " =====");
// =====================================================
// =====================================================
            List<Map<String, String>> intfRecords = new ArrayList<>();
            String currentPort_if = "", desc_if = "", oper_if = "", crc_if = "", bandwidth_if = "";
            double inPeakGbps_if = 0, outPeakGbps_if = 0;
            String inTime_if = "", outTime_if = "";

            for (int i = 0; i < interfaceLines.size(); i++) {
                String l = interfaceLines.get(i).trim();

                String nextZteIntf = getZteInterfaceName(l);
                if (!nextZteIntf.isEmpty()) {
                    if (isZtePhysicalOpticalInterface(currentPort_if)) {
                        Map<String, String> rec = new LinkedHashMap<>();
                        rec.put("Port", currentPort_if.trim().toLowerCase().replaceAll("\\s+", ""));

                        rec.put("Description", desc_if);
                        rec.put("Oper", oper_if);
                        rec.put("CRC", crc_if);
                        rec.put("Bandwidth", bandwidth_if);
                        rec.put("InPeak(G)", String.format(Locale.ROOT, "%.6f", inPeakGbps_if));
                        rec.put("OutPeak(G)", String.format(Locale.ROOT, "%.6f", outPeakGbps_if));
                        rec.put("InTime(TH)", inTime_if);
                        rec.put("OutTime(TH)", outTime_if);
                        intfRecords.add(rec);
                    }

                    currentPort_if = nextZteIntf.toLowerCase().replaceAll("\\s+", "");

                    oper_if = l.replaceAll(".*is\\s+([^,]+),.*", "$1").trim();
                    desc_if = crc_if = bandwidth_if = "";
                    inPeakGbps_if = outPeakGbps_if = 0;
                    inTime_if = outTime_if = "";
                    continue;
                }

                if (currentPort_if.isEmpty() || !currentPort_if.toLowerCase().contains("gei")) {
                    continue;
                }

                Matcher interfaceBw = ZTE_INTERFACE_BANDWIDTH.matcher(l);
                if (interfaceBw.find() && Double.parseDouble(interfaceBw.group(1)) > 0.0d) {
                    String unit = interfaceBw.group(2).toUpperCase(java.util.Locale.ROOT);
                    bandwidth_if = interfaceBw.group(1) + ("K".equals(unit) ? "Kbps" : unit);
                }

                if (l.startsWith("Description:")) {
                    desc_if = l.substring("Description:".length()).trim();

                    if (desc_if.startsWith("\"") && !desc_if.endsWith("\"")) {
                        StringBuilder fullDesc = new StringBuilder(desc_if);
                        int j = i + 1;
                        while (j < interfaceLines.size()) {
                            String nextLine = interfaceLines.get(j).trim();
                            fullDesc.append(" ").append(nextLine);
                            if (nextLine.endsWith("\"")) {
                                i = j;
                                break;
                            }
                            if (nextLine.matches("^(Line protocol|detected status|Last line|Input|Output|CRC|Speed|Port|IPv[46]).*")) {
                                break;
                            }
                            j++;
                        }
                        desc_if = fullDesc.toString().trim();
                    }

                    desc_if = desc_if.replaceAll("^\"|\"$", "").trim();

                    desc_if = desc_if.replaceAll("\\s+(Line protocol|detected status|Last line).*", "").trim();
                }

                if (l.contains("In_CRC_ERROR")) {
                    Matcher m = Pattern.compile("In_CRC_ERROR\\s+([0-9]+)").matcher(l);
                    if (m.find()) {
                        crc_if = m.group(1);
                    }
                }

                if (l.contains("Input") && l.contains("peak time")) {
                    Matcher m = Pattern.compile("Input\\s*:\\s*([0-9]+)\\s*bit/s.*?peak time\\s*([0-9\\-: ]+)").matcher(l);
                    if (m.find()) {
                        inPeakGbps_if = Double.parseDouble(m.group(1)) / 1_000_000_000.0;
                        inTime_if = convertToThaiTime(m.group(2));
                    }
                }

                if (l.contains("Output") && l.contains("peak time")) {
                    Matcher m = Pattern.compile("Output\\s*:\\s*([0-9]+)\\s*bit/s.*?peak time\\s*([0-9\\-: ]+)").matcher(l);
                    if (m.find()) {
                        outPeakGbps_if = Double.parseDouble(m.group(1)) / 1_000_000_000.0;
                        outTime_if = convertToThaiTime(m.group(2));
                    }
                }
            }

            if (isZtePhysicalOpticalInterface(currentPort_if)) {
                Map<String, String> rec = new LinkedHashMap<>();
                rec.put("Port", currentPort_if);
                rec.put("Description", desc_if);
                rec.put("Oper", oper_if);
                rec.put("CRC", crc_if);
                rec.put("Bandwidth", bandwidth_if);
                rec.put("InPeak(G)", String.format(Locale.ROOT, "%.6f", inPeakGbps_if));
                rec.put("OutPeak(G)", String.format(Locale.ROOT, "%.6f", outPeakGbps_if));
                rec.put("InTime(TH)", inTime_if);
                rec.put("OutTime(TH)", outTime_if);
                intfRecords.add(rec);
            }

            //     System.out.println("===== PARSED ZTE INTERFACE (PORT NAME CONTAINS 'gei') =====");
            /*for (Map<String, String> r : intfRecords) {
    System.out.printf("%-15s | %-45s | Oper=%-12s | CRC=%-6s | In=%.6fG @ %s | Out=%.6fG @ %s%n",
            r.get("Port"), r.get("Description"), r.get("Oper"), r.get("CRC"),
            Double.parseDouble(r.get("InPeak(G)")), r.get("InTime(TH)"),
            Double.parseDouble(r.get("OutPeak(G)")), r.get("OutTime(TH)"));
}*/
            //       System.out.println("===== TOTAL PORTS (CONTAINING 'gei'): " + intfRecords.size() + " =====");
// =====================================================
// =====================================================
            Set<String> allGeiPorts = new LinkedHashSet<>();

            for (Map<String, String> o : opticalRecords) {
                if (isZtePhysicalOpticalInterface(o.get("Port"))) {
                    allGeiPorts.add(o.get("Port"));
                }
            }
            for (Map<String, String> iRec : intfRecords) {
                if (isZtePhysicalOpticalInterface(iRec.get("Port"))) {
                    allGeiPorts.add(iRec.get("Port"));
                }
            }
            for (String p : lldpMap.keySet()) {
                if (isZtePhysicalOpticalInterface(p)) {
                    allGeiPorts.add(p);
                }
            }

// =====================================================
// =====================================================
            for (String port : allGeiPorts) {

                // ====== Optical ======
                Map<String, String> opticRec = null;
                for (Map<String, String> o : opticalRecords) {
                    String optPort = o.get("Port");
                    if (optPort == null || port == null) {
                        continue;
                    }

                    if (optPort.equalsIgnoreCase(port)) {
                        opticRec = o;
                        break;
                    }

                }

                // ====== Interface ======
                Map<String, String> intfRec = null;
                for (Map<String, String> iRec : intfRecords) {
                    if (iRec.get("Port") != null
                            && iRec.get("Port").equalsIgnoreCase(port)) {
                        intfRec = iRec;
                        break;
                    }
                }

                // ====== LLDP ======
                String neighName = "";
                String neighIf = "";
                if (lldpMap.containsKey(port)) {
                    neighName = lldpMap.get(port)[0];
                    neighIf = lldpMap.get(port)[1];
                }

                // ====== Optical Fields ======
                String bwOptic = opticRec != null ? opticRec.getOrDefault("MaxBW", "") : "";
                if (bwOptic.contains("-")) {
                    bwOptic = bwOptic.split("-")[0];
                }
                bwOptic = bwOptic.replaceAll("[^0-9G]", "").trim();
                // The optical type describes the module, not the running port.
                // A 6G-labelled module can be used on a port reporting BW 10 Gbit/s.
                // Keep optical fallback only for older logs without interface BW.
                String interfaceBandwidth = intfRec != null ? intfRec.getOrDefault("Bandwidth", "") : "";
                if (!interfaceBandwidth.isEmpty()) bwOptic = interfaceBandwidth;

                String wl = opticRec != null ? opticRec.getOrDefault("Wavelength", "") : "";
                String distanceOpt = opticRec != null ? opticRec.getOrDefault("Distance", "") : "";
                String rx = opticRec != null ? opticRec.getOrDefault("RxPower", "") : "";
                String tx = opticRec != null ? opticRec.getOrDefault("TxPower", "") : "";
                String warnOptic = opticRec != null ? opticRec.getOrDefault("WarningRange", "") : "";
                String statusOptic = opticRec != null ? opticRec.getOrDefault("Status", "") : "";

                // ====== Interface Fields ======
                String desc = intfRec != null ? intfRec.getOrDefault("Description", "") : "";
                String oper = intfRec != null ? intfRec.getOrDefault("Oper", "") : "";
                String crc = intfRec != null ? intfRec.getOrDefault("CRC", "") : "";
                String inPeak = intfRec != null ? intfRec.getOrDefault("InPeak(G)", "0") : "0";
                String outPeak = intfRec != null ? intfRec.getOrDefault("OutPeak(G)", "0") : "0";
                String inTime = intfRec != null ? intfRec.getOrDefault("InTime(TH)", "") : "";
                String outTime = intfRec != null ? intfRec.getOrDefault("OutTime(TH)", "") : "";

                if (partial.isPartial() && partial.missingCommands().contains("show interface")) {
                    oper = "UNKNOWN";
                    inPeak = "";
                    outPeak = "";
                }

                Str_LLDP_all += csvSafe(siteCode) + "," + csvSafe(ipLoopback) + "," + csvSafe(port) + ","
                        + csvSafe(oper) + "," + csvSafe(desc) + "," + csvSafe(neighName) + ","
                        + csvSafe(formatNeighborPort(neighIf)) + "," + csvSafe(bwOptic) + ","
                        + csvSafe(inPeak) + "," + csvSafe(inTime) + ","
                        + csvSafe(outPeak) + "," + csvSafe(outTime) + ","
                        + csvSafe(wl) + "," + csvSafe(distanceOpt) + ","
                        + csvSafe(tx) + "," + csvSafe(rx) + "," + csvSafe(warnOptic) + ","
                        + csvSafe(crc) + "," + csvSafe(version) + "," + csvSafe(equipment) + "\n";
            }

        }
        else if (path.contains("_N-LLDP-Link_OPTIC_")) {

            String siteCode = "", ipLoopback = "", version = "", equipment = "";
            String currentPort = "", currentState = "", desc = "";
            String bw = "", wavelength = "", rxPower = "", txPower = "", warn = "", crc = "0";

            try {
                String fileName = new File(path).getName();
                String part = fileName.substring(fileName.indexOf("]") + 1);
                ipLoopback = part.split("_")[0].trim();
            } catch (Exception e) {
                System.out.println("Cannot parse IP from filename: " + path);
            }

            // Nokia prompts may be "#environment" or "# environment".
            Pattern nokiaPromptSitePattern = Pattern.compile("^[AB]\\s*:\\s*(.*?)#\\s*environment\\b", Pattern.CASE_INSENSITIVE);
            Pattern nokiaNameSitePattern = Pattern.compile("^\\s*Name\\s*:\\s*(\\S.*)$", Pattern.CASE_INSENSITIVE);
            for (String l : lines) {
                Matcher m = nokiaPromptSitePattern.matcher(l);
                if (m.find()) {
                    siteCode = m.group(1).trim();
                    break;
                }
            }
            if (siteCode.isEmpty()) {
                for (String l : lines) {
                    Matcher m = nokiaNameSitePattern.matcher(l);
                    if (m.find()) {
                        siteCode = m.group(1).trim();
                        break;
                    }
                }
            }
            if (siteCode.isEmpty()) {
                try {
                    String fileName = new File(path).getName();
                    String part = fileName.substring(fileName.indexOf("]") + 1);
                    String[] fileParts = part.split("_");
                    if (fileParts.length > 1) {
                        siteCode = fileParts[1].trim();
                    }
                } catch (Exception e) {
                    // Keep blank if the filename does not follow the expected Nokia pattern.
                }
            }

            for (String l : lines) {
                if (l.contains("  Type                              :")) {
                    equipment = l.split(": ")[1];
                }
                if (version.isEmpty() && l.contains("TiMOS")) {
                    Matcher mVer = Pattern.compile("(TiMOS-[A-Z]-[0-9\\.R]+)", Pattern.CASE_INSENSITIVE).matcher(l);
                    if (mVer.find()) {
                        version = mVer.group(1).trim();
                    }
                }
            }
            List<Map<String, String>> lldpRecords = new ArrayList<>();

            boolean inPeerBlock = false;
            String peerPort = "";
            String remotePeerIndex = "";
            String timestamp = "";
            String chassisId = "";
            String portId = "";
            String portDesc = "";
            String sysName = "";
            String sysDesc = "";
            StringBuilder sysDescBlock = new StringBuilder();

            for (int i = 0; i < lines.size(); i++) {
                String l = lines.get(i).trim();

                boolean nextPort = l.matches("(?i).*ethernet\\s+lldp\\s+remote-info.*");
                if (exportPeers != null && inPeerBlock && (nextPort || l.startsWith("Remote Peer Index"))) {
                    exportPeers.add(formatInterface(peerPort), sysName, cleanNokiaNeighborPort(portId, portDesc));
                    if (!nextPort) portId = portDesc = sysName = "";
                }
                if (nextPort) {

                    //               System.out.println(l);
                    if (inPeerBlock && !peerPort.isEmpty()) {
                        Map<String, String> rec = new LinkedHashMap<>();
                        rec.put("SiteCode", siteCode);
                        rec.put("IP", ipLoopback);
                        rec.put("Port", peerPort);
                        rec.put("RemotePeerIndex", remotePeerIndex);
                        rec.put("Timestamp", timestamp);
                        rec.put("ChassisId", chassisId);
                        rec.put("PortId", portId);
                        rec.put("PortDescription", portDesc);
                        rec.put("SystemName", sysName);
                        rec.put("SystemDescription", sysDescBlock.toString());
                        rec.put("Version", version);
                        rec.put("Equipment", equipment);
                        lldpRecords.add(rec);
                    }

                    inPeerBlock = true;
                    peerPort = "";
                    Matcher portMatcher = Pattern.compile("\\b[0-9]+/[0-9]+/[A-Za-z0-9/]+\\b").matcher(l);
                    if (portMatcher.find()) {
                        peerPort = portMatcher.group().trim();
                    }

                    remotePeerIndex = timestamp = chassisId = portId = portDesc = sysName = sysDesc = "";
                    sysDescBlock.setLength(0);
                    continue;
                }

                if (!inPeerBlock) {
                    continue;
                }

                if (l.startsWith("Remote Peer Index")) {
                    Matcher m = Pattern.compile("Remote Peer Index\\s+(\\S+)\\s+at timestamp\\s+(.+?):").matcher(l);
                    if (m.find()) {
                        remotePeerIndex = m.group(1).trim();
                        timestamp = m.group(2).trim();
                    }
                } else if (l.startsWith("Chassis Id")) {
                    chassisId = l.split("Chassis Id")[1].trim();
                } else if (l.startsWith("Port Id")) {
                    portId = extractNokiaPortId(lines, i);
                } else if (l.startsWith("Port Description")) {
                    StringBuilder descBlock = new StringBuilder(l);
                    int j = i + 1;
                    while (j < lines.size()) {
                        String next = lines.get(j).trim();
                        if (next.isEmpty() || next.startsWith("System Name") || next.startsWith("System Description")
                                || next.startsWith("Remote Peer Index")) {
                            break;
                        }
                        appendNokiaWrappedText(descBlock, next);
                        j++;
                    }
                    String descText = descBlock.toString();
                    if (descText.contains(":")) {
                        descText = descText.substring(descText.indexOf(":") + 1);
                    }
                    portDesc = descText.replace("\"", "").replaceAll("\\s+", " ").trim();
                } else if (l.startsWith("System Name")) {
                    sysName = l.split(":", 2)[1].trim();
                } else if (l.startsWith("System Description")) {
                    sysDescBlock.setLength(0);
                    sysDescBlock.append(l.split(":", 2)[1].trim());
                    int j = i + 1;
                    while (j < lines.size()) {
                        String next = lines.get(j).trim();
                        if (next.isEmpty() || next.startsWith("Age") || next.startsWith("Remote Peer Index")) {
                            break;
                        }
                        sysDescBlock.append(" ").append(next);
                        j++;
                    }
                    sysDesc = sysDescBlock.toString().replaceAll("\\s+", " ").trim();
                }
            }

            if (inPeerBlock && !peerPort.isEmpty()) {
                if (exportPeers != null)
                    exportPeers.add(formatInterface(peerPort), sysName, cleanNokiaNeighborPort(portId, portDesc));
                Map<String, String> rec = new LinkedHashMap<>();
                rec.put("SiteCode", siteCode);
                rec.put("IP", ipLoopback);
                rec.put("Port", peerPort);
                rec.put("RemotePeerIndex", remotePeerIndex);
                rec.put("Timestamp", timestamp);
                rec.put("ChassisId", chassisId);
                rec.put("PortId", portId);
                rec.put("PortDescription", portDesc);
                rec.put("SystemName", sysName);
                rec.put("SystemDescription", sysDescBlock.toString());
                rec.put("Version", version);
                rec.put("Equipment", equipment);
                lldpRecords.add(rec);
            }

            List<Map<String, String>> opticalRecords = new ArrayList<>();

            NokiaOpticalMetrics optics = new NokiaOpticalMetrics();
            boolean inShowPort = false;
            String portName = "";
            String description = "";
            String operSpeed = "";
            String adminState = "";
            String operState = "";
            String opticalCompliance = "";
            String linkLength = "";
            String serialNo = "";
            String partNo = "";
            String modelNo = "";
            String fcsErrors = "";

            for (int i = 0; i < lines.size(); i++) {
                String l = lines.get(i).trim();

                if ((l.toLowerCase().contains("show port") || l.toLowerCase().contains("logout")) && inShowPort) {
                    if (!portName.isEmpty()) {
                        Map<String, String> rec = new LinkedHashMap<>();
                        rec.put("SiteCode", siteCode);
                        rec.put("IP", ipLoopback);
                        rec.put("Port", portName);
                        rec.put("Description", description);
                        rec.put("AdminState", adminState);
                        rec.put("OperState", operState);
                        rec.put("Speed", operSpeed);
                        rec.put("Wavelength", optics.wavelength());
                        rec.put("OpticalCompliance", opticalCompliance);
                        rec.put("Length", linkLength);
                        rec.put("RxPower", optics.rx());
                        rec.put("RxLowWarm", optics.lowWarn());
                        rec.put("TxPower", optics.tx());
                        rec.put("SerialNo", serialNo);
                        rec.put("PartNo", partNo);
                        rec.put("ModelNo", modelNo);
                        rec.put("Version", version);
                        rec.put("Equipment", equipment);
                        rec.put("FcsErrors", fcsErrors);
                        opticalRecords.add(rec);
                    }

                    inShowPort = false;
                    portName = description = operSpeed = adminState = operState
                            = opticalCompliance = linkLength = serialNo = partNo = modelNo = "";
                    optics = new NokiaOpticalMetrics();
                }

                if (!inShowPort && l.startsWith("Description")) {
                    StringBuilder descBlock = new StringBuilder();
                    if (l.contains(":")) {
                        descBlock.append(l.split(":", 2)[1].trim());
                    }

                    int j = i + 1;
                    while (j < lines.size()) {
                        String next = lines.get(j).trim();

                        if (next.startsWith("Interface")) {
                            inShowPort = true;
                            description = descBlock.toString()
                                    .replace("\"", "")
                                    .replaceAll("\\s+", " ")
                                    .trim();
                            i = j - 1;
                            break;
                        }

                        if (next.isEmpty()
                                || next.startsWith("===")
                                || next.startsWith("B:")
                                || next.contains("# show port")
                                || next.toLowerCase().contains("logout")) {
                            break;
                        }

                        appendNokiaWrappedText(descBlock, next);
                        j++;
                    }

                    if (inShowPort) {
                        continue;
                    }
                }

                if (!inShowPort) {
                    continue;
                }

                optics.accept(l);
                if (l.startsWith("Interface")) {
                    Matcher m = Pattern.compile("Interface\\s*:\\s*([^\\s]+)").matcher(l);
                    if (m.find()) {
                        portName = m.group(1).trim();
                    }
                    Matcher s = Pattern.compile("Oper Speed\\s*:\\s*([^\\s]+\\s*Gbps)").matcher(l);
                    if (s.find()) {
                        operSpeed = s.group(1).trim();
                    }
                } else if (l.startsWith("Admin State") || l.startsWith("Admin Status")
                        || l.startsWith("Oper State") || l.startsWith("Oper Status")) {
                    // GNSS ports put Admin Status and Oper Status on the same line.
                    Matcher m = Pattern.compile("\\bAdmin (?:State|Status)\\s*:\\s*(\\S+)").matcher(l);
                    if (m.find()) {
                        adminState = m.group(1).trim();
                    }
                    Matcher oper = Pattern.compile("\\bOper (?:State|Status)\\s*:\\s*([A-Za-z]+)").matcher(l);
                    if (oper.find()) {
                        operState = oper.group(1).trim();
                    }
                } else if (l.startsWith("Optical Compliance")) {
                    opticalCompliance = l.split(":", 2)[1].trim();
                } else if (l.startsWith("Link Length support")) {
                    String val = l.split(":", 2)[1].trim();
                    Matcher m = Pattern.compile("([0-9]+\\s*km)", Pattern.CASE_INSENSITIVE).matcher(val);
                    if (m.find()) {
                        linkLength = m.group(1).replaceAll("\\s+", "");
                    } else {
                        linkLength = "";
                    }
                } else if (l.startsWith("Serial Number")) {
                    serialNo = l.split(":", 2)[1].trim();
                } else if (l.startsWith("Part Number")) {
                    partNo = l.split(":", 2)[1].trim();
                } else if (l.startsWith("Model Number")) {
                    modelNo = l.split(":", 2)[1].trim();
                } else if (l.contains("FCS Errors")) {
                    Matcher m = Pattern.compile("FCS Errors\\s*:\\s*([0-9]+)", Pattern.CASE_INSENSITIVE).matcher(l);
                    if (m.find()) {
                        fcsErrors = m.group(1).trim();
                    }
                }

            }

            if (inShowPort && !portName.isEmpty()) {
                Map<String, String> rec = new LinkedHashMap<>();
                rec.put("SiteCode", siteCode);
                rec.put("IP", ipLoopback);
                rec.put("Port", portName);
                rec.put("Description", description);
                rec.put("AdminState", adminState);
                rec.put("OperState", operState);
                rec.put("Speed", operSpeed);
                rec.put("Wavelength", optics.wavelength());
                rec.put("OpticalCompliance", opticalCompliance);
                rec.put("Length", linkLength);
                rec.put("RxPower", optics.rx());
                rec.put("RxLowWarm", optics.lowWarn());
                rec.put("TxPower", optics.tx());
                rec.put("SerialNo", serialNo);
                rec.put("PartNo", partNo);
                rec.put("ModelNo", modelNo);
                rec.put("Version", version);
                rec.put("Equipment", equipment);
                rec.put("FcsErrors", fcsErrors);
                opticalRecords.add(rec);
            }

            //   for (Map<String, String> rec : opticalRecords) {
            //       System.out.println(rec);
            //    }
            //     for (int i = 0; i < opticalRecords.size(); i++) {
            //           System.out.println(opticalRecords.get(i));
            //  }
            // =====================================================
// =====================================================
            for (Map<String, String> lldp : lldpRecords) {
                String lp = lldp.getOrDefault("Port", "");
                String site = lldp.getOrDefault("SiteCode", "");
                String ip = lldp.getOrDefault("IP", "");
                String neighName = lldp.getOrDefault("SystemName", "");
                String neighIf = lldp.getOrDefault("PortId", "");
                String neighPortDesc = lldp.getOrDefault("PortDescription", "");
                String ver2 = lldp.getOrDefault("Version", "");
                String eq2 = lldp.getOrDefault("Equipment", "");

                Map<String, String> opticRec = null;
                for (Map<String, String> o : opticalRecords) {
                    String portVal = o.get("Port");
                    if (portVal != null && portVal.equalsIgnoreCase(lp)) {
                        opticRec = o;
                        break;
                    }
                }

                String specialBasePort = "";
                if (opticRec == null && lp.matches(".+/[0-9]+$")) {
                    specialBasePort = lp.replaceAll("/[0-9]+$", "");
                    for (Map<String, String> o : opticalRecords) {
                        String portVal = o.get("Port");
                        if (portVal != null && portVal.equalsIgnoreCase(specialBasePort)) {
                            opticRec = o;
                            break;
                        }
                    }
                    if (opticRec != null) {
                        System.out.printf("LLDP Port %-15s uses Optical %-15s%n", lp, specialBasePort);
                    }
                }

                String bw2 = "", wavelength2 = "", length2 = "", rx2 = "", tx2 = "", rxLow2 = "", fcs2 = "", state2 = "", desc2 = "";

                if (opticRec != null) {
                    bw2 = opticRec.getOrDefault("Speed", "");
                    wavelength2 = opticRec.getOrDefault("Wavelength", "");
                    length2 = opticRec.getOrDefault("Length", "");
                    rx2 = opticRec.getOrDefault("RxPower", "");
                    tx2 = opticRec.getOrDefault("TxPower", "");
                    rxLow2 = opticRec.getOrDefault("RxLowWarm", "");
                    fcs2 = opticRec.getOrDefault("FcsErrors", "");
                    desc2 = cleanNokiaShowPortDescription(opticRec.getOrDefault("Description", ""));
                    state2 = opticRec.getOrDefault("OperState", "");
                }

                if (desc2 != null) {
                    desc2 = desc2.trim();
                }
                if ((wavelength2.isEmpty() || tx2.isEmpty() || rx2.isEmpty() || rxLow2.isEmpty() || length2.isEmpty())
                        && lp.matches(".+/[0-9]+$")) {

                    String parentPort = lp.replaceAll("/[0-9]+$", "");
                    for (Map<String, String> o : opticalRecords) {
                        String portVal = o.get("Port");
                        if (portVal != null && portVal.equalsIgnoreCase(parentPort)) {

                            if (wavelength2.isEmpty()) {
                                wavelength2 = o.getOrDefault("Wavelength", "");
                            }
                            if (length2.isEmpty()) {
                                length2 = o.getOrDefault("Length", "");
                            }
                            if (tx2.isEmpty()) {
                                tx2 = o.getOrDefault("TxPower", "");
                            }
                            if (rx2.isEmpty()) {
                                rx2 = o.getOrDefault("RxPower", "");
                            }
                            if (rxLow2.isEmpty()) {
                                rxLow2 = o.getOrDefault("RxLowWarm", "");
                            }

                            break;
                        }
                    }
                }

                String displayPort = formatInterface(lp);

                Str_LLDP_all += csvSafe(site) + "," + csvSafe(ip) + "," + csvSafe(displayPort) + "," + csvSafe(state2) + "," + csvSafe(desc2) + ","
                        + csvSafe(neighName) + "," + csvSafe(formatNeighborPort(cleanNokiaNeighborPort(neighIf, neighPortDesc))) + "," + csvSafe(bw2) + ","
                        + "0.00," + "" + "," + "0.00," + "" + ","
                        + csvSafe(wavelength2) + "," + csvSafe(length2) + "," + csvSafe(tx2) + "," + csvSafe(rx2) + "," + csvSafe(rxLow2) + ","
                        + csvSafe(fcs2) + "," + csvSafe(ver2) + "," + csvSafe(eq2) + "\n";
            }

        }

        if (path.contains("LLDP")) {
            System.out.println("Done " + path);
        }
        // System.out.println(Str_LLDP_all);
        return Str_LLDP_all;

    }

    // ===== Utility Methods =====
    // The peer Port ID may be free text such as "PCI-E Slot 1, Port 2".
    // Escape the entire field set before any live or file consumer parses it.
    private static String huaweiCsvRow(String... fields) {
        for (int i = 0; i < fields.length; i++) fields[i] = csvSafe(fields[i]);
        return String.join(",", fields) + "\n";
    }

    private static String decimal(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static void recordHuaweiPeer(Map<String, String[]> peers, String local, String name,
                                         String port, boolean singlePeer, ExportPeers exportPeers) {
        if (local == null || name == null) return;
        if (!name.isEmpty() && port != null && !port.isEmpty()) {
            if (exportPeers != null) exportPeers.add(local, name, port);
            peers.put(local, new String[]{name, port});
        } else if (singlePeer) {
            // Single peers can have a missing name or ID. Retain the known field.
            peers.putIfAbsent(local, new String[]{name, port == null ? "" : port});
        }
    }

    private static String getHuaweiInterfaceName(String line) {
        if (line == null) {
            return "";
        }
        Matcher matcher = Pattern.compile("^\\s*(\\S+)\\s+current\\s+state\\s*:", Pattern.CASE_INSENSITIVE).matcher(line);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        return "";
    }

    private static boolean isHuaweiPhysicalOpticalInterface(String iface) {
        if (iface == null) {
            return false;
        }
        String value = iface.trim();
        if (value.isEmpty()
                || value.contains(".")
                || value.equalsIgnoreCase("GigabitEthernet0/0/0")) {
            return false;
        }
        // Keep legacy forms, add the optical names also supported in Live.
        // Plain Ethernet management ports are intentionally excluded.
        return value.matches("^(GE|GigabitEthernet|100GE|[0-9]+\\|100GE).*")
                || (HuaweiLivePort.isPhysicalPort(value)
                    && !value.regionMatches(true, 0, "Ethernet", 0, 8));
    }

    private static String getZteInterfaceName(String line) {
        if (line == null) {
            return "";
        }
        Matcher matcher = Pattern.compile("^\\s*(\\S+)\\s+is\\s+.*,\\s*ifindex\\s*:.*", Pattern.CASE_INSENSITIVE).matcher(line);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        return "";
    }

    private static boolean isZtePhysicalOpticalInterface(String iface) {
        if (iface == null) {
            return false;
        }
        String value = iface.trim().toLowerCase();
        if (value.isEmpty() || value.contains(".")) {
            return false;
        }
        return value.matches("^(gei|xgei|xxvgei|cgei)-[0-9/]+$");
    }

    private static double safeParseToGbps(String str) {
        if (str == null) {
            return 0.0;
        }
        str = str.replaceAll("[^0-9]", "").trim();
        if (str.isEmpty()) {
            return 0.0;
        }
        try {
            double bits = Double.parseDouble(str);
            return bits / 1_000_000_000.0;
        } catch (Exception e) {
            return 0.0;
        }
    }

    private static String getValueAfter(String line, String key, String delimiter) {
        if (line == null || !line.contains(key)) {
            return "";
        }
        try {
            String[] part = line.split(key, 2);
            String[] sub = part[1].split(delimiter);
            return sub[0].trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static String getSafePart(String line, String keyword, String endToken) {
        if (line == null || !line.contains(keyword)) {
            return "";
        }
        try {
            String[] parts = line.split(keyword, 2);
            String[] endSplit = parts[1].split(endToken);
            return endSplit[0].trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static String formatNeighborPort(String port) {
        if (port == null || port.isEmpty()) {
            return "";
        }
        if (port.matches("^[0-9:/]+$")) {
            return "'" + port;
        }
        return port;
    }


    private static String cleanNokiaShowPortDescription(String desc) {
        if (desc == null) {
            return "";
        }
        String value = desc.trim();

        // 1/1/26, 10-Gig Ethernet, To_CPE-...
        if (value.contains(",")) {
            String[] parts = value.split(",", 3);
            if (parts.length >= 3) {
                value = parts[2].trim();
            }
        }

        return value.replace("\"", "").trim();
    }

    static void appendNokiaWrappedText(StringBuilder target, String continuation) {
        if (target == null || continuation == null) {
            return;
        }

        String next = continuation.trim();
        if (next.isEmpty()) {
            return;
        }
        if (target.length() == 0) {
            target.append(next);
            return;
        }

        char previous = target.charAt(target.length() - 1);
        char first = next.charAt(0);
        if (!isNokiaWrappedTokenBoundary(previous, first)) {
            target.append(' ');
        }
        target.append(next);
    }

    private static boolean isNokiaWrappedTokenBoundary(char previous, char first) {
        return ".-_/:([".indexOf(previous) >= 0
                || ".-_/:,)]".indexOf(first) >= 0;
    }

    static String extractNokiaPortId(List<String> lines, int portIdLineIndex) {
        if (lines == null || portIdLineIndex < 0 || portIdLineIndex >= lines.size()) {
            return "";
        }

        StringBuilder valueBlock = new StringBuilder();
        for (int i = portIdLineIndex; i < lines.size(); i++) {
            String line = lines.get(i) == null ? "" : lines.get(i).trim();
            if (i > portIdLineIndex && isNokiaPortIdBoundary(line)) {
                break;
            }

            String value = line;
            if (i == portIdLineIndex) {
                int colon = line.indexOf(':');
                value = colon >= 0 ? line.substring(colon + 1).trim() : "";
            }
            if (!value.isEmpty()) {
                if (valueBlock.length() > 0) {
                    valueBlock.append(' ');
                }
                valueBlock.append(value);
            }
        }

        String block = valueBlock.toString().trim();
        Matcher quotedValue = Pattern.compile("\"([^\"]+)\"").matcher(block);
        String decodedDisplayValue = "";
        while (quotedValue.find()) {
            decodedDisplayValue = quotedValue.group(1).trim();
        }
        if (!decodedDisplayValue.isEmpty()) {
            return decodedDisplayValue;
        }

        String decodedHexValue = decodeNokiaHexPortId(block);
        if (!decodedHexValue.isEmpty()) {
            return decodedHexValue;
        }

        return block.replace("\"", "").trim();
    }

    private static boolean isNokiaPortIdBoundary(String line) {
        return line.isEmpty()
                || line.startsWith("Port Description")
                || line.startsWith("System Name")
                || line.startsWith("System Description")
                || line.startsWith("Age")
                || line.startsWith("Remote Peer Index")
                || line.startsWith("PortId Subtype")
                || line.startsWith("Chassis Id")
                || line.startsWith("Supported Caps")
                || line.startsWith("Enabled Caps")
                || line.startsWith("---")
                || line.startsWith("===");
    }

    private static String decodeNokiaHexPortId(String value) {
        String compact = value == null ? "" : value.replaceAll("\\s+", "");
        if (!compact.matches("(?i)(?:[0-9a-f]{2}:)+[0-9a-f]{2}")) {
            return "";
        }

        StringBuilder decoded = new StringBuilder();
        String[] octets = compact.split(":");
        for (String octet : octets) {
            int codePoint;
            try {
                codePoint = Integer.parseInt(octet, 16);
            } catch (NumberFormatException ex) {
                return "";
            }
            if (codePoint < 0x20 || codePoint > 0x7e) {
                return "";
            }
            decoded.append((char) codePoint);
        }
        return decoded.toString().trim();
    }

    static String cleanNokiaNeighborPort(String portId, String portDescription) {
        String value = portId == null ? "" : portId.trim();

        // A Nokia peer may advertise a literal PCI-E port ID. Its comma
        // belongs to the ID, unlike the suffix in "1/1/24, 1-Gig Ethernet".
        if (value.contains(",") && !value.matches("(?i)PCI-E\\s+Slot\\s+\\d+,\\s*Port\\s+\\d+\\*?")) {
            value = value.split(",", 2)[0].trim();
        }
        return value.replace("*", "").replace("\"", "").trim();
    }

    private static String csvSafe(String value) {
    if (value == null) {
        return "";
    }

    String v = value.replace("\"", "\"\"");

    if (v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")) {
        return "\"" + v + "\"";
    }
    return v;
}

    private static String formatInterface(String iface) {
        if (iface == null || iface.isEmpty()) {
            return "";
        }
        if (iface.matches("^[0-9/:]+$")) {
            return "'" + iface;
        }
        return iface;
    }

    private static String convertToThaiTime(String utcTime) {
        try {
            java.time.format.DateTimeFormatter fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
            java.time.LocalDateTime dt = java.time.LocalDateTime.parse(utcTime, fmt);
            dt = dt.plusHours(7);
            return dt.format(fmt);
        } catch (Exception e) {
            return utcTime;
        }
    }

}

