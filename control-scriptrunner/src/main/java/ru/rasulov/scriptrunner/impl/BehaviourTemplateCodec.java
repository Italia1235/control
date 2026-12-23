package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Configuration;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Field;
import ru.rasulov.scriptrunner.impl.BehaviourSource.FieldScript;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Mapping;
import ru.rasulov.scriptrunner.impl.BehaviourSource.MappingKind;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ProjectPair;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Script;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ScriptKind;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteRequest;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Deterministic generator, parser, and full-regeneration verifier for Control-managed ScriptRunner Behaviours.
 * Ownership is never trusted from a comment prefix alone: decoded typed metadata is regenerated into the full
 * initialiser and controlling-field scripts and compared byte-for-byte against the installed configuration.
 */
final class BehaviourTemplateCodec {
    private static final int LEGACY_VERSION = 1;
    private static final int TEMPLATE_VERSION = 2;
    private static final String HEADER = "// control-behaviour:v";
    private static final Pattern POSITIVE_DECIMAL = Pattern.compile("[1-9][0-9]*");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Comparator<ProjectPair> PAIR_ORDER = Comparator
            .comparing(ProjectPair::projectId)
            .thenComparing(ProjectPair::issueTypeId);

    private static final Comparator<RuleCondition> CONDITION_ORDER = Comparator
            .comparingInt((RuleCondition c) -> c.kind().ordinal())
            .thenComparing(c -> nonNull(c.fieldId()))
            .thenComparing(c -> nonNull(c.id()))
            .thenComparing(c -> nonNull(c.equalsValue()))
            .thenComparing(c -> c.operator() == null ? "" : c.operator().name())
            .thenComparing(c -> c.children().isEmpty() ? "" : conditionJson(c).toString());

    private BehaviourTemplateCodec() { }

    enum Form { CREATE, EDIT }

    enum ConditionKind { FIELD, STATUS, ROLE, ANY, ALL }
    enum Presence { IS_EMPTY, IS_NOT_EMPTY }
    static final int MAX_GROUP_DEPTH = 2;

    record RuleCondition(ConditionKind kind, String fieldId, String equalsValue, String id,
                         Presence operator, List<RuleCondition> children) {
        RuleCondition {
            Objects.requireNonNull(kind, "kind");
            if (kind != ConditionKind.FIELD && operator != null) {
                throw new IllegalArgumentException("Only FIELD supports a presence operator.");
            }
            if (kind != ConditionKind.ANY && kind != ConditionKind.ALL && !children.isEmpty()) {
                throw new IllegalArgumentException("Only ANY and ALL accept conditions.");
            }
            switch (kind) {
                case ANY, ALL -> {
                    if (children.isEmpty() || fieldId != null || id != null || equalsValue != null) {
                        throw new IllegalArgumentException(kind + " requires a non-empty conditions array.");
                    }
                    if (new LinkedHashSet<>(children).size() != children.size()) {
                        throw new IllegalArgumentException("Duplicate condition in " + kind + ".");
                    }
                    children = children.stream().sorted(CONDITION_ORDER).toList();
                }
                case FIELD -> {
                    if (blank(fieldId) || hasLineBreak(fieldId)) {
                        throw new IllegalArgumentException("FIELD condition requires non-blank single-line field.");
                    }
                    if ((equalsValue == null) == (operator == null)) {
                        throw new IllegalArgumentException("FIELD requires exactly one of equals or operator.");
                    }
                    if (id != null) throw new IllegalArgumentException("FIELD condition must not set id.");
                }
                case STATUS, ROLE -> {
                    validatePositiveDecimal(id, kind + " id");
                    if (fieldId != null || equalsValue != null) {
                        throw new IllegalArgumentException(kind + " condition must not set field or equals.");
                    }
                }
            }
        }

        static RuleCondition field(String fieldId, String equalsValue) {
            return new RuleCondition(ConditionKind.FIELD, fieldId, equalsValue, null, null, List.of());
        }

        static RuleCondition presence(String fieldId, Presence operator) {
            return new RuleCondition(ConditionKind.FIELD, fieldId, null, null, operator, List.of());
        }

        static RuleCondition group(ConditionKind kind, List<RuleCondition> children) {
            return new RuleCondition(kind, null, null, null, null, children);
        }

        private void collectLeaves(List<RuleCondition> out) {
            if (children.isEmpty()) out.add(this);
            else for (RuleCondition child : children) child.collectLeaves(out);
        }

        static RuleCondition status(String id) {
            return new RuleCondition(ConditionKind.STATUS, null, null, id, null, List.of());
        }

        static RuleCondition role(String id) {
            return new RuleCondition(ConditionKind.ROLE, null, null, id, null, List.of());
        }
    }

