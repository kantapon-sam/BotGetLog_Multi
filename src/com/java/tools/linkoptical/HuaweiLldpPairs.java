package com.java.tools.linkoptical;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Evidence belongs to one export. Never join to an older file outside this batch. */
final class HuaweiLldpPairs {
    private final Map<String, Block> ports = new HashMap<>();
    private final Set<String> names = new HashSet<>(), ips = new HashSet<>();
    private final Set<String> duplicateNames = new HashSet<>(), duplicateIps = new HashSet<>();
    private String device, address;
    private final Map<String, String> aliases;

    HuaweiLldpPairs(Map<String, String> aliases) {
        this.aliases = aliases;
    }

    private String exportName(String raw) {
        String mapped = aliases.isEmpty() ? null : Link_Optical.mappedDevice(raw, aliases);
        return mapped == null ? raw : mapped;
    }

    private static String normalized(String s) {
        return s.trim().toUpperCase(Locale.ROOT);
    }

    private static String key(String name, String port) {
        return normalized(name) + "\0" + normalized(port);
    }

    void beginDevice(String name, String ip) {
        device = exportName(name).trim();
        address = ip.trim();
        if (!names.add(normalized(device))) duplicateNames.add(normalized(device));
        if (!ips.add(address)) duplicateIps.add(address);
    }

    Block beginPort(String port, String count) {
        if (device.isEmpty() || address.isEmpty() || "0".equals(count)) return null;
        int size;
        try {
            size = Integer.parseInt(count);
        } catch (NumberFormatException invalid) {
            return null;
        }
        Block block = new Block(device, address, port, size);
        if (ports.put(block.key, block) != null) block.invalid = true;
        return block;
    }

    final class Block {
        final String device, address, localPort, key;
        final int expected;
        final List<String> peers = new ArrayList<>(1);
        String name, port;
        boolean invalid;
        int row;

        Block(String device, String address, String local, int expected) {
            this.device = device;
            this.address = address;
            this.localPort = local;
            this.key = key(device, local);
            this.expected = expected;
        }

        void accept(String line) {
            int colon = line.indexOf(':');
            if (colon < 0) return;
            String field = line.substring(0, colon).trim();
            if (field.equalsIgnoreCase("Neighbor index")) {
                if (name != null || port != null) finishPeer();
            } else if (field.equalsIgnoreCase("System name") || field.equalsIgnoreCase("Sysname")) {
                if (name != null) invalid = true;
                name = line.substring(colon + 1).trim();
            } else if (field.equalsIgnoreCase("Port ID") || field.equalsIgnoreCase("PortID")) {
                if (port != null) invalid = true;
                port = line.substring(colon + 1).trim();
            }
        }

        void finishPeer() {
            if (name == null || port == null || name.isEmpty() || port.isEmpty()) invalid = true;
            else peers.add(key(exportName(name), port));
            name = port = null;
        }
    }

    // Only physical interfaces actually exported as UP may confirm either direction.
    void observe(String[] values, int row) {
        if (values.length < 7) return;
        Block b = ports.get(key(values[0], values[2]));
        if (b == null) return;
        b.finishPeer();
        if (b.row != 0 || !"UP".equalsIgnoreCase(values[3].trim())
                || !b.address.equals(values[1]) || b.peers.size() != b.expected
                || b.peers.isEmpty() || !b.peers.get(b.peers.size() - 1).equals(key(values[5], values[6]))) {
            b.invalid = true;
        }
        b.row = row;
    }

    private boolean valid(Block b) {
        return b != null && b.row > 0 && !b.invalid
                && !duplicateNames.contains(normalized(b.device)) && !duplicateIps.contains(b.address);
    }

    private Block uniqueReverse(Block local) {
        Block result = null;
        for (String peer : local.peers) {
            Block other = ports.get(peer);
            if (!valid(other) || other.device.equalsIgnoreCase(local.device) || !other.peers.contains(local.key)) continue;
            if (result != null && result != other) return null;
            result = other;
        }
        return result;
    }

    void resolve(File full) throws IOException {
        Map<Integer, Block> changes = new HashMap<>();
        int multiple = 0;
        for (Block local : ports.values()) {
            if (local.expected < 2 || !valid(local)) continue;
            multiple++;
            Block peer = uniqueReverse(local);
            if (peer != null && uniqueReverse(peer) == local
                    && !peer.key.equals(local.peers.get(local.peers.size() - 1))) {
                changes.put(local.row, peer);
            }
        }
        if (multiple > 0) System.out.println("[LLDP] Huawei multi-neighbor ports=" + multiple
                + ", reciprocal corrections=" + changes.size());
        if (changes.isEmpty()) return;
        // Keep existing row order and a single physical port for all five exports.
        Path target = full.toPath().toAbsolutePath();
        Path staged = Files.createTempFile(target.getParent(), ".lldp-", ".tmp");
        try {
            try (BufferedReader in = new BufferedReader(new FileReader(full));
                 BufferedWriter out = new BufferedWriter(new FileWriter(staged.toFile()))) {
                int index = 0; // Header is line zero.
                for (String line; (line = in.readLine()) != null; index++) {
                    Block peer = changes.remove(index);
                    if (peer != null) {
                        String[] values = Link_Optical.splitCsvLineSimple(line);
                        if (values.length < 7 || !peer.peers.contains(key(values[0], values[2]))) {
                            throw new IOException("Unexpected LLDP export row " + index);
                        }
                        values[5] = aliases.isEmpty() ? normalized(peer.device) : peer.device;
                        values[6] = peer.localPort;
                        line = Link_Optical.csvRow(values);
                    }
                    out.write(line);
                    out.write('\n');
                }
            }
            if (!changes.isEmpty()) throw new IOException("Incomplete LLDP export");
            if (Files.getFileAttributeView(target, PosixFileAttributeView.class) != null) {
                Files.setPosixFilePermissions(staged, Files.getPosixFilePermissions(target));
            }
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }
}
