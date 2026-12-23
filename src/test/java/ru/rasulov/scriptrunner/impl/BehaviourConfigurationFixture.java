package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.CustomFieldManager;
import com.atlassian.jira.issue.context.IssueContext;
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
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.util.BuildUtilsInfo;
import com.atlassian.jira.util.thread.JiraThreadLocalUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.applies.ApplyJournal;
import ru.rasulov.common.impl.drafts.DraftArchive;
import ru.rasulov.common.impl.tools.ChangeTools;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.OperationRunner;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;
import ru.rasulov.common.impl.undo.UndoTestFixture;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Full local MCP + OperationRunner + ChangeJournal (AO/HSQL) + SR 9.46.0 object-store rig for GH-47 Part 2.
 */
final class BehaviourConfigurationFixture implements AutoCloseable {
    static final String CONFIG_TOOL = "configure_behaviour";
    static final String SCRIPT_TOOL = "configure_behaviour_script";
    static final String READ_TOOL = "get_behaviours";

    static final String TEXT_TYPE_KEY = "com.atlassian.jira.plugin.system.customfieldtypes:textfield";
    static final String SELECT_TYPE_KEY = "com.atlassian.jira.plugin.system.customfieldtypes:select";
    static final String MULTI_SELECT_TYPE_KEY = "com.atlassian.jira.plugin.system.customfieldtypes:multiselect";

    static final String CF_CONTRACT_TYPE = "customfield_10100"; // single-select: 2001=NDA, 2002=MSA, 2003=Other
    static final String CF_NDA_TERM = "customfield_10101";      // text
    static final String CF_AMOUNT = "customfield_10102";        // text
    static final String CF_TRIGGER_2 = "customfield_10103";     // text
    static final String CF_APPROVAL_NOTE = "customfield_10104"; // single-select: 3001=Standard, 3002=Expedited
    static final String CF_NDA_ONLY = "customfield_10888";      // text, applicable only to NDA:1
    static final String CF_MULTI = "customfield_10999";         // multi-select (unsupported for condition/default)

    static final String STATUS_DRAFT = "100";
    static final String STATUS_APPROVED = "200";
    static final String ROLE_LEGAL = "10001";
    static final String ROLE_FINANCE = "10002";

    final BehaviourFixture sr;
    final BehaviourUndoHandler undoHandler;
    final UndoTestFixture undo;
    final ProjectManager projects = mock(ProjectManager.class);
    final ConstantsManager constants = mock(ConstantsManager.class);
    final IssueTypeSchemeManager issueTypeSchemes = mock(IssueTypeSchemeManager.class);
    final FieldManager fields = mock(FieldManager.class);
    final CustomFieldManager customFields = mock(CustomFieldManager.class);
    final FieldLayoutManager fieldLayouts = mock(FieldLayoutManager.class);
    final OptionsManager options = mock(OptionsManager.class);
    final ProjectRoleManager roles = mock(ProjectRoleManager.class);
    final ActionPlanCodec codec = new ActionPlanCodec();
    final PreviewPlanExecutor executor;
    final ToolCatalog catalog;
    final ToolRegistry[] registry = new ToolRegistry[1];
    final ApplyJournal applies = mock(ApplyJournal.class);
    final OperationRunner runner;
    final McpServer server;
    final Semaphore finished = new Semaphore(0);
    int submitted;

    private final Map<String, Project> projectsByKey = new LinkedHashMap<>();
    private final Map<Long, Project> projectsById = new LinkedHashMap<>();
    private final Map<Long, List<IssueType>> projectIssueTypes = new LinkedHashMap<>();
    private final Map<String, IssueType> issueTypesById = new LinkedHashMap<>();
    private final Map<String, Options> optionsByField = new LinkedHashMap<>();
    private final Map<String, FieldLayoutFlag> layoutFlags = new ConcurrentHashMap<>();
    private boolean denyAdmin;

    static final class FieldLayoutFlag {
        final String layoutName;
        final Long layoutId;
        final boolean hidden;
        final boolean required;

        FieldLayoutFlag(String layoutName, Long layoutId, boolean hidden, boolean required) {
            this.layoutName = layoutName;
            this.layoutId = layoutId;
            this.hidden = hidden;
            this.required = required;
        }
    }