    record ActionBranch(Boolean visible, Boolean required, Boolean readOnly, boolean hasDefault, String defaultValue) {
        ActionBranch {
            if (!hasDefault && defaultValue != null) {
                throw new IllegalArgumentException("defaultValue requires hasDefault=true.");
            }
            if (visible == null && required == null && readOnly == null && !hasDefault) {
                throw new IllegalArgumentException("Action branch must specify at least one property.");
            }
            if (Boolean.FALSE.equals(visible) && Boolean.TRUE.equals(required)) {
                throw new IllegalArgumentException("Action branch cannot both hide and require a field.");
            }
        }

        boolean sameKeySet(ActionBranch other) {
            return other != null
                    && (visible != null) == (other.visible != null)
                    && (required != null) == (other.required != null)
                    && (readOnly != null) == (other.readOnly != null)
                    && hasDefault == other.hasDefault;
        }

        Set<String> propertyKeys() {
            Set<String> keys = new LinkedHashSet<>();
            if (visible != null) keys.add("visible");
            if (required != null) keys.add("required");
            if (readOnly != null) keys.add("readOnly");
            if (hasDefault) keys.add("default");
            return keys;
        }
    }

    record Rule(Form form, String targetFieldId, List<RuleCondition> when,
                ActionBranch thenBranch, ActionBranch otherwiseBranch) {
        Rule {
            Objects.requireNonNull(form, "form");
            if (blank(targetFieldId)) throw new IllegalArgumentException("Rule target field must not be blank.");
            if (when == null || when.isEmpty()) throw new IllegalArgumentException("Rule when conditions must not be empty.");
            Objects.requireNonNull(thenBranch, "thenBranch");
            Objects.requireNonNull(otherwiseBranch, "otherwiseBranch");
            if (!thenBranch.sameKeySet(otherwiseBranch)) {
                throw new IllegalArgumentException("Rule then and otherwise branches must declare the exact same keys.");
            }
            Set<RuleCondition> seen = new LinkedHashSet<>();
            for (RuleCondition condition : when) {
                Objects.requireNonNull(condition, "condition");
                if (!seen.add(condition)) {
                    throw new IllegalArgumentException("Duplicate condition in rule when clause.");
                }
            }
            when = when.stream().sorted(CONDITION_ORDER).toList();
            if (form == Form.CREATE && leaves(when).stream().anyMatch(c -> c.kind() == ConditionKind.STATUS)) {
                throw new IllegalArgumentException("STATUS condition is only supported on EDIT form.");
            }
        }

        List<RuleCondition> leaves() {
            return leaves(when);
        }

        private static List<RuleCondition> leaves(List<RuleCondition> conditions) {
            if (conditions.stream().allMatch(c -> c.children().isEmpty())) return conditions;
            List<RuleCondition> result = new ArrayList<>();
            for (RuleCondition c : conditions) c.collectLeaves(result);
            return result;
        }

        Set<String> controllingFields() {
            Set<String> ids = new LinkedHashSet<>();
            for (RuleCondition c : leaves()) {
                if (c.kind() == ConditionKind.FIELD) ids.add(c.fieldId());
            }
            return ids;
        }
    }

    // Preserve the original bytes and UNCHANGED semantics for rules supported by Control 1.4.1.
    static int versionFor(List<Rule> rules) {
        for (Rule rule : rules) {
            for (RuleCondition c : rule.when()) {
                if (c.operator() != null || !c.children().isEmpty()) return TEMPLATE_VERSION;
            }
        }
        return LEGACY_VERSION;
    }

    // Only select controls use Jira's "-1" empty sentinel. Persist their IDs for offline regeneration.
    record ManagedSpec(int version, List<ProjectPair> mappings, List<Rule> rules, Set<String> presenceSelects) {
        ManagedSpec {
            presenceSelects = Set.copyOf(presenceSelects);
            if (mappings == null || mappings.isEmpty()) {
                throw new IllegalArgumentException("Mappings must not be empty.");
            }
            Set<ProjectPair> seenMappings = new LinkedHashSet<>();
            for (ProjectPair pair : mappings) {
                Objects.requireNonNull(pair, "mapping");
                if (!seenMappings.add(pair)) {
                    throw new IllegalArgumentException("Duplicate mapping pair: " + pair.projectId() + ":" + pair.issueTypeId());
                }
            }
            mappings = seenMappings.stream().sorted(PAIR_ORDER).toList();

            if (rules == null || rules.isEmpty()) {
                throw new IllegalArgumentException("Rules must not be empty.");
            }
            List<Rule> normalizedRules = rules.stream()
                    .map(r -> Objects.requireNonNull(r, "rule"))
                    .sorted(Comparator.comparing(BehaviourTemplateCodec::canonicalRuleKey))
                    .toList();

            Set<String> propertyWriters = new LinkedHashSet<>();
            Map<Form, Set<String>> controllingByForm = new EnumMap<>(Form.class);
            for (Rule r : normalizedRules) {
                for (String key : r.thenBranch().propertyKeys()) {
                    String writerKey = r.form().name() + "|" + r.targetFieldId() + "|" + key;
                    if (!propertyWriters.add(writerKey)) {
                        throw new IllegalArgumentException("Multiple rules write '" + key + "' for target '"
                                + r.targetFieldId() + "' on " + r.form() + ".");
                    }
                }
                controllingByForm.computeIfAbsent(r.form(), ignored -> new LinkedHashSet<>())
                        .addAll(r.controllingFields());
            }
            for (Rule r : normalizedRules) {
                if (r.thenBranch().hasDefault()
                        && controllingByForm.getOrDefault(r.form(), Set.of()).contains(r.targetFieldId())) {
                    throw new IllegalArgumentException("Cannot set default value on controlling field '"
                            + r.targetFieldId() + "' on " + r.form() + ".");
                }
            }
            if (version != versionFor(normalizedRules) || (version == LEGACY_VERSION && !presenceSelects.isEmpty())) {
                throw new IllegalArgumentException("Unsupported template version for these rules: " + version);
            }
            validateCrossRuleVisibilityRequired(normalizedRules);
            rules = normalizedRules;
        }

