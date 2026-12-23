package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.CustomFieldManager;
import com.atlassian.jira.issue.context.IssueContextImpl;
import com.atlassian.jira.issue.customfields.CustomFieldType;
import com.atlassian.jira.issue.customfields.manager.OptionsManager;
import com.atlassian.jira.issue.customfields.option.Option;
import com.atlassian.jira.issue.customfields.option.Options;
import com.atlassian.jira.issue.fields.CustomField;
import com.atlassian.jira.issue.fields.Field;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.issue.fields.OrderableField;
import com.atlassian.jira.issue.fields.config.FieldConfig;
import com.atlassian.jira.issue.fields.config.manager.IssueTypeSchemeManager;
import com.atlassian.jira.issue.fields.layout.field.FieldLayout;
import com.atlassian.jira.issue.fields.layout.field.FieldLayoutItem;
import com.atlassian.jira.issue.fields.layout.field.FieldLayoutManager;
import com.atlassian.jira.issue.issuetype.IssueType;
import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.fasterxml.jackson.databind.JsonNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Condition;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Configuration;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Inventory;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Mapping;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ProjectPair;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Script;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.ActionBranch;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.ConditionKind;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.DecodeResult;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.Form;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.ManagedSpec;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.Rule;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.Presence;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.RuleCondition;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Validates configure_behaviour requests, resolves Jira scope/Field Configuration context, detects
 * ownership/name/behaviour conflicts without N+1 reads, and computes deterministic diff, scope and fingerprint.
 */
final class BehaviourConfigurationPlanner {
    private static final int MAX_NAME_LENGTH = 255;
    private static final int MAX_VALUE_LENGTH = 2000;
    private static final Pattern POSITIVE_DECIMAL = Pattern.compile("[1-9][0-9]*");

    private static final Set<String> PREVIEW_KEYS = Set.of("dryRun", "create", "existing", "mappings", "rules");
    private static final Set<String> APPLY_KEYS = Set.of("dryRun", "planId");
    private static final Set<String> CREATE_KEYS = Set.of("name");
    private static final Set<String> EXISTING_KEYS = Set.of("id");
    private static final Set<String> MAPPING_KEYS = Set.of("project", "issueType");
    private static final Set<String> RULE_KEYS = Set.of("form", "target", "when", "then", "otherwise");
    private static final Set<String> FIELD_COND_KEYS = Set.of("kind", "field", "equals");
    private static final Set<String> ID_COND_KEYS = Set.of("kind", "id");
    private static final Set<String> BRANCH_KEYS = Set.of("visible", "required", "readOnly", "default");

    private static final Set<String> SYSTEM_TEXT_FIELDS = Set.of("summary", "description", "environment");
    private static final Set<String> CUSTOM_TEXT_TYPES = Set.of(
            "com.atlassian.jira.plugin.system.customfieldtypes:textfield",
            "com.atlassian.jira.plugin.system.customfieldtypes:textarea");
    private static final Set<String> CUSTOM_SINGLE_SELECT_TYPES = Set.of(
            "com.atlassian.jira.plugin.system.customfieldtypes:select",
            "com.atlassian.jira.plugin.system.customfieldtypes:radiobuttons");

    enum PlanStatus {
        WOULD_CREATE,
        WOULD_UPDATE,
        UNCHANGED,
        BLOCKED,
        NOT_FOUND
    }

    enum FieldSupport {
        TEXT,
        SINGLE_SELECT,
        NUMBER,
        OTHER
    }

    record RawMapping(String projectKey, String issueTypeId) {}

    record ParsedRequest(
            boolean dryRun,
            String planId,
            String createName,
            String existingId,
            List<RawMapping> mappings,
            List<Rule> rules) {
        boolean isCreate() {
            return createName != null;
        }
    }

    record ResolvedMapping(
            ProjectPair pair,
            Project project,
            String projectKey,
            String projectName,
            String issueTypeId,
            String issueTypeName) {}

    record ResolvedField(
            String id,
            String name,
            boolean custom,
            CustomField customField,
            FieldSupport support) {}

    record FieldConfigEntry(
            String projectId,
            String projectKey,
            String issueTypeId,
            String fieldId,
            Long sourceId,
            String sourceName,
            boolean hidden,
            boolean required) {}

    record Plan(
            PlanStatus status,
            boolean create,
            String existingId,
            String targetName,
            String beforeName,
            ManagedSpec beforeSpec,
            ManagedSpec targetSpec,
            String scriptRunnerVersion,
            boolean verifiedFormat,
            Map<String, Object> beforeView,
            Map<String, Object> afterView,
            Map<String, Object> diffView,
            Map<String, Object> scopeView,
            List<Map<String, Object>> conflicts,
            List<Map<String, Object>> warnings,
            String fingerprint) {
        boolean isWritable() {
            return status == PlanStatus.WOULD_CREATE || status == PlanStatus.WOULD_UPDATE;
        }
    }

    private final ProjectManager projects;
    private final ConstantsManager constants;
    private final IssueTypeSchemeManager issueTypeSchemes;
    private final FieldManager fields;
    private final CustomFieldManager customFields;
    private final FieldLayoutManager fieldLayouts;
    private final OptionsManager options;
    private final ProjectRoleManager roles;
    private final ActionPlanCodec codec;

