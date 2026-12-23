package ru.rasulov.scriptrunner.impl;

import ru.rasulov.common.impl.ScriptRedaction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Parts of a preview shared by the tools that store inline ScriptRunner code: conflicts, warnings and masked code. */
final class ScriptPreview {
    private ScriptPreview() { }

    static Map<String, Object> entry(String kind) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("kind", kind);
        return entry;
    }

    static Map<String, Object> warning(String kind, String message) {
        Map<String, Object> warning = entry(kind);
        warning.put("message", message);
        return warning;
    }

    static Map<String, Object> unverifiedVersion(String version) {
        Map<String, Object> warning = entry("UNVERIFIED_SR_VERSION");
        if (version != null) warning.put("scriptRunnerVersion", version);
        warning.put("message", "ScriptRunner version '" + (version == null ? "unknown" : version)
                + "' is outside the verified 9.46.x family; structural checks passed, verify runtime behaviour.");
        return warning;
    }

    static Map<String, Object> syntaxError(ListenerSyntax.Problem problem) {
        Map<String, Object> conflict = entry("SYNTAX_ERROR");
        conflict.put("line", problem.line());
        conflict.put("column", problem.column());
        return conflict;
    }

    static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /** The code to store, or {@code null} with the 1-based {@code line} whose mask cannot be traced back. */
    record Restored(String code, int line) { }

    /**
     * Replaces every line carrying the mask with the one stored line that masks to it. Refuses when there is none or more
     * than one, and when masking is not line by line: then a line cannot be traced back to its source.
     */
    static Restored restore(String code, String stored) {
        if (!code.contains(ScriptRedaction.REDACTED)) return new Restored(code, 0);
        String[] lines = code.split("\n", -1);
        int first = 0;
        while (!lines[first].contains(ScriptRedaction.REDACTED)) first++;
        if (stored == null || !masksByLine(stored)) return new Restored(null, first + 1);
        Map<String, Set<String>> originals = new HashMap<>();
        for (String line : stored.split("\n", -1)) {
            String bare = bare(line);
            originals.computeIfAbsent(ScriptRedaction.redactValue(bare).text(), masked -> new LinkedHashSet<>()).add(bare);
        }
        for (int i = first; i < lines.length; i++) {
            if (!lines[i].contains(ScriptRedaction.REDACTED)) continue;
            String bare = bare(lines[i]);
            Set<String> found = originals.get(bare);
            if (found == null || found.size() != 1) return new Restored(null, i + 1);
            lines[i] = found.iterator().next() + lines[i].substring(bare.length());
        }
        String restored = String.join("\n", lines);
        // The new surroundings must not make the whole-text masking skip a restored secret.
        return masksByLine(restored) ? new Restored(restored, 0) : new Restored(null, first + 1);
    }

    private static String bare(String line) {
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }

    private static boolean masksByLine(String code) {
        String[] lines = code.split("\n", -1);
        for (int i = 0; i < lines.length; i++) lines[i] = ScriptRedaction.redactValue(lines[i]).text();
        return String.join("\n", lines).equals(ScriptRedaction.redactValue(code).text());
    }

    /** Adds {@code MASKED_CODE} with the affected line numbers if any part of {@code code} is shown masked. */
    static void maskedWarning(String code, List<Map<String, Object>> warnings) {
        maskedWarning(null, code, warnings);
    }

    /** Adds {@code MASKED_CODE} with optional {@code script} target and affected line numbers. */
    static void maskedWarning(String scriptName, String code, List<Map<String, Object>> warnings) {
        ScriptRedaction.Redacted masked = ScriptRedaction.redactValue(code);
        if (!masked.redacted()) return;
        String[] source = code.split("\n", -1);
        List<Integer> lines = new ArrayList<>();
        if (masksByLine(code)) {
            for (int i = 0; i < source.length; i++) {
                if (ScriptRedaction.redactValue(source[i]).redacted()) lines.add(i + 1);
            }
        } else {
            // A mask spanning lines: report everything between the unchanged head and tail.
            String[] shown = masked.text().split("\n", -1);
            int head = 0;
            while (head < shown.length && head < source.length && source[head].equals(shown[head])) head++;
            int tail = 0;
            while (tail < shown.length - head && tail < source.length - head
                    && source[source.length - 1 - tail].equals(shown[shown.length - 1 - tail])) tail++;
            for (int i = head; i < source.length - tail; i++) lines.add(i + 1);
        }
        Map<String, Object> warning = warning("MASKED_CODE",
                "Parts of the code are shown as [REDACTED]. A mask can hide an executable expression, not only a secret "
                        + "value; the hidden text will be kept as is. Before confirming, the administrator must check "
                        + "these lines in the original source on their side.");
        if (scriptName != null) warning.put("script", scriptName);
        warning.put("lines", lines);
        warnings.add(warning);
    }
}