        Set<String> targetFields() {
            Set<String> targets = new LinkedHashSet<>();
            for (Rule r : rules) targets.add(r.targetFieldId());
            return targets;
        }

        Set<String> controllingFields() {
            Set<String> controls = new LinkedHashSet<>();
            for (Rule r : rules) controls.addAll(r.controllingFields());
            return controls;
        }
    }

    sealed interface DecodeResult permits DecodeResult.Managed, DecodeResult.Unmanaged {
        record Managed(ManagedSpec spec) implements DecodeResult { }
        record Unmanaged(String reason) implements DecodeResult { }
    }

    /** Generates the full deterministic WriteRequest (initialiser + controlling-field scripts). */
    static WriteRequest render(String name, ManagedSpec spec) {
        Objects.requireNonNull(spec, "spec");
        String initScript = renderInitialiser(spec);
        Map<String, List<Rule>> byControlField = new TreeMap<>();
        for (Rule rule : spec.rules()) {
            for (String fieldId : rule.controllingFields()) {
                byControlField.computeIfAbsent(fieldId, ignored -> new ArrayList<>()).add(rule);
            }
        }
        List<FieldScript> fieldScripts = new ArrayList<>(byControlField.size());
        for (Map.Entry<String, List<Rule>> entry : byControlField.entrySet()) {
            fieldScripts.add(new FieldScript(entry.getKey(),
                    renderScript(HEADER + spec.version() + ":field:" + entry.getKey(), spec, entry.getValue())));
        }
        return new WriteRequest(name, "", spec.mappings(), initScript, fieldScripts);
    }

