package ru.rasulov.workflow.impl.edit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.FunctionDescriptor;
import com.opensymphony.workflow.loader.ValidatorDescriptor;
import ru.rasulov.common.impl.ScriptRedaction.Redacted;
import ru.rasulov.workflow.api.dto.edit.OtherRuleDetails;
import ru.rasulov.workflow.impl.undo.WorkflowSnapshots;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static ru.rasulov.common.impl.ScriptRedaction.REDACTED;
import static ru.rasulov.common.impl.ScriptRedaction.redactValue;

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
    private static final Pattern PLAIN_SCRIPT_PATH = Pattern.compile("^[^\\s;]+\\.(?:groovy|java)$", Pattern.CASE_INSENSITIVE);

    private static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?i)(password|passwd|pwd|secret|token|api[_-]?key|auth|authorization|credential|private[_-]?key|webhook|access[_-]?key|bearer)");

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

    /** Whether the argument name says its value is a secret: such a value is masked as a whole. */
    static boolean sensitiveKey(String key) {
        return SENSITIVE_KEY.matcher(key).find();
    }

    /** A value of the argument {@code key} as a preview shows it: [REDACTED] for a sensitive key name, else with recognised secrets replaced. */
    static String shownArg(String key, String value) {
        return sensitiveKey(key) ? REDACTED : redactValue(value).text();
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

        ScriptSource found = findScript(args, consumed);
        String rawScriptPath = found.scriptPath();
        String rawScript = found.script();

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
            anyRedacted |= r.redacted();
            note = truncate(r.text(), MAX_NOTE_CHARS);
        }

        String scriptPath = null;
        if (rawScriptPath != null) {
            Redacted r = redactValue(rawScriptPath);
            anyRedacted |= r.redacted();
            scriptPath = truncate(r.text(), MAX_SCRIPT_PATH_CHARS);
        }

        String scriptPreview = null;
        Integer scriptLength = null;
        Boolean scriptTruncated = null;
        if (rawScript != null) {
            Redacted r = redactValue(rawScript);
            anyRedacted |= r.redacted();
            scriptLength = Integer.valueOf(r.text().length());
            scriptTruncated = Boolean.valueOf(r.text().length() > MAX_SCRIPT_PREVIEW_CHARS);
            scriptPreview = truncate(r.text(), MAX_SCRIPT_PREVIEW_CHARS);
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
                anyRedacted |= r.redacted();
                value = r.text();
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

    /** The script a rule runs: a path to a script file and/or inline text; both null when the rule has no script. */
    record ScriptSource(String scriptPath, String script) { }

    /** The script of a rule as {@link #extractOtherDetails} and {@code get_script_source} find it, from the raw arguments. */
    static ScriptSource scriptOf(Map<?, ?> rawArgs) {
        return findScript(sortedArgs(rawArgs), new LinkedHashSet<String>());
    }

    /**
     * Finds the script in the arguments by priority: {@code FIELD_SCRIPT_FILE_OR_SCRIPT}, then a path key
     * ({@code FIELD_SCRIPT_FILE}, {@code scriptFile}, {@code scriptPath}) with {@code FIELD_SCRIPT}, then
     * {@code FIELD_CONDITION}. The keys that carry it are added to {@code consumed}.
     */
    private static ScriptSource findScript(Map<String, String> args, Set<String> consumed) {
        String rawScriptPath = null;
        String rawScript = null;

        String combined = nonBlank(args.get(ARG_SCRIPT_FILE_OR_SCRIPT));
        if (combined != null) {
            consumed.add(ARG_SCRIPT_FILE_OR_SCRIPT);
            ScriptSource parsed = parseScriptValue(combined);
            rawScriptPath = parsed.scriptPath();
            rawScript = parsed.script();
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
                ScriptSource parsed = parseScriptValue(cond);
                rawScriptPath = parsed.scriptPath();
                rawScript = parsed.script();
            }
        }
        return new ScriptSource(rawScriptPath, rawScript);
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

    private static ScriptSource parseScriptValue(String raw) {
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
                        return new ScriptSource(path, script);
                    }
                }
            } catch (Exception ignored) {
                // Not valid JSON (e.g. a Groovy closure `{ it -> ... }`); treat as inline script below.
            }
        }
        if (trimmed.length() <= MAX_SCRIPT_PATH_CHARS
                && trimmed.indexOf('\n') < 0 && trimmed.indexOf('\r') < 0
                && PLAIN_SCRIPT_PATH.matcher(trimmed).matches()) {
            return new ScriptSource(trimmed, null);
        }
        return new ScriptSource(null, raw);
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
