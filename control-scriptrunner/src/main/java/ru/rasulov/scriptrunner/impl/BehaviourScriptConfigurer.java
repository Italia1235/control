package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.CustomFieldManager;
import com.atlassian.jira.issue.fields.Field;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.issue.fields.OrderableField;
import com.atlassian.jira.issue.fields.config.manager.IssueTypeSchemeManager;
import com.atlassian.jira.issue.issuetype.IssueType;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.user.ApplicationUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.api.exception.ServiceException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.ScriptRedaction;
import ru.rasulov.common.impl.tools.ToolArguments;
import ru.rasulov.common.impl.undo.ChangeJournal;
import ru.rasulov.scriptrunner.impl.BehaviourConfigurationPlanner.RawMapping;
import ru.rasulov.scriptrunner.impl.BehaviourConfigurationPlanner.ResolvedMapping;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Condition;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Configuration;
import ru.rasulov.scriptrunner.impl.BehaviourSource.FieldDetail;
import ru.rasulov.scriptrunner.impl.BehaviourSource.FieldScript;
import ru.rasulov.scriptrunner.impl.BehaviourSource.FullConfig;
import ru.rasulov.scriptrunner.impl.BehaviourSource.FullInventory;
import ru.rasulov.scriptrunner.impl.BehaviourSource.HandlerMeta;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Mapping;
import ru.rasulov.scriptrunner.impl.BehaviourSource.MappingKind;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ProjectPair;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Script;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ScriptKind;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ScriptWriteSession;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static ru.rasulov.scriptrunner.impl.ScriptPreview.entry;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.maskedWarning;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.restore;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.syntaxError;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.trim;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.unverifiedVersion;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.warning;

/**
 * Preview and confirmed apply of {@code configure_behaviour_script}. Never calls {@code createConfig}, never mutates
 * cached ScriptRunner objects, makes at most one {@code setConfig} call and one {@code addMapping} call per project,
 * never retries or compensates, and never logs or returns stored code or SR exception text.
 */
final class BehaviourScriptConfigurer {
    static final String OPERATION = "configure_behaviour_script";
    private static final String LOCK_NAME = BehaviourConfigurationTools.LOCK_NAME;
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final int MAX_NAME = 255;
    private static final int MAX_FIELD_ID = 255;
    private static final int MAX_MAPPINGS = 100;
    private static final int MAX_FIELD_SCRIPTS = 20;
    private static final int MAX_SCRIPT_CHARS = 50_000;
    private static final int MAX_TOTAL_CODE_CHARS = 100_000;
    private static final int MAX_STORED_REPLACED_CHARS = 100_000;

    private final AdministratorGuard guard;
    private final BehaviourSource source;
    private final ProjectManager projects;
    private final ConstantsManager constants;
    private final IssueTypeSchemeManager issueTypeSchemes;
    private final FieldManager fields;
    private final CustomFieldManager customFields;
    private final NamedLock locks;
    private final PreviewPlanExecutor executor;
    private final ActionPlanCodec codec;
    private final ChangeJournal journal;

    BehaviourScriptConfigurer(
            AdministratorGuard guard,
            BehaviourSource source,
            ProjectManager projects,
            ConstantsManager constants,
            IssueTypeSchemeManager issueTypeSchemes,
            FieldManager fields,
            CustomFieldManager customFields,
            NamedLock locks,
            PreviewPlanExecutor executor,
            ActionPlanCodec codec,
            ChangeJournal journal) {
        this.guard = guard;
        this.source = source;
        this.projects = projects;
        this.constants = constants;
        this.issueTypeSchemes = issueTypeSchemes;
        this.fields = fields;
        this.customFields = customFields;
        this.locks = locks;
        this.executor = executor;
        this.codec = codec;
        this.journal = journal;
    }

    Object configure(JsonNode args) {
        ApplicationUser actor = guard.requireAdministrator();
        BehaviourTools.rejectNulls(args);
        JsonNode dryRun = args.get("dryRun");
        if (dryRun == null || !dryRun.isBoolean()) {
            throw new InvalidRequestException("The argument 'dryRun' must be a boolean.");
        }
        if (!dryRun.booleanValue()) {
            ToolArguments.allowOnly(args, "dryRun", "planId");
            String planId = text(args, "planId");
            if (planId == null || planId.isBlank()) {
                throw new InvalidRequestException("The argument 'planId' is required.");
            }
            return apply(actor, planId);
        }
        Request request = parse(args);
        ScriptWriteSession session = source.openScriptWrite();
        Plan plan = plan(request, session);
        if (!plan.writable()) return previewResponse(plan, null, null);
        return executor.issue(OPERATION, actor.getKey(), args, plan.fingerprint(),
                (planId, expiresAt) -> previewResponse(plan, planId, expiresAt));
    }

    // ---- input ----

    private record Request(String id, String name, List<RawMapping> mappings, String initialiser,
                           List<FieldScript> fieldScripts, Boolean enabled) {
        boolean isCreate() { return id == null; }
    }

    private static Request parse(JsonNode args) {
        ToolArguments.allowOnly(args, "dryRun", "id", "name", "mappings", "initialiser", "fieldScripts", "enabled");
        String id = text(args, "id");
        if (id != null && id.isBlank()) {
            throw new InvalidRequestException("The argument 'id' cannot be blank.");
        }
        String name = null;
        if (args.has("name")) {
            if (id != null) {
                throw new InvalidRequestException("The argument 'name' is not allowed when editing an existing Behaviour.");
            }
            name = trimmed(args, "name", MAX_NAME);
            validateXmlChars("name", name);
        }
        List<RawMapping> mappings = args.has("mappings")
                ? BehaviourConfigurationPlanner.parseMappings(args.get("mappings"), MAX_MAPPINGS)
                : null;
        String initialiser = null;
        int totalCodeChars = 0;
        if (args.has("initialiser")) {
            initialiser = text(args, "initialiser");
            if (initialiser.isBlank() || initialiser.length() > MAX_SCRIPT_CHARS) {
                throw new InvalidRequestException("The argument 'initialiser' must have 1 to " + MAX_SCRIPT_CHARS + " characters.");
            }
            validateXmlChars("initialiser", initialiser);
            totalCodeChars += initialiser.length();
        }
        List<FieldScript> fieldScripts = null;
        if (args.has("fieldScripts")) {
            fieldScripts = parseFieldScripts(args.get("fieldScripts"));
            for (FieldScript fs : fieldScripts) totalCodeChars += fs.script().length();
        }
        if (totalCodeChars > MAX_TOTAL_CODE_CHARS) {
            throw new InvalidRequestException("Total script length in one request must not exceed "
                    + MAX_TOTAL_CODE_CHARS + " characters.");
        }
        JsonNode enabledNode = args.get("enabled");
        if (enabledNode != null && !enabledNode.isBoolean()) {
            throw new InvalidRequestException("The argument 'enabled' must be a boolean.");
        }
        Boolean enabled = enabledNode == null ? null : enabledNode.booleanValue();

        if (id == null) {
            if (name == null || mappings == null || (initialiser == null && fieldScripts == null)) {
                throw new InvalidRequestException(
                        "Creating a Behaviour requires 'name', 'mappings', and 'initialiser' and/or 'fieldScripts'.");
            }
        } else if (mappings == null && initialiser == null && fieldScripts == null && enabled == null) {
            throw new InvalidRequestException("Pass at least one of 'mappings', 'initialiser', 'fieldScripts' or 'enabled'.");
        }
        return new Request(id, name, mappings, initialiser, fieldScripts == null ? List.of() : fieldScripts, enabled);
    }