    BehaviourConfigurationFixture() throws Exception {
        this.sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        this.undoHandler = new BehaviourUndoHandler(sr.plugins);
        this.undo = UndoTestFixture.create("admin", undoHandler);
        when(undo.guard.requireAdministrator()).thenAnswer(invocation -> {
            if (denyAdmin) throw new AccessException("Administrator permissions required.", false);
            return undo.currentActor.get();
        });
        this.executor = new PreviewPlanExecutor(undo.plans, codec);

        setupJiraDomain();

        BuildUtilsInfo build = mock(BuildUtilsInfo.class);
        when(build.getVersion()).thenReturn("10.3.24");
        JiraThreadLocalUtil locals = mock(JiraThreadLocalUtil.class);
        doAnswer(call -> {
            finished.release();
            return null;
        }).when(locals).postCall(any(org.slf4j.Logger.class));

        this.catalog = new ToolCatalog(sr.plugins);
        this.runner = new OperationRunner(undo.journal, undo.guard, () -> registry[0], catalog,
                mock(JiraAuthenticationContext.class), locals, undo.plans, applies);
        BehaviourConfigurationTools configTools = new BehaviourConfigurationTools(
                undo.guard, sr.plugins, projects, constants, issueTypeSchemes,
                fields, customFields, fieldLayouts, options, roles,
                undo.locks, executor, codec, undo.journal);
        BehaviourScriptTools scriptTools = new BehaviourScriptTools(
                undo.guard, sr.plugins, projects, constants, issueTypeSchemes,
                fields, customFields, undo.locks, executor, codec, undo.journal);
        this.registry[0] = new ToolRegistry(List.of(
                new BehaviourTools(undo.guard, sr.plugins, projects, sr.issueTypes),
                configTools,
                scriptTools,
                new KnowledgeTools(sr.plugins, build, mock(DraftArchive.class)),
                new ChangeTools(undo.journal, undo.guard, runner, undo.plans, applies)));
        this.server = new McpServer(undo.guard, catalog, registry[0]);
    }

    private void setupJiraDomain() {
        IssueType contract = issueType("1", "Contract");
        IssueType task = issueType("2", "Task");
        IssueType bug = issueType("3", "Bug");

        addProject(10L, "NDA", "NDA Contracts", List.of(contract, task));
        addProject(20L, "OPS", "Operations", List.of(task, bug));
        addProject(30L, "OTHER", "Other Project", List.of(contract, task));

        when(projects.getProjectObjByKeyIgnoreCase(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return key == null ? null : projectsByKey.get(key.toUpperCase());
        });
        when(projects.getProjectObj(anyLong())).thenAnswer(inv -> projectsById.get(inv.getArgument(0)));
        when(issueTypeSchemes.getIssueTypesForProject(any(Project.class))).thenAnswer(inv -> {
            Project p = inv.getArgument(0);
            return p == null ? List.of() : projectIssueTypes.getOrDefault(p.getId(), List.of());
        });

        Status draft = status(STATUS_DRAFT, "Draft");
        Status approved = status(STATUS_APPROVED, "Approved");
        when(constants.getStatus(STATUS_DRAFT)).thenReturn(draft);
        when(constants.getStatus(STATUS_APPROVED)).thenReturn(approved);
        when(constants.getIssueType(anyString())).thenAnswer(inv -> issueTypesById.get(inv.getArgument(0)));

        ProjectRole legal = role(10001L, "Legal");
        ProjectRole finance = role(10002L, "Finance");
        when(roles.getProjectRole(10001L)).thenReturn(legal);
        when(roles.getProjectRole(10002L)).thenReturn(finance);

        registerSystemTextField("summary", "Summary");
        registerSystemTextField("description", "Description");
        registerSystemTextField("environment", "Environment");
        registerNonTextSystemField("priority", "Priority");

        registerSelectCustomField(CF_CONTRACT_TYPE, "Contract Type", null,
                Map.of(2001L, "NDA", 2002L, "MSA", 2003L, "Other"));
        registerScalarField("customfield_10998", "Reach", "com.atlassian.jira.plugin.system.customfieldtypes:float", null);
        registerTextCustomField(CF_NDA_TERM, "NDA Term", null);
        registerTextCustomField(CF_AMOUNT, "Contract Amount", null);
        registerTextCustomField(CF_TRIGGER_2, "Secondary Trigger", null);
        registerSelectCustomField(CF_APPROVAL_NOTE, "Approval Note", null,
                Map.of(3001L, "Standard", 3002L, "Expedited"));
        when(options.getOptions(any(FieldConfig.class))).thenAnswer(inv -> {
            FieldConfig cfg = inv.getArgument(0);
            return cfg == null ? null : optionsByField.get(cfg.getName());
        });
        registerTextCustomField(CF_NDA_ONLY, "NDA Only Field", Set.of("10:1"));
        registerMultiSelectCustomField(CF_MULTI, "Unsupported Multi");

        when(fieldLayouts.getFieldLayout(any(Project.class), anyString())).thenAnswer(inv -> {
            Project project = inv.getArgument(0);
            String issueTypeId = inv.getArgument(1);
            return mockFieldLayout(project.getId(), issueTypeId);
        });
        when(fieldLayouts.getFieldLayout(anyLong(), anyString())).thenAnswer(inv -> {
            Long projectId = inv.getArgument(0);
            String issueTypeId = inv.getArgument(1);
            return mockFieldLayout(projectId, issueTypeId);
        });
    }

