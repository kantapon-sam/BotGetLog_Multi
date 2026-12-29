package com.java.tools.linkoptical;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Huawei measurements for one interface. Live reads the same fields as the CSV. */
final class HuaweiOpticalMetrics {
    private static final String NUMBER = "[+-]?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)";
    private static final String RANGE = "(?:Warning|Working)\\s+range\\s*:\\s*\\[?\\s*("
            + NUMBER + ")\\s*(?:dBm\\s*)?(?:,|<>)\\s*(" + NUMBER + ")\\s*(?:dBm\\s*)?\\]?";
    private static final Pattern LIMITS = Pattern.compile("\\b(Rx|Tx)\\s+" + RANGE, Pattern.CASE_INSENSITIVE);
    private static final Pattern POWER = Pattern.compile("\\b(Rx|Tx)([0-9]*)\\s+Power\\s*:\\s*"
            + "(?:(" + NUMBER + ")\\s*dBm)?(?:\\s*,\\s*" + RANGE + ")?", Pattern.CASE_INSENSITIVE);

    private final Direction rx = new Direction();
    private final Direction tx = new Direction();
    private boolean numbered;

    void accept(String line) {
        String text = line.trim();
        if (!text.regionMatches(true, 0, "Rx", 0, 2) && !text.regionMatches(true, 0, "Tx", 0, 2)) return;
        Matcher limits = LIMITS.matcher(text);
        while (limits.find()) {
            direction(limits.group(1)).limits(limits.group(2), limits.group(3));
        }
        Matcher measurement = POWER.matcher(text);
        while (measurement.find()) {
            Direction d = direction(measurement.group(1));
            String id = measurement.group(2);
            Double value = measurement.group(3) == null ? null : Double.valueOf(measurement.group(3));
            if (value != null && !Double.isFinite(value)) value = null;
            if (id.isEmpty()) {
                d.scalar = value;
                d.hasScalar = true;
            } else {
                numbered = true;
                d.lanes.put(id, value);
            }
            if (measurement.group(4) != null) d.limits(measurement.group(4), measurement.group(5));
        }
    }

    private Direction direction(String label) {
        return "Rx".equalsIgnoreCase(label) ? rx : tx;
    }

    String rx() { return rx.value(numbered, tx); }
    String tx() { return tx.value(numbered, rx); }
    String warningRange() { return rx.warning; }

    private static final class Direction {
        final Map<String,Double> lanes = new LinkedHashMap<>();
        String warning = "";
        double low = Double.NEGATIVE_INFINITY, high = Double.POSITIVE_INFINITY;
        Double scalar;
        boolean hasScalar;

        void limits(String min, String max) {
            double a = Double.parseDouble(min), b = Double.parseDouble(max);
            if (Double.isFinite(a) && Double.isFinite(b) && a <= b) {
                low = a;
                high = b;
                warning = "[" + min + "<>" + max + "]";
            }
        }

        String value(boolean numbered, Direction other) {
            if (!numbered) {
                // Retain the legacy placeholder for ports with no optical fields.
                if (!hasScalar) return "0.00";
                if (scalar == null) return "";
                return scalar == 0.0 ? "0.00" : String.format(Locale.ROOT, "%.2f", scalar.floatValue());
            }
            // Never hide an observed alarm inside a mean. Do not average
            // missing measurements as zero or count a repeated lane twice.
            double total = 0, worst = 0, maxDeviation = 0;
            boolean missing = lanes.isEmpty() || !lanes.keySet().containsAll(other.lanes.keySet());
            for (Double reading : lanes.values()) {
                if (reading == null) {
                    missing = true;
                    continue;
                }
                total += reading;
                double deviation = Math.max(low - reading, reading - high);
                if (deviation > maxDeviation) {
                    maxDeviation = deviation;
                    worst = reading;
                }
            }
            if (maxDeviation == 0 && missing) return "";
            double selected = maxDeviation > 0 ? worst : total / lanes.size();
            String formatted = String.format(Locale.ROOT, "%.2f", selected);
            double rounded = Double.parseDouble(formatted);
            // Preserve precision when rounding would flip an alarm at the boundary.
            if ((rounded < low || rounded > high) != (maxDeviation > 0)) return Double.toString(selected);
            return formatted;
        }
    }
}