    /**
     * Verifies whether an installed Behaviour configuration is an unmodified Control-managed Behaviour.
     * Decodes the embedded versioned metadata, regenerates the full expected configuration, and compares
     * mappings, initialiser, and every field rule/script byte-for-byte.
     */
    static DecodeResult verifyAndDecode(Configuration config) {
        Objects.requireNonNull(config, "config");
        if (config.disabled()) {
            return new DecodeResult.Unmanaged("Behaviour is disabled and cannot be modified by Control.");
        }
        if (config.description() != null && !config.description().isEmpty()) {
            return new DecodeResult.Unmanaged("Behaviour has an externally configured description.");
        }
        if (config.guideWorkflow() != null && !config.guideWorkflow().isEmpty()) {
            return new DecodeResult.Unmanaged("Behaviour has an externally configured guide workflow.");
        }
        if (config.mappings().isEmpty()) {
            return new DecodeResult.Unmanaged("Behaviour has no project mappings.");
        }
        Set<ProjectPair> actualPairs = new LinkedHashSet<>();
        for (Mapping mapping : config.mappings()) {
            if (mapping.kind() != MappingKind.PROJECT || mapping.wildcard()) {
                return new DecodeResult.Unmanaged("Behaviour uses unsupported wildcard or portal mappings.");
            }
            try {
                actualPairs.add(new ProjectPair(mapping.scopeId(), mapping.typeId()));
            } catch (IllegalArgumentException invalid) {
                return new DecodeResult.Unmanaged("Behaviour has invalid mapping identifiers.");
            }
        }
        Script init = config.initialiser();
        if (init == null || init.kind() != ScriptKind.INLINE || blank(init.value())) {
            return new DecodeResult.Unmanaged("Behaviour does not have a Control-managed inline initialiser.");
        }
        if (init.hasParameters()) {
            return new DecodeResult.Unmanaged("Behaviour initialiser has externally configured script parameters.");
        }
        String initText = init.value();
        int newline = initText.indexOf('\n');
        String firstLine = newline < 0 ? initText : initText.substring(0, newline);
        if (firstLine.endsWith("\r")) firstLine = firstLine.substring(0, firstLine.length() - 1);
        if (!firstLine.startsWith(HEADER + LEGACY_VERSION + ":") && !firstLine.startsWith(HEADER + TEMPLATE_VERSION + ":")) {
            return new DecodeResult.Unmanaged("Behaviour is not managed by Control.");
        }
        String encoded = firstLine.substring(firstLine.indexOf(':', HEADER.length()) + 1);
        if (encoded.isEmpty()) {
            return new DecodeResult.Unmanaged("Behaviour metadata header is empty.");
        }

        ManagedSpec decoded;
        try {
            byte[] rawJson = Base64.getUrlDecoder().decode(encoded);
            JsonNode tree = JSON.readTree(rawJson);
            decoded = parseSpecJson(tree);
        } catch (Exception invalid) {
            return new DecodeResult.Unmanaged("Behaviour metadata could not be decoded as a valid Control specification.");
        }

        Set<ProjectPair> declaredPairs = new LinkedHashSet<>(decoded.mappings());
        if (!actualPairs.equals(declaredPairs)) {
            return new DecodeResult.Unmanaged("Behaviour mappings do not match the Control-managed definition.");
        }

        WriteRequest expected = render(config.name(), decoded);
        if (!expected.initialiserScript().equals(initText)) {
            return new DecodeResult.Unmanaged("Behaviour initialiser code does not match the Control-managed template.");
        }
        if (config.fields().size() != expected.fieldScripts().size()) {
            return new DecodeResult.Unmanaged("Behaviour field configuration does not match the Control-managed template.");
        }
        for (int i = 0; i < expected.fieldScripts().size(); i++) {
            Field actualField = config.fields().get(i);
            FieldScript expectedField = expected.fieldScripts().get(i);
            if (!expectedField.fieldId().equals(actualField.id())
                    || actualField.hidden() || actualField.required() || actualField.readOnly()
                    || !actualField.when().isEmpty() || !actualField.except().isEmpty()
                    || actualField.script() == null
                    || actualField.script().kind() != ScriptKind.INLINE
                    || actualField.script().hasParameters()
                    || !expectedField.script().equals(actualField.script().value())) {
                return new DecodeResult.Unmanaged("Behaviour field rules or scripts do not match the Control-managed template.");
            }
        }
        return new DecodeResult.Managed(decoded);
    }

    static ObjectNode toSpecJson(ManagedSpec spec) {
        ObjectNode root = JSON.createObjectNode();
        root.put("version", spec.version());
        ArrayNode mappings = root.putArray("mappings");
        for (ProjectPair pair : spec.mappings()) {
            ObjectNode m = mappings.addObject();
            m.put("projectId", pair.projectId());
            m.put("issueTypeId", pair.issueTypeId());
        }
        if (!spec.presenceSelects().isEmpty()) {
            ArrayNode selects = root.putArray("presenceSelects");
            spec.presenceSelects().stream().sorted().forEach(selects::add);
        }
        ArrayNode rules = root.putArray("rules");
        for (Rule rule : spec.rules()) {
            rules.add(toRuleJson(rule));
        }
        return root;
    }

    static ManagedSpec parseSpecJson(JsonNode root) {
        if (root == null || !root.isObject()) throw new IllegalArgumentException("Spec JSON must be an object.");
        Set<String> selects = new LinkedHashSet<>();
        if (root.has("presenceSelects")) {
            requireExactFields(root, Set.of("version", "mappings", "rules", "presenceSelects"));
            JsonNode ids = root.get("presenceSelects");
            if (!ids.isArray()) throw new IllegalArgumentException("presenceSelects must be an array.");
            for (JsonNode id : ids) {
                if (!id.isTextual() || !selects.add(id.textValue())) {
                    throw new IllegalArgumentException("Invalid presenceSelects ID.");
                }
            }
        } else {
            requireExactFields(root, Set.of("version", "mappings", "rules"));
        }
        JsonNode versionNode = root.get("version");
        if (!versionNode.isInt()) throw new IllegalArgumentException("version must be an integer.");
        int version = versionNode.asInt();

        JsonNode mappingsNode = root.get("mappings");
        if (!mappingsNode.isArray()) throw new IllegalArgumentException("mappings must be an array.");
        List<ProjectPair> mappings = new ArrayList<>();
        for (JsonNode item : mappingsNode) {
            if (!item.isObject()) throw new IllegalArgumentException("mapping entry must be an object.");
            requireExactFields(item, Set.of("projectId", "issueTypeId"));
            mappings.add(new ProjectPair(requireText(item, "projectId"), requireText(item, "issueTypeId")));
        }

        JsonNode rulesNode = root.get("rules");
        if (!rulesNode.isArray()) throw new IllegalArgumentException("rules must be an array.");
        List<Rule> rules = new ArrayList<>();
        for (JsonNode item : rulesNode) {
            rules.add(parseRuleJson(item));
        }
        return new ManagedSpec(version, mappings, rules, selects);
    }

