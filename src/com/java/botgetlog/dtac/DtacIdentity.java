package com.java.botgetlog.dtac;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Evidence from one transcript. LLDP, peer addresses and descriptions are never local identity. */
final class DtacIdentity {
    private static final String IP = "([0-9]+(?:\\.[0-9]+){3})";
    private static final Pattern BANNER = Pattern.compile(
            "(?i)^(?:IP\\s+Loopback|Loopback\\s+IP)(?:\\s+Address)?\\s*[:=]\\s*" + IP + "(?:/32)?\\s*$");
    private static final Pattern INTERFACE = Pattern.compile(
            "(?i)^(\\S+)\\s+(?:current state\\s*:|is\\s+(?:up|down|administratively))");
    private static final Pattern LOCAL = Pattern.compile(
            "(?i)^(?:Internet|IP|IPv4)\\s+address\\s*(?:is\\s+|:\\s*)" + IP + "(?:/32)?(?:,.*)?$");

    String name = "";
    boolean mixed;
    boolean conflict;
    private final String ip;
    private int echoes;
    private boolean privileged;
    private boolean ipSeen;
    private boolean interfaces;
    private boolean loopback;
    private int remaining;

    DtacIdentity(String ip) { this.ip = ip; }

    void prompt(String prompt, boolean privileged) {
        String current = DtacDatabase.device(prompt);
        if (current.isEmpty() || (!name.isEmpty() && !name.equals(current))) mixed = true;
        if (name.isEmpty()) name = current;
        echoes++;
        this.privileged |= privileged;
    }

    void command(String command) {
        interfaces = "display interface".equals(command) || "show interface".equals(command);
        loopback = false;
    }

    void line(String line, boolean beforeCommands) {
        if (beforeCommands) {
            Matcher banner = BANNER.matcher(line);
            if (banner.matches()) address(banner.group(1));
        } else if (interfaces) {
            Matcher header = INTERFACE.matcher(line);
            if (header.find()) {
                loopback = "Loopback0".equalsIgnoreCase(header.group(1));
                remaining = 12;
            } else if (loopback && remaining-- > 0) {
                Matcher address = LOCAL.matcher(line);
                if (address.matches()) address(address.group(1));
            }
        }
    }

    private void address(String value) {
        if (!ip.equals(value)) conflict = true;
        else ipSeen = true;
    }

    String problem() {
        if (mixed) return "CONFLICTING_PROMPTS";
        if (conflict) return "LOOPBACK_MISMATCH";
        if (!ipSeen) return "LOOPBACK_NOT_VERIFIED";
        return echoes >= 2 && privileged ? "" : "PROMPT_NOT_VERIFIED";
    }
}
