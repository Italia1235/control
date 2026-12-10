package ru.rasulov.workflow.impl.edit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.FunctionDescriptor;
import com.opensymphony.workflow.loader.ValidatorDescriptor;
import ru.rasulov.workflow.api.dto.edit.OtherRuleDetails;
import ru.rasulov.workflow.impl.undo.WorkflowSnapshots;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Shared deterministic SHA-256 fingerprinting, {@code functionId} extraction, bounded redacted {@code OTHER} rule
 * details and per-response details budget for workflow rule readers. Never mutates the workflow descriptor.
 */
final class RuleDescriptorSupport {

    static final int MAX_NOTE_CHARS = 250;
    static final int MAX_SCRIPT_PATH_CHARS = 300;
    static final int MAX_SCRIPT_PREVIEW_CHARS = 500;
    static final int MAX_PARAMETERS_PER_RULE = 12;
    static final int MAX_PARAM_VALUE_CHARS = 200;
    static final int MAX_RESPONSE_DETAILS_CHARS = 16_000;

    private static final String ARG_CLASS = "class.name";
    private static final String ARG_CANNED = "canned-script";
    private static final String ARG_FUNCTION_ID = "FIELD_FUNCTION_ID";
    private static final String ARG_NOTES = "FIELD_NOTES";
    private static final String ARG_SCRIPT_FILE_OR_SCRIPT = "FIELD_SCRIPT_FILE_OR_SCRIPT";
    private static final String ARG_CONDITION = "FIELD_CONDITION";
    private static final String ARG_SCRIPT = "FIELD_SCRIPT";
    private static final String[] PATH_KEYS = {"FIELD_SCRIPT_FILE", "scriptFile", "scriptPath"};
    private static final Set<String> ALWAYS_EXCLUDED_PARAM_KEYS = Set.of(ARG_CLASS, ARG_CANNED, ARG_FUNCTION_ID);

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REDACTED = "[REDACTED]";
    private static final Pattern PLAIN_SCRIPT_PATH = Pattern.compile("^[^\\s;]+\\.(?:groovy|java)$", Pattern.CASE_INSENSITIVE);