    private FieldLayout mockFieldLayout(Long projectId, String issueTypeId) {
        FieldLayout layout = mock(FieldLayout.class);
        String defaultName = "Field Config " + projectId + ":" + issueTypeId;
        when(layout.getId()).thenReturn(projectId * 100 + Long.parseLong(issueTypeId));
        when(layout.getName()).thenReturn(defaultName);
        when(layout.getFieldLayoutItem(anyString())).thenAnswer(inv -> {
            String fieldId = inv.getArgument(0);
            FieldLayoutFlag flag = layoutFlags.get(layoutKey(projectId, issueTypeId, fieldId));
            FieldLayoutItem item = mock(FieldLayoutItem.class);
            when(item.isHidden()).thenReturn(flag != null && flag.hidden);
            when(item.isRequired()).thenReturn(flag != null && flag.required);
            when(item.getFieldLayout()).thenReturn(layout);
            return item;
        });
        return layout;
    }

    void setFieldLayoutFlag(long projectId, String issueTypeId, String fieldId, boolean hidden, boolean required) {
        layoutFlags.put(layoutKey(projectId, issueTypeId, fieldId),
                new FieldLayoutFlag("Field Config " + projectId + ":" + issueTypeId,
                        projectId * 100 + Long.parseLong(issueTypeId), hidden, required));
    }

    void clearFieldLayoutFlag(long projectId, String issueTypeId, String fieldId) {
        layoutFlags.remove(layoutKey(projectId, issueTypeId, fieldId));
    }

    private static String layoutKey(long projectId, String issueTypeId, String fieldId) {
        return projectId + ":" + issueTypeId + ":" + fieldId;
    }

    void denyAdministrator() {
        this.denyAdmin = true;
    }

    void allowAdministrator() {
        this.denyAdmin = false;
    }

    void asActor(String key) {
        ApplicationUser user = mock(ApplicationUser.class);
        when(user.getKey()).thenReturn(key);
        when(user.getUsername()).thenReturn(key);
        when(user.getName()).thenReturn(key);
        when(user.getDisplayName()).thenReturn(key);
        when(user.isActive()).thenReturn(true);
        undo.currentActor.set(user);
    }

    void renameProject(long id, String newName) {
        when(projectsById.get(id).getName()).thenReturn(newName);
    }

    void renameIssueType(String id, String newName) {
        when(issueTypesById.get(id).getName()).thenReturn(newName);
    }

    private void addProject(long id, String key, String name, List<IssueType> types) {
        Project p = mock(Project.class);
        when(p.getId()).thenReturn(id);
        when(p.getKey()).thenReturn(key);
        when(p.getName()).thenReturn(name);
        projectsByKey.put(key.toUpperCase(), p);
        projectsById.put(id, p);
        projectIssueTypes.put(id, types);
    }

    private IssueType issueType(String id, String name) {
        IssueType it = mock(IssueType.class);
        when(it.getId()).thenReturn(id);
        when(it.getName()).thenReturn(name);
        issueTypesById.put(id, it);
        return it;
    }

    private Status status(String id, String name) {
        Status s = mock(Status.class);
        when(s.getId()).thenReturn(id);
        when(s.getName()).thenReturn(name);
        return s;
    }

    private ProjectRole role(long id, String name) {
        ProjectRole r = mock(ProjectRole.class);
        when(r.getId()).thenReturn(id);
        when(r.getName()).thenReturn(name);
        return r;
    }

    private void registerSystemTextField(String id, String name) {
        OrderableField f = mock(OrderableField.class);
        when(f.getId()).thenReturn(id);
        when(f.getName()).thenReturn(name);
        when(fields.getField(id)).thenReturn(f);
        when(fields.getOrderableField(id)).thenReturn(f);
        when(fields.isCustomField(id)).thenReturn(false);
        when(fields.isCustomField(f)).thenReturn(false);
    }