    BehaviourConfigurationPlanner(
            ProjectManager projects,
            ConstantsManager constants,
            IssueTypeSchemeManager issueTypeSchemes,
            FieldManager fields,
            CustomFieldManager customFields,
            FieldLayoutManager fieldLayouts,
            OptionsManager options,
            ProjectRoleManager roles,
            ActionPlanCodec codec) {
        this.projects = Objects.requireNonNull(projects, "projects");
        this.constants = Objects.requireNonNull(constants, "constants");
        this.issueTypeSchemes = Objects.requireNonNull(issueTypeSchemes, "issueTypeSchemes");
        this.fields = Objects.requireNonNull(fields, "fields");
        this.customFields = Objects.requireNonNull(customFields, "customFields");
        this.fieldLayouts = Objects.requireNonNull(fieldLayouts, "fieldLayouts");
        this.options = Objects.requireNonNull(options, "options");
        this.roles = Objects.requireNonNull(roles, "roles");
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    ParsedRequest parseRequest(JsonNode raw) {
        if (raw == null || !raw.isObject()) {
            throw new InvalidRequestException("Arguments must be a JSON object.");
        }
        JsonNode dryRunNode = raw.get("dryRun");
        if (dryRunNode == null || !dryRunNode.isBoolean()) {
            throw new InvalidRequestException("Field 'dryRun' is required and must be a boolean.");
        }
        boolean dryRun = dryRunNode.booleanValue();
        if (!dryRun) {
            requireOnlyKeys(raw, APPLY_KEYS, "apply arguments");
            String planId = requireNonBlankText(raw.get("planId"), "planId", MAX_NAME_LENGTH);
            return new ParsedRequest(false, planId, null, null, List.of(), List.of());
        }
        return parsePreview(raw);
    }

    ParsedRequest parsePreview(JsonNode raw) {
        if (raw == null || !raw.isObject()) {
            throw new InvalidRequestException("Preview arguments must be a JSON object.");
        }
        JsonNode dryRunNode = raw.get("dryRun");
        if (dryRunNode == null || !dryRunNode.isBoolean() || !dryRunNode.booleanValue()) {
            throw new InvalidRequestException("Preview requires dryRun=true.");
        }
        requireOnlyKeys(raw, PREVIEW_KEYS, "configure_behaviour");

        boolean hasCreate = raw.has("create");
        boolean hasExisting = raw.has("existing");
        if (hasCreate == hasExisting) {
            throw new InvalidRequestException("Provide exactly one of 'create' or 'existing'.");
        }
        String createName = null;
        String existingId = null;
        if (hasCreate) {
            JsonNode createNode = raw.get("create");
            if (createNode == null || !createNode.isObject()) {
                throw new InvalidRequestException("'create' must be an object with 'name'.");
            }
            requireExactKeys(createNode, CREATE_KEYS, "create");
            createName = requireNonBlankText(createNode.get("name"), "create.name", MAX_NAME_LENGTH);
        } else {
            JsonNode existingNode = raw.get("existing");
            if (existingNode == null || !existingNode.isObject()) {
                throw new InvalidRequestException("'existing' must be an object with 'id'.");
            }
            requireExactKeys(existingNode, EXISTING_KEYS, "existing");
            existingId = requireExactText(existingNode.get("id"), "existing.id", MAX_NAME_LENGTH);
        }

        List<RawMapping> mappings = parseMappings(raw.get("mappings"));
        List<Rule> rules = parseRules(raw.get("rules"));
        validateCrossRuleInvariants(rules);
        return new ParsedRequest(true, null, createName, existingId, mappings, rules);
    }

    private static void validateCrossRuleInvariants(List<Rule> rules) {
        Set<String> propertyWriters = new HashSet<>();
        Map<Form, Set<String>> controllingByForm = new HashMap<>();
        for (Rule rule : rules) {
            for (String prop : rule.thenBranch().propertyKeys()) {
                String writerKey = rule.form().name() + "|" + rule.targetFieldId() + "|" + prop;
                if (!propertyWriters.add(writerKey)) {
                    throw new InvalidRequestException("Multiple rules write property '" + prop
                            + "' on target field '" + rule.targetFieldId() + "' for form " + rule.form() + ".");
                }
            }
            controllingByForm.computeIfAbsent(rule.form(), ignored -> new HashSet<>())
                    .addAll(rule.controllingFields());
        }
        for (Rule rule : rules) {
            if (rule.thenBranch().hasDefault() || rule.otherwiseBranch().hasDefault()) {
                Set<String> controllers = controllingByForm.getOrDefault(rule.form(), Set.of());
                if (controllers.contains(rule.targetFieldId())) {
                    throw new InvalidRequestException("Default cascade is forbidden: target field '"
                            + rule.targetFieldId() + "' is also a controlling field on form " + rule.form() + ".");
                }
            }
        }
        try {
            BehaviourTemplateCodec.validateCrossRuleVisibilityRequired(rules);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException(e.getMessage());
        }
    }

    Plan plan(ParsedRequest request, Inventory inventory) {
        if (!request.dryRun()) {
            throw new InvalidRequestException("Planner requires a preview request.");
        }
        List<ResolvedMapping> resolvedMappings = resolveMappings(request.mappings());
        List<ProjectPair> targetPairs = resolvedMappings.stream().map(ResolvedMapping::pair).toList();
        Map<String, ResolvedField> resolvedFields = resolveFields(request.rules());
        Set<String> presenceSelects = new HashSet<>();
        for (Rule rule : request.rules()) {
            for (RuleCondition condition : rule.leaves()) {
                if (condition.operator() != null && resolvedFields.get(condition.fieldId()).support() == FieldSupport.SINGLE_SELECT) {
                    presenceSelects.add(condition.fieldId());
                }
            }
        }
        ManagedSpec targetSpec;
        try {
            targetSpec = new ManagedSpec(BehaviourTemplateCodec.versionFor(request.rules()), targetPairs, request.rules(), presenceSelects);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException(e.getMessage());
        }

        Map<String, String> resolvedStatuses = resolveStatuses(targetSpec);
        Map<String, String> resolvedRoles = resolveRoles(targetSpec);
        Map<String, Map<String, Map<String, String>>> resolvedOptions =
                validateFieldApplicabilityAndOptions(targetSpec, resolvedMappings, resolvedFields);

        List<FieldConfigEntry> fieldConfigs = inspectFieldConfigurations(targetSpec, resolvedMappings);

        List<Map<String, Object>> conflicts = new ArrayList<>();
        List<Map<String, Object>> warnings = new ArrayList<>();
        if (!inventory.verifiedFormat()) {
            Map<String, Object> warn = new LinkedHashMap<>();
            warn.put("kind", "UNVERIFIED_SR_VERSION");
            if (inventory.version() != null) warn.put("scriptRunnerVersion", inventory.version());
            warn.put("message", "ScriptRunner version '"
                    + (inventory.version() == null ? "unknown" : inventory.version())
                    + "' is outside the verified 9.46.x family; structural checks passed, verify runtime behaviour.");
            warnings.add(warn);
        }

        // Target / ownership / name-collision analysis
        Configuration targetConfig = null;
        ManagedSpec beforeSpec = null;
        String beforeName = null;
        String targetName;
        boolean targetManaged = false;
        boolean targetUnchanged = false;
        List<Configuration> nameCollisions = List.of();
        String excludeOverlapId = null;

        if (request.isCreate()) {
            targetName = request.createName();
            nameCollisions = findNameCollisions(inventory, targetName);
            if (nameCollisions.size() == 1) {
                Configuration candidate = nameCollisions.get(0);
                DecodeResult decoded = BehaviourTemplateCodec.verifyAndDecode(candidate);
                if (decoded instanceof DecodeResult.Managed managed
                        && !candidate.disabled()
                        && candidate.name().equals(targetName)
                        && managed.spec().equals(targetSpec)) {
                    targetConfig = candidate;
                    beforeSpec = managed.spec();
                    beforeName = candidate.name();
                    targetManaged = true;
                    targetUnchanged = true;
                    excludeOverlapId = candidate.id();
                } else {
                    conflicts.add(nameConflict(candidate,
                            "A Behaviour named '" + candidate.name() + "' (id '" + candidate.id()
                                    + "') already exists; duplicates are not created. Update managed Behaviours by existing.id."));
                }
            } else if (nameCollisions.size() > 1) {
                for (Configuration collision : nameCollisions) {
                    conflicts.add(nameConflict(collision,
                            "Multiple Behaviours match name '" + targetName + "' case-insensitively (id '"
                                    + collision.id() + "')."));
                }
            }
        } else {
            targetConfig = findById(inventory, request.existingId());
            if (targetConfig == null) {
                return new Plan(PlanStatus.NOT_FOUND, false, request.existingId(), null, null, null, targetSpec,
                        inventory.version(), inventory.verifiedFormat(), null, null, null, null,
                        List.of(), List.of(), null);
            }
            excludeOverlapId = targetConfig.id();
            beforeName = targetConfig.name();
            targetName = targetConfig.name();
            DecodeResult decoded = BehaviourTemplateCodec.verifyAndDecode(targetConfig);
            if (decoded instanceof DecodeResult.Managed managed) {
                beforeSpec = managed.spec();
                targetManaged = true;
                targetUnchanged = beforeSpec.equals(targetSpec);
            } else if (decoded instanceof DecodeResult.Unmanaged unmanaged) {
                Map<String, Object> conflict = new LinkedHashMap<>();
                conflict.put("kind", "OWNERSHIP");
                conflict.put("severity", "BLOCKING");
                conflict.put("behaviourId", targetConfig.id());
                conflict.put("behaviourName", targetConfig.name());
                conflict.put("reason", "Behaviour '" + targetConfig.id()
                        + "' is not an unmodified Control-managed configuration (" + unmanaged.reason() + ").");
                conflicts.add(conflict);
            }
        }

        // Field Configuration conflicts
        addFieldConfigConflicts(targetSpec, fieldConfigs, conflicts);

        // Overlapping active Behaviour neighbours (no 10-ID cap, single bulk inventory)
        List<BehaviourSnapshot.ProjectOverlap> overlappingMatches =
                BehaviourSnapshot.activeOverlappingProjectMatches(inventory, targetSpec.mappings(), excludeOverlapId);
        List<Configuration> overlappingNeighbours = overlappingMatches.stream()
                .map(BehaviourSnapshot.ProjectOverlap::configuration)
                .toList();
        addNeighbourFindings(targetSpec, resolvedMappings, overlappingMatches, conflicts, warnings);
        addUnverifiableStateConflicts(targetConfig, nameCollisions, overlappingNeighbours, conflicts);

        // Determine final status
        PlanStatus status;
        if (!conflicts.isEmpty()) {
            status = PlanStatus.BLOCKED;
        } else if (targetUnchanged) {
            status = PlanStatus.UNCHANGED;
        } else if (request.isCreate()) {
            status = PlanStatus.WOULD_CREATE;
        } else {
            status = PlanStatus.WOULD_UPDATE;
        }

        // Resolve display metadata for any before-only pairs (only for the target itself, never neighbours)
        Map<ProjectPair, ResolvedMapping> allMappingMeta = new LinkedHashMap<>();
        for (ResolvedMapping rm : resolvedMappings) {
            allMappingMeta.put(rm.pair(), rm);
        }
        if (beforeSpec != null) {
            for (ProjectPair pair : beforeSpec.mappings()) {
                allMappingMeta.computeIfAbsent(pair, this::resolveDisplayOnlyMapping);
            }
        }
        Map<String, String> allFieldNames = new TreeMap<>();
        for (ResolvedField rf : resolvedFields.values()) {
            allFieldNames.put(rf.id(), rf.name());
        }
        if (beforeSpec != null) {
            for (String fid : beforeSpec.targetFields()) {
                allFieldNames.computeIfAbsent(fid, this::lookupFieldName);
            }
            for (String fid : beforeSpec.controllingFields()) {
                allFieldNames.computeIfAbsent(fid, this::lookupFieldName);
            }
        }

        Map<String, Object> beforeView = buildBeforeView(targetConfig, targetManaged, beforeSpec, allMappingMeta);
        String afterId = (request.isCreate() && targetConfig == null) ? null
                : (targetConfig != null ? targetConfig.id() : request.existingId());
        Map<String, Object> afterView = buildAfterView(afterId, targetName, targetSpec, allMappingMeta);
        Map<String, Object> diffView = buildDiffView(beforeSpec, targetSpec, targetManaged, status, allMappingMeta);
        Map<String, Object> scopeView = buildScopeView(beforeSpec, targetSpec, allMappingMeta, allFieldNames, fieldConfigs);

        String fingerprint = computeFingerprint(
                request, targetName, targetSpec, inventory, targetConfig, nameCollisions,
                overlappingNeighbours, resolvedMappings, resolvedStatuses, resolvedRoles,
                resolvedFields, resolvedOptions, fieldConfigs, status, beforeView, afterView,
                diffView, scopeView, conflicts, warnings);

        return new Plan(
                status,
                request.isCreate() && targetConfig == null,
                afterId,
                targetName,
                beforeName,
                beforeSpec,
                targetSpec,
                inventory.version(),
                inventory.verifiedFormat(),
                beforeView,
                afterView,
                diffView,
                scopeView,
                List.copyOf(conflicts),
                List.copyOf(warnings),
                fingerprint);
    }

    private List<RawMapping> parseMappings(JsonNode node) {
        return parseMappings(node, Integer.MAX_VALUE);
    }

    static List<RawMapping> parseMappings(JsonNode node, int maxItems) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            throw new InvalidRequestException("Field 'mappings' must be a non-empty array.");
        }
        if (node.size() > maxItems) {
            throw new InvalidRequestException("Field 'mappings' must contain at most " + maxItems + " items.");
        }
        List<RawMapping> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            if (item == null || !item.isObject()) {
                throw new InvalidRequestException("mappings[" + i + "] must be an object.");
            }
            requireExactKeys(item, MAPPING_KEYS, "mappings[" + i + "]");
            String project = requireNonBlankText(item.get("project"), "mappings[" + i + "].project", MAX_NAME_LENGTH);
            if ("*".equals(project)) {
                throw new InvalidRequestException("Wildcard '*' is not supported in mappings[" + i + "].project.");
            }
            String issueType = requirePositiveDecimal(item.get("issueType"), "mappings[" + i + "].issueType");
            String dedupeKey = project.toUpperCase(Locale.ROOT) + ":" + issueType;
            if (!seen.add(dedupeKey)) {
                throw new InvalidRequestException("Duplicate mapping pair '" + project + ":" + issueType + "'.");
            }
            out.add(new RawMapping(project, issueType));
        }
        return out;
    }

    private List<Rule> parseRules(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            throw new InvalidRequestException("Field 'rules' must be a non-empty array.");
        }
        List<Rule> out = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            String path = "rules[" + i + "]";
            if (item == null || !item.isObject()) {
                throw new InvalidRequestException(path + " must be an object.");
            }
            requireExactKeys(item, RULE_KEYS, path);
            String formText = requireNonBlankText(item.get("form"), path + ".form", 16);
            Form form;
            try {
                form = Form.valueOf(formText);
            } catch (IllegalArgumentException e) {
                throw new InvalidRequestException(path + ".form must be CREATE or EDIT.");
            }
            String target = requireSingleLineText(item.get("target"), path + ".target", MAX_NAME_LENGTH);
            if ("*".equals(target)) {
                throw new InvalidRequestException(path + ".target cannot be '*'.");
            }
            List<RuleCondition> when = parseConditions(item.get("when"), path + ".when", 0);
            ActionBranch thenBranch = parseBranch(item.get("then"), path + ".then");
            ActionBranch otherwiseBranch = parseBranch(item.get("otherwise"), path + ".otherwise");
            try {
                out.add(new Rule(form, target, when, thenBranch, otherwiseBranch));
            } catch (IllegalArgumentException e) {
                throw new InvalidRequestException(path + ": " + e.getMessage());
            }
        }
        return out;
    }

    private List<RuleCondition> parseConditions(JsonNode node, String path, int depth) {
        if (depth > BehaviourTemplateCodec.MAX_GROUP_DEPTH) {
            throw new InvalidRequestException(path + " exceeds the maximum group depth of " + BehaviourTemplateCodec.MAX_GROUP_DEPTH + ".");
        }
        if (node == null || !node.isArray() || node.isEmpty()) {
            throw new InvalidRequestException(path + " must be a non-empty array.");
        }
        List<RuleCondition> out = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            String cPath = path + "[" + i + "]";
            if (item == null || !item.isObject()) {
                throw new InvalidRequestException(cPath + " must be an object.");
            }
            String kindText = requireNonBlankText(item.get("kind"), cPath + ".kind", 16);
            ConditionKind kind;
            try {
                kind = ConditionKind.valueOf(kindText);
            } catch (IllegalArgumentException e) {
                throw new InvalidRequestException(cPath + ".kind must be FIELD, STATUS, ROLE, ANY or ALL. "
                        + "For presence use {\"kind\":\"ANY\",\"conditions\":[{\"kind\":\"FIELD\","
                        + "\"field\":\"summary\",\"operator\":\"IS_NOT_EMPTY\"}]} or IS_EMPTY. "
                        + "Use FIELD with equals for literal comparison. For unsupported logic use "
                        + "search_scriptrunner_knowledge (behaviour) rather than probing further.");
            }
            try {
                switch (kind) {
                    case ANY, ALL -> {
                        requireExactKeys(item, Set.of("kind", "conditions"), cPath);
                        out.add(RuleCondition.group(kind, parseConditions(item.get("conditions"), cPath + ".conditions", depth + 1)));
                    }
                    case FIELD -> {
                        String field = requireSingleLineText(item.get("field"), cPath + ".field", MAX_NAME_LENGTH);
                        if (item.has("equals") == item.has("operator")) {
                            throw new InvalidRequestException(cPath + " requires exactly one of equals (literal) "
                                    + "or operator (IS_EMPTY or IS_NOT_EMPTY).");
                        }
                        if (item.has("operator")) {
                            requireExactKeys(item, Set.of("kind", "field", "operator"), cPath);
                            String operator = requireNonBlankText(item.get("operator"), cPath + ".operator", 16);
                            try {
                                out.add(RuleCondition.presence(field, Presence.valueOf(operator)));
                            } catch (IllegalArgumentException invalid) {
                                throw new InvalidRequestException(cPath + ".operator must be IS_EMPTY or IS_NOT_EMPTY; use equals for literal comparison.");
                            }
                            continue;
                        }
                        requireExactKeys(item, FIELD_COND_KEYS, cPath);
                        JsonNode eqNode = item.get("equals");
                        if (eqNode == null || !eqNode.isTextual()) {
                            throw new InvalidRequestException(cPath + ".equals must be a string.");
                        }
                        String eq = eqNode.textValue();
                        if (eq.length() > MAX_VALUE_LENGTH) {
                            throw new InvalidRequestException(cPath + ".equals exceeds " + MAX_VALUE_LENGTH + " characters.");
                        }
                        out.add(RuleCondition.field(field, eq));
                    }
                    case STATUS -> {
                        requireExactKeys(item, ID_COND_KEYS, cPath);
                        out.add(RuleCondition.status(requirePositiveDecimal(item.get("id"), cPath + ".id")));
                    }
                    case ROLE -> {
                        requireExactKeys(item, ID_COND_KEYS, cPath);
                        out.add(RuleCondition.role(requirePositiveDecimal(item.get("id"), cPath + ".id")));
                    }
                }
            } catch (IllegalArgumentException e) {
                throw new InvalidRequestException(cPath + ": " + e.getMessage());
            }
        }
        return out;
    }

    private ActionBranch parseBranch(JsonNode node, String path) {
        if (node == null || !node.isObject() || node.isEmpty()) {
            throw new InvalidRequestException(path + " must be a non-empty object.");
        }
        requireOnlyKeys(node, BRANCH_KEYS, path);
        Boolean visible = optionalStrictBoolean(node, "visible", path);
        Boolean required = optionalStrictBoolean(node, "required", path);
        Boolean readOnly = optionalStrictBoolean(node, "readOnly", path);
        boolean hasDefault = node.has("default");
        String defaultValue = null;
        if (hasDefault) {
            JsonNode defNode = node.get("default");
            if (!defNode.isNull()) {
                if (!defNode.isTextual()) {
                    throw new InvalidRequestException(path + ".default must be a string or null.");
                }
                defaultValue = defNode.textValue();
                if (defaultValue.length() > MAX_VALUE_LENGTH) {
                    throw new InvalidRequestException(path + ".default exceeds " + MAX_VALUE_LENGTH + " characters.");
                }
            }
        }
        try {
            return new ActionBranch(visible, required, readOnly, hasDefault, defaultValue);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException(path + ": " + e.getMessage());
        }
    }

    private List<ResolvedMapping> resolveMappings(List<RawMapping> rawMappings) {
        return resolveMappings(projects, issueTypeSchemes, rawMappings);
    }

    static List<ResolvedMapping> resolveMappings(
            ProjectManager projects, IssueTypeSchemeManager issueTypeSchemes, List<RawMapping> rawMappings) {
        Map<String, Project> projectCache = new HashMap<>();
        Map<Long, Map<String, IssueType>> projectTypesCache = new HashMap<>();
        Map<ProjectPair, ResolvedMapping> resolved = new TreeMap<>(
                Comparator.comparing(ProjectPair::projectId).thenComparing(ProjectPair::issueTypeId));

        for (RawMapping raw : rawMappings) {
            String keyUpper = raw.projectKey().toUpperCase(Locale.ROOT);
            Project project = projectCache.computeIfAbsent(keyUpper, k -> {
                Project found = projects.getProjectObjByKeyIgnoreCase(raw.projectKey());
                if (found == null || found.getId() == null || found.getId() <= 0) {
                    throw new InvalidRequestException("Unknown Jira project: " + raw.projectKey());
                }
                return found;
            });
            Map<String, IssueType> allowedTypes = projectTypesCache.computeIfAbsent(project.getId(), ignored -> {
                Collection<IssueType> types = issueTypeSchemes.getIssueTypesForProject(project);
                Map<String, IssueType> map = new HashMap<>();
                if (types != null) {
                    for (IssueType type : types) {
                        if (type != null && type.getId() != null) map.put(type.getId(), type);
                    }
                }
                return map;
            });
            IssueType issueType = allowedTypes.get(raw.issueTypeId());
            if (issueType == null) {
                throw new InvalidRequestException("Issue type '" + raw.issueTypeId()
                        + "' is not configured for project " + project.getKey() + ".");
            }
            ProjectPair pair = new ProjectPair(String.valueOf(project.getId()), issueType.getId());
            if (resolved.containsKey(pair)) {
                throw new InvalidRequestException("Duplicate resolved mapping for project "
                        + project.getKey() + " issueType " + issueType.getId() + ".");
            }
            String projectName = project.getName() == null ? project.getKey() : project.getName();
            String typeName = issueType.getName() == null ? issueType.getId() : issueType.getName();
            resolved.put(pair, new ResolvedMapping(pair, project, project.getKey(), projectName, issueType.getId(), typeName));
        }
        return List.copyOf(resolved.values());
    }

    private Map<String, String> resolveStatuses(ManagedSpec spec) {
        Map<String, String> out = new TreeMap<>();
        for (Rule rule : spec.rules()) {
            for (RuleCondition cond : rule.leaves()) {
                if (cond.kind() == ConditionKind.STATUS && !out.containsKey(cond.id())) {
                    Status status = constants.getStatus(cond.id());
                    if (status == null) {
                        throw new InvalidRequestException("Unknown Jira status id: " + cond.id());
                    }
                    out.put(cond.id(), status.getName() == null ? cond.id() : status.getName());
                }
            }
        }
        return out;
    }

    private Map<String, String> resolveRoles(ManagedSpec spec) {
        Map<String, String> out = new TreeMap<>();
        for (Rule rule : spec.rules()) {
            for (RuleCondition cond : rule.leaves()) {
                if (cond.kind() == ConditionKind.ROLE && !out.containsKey(cond.id())) {
                    long roleId;
                    try {
                        roleId = Long.parseLong(cond.id());
                    } catch (NumberFormatException e) {
                        throw new InvalidRequestException("Invalid Jira project role id: " + cond.id());
                    }
                    ProjectRole role = roles.getProjectRole(roleId);
                    if (role == null) {
                        throw new InvalidRequestException("Unknown Jira project role id: " + cond.id());
                    }
                    out.put(cond.id(), role.getName() == null ? cond.id() : role.getName());
                }
            }
        }
        return out;
    }

    private Map<String, ResolvedField> resolveFields(List<Rule> rules) {
        Set<String> allIds = new TreeSet<>();
        for (Rule rule : rules) {
            allIds.add(rule.targetFieldId());
            allIds.addAll(rule.controllingFields());
        }

        Map<String, ResolvedField> out = new TreeMap<>();
        for (String id : allIds) {
            Field field = fields.getField(id);
            OrderableField orderable = fields.getOrderableField(id);
            if (field == null && orderable == null) {
                throw new InvalidRequestException("Unknown Jira field: " + id);
            }
            boolean isCustom = fields.isCustomField(id) || (field != null && fields.isCustomField(field));
            CustomField cf = null;
            FieldSupport support;
            if (isCustom) {
                cf = customFields.getCustomFieldObject(id);
                if (cf == null) {
                    throw new InvalidRequestException("Unknown Jira custom field: " + id);
                }
                CustomFieldType<?, ?> type = cf.getCustomFieldType();
                String typeKey = type == null ? null : type.getKey();
                if (typeKey != null && CUSTOM_TEXT_TYPES.contains(typeKey)) {
                    support = FieldSupport.TEXT;
                } else if (typeKey != null && CUSTOM_SINGLE_SELECT_TYPES.contains(typeKey)) {
                    support = FieldSupport.SINGLE_SELECT;
                } else if ("com.atlassian.jira.plugin.system.customfieldtypes:float".equals(typeKey)) {
                    support = FieldSupport.NUMBER;
                } else {
                    support = FieldSupport.OTHER;
                }
            } else {
                support = SYSTEM_TEXT_FIELDS.contains(id) ? FieldSupport.TEXT : FieldSupport.OTHER;
            }
            String name = orderable != null && orderable.getName() != null ? orderable.getName()
                    : (field != null && field.getName() != null ? field.getName() : id);
            out.put(id, new ResolvedField(id, name, isCustom, cf, support));
        }
        return out;
    }

    /**
     * Validates custom field applicability in every requested mapping pair, field type support for FIELD.equals
     * and default values, and option validity for single-select fields.
     * Returns resolved option labels map: pairKey -> fieldId -> optionId -> optionLabel.
     */
    private Map<String, Map<String, Map<String, String>>> validateFieldApplicabilityAndOptions(
            ManagedSpec spec,
            List<ResolvedMapping> mappings,
            Map<String, ResolvedField> resolvedFields) {
        // Collect option IDs required per single-select field
        Map<String, Set<String>> requiredOptionsByField = new TreeMap<>();
        for (Rule rule : spec.rules()) {
            ResolvedField targetField = resolvedFields.get(rule.targetFieldId());
            if (rule.thenBranch().hasDefault() || rule.otherwiseBranch().hasDefault()) {
                if (targetField.support() == FieldSupport.OTHER || targetField.support() == FieldSupport.NUMBER) {
                    throw new InvalidRequestException("Field '" + targetField.id()
                            + "' does not support 'default' values; only text and single-select fields are supported.");
                }
                if (targetField.support() == FieldSupport.SINGLE_SELECT) {
                    collectSelectValue(targetField.id(), rule.thenBranch().defaultValue(), requiredOptionsByField);
                    collectSelectValue(targetField.id(), rule.otherwiseBranch().defaultValue(), requiredOptionsByField);
                }
            }
            for (RuleCondition cond : rule.leaves()) {
                if (cond.kind() == ConditionKind.FIELD) {
                    ResolvedField condField = resolvedFields.get(cond.fieldId());
                    if (cond.operator() != null) {
                        if (condField.support() == FieldSupport.OTHER) {
                            throw new InvalidRequestException("Field '" + condField.id()
                                    + "' does not support presence checks; use text, number or single-select fields.");
                        }
                        continue;
                    }
                    if (condField.support() == FieldSupport.OTHER || condField.support() == FieldSupport.NUMBER) {
                        throw new InvalidRequestException("Field '" + condField.id()
                                + "' does not support FIELD equals conditions; only text and single-select fields are supported.");
                    }
                    if (condField.support() == FieldSupport.SINGLE_SELECT) {
                        collectSelectValue(condField.id(), cond.equalsValue(), requiredOptionsByField);
                    }
                }
            }
        }

        Map<String, Map<String, Map<String, String>>> resolvedOptionLabels = new TreeMap<>();
        for (ResolvedMapping rm : mappings) {
            IssueContextImpl ctx = new IssueContextImpl(rm.pair().projectLong(), rm.pair().issueTypeId());
            String pairKey = rm.pair().projectId() + ":" + rm.pair().issueTypeId();
            for (ResolvedField rf : resolvedFields.values()) {
                if (!rf.custom()) continue;
                FieldConfig config = rf.customField().getRelevantConfig(ctx);
                if (config == null) {
                    throw new InvalidRequestException("Field '" + rf.id() + "' is not applicable to "
                            + rm.projectKey() + " issueType " + rm.issueTypeId() + ".");
                }
                Set<String> neededOptions = requiredOptionsByField.get(rf.id());
                if (neededOptions != null && !neededOptions.isEmpty()) {
                    Options fieldOptions = options.getOptions(config);
                    if (fieldOptions == null) {
                        throw new InvalidRequestException("No options are configured for single-select field '"
                                + rf.id() + "' in " + rm.projectKey() + ":" + rm.issueTypeId() + ".");
                    }
                    Map<String, String> labels = resolvedOptionLabels
                            .computeIfAbsent(pairKey, ignored -> new TreeMap<>())
                            .computeIfAbsent(rf.id(), ignored -> new TreeMap<>());
                    for (String optionIdStr : neededOptions) {
                        long optionId = Long.parseLong(optionIdStr);
                        Option opt = fieldOptions.getOptionById(optionId);
                        if (opt == null || Boolean.TRUE.equals(opt.getDisabled())) {
                            throw new InvalidRequestException("Option '" + optionIdStr
                                    + "' is not an active option for field '" + rf.id()
                                    + "' in " + rm.projectKey() + ":" + rm.issueTypeId() + ".");
                        }
                        labels.put(optionIdStr, opt.getValue() == null ? optionIdStr : opt.getValue());
                    }
                }
            }
        }
        return resolvedOptionLabels;
    }

    private static void collectSelectValue(String fieldId, String value, Map<String, Set<String>> collector) {
        if (value == null) return;
        if (!POSITIVE_DECIMAL.matcher(value).matches()) {
            throw new InvalidRequestException("Single-select field '" + fieldId
                    + "' requires a positive decimal option ID, got '" + value + "'.");
        }
        try {
            if (Long.parseLong(value) <= 0) {
                throw new InvalidRequestException("Single-select field '" + fieldId + "' requires a positive option ID.");
            }
        } catch (NumberFormatException e) {
            throw new InvalidRequestException("Single-select field '" + fieldId + "' option ID is out of range.");
        }
        collector.computeIfAbsent(fieldId, ignored -> new TreeSet<>()).add(value);
    }

    private List<FieldConfigEntry> inspectFieldConfigurations(ManagedSpec spec, List<ResolvedMapping> mappings) {
        Set<String> fieldIds = new TreeSet<>();
        fieldIds.addAll(spec.targetFields());
        fieldIds.addAll(spec.controllingFields());

        List<FieldConfigEntry> out = new ArrayList<>();
        for (ResolvedMapping rm : mappings) {
            FieldLayout layout = fieldLayouts.getFieldLayout(rm.project(), rm.issueTypeId());
            Long layoutId = layout == null ? null : layout.getId();
            String layoutName = layout == null || layout.getName() == null ? "Default Field Configuration" : layout.getName();
            for (String fieldId : fieldIds) {
                FieldLayoutItem item = layout == null ? null : layout.getFieldLayoutItem(fieldId);
                boolean hidden = item != null && item.isHidden();
                boolean required = item != null && item.isRequired();
                out.add(new FieldConfigEntry(
                        rm.pair().projectId(), rm.projectKey(), rm.issueTypeId(),
                        fieldId, layoutId, layoutName, hidden, required));
            }
        }
        return out;
    }

    private void addFieldConfigConflicts(
            ManagedSpec spec,
            List<FieldConfigEntry> fieldConfigs,
            List<Map<String, Object>> conflicts) {
        Set<String> targetFields = spec.targetFields();
        Set<String> controllingFields = spec.controllingFields();

        Map<String, Set<String>> weakeningReasonsByField = new HashMap<>();
        for (Rule rule : spec.rules()) {
            collectRequiredWeakening(rule.targetFieldId(), rule.thenBranch(), weakeningReasonsByField);
            collectRequiredWeakening(rule.targetFieldId(), rule.otherwiseBranch(), weakeningReasonsByField);
        }

        for (FieldConfigEntry entry : fieldConfigs) {
            if (entry.hidden()) {
                boolean isTarget = targetFields.contains(entry.fieldId());
                boolean isControl = controllingFields.contains(entry.fieldId());
                String roleDesc = (isTarget && isControl) ? "target and controlling"
                        : (isTarget ? "target" : "controlling");
                conflicts.add(fieldConfigConflict(entry,
                        "Effective Field Configuration '" + entry.sourceName() + "' hides " + roleDesc
                                + " field '" + entry.fieldId() + "' for " + entry.projectKey()
                                + ":" + entry.issueTypeId() + "."));
            }
            if (entry.required() && targetFields.contains(entry.fieldId())) {
                Set<String> reasons = weakeningReasonsByField.get(entry.fieldId());
                if (reasons != null && !reasons.isEmpty()) {
                    conflicts.add(fieldConfigConflict(entry,
                            "Effective Field Configuration '" + entry.sourceName() + "' marks field '"
                                    + entry.fieldId() + "' as required for " + entry.projectKey() + ":"
                                    + entry.issueTypeId() + "; Behaviour cannot " + String.join(", ", reasons) + "."));
                }
            }
        }
    }

    private static void collectRequiredWeakening(String fieldId, ActionBranch branch, Map<String, Set<String>> out) {
        if (Boolean.FALSE.equals(branch.visible())) {
            out.computeIfAbsent(fieldId, ignored -> new LinkedHashSet<>()).add("hide it");
        }
        if (Boolean.FALSE.equals(branch.required())) {
            out.computeIfAbsent(fieldId, ignored -> new LinkedHashSet<>()).add("make it optional");
        }
        if (Boolean.TRUE.equals(branch.readOnly())) {
            out.computeIfAbsent(fieldId, ignored -> new LinkedHashSet<>()).add("make it read-only");
        }
    }

    private static Map<String, Object> fieldConfigConflict(FieldConfigEntry entry, String reason) {
        Map<String, Object> conflict = new LinkedHashMap<>();
        conflict.put("kind", "FIELD_CONFIGURATION");
        conflict.put("severity", "BLOCKING");
        conflict.put("project", entry.projectKey());
        conflict.put("projectId", entry.projectId());
        conflict.put("issueType", entry.issueTypeId());
        conflict.put("fieldId", entry.fieldId());
        if (entry.sourceId() != null) conflict.put("sourceId", entry.sourceId());
        conflict.put("sourceName", entry.sourceName());
        conflict.put("hidden", entry.hidden());
        conflict.put("required", entry.required());
        conflict.put("reason", reason);
        return conflict;
    }

    private void addNeighbourFindings(
            ManagedSpec targetSpec,
            List<ResolvedMapping> resolvedMappings,
            List<BehaviourSnapshot.ProjectOverlap> neighbours,
            List<Map<String, Object>> conflicts,
            List<Map<String, Object>> warnings) {
        Set<String> ourTargets = targetSpec.targetFields();
        Set<String> ourTriggers = targetSpec.controllingFields();
        Map<ProjectPair, ResolvedMapping> resolvedByPair = new HashMap<>(resolvedMappings.size() * 2);
        for (ResolvedMapping rm : resolvedMappings) {
            resolvedByPair.put(rm.pair(), rm);
        }

        for (BehaviourSnapshot.ProjectOverlap overlap : neighbours) {
            Configuration other = overlap.configuration();
            List<String> overlapPairs = new ArrayList<>(overlap.overlappingPairs().size());
            for (ProjectPair pair : overlap.overlappingPairs()) {
                ResolvedMapping rm = resolvedByPair.get(pair);
                overlapPairs.add(rm.projectKey() + ":" + rm.issueTypeId());
            }

            Set<String> otherTargetFields = new TreeSet<>();
            for (BehaviourSource.Field f : other.fields()) {
                otherTargetFields.add(f.id());
            }
            DecodeResult otherDecoded = BehaviourTemplateCodec.verifyAndDecode(other);
            boolean opaqueScript;
            if (otherDecoded instanceof DecodeResult.Managed otherManaged) {
                otherTargetFields.addAll(otherManaged.spec().targetFields());
                opaqueScript = false;
            } else {
                opaqueScript = hasAnyScript(other);
            }

            List<String> commonTargets = otherTargetFields.stream()
                    .filter(ourTargets::contains)
                    .sorted()
                    .toList();
            List<String> commonTriggers = otherTargetFields.stream()
                    .filter(ourTriggers::contains)
                    .sorted()
                    .toList();

            if (!commonTargets.isEmpty()) {
                Map<String, Object> conflict = new LinkedHashMap<>();
                conflict.put("kind", "BEHAVIOUR_CONFLICT");
                conflict.put("severity", "BLOCKING");
                conflict.put("behaviourId", other.id());
                conflict.put("behaviourName", other.name());
                conflict.put("commonFields", commonTargets);
                conflict.put("overlappingMappings", overlapPairs);
                conflict.put("reason", "Active Behaviour '" + other.id() + "' (" + other.name()
                        + ") already targets field(s) " + commonTargets + " in overlapping scope " + overlapPairs + ".");
                conflicts.add(conflict);
            } else {
                Map<String, Object> warn = new LinkedHashMap<>();
                warn.put("kind", "BEHAVIOUR_OVERLAP");
                warn.put("behaviourId", other.id());
                warn.put("behaviourName", other.name());
                warn.put("commonFields", commonTriggers);
                warn.put("hasOpaqueScript", opaqueScript);
                warn.put("overlappingMappings", overlapPairs);
                warn.put("message", opaqueScript
                        ? "Active Behaviour '" + other.id() + "' (" + other.name()
                                + ") overlaps scope " + overlapPairs + " with an opaque script that was not executed."
                        : "Active Behaviour '" + other.id() + "' (" + other.name()
                                + ") overlaps scope " + overlapPairs + ".");
                warnings.add(warn);
            }
        }
    }

    private static void addUnverifiableStateConflicts(
            Configuration targetConfig,
            List<Configuration> nameCollisions,
            List<Configuration> overlappingNeighbours,
            List<Map<String, Object>> conflicts) {
        Set<String> reported = new HashSet<>();
        List<Configuration> relevant = new ArrayList<>();
        if (targetConfig != null) relevant.add(targetConfig);
        relevant.addAll(nameCollisions);
        relevant.addAll(overlappingNeighbours);
        for (Configuration cfg : relevant) {
            if (reported.contains(cfg.id())) continue;
            String detail = findUnverifiableDetail(cfg);
            if (detail != null) {
                reported.add(cfg.id());
                Map<String, Object> conflict = new LinkedHashMap<>();
                conflict.put("kind", "UNVERIFIABLE_STATE");
                conflict.put("severity", "BLOCKING");
                conflict.put("behaviourId", cfg.id());
                conflict.put("behaviourName", cfg.name());
                conflict.put("reason", "Cannot reliably confirm " + detail + " on relevant Behaviour '"
                        + cfg.id() + "' (" + cfg.name() + ") for stale-plan protection.");
                conflicts.add(conflict);
            }
        }
    }

    private static String findUnverifiableDetail(Configuration cfg) {
        if (cfg.initialiser() != null && !cfg.initialiser().verifiable()) {
            return "initialiser script state";
        }
        for (BehaviourSource.Field f : cfg.fields()) {
            if (f.script() != null && !f.script().verifiable()) {
                return "script state on field '" + f.id() + "'";
            }
            for (Condition c : f.when()) {
                if (!c.verifiable()) {
                    return "when condition '" + c.kind() + "' value on field '" + f.id() + "'";
                }
            }
            for (Condition c : f.except()) {
                if (!c.verifiable()) {
                    return "except condition '" + c.kind() + "' value on field '" + f.id() + "'";
                }
            }
        }
        return null;
    }

    private static boolean hasAnyScript(Configuration config) {
        if (config.initialiser() != null && config.initialiser().unsupported()) return true;
        for (BehaviourSource.Field f : config.fields()) {
            if (f.script() != null && f.script().unsupported()) return true;
        }
        return false;
    }

    private static List<Configuration> findNameCollisions(Inventory inventory, String name) {
        return inventory.configurations().stream()
                .filter(c -> c.name() != null && c.name().trim().equalsIgnoreCase(name))
                .sorted(Comparator.comparing(Configuration::id))
                .toList();
    }

    private static Configuration findById(Inventory inventory, String id) {
        for (Configuration c : inventory.configurations()) {
            if (id.equals(c.id())) return c;
        }
        return null;
    }

    private static Map<String, Object> nameConflict(Configuration existing, String reason) {
        Map<String, Object> conflict = new LinkedHashMap<>();
        conflict.put("kind", "NAME_CONFLICT");
        conflict.put("severity", "BLOCKING");
        conflict.put("behaviourId", existing.id());
        conflict.put("behaviourName", existing.name());
        conflict.put("reason", reason);
        return conflict;
    }

    private ResolvedMapping resolveDisplayOnlyMapping(ProjectPair pair) {
        Project project = projects.getProjectObj(pair.projectLong());
        String key = project != null && project.getKey() != null ? project.getKey() : pair.projectId();
        String pName = project != null && project.getName() != null ? project.getName() : key;
        IssueType type = constants.getIssueType(pair.issueTypeId());
        String tName = type != null && type.getName() != null ? type.getName() : pair.issueTypeId();
        return new ResolvedMapping(pair, project, key, pName, pair.issueTypeId(), tName);
    }

    private String lookupFieldName(String fieldId) {
        OrderableField orderable = fields.getOrderableField(fieldId);
        if (orderable != null && orderable.getName() != null) return orderable.getName();
        Field field = fields.getField(fieldId);
        if (field != null && field.getName() != null) return field.getName();
        return fieldId;
    }

    private Map<String, Object> buildBeforeView(
            Configuration existing,
            boolean managed,
            ManagedSpec beforeSpec,
            Map<ProjectPair, ResolvedMapping> mappingMeta) {
        if (existing == null) return null;
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", existing.id());
        view.put("name", existing.name());
        view.put("managed", managed);
        view.put("disabled", existing.disabled());
        if (managed && beforeSpec != null) {
            view.put("mappings", beforeSpec.mappings().stream()
                    .map(p -> mappingView(mappingMeta.get(p)))
                    .toList());
            view.put("rules", beforeSpec.rules().stream().map(BehaviourConfigurationPlanner::ruleView).toList());
        } else {
            // Safe identification only: never expose raw foreign scripts or secrets.
            view.put("shared", existing.shared());
            view.put("mappingCount", existing.mappings().size());
            view.put("fieldCount", existing.fields().size());
            view.put("hasUnsupportedScripts", hasAnyScript(existing));
        }
        return view;
    }

    private Map<String, Object> buildAfterView(
            String id,
            String name,
            ManagedSpec targetSpec,
            Map<ProjectPair, ResolvedMapping> mappingMeta) {
        Map<String, Object> view = new LinkedHashMap<>();
        if (id != null) view.put("id", id);
        view.put("name", name);
        view.put("managed", true);
        view.put("templateVersion", targetSpec.version());
        view.put("mappings", targetSpec.mappings().stream()
                .map(p -> mappingView(mappingMeta.get(p)))
                .toList());
        view.put("rules", targetSpec.rules().stream().map(BehaviourConfigurationPlanner::ruleView).toList());
        return view;
    }

    private Map<String, Object> buildDiffView(
            ManagedSpec beforeSpec,
            ManagedSpec targetSpec,
            boolean beforeManaged,
            PlanStatus status,
            Map<ProjectPair, ResolvedMapping> mappingMeta) {
        Map<String, Object> diff = new LinkedHashMap<>();
        String action = switch (status) {
            case WOULD_CREATE -> "CREATE";
            case WOULD_UPDATE -> "UPDATE";
            case UNCHANGED -> "NONE";
            case BLOCKED -> beforeSpec == null && !beforeManaged ? "BLOCKED" : "BLOCKED";
            case NOT_FOUND -> "NOT_FOUND";
        };
        diff.put("action", action);

        Set<ProjectPair> beforePairs = beforeSpec == null ? Set.of() : new LinkedHashSet<>(beforeSpec.mappings());
        Set<ProjectPair> afterPairs = new LinkedHashSet<>(targetSpec.mappings());

        List<Map<String, Object>> addedMappings = afterPairs.stream()
                .filter(p -> !beforePairs.contains(p))
                .map(p -> mappingView(mappingMeta.get(p)))
                .toList();
        List<Map<String, Object>> removedMappings = beforePairs.stream()
                .filter(p -> !afterPairs.contains(p))
                .map(p -> mappingView(mappingMeta.get(p)))
                .toList();
        List<Map<String, Object>> unchangedMappings = afterPairs.stream()
                .filter(beforePairs::contains)
                .map(p -> mappingView(mappingMeta.get(p)))
                .toList();

        Map<String, Object> mappingsDiff = new LinkedHashMap<>();
        mappingsDiff.put("added", addedMappings);
        mappingsDiff.put("removed", removedMappings);
        mappingsDiff.put("unchanged", unchangedMappings);
        diff.put("mappings", mappingsDiff);

        List<Rule> beforeRules = beforeSpec == null ? List.of() : beforeSpec.rules();
        List<Rule> afterRules = targetSpec.rules();
        Set<Rule> beforeSet = new LinkedHashSet<>(beforeRules);
        Set<Rule> afterSet = new LinkedHashSet<>(afterRules);

        List<Map<String, Object>> addedRules = afterRules.stream()
                .filter(r -> !beforeSet.contains(r))
                .map(BehaviourConfigurationPlanner::ruleView)
                .toList();
        List<Map<String, Object>> removedRules = beforeRules.stream()
                .filter(r -> !afterSet.contains(r))
                .map(BehaviourConfigurationPlanner::ruleView)
                .toList();
        List<Map<String, Object>> unchangedRules = afterRules.stream()
                .filter(beforeSet::contains)
                .map(BehaviourConfigurationPlanner::ruleView)
                .toList();

        Map<String, Object> rulesDiff = new LinkedHashMap<>();
        rulesDiff.put("added", addedRules);
        rulesDiff.put("removed", removedRules);
        rulesDiff.put("unchanged", unchangedRules);
        diff.put("rules", rulesDiff);
        return diff;
    }

    private Map<String, Object> buildScopeView(
            ManagedSpec beforeSpec,
            ManagedSpec targetSpec,
            Map<ProjectPair, ResolvedMapping> allMappingMeta,
            Map<String, String> allFieldNames,
            List<FieldConfigEntry> fieldConfigs) {
        Map<String, Map<String, Object>> projectViews = new TreeMap<>();
        Map<String, Map<String, Object>> typeViews = new TreeMap<>();
        for (ResolvedMapping rm : allMappingMeta.values()) {
            projectViews.computeIfAbsent(rm.pair().projectId(), ignored -> {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("id", rm.pair().projectId());
                p.put("key", rm.projectKey());
                p.put("name", rm.projectName());
                return p;
            });
            typeViews.computeIfAbsent(rm.issueTypeId(), ignored -> {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("id", rm.issueTypeId());
                t.put("name", rm.issueTypeName());
                return t;
            });
        }

        Set<String> forms = new TreeSet<>();
        Set<String> targets = new TreeSet<>();
        Set<String> triggers = new TreeSet<>();
        collectRuleScope(beforeSpec, forms, targets, triggers);
        collectRuleScope(targetSpec, forms, targets, triggers);

        List<Map<String, Object>> fcViews = new ArrayList<>();
        for (FieldConfigEntry fc : fieldConfigs) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("project", fc.projectKey());
            item.put("projectId", fc.projectId());
            item.put("issueType", fc.issueTypeId());
            item.put("fieldId", fc.fieldId());
            if (fc.sourceId() != null) item.put("sourceId", fc.sourceId());
            item.put("sourceName", fc.sourceName());
            item.put("hidden", fc.hidden());
            item.put("required", fc.required());
            fcViews.add(item);
        }

        Map<String, Object> affectedMappings = new LinkedHashMap<>();
        affectedMappings.put("before", beforeSpec == null ? List.of() : beforeSpec.mappings().stream()
                .map(p -> mappingView(allMappingMeta.get(p))).toList());
        affectedMappings.put("after", targetSpec.mappings().stream()
                .map(p -> mappingView(allMappingMeta.get(p))).toList());

        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("projects", List.copyOf(projectViews.values()));
        scope.put("issueTypes", List.copyOf(typeViews.values()));
        scope.put("forms", List.copyOf(forms));
        scope.put("targetFields", targets.stream().map(id -> fieldRef(id, allFieldNames.getOrDefault(id, id))).toList());
        scope.put("triggerFields", triggers.stream().map(id -> fieldRef(id, allFieldNames.getOrDefault(id, id))).toList());
        scope.put("fieldConfigurations", fcViews);
        scope.put("affectedMappings", affectedMappings);
        return scope;
    }

    private static void collectRuleScope(ManagedSpec spec, Set<String> forms, Set<String> targets, Set<String> triggers) {
        if (spec == null) return;
        for (Rule r : spec.rules()) {
            forms.add(r.form().name());
            targets.add(r.targetFieldId());
            triggers.addAll(r.controllingFields());
        }
    }

    private static Map<String, Object> fieldRef(String id, String name) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        return m;
    }

    private static Map<String, Object> mappingView(ResolvedMapping rm) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("projectId", rm.pair().projectId());
        m.put("project", rm.projectKey());
        m.put("issueTypeId", rm.issueTypeId());
        m.put("issueType", rm.issueTypeName());
        return m;
    }

    private static Map<String, Object> ruleView(Rule rule) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("form", rule.form().name());
        m.put("target", rule.targetFieldId());
        m.put("when", rule.when().stream().map(BehaviourTemplateCodec::conditionJson).toList());
        m.put("then", branchView(rule.thenBranch()));
        m.put("otherwise", branchView(rule.otherwiseBranch()));
        return m;
    }

    private static Map<String, Object> branchView(ActionBranch branch) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (branch.visible() != null) m.put("visible", branch.visible());
        if (branch.required() != null) m.put("required", branch.required());
        if (branch.readOnly() != null) m.put("readOnly", branch.readOnly());
        if (branch.hasDefault()) m.put("default", branch.defaultValue());
        return m;
    }

    private String computeFingerprint(
            ParsedRequest request,
            String targetName,
            ManagedSpec targetSpec,
            Inventory inventory,
            Configuration targetConfig,
            List<Configuration> nameCollisions,
            List<Configuration> overlappingNeighbours,
            List<ResolvedMapping> resolvedMappings,
            Map<String, String> resolvedStatuses,
            Map<String, String> resolvedRoles,
            Map<String, ResolvedField> resolvedFields,
            Map<String, Map<String, Map<String, String>>> resolvedOptions,
            List<FieldConfigEntry> fieldConfigs,
            PlanStatus status,
            Map<String, Object> beforeView,
            Map<String, Object> afterView,
            Map<String, Object> diffView,
            Map<String, Object> scopeView,
            List<Map<String, Object>> conflicts,
            List<Map<String, Object>> warnings) {
        Map<String, Object> fp = new LinkedHashMap<>();
        fp.put("templateVersion", targetSpec.version());
        fp.put("scriptRunnerVersion", inventory.version());
        fp.put("verifiedFormat", inventory.verifiedFormat());
        fp.put("mode", request.isCreate() ? "CREATE" : "EXISTING");
        fp.put("targetName", targetName);
        fp.put("existingId", request.existingId());
        fp.put("targetSpec", BehaviourTemplateCodec.toSpecJson(targetSpec));
        fp.put("status", status.name());
        fp.put("targetConfig", targetConfig == null ? null : fingerprintConfig(targetConfig));
        fp.put("nameCollisions", nameCollisions.stream().map(BehaviourConfigurationPlanner::fingerprintConfig).toList());
        fp.put("overlappingNeighbours", overlappingNeighbours.stream()
                .map(BehaviourConfigurationPlanner::fingerprintConfig).toList());
        fp.put("resolvedMappings", resolvedMappings.stream().map(BehaviourConfigurationPlanner::mappingView).toList());
        fp.put("resolvedStatuses", resolvedStatuses);
        fp.put("resolvedRoles", resolvedRoles);
        Map<String, Object> fieldMeta = new TreeMap<>();
        for (ResolvedField rf : resolvedFields.values()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("name", rf.name());
            fm.put("custom", rf.custom());
            fm.put("support", rf.support().name());
            fieldMeta.put(rf.id(), fm);
        }
        fp.put("resolvedFields", fieldMeta);
        fp.put("resolvedOptions", resolvedOptions);
        fp.put("fieldConfigs", fieldConfigs.stream().map(fc -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("projectId", fc.projectId());
            m.put("issueTypeId", fc.issueTypeId());
            m.put("fieldId", fc.fieldId());
            m.put("sourceId", fc.sourceId());
            m.put("sourceName", fc.sourceName());
            m.put("hidden", fc.hidden());
            m.put("required", fc.required());
            return m;
        }).toList());
        fp.put("before", beforeView);
        fp.put("after", afterView);
        fp.put("diff", diffView);
        fp.put("scope", scopeView);
        fp.put("conflicts", conflicts);
        fp.put("warnings", warnings);
        return codec.fingerprint(fp);
    }

    private static Map<String, Object> fingerprintConfig(Configuration c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.id());
        m.put("name", c.name());
        m.put("description", c.description());
        m.put("guideWorkflow", c.guideWorkflow());
        m.put("disabled", c.disabled());
        m.put("mappings", c.mappings().stream()
                .sorted(Comparator.comparing((Mapping mp) -> mp.kind().name())
                        .thenComparing(Mapping::scopeId)
                        .thenComparing(Mapping::typeId))
                .map(mp -> mp.kind().name() + ":" + mp.scopeId() + ":" + mp.typeId())
                .toList());
        m.put("initialiser", fingerprintScript(c.initialiser()));
        m.put("fields", c.fields().stream().map(f -> {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("id", f.id());
            fm.put("hidden", f.hidden());
            fm.put("required", f.required());
            fm.put("readOnly", f.readOnly());
            fm.put("when", f.when().stream().map(BehaviourConfigurationPlanner::fingerprintCond).toList());
            fm.put("except", f.except().stream().map(BehaviourConfigurationPlanner::fingerprintCond).toList());
            fm.put("script", fingerprintScript(f.script()));
            return fm;
        }).toList());
        return m;
    }

    static Map<String, Object> fingerprintCond(Condition c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", c.kind());
        m.put("roleId", c.roleId());
        m.put("valueDigest", c.valueDigest());
        m.put("verifiable", c.verifiable());
        return m;
    }

    static Map<String, Object> fingerprintScript(Script s) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (s == null) {
            m.put("kind", "NONE");
            return m;
        }
        m.put("kind", s.kind().name());
        m.put("value", s.value());
        m.put("hasParameters", s.hasParameters());
        m.put("parametersDigest", s.parametersDigest());
        m.put("contentDigest", s.contentDigest());
        m.put("verifiable", s.verifiable());
        return m;
    }

    private static void requireOnlyKeys(JsonNode obj, Set<String> allowed, String where) {
        Iterator<String> it = obj.fieldNames();
        while (it.hasNext()) {
            String key = it.next();
            if (!allowed.contains(key)) {
                throw new InvalidRequestException("Unknown field '" + key + "' in " + where + ".");
            }
        }
    }

    private static void requireExactKeys(JsonNode obj, Set<String> expected, String where) {
        requireOnlyKeys(obj, expected, where);
        for (String key : expected) {
            if (!obj.has(key)) {
                throw new InvalidRequestException("Missing required field '" + key + "' in " + where + ".");
            }
        }
    }

    private static String requireNonBlankText(JsonNode node, String field, int maxLength) {
        if (node == null || !node.isTextual()) {
            throw new InvalidRequestException("Field '" + field + "' must be a non-empty string.");
        }
        String trimmed = node.textValue().trim();
        if (trimmed.isEmpty() || trimmed.length() > maxLength) {
            throw new InvalidRequestException("Field '" + field + "' must be 1.." + maxLength + " characters.");
        }
        return trimmed;
    }

    private static String requireExactText(JsonNode node, String field, int maxLength) {
        if (node == null || !node.isTextual()) {
            throw new InvalidRequestException("Field '" + field + "' must be a non-empty string.");
        }
        String value = node.textValue();
        if (value.isBlank() || value.length() > maxLength) {
            throw new InvalidRequestException("Field '" + field + "' must be 1.." + maxLength + " non-blank characters.");
        }
        return value;
    }

    private static String requireSingleLineText(JsonNode node, String field, int maxLength) {
        String text = requireNonBlankText(node, field, maxLength);
        if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            throw new InvalidRequestException("Field '" + field + "' must be a single-line identifier.");
        }
        return text;
    }

    private static String requirePositiveDecimal(JsonNode node, String field) {
        String text = requireNonBlankText(node, field, 32);
        if (!POSITIVE_DECIMAL.matcher(text).matches()) {
            throw new InvalidRequestException("Field '" + field + "' must be a positive decimal ID string.");
        }
        try {
            if (Long.parseLong(text) <= 0) {
                throw new InvalidRequestException("Field '" + field + "' must be a positive decimal ID string.");
            }
        } catch (NumberFormatException e) {
            throw new InvalidRequestException("Field '" + field + "' is out of range.");
        }
        return text;
    }

    private static Boolean optionalStrictBoolean(JsonNode obj, String key, String where) {
        if (!obj.has(key)) return null;
        JsonNode node = obj.get(key);
        if (node == null || !node.isBoolean()) {
            throw new InvalidRequestException("Field '" + where + "." + key + "' must be a boolean.");
        }
        return node.booleanValue();
    }
}