    private static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?i)(password|passwd|pwd|secret|token|api[_-]?key|auth|authorization|credential|private[_-]?key|webhook|access[_-]?key|bearer)");

    private static final String SECRET_ASSIGN_KEYS =
            "password|passwd|secret|api[_-]?key|access[_-]?token|auth[_-]?token|private[_-]?key|client[_-]?secret|bearer[_-]?token";

    private static final Pattern PEM_PRIVATE_KEY = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern AUTH_HEADER = Pattern.compile(
            "(?i)(Authorization\\s*[:=]\\s*['\"]?(?:Bearer|Basic|Token)\\s+)(?!\\[REDACTED\\])[^\\s'\"\\r\\n,;]+");
    private static final Pattern BEARER_OR_BASIC = Pattern.compile(
            "(?i)\\b(Bearer|Basic)\\s+(?!\\[REDACTED\\])[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern URL_CREDENTIALS = Pattern.compile(
            "(https?://[^/\\s:@'\"]+:)(?!\\[REDACTED\\])[^/\\s@'\"]+(@)");
    private static final Pattern TOKEN_PREFIX = Pattern.compile(
            "\\b(?:ghp_|gho_|github_pat_|xox[baprs]-|glpat-|AKIA|sk-|AIza)[A-Za-z0-9_-]+");
    private static final Pattern ASSIGN_DOUBLE_QUOTED = Pattern.compile(
            "(?i)(\\b(?:" + SECRET_ASSIGN_KEYS + ")\\b\\s*[:=]\\s*\")(?!\\[REDACTED\\]\")[^\"]+(\")");
    private static final Pattern ASSIGN_SINGLE_QUOTED = Pattern.compile(
            "(?i)(\\b(?:" + SECRET_ASSIGN_KEYS + ")\\b\\s*[:=]\\s*')(?!\\[REDACTED\\]')[^']+(')");
    private static final Pattern ASSIGN_UNQUOTED = Pattern.compile(
            "(?i)(\\b(?:" + SECRET_ASSIGN_KEYS + ")\\b\\s*[:=]\\s*)(?!\\[REDACTED\\])(?![\"'])[^\\s;,)}\\]\\r\\n]+");

    /** Tracks the per-response 16,000-char budget across all OTHER rule details in one reader call. */
    static final class Budget {
        private int used;
        private boolean truncated;

        boolean truncated() {
            return truncated;
        }

        boolean tryConsume(int chars) {
            if (truncated || used + chars > MAX_RESPONSE_DETAILS_CHARS) {
                truncated = true;
                return false;
            }
            used += chars;
            return true;
        }
    }

    private RuleDescriptorSupport() { }

    // ---- fingerprints (always over raw unmodified descriptor) --------------------------------------------------

    static String validatorFingerprint(ValidatorDescriptor descriptor) {
        Map<String, Object> canonical = new TreeMap<String, Object>();
        canonical.put("args", sortedArgs(descriptor.getArgs()));
        canonical.put("kind", "validator");
        canonical.put("name", descriptor.getName());
        canonical.put("type", descriptor.getType());
        return WorkflowSnapshots.hash(WorkflowSnapshots.json(canonical));
    }

    static String conditionFingerprint(ConditionDescriptor descriptor) {
        Map<String, Object> canonical = new TreeMap<String, Object>();
        canonical.put("args", sortedArgs(descriptor.getArgs()));
        canonical.put("kind", "condition");
        canonical.put("name", descriptor.getName());
        canonical.put("negate", descriptor.isNegate());
        canonical.put("type", descriptor.getType());
        return WorkflowSnapshots.hash(WorkflowSnapshots.json(canonical));
    }

    static String compoundFingerprint(String normalizedOperator, List<String> childFingerprints) {
        Map<String, Object> canonical = new TreeMap<String, Object>();
        canonical.put("children", childFingerprints);
        canonical.put("kind", "conditions");
        canonical.put("operator", normalizedOperator);
        return WorkflowSnapshots.hash(WorkflowSnapshots.json(canonical));
    }

    static String functionFingerprint(FunctionDescriptor descriptor) {
        Map<String, Object> canonical = new TreeMap<String, Object>();
        canonical.put("args", sortedArgs(descriptor.getArgs()));
        canonical.put("kind", "function");
        canonical.put("name", descriptor.getName());
        canonical.put("type", descriptor.getType());
        return WorkflowSnapshots.hash(WorkflowSnapshots.json(canonical));
    }

    static String functionId(Map<?, ?> args) {
        if (args == null) return null;
        Object raw = args.get(ARG_FUNCTION_ID);
        if (raw == null) return null;
        String trimmed = String.valueOf(raw).trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    // ---- OTHER rule details extraction, redaction and limits ---------------------------------------------------

    static OtherRuleDetails extractOtherDetails(Map<?, ?> rawArgs, Budget budget) {
        Map<String, String> args = sortedArgs(rawArgs);
        Set<String> consumed = new LinkedHashSet<String>(ALWAYS_EXCLUDED_PARAM_KEYS);

        String rawNote = nonBlankTrimmed(args.get(ARG_NOTES));
        if (args.containsKey(ARG_NOTES)) consumed.add(ARG_NOTES);

        String rawScriptPath = null;
        String rawScript = null;

        String combined = nonBlank(args.get(ARG_SCRIPT_FILE_OR_SCRIPT));
        if (combined != null) {
            consumed.add(ARG_SCRIPT_FILE_OR_SCRIPT);
            ScriptPair parsed = parseScriptValue(combined);
            rawScriptPath = parsed.scriptPath;
            rawScript = parsed.script;
        }
        if (rawScriptPath == null && rawScript == null) {
            for (String pathKey : PATH_KEYS) {
                String candidate = nonBlankTrimmed(args.get(pathKey));
                if (candidate != null) {
                    consumed.add(pathKey);
                    rawScriptPath = candidate;
                    break;
                }
            }
            String inline = nonBlank(args.get(ARG_SCRIPT));
            if (inline != null) {
                consumed.add(ARG_SCRIPT);
                rawScript = inline;
            }
        }
        if (rawScriptPath == null && rawScript == null) {
            String cond = nonBlank(args.get(ARG_CONDITION));
            if (cond != null) {
                consumed.add(ARG_CONDITION);
                ScriptPair parsed = parseScriptValue(cond);
                rawScriptPath = parsed.scriptPath;
                rawScript = parsed.script;
            }
        }

        List<Map.Entry<String, String>> remaining = new java.util.ArrayList<Map.Entry<String, String>>();
        for (Map.Entry<String, String> entry : args.entrySet()) {
            if (consumed.contains(entry.getKey())) continue;
            if (nonBlank(entry.getValue()) == null) continue;
            remaining.add(entry);
        }

        if (rawNote == null && rawScriptPath == null && rawScript == null && remaining.isEmpty()) {
            return null;
        }
        if (budget.truncated()) {
            return OtherRuleDetails.omittedDueToBudget();
        }

        boolean anyRedacted = false;

        String note = null;
        if (rawNote != null) {
            Redacted r = redactValue(rawNote);
            anyRedacted |= r.redacted;
            note = truncate(r.text, MAX_NOTE_CHARS);
        }

        String scriptPath = null;
        if (rawScriptPath != null) {
            Redacted r = redactValue(rawScriptPath);
            anyRedacted |= r.redacted;
            scriptPath = truncate(r.text, MAX_SCRIPT_PATH_CHARS);
        }

        String scriptPreview = null;
        Integer scriptLength = null;
        Boolean scriptTruncated = null;
        if (rawScript != null) {
            Redacted r = redactValue(rawScript);
            anyRedacted |= r.redacted;
            scriptLength = Integer.valueOf(r.text.length());
            scriptTruncated = Boolean.valueOf(r.text.length() > MAX_SCRIPT_PREVIEW_CHARS);
            scriptPreview = truncate(r.text, MAX_SCRIPT_PREVIEW_CHARS);
        }

        Map<String, String> parameters = new LinkedHashMap<String, String>();
        boolean paramsTruncated = remaining.size() > MAX_PARAMETERS_PER_RULE;
        int limit = Math.min(remaining.size(), MAX_PARAMETERS_PER_RULE);
        for (int i = 0; i < limit; i++) {
            Map.Entry<String, String> entry = remaining.get(i);
            String key = entry.getKey();
            String value;
            if (SENSITIVE_KEY.matcher(key).find()) {
                value = REDACTED;
                anyRedacted = true;
            } else {
                Redacted r = redactValue(entry.getValue());
                anyRedacted |= r.redacted;
                value = r.text;
            }
            if (value.length() > MAX_PARAM_VALUE_CHARS) {
                value = truncate(value, MAX_PARAM_VALUE_CHARS);
                paramsTruncated = true;
            }
            parameters.put(key, value);
        }

        int cost = budgetCost(note, scriptPath, scriptPreview, parameters);
        if (!budget.tryConsume(cost)) {
            return OtherRuleDetails.omittedDueToBudget();
        }

        return new OtherRuleDetails(
                note,
                scriptPath,
                scriptPreview,
                scriptLength,
                scriptTruncated,
                parameters.isEmpty() ? null : parameters,
                paramsTruncated ? Boolean.TRUE : null,
                anyRedacted ? Boolean.TRUE : null,
                null);
    }

    private static int budgetCost(String note, String scriptPath, String scriptPreview, Map<String, String> parameters) {
        int sum = 0;
        if (note != null) sum += note.length();
        if (scriptPath != null) sum += scriptPath.length();
        if (scriptPreview != null) sum += scriptPreview.length();
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            sum += entry.getKey().length() + entry.getValue().length();
        }
        return sum;
    }

    private record ScriptPair(String scriptPath, String script) { }

    private static ScriptPair parseScriptValue(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode node = JSON.readTree(trimmed);
                if (node != null && node.isObject() && (node.has("script") || node.has("scriptPath"))) {
                    String path = node.has("scriptPath") && node.get("scriptPath").isTextual()
                            ? nonBlankTrimmed(node.get("scriptPath").textValue()) : null;
                    String script = node.has("script") && node.get("script").isTextual()
                            ? nonBlank(node.get("script").textValue()) : null;
                    if (path != null || script != null) {
                        return new ScriptPair(path, script);
                    }
                }
            } catch (Exception ignored) {
                // Not valid JSON (e.g. a Groovy closure `{ it -> ... }`); treat as inline script below.
            }
        }
        if (trimmed.length() <= MAX_SCRIPT_PATH_CHARS
                && trimmed.indexOf('\n') < 0 && trimmed.indexOf('\r') < 0
                && PLAIN_SCRIPT_PATH.matcher(trimmed).matches()) {
            return new ScriptPair(trimmed, null);
        }
        return new ScriptPair(null, raw);
    }

    private record Redacted(String text, boolean redacted) { }

    private static Redacted redactValue(String input) {
        String current = input;
        current = PEM_PRIVATE_KEY.matcher(current).replaceAll(REDACTED);
        current = AUTH_HEADER.matcher(current).replaceAll("$1" + REDACTED);
        current = BEARER_OR_BASIC.matcher(current).replaceAll("$1 " + REDACTED);
        current = URL_CREDENTIALS.matcher(current).replaceAll("$1" + REDACTED + "$2");
        current = TOKEN_PREFIX.matcher(current).replaceAll(REDACTED);
        current = ASSIGN_DOUBLE_QUOTED.matcher(current).replaceAll("$1" + REDACTED + "$2");
        current = ASSIGN_SINGLE_QUOTED.matcher(current).replaceAll("$1" + REDACTED + "$2");
        current = ASSIGN_UNQUOTED.matcher(current).replaceAll("$1" + REDACTED);
        return new Redacted(current, !current.equals(input));
    }

    private static String truncate(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        return text.substring(0, maxChars - 3) + "...";
    }

    private static Map<String, String> sortedArgs(Map<?, ?> args) {
        Map<String, String> sorted = new TreeMap<String, String>();
        if (args == null) return sorted;
        for (Map.Entry<?, ?> entry : args.entrySet()) {
            if (entry.getKey() == null) continue;
            sorted.put(String.valueOf(entry.getKey()), entry.getValue() == null ? null : String.valueOf(entry.getValue()));
        }
        return sorted;
    }

    private static String nonBlank(String value) {
        return value == null || value.trim().isEmpty() ? null : value;
    }

    private static String nonBlankTrimmed(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