    private void registerNonTextSystemField(String id, String name) {
        OrderableField f = mock(OrderableField.class);
        when(f.getId()).thenReturn(id);
        when(f.getName()).thenReturn(name);
        when(fields.getField(id)).thenReturn(f);
        when(fields.getOrderableField(id)).thenReturn(f);
        when(fields.isCustomField(id)).thenReturn(false);
        when(fields.isCustomField(f)).thenReturn(false);
    }

    @SuppressWarnings("rawtypes")
    void registerTextCustomField(String id, String name, Set<String> allowedPairs) {
        registerScalarField(id, name, TEXT_TYPE_KEY, allowedPairs);
    }

    private void registerScalarField(String id, String name, String typeKey, Set<String> allowedPairs) {
        CustomField cf = mockCustomField(id, name, typeKey, allowedPairs);
        when(fields.getField(id)).thenReturn(cf);
        when(fields.getOrderableField(id)).thenReturn(cf);
        when(fields.isCustomField(id)).thenReturn(true);
        when(fields.isCustomField((Field) cf)).thenReturn(true);
        when(customFields.getCustomFieldObject(id)).thenReturn(cf);
    }

    @SuppressWarnings("rawtypes")
    private void registerSelectCustomField(String id, String name, Set<String> allowedPairs,
                                           Map<Long, String> optionValues) {
        CustomField cf = mockCustomField(id, name, SELECT_TYPE_KEY, allowedPairs);
        when(fields.getField(id)).thenReturn(cf);
        when(fields.getOrderableField(id)).thenReturn(cf);
        when(fields.isCustomField(id)).thenReturn(true);
        when(fields.isCustomField((Field) cf)).thenReturn(true);
        when(customFields.getCustomFieldObject(id)).thenReturn(cf);

        List<Option> optionList = new ArrayList<>();
        for (Map.Entry<Long, String> entry : optionValues.entrySet()) {
            Option opt = mock(Option.class);
            when(opt.getOptionId()).thenReturn(entry.getKey());
            when(opt.getValue()).thenReturn(entry.getValue());
            when(opt.getDisabled()).thenReturn(Boolean.FALSE);
            optionList.add(opt);
        }
        Options opts = mock(Options.class);
        when(opts.iterator()).thenAnswer(inv -> optionList.iterator());
        when(opts.spliterator()).thenAnswer(inv -> optionList.spliterator());
        when(opts.stream()).thenAnswer(inv -> optionList.stream());
        when(opts.size()).thenReturn(optionList.size());
        when(opts.isEmpty()).thenReturn(optionList.isEmpty());
        when(opts.getOptionById(anyLong())).thenAnswer(inv -> {
            Long oid = inv.getArgument(0);
            return optionList.stream().filter(o -> oid.equals(o.getOptionId())).findFirst().orElse(null);
        });
        optionsByField.put(id, opts);
    }