    static ObjectNode conditionJson(RuleCondition c) {
        ObjectNode node = JSON.createObjectNode();
        node.put("kind", c.kind().name());
        if (!c.children().isEmpty()) {
            ArrayNode children = node.putArray("conditions");
            for (RuleCondition child : c.children()) children.add(conditionJson(child));
        } else if (c.kind() == ConditionKind.FIELD) {
            node.put("field", c.fieldId());
            if (c.operator() == null) node.put("equals", c.equalsValue());
            else node.put("operator", c.operator().name());
        } else {
            node.put("id", c.id());
        }
        return node;
    }

    private static ObjectNode toRuleJson(Rule rule) {
        ObjectNode node = JSON.createObjectNode();
        node.put("form", rule.form().name());
        node.put("target", rule.targetFieldId());
        ArrayNode when = node.putArray("when");
        for (RuleCondition c : rule.when()) when.add(conditionJson(c));
        node.set("then", toBranchJson(rule.thenBranch()));
        node.set("otherwise", toBranchJson(rule.otherwiseBranch()));
        return node;
    }

    private static ObjectNode toBranchJson(ActionBranch branch) {
        ObjectNode node = JSON.createObjectNode();
        if (branch.visible() != null) node.put("visible", branch.visible());
        if (branch.required() != null) node.put("required", branch.required());
        if (branch.readOnly() != null) node.put("readOnly", branch.readOnly());
        if (branch.hasDefault()) {
            if (branch.defaultValue() == null) node.putNull("default");
            else node.put("default", branch.defaultValue());
        }
        return node;
    }

