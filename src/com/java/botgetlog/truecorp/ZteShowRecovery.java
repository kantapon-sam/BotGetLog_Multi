package com.java.botgetlog.truecorp;

import java.util.regex.Pattern;

/** Interpret only completed read-only replies from the authenticated ZTE session. */
final class ZteShowRecovery {
    enum Decision { CONTINUE, DENIED, INVALID_SET, PROMPT_CHANGED, REJECTED_AGAIN }

    private static final Pattern DENIAL = Pattern.compile(
            "(?i)^(?:%\\s*(?:error\\s*\\d*\\s*:?\\s*)?)?(?:permission denied|access denied|"
            + "authorization failed|command authorization failed|insufficient privileges?|"
            + "not authorized to (?:execute|run) (?:this|the) command)[.!]?$");
    private static final Pattern INVALID = Pattern.compile(
            "(?i)^(?:%\\s*(?:error\\s*140303\\s*:\\s*)?)?invalid input(?: detected at '\\^' marker)?\\.?$");

    private final String prompt;
    private int invalidShows;
    private boolean retried;

    ZteShowRecovery(String node) { prompt = node + "#"; }

    Decision observe(int index, String command, String reply) {
        // The standard sequence begins with terminal length 0 and ends with quit.
        // A paging error says nothing about access to the show commands.
        if ("quit".equalsIgnoreCase(command)) return Decision.CONTINUE;
        String text = reply.trim();
        int end = Math.max(text.lastIndexOf('\n'), text.lastIndexOf('\r')) + 1;
        if (!prompt.equalsIgnoreCase(text.substring(end).trim())) return Decision.PROMPT_CHANGED;
        if (index == 1) return Decision.CONTINUE;

        String error = "";
        for (String raw : text.substring(0, end).split("[\\r\\n]+")) {
            String line = raw.trim();
            if (line.isEmpty() || line.equals("^") || line.equalsIgnoreCase(command)
                    || line.equalsIgnoreCase(prompt + command) || line.equalsIgnoreCase(prompt + " " + command)) continue;
            // A phrase embedded in real output (e.g. an interface description)
            // is not a standalone rejection of the command.
            if (!error.isEmpty()) return Decision.CONTINUE;
            error = line;
        }
        if (DENIAL.matcher(error).matches()) return retry(Decision.DENIED);
        // Only the first three different, known shows can form this sequence.
        if (index == invalidShows + 2 && index <= 4 && INVALID.matcher(error).matches()) {
            if (++invalidShows == 3) return retry(Decision.INVALID_SET);
        }
        return Decision.CONTINUE;
    }

    private Decision retry(Decision reason) {
        if (retried) return Decision.REJECTED_AGAIN;
        retried = true;
        invalidShows = 0;
        return reason;
    }
}