    private void registerMultiSelectCustomField(String id, String name) {
        CustomField cf = mockCustomField(id, name, MULTI_SELECT_TYPE_KEY, null);
        when(fields.getField(id)).thenReturn(cf);
        when(fields.getOrderableField(id)).thenReturn(cf);
        when(fields.isCustomField(id)).thenReturn(true);
        when(fields.isCustomField((Field) cf)).thenReturn(true);
        when(customFields.getCustomFieldObject(id)).thenReturn(cf);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private CustomField mockCustomField(String id, String name, String typeKey, Set<String> allowedPairs) {
        CustomField cf = mock(CustomField.class);
        CustomFieldType type = mock(CustomFieldType.class);
        when(type.getKey()).thenReturn(typeKey);
        when(cf.getId()).thenReturn(id);
        when(cf.getName()).thenReturn(name);
        when(cf.getCustomFieldType()).thenReturn(type);
        FieldConfig config = mock(FieldConfig.class);
        when(config.getName()).thenReturn(id);
        when(cf.getRelevantConfig(any(IssueContext.class))).thenAnswer(inv -> {
            IssueContext ctx = inv.getArgument(0);
            if (ctx == null || ctx.getProjectId() == null || ctx.getIssueTypeId() == null) return null;
            if (allowedPairs == null || allowedPairs.contains(ctx.getProjectId() + ":" + ctx.getIssueTypeId())) {
                return config;
            }
            return null;
        });
        return cf;
    }

    JsonNode rpc(String method, String params) throws Exception {
        return BehaviourFixture.JSON.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method
                + "\",\"params\":" + params + "}"));
    }

    JsonNode callRaw(String toolName, String argumentsJson) throws Exception {
        return rpc("tools/call", "{\"name\":\"" + toolName + "\",\"arguments\":" + argumentsJson + "}");
    }

    JsonNode preview(String argumentsJson) throws Exception {
        return BehaviourFixture.JSON.readTree(BehaviourFixture.successText(callRaw(CONFIG_TOOL, argumentsJson)));
    }

    JsonNode previewScript(String argumentsJson) throws Exception {
        return BehaviourFixture.JSON.readTree(BehaviourFixture.successText(callRaw(SCRIPT_TOOL, argumentsJson)));
    }

    JsonNode startScriptOperationRaw(String planId) throws Exception {
        ObjectNode args = BehaviourFixture.JSON.createObjectNode();
        args.put("dryRun", false);
        args.put("planId", planId);
        ObjectNode start = BehaviourFixture.JSON.createObjectNode();
        start.put("toolName", SCRIPT_TOOL);
        start.set("arguments", args);
        return callRaw("start_operation", BehaviourFixture.JSON.writeValueAsString(start));
    }

    JsonNode startScriptOperation(String planId) throws Exception {
        JsonNode response = startScriptOperationRaw(planId);
        JsonNode payload = BehaviourFixture.JSON.readTree(BehaviourFixture.successText(response));
        if (!payload.path("alreadyStarted").asBoolean() && payload.hasNonNull("operationId")) {
            submitted++;
        }
        return payload;
    }

    JsonNode applyScriptViaOperation(String planId) throws Exception {
        JsonNode started = startScriptOperation(planId);
        String state = started.path("state").asText();
        if ("COMPLETED".equals(state) || "FAILED".equals(state) || "CANCELLED".equals(state)) {
            return started;
        }
        if (started.has("errorCode") && !started.hasNonNull("operationId")) {
            return started;
        }
        String operationId = started.path("operationId").asText();
        assertFalse("Expected operationId from start_operation: " + started, operationId.isEmpty());
        return getOperation(operationId);
    }

    JsonNode readBehaviours(String argumentsJson) throws Exception {
        return BehaviourFixture.JSON.readTree(BehaviourFixture.successText(callRaw(READ_TOOL, argumentsJson)));
    }

    JsonNode startOperationRaw(String planId) throws Exception {
        ObjectNode args = BehaviourFixture.JSON.createObjectNode();
        args.put("dryRun", false);
        args.put("planId", planId);
        ObjectNode start = BehaviourFixture.JSON.createObjectNode();
        start.put("toolName", CONFIG_TOOL);
        start.set("arguments", args);
        return callRaw("start_operation", BehaviourFixture.JSON.writeValueAsString(start));
    }

    JsonNode startOperation(String planId) throws Exception {
        JsonNode response = startOperationRaw(planId);
        JsonNode payload = BehaviourFixture.JSON.readTree(BehaviourFixture.successText(response));
        if (!payload.path("alreadyStarted").asBoolean() && payload.hasNonNull("operationId")) {
            submitted++;
        }
        return payload;
    }

    JsonNode getOperation(String operationId) throws Exception {
        ObjectNode poll = BehaviourFixture.JSON.createObjectNode();
        poll.put("operationId", operationId);
        poll.put("waitSeconds", 20);
        return BehaviourFixture.JSON.readTree(BehaviourFixture.successText(
                callRaw("get_operation", BehaviourFixture.JSON.writeValueAsString(poll))));
    }

    JsonNode applyViaOperation(String planId) throws Exception {
        JsonNode started = startOperation(planId);
        String operationId = started.path("operationId").asText();
        assertFalse("Expected operationId from start_operation: " + started, operationId.isEmpty());
        return getOperation(operationId);
    }

    /** Canonical valid create preview request for NDA Contract Type -> NDA Term. */
    static String ndaCreateRequest(String name) {
        return "{"
                + "\"dryRun\":true,"
                + "\"create\":{\"name\":\"" + name + "\"},"
                + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                + "\"rules\":[{"
                + "  \"form\":\"CREATE\","
                + "  \"target\":\"" + CF_NDA_TERM + "\","
                + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                + "  \"then\":{\"visible\":true,\"required\":true,\"default\":\"12 months\"},"
                + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                + "}]"
                + "}";
    }

    void resetReadCounters() {
        sr.configReads = 0;
        sr.mappingReads = 0;
        sr.pointReads = 0;
    }

    @Override
    public void close() throws Exception {
        try {
            runner.destroy();
            assertTrue("OperationRunner background workers did not finish before closing AO/HSQL",
                    finished.tryAcquire(submitted, 20, TimeUnit.SECONDS));
        } finally {
            BehaviourFixture.corruptPreparedName = false;
            BehaviourFixture.setScoped(null);
            undo.close();
        }
    }
}