    private static Rule parseRuleJson(JsonNode node) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("rule must be an object.");
        requireExactFields(node, Set.of("form", "target", "when", "then", "otherwise"));
        Form form = Form.valueOf(requireText(node, "form"));
        String target = requireText(node, "target");
        JsonNode whenNode = node.get("when");
        if (!whenNode.isArray()) throw new IllegalArgumentException("when must be an array.");
        return new Rule(form, target, parseConditions(whenNode, 0), parseBranchJson(node.get("then")), parseBranchJson(node.get("otherwise")));
    }

    private static List<RuleCondition> parseConditions(JsonNode items, int depth) {
        if (!items.isArray() || depth > MAX_GROUP_DEPTH) throw new IllegalArgumentException("Invalid condition group.");
        List<RuleCondition> conditions = new ArrayList<>();
        for (JsonNode cn : items) {
            if (!cn.isObject()) throw new IllegalArgumentException("condition must be an object.");
            ConditionKind kind = ConditionKind.valueOf(requireText(cn, "kind"));
            if (kind == ConditionKind.ANY || kind == ConditionKind.ALL) {
                requireExactFields(cn, Set.of("kind", "conditions"));
                conditions.add(RuleCondition.group(kind, parseConditions(cn.get("conditions"), depth + 1)));
            } else if (kind == ConditionKind.FIELD && cn.has("operator")) {
                requireExactFields(cn, Set.of("kind", "field", "operator"));
                conditions.add(RuleCondition.presence(requireText(cn, "field"), Presence.valueOf(requireText(cn, "operator"))));
            } else if (kind == ConditionKind.FIELD) {
                requireExactFields(cn, Set.of("kind", "field", "equals"));
                conditions.add(RuleCondition.field(requireText(cn, "field"), requireText(cn, "equals")));
            } else if (kind == ConditionKind.STATUS) {
                requireExactFields(cn, Set.of("kind", "id"));
                conditions.add(RuleCondition.status(requireText(cn, "id")));
            } else {
                requireExactFields(cn, Set.of("kind", "id"));
                conditions.add(RuleCondition.role(requireText(cn, "id")));
            }
        }
        return conditions;
    }

    private static ActionBranch parseBranchJson(JsonNode node) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("action branch must be an object.");
        Boolean visible = null;
        Boolean required = null;
        Boolean readOnly = null;
        boolean hasDefault = false;
        String defaultValue = null;
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            switch (key) {
                case "visible" -> {
                    if (!val.isBoolean()) throw new IllegalArgumentException("visible must be boolean.");
                    visible = val.asBoolean();
                }
                case "required" -> {
                    if (!val.isBoolean()) throw new IllegalArgumentException("required must be boolean.");
                    required = val.asBoolean();
                }
                case "readOnly" -> {
                    if (!val.isBoolean()) throw new IllegalArgumentException("readOnly must be boolean.");
                    readOnly = val.asBoolean();
                }
                case "default" -> {
                    hasDefault = true;
                    if (val.isNull()) {
                        defaultValue = null;
                    } else if (val.isTextual()) {
                        defaultValue = val.asText();
                    } else {
                        throw new IllegalArgumentException("default must be string or null.");
                    }
                }
                default -> throw new IllegalArgumentException("Unknown action branch key: " + key);
            }
        }
        return new ActionBranch(visible, required, readOnly, hasDefault, defaultValue);
    }

    private static String renderInitialiser(ManagedSpec spec) {
        String encoded;
        try {
            byte[] jsonBytes = JSON.writeValueAsBytes(toSpecJson(spec));
            encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonBytes);
        } catch (Exception failed) {
            throw new IllegalStateException("Could not encode Behaviour specification.", failed);
        }
        return renderScript(HEADER + spec.version() + ":" + encoded, spec, spec.rules());
    }

    private static String renderScript(String headerLine, ManagedSpec spec, List<Rule> rules) {
        List<ProjectPair> mappings = spec.mappings();
        boolean usesField = false;
        boolean usesStatus = false;
        boolean usesRole = false;
        boolean usesDefault = false;
        for (Rule r : rules) {
            for (RuleCondition c : r.leaves()) {
                if (c.kind() == ConditionKind.FIELD) usesField = true;
                else if (c.kind() == ConditionKind.STATUS) usesStatus = true;
                else if (c.kind() == ConditionKind.ROLE) usesRole = true;
            }
            if ((r.thenBranch().hasDefault() && r.thenBranch().defaultValue() != null)
                    || (r.otherwiseBranch().hasDefault() && r.otherwiseBranch().defaultValue() != null)) {
                usesDefault = true;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append(headerLine).append('\n');
        sb.append("def __ctx = getIssueContext()\n");
        sb.append("if (__ctx == null) return\n");
        sb.append("def __pid = __ctx.getProjectId()?.toString()\n");
        sb.append("def __itid = __ctx.getIssueTypeId()?.toString()\n");
        sb.append("if (!(__pid != null && __itid != null && (");
        for (int i = 0; i < mappings.size(); i++) {
            if (i > 0) sb.append(" || ");
            ProjectPair pair = mappings.get(i);
            sb.append("(__pid == ").append(groovySingleQuoted(pair.projectId()))
                    .append(" && __itid == ").append(groovySingleQuoted(pair.issueTypeId())).append(')');
        }
        sb.append("))) return\n");
        sb.append("def __issue = getUnderlyingIssue()\n");
        sb.append("boolean __isCreate = (__issue == null)\n");
        sb.append("boolean __isEdit = (__issue != null && getAction() == null)\n");
        sb.append("if (!__isCreate && !__isEdit) return\n");

        if (usesField) {
            sb.append("def __readFormVal = { __f ->\n");
            sb.append("    def __v = __f.getFormValue()\n");
            sb.append("    if (__v == null) return ''\n");
            sb.append("    if (__v instanceof Collection) {\n");
            sb.append("        if (__v.isEmpty()) return ''\n");
            sb.append("        __v = __v.iterator().next()\n");
            sb.append("        if (__v == null) return ''\n");
            sb.append("    }\n");
            sb.append("    if (__v.metaClass.respondsTo(__v, 'getOptionId')) {\n");
            sb.append("        def __oid = __v.getOptionId()\n");
            sb.append("        return __oid == null ? '' : __oid.toString()\n");
            sb.append("    }\n");
            sb.append("    return __v.toString()\n");
            sb.append("}\n");
        }
        if (usesStatus) {
            sb.append("def __statusId = __issue == null ? null : (__issue.getStatusId()?.toString() ?: __issue.getStatus()?.getId()?.toString())\n");
        }
        if (usesRole) {
            sb.append("def __inRole = { long __roleId ->\n");
            sb.append("    def __proj = __ctx.getProjectObject()\n");
            sb.append("    def __user = com.atlassian.jira.component.ComponentAccessor.getJiraAuthenticationContext()?.getLoggedInUser()\n");
            sb.append("    def __rm = com.atlassian.jira.component.ComponentAccessor.getComponent(com.atlassian.jira.security.roles.ProjectRoleManager)\n");
            sb.append("    if (__proj == null || __user == null || __rm == null) return false\n");
            sb.append("    def __role = __rm.getProjectRole(__roleId)\n");
            sb.append("    return __role != null && __rm.isUserInProjectRole(__user, __role, __proj)\n");
            sb.append("}\n");
        }
        if (usesDefault) {
            sb.append("def __isEmptyVal = { __f ->\n");
            sb.append("    def __v = __f.getFormValue()\n");
            sb.append("    if (__v == null) return true\n");
            sb.append("    if (__v instanceof Collection) return __v.isEmpty()\n");
            sb.append("    return __v.toString().isEmpty()\n");
            sb.append("}\n");
        }

        for (int i = 0; i < rules.size(); i++) {
            emitRule(sb, i, rules.get(i), spec.presenceSelects());
        }
        return sb.toString();
    }

    private static void emitConditions(StringBuilder sb, List<RuleCondition> conditions, String join,
                                       Map<String, String> fieldVars, Set<String> selects) {
        for (int i = 0; i < conditions.size(); i++) {
            if (i > 0) sb.append(join);
            RuleCondition c = conditions.get(i);
            switch (c.kind()) {
                case ANY, ALL -> {
                    sb.append('(');
                    emitConditions(sb, c.children(), c.kind() == ConditionKind.ANY ? " || " : " && ", fieldVars, selects);
                    sb.append(')');
                }
                case FIELD -> {
                    if (c.operator() == Presence.IS_NOT_EMPTY) sb.append('!');
                    if (c.operator() != null) sb.append('(');
                    sb.append("__readFormVal(").append(fieldVars.get(c.fieldId())).append(')');
                    if (c.operator() == null) sb.append(" == ").append(groovySingleQuoted(c.equalsValue()));
                    else sb.append(selects.contains(c.fieldId()) ? ".trim() in ['', '-1'])" : ".trim().isEmpty())");
                }
                case STATUS -> sb.append("__statusId == ").append(groovySingleQuoted(c.id()));
                case ROLE -> sb.append("__inRole(").append(c.id()).append("L)");
            }
        }
    }

    private static void emitRule(StringBuilder sb, int index, Rule rule, Set<String> selects) {
        String formVar = rule.form() == Form.CREATE ? "__isCreate" : "__isEdit";
        String targetVar = "__t" + index;
        sb.append("if (").append(formVar).append(") {\n");
        sb.append("    def ").append(targetVar).append(" = getFieldById(")
                .append(groovySingleQuoted(rule.targetFieldId())).append(")\n");

        Map<String, String> fieldVars = new LinkedHashMap<>();
        int fi = 0;
        for (RuleCondition c : rule.leaves()) {
            if (c.kind() == ConditionKind.FIELD && !fieldVars.containsKey(c.fieldId())) {
                String var = "__f" + index + "_" + (fi++);
                fieldVars.put(c.fieldId(), var);
                sb.append("    def ").append(var).append(" = getFieldById(")
                        .append(groovySingleQuoted(c.fieldId())).append(")\n");
            }
        }

        sb.append("    if (").append(targetVar).append(" != null");
        for (String var : fieldVars.values()) {
            sb.append(" && ").append(var).append(" != null");
        }
        sb.append(") {\n");

        sb.append("        if (");
        emitConditions(sb, rule.when(), " && ", fieldVars, selects);
        sb.append(") {\n");
        emitBranch(sb, targetVar, rule.thenBranch());
        sb.append("        } else {\n");
        emitBranch(sb, targetVar, rule.otherwiseBranch());
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("}\n");
    }

    private static void emitBranch(StringBuilder sb, String targetVar, ActionBranch branch) {
        if (Boolean.TRUE.equals(branch.visible())) {
            sb.append("            ").append(targetVar).append(".setHidden(false)\n");
            if (branch.required() != null) {
                sb.append("            ").append(targetVar).append(".setRequired(").append(branch.required()).append(")\n");
            }
        } else if (Boolean.FALSE.equals(branch.visible())) {
            if (branch.required() != null) {
                sb.append("            ").append(targetVar).append(".setRequired(").append(branch.required()).append(")\n");
            }
            sb.append("            ").append(targetVar).append(".setHidden(true)\n");
        } else if (branch.required() != null) {
            sb.append("            ").append(targetVar).append(".setRequired(").append(branch.required()).append(")\n");
        }
        if (branch.readOnly() != null) {
            sb.append("            ").append(targetVar).append(".setReadOnly(").append(branch.readOnly()).append(")\n");
        }
        if (branch.hasDefault() && branch.defaultValue() != null) {
            sb.append("            if (__isEmptyVal(").append(targetVar).append(")) { ")
                    .append(targetVar).append(".setFormValue(")
                    .append(groovySingleQuoted(branch.defaultValue())).append(") }\n");
        }
    }

    /** Encodes arbitrary text as a Groovy single-quoted string literal (never interpolated). */
    static String groovySingleQuoted(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2);
        out.append('\'');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\'' -> out.append("\\'");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20 || c == 0x7F || c == 0x2028 || c == 0x2029) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('\'');
        return out.toString();
    }

    static void validateCrossRuleVisibilityRequired(List<Rule> rules) {
        Map<String, Rule> visibleByKey = new LinkedHashMap<>();
        Map<String, Rule> requiredByKey = new LinkedHashMap<>();
        for (Rule r : rules) {
            String key = r.form().name() + "|" + r.targetFieldId();
            if (r.thenBranch().visible() != null) visibleByKey.put(key, r);
            if (r.thenBranch().required() != null) requiredByKey.put(key, r);
        }
        for (Map.Entry<String, Rule> entry : visibleByKey.entrySet()) {
            Rule visibleRule = entry.getValue();
            Rule requiredRule = requiredByKey.get(entry.getKey());
            if (requiredRule == null || requiredRule == visibleRule) continue;
            checkVisibilityRequiredPair(visibleRule, true, requiredRule, true);
            checkVisibilityRequiredPair(visibleRule, true, requiredRule, false);
            checkVisibilityRequiredPair(visibleRule, false, requiredRule, true);
            checkVisibilityRequiredPair(visibleRule, false, requiredRule, false);
        }
    }

    private static void checkVisibilityRequiredPair(
            Rule visibleRule, boolean visibleThen, Rule requiredRule, boolean requiredThen) {
        ActionBranch vBranch = visibleThen ? visibleRule.thenBranch() : visibleRule.otherwiseBranch();
        ActionBranch rBranch = requiredThen ? requiredRule.thenBranch() : requiredRule.otherwiseBranch();
        if (!Boolean.FALSE.equals(vBranch.visible()) || !Boolean.TRUE.equals(rBranch.required())) {
            return;
        }
        if (isBranchPairSatisfiable(visibleRule.when(), visibleThen, requiredRule.when(), requiredThen)) {
            throw new IllegalArgumentException("Contradictory rules on target field '"
                    + visibleRule.targetFieldId() + "' on " + visibleRule.form()
                    + ": one rule can hide the field (visible=false) while another simultaneously requires it (required=true).");
        }
    }

    private static boolean isBranchPairSatisfiable(
            List<RuleCondition> p, boolean pHolds, List<RuleCondition> q, boolean qHolds) {
        if (pHolds && qHolds) {
            List<RuleCondition> combined = new ArrayList<>(p.size() + q.size());
            combined.addAll(p);
            combined.addAll(q);
            return isConjunctionSatisfiable(combined);
        }
        if (pHolds) {
            if (!isConjunctionSatisfiable(p)) return false;
            Set<RuleCondition> pSet = new LinkedHashSet<>(p);
            for (RuleCondition c : q) {
                if (!pSet.contains(c)) return true;
            }
            return false;
        }
        if (qHolds) {
            if (!isConjunctionSatisfiable(q)) return false;
            Set<RuleCondition> qSet = new LinkedHashSet<>(q);
            for (RuleCondition c : p) {
                if (!qSet.contains(c)) return true;
            }
            return false;
        }
        return true;
    }

    private static boolean isConjunctionSatisfiable(List<RuleCondition> conditions) {
        Map<String, String> fieldValues = new LinkedHashMap<>();
        Map<String, Presence> presence = new LinkedHashMap<>();
        String statusId = null;
        for (RuleCondition c : conditions) {
            switch (c.kind()) {
                case FIELD -> {
                    if (c.operator() != null) {
                        Presence previous = presence.putIfAbsent(c.fieldId(), c.operator());
                        if (previous != null && previous != c.operator()) return false;
                        continue;
                    }
                    String prev = fieldValues.putIfAbsent(c.fieldId(), c.equalsValue());
                    if (prev != null && !prev.equals(c.equalsValue())) return false;
                }
                case STATUS -> {
                    if (statusId != null && !statusId.equals(c.id())) return false;
                    statusId = c.id();
                }
                case ROLE -> {
                    // A user may simultaneously hold multiple project roles.
                }
                case ANY, ALL -> {
                    // Never assume disjoint branches without proof; ambiguous hide/require pairs stay blocked.
                }
            }
        }
        return true;
    }

    private static String canonicalRuleKey(Rule rule) {
        return toRuleJson(rule).toString();
    }

    private static void requireExactFields(JsonNode node, Set<String> expected) {
        Set<String> actual = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(actual::add);
        if (!actual.equals(expected)) {
            throw new IllegalArgumentException("Unexpected JSON fields: " + actual);
        }
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode val = node.get(field);
        if (val == null || !val.isTextual()) {
            throw new IllegalArgumentException("Field '" + field + "' must be a string.");
        }
        return val.asText();
    }

    private static void validatePositiveDecimal(String value, String label) {
        if (value == null || !POSITIVE_DECIMAL.matcher(value).matches()) {
            throw new IllegalArgumentException(label + " must be a positive decimal ID.");
        }
        try {
            if (Long.parseLong(value) <= 0) {
                throw new IllegalArgumentException(label + " must be a positive decimal ID.");
            }
        } catch (NumberFormatException overflow) {
            throw new IllegalArgumentException(label + " is out of range.");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean hasLineBreak(String value) {
        return value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0;
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
