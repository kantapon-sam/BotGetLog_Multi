package com.java.tools.linkoptical;

import com.java.shared.AppConsole;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Link_Optical {

    private static final Pattern P_NODE_ACAGCO = Pattern.compile("(?i)([A-Z0-9]+-(?:AC|AG|CO)-\\d+)");
    private static final Pattern P_NODE_PREFIXED = Pattern.compile(
            "(?i)\\b((?:CPE|PN\\d?|PN|DN\\d?|DN|RN\\d?|RN|AGN\\d?|AGN|AN\\d?|AN)-[A-Z0-9-]+)\\b");
    private static final Pattern P_ALNUM7_ANY = Pattern.compile("(?i)(?<![A-Z0-9])([A-Z0-9]{7})(?![A-Z0-9])");
    private static final Pattern TRUE_RADIO = Pattern.compile("(?i)^RN-[A-Z0-9_-]+-AC-R[0-9]+(?:-[A-Z0-9_-]+)?$");
    private static final Pattern P_HUAWEI_PORT_BW = Pattern.compile(
            "(?i)([0-9]+(?:\\.[0-9]+)?)\\s*([MGT])(?:bps|bit/s)?");
    private static final Pattern P_NOKIA_CONNECTOR_PORT = Pattern.compile(
            "(?i)^(\\d+/\\d+/c\\d+)(?:/\\d+)?$");

    static class PortSummary {

        String type = "";
        String siteCode = "";
        String ipLoopback = "";

        int total1G = 0;
        int used1G = 0;
        int reserved1G = 0;

        int total10G = 0;
        int used10G = 0;
        int reserved10G = 0;

        int total100G = 0;
        int used100G = 0;
        int reserved100G = 0;

        int reservedForRehoming = 0;
        int reservedForOLT = 0;

        final Map<String, NokiaConnectorUsage> nokiaConnectorPorts
                = new LinkedHashMap<String, NokiaConnectorUsage>();
    }

    static class NokiaConnectorUsage {

        boolean used = false;
        boolean reserved = false;
        boolean reservedForRehoming = false;
        boolean reservedForOLT = false;

        void merge(boolean rowUsed, boolean rowReservedForRehoming,
                boolean rowReservedForOLT, boolean rowReserved) {
            used = used || rowUsed;
            reservedForRehoming = reservedForRehoming || rowReservedForRehoming;
            reservedForOLT = reservedForOLT || rowReservedForOLT;
            reserved = reserved || rowReserved;
        }
    }

    public static final class ProcessResult {

        private final int totalFiles;
        private final File fullLldpFile;
        private final File neighborFile;
        private final File portFile;
        private final File descriptionFile;
        private final File cpuMemoryFile;

        private ProcessResult(int totalFiles, File fullLldpFile, File neighborFile,
                File portFile, File descriptionFile, File cpuMemoryFile) {
            this.totalFiles = totalFiles;
            this.fullLldpFile = fullLldpFile;
            this.neighborFile = neighborFile;
            this.portFile = portFile;
            this.descriptionFile = descriptionFile;
            this.cpuMemoryFile = cpuMemoryFile;
        }

        public int getTotalFiles() {
            return totalFiles;
        }

        public File getFullLldpFile() {
            return fullLldpFile;
        }

        public File getNeighborFile() {
            return neighborFile;
        }

        public File getPortFile() {
            return portFile;
        }

        public File getDescriptionFile() {
            return descriptionFile;
        }

        public File getCpuMemoryFile() {
            return cpuMemoryFile;
        }

        public List<File> getOutputFiles() {
            List<File> outputs = new ArrayList<File>();
            if (portFile != null) {
                outputs.add(portFile);
            }
            if (descriptionFile != null) {
                outputs.add(descriptionFile);
            }
            if (cpuMemoryFile != null) {
                outputs.add(cpuMemoryFile);
            }
            if (neighborFile != null) {
                outputs.add(neighborFile);
            }
            if (fullLldpFile != null) {
                outputs.add(fullLldpFile);
            }
            return outputs;
        }
    }

    private static boolean isAlphaNum7Mix(String s) {
        if (s == null) {
            return false;
        }
        String t = s.trim().toUpperCase();
        if (t.length() != 7) {
            return false;
        }
        boolean hasAlpha = false, hasDigit = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                hasAlpha = true;
            } else if (c >= '0' && c <= '9') {
                hasDigit = true;
            } else {
                return false;
            }
        }
        return hasAlpha && hasDigit;
    }

    private static boolean matchFile2ByNeighborSysName(String neighborSysName) {
        if (neighborSysName == null) {
            return false;
        }
        String n = neighborSysName.trim();
        if (n.isEmpty()) {
            return false;
        }

        if (P_NODE_ACAGCO.matcher(n).find()) {
            return true;
        }
        if (P_NODE_PREFIXED.matcher(n).find()) {
            return true;
        }

        Matcher m7 = P_ALNUM7_ANY.matcher(n.toUpperCase());
        while (m7.find()) {
            if (isAlphaNum7Mix(m7.group(1))) {
                return true;
            }
        }
        return false;
    }

    private static String extractNeighborDesFromNeighborSysName(String neighborSysName) {
        if (neighborSysName == null) {
            return "";
        }
        String n = neighborSysName.trim();
        if (n.isEmpty()) {
            return "";
        }

        Matcher mAcAgCo = P_NODE_ACAGCO.matcher(n);
        if (mAcAgCo.find()) {
            return mAcAgCo.group(1).toUpperCase().trim();
        }

        Matcher mPrefix = P_NODE_PREFIXED.matcher(n);
        if (mPrefix.find()) {
            return mPrefix.group(1).toUpperCase().trim();
        }

        Matcher m7 = P_ALNUM7_ANY.matcher(n.toUpperCase());
        while (m7.find()) {
            String token = m7.group(1).toUpperCase().trim();
            if (isAlphaNum7Mix(token)) {
                return token;
            }
        }
        return "";
    }

    public static void main(String[] args) {
        boolean showDialogs = !hasArg(args, "--no-dialog");
        if (!hasArg(args, "--no-console")) {
            AppConsole.install("Link Optical Console", "Link Optical - Console");
        }
        if (showDialogs) {
            Dialog.setLAF();
        }
        System.out.println("[INFO] Link Optical started");

        try {
            PathFile f = new PathFile();
            File[] files = f.getFile().listFiles();
            if (files == null) {
                throw new Exception("Input folder not found or empty");
            }
            processFiles(files, new File(f.getLLDP()), showDialogs);
        } catch (Exception ex) {
            System.out.println(ex.toString());
        }
    }

    public static ProcessResult processFiles(File[] inputFiles, File outputDir, boolean showDialogs) throws Exception {
        return export(inputFiles, outputDir, showDialogs, java.util.Collections.emptyMap(), null);
    }

    public static ProcessResult processFiles(File[] inputFiles, File outputDir, boolean showDialogs,
                                             Map<String, String> deviceNames) throws Exception {
        // DTAC retains its alias namespace and unique reverse-peer resolution.
        return export(inputFiles, outputDir, showDialogs, deviceNames, new HuaweiLldpPairs(deviceNames));
    }

    private static ProcessResult export(File[] inputFiles, File outputDir, boolean showDialogs,
                                        Map<String, String> deviceNames, HuaweiLldpPairs pairs) throws Exception {
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss");
        String file_fail = "";

        try {
            String header = "Site code,"
                    + "IP loopback,"
                    + "Interface,"
                    + "Current State,"
                    + "Description,"
                    + "Neighbor SysName,"
                    + "Neighbor PortID,"
                    + "Max BW,"
                    + "Input peak rate,"
                    + "Input peak time,"
                    + "Output peak rate,"
                    + "Output peak time,"
                    + "Wavelength,"
                    + "Transmission Distance(km),"
                    + "Tx Optical Power(dBm),"
                    + "Rx Optical Power(dBm),"
                    + "Rx Min warning range(dBm),"
                    + "CRC,"
                    + "Version,"
                    + "Equipment";
            String originalHeader = header;
            header += "," + AggregationMembership.HEADER + "\n";

            if (inputFiles == null) {
                throw new Exception("Input folder not found or empty");
            }
            List<File> lldpFiles = collectLldpLogFiles(inputFiles);
            int TotalFile = lldpFiles.size();
            System.out.println("[INFO] Found " + TotalFile + " LLDP file(s) to process");
            if (TotalFile == 0) {
                String message = "No LLDP input files found in _output\\Total_Log";
                System.out.println("[WARN] " + message);
                if (showDialogs) {
                    Dialog.Info(message);
                }
                return new ProcessResult(0, null, null, null, null, null);
            }

            if (outputDir == null) {
                outputDir = new File(".\\_output\\LLDP_Neighbor");
            }
            outputDir.mkdirs();

            // =========================
            // =========================
            LocalDateTime now1 = LocalDateTime.now();
            String formattedDateTime1 = now1.format(formatter);
            String output_LLDP = "DataLLDP_Neighbor_" + formattedDateTime1 + ".csv";
            File fullFile = new File(outputDir, output_LLDP);
            if (fullFile.getParentFile() != null) {
                fullFile.getParentFile().mkdirs();
            }

            java.util.Set<String> juniperNames = new java.util.HashSet<String>();
            // Extra LLDP records describe the same physical interface. Skip those
            // rows in the two port-based reports without retaining the full CSV.
            BitSet additionalPeers = new BitSet();
            boolean trueExport = pairs == null;
            int rowNumber = 0;
            try (FileWriter fwAll = new FileWriter(fullFile, false)) {
                fwAll.write(header);
                for (File lldpFile : lldpFiles) {
                    if (TotalFile > 1) {
                        file_fail = lldpFile.getName();
                    }
                    System.out.println("[PROCESS] Reading " + lldpFile.getName());

                    String pathOutput = stripTxtExtension(lldpFile.getName());
                    AggregationMembership aggregation = new AggregationMembership(pathOutput);
                    try (BufferedReader br = aggregation.reader(new FileReader(lldpFile))) {
                        boolean huawei = pathOutput.contains("_HW-LLDP-Link_OPTIC_");
                        Check_Link_Optical.ExportPeers peers = trueExport ? new Check_Link_Optical.ExportPeers() : null;
                        String chunk = Check_Link_Optical.parse(br, pathOutput, null, pairs, peers);
                        String previousPort = null;
                        for (String legacyRow : chunk.split("\\r?\\n")) {
                            if (legacyRow.trim().isEmpty()) continue;
                            String[] values = splitCsvLineSimple(legacyRow);
                            if (!deviceNames.isEmpty() && values.length > 5) {
                                legacyRow = renamedDevices(legacyRow, values, deviceNames);
                            }
                            if (pathOutput.contains("_J-LLDP-Link_OPTIC_") && values.length > 0) {
                                juniperNames.add(normalizeJuniperIdentity(values[0]));
                            }
                            String local = values.length > 2 ? values[2] : "";
                            if (peers != null && values.length > 6) {
                                // Juniper already emits each adjacency. Huawei, Nokia and
                                // ZTE supply an ordered set of name/PortID pairs per log.
                                boolean emitted = false;
                                for (String[] peer : peers.at(local)) {
                                    if (emitted) additionalPeers.set(rowNumber + 1);
                                    values[5] = peer[0];
                                    values[6] = peer[1];
                                    fwAll.write(aggregation.append(csvRow(values), local) + "\n");
                                    rowNumber++;
                                    emitted = true;
                                }
                                if (emitted) continue;
                                if (!local.isEmpty() && local.equals(previousPort)) additionalPeers.set(rowNumber + 1);
                                previousPort = local;
                            }
                            rowNumber++;
                            if (huawei && pairs != null) pairs.observe(values, rowNumber);
                            fwAll.write(aggregation.append(legacyRow, local) + "\n");
                        }
                    }
                }
            }
            if (pairs != null) pairs.resolve(fullFile);
            System.out.println("[INFO] Generated " + output_LLDP);

            // =========================
            // =========================
            LocalDateTime now2 = now1.plusSeconds(1);
            String formattedDateTime2 = now2.format(formatter);
            if (formattedDateTime2.equals(formattedDateTime1)) {
                now2 = now2.plusSeconds(1);
                formattedDateTime2 = now2.format(formatter);
            }

            String output_LLDP_2 = "DataLLDP_Neighbor_" + formattedDateTime2 + ".csv";
            File filteredFile = new File(outputDir, output_LLDP_2);
            if (filteredFile.getParentFile() != null) {
                filteredFile.getParentFile().mkdirs();
            }

            BufferedReader csvReader = new BufferedReader(new FileReader(fullFile));
            FileWriter fw2 = new FileWriter(filteredFile, false);

            String header2 = originalHeader + ",NeighborDes," + AggregationMembership.HEADER + "\n";
            fw2.write(header2);

            String row;
            boolean firstLine = true;
            while ((row = csvReader.readLine()) != null) {
                if (firstLine) {
                    firstLine = false;
                    continue;
                }

                if (row.trim().isEmpty()) {
                    continue;
                }

                String[] cols = splitCsvLineSimple(row);
                if (cols.length < 6) {
                    continue;
                }

                String neigh = cols[5];
                if (trueExport && TRUE_RADIO.matcher(neigh.trim()).matches()) continue;
                boolean juniperNeighbor = !neigh.trim().isEmpty()
                        && (cols[2].matches("(?i)(?:ge|xe|et)-\\d+/\\d+/\\d+(?::\\d+)?")
                            || juniperNames.contains(normalizeJuniperIdentity(neigh)));

                if (juniperNeighbor || matchFile2ByNeighborSysName(neigh)) {
                    String neighborDes = extractNeighborDesFromNeighborSysName(neigh);
                    if (juniperNeighbor && neighborDes.isEmpty()) neighborDes = neigh.trim();

                    if (neighborDes == null || neighborDes.trim().isEmpty()) {
                        continue;
                    }

                    fw2.write(AggregationMembership.insertNeighborDescription(row, neighborDes) + "\n");
                }
            }

            csvReader.close();
            fw2.close();
            System.out.println("[INFO] Generated " + output_LLDP_2);

            // =========================
            // =========================
            LocalDateTime now3 = now2.plusSeconds(1);
            String formattedDateTime3 = now3.format(formatter);
            if (formattedDateTime3.equals(formattedDateTime2)) {
                now3 = now3.plusSeconds(1);
                formattedDateTime3 = now3.format(formatter);
            }

            String output_PORT = "DataPort_" + formattedDateTime3 + ".csv";
            File portFile = new File(outputDir, output_PORT);
            if (portFile.getParentFile() != null) {
                portFile.getParentFile().mkdirs();
            }

            BufferedReader portReader = new BufferedReader(new FileReader(fullFile));
            FileWriter fw3 = new FileWriter(portFile, false);

            String header3 = "Type,Site code,IP loopback,"
                    + "Total_1G,Used_1G,Free_1G,Reserved_1G,"
                    + "Total_10G,Used_10G,Free_10G,Reserved_10G,"
                    + "Total_100G,Used_100G,Free_100G,Reserved_100G,"
                    + "Reserved_For_Rehoming,Reserved_For_OLT\n";

            fw3.write(header3);

            Map<String, PortSummary> portMap = new LinkedHashMap<String, PortSummary>();
            java.util.Set<String> countedJuniperPorts = new java.util.HashSet<String>();

            String portRow;
            boolean firstLinePort = true;
            int portRecord = 0;

            while ((portRow = portReader.readLine()) != null) {
                if (firstLinePort) {
                    firstLinePort = false;
                    continue;
                }

                if (additionalPeers.get(++portRecord) || portRow.trim().isEmpty()) {
                    continue;
                }

                String[] cols = splitCsvLineSimple(portRow);
                if (cols.length < 8) {
                    continue;
                }

                String siteCode = nz(cols[0]);
                String ipLoopback = nz(cols[1]);
                String iface = nz(cols[2]);
                String currentState = nz(cols[3]);
                String description = nz(cols[4]);
                String maxBW = normalizeBW(iface, cols[7]);
                boolean juniperPort = iface.matches("(?i)(?:ge|xe|et)-\\d+/\\d+/\\d+(?::\\d+)?");

                if (siteCode.isEmpty() && ipLoopback.isEmpty()) {
                    continue;
                }

                if (maxBW.isEmpty()) {
                    continue;
                }

                String key = siteCode + "|" + ipLoopback;
                PortSummary ps = portMap.get(key);
                if (ps == null) {
                    ps = new PortSummary();
                    ps.type = detectType(siteCode);
                    if (juniperPort && ps.type.isEmpty()) ps.type = "CN";
                    ps.siteCode = siteCode;
                    ps.ipLoopback = ipLoopback;
                    portMap.put(key, ps);
                }

                String d = description == null ? "" : description.toLowerCase();

                boolean isRehoming = d.contains("reser") && d.contains("rehom");
                boolean isOLT = d.contains("reser") && d.contains("olt");
                boolean isReserved = d.contains("reser") && !isRehoming && !isOLT;
                boolean isUsed;
                if (juniperPort) {
                    // Multiple LLDP neighbors must not multiply physical capacity.
                    if (!countedJuniperPorts.add(key + "|" + iface)) continue;
                    isUsed = "up".equalsIgnoreCase(currentState) || !d.isEmpty()
                            || !nz(cols[5]).isEmpty() || !nz(cols[6]).isEmpty();
                } else if (isNokiaConnectorPort(iface)) {
                    isUsed = isNokiaConnectorUsed(currentState, description)
                            || isRehoming || isOLT || isReserved;
                } else {
                    isUsed = !d.isEmpty()
                            && !d.contains("huawei")
                            && !d.contains("ethernet");
                }

                recordFreePort(ps, iface, maxBW, isUsed, isRehoming, isOLT, isReserved);
            }

            portReader.close();

            for (PortSummary ps : portMap.values()) {
                flushNokiaConnectorPorts(ps);
                int free1G = ps.total1G - ps.used1G;
                int free10G = ps.total10G - ps.used10G;
                int free100G = ps.total100G - ps.used100G;

                fw3.write(
                        ps.type + "," + ps.siteCode + "," + ps.ipLoopback + ","
                        + ps.total1G + "," + ps.used1G + "," + free1G + "," + ps.reserved1G + ","
                        + ps.total10G + "," + ps.used10G + "," + free10G + "," + ps.reserved10G + ","
                        + ps.total100G + "," + ps.used100G + "," + free100G + "," + ps.reserved100G + ","
                        + ps.reservedForRehoming + "," + ps.reservedForOLT + "\n"
                );
            }

            fw3.close();
            System.out.println("[INFO] Generated " + output_PORT);

            // 4) DataDescription_MB_xxx.csv reads from the first full LLDP CSV.
            LocalDateTime now4 = now3.plusSeconds(1);
            String formattedDateTime4 = now4.format(formatter);
            if (formattedDateTime4.equals(formattedDateTime3)) {
                now4 = now4.plusSeconds(1);
                formattedDateTime4 = now4.format(formatter);
            }

            File descriptionFile = DescriptionChecker.process(fullFile, outputDir, formattedDateTime4, additionalPeers);
            String output_DESCRIPTION = descriptionFile.getName();

            // 5) DataCPU_Memory_xxx.csv is generated directly from the same
            // completed Link Optical logs, so the standalone JAR and Bot mode
            // always produce the same five-file output set.
            LocalDateTime now5 = now4.plusSeconds(1);
            String formattedDateTime5 = now5.format(formatter);
            if (formattedDateTime5.equals(formattedDateTime4)) {
                now5 = now5.plusSeconds(1);
                formattedDateTime5 = now5.format(formatter);
            }
            CpuMemoryExporter.ExportResult cpuMemoryResult
                    = CpuMemoryExporter.export(lldpFiles, outputDir, formattedDateTime5);
            File cpuMemoryFile = cpuMemoryResult.getOutputFile();
            String output_CPU_MEMORY = cpuMemoryFile.getName();
            System.out.println("[INFO] Generated " + output_CPU_MEMORY
                    + " rows=" + cpuMemoryResult.getExported()
                    + " partial=" + cpuMemoryResult.getPartial()
                    + " noData=" + cpuMemoryResult.getNoData());

            System.out.println(output_PORT);
            System.out.println(output_DESCRIPTION);
            System.out.println(output_CPU_MEMORY);
            System.out.println(output_LLDP_2);
            System.out.println(output_LLDP);
            System.out.println(TotalFile + " Node");
            if (showDialogs) {
                Dialog.Success(
                        "Generated 5 Link Optical file(s)\n"
                        + output_PORT + "\n"
                        + output_DESCRIPTION + "\n"
                        + output_CPU_MEMORY + "\n"
                        + output_LLDP_2 + "\n"
                        + output_LLDP,
                        TotalFile
                );
            }

            return new ProcessResult(TotalFile, fullFile, filteredFile, portFile,
                    descriptionFile, cpuMemoryFile);

        } catch (Exception ex) {
            if (file_fail == null || file_fail.trim().isEmpty()) {
                throw ex;
            }
            throw new Exception(ex.toString() + " " + file_fail, ex);
        }
    }

    private static boolean hasArg(String[] args, String expected) {
        if (args == null || expected == null) {
            return false;
        }
        for (String arg : args) {
            if (expected.equalsIgnoreCase(arg == null ? "" : arg.trim())) {
                return true;
            }
        }
        return false;
    }

    private static List<File> collectLldpLogFiles(File[] inputFiles) {
        List<File> files = new ArrayList<File>();
        if (inputFiles == null) {
            return files;
        }
        for (File inputFile : inputFiles) {
            if (isLldpLogFile(inputFile)) {
                files.add(inputFile);
            }
        }
        File[] sorted = files.toArray(new File[0]);
        Arrays.sort(sorted, new Comparator<File>() {
            public int compare(File f1, File f2) {
                return Long.compare(f1.lastModified(), f2.lastModified());
            }
        });
        return new ArrayList<File>(Arrays.asList(sorted));
    }

    private static boolean isLldpLogFile(File file) {
        if (file == null || !file.isFile()) {
            return false;
        }
        String name = file.getName();
        return name.contains("LLDP") && name.toLowerCase().endsWith(".txt");
    }

    private static String stripTxtExtension(String name) {
        if (name == null) {
            return "";
        }
        String lower = name.toLowerCase();
        if (lower.endsWith(".txt")) {
            return name.substring(0, name.length() - 4);
        }
        return name;
    }

    static String mappedDevice(String value, Map<String, String> names) {
        return names.get(value.trim().split("\\.", 2)[0].toUpperCase(java.util.Locale.ROOT));
    }

    private static String renamedDevices(String line, String[] values, Map<String, String> names) {
        boolean changed = false;
        for (int i : new int[]{0, 5}) {
            String name = mappedDevice(values[i], names);
            if (name != null) {
                values[i] = name;
                changed = true;
            }
        }
        if (!changed) return line;
        return csvRow(values);
    }

    static String csvRow(String[] values) {
        String[] escaped = values.clone();
        for (int i = 0; i < escaped.length; i++) {
            String value = escaped[i];
            if (value.contains(",") || value.contains("\"")) escaped[i] = "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return String.join(",", escaped);
    }

    static String[] splitCsvLineSimple(String line) {
        List<String> cols = new ArrayList<String>();
        StringBuilder sb = new StringBuilder();
        boolean inQuotes = false;

        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);

            if (c == '"') {
                if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    sb.append('"');
                    i++;
                } else {
                    inQuotes = !inQuotes;
                }
            } else if (c == ',' && !inQuotes) {
                cols.add(sb.toString());
                sb.setLength(0);
            } else {
                sb.append(c);
            }
        }
        cols.add(sb.toString());

        return cols.toArray(new String[0]);
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }

    private static String normalizeJuniperIdentity(String name) {
        return nz(name).toLowerCase(java.util.Locale.ROOT).replace('_', '-').replaceFirst("-re[0-9]+$", "");
    }

   private static String detectType(String siteCode) {
    String s = nz(siteCode).toUpperCase();

    if (s.contains("-AC-") || s.startsWith("CPE-")) {
        return "CPE";
    }
    if (s.contains("-AG-")) {
        return "AG";
    }
    if (s.contains("-CO-")) {
        return "CO";
    }

    if (s.matches("^.+_[A-Z]{3}\\d{4}$")) {
        return "PN";
    }

    if (s.matches("^[A-Z0-9]{7}$")) {
        boolean hasAlpha = false;
        boolean hasDigit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                hasAlpha = true;
            } else if (c >= '0' && c <= '9') {
                hasDigit = true;
            } else {
                return "";
            }
        }
        if (hasAlpha && hasDigit) {
            return "CPE";
        }
    }

    if (s.startsWith("AGN-")) {
        return "AGN";
    }
    if (s.matches("^DN\\d?-.*")) {
        return "DN";
    }
    if (s.matches("^PN\\d?-.*")) {
        return "PN";
    }
    if (s.matches("^RN\\d?-.*")) {
        return "RN";
    }
    if (s.matches("^AN\\d?-.*")) {
        return "AN";
    }

    return "";
}
    static String normalizeFreePortInterface(String iface) {
        String value = nz(iface);
        if (value.startsWith("'")) {
            value = value.substring(1).trim();
        }

        Matcher matcher = P_NOKIA_CONNECTOR_PORT.matcher(value);
        if (matcher.matches()) {
            return matcher.group(1).toLowerCase(java.util.Locale.ENGLISH);
        }
        return value;
    }

    static boolean isNokiaConnectorPort(String iface) {
        String value = nz(iface);
        if (value.startsWith("'")) {
            value = value.substring(1).trim();
        }
        return P_NOKIA_CONNECTOR_PORT.matcher(value).matches();
    }

    static boolean isNokiaConnectorUsed(String currentState, String description) {
        if ("up".equalsIgnoreCase(nz(currentState))) {
            return true;
        }

        String value = nz(description).toLowerCase(java.util.Locale.ENGLISH);
        if (value.isEmpty() || "connector".equals(value) || value.endsWith(" connector")) {
            return false;
        }
        return !value.contains("huawei") && !value.contains("ethernet");
    }

    static void recordFreePort(PortSummary ps, String iface, String maxBW,
            boolean isUsed, boolean isRehoming, boolean isOLT, boolean isReserved) {
        if (ps == null) {
            return;
        }

        if (isNokiaConnectorPort(iface)) {
            String connector = normalizeFreePortInterface(iface)
                    .toLowerCase(java.util.Locale.ENGLISH);
            NokiaConnectorUsage usage = ps.nokiaConnectorPorts.get(connector);
            if (usage == null) {
                usage = new NokiaConnectorUsage();
                ps.nokiaConnectorPorts.put(connector, usage);
            }
            usage.merge(isUsed, isRehoming, isOLT, isReserved);
            return;
        }

        countFreePortUsage(ps, maxBW, isUsed, isRehoming, isOLT, isReserved);
    }

    static void flushNokiaConnectorPorts(PortSummary ps) {
        if (ps == null || ps.nokiaConnectorPorts.isEmpty()) {
            return;
        }
        for (NokiaConnectorUsage usage : ps.nokiaConnectorPorts.values()) {
            countFreePortUsage(ps, "100G", usage.used, usage.reservedForRehoming,
                    usage.reservedForOLT, usage.reserved);
        }
        ps.nokiaConnectorPorts.clear();
    }

    private static void countFreePortUsage(PortSummary ps, String maxBW,
            boolean isUsed, boolean isRehoming, boolean isOLT, boolean isReserved) {
        if ("1G".equals(maxBW)) {
            ps.total1G++;
            if (isUsed) {
                ps.used1G++;
            }
            if (isRehoming) {
                ps.reservedForRehoming++;
            } else if (isOLT) {
                ps.reservedForOLT++;
            } else if (isReserved) {
                ps.reserved1G++;
            }
        } else if ("10G".equals(maxBW)) {
            ps.total10G++;
            if (isUsed) {
                ps.used10G++;
            }
            if (isRehoming) {
                ps.reservedForRehoming++;
            } else if (isOLT) {
                ps.reservedForOLT++;
            } else if (isReserved) {
                ps.reserved10G++;
            }
        } else if ("100G".equals(maxBW)) {
            ps.total100G++;
            if (isUsed) {
                ps.used100G++;
            }
            if (isRehoming) {
                ps.reservedForRehoming++;
            } else if (isOLT) {
                ps.reservedForOLT++;
            } else if (isReserved) {
                ps.reserved100G++;
            }
        }
    }

    static String normalizeBW(String iface, String bw) {
        if (isNokiaConnectorPort(iface)) {
            return "100G";
        }

        String ifx = iface == null ? "" : iface.trim().toLowerCase(java.util.Locale.ROOT);
        // Inventory policy for Huawei high-speed ports. Only DataPort groups
        // sub-100G rates together. The LLDP column keeps the actual Port BW.
        if (ifx.startsWith("40ge") || ifx.startsWith("50ge") || ifx.startsWith("50|100ge")) {
            Matcher speed = P_HUAWEI_PORT_BW.matcher(nz(bw).trim());
            if (!speed.matches()) return "";
            double rate = Double.parseDouble(speed.group(1));
            String unit = speed.group(2);
            if ("M".equalsIgnoreCase(unit)) rate /= 1000;
            if ("T".equalsIgnoreCase(unit)) rate *= 1000;
            if (rate > 0 && rate < 100) return "10G";
            return rate == 100 ? "100G" : "";
        }
        if (ifx.matches("(?:gei|xgei|xxvgei|cgei)-.*") && !nz(bw).trim().isEmpty()) {
            // Multi-rate ZTE ports use collected BW. The operator intentionally
            // counts 25G in the existing 10G Free port category.
            String rate = nz(bw).replaceAll("\\s+", "").toUpperCase(java.util.Locale.ROOT);
            Matcher speed = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)([GMK]?)(?:BPS|BIT/S)?$").matcher(rate);
            if (!speed.matches()) return "";
            double bits = Double.parseDouble(speed.group(1));
            String unit = speed.group(2);
            bits *= "G".equals(unit) ? 1e9 : "M".equals(unit) ? 1e6 : "K".equals(unit) ? 1e3 : 1;
            if (bits > 0 && bits <= 1e9) return "1G";
            if (bits == 10e9) return "10G";
            if (bits == 25e9) return "10G";
            if (bits == 100e9) return "100G";
            return "";
        }
        if (ifx.startsWith("xxvgei-")) return "";
        if (ifx.matches("ge-\\d+/\\d+/\\d+(?::\\d+)?")) return "1G";
        if (ifx.matches("xe-\\d+/\\d+/\\d+(?::\\d+)?")) return "10G";
        if (ifx.matches("et-\\d+/\\d+/\\d+(?::\\d+)?")) {
            String speed = nz(bw).replaceAll("\\s+", "").toUpperCase(java.util.Locale.ROOT);
            // et names alone do not distinguish 40G, 100G, or faster hardware.
            // Only count a confirmed 100G port in the existing 100G column.
            return speed.matches("100(?:\\.0+)?(?:G|GBPS)") ? "100G" : "";
        }
        if (ifx.startsWith("gei-")) {
            return "1G";
        }
        if (ifx.startsWith("xgei-")) {
            return "10G";
        }
        if (ifx.startsWith("cgei-")) {
            return "100G";
        }

        if (bw == null) {
            return "";
        }

        String raw = bw.trim();
        if (raw.isEmpty()) {
            return "";
        }

        String b = raw.toUpperCase().replaceAll("\\s+", "");

        if (b.equals("1G") || b.equals("1GBPS")) {
            return "1G";
        }
        if (b.equals("10G") || b.equals("10GBPS")) {
            return "10G";
        }
        if (b.equals("100G") || b.equals("100GBPS")) {
            return "100G";
        }

        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([0-9]+(?:\\.[0-9]+)?)\\s*([MGT])(?:BPS)?", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(raw);

        if (m.find()) {
            double value = Double.parseDouble(m.group(1));
            String unit = m.group(2).toUpperCase();

            if ("M".equals(unit)) {
                return "1G";
            }

            if ("G".equals(unit)) {
                if (value < 10.0) {
                    return "1G";
                }
                if (value < 100.0) {
                    return "10G";
                }
                return "100G";
            }

            if ("T".equals(unit)) {
                return "100G";
            }
        }

        return "";
    }
}