    private static List<FieldScript> parseFieldScripts(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty() || node.size() > MAX_FIELD_SCRIPTS) {
            throw new InvalidRequestException("The argument 'fieldScripts' must be an array of 1 to "
                    + MAX_FIELD_SCRIPTS + " entries.");
        }
        List<FieldScript> out = new ArrayList<>(node.size());
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            if (item == null || !item.isObject()) {
                throw new InvalidRequestException("fieldScripts[" + i + "] must be an object.");
            }
            BehaviourTools.rejectNulls(item);
            ToolArguments.allowOnly(item, "field", "script");
            String field = trimmed(item, "field", MAX_FIELD_ID);
            if (field == null || field.indexOf('\n') >= 0 || field.indexOf('\r') >= 0) {
                throw new InvalidRequestException("fieldScripts[" + i + "].field must be a non-blank field ID.");
            }
            validateXmlChars("fieldScripts[" + i + "].field", field);
            if (!seen.add(field)) {
                throw new InvalidRequestException("Duplicate field '" + field + "' in 'fieldScripts'.");
            }
            String script = text(item, "script");
            if (script == null || script.isBlank() || script.length() > MAX_SCRIPT_CHARS) {
                throw new InvalidRequestException("fieldScripts[" + i + "].script must have 1 to "
                        + MAX_SCRIPT_CHARS + " characters.");
            }
            validateXmlChars("fieldScripts." + field, script);
            out.add(new FieldScript(field, script));
        }
        return List.copyOf(out);
    }

    private static String text(JsonNode args, String field) {
        JsonNode value = args.get(field);
        if (value == null) return null;
        if (!value.isTextual()) throw new InvalidRequestException("The argument '" + field + "' must be a string.");
        return value.textValue();
    }

    private static String trimmed(JsonNode args, String field, int max) {
        String value = text(args, field);
        if (value == null) return null;
        value = value.trim();
        if (value.isEmpty() || value.length() > max) {
            throw new InvalidRequestException("The argument '" + field + "' must have 1 to " + max + " characters.");
        }
        return value;
    }

    /** Rejects characters forbidden in XML 1.0 and unpaired UTF-16 surrogates, reporting field name and 1-based line. */
    static void validateXmlChars(String fieldName, String value) {
        int line = 1;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\n') {
                line++;
                continue;
            }
            if (c == '\r') {
                if (i + 1 >= value.length() || value.charAt(i + 1) != '\n') line++;
                continue;
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                    i++;
                    continue;
                }
                throw new InvalidRequestException("Field '" + fieldName
                        + "' contains an unpaired UTF-16 surrogate at line " + line + ".");
            }
            if (Character.isLowSurrogate(c)) {
                throw new InvalidRequestException("Field '" + fieldName
                        + "' contains an unpaired UTF-16 surrogate at line " + line + ".");
            }
            boolean validXml = c == 0x9 || (c >= 0x20 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD);
            if (!validXml) {
                throw new InvalidRequestException("Field '" + fieldName
                        + "' contains a character not allowed in XML 1.0 at line " + line + ".");
            }
        }
    }

    // ---- planning ----

    private enum Status { WOULD_CREATE, WOULD_UPDATE, UNCHANGED, NOT_FOUND, BLOCKED }

    private record OverlapSummary(String id, String name, List<String> commonFields, List<String> mappingKeys,
                                  List<String> fieldIds) { }

    private record Plan(
            Status status,
            ScriptWriteSession session,
            FullConfig current,
            String targetName,
            boolean targetDisabled,
            boolean initChanged,
            String nextInitCode,
            Map<String, String> updatedFieldScripts,
            List<FieldScript> addedFieldScripts,
            Set<String> changedFieldIds,
            List<ResolvedMapping> addedMappings,
            List<Mapping> finalMappings,
            List<Map<String, Object>> scopeView,
            List<String> changes,
            List<Map<String, Object>> conflicts,
            List<Map<String, Object>> warnings,
            boolean beforeTooLarge,
            String fingerprint) {
        boolean writable() {
            return status == Status.WOULD_CREATE || status == Status.WOULD_UPDATE;
        }

        boolean needsConfigWrite() {
            return current == null || initChanged || !updatedFieldScripts.isEmpty()
                    || !addedFieldScripts.isEmpty() || targetDisabled != current.config().disabled();
        }
    }

    private Plan plan(Request request, ScriptWriteSession session) {
        List<ResolvedMapping> requestedMappings = request.mappings() == null ? List.of()
                : BehaviourConfigurationPlanner.resolveMappings(projects, issueTypeSchemes, request.mappings());

        FullInventory inventory = session.readAll();
        List<Map<String, Object>> conflicts = new ArrayList<>();
        List<Map<String, Object>> warnings = new ArrayList<>();
        if (!inventory.verifiedFormat()) {
            warnings.add(unverifiedVersion(inventory.version()));
        }

        FullConfig current = request.isCreate() ? null : inventory.findById(request.id());
        if (!request.isCreate() && current == null) {
            return new Plan(Status.NOT_FOUND, session, null, null, false, false, null, Map.of(), List.of(),
                    Set.of(), List.of(), List.of(), List.of(), List.of(), conflicts, warnings, false, null);
        }

        Configuration curCfg = current == null ? null : current.config();
        String targetName = current == null ? request.name() : curCfg.name();

        List<String> nameCollisionIds = new ArrayList<>();
        if (current == null) {
            for (FullConfig other : inventory.configs()) {
                if (targetName.equalsIgnoreCase(trim(other.config().name()))) {
                    nameCollisionIds.add(other.config().id());
                    Map<String, Object> c = entry("NAME_EXISTS");
                    c.put("behaviourId", other.config().id());
                    c.put("message", "A Behaviour named '" + other.config().name() + "' already exists.");
                    conflicts.add(c);
                }
            }
        }

        // Mappings: keep only pairs not already present or covered by '*' of this Behaviour.
        List<ResolvedMapping> addedMappings = new ArrayList<>();
        if (current == null) {
            addedMappings.addAll(requestedMappings);
        } else {
            for (ResolvedMapping rm : requestedMappings) {
                if (!isMappingCovered(curCfg.mappings(), rm.pair())) {
                    addedMappings.add(rm);
                }
            }
        }

        boolean targetDisabled = request.enabled() == null
                ? (curCfg != null && curCfg.disabled())
                : !request.enabled();
        boolean enabledChanged = current == null || targetDisabled != curCfg.disabled();
        boolean enabling = !targetDisabled && (current == null || curCfg.disabled());

        // Initialiser
        boolean initChanged = false;
        String nextInitCode = curCfg != null && curCfg.initialiser().kind() == ScriptKind.INLINE
                ? curCfg.initialiser().value() : null;
        boolean initRestorableOk = true;
        if (request.initialiser() != null) {
            Script curInit = curCfg == null ? new Script(ScriptKind.NONE, null) : curCfg.initialiser();
            if (curInit.kind() == ScriptKind.FILE || curInit.kind() == ScriptKind.UNKNOWN) {
                conflicts.add(scriptConflict("SCRIPT_NOT_EDITABLE", "initialiser",
                        "Initialiser script is FILE or UNKNOWN and cannot be replaced."));
                initRestorableOk = false;
            } else {
                String stored = curInit.kind() == ScriptKind.INLINE ? curInit.value() : null;
                ScriptPreview.Restored restored = restore(request.initialiser(), stored);
                if (restored.code() == null) {
                    Map<String, Object> c = scriptConflict("REDACTED_NOT_RESTORABLE", "initialiser",
                            "A [REDACTED] line could not be traced back unambiguously to the stored code.");
                    c.put("line", restored.line());
                    conflicts.add(c);
                    initRestorableOk = false;
                } else {
                    String candidate = restored.code();
                    validateXmlChars("initialiser", candidate);
                    if (candidate.length() > MAX_SCRIPT_CHARS) {
                        conflicts.add(scriptConflict("CODE_TOO_LARGE", "initialiser",
                                "Restored script exceeds " + MAX_SCRIPT_CHARS + " characters."));
                        initRestorableOk = false;
                    } else if (stored != null && normalizeCode(candidate).equals(normalizeCode(stored))) {
                        nextInitCode = stored;
                    } else {
                        initChanged = true;
                        nextInitCode = candidate;
                    }
                }
            }
        }

        // Field scripts
        Map<String, String> updatedFieldScripts = new LinkedHashMap<>();
        List<FieldScript> addedFieldScripts = new ArrayList<>();
        Set<String> changedFieldIds = new LinkedHashSet<>();
        Map<String, List<FieldDetail>> existingById = new HashMap<>();
        if (current != null) {
            for (FieldDetail fd : current.fields()) {
                existingById.computeIfAbsent(fd.field().id(), ignored -> new ArrayList<>()).add(fd);
            }
        }

        for (FieldScript reqFs : request.fieldScripts()) {
            String fid = reqFs.fieldId();
            List<FieldDetail> existing = existingById.getOrDefault(fid, List.of());
            if (existing.isEmpty()) {
                requireJiraFieldExists(fid);
                ScriptPreview.Restored restored = restore(reqFs.script(), null);
                if (restored.code() == null) {
                    Map<String, Object> c = scriptConflict("REDACTED_NOT_RESTORABLE", fid,
                            "A [REDACTED] line cannot be restored for a new field script.");
                    c.put("line", restored.line());
                    conflicts.add(c);
                } else {
                    addedFieldScripts.add(new FieldScript(fid, restored.code()));
                    changedFieldIds.add(fid);
                }
            } else if (existing.size() > 1) {
                conflicts.add(scriptConflict("SCRIPT_NOT_EDITABLE", fid,
                        "Field '" + fid + "' is configured multiple times in this Behaviour and cannot be edited."));
            } else {
                FieldDetail fd = existing.get(0);
                Script curScript = fd.field().script();
                if (curScript.kind() == ScriptKind.FILE || curScript.kind() == ScriptKind.UNKNOWN) {
                    conflicts.add(scriptConflict("SCRIPT_NOT_EDITABLE", fid,
                            "Field script '" + fid + "' is FILE or UNKNOWN and cannot be replaced."));
                } else {
                    String stored = curScript.kind() == ScriptKind.INLINE ? curScript.value() : null;
                    ScriptPreview.Restored restored = restore(reqFs.script(), stored);
                    if (restored.code() == null) {
                        Map<String, Object> c = scriptConflict("REDACTED_NOT_RESTORABLE", fid,
                                "A [REDACTED] line could not be traced back unambiguously to the stored code.");
                        c.put("line", restored.line());
                        conflicts.add(c);
                    } else {
                        String candidate = restored.code();
                        validateXmlChars("fieldScripts." + fid, candidate);
                        if (candidate.length() > MAX_SCRIPT_CHARS) {
                            conflicts.add(scriptConflict("CODE_TOO_LARGE", fid,
                                    "Restored script exceeds " + MAX_SCRIPT_CHARS + " characters."));
                        } else if (stored == null || !normalizeCode(candidate).equals(normalizeCode(stored))) {
                            updatedFieldScripts.put(fid, candidate);
                            changedFieldIds.add(fid);
                        }
                    }
                }
            }
        }

        // Restored request code size & stored replaced code size checks
        int restoredRequestTotal = (initChanged && nextInitCode != null ? nextInitCode.length() : 0);
        for (String code : updatedFieldScripts.values()) restoredRequestTotal += code.length();
        for (FieldScript added : addedFieldScripts) restoredRequestTotal += added.script().length();
        if (restoredRequestTotal > MAX_TOTAL_CODE_CHARS) {
            Map<String, Object> c = entry("CODE_TOO_LARGE");
            c.put("message", "Restored code in this request exceeds " + MAX_TOTAL_CODE_CHARS + " characters.");
            conflicts.add(c);
        }

        int storedReplacedTotal = 0;
        if (current != null) {
            if (initChanged && curCfg.initialiser().kind() == ScriptKind.INLINE) {
                storedReplacedTotal += curCfg.initialiser().value().length();
            }
            for (FieldDetail fd : current.fields()) {
                if (updatedFieldScripts.containsKey(fd.field().id()) && fd.field().script().kind() == ScriptKind.INLINE) {
                    storedReplacedTotal += fd.field().script().value().length();
                }
            }
        }
        boolean beforeTooLarge = storedReplacedTotal > MAX_STORED_REPLACED_CHARS;
        if (beforeTooLarge) {
            Map<String, Object> c = entry("CODE_TOO_LARGE");
            c.put("message", "Stored code of replaced scripts exceeds " + MAX_STORED_REPLACED_CHARS
                    + " characters and cannot be shown in full.");
            conflicts.add(c);
        }

        // Syntax checks: every changed/new script, plus every kept stored INLINE script when enabling
        if (initChanged && initRestorableOk) {
            checkSyntaxInto("initialiser", nextInitCode, session, conflicts);
        } else if (enabling && curCfg != null && curCfg.initialiser().kind() == ScriptKind.INLINE) {
            checkSyntaxInto("initialiser", curCfg.initialiser().value(), session, conflicts);
        }
        for (Map.Entry<String, String> e : updatedFieldScripts.entrySet()) {
            checkSyntaxInto(e.getKey(), e.getValue(), session, conflicts);
        }
        for (FieldScript added : addedFieldScripts) {
            checkSyntaxInto(added.fieldId(), added.script(), session, conflicts);
        }
        if (enabling && current != null) {
            for (FieldDetail fd : current.fields()) {
                String fid = fd.field().id();
                if (!updatedFieldScripts.containsKey(fid) && fd.field().script().kind() == ScriptKind.INLINE) {
                    checkSyntaxInto(fid, fd.field().script().value(), session, conflicts);
                }
            }
        }

        // Verifiability & copyability check
        boolean needsConfigWrite = current == null || initChanged || !updatedFieldScripts.isEmpty()
                || !addedFieldScripts.isEmpty() || enabledChanged;
        if (current != null) {
            String unverifiableReason = checkVerifiableAndCopyable(
                    inventory, current, needsConfigWrite, initChanged, updatedFieldScripts.keySet());
            if (unverifiableReason != null) {
                Map<String, Object> c = entry("UNVERIFIABLE_STATE");
                c.put("message", unverifiableReason);
                conflicts.add(c);
            }
        }

        // Changes list
        List<String> changes = new ArrayList<>();
        if (current == null) {
            changes.add("name");
            changes.add("mappings");
            if (initChanged) changes.add("initialiser");
            for (FieldScript fs : addedFieldScripts) changes.add("fieldScripts." + fs.fieldId());
            changes.add("enabled");
        } else {
            if (!addedMappings.isEmpty()) changes.add("mappings");
            if (initChanged) changes.add("initialiser");
            for (String fid : changedFieldIds) changes.add("fieldScripts." + fid);
            if (enabledChanged) changes.add("enabled");
        }

        // Final mappings & scope view
        List<Mapping> finalMappings = new ArrayList<>();
        if (curCfg != null) finalMappings.addAll(curCfg.mappings());
        for (ResolvedMapping rm : addedMappings) finalMappings.add(rm.pair().toMapping());
        List<Map<String, Object>> scopeView = buildScopeView(curCfg == null ? List.of() : curCfg.mappings(), addedMappings);

        // Warnings
        boolean pureDisable = current != null && targetDisabled && !initChanged
                && updatedFieldScripts.isEmpty() && addedFieldScripts.isEmpty() && addedMappings.isEmpty();
        if (!pureDisable) {
            warnings.add(warning("SERVER_CODE",
                    "Behaviour Groovy runs on the Jira server without a sandbox for every user who opens a form in "
                            + "scope, on form load and on field change. Syntax check does not catch unknown methods, "
                            + "types or runtime errors; an error affects all users. There is no undo or deletion in "
                            + "Control: restore earlier behaviour with a new edit or set enabled=false."));
        }
        if (current != null
                && BehaviourTemplateCodec.verifyAndDecode(curCfg) instanceof BehaviourTemplateCodec.DecodeResult.Managed) {
            warnings.add(warning("CONTROL_MANAGED",
                    "This Behaviour was created by configure_behaviour. After editing it with "
                            + "configure_behaviour_script, configure_behaviour will no longer update it and undo of "
                            + "the earlier operation will be refused."));
        }

        List<OverlapSummary> overlaps = List.of();
        if (!targetDisabled) {
            Set<String> finalFieldIds = finalFieldIds(current, addedFieldScripts);
            overlaps = findOverlaps(inventory, curCfg == null ? null : curCfg.id(), finalMappings, finalFieldIds);
            for (OverlapSummary ov : overlaps) {
                Map<String, Object> w = warning("OVERLAP",
                        "Active Behaviour '" + ov.id() + "' (" + ov.name()
                                + ") overlaps this scope; Control does not guarantee execution order between Behaviours.");
                w.put("behaviourId", ov.id());
                w.put("behaviourName", ov.name());
                w.put("commonFields", ov.commonFields());
                warnings.add(w);
            }
            addUninspectedCodeWarning(current, initChanged, updatedFieldScripts.keySet(), warnings);
        }

        if (initChanged && nextInitCode != null) {
            maskedWarning("initialiser", nextInitCode, warnings);
        }
        for (Map.Entry<String, String> e : updatedFieldScripts.entrySet()) {
            maskedWarning(e.getKey(), e.getValue(), warnings);
        }
        for (FieldScript added : addedFieldScripts) {
            maskedWarning(added.fieldId(), added.script(), warnings);
        }

        Status status = !conflicts.isEmpty() ? Status.BLOCKED
                : changes.isEmpty() ? Status.UNCHANGED
                : current == null ? Status.WOULD_CREATE : Status.WOULD_UPDATE;

        String fingerprint = (status == Status.WOULD_CREATE || status == Status.WOULD_UPDATE)
                ? computeFingerprint(inventory, current, targetName, targetDisabled, initChanged, nextInitCode,
                updatedFieldScripts, addedFieldScripts, addedMappings, scopeView, nameCollisionIds, overlaps,
                changes, warnings)
                : null;

        return new Plan(status, session, current, targetName, targetDisabled, initChanged, nextInitCode,
                Map.copyOf(updatedFieldScripts), List.copyOf(addedFieldScripts), Set.copyOf(changedFieldIds),
                List.copyOf(addedMappings), List.copyOf(finalMappings), scopeView, List.copyOf(changes),
                List.copyOf(conflicts), List.copyOf(warnings), beforeTooLarge, fingerprint);
    }

    private void requireJiraFieldExists(String fieldId) {
        Field field = fields.getField(fieldId);
        OrderableField orderable = fields.getOrderableField(fieldId);
        if (field == null && orderable == null) {
            throw new InvalidRequestException("Unknown Jira field: " + fieldId);
        }
        boolean isCustom = fields.isCustomField(fieldId) || (field != null && fields.isCustomField(field));
        if (isCustom && customFields.getCustomFieldObject(fieldId) == null) {
            throw new InvalidRequestException("Unknown Jira custom field: " + fieldId);
        }
    }

    private static boolean isMappingCovered(List<Mapping> existing, ProjectPair pair) {
        for (Mapping m : existing) {
            if (m.kind() != MappingKind.PROJECT) continue;
            boolean projMatch = BehaviourSource.WILDCARD.equals(m.scopeId()) || m.scopeId().equals(pair.projectId());
            boolean typeMatch = BehaviourSource.WILDCARD.equals(m.typeId()) || m.typeId().equals(pair.issueTypeId());
            if (projMatch && typeMatch) return true;
        }
        return false;
    }

    private static String normalizeCode(String code) {
        return code.replace("\r\n", "\n").trim();
    }

    private static Map<String, Object> scriptConflict(String kind, String scriptName, String message) {
        Map<String, Object> c = entry(kind);
        c.put("script", scriptName);
        c.put("message", message);
        return c;
    }

    private static void checkSyntaxInto(String scriptName, String code, ScriptWriteSession session,
                                        List<Map<String, Object>> conflicts) {
        ListenerSyntax.Problem problem = session.checkSyntax(code);
        if (problem != null) {
            Map<String, Object> c = syntaxError(problem);
            c.put("script", scriptName);
            c.put("message", "Groovy syntax error in '" + scriptName + "'.");
            conflicts.add(c);
        }
    }

    private static String checkVerifiableAndCopyable(
            FullInventory inv, FullConfig current, boolean needsConfigWrite,
            boolean initChanged, Set<String> updatedFields) {
        Configuration cfg = current.config();
        if (!current.extraVerifiable() || !current.initMeta().extraVerifiable() || !cfg.initialiser().verifiable()) {
            return "Behaviour state contains properties or script metadata that cannot be verified safely.";
        }
        for (FieldDetail fd : current.fields()) {
            if (!fd.meta().extraVerifiable() || !fd.field().script().verifiable()
                    || hasUnverifiableCondition(fd.field().when()) || hasUnverifiableCondition(fd.field().except())) {
                return "Field '" + fd.field().id() + "' contains conditions, parameters or metadata that cannot be verified safely.";
            }
        }
        if (needsConfigWrite) {
            if (!inv.configCopyable() || !current.configExactClass()) {
                return "BehaviourEditState has a setter without a compatible getter or an unsupported subclass and cannot be copied without data loss.";
            }
            if (initChanged && current.rawInit() != null) {
                if (!inv.validatorCopyable() || !current.initMeta().exactClass()
                        || !current.initMeta().scriptExactClass()
                        || (cfg.initialiser().kind() != ScriptKind.NONE && !inv.scriptCopyable())) {
                    return "Initialiser handler cannot be copied safely without data loss.";
                }
            }
            for (FieldDetail fd : current.fields()) {
                if (updatedFields.contains(fd.field().id())) {
                    if (!inv.fieldCopyable() || !fd.meta().exactClass()
                            || !fd.meta().scriptExactClass()
                            || (fd.field().script().kind() != ScriptKind.NONE && !inv.scriptCopyable())) {
                        return "Field handler '" + fd.field().id() + "' cannot be copied safely without data loss.";
                    }
                }
            }
        }
        return null;
    }

    private static boolean hasUnverifiableCondition(List<Condition> conditions) {
        for (Condition c : conditions) {
            if (!c.verifiable()) return true;
        }
        return false;
    }

    private static Set<String> finalFieldIds(FullConfig current, List<FieldScript> addedFieldScripts) {
        Set<String> ids = new TreeSet<>();
        if (current != null) {
            for (FieldDetail fd : current.fields()) ids.add(fd.field().id());
        }
        for (FieldScript added : addedFieldScripts) ids.add(added.fieldId());
        return ids;
    }

    private static List<OverlapSummary> findOverlaps(
            FullInventory inventory, String excludeId, List<Mapping> targetMappings, Set<String> targetFields) {
        List<OverlapSummary> out = new ArrayList<>();
        for (FullConfig fc : inventory.configs()) {
            Configuration other = fc.config();
            if (other.disabled() || other.id().equals(excludeId)) continue;
            if (!projectScopesIntersect(targetMappings, other.mappings())) continue;
            Set<String> otherFieldIds = new TreeSet<>();
            for (BehaviourSource.Field f : other.fields()) otherFieldIds.add(f.id());
            List<String> common = otherFieldIds.stream().filter(targetFields::contains).sorted().toList();
            List<String> mapKeys = other.mappings().stream()
                    .map(m -> m.kind().name() + ":" + m.scopeId() + ":" + m.typeId())
                    .sorted().toList();
            out.add(new OverlapSummary(other.id(), other.name(), common, mapKeys, List.copyOf(otherFieldIds)));
        }
        out.sort(Comparator.comparing(OverlapSummary::id));
        return out;
    }

    private static boolean projectScopesIntersect(List<Mapping> a, List<Mapping> b) {
        for (Mapping ma : a) {
            if (ma.kind() != MappingKind.PROJECT) continue;
            for (Mapping mb : b) {
                if (mb.kind() != MappingKind.PROJECT) continue;
                if (axisMatches(ma.scopeId(), mb.scopeId()) && axisMatches(ma.typeId(), mb.typeId())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean axisMatches(String x, String y) {
        return BehaviourSource.WILDCARD.equals(x) || BehaviourSource.WILDCARD.equals(y) || x.equals(y);
    }

    private static void addUninspectedCodeWarning(
            FullConfig current, boolean initChanged, Set<String> updatedFields, List<Map<String, Object>> warnings) {
        if (current == null) return;
        Configuration cfg = current.config();
        List<Map<String, Object>> uninspected = new ArrayList<>();
        if (!initChanged && cfg.initialiser().kind() != ScriptKind.NONE) {
            uninspected.add(uninspectedEntry("initialiser", cfg.initialiser()));
        }
        for (FieldDetail fd : current.fields()) {
            Script s = fd.field().script();
            if (!updatedFields.contains(fd.field().id()) && s.kind() != ScriptKind.NONE) {
                uninspected.add(uninspectedEntry(fd.field().id(), s));
            }
        }
        if (!uninspected.isEmpty()) {
            Map<String, Object> w = warning("UNINSPECTED_CODE",
                    "This Behaviour contains scripts that are not shown in this preview and will run while enabled. "
                            + "Read INLINE scripts with get_behaviours by id, and FILE scripts with get_script_source.");
            w.put("scripts", uninspected);
            warnings.add(w);
        }
    }

    private static Map<String, Object> uninspectedEntry(String scriptName, Script script) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("script", scriptName);
        m.put("kind", script.kind().name());
        if (script.kind() == ScriptKind.FILE && script.value() != null) {
            m.put("scriptPath", ScriptRedaction.redactValue(script.value()).text());
        }
        return m;
    }

    private List<Map<String, Object>> buildScopeView(List<Mapping> existing, List<ResolvedMapping> added) {
        List<Map<String, Object>> out = new ArrayList<>(existing.size() + added.size());
        for (Mapping m : existing) {
            out.add(existingScopeEntry(m));
        }
        for (ResolvedMapping rm : added) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("kind", MappingKind.PROJECT.name());
            e.put("projectId", rm.pair().projectId());
            e.put("projectKey", rm.projectKey());
            e.put("projectName", rm.projectName());
            e.put("issueTypeId", rm.pair().issueTypeId());
            e.put("issueTypeName", rm.issueTypeName());
            e.put("added", true);
            out.add(e);
        }
        return List.copyOf(out);
    }

    private Map<String, Object> existingScopeEntry(Mapping m) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("kind", m.kind().name());
        if (m.kind() == MappingKind.SERVICE_DESK) {
            e.put("serviceDeskId", m.scopeId());
            e.put("requestTypeId", m.typeId());
            e.put("added", false);
            return e;
        }
        e.put("projectId", m.scopeId());
        if (BehaviourSource.WILDCARD.equals(m.scopeId())) {
            e.put("projectKey", NullNode.instance);
            e.put("projectName", "All projects");
            e.put("allProjects", true);
        } else {
            Project project = lookupProject(m.scopeId());
            e.put("projectKey", project == null ? NullNode.instance : project.getKey());
            e.put("projectName", project == null ? NullNode.instance
                    : (project.getName() == null ? project.getKey() : project.getName()));
        }
        e.put("issueTypeId", m.typeId());
        if (BehaviourSource.WILDCARD.equals(m.typeId())) {
            e.put("issueTypeName", "All issue types");
            e.put("allIssueTypes", true);
        } else {
            IssueType it = constants.getIssueType(m.typeId());
            e.put("issueTypeName", it == null ? NullNode.instance
                    : (it.getName() == null ? it.getId() : it.getName()));
        }
        e.put("added", false);
        return e;
    }

    private Project lookupProject(String projectId) {
        try {
            return projects.getProjectObj(Long.parseLong(projectId));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    // ---- fingerprint (pre-redaction) ----

    private String computeFingerprint(
            FullInventory inventory,
            FullConfig current,
            String targetName,
            boolean targetDisabled,
            boolean initChanged,
            String nextInitCode,
            Map<String, String> updatedFieldScripts,
            List<FieldScript> addedFieldScripts,
            List<ResolvedMapping> addedMappings,
            List<Map<String, Object>> scopeView,
            List<String> nameCollisionIds,
            List<OverlapSummary> overlaps,
            List<String> changes,
            List<Map<String, Object>> warnings) {
        Map<String, Object> fp = new LinkedHashMap<>();
        fp.put("scriptRunnerVersion", inventory.version());
        fp.put("verifiedFormat", inventory.verifiedFormat());
        fp.put("mode", current == null ? "CREATE" : "UPDATE");
        fp.put("current", current == null ? null : fullConfigFingerprint(current));
        fp.put("targetName", targetName);
        fp.put("targetDisabled", targetDisabled);
        fp.put("initChanged", initChanged);
        fp.put("nextInitCode", nextInitCode);
        fp.put("updatedFieldScripts", new TreeMap<>(updatedFieldScripts));
        fp.put("addedFieldScripts", addedFieldScripts.stream()
                .map(fs -> Arrays.asList(fs.fieldId(), fs.script())).toList());
        fp.put("addedMappings", addedMappings.stream()
                .map(rm -> Arrays.asList(rm.pair().projectId(), rm.projectKey(), rm.projectName(),
                        rm.pair().issueTypeId(), rm.issueTypeName())).toList());
        fp.put("scope", scopeView);
        fp.put("nameCollisions", nameCollisionIds);
        fp.put("overlaps", overlaps.stream()
                .map(ov -> Arrays.asList(ov.id(), ov.name(), ov.commonFields(), ov.mappingKeys(), ov.fieldIds()))
                .toList());
        fp.put("changes", changes);
        fp.put("warnings", warnings);
        return codec.fingerprint(fp);
    }

    private static Map<String, Object> fullConfigFingerprint(FullConfig fc) {
        Configuration c = fc.config();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.id());
        m.put("name", c.name());
        m.put("description", c.description());
        m.put("guideWorkflow", c.guideWorkflow());
        m.put("disabled", c.disabled());
        m.put("extraDigest", fc.extraDigest());
        m.put("mappings", c.mappings().stream()
                .map(mp -> mp.kind().name() + ":" + mp.scopeId() + ":" + mp.typeId())
                .sorted().toList());
        m.put("initMeta", handlerMetaFingerprint(fc.initMeta()));
        m.put("initialiser", BehaviourConfigurationPlanner.fingerprintScript(c.initialiser()));
        m.put("fields", fc.fields().stream().map(fd -> {
            BehaviourSource.Field f = fd.field();
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("id", f.id());
            fm.put("name", fd.name());
            fm.put("hidden", f.hidden());
            fm.put("required", f.required());
            fm.put("readOnly", f.readOnly());
            fm.put("when", f.when().stream().map(BehaviourConfigurationPlanner::fingerprintCond).toList());
            fm.put("except", f.except().stream().map(BehaviourConfigurationPlanner::fingerprintCond).toList());
            fm.put("meta", handlerMetaFingerprint(fd.meta()));
            fm.put("script", BehaviourConfigurationPlanner.fingerprintScript(f.script()));
            return fm;
        }).toList());
        return m;
    }

    private static List<Object> handlerMetaFingerprint(HandlerMeta meta) {
        return Arrays.asList(meta.present(), meta.uuid(), meta.validator(), meta.validatorMethod(),
                meta.exactClass(), meta.scriptExactClass(), meta.extraDigest(), meta.extraVerifiable());
    }

    // ---- preview response ----

    private Map<String, Object> previewResponse(Plan plan, String planId, Long expiresAt) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("dryRun", true);
        response.put("scriptRunnerVersion", plan.session().version());
        response.put("verifiedFormat", plan.session().verifiedFormat());
        response.put("status", plan.status().name());
        if (planId != null) {
            response.put("planId", planId);
            response.put("planExpiresAt", expiresAt);
        }
        if (plan.status() == Status.NOT_FOUND) {
            response.put("before", NullNode.instance);
            response.put("after", NullNode.instance);
        } else {
            ObjectNode before = plan.current() == null ? null : renderBefore(plan);
            ObjectNode after = renderAfter(plan);
            response.put("before", before == null ? NullNode.instance : before);
            response.put("after", after);
        }
        response.put("changes", plan.changes());
        response.put("scope", plan.scopeView());
        response.put("conflicts", plan.conflicts());
        response.put("warnings", plan.warnings());
        return response;
    }

    private ObjectNode renderBefore(Plan plan) {
        Configuration cur = plan.current().config();
        ObjectNode node = JSON.objectNode();
        node.put("id", cur.id());
        node.put("name", cur.name());
        node.put("enabled", !cur.disabled());
        node.set("mappings", renderMappings(cur.mappings()));
        node.set("initialiser", renderScript(cur.initialiser(), plan.initChanged(), !plan.beforeTooLarge()));
        ArrayNode fieldsArr = node.putArray("fields");
        for (BehaviourSource.Field f : cur.fields()) {
            boolean changed = plan.updatedFieldScripts().containsKey(f.id());
            fieldsArr.add(renderField(f.id(), f.hidden(), f.required(), f.readOnly(),
                    f.when().size(), f.except().size(),
                    renderScript(f.script(), changed, !plan.beforeTooLarge())));
        }
        return node;
    }

    private ObjectNode renderAfter(Plan plan) {
        ObjectNode node = JSON.objectNode();
        if (plan.current() != null) {
            node.put("id", plan.current().config().id());
        }
        node.put("name", plan.targetName());
        node.put("enabled", !plan.targetDisabled());
        node.set("mappings", renderMappings(plan.finalMappings()));
        Script afterInit = plan.initChanged()
                ? new Script(ScriptKind.INLINE, plan.nextInitCode())
                : (plan.current() == null ? new Script(ScriptKind.NONE, null) : plan.current().config().initialiser());
        node.set("initialiser", renderScript(afterInit, plan.initChanged(), true));
        ArrayNode fieldsArr = node.putArray("fields");
        if (plan.current() != null) {
            for (BehaviourSource.Field f : plan.current().config().fields()) {
                String replacement = plan.updatedFieldScripts().get(f.id());
                boolean changed = replacement != null;
                Script s = changed ? new Script(ScriptKind.INLINE, replacement) : f.script();
                fieldsArr.add(renderField(f.id(), f.hidden(), f.required(), f.readOnly(),
                        f.when().size(), f.except().size(), renderScript(s, changed, true)));
            }
        }
        for (FieldScript added : plan.addedFieldScripts()) {
            Script s = new Script(ScriptKind.INLINE, added.script());
            fieldsArr.add(renderField(added.fieldId(), false, false, false, 0, 0,
                    renderScript(s, true, true)));
        }
        return node;
    }

    private static ArrayNode renderMappings(List<Mapping> mappings) {
        ArrayNode arr = JSON.arrayNode();
        for (Mapping m : mappings) {
            ObjectNode n = arr.addObject().put("kind", m.kind().name());
            if (m.kind() == MappingKind.PROJECT) {
                n.put("projectId", m.scopeId()).put("issueTypeId", m.typeId());
            } else {
                n.put("serviceDeskId", m.scopeId()).put("requestTypeId", m.typeId());
            }
        }
        return arr;
    }

    private static ObjectNode renderField(String id, boolean hidden, boolean required, boolean readOnly,
                                          int whenCount, int exceptCount, ObjectNode script) {
        ObjectNode n = JSON.objectNode();
        n.put("id", id);
        n.put("hidden", hidden);
        n.put("required", required);
        n.put("readOnly", readOnly);
        n.put("whenCount", whenCount);
        n.put("exceptCount", exceptCount);
        n.set("script", script);
        return n;
    }

    private static ObjectNode renderScript(Script script, boolean changed, boolean allowText) {
        ObjectNode n = JSON.objectNode();
        n.put("kind", script.kind().name());
        n.put("unsupported", script.unsupported());
        if (script.value() != null) n.put("chars", script.value().length());
        else n.putNull("chars");
        n.put("changed", changed);
        if (script.kind() == ScriptKind.INLINE && changed && allowText && script.value() != null) {
            var safe = ScriptRedaction.redactValue(script.value());
            n.put("text", safe.text());
            n.put("redacted", safe.redacted());
        } else if (script.kind() == ScriptKind.FILE && script.value() != null) {
            var safe = ScriptRedaction.redactValue(script.value());
            n.put("scriptPath", safe.text());
            n.put("redacted", safe.redacted());
        }
        return n;
    }

    // ---- apply ----

    private Map<String, Object> apply(ApplicationUser actor, String planId) {
        return journal.execute(OPERATION, actor.getKey(), () ->
                locks.run(LOCK_NAME, "ScriptRunner Behaviours", () ->
                        executor.apply(OPERATION, actor.getKey(), planId, ObjectNode.class,
                                BehaviourScriptConfigurer::staleResponse,
                                this::replan,
                                plan -> plan != null && plan.writable(),
                                Plan::fingerprint,
                                this::write)));
    }

    private Plan replan(ObjectNode saved) {
        try {
            return plan(parse(saved), source.openScriptWrite());
        } catch (ServiceException unavailable) {
            return null;
        }
    }

    private record ReadBack(boolean readable, FullConfig found) { }

    private Map<String, Object> write(Plan plan) {
        ScriptWriteSession session = plan.session();
        boolean create = plan.current() == null;
        boolean needsConfig = plan.needsConfigWrite();

        String behaviourId;
        ScriptWriteSession.PendingConfig pending = null;
        ExpectedConfig expected;

        if (needsConfig) {
            try {
                pending = create
                        ? session.prepareCreate(plan.targetName(), plan.targetDisabled(),
                        plan.initChanged() ? plan.nextInitCode() : null, plan.addedFieldScripts())
                        : session.prepareUpdate(plan.current(), plan.targetDisabled(),
                        plan.initChanged(), plan.nextInitCode(),
                        plan.updatedFieldScripts(), plan.addedFieldScripts());
            } catch (ServiceException failedPrepare) {
                return applyResponse("FAILED", create ? null : plan.current().config().id(),
                        plan.targetName(), null, plan.changes(), List.of(),
                        "WRITE_REJECTED", "ScriptRunner state could not be prepared safely; nothing was written.");
            }
            behaviourId = pending.behaviourId();
            expected = expectedConfig(plan, behaviourId, pending.prepared());
            if (!matchesExpectedConfig(pending.prepared(), expected, false)) {
                return applyResponse("FAILED", create ? null : behaviourId,
                        plan.targetName(), null, plan.changes(), List.of(),
                        "WRITE_REJECTED", "Prepared Behaviour state differs from the confirmed target; nothing was written.");
            }
        } else {
            behaviourId = plan.current().config().id();
            expected = expectedConfig(plan, behaviourId, plan.current());
        }

        Set<Mapping> previousMappings = plan.current() == null
                ? Set.of() : Set.copyOf(plan.current().config().mappings());

        // Step 1: setConfig (at most once, only when config changes)
        if (needsConfig) {
            boolean saved = pending.save();
            ReadBack afterConfig = readBack(session, behaviourId);
            if (!saved) {
                if (!afterConfig.readable()) {
                    return applyResponse("UNKNOWN", behaviourId, plan.targetName(), null, plan.changes(), List.of(),
                            "WRITE_UNKNOWN", "ScriptRunner threw during setConfig and read-back failed. "
                                    + "Read the Behaviour by behaviourId with get_behaviours before any further change.");
                }
                if (afterConfig.found() != null
                        && matchesExpectedConfig(afterConfig.found(), expected, true)
                        && Set.copyOf(afterConfig.found().config().mappings()).equals(previousMappings)) {
                    List<Map<String, Object>> missing = missingMappings(plan.addedMappings(), afterConfig.found().config().mappings());
                    return applyResponse("PARTIAL", behaviourId, afterConfig.found().config().name(),
                            !afterConfig.found().config().disabled(), plan.changes(), missing,
                            "WRITE_INCOMPLETE", "ScriptRunner threw during setConfig, but the confirmed configuration is "
                                    + "already readable and active on existing mappings. Read by behaviourId with "
                                    + "get_behaviours and add any missingMappings in a new preview.");
                }
                if (create && afterConfig.found() == null) {
                    return applyResponse("FAILED", null, plan.targetName(), null, plan.changes(), List.of(),
                            "WRITE_REJECTED", "ScriptRunner rejected creating the Behaviour; the new ID is not present.");
                }
                return applyResponse("UNKNOWN", behaviourId,
                        afterConfig.found() != null ? afterConfig.found().config().name() : plan.targetName(),
                        afterConfig.found() != null ? !afterConfig.found().config().disabled() : null,
                        plan.changes(), List.of(), "WRITE_UNKNOWN",
                        "ScriptRunner threw during setConfig and the outcome cannot be confirmed (cached state may be stale). "
                                + "Read the Behaviour by behaviourId with get_behaviours.");
            }
            if (!afterConfig.readable() || afterConfig.found() == null
                    || !matchesExpectedConfig(afterConfig.found(), expected, true)
                    || !Set.copyOf(afterConfig.found().config().mappings()).equals(previousMappings)) {
                return applyResponse("UNKNOWN", behaviourId,
                        afterConfig.found() != null ? afterConfig.found().config().name() : plan.targetName(),
                        afterConfig.found() != null ? !afterConfig.found().config().disabled() : null,
                        plan.changes(), List.of(), "WRITE_UNKNOWN",
                        "Post-write verification after setConfig did not confirm the expected state. "
                                + "Read the Behaviour by behaviourId with get_behaviours.");
            }
            if (plan.addedMappings().isEmpty()) {
                return applyResponse(create ? "CREATED" : "UPDATED", behaviourId,
                        afterConfig.found().config().name(), !afterConfig.found().config().disabled(),
                        plan.changes(), List.of(), null, null);
            }
        }

        // Step 2: addMapping, one call per project, stopping at first failure
        Map<Long, List<ResolvedMapping>> byProject = new TreeMap<>();
        for (ResolvedMapping rm : plan.addedMappings()) {
            byProject.computeIfAbsent(rm.pair().projectLong(), ignored -> new ArrayList<>()).add(rm);
        }
        boolean mappingFailed = false;
        Set<Mapping> succeededAdded = new LinkedHashSet<>();
        for (Map.Entry<Long, List<ResolvedMapping>> entry : byProject.entrySet()) {
            List<Long> typeIds = entry.getValue().stream().map(rm -> rm.pair().issueTypeLong()).toList();
            if (!session.addProjectMappings(behaviourId, entry.getKey(), typeIds)) {
                mappingFailed = true;
                break;
            }
            for (ResolvedMapping rm : entry.getValue()) {
                succeededAdded.add(rm.pair().toMapping());
            }
        }

        ReadBack afterMappings = readBack(session, behaviourId);
        if (!afterMappings.readable() || afterMappings.found() == null
                || !matchesExpectedConfig(afterMappings.found(), expected, true)) {
            return applyResponse("UNKNOWN", behaviourId,
                    afterMappings.found() != null ? afterMappings.found().config().name() : plan.targetName(),
                    afterMappings.found() != null ? !afterMappings.found().config().disabled() : null,
                    plan.changes(), List.of(), "WRITE_UNKNOWN",
                    "Post-write verification of configuration and mappings could not confirm the expected state. "
                            + "Read the Behaviour by behaviourId with get_behaviours.");
        }

        List<Mapping> actualMappings = afterMappings.found().config().mappings();
        Set<Mapping> actualSet = Set.copyOf(actualMappings);
        List<Map<String, Object>> missing = missingMappings(plan.addedMappings(), actualMappings);

        if (!mappingFailed) {
            if (actualSet.equals(Set.copyOf(plan.finalMappings()))) {
                return applyResponse(create ? "CREATED" : "UPDATED", behaviourId,
                        afterMappings.found().config().name(), !afterMappings.found().config().disabled(),
                        plan.changes(), List.of(), null, null);
            }
            return applyResponse("UNKNOWN", behaviourId, afterMappings.found().config().name(),
                    !afterMappings.found().config().disabled(), plan.changes(), missing,
                    "WRITE_UNKNOWN", "Mapping read-back did not match the expected mapping set. "
                            + "Read the Behaviour by behaviourId with get_behaviours.");
        }

        // addMapping threw: confirm PARTIAL only when the exact mapping set equals previous + succeeded prior projects.
        Set<Mapping> expectedPartial = new LinkedHashSet<>(previousMappings);
        expectedPartial.addAll(succeededAdded);
        if (actualSet.equals(expectedPartial) && !missing.isEmpty()) {
            return applyResponse("PARTIAL", behaviourId, afterMappings.found().config().name(),
                    !afterMappings.found().config().disabled(), plan.changes(), missing,
                    "WRITE_INCOMPLETE", "Configuration is confirmed, but addMapping failed and some pairs are missing. "
                            + "Read by behaviourId with get_behaviours and add missingMappings in a new preview.");
        }

        return applyResponse("UNKNOWN", behaviourId, afterMappings.found().config().name(),
                !afterMappings.found().config().disabled(), plan.changes(), missing,
                "WRITE_UNKNOWN", "ScriptRunner threw during addMapping and the resulting mapping state cannot be "
                        + "confirmed (a mapping may exist only in memory or mappings changed concurrently). "
                        + "Read the Behaviour by behaviourId with get_behaviours.");
    }

    private ReadBack readBack(ScriptWriteSession session, String behaviourId) {
        try {
            return new ReadBack(true, session.readById(behaviourId));
        } catch (ServiceException unreadable) {
            return new ReadBack(false, null);
        }
    }

    private record ExpectedField(String id, String name, String uuid, boolean hidden, boolean required, boolean readOnly,
                                 List<Condition> when, List<Condition> except, Script script,
                                 String validator, String validatorMethod, String extraDigest) { }

    private record ExpectedConfig(String id, String name, String description, String guideWorkflow, boolean disabled,
                                  String extraDigest, boolean initPresent, String initUuid, String initValidator,
                                  String initValidatorMethod, String initExtraDigest, Script initScript,
                                  List<ExpectedField> fields) { }

    private static ExpectedConfig expectedConfig(Plan plan, String behaviourId, FullConfig referenceForNewIds) {
        if (plan.current() == null) {
            Script initScript = plan.initChanged()
                    ? new Script(ScriptKind.INLINE, plan.nextInitCode())
                    : new Script(ScriptKind.NONE, null);
            List<ExpectedField> expFields = new ArrayList<>(plan.addedFieldScripts().size());
            for (int i = 0; i < plan.addedFieldScripts().size(); i++) {
                FieldScript fs = plan.addedFieldScripts().get(i);
                String newUuid = i < referenceForNewIds.fields().size()
                        ? referenceForNewIds.fields().get(i).meta().uuid() : null;
                expFields.add(new ExpectedField(fs.fieldId(), null, newUuid, false, false, false,
                        List.of(), List.of(), new Script(ScriptKind.INLINE, fs.script()),
                        "server", null, "|"));
            }
            return new ExpectedConfig(behaviourId, plan.targetName(),
                    referenceForNewIds.config().description(), referenceForNewIds.config().guideWorkflow(),
                    plan.targetDisabled(), referenceForNewIds.extraDigest(),
                    plan.initChanged(), plan.initChanged() ? referenceForNewIds.initMeta().uuid() : null,
                    plan.initChanged() ? "server" : null, null,
                    plan.initChanged() ? "|" : "", initScript, expFields);
        }

        FullConfig cur = plan.current();
        Configuration cfg = cur.config();
        boolean initPresent = cur.initMeta().present() || plan.initChanged();
        String initUuid = cur.initMeta().present() ? cur.initMeta().uuid()
                : (plan.initChanged() ? referenceForNewIds.initMeta().uuid() : null);
        Script curInit = cfg.initialiser();
        boolean initHasScriptConfig = cur.initMeta().present() && curInit.kind() != ScriptKind.NONE;
        String initValidator = !plan.initChanged() ? cur.initMeta().validator()
                : (initHasScriptConfig ? cur.initMeta().validator()
                : (cur.initMeta().present() && cur.initMeta().validator() != null && !cur.initMeta().validator().isBlank()
                ? cur.initMeta().validator() : "server"));
        String initMethod = cur.initMeta().present() ? cur.initMeta().validatorMethod() : null;
        String initExtra = cur.initMeta().present() ? cur.initMeta().extraDigest()
                : (plan.initChanged() ? "|" : "");
        Script expInitScript = plan.initChanged()
                ? new Script(ScriptKind.INLINE, plan.nextInitCode(), curInit.hasParameters(), curInit.parametersDigest(), null, true)
                : curInit;

        List<ExpectedField> expFields = new ArrayList<>(cur.fields().size() + plan.addedFieldScripts().size());
        for (FieldDetail fd : cur.fields()) {
            BehaviourSource.Field f = fd.field();
            String replacement = plan.updatedFieldScripts().get(f.id());
            boolean changed = replacement != null;
            Script expScript = changed
                    ? new Script(ScriptKind.INLINE, replacement, f.script().hasParameters(), f.script().parametersDigest(), null, true)
                    : f.script();
            boolean fieldHasScriptConfig = f.script().kind() != ScriptKind.NONE;
            String expValidator = !changed ? fd.meta().validator()
                    : (fieldHasScriptConfig ? fd.meta().validator()
                    : (fd.meta().validator() != null && !fd.meta().validator().isBlank() ? fd.meta().validator() : "server"));
            expFields.add(new ExpectedField(f.id(), fd.name(), fd.meta().uuid(), f.hidden(), f.required(), f.readOnly(),
                    f.when(), f.except(), expScript, expValidator, fd.meta().validatorMethod(), fd.meta().extraDigest()));
        }
        int baseIdx = cur.fields().size();
        for (int i = 0; i < plan.addedFieldScripts().size(); i++) {
            FieldScript fs = plan.addedFieldScripts().get(i);
            String newUuid = (baseIdx + i) < referenceForNewIds.fields().size()
                    ? referenceForNewIds.fields().get(baseIdx + i).meta().uuid() : null;
            expFields.add(new ExpectedField(fs.fieldId(), null, newUuid, false, false, false,
                    List.of(), List.of(), new Script(ScriptKind.INLINE, fs.script()),
                    "server", null, "|"));
        }
        return new ExpectedConfig(behaviourId, cfg.name(), cfg.description(), cfg.guideWorkflow(),
                plan.targetDisabled(), cur.extraDigest(), initPresent, initUuid, initValidator, initMethod,
                initExtra, expInitScript, expFields);
    }

    private static boolean matchesExpectedConfig(FullConfig actual, ExpectedConfig expected, boolean postWrite) {
        Configuration c = actual.config();
        if (!Objects.equals(c.id(), expected.id())
                || !Objects.equals(c.name(), expected.name())
                || !eqText(c.description(), expected.description(), postWrite)
                || !eqText(c.guideWorkflow(), expected.guideWorkflow(), postWrite)
                || c.disabled() != expected.disabled()
                || !Objects.equals(actual.extraDigest(), expected.extraDigest())) {
            return false;
        }
        HandlerMeta im = actual.initMeta();
        if (im.present() != expected.initPresent()
                || !Objects.equals(im.uuid(), expected.initUuid())
                || !eqText(im.validator(), expected.initValidator(), postWrite)
                || !eqText(im.validatorMethod(), expected.initValidatorMethod(), postWrite)
                || !Objects.equals(im.extraDigest(), expected.initExtraDigest())
                || !c.initialiser().equals(expected.initScript())) {
            return false;
        }
        if (actual.fields().size() != expected.fields().size()) return false;
        for (int i = 0; i < actual.fields().size(); i++) {
            FieldDetail af = actual.fields().get(i);
            ExpectedField ef = expected.fields().get(i);
            BehaviourSource.Field f = af.field();
            if (!Objects.equals(f.id(), ef.id())
                    || !eqText(af.name(), ef.name(), postWrite)
                    || !Objects.equals(af.meta().uuid(), ef.uuid())
                    || f.hidden() != ef.hidden()
                    || f.required() != ef.required()
                    || f.readOnly() != ef.readOnly()
                    || !Objects.equals(f.when(), ef.when())
                    || !Objects.equals(f.except(), ef.except())
                    || !Objects.equals(f.script(), ef.script())
                    || !eqText(af.meta().validator(), ef.validator(), postWrite)
                    || !eqText(af.meta().validatorMethod(), ef.validatorMethod(), postWrite)
                    || !Objects.equals(af.meta().extraDigest(), ef.extraDigest())) {
                return false;
            }
        }
        return true;
    }

    /** On post-write read-back SR's XML store may return "" where null was written; never used in fingerprints. */
    private static boolean eqText(String a, String b, boolean treatNullAsEmpty) {
        if (!treatNullAsEmpty) return Objects.equals(a, b);
        return Objects.equals(a == null ? "" : a, b == null ? "" : b);
    }

    private static List<Map<String, Object>> missingMappings(List<ResolvedMapping> added, List<Mapping> actual) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ResolvedMapping rm : added) {
            if (!isMappingCovered(actual, rm.pair())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("project", rm.projectKey());
                m.put("issueType", rm.pair().issueTypeId());
                out.add(m);
            }
        }
        return out;
    }

    private static Map<String, Object> applyResponse(
            String status, String behaviourId, String name, Boolean enabled,
            List<String> changes, List<Map<String, Object>> missingMappings,
            String errorCode, String message) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", status);
        response.put("dryRun", false);
        if (behaviourId != null) response.put("behaviourId", behaviourId);
        if (name != null) response.put("name", name);
        if (enabled != null) response.put("enabled", enabled);
        response.put("changes", changes);
        if (missingMappings != null && !missingMappings.isEmpty()) {
            response.put("missingMappings", missingMappings);
        }
        if (errorCode != null) {
            response.put("errorCode", errorCode);
            response.put("message", message);
        }
        return response;
    }

    private static Map<String, Object> staleResponse() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "FAILED");
        response.put("dryRun", false);
        response.put("errorCode", "PREVIEW_STALE");
        response.put("message", "The preview is missing, expired or consumed, belongs to another administrator, or the "
                + "Behaviour, its mappings or overlapping Behaviours changed. Build a fresh preview and obtain new confirmation.");
        return response;
    }
}
