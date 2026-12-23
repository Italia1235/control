package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.config.IssueTypeManager;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.util.BuildUtilsInfo;
import com.atlassian.plugin.Plugin;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.plugin.PluginInformation;
import com.atlassian.plugin.module.ContainerAccessor;
import com.atlassian.plugin.module.ContainerManagedPlugin;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mockito.stubbing.Answer;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.drafts.DraftArchive;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Object shape and component boundary of ScriptRunner 9.46.0, without an SR dependency. */
public final class BehaviourFixture {
    static final String PLUGIN_KEY = "com.onresolve.jira.groovy.groovyrunner";
    static final String TOOL = "get_behaviours";
    static final String PRIVATE_MARKER = "PRIVATE_SR_CONFIG";
    static final ObjectMapper JSON = new ObjectMapper();
    private static final String BEHAVIOURS = "com.onresolve.jira.behaviours.";
    private static final String TYPES = BEHAVIOURS + "types.";
    private static final String MODEL = "com.onresolve.scriptrunner.model.";
    private static final Map<String, Class<?>> SHAPE = Map.ofEntries(
            Map.entry("com.onresolve.scriptrunner.runner.ScriptRunnerImpl", ScriptRunnerImpl.class),
            Map.entry(BEHAVIOURS + "BehaviourManager", BehaviourManager.class),
            Map.entry(BEHAVIOURS + "BehaviourMappingsService", BehaviourMappingsService.class),
            Map.entry(BEHAVIOURS + "AddMappingRequest", AddMappingRequest.class),
            Map.entry(BEHAVIOURS + "BehaviourMappingType", BehaviourMappingType.class),
            Map.entry(TYPES + "BehaviourEditState", BehaviourEditState.class),
            Map.entry(TYPES + "BehaviourMappings", BehaviourMappings.class),
            Map.entry(TYPES + "ConfigurationAware", ConfigurationAware.class),
            Map.entry(TYPES + "TopLevelEntity", TopLevelEntity.class),
            Map.entry(TYPES + "Project", Project.class),
            Map.entry(TYPES + "IssueType", IssueType.class),
            Map.entry(TYPES + "ServiceDesk", ServiceDesk.class),
            Map.entry(TYPES + "RequestType", RequestType.class),
            Map.entry(TYPES + "FieldState", FieldState.class),
            Map.entry(TYPES + "ServerValidationField", ServerValidationField.class),
            Map.entry(TYPES + "Condition", Condition.class),
            Map.entry(TYPES + "RoleCondition", RoleCondition.class),
            Map.entry(MODEL + "ScriptConfiguration", ScriptConfiguration.class),
            Map.entry(MODEL + "AbstractScriptConfiguration", AbstractScriptConfiguration.class),
            Map.entry("org.codehaus.groovy.control.SourceUnit", org.codehaus.groovy.control.SourceUnit.class));
    private static final ThreadLocal<BehaviourFixture> CURRENT = new ThreadLocal<>();
    private static volatile BehaviourFixture SCOPED;

    final PluginAccessor plugins = mock(PluginAccessor.class);
    /** Like SR 9.46.0: BehaviourMappingsService is reachable only through the plugin's Spring container. */
    final Plugin plugin = mock(Plugin.class, withSettings().extraInterfaces(ContainerManagedPlugin.class));
    final ProjectManager projects = mock(ProjectManager.class);
    final IssueTypeManager issueTypes = mock(IssueTypeManager.class);
    final AdministratorGuard guard = mock(AdministratorGuard.class);
    final Map<String, BehaviourEditState> configurations = new LinkedHashMap<>();
    final BehaviourMappings mappings = new BehaviourMappings(new LinkedHashSet<>(), new LinkedHashSet<>());
    final McpServer server;
    String version = "9.46.0";
    boolean installed = true;
    boolean enabled = true;
    boolean missingMethod;
    boolean missingWriteMethod;
    /** The mapping service type inherits its write methods from a non-public type. */
    boolean inheritedMappingWriteMethods;
    boolean missingComponent;
    boolean failMappings;
    boolean disableAfterConfigWrite;
    boolean failNextMappingWriteOnce;
    boolean failAfterCreateConfigOnce;
    /** createConfig throws without writing anything of its own, but a foreign same-name Behaviour appears first. */
    boolean failCreateConfigAfterForeignSameName;
    /** Runs right before an injected addMapping failure is thrown (state was already mutated by the call). */
    Runnable beforeInjectedAddMappingFailure;
    int failAfterAddMappingCall;
    /** Nth call (1-based) of AddMappingRequest.setIssueTypeIds runs the hook, then throws. */
    int failIssueTypeIdsSetterOnCall;
    Runnable beforeInjectedSetterFailure;
    int failAfterDeleteMappingCall;
    boolean failAfterDeleteMappingsByBehaviourOnce;
    boolean failAfterDeleteConfigOnce;
    boolean failMappingsOnce;
    boolean failRecovery;
    int configReads;
    int mappingReads;
    int pointReads;
    int writeCount;
    int nextCreatedId = 1;
    int executions;
    int createConfigCalls;
    int setConfigCalls;
    int addMappingCalls;
    int deleteConfigCalls;
    int deleteMappingCalls;
    boolean failConfigReads;
    boolean failSetConfigBeforeSave;
    boolean failSetConfigAfterSave;
    int failAddMappingBeforeMutateCall;
    Runnable beforeSetConfig;
    Runnable afterSetConfig;
    boolean setterWithoutGetter;
    boolean xmlEmptyStringsOnCopy;
    static volatile boolean corruptPreparedName;

    BehaviourFixture() throws ClassNotFoundException {
        when(plugins.getPlugin(PLUGIN_KEY)).thenAnswer(invocation -> installed ? plugin : null);
        when(plugins.getEnabledPlugin(PLUGIN_KEY)).thenAnswer(invocation -> installed && enabled ? plugin : null);
        when(plugins.isPluginEnabled(PLUGIN_KEY)).thenAnswer(invocation -> installed && enabled);
        PluginInformation info = mock(PluginInformation.class);
        when(plugin.getPluginInformation()).thenReturn(info);
        when(info.getVersion()).thenAnswer(invocation -> version);
        ContainerAccessor container = mock(ContainerAccessor.class);
        when(((ContainerManagedPlugin) plugin).getContainerAccessor()).thenReturn(container);
        when(container.getBeansOfType(any())).thenAnswer(invocation -> {
            Class<?> type = invocation.getArgument(0);
            if (type == BehaviourMappingsService.class) return List.of(new BehaviourMappingsService(current()));
            if (type == ru.rasulov.scriptrunner.impl.inherited.InheritedMappingsService.class) {
                return List.of(new ru.rasulov.scriptrunner.impl.inherited.InheritedMappingsServiceImpl());
            }
            return List.of();
        });
        when(plugin.loadClass(anyString(), any())).thenAnswer((Answer<Class<?>>) invocation -> {
            String name = invocation.getArgument(0);
            if (missingMethod && (TYPES + "RequestType").equals(name)) {
                return RequestTypeWithoutConfiguration.class;
            }
            if (missingWriteMethod && (BEHAVIOURS + "BehaviourManager").equals(name)) {
                return BehaviourManagerWithoutWrite.class;
            }
            if (inheritedMappingWriteMethods && (BEHAVIOURS + "BehaviourMappingsService").equals(name)) {
                return ru.rasulov.scriptrunner.impl.inherited.InheritedMappingsService.class;
            }
            if (setterWithoutGetter && (BEHAVIOURS + "BehaviourManager").equals(name)) {
                return BehaviourManagerWithWriteOnly.class;
            }
            if (setterWithoutGetter && (TYPES + "BehaviourEditState").equals(name)) {
                return BehaviourEditStateWithWriteOnlyProperty.class;
            }
            Class<?> type = SHAPE.get(name);
            if (type == null) throw new ClassNotFoundException(name);
            return type;
        });
        when(projects.getProjectObjByKeyIgnoreCase(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            Long id = "NDA".equalsIgnoreCase(key) ? Long.valueOf(10) : "OPS".equalsIgnoreCase(key) ? Long.valueOf(20) : null;
            if (id == null) return null;
            com.atlassian.jira.project.Project project = mock(com.atlassian.jira.project.Project.class);
            when(project.getId()).thenReturn(id);
            return project;
        });
        BuildUtilsInfo build = mock(BuildUtilsInfo.class);
        when(build.getVersion()).thenReturn("10.3.24");
        server = new McpServer(guard, new ToolCatalog(plugins), new ToolRegistry(List.of(
                new BehaviourTools(guard, plugins, projects, issueTypes), new KnowledgeTools(plugins, build, mock(DraftArchive.class)))));
    }

    BehaviourFixture add(BehaviourEditState config) {
        configurations.put(config.getId(), config);
        return this;
    }

    BehaviourFixture project(long id, String config, IssueType... types) {
        mappings.getProjects().add(new Project(id, config, new LinkedHashSet<>(List.of(types))));
        return this;
    }

    BehaviourFixture portal(long id, String config, RequestType... types) {
        mappings.getServicedesks().add(new ServiceDesk(id, config, new LinkedHashSet<>(List.of(types))));
        return this;
    }

    JsonNode call(String arguments) throws Exception {
        return call(TOOL, arguments);
    }

    JsonNode call(String name, String arguments) throws Exception {
        return rpc("tools/call", "{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}");
    }

    JsonNode rpc(String method, String params) throws Exception {
        CURRENT.set(this);
        try {
            return JSON.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}"));
        } finally {
            CURRENT.remove();
        }
    }

    JsonNode page(String arguments) throws Exception {
        return JSON.readTree(successText(call(arguments)));
    }

    static String successText(JsonNode response) {
        assertEquals("Expected successful MCP tool result: " + response, JSON.getNodeFactory().booleanNode(false),
                response.at("/result/isError"));
        assertTrue("Expected JSON payload as MCP text: " + response, response.at("/result/content/0/text").isTextual());
        return response.at("/result/content/0/text").textValue();
    }

    static String errorText(JsonNode response) {
        assertEquals("Expected safe MCP tool error, not success or a protocol error: " + response,
                JSON.getNodeFactory().booleanNode(true), response.at("/result/isError"));
        String text = response.at("/result/content/0/text").asText();
        assertFalse("No reason: " + response, text.isBlank());
        assertFalse(text, text.contains(PRIVATE_MARKER));
        assertFalse("Partial result: " + text, text.contains("\"behaviours\""));
        return text;
    }

    static List<String> orderedIds(JsonNode nodes) {
        assertTrue("Expected array: " + nodes, nodes.isArray());
        List<String> ids = new ArrayList<>();
        nodes.forEach(node -> {
            assertTrue("Expected string id: " + node, node.path("id").isTextual());
            ids.add(node.path("id").textValue());
        });
        return ids;
    }

    static List<String> ids(JsonNode page) {
        return orderedIds(page.path("behaviours"));
    }

    static BehaviourEditState behaviour(String id, FieldState... fields) {
        return new BehaviourEditState(id, "Rule " + id, false, null, List.of(fields));
    }

    static FieldState field(String id) {
        return new FieldState(id, false, false, false, List.of(), List.of(), null, null, null);
    }

    static void setScoped(BehaviourFixture fixture) {
        SCOPED = fixture;
    }

    static BehaviourFixture current() {
        BehaviourFixture fixture = CURRENT.get();
        return fixture != null ? fixture : SCOPED;
    }

    String storeSnapshot() {
        StringBuilder out = new StringBuilder();
        configurations.keySet().stream().sorted().forEach(id -> {
            BehaviourEditState cfg = configurations.get(id);
            out.append("CFG[").append(id).append("|name=").append(cfg.getName())
                    .append("|description=").append(cfg.getDescription())
                    .append("|guideWorkflow=").append(cfg.getGuideWorkflow())
                    .append("|disabled=").append(cfg.isDisabled())
                    .append("|init=").append(formatHandler(cfg.getInit())).append("|fields=");
            if (cfg.getFields() != null) {
                for (FieldState f : cfg.getFields()) {
                    out.append("(").append(f.getId())
                            .append(",r=").append(f.isReadonly())
                            .append(",h=").append(f.isHidden())
                            .append(",req=").append(f.isRequired())
                            .append(",w=").append(f.getWhen())
                            .append(",e=").append(f.getExcept())
                            .append(",s=").append(formatHandler(f)).append(")");
                }
            }
            out.append("]\n");
        });
        List<String> mapLines = new ArrayList<>();
        for (Project p : mappings.getProjects()) {
            if (p.getConfiguration() != null) {
                mapLines.add("PROJECT:" + p.getId() + ":*=" + p.getConfiguration());
            }
            for (IssueType t : p.getIssueTypes()) {
                if (t.getConfiguration() != null) {
                    mapLines.add("PROJECT:" + p.getId() + ":" + t.getId() + "=" + t.getConfiguration());
                }
            }
        }
        for (ServiceDesk s : mappings.getServicedesks()) {
            if (s.getConfiguration() != null) {
                mapLines.add("SERVICE_DESK:" + s.getId() + ":*=" + s.getConfiguration());
            }
            for (RequestType r : s.getRequestTypes()) {
                if (r.getConfiguration() != null) {
                    mapLines.add("SERVICE_DESK:" + s.getId() + ":" + r.getId() + "=" + r.getConfiguration());
                }
            }
        }
        mapLines.stream().sorted().forEach(line -> out.append(line).append('\n'));
        return out.toString();
    }

    String fullStoreSnapshot() {
        StringBuilder out = new StringBuilder();
        configurations.keySet().stream().sorted().forEach(id -> {
            BehaviourEditState cfg = configurations.get(id);
            out.append("CFG[").append(id).append("|name=").append(cfg.getName())
                    .append("|description=").append(cfg.getDescription())
                    .append("|guideWorkflow=").append(cfg.getGuideWorkflow())
                    .append("|disabled=").append(cfg.isDisabled())
                    .append("|init=").append(formatFullHandler(cfg.getInit())).append("|fields=");
            if (cfg.getFields() != null) {
                for (FieldState f : cfg.getFields()) {
                    out.append("(").append(f.getId())
                            .append(",name=").append(f.getName())
                            .append(",r=").append(f.isReadonly())
                            .append(",h=").append(f.isHidden())
                            .append(",req=").append(f.isRequired())
                            .append(",w=").append(f.getWhen())
                            .append(",e=").append(f.getExcept())
                            .append(",s=").append(formatFullHandler(f)).append(")");
                }
            }
            out.append("]\n");
        });
        List<String> mapLines = new ArrayList<>();
        for (Project p : mappings.getProjects()) {
            if (p.getConfiguration() != null) {
                mapLines.add("PROJECT:" + p.getId() + ":*=" + p.getConfiguration());
            }
            for (IssueType t : p.getIssueTypes()) {
                if (t.getConfiguration() != null) {
                    mapLines.add("PROJECT:" + p.getId() + ":" + t.getId() + "=" + t.getConfiguration());
                }
            }
        }
        for (ServiceDesk s : mappings.getServicedesks()) {
            if (s.getConfiguration() != null) {
                mapLines.add("SERVICE_DESK:" + s.getId() + ":*=" + s.getConfiguration());
            }
            for (RequestType r : s.getRequestTypes()) {
                if (r.getConfiguration() != null) {
                    mapLines.add("SERVICE_DESK:" + s.getId() + ":" + r.getId() + "=" + r.getConfiguration());
                }
            }
        }
        mapLines.stream().sorted().forEach(line -> out.append(line).append('\n'));
        return out.toString();
    }

    private static String formatFullHandler(ServerValidationField f) {
        if (f == null) return "null";
        return formatHandler(f) + "|uuid=" + f.getUuid();
    }

    private static String formatHandler(ServerValidationField f) {
        if (f == null) return "null";
        ScriptConfiguration sc = f.getValidatorScript();
        return "sc(" + (sc == null ? "null"
                : sc.getScript() + "|" + sc.getScriptPath() + "|" + sc.isSecure()
                        + "|params=" + formatParams(sc.getParameters()))
                + ")|v=" + f.getValidator() + "|m=" + f.getValidatorMethod();
    }

    private static String formatParams(Map<String, ?> params) {
        if (params == null) return "null";
        if (params.isEmpty()) return "{}";
        StringBuilder sb = new StringBuilder("{");
        List<String> keys = new ArrayList<>(params.keySet());
        keys.sort(String::compareTo);
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) sb.append(',');
            String key = keys.get(i);
            sb.append(key).append('=').append(params.get(key));
        }
        return sb.append('}').toString();
    }

    public static final class ScriptRunnerImpl {
        public static <T> T getPluginComponent(Class<T> type) {
            BehaviourFixture fixture = current();
            if (type == BehaviourManager.class) {
                return fixture.missingComponent ? null : type.cast(new BehaviourManager(fixture));
            }
            if (type == BehaviourManagerWithWriteOnly.class) {
                return fixture.missingComponent ? null : type.cast(new BehaviourManagerWithWriteOnly(fixture));
            }
            // Mapping services are not plugin components in SR 9.46.0; they come from the Spring container.
            return null;
        }
    }

    public static final class BehaviourManagerWithoutWrite {
        public Map<String, BehaviourEditState> getAllConfigs() {
            return current().configurations;
        }
    }

    public static final class BehaviourManagerWithWriteOnly {
        private final BehaviourFixture owner;

        BehaviourManagerWithWriteOnly(BehaviourFixture owner) { this.owner = owner; }

        public Map<String, BehaviourEditStateWithWriteOnlyProperty> getAllConfigs() {
            Map<String, BehaviourEditStateWithWriteOnlyProperty> out = new LinkedHashMap<>();
            owner.configurations.forEach((k, v) -> out.put(k, (BehaviourEditStateWithWriteOnlyProperty) v));
            return out;
        }

        public void setConfig(BehaviourEditStateWithWriteOnlyProperty state) {
            owner.writeCount++;
            owner.setConfigCalls++;
            owner.configurations.put(state.getId(), state);
        }
    }

    public static final class BehaviourManager {
        private final BehaviourFixture owner;

        BehaviourManager() {
            this(null);
        }

        BehaviourManager(BehaviourFixture owner) {
            this.owner = owner;
        }

        private BehaviourFixture fixture() {
            return owner != null ? owner : current();
        }

        public Map<String, BehaviourEditState> getAllConfigs() {
            BehaviourFixture fixture = fixture();
            fixture.configReads++;
            if (fixture.failConfigReads) {
                throw new IllegalStateException("Config read failed: " + PRIVATE_MARKER);
            }
            return fixture.configurations;
        }

        public BehaviourEditState getConfigById(String id) {
            BehaviourFixture fixture = fixture();
            fixture.pointReads++;
            return fixture.configurations.get(id);
        }

        public Set<String> getConfigsFor(Long project, Long issueType) {
            fixture().pointReads++;
            return Set.of();
        }

        public String createConfig(String name, String description) {
            BehaviourFixture fixture = fixture();
            fixture.writeCount++;
            fixture.createConfigCalls++;
            if (fixture.failCreateConfigAfterForeignSameName) {
                fixture.failCreateConfigAfterForeignSameName = false;
                BehaviourEditState foreign = new BehaviourEditState(
                        "foreign-same-name", name, false, null, new ArrayList<>());
                foreign.setDescription(description);
                fixture.configurations.put(foreign.getId(), foreign);
                throw new IllegalStateException("createConfig failed without writing: " + PRIVATE_MARKER);
            }
            String id = "beh-" + (fixture.nextCreatedId++);
            BehaviourEditState state = new BehaviourEditState(id, name, false, null, new ArrayList<>());
            state.setDescription(description);
            fixture.configurations.put(id, state);
            if (fixture.failAfterCreateConfigOnce) {
                fixture.failAfterCreateConfigOnce = false;
                throw new IllegalStateException("createConfig failed after persisting: " + PRIVATE_MARKER);
            }
            return id;
        }

        public void setConfig(BehaviourEditState state) {
            BehaviourFixture fixture = fixture();
            fixture.writeCount++;
            fixture.setConfigCalls++;
            if (fixture.beforeSetConfig != null) {
                Runnable hook = fixture.beforeSetConfig;
                fixture.beforeSetConfig = null;
                hook.run();
            }
            if (fixture.failSetConfigBeforeSave) {
                fixture.failSetConfigBeforeSave = false;
                throw new IllegalStateException("setConfig failed before persisting: " + PRIVATE_MARKER);
            }
            if (state == null || state.getId() == null) {
                throw new IllegalArgumentException("BehaviourEditState id is required: " + PRIVATE_MARKER);
            }
            BehaviourEditState stored = state.copy();
            if (fixture.xmlEmptyStringsOnCopy) {
                if (stored.getDescription() == null) stored.setDescription("");
                if (stored.getGuideWorkflow() == null) stored.setGuideWorkflow("");
                if (stored.getInit() != null) {
                    if (stored.getInit().getValidatorMethod() == null) stored.getInit().setValidatorMethod("");
                    if (stored.getInit().getValidator() == null) stored.getInit().setValidator("");
                }
                if (stored.getFields() != null) {
                    for (FieldState fs : stored.getFields()) {
                        if (fs.getName() == null) fs.setName("");
                        if (fs.getValidatorMethod() == null) fs.setValidatorMethod("");
                        if (fs.getValidator() == null) fs.setValidator("");
                    }
                }
            }
            fixture.configurations.put(state.getId(), stored);
            if (fixture.afterSetConfig != null) {
                Runnable hook = fixture.afterSetConfig;
                fixture.afterSetConfig = null;
                hook.run();
            }
            if (fixture.failSetConfigAfterSave) {
                fixture.failSetConfigAfterSave = false;
                throw new IllegalStateException("setConfig failed after persisting: " + PRIVATE_MARKER);
            }
            if (fixture.disableAfterConfigWrite) {
                fixture.disableAfterConfigWrite = false;
                fixture.enabled = false;
                fixture.failNextMappingWriteOnce = true;
            }
        }

        public void deleteConfig(String id) {
            BehaviourFixture fixture = fixture();
            fixture.writeCount++;
            fixture.deleteConfigCalls++;
            if (fixture.failRecovery) {
                throw new IllegalStateException("Recovery failed: " + PRIVATE_MARKER);
            }
            fixture.configurations.remove(id);
            if (fixture.failAfterDeleteConfigOnce) {
                fixture.failAfterDeleteConfigOnce = false;
                throw new IllegalStateException("deleteConfig failed after mutating: " + PRIVATE_MARKER);
            }
        }

        public void runInitialiser(Map<?, ?> bindings) {
            fixture().executions++;
            throw new IllegalStateException("Initialiser ran: " + PRIVATE_MARKER);
        }

        public void runValidator(String field, Map<?, ?> bindings) {
            fixture().executions++;
            throw new IllegalStateException("Validator ran: " + PRIVATE_MARKER);
        }
    }

    public static final class BehaviourMappingsService {
        public static final Long ALL_PROJECTS = -1L;
        public static final Long ALL_ISSUE_TYPES = -1L;

        private final BehaviourFixture owner;

        BehaviourMappingsService() {
            this(null);
        }

        BehaviourMappingsService(BehaviourFixture owner) {
            this.owner = owner;
        }

        private BehaviourFixture fixture() {
            return owner != null ? owner : current();
        }

        public BehaviourMappings getMappings() {
            BehaviourFixture fixture = fixture();
            fixture.mappingReads++;
            if (fixture.failMappingsOnce) {
                fixture.failMappingsOnce = false;
                throw new IllegalStateException("Transient mapping read failure: " + PRIVATE_MARKER);
            }
            if (fixture.failMappings) throw new IllegalStateException(PRIVATE_MARKER);
            return fixture.mappings;
        }

        public void addMapping(AddMappingRequest request) {
            BehaviourFixture fixture = fixture();
            fixture.writeCount++;
            fixture.addMappingCalls++;
            if (fixture.failAddMappingBeforeMutateCall > 0 && --fixture.failAddMappingBeforeMutateCall == 0) {
                throw new IllegalStateException("addMapping failed before mutating cache: " + PRIVATE_MARKER);
            }
            if (fixture.failNextMappingWriteOnce) {
                fixture.failNextMappingWriteOnce = false;
                throw new IllegalStateException("ScriptRunner disabled during addMapping: " + PRIVATE_MARKER);
            }
            if (request == null || request.getType() != BehaviourMappingType.PROJECT
                    || request.getBehaviourId() == null || request.getProjectIds() == null
                    || request.getIssueTypeIds() == null) {
                throw new IllegalArgumentException("Invalid AddMappingRequest: " + PRIVATE_MARKER);
            }
            for (Long projectId : request.getProjectIds()) {
                for (Long issueTypeId : request.getIssueTypeIds()) {
                    if (ALL_ISSUE_TYPES.equals(issueTypeId)) {
                        fixture.mappings.getProjects().add(
                                new Project(projectId, request.getBehaviourId(), new LinkedHashSet<>()));
                    } else {
                        Project existing = null;
                        for (Project p : fixture.mappings.getProjects()) {
                            if (projectId.equals(p.getId()) && p.getConfiguration() == null) {
                                existing = p;
                                break;
                            }
                        }
                        if (existing == null) {
                            existing = new Project(projectId, null, new LinkedHashSet<>());
                            fixture.mappings.getProjects().add(existing);
                        }
                        existing.getIssueTypes().add(new IssueType(issueTypeId, request.getBehaviourId()));
                    }
                }
            }
            if (fixture.failAfterAddMappingCall > 0 && --fixture.failAfterAddMappingCall == 0) {
                if (fixture.beforeInjectedAddMappingFailure != null) {
                    fixture.beforeInjectedAddMappingFailure.run();
                }
                throw new IllegalStateException("addMapping failed after persisting: " + PRIVATE_MARKER);
            }
        }

        public void deleteProjectMapping(Long projectId, Long issueTypeId, String behaviourId) {
            BehaviourFixture fixture = fixture();
            fixture.writeCount++;
            fixture.deleteMappingCalls++;
            if (fixture.failNextMappingWriteOnce) {
                fixture.failNextMappingWriteOnce = false;
                throw new IllegalStateException("ScriptRunner disabled during deleteProjectMapping: " + PRIVATE_MARKER);
            }
            if (fixture.failRecovery) {
                throw new IllegalStateException("Recovery mapping delete failed: " + PRIVATE_MARKER);
            }
            List<Project> toRemove = new ArrayList<>();
            List<Project> toAdd = new ArrayList<>();
            for (Project p : fixture.mappings.getProjects()) {
                if (!projectId.equals(p.getId())) continue;
                if (ALL_ISSUE_TYPES.equals(issueTypeId) && behaviourId.equals(p.getConfiguration())) {
                    toRemove.add(p);
                    if (!p.getIssueTypes().isEmpty()) {
                        toAdd.add(new Project(p.getId(), null, new LinkedHashSet<>(p.getIssueTypes())));
                    }
                } else {
                    p.getIssueTypes().removeIf(it -> issueTypeId.equals(it.getId()) && behaviourId.equals(it.getConfiguration()));
                    if (p.getConfiguration() == null && p.getIssueTypes().isEmpty()) {
                        toRemove.add(p);
                    }
                }
            }
            fixture.mappings.getProjects().removeAll(toRemove);
            fixture.mappings.getProjects().addAll(toAdd);
            if (fixture.failAfterDeleteMappingCall > 0 && --fixture.failAfterDeleteMappingCall == 0) {
                throw new IllegalStateException("deleteProjectMapping failed after mutating: " + PRIVATE_MARKER);
            }
        }

        public void deleteMappingsByBehaviourId(String behaviourId) {
            BehaviourFixture fixture = fixture();
            fixture.writeCount++;
            fixture.deleteMappingCalls++;
            if (fixture.failRecovery) {
                throw new IllegalStateException("Recovery deleteMappingsByBehaviourId failed: " + PRIVATE_MARKER);
            }
            List<Project> toRemove = new ArrayList<>();
            List<Project> toAdd = new ArrayList<>();
            for (Project p : fixture.mappings.getProjects()) {
                p.getIssueTypes().removeIf(it -> behaviourId.equals(it.getConfiguration()));
                if (behaviourId.equals(p.getConfiguration())) {
                    toRemove.add(p);
                    if (!p.getIssueTypes().isEmpty()) {
                        toAdd.add(new Project(p.getId(), null, new LinkedHashSet<>(p.getIssueTypes())));
                    }
                } else if (p.getConfiguration() == null && p.getIssueTypes().isEmpty()) {
                    toRemove.add(p);
                }
            }
            fixture.mappings.getProjects().removeAll(toRemove);
            fixture.mappings.getProjects().addAll(toAdd);
            if (fixture.failAfterDeleteMappingsByBehaviourOnce) {
                fixture.failAfterDeleteMappingsByBehaviourOnce = false;
                throw new IllegalStateException("deleteMappingsByBehaviourId failed after mutating: " + PRIVATE_MARKER);
            }
        }
    }

    public enum BehaviourMappingType {
        PROJECT, SERVICEDESK
    }

    public static final class AddMappingRequest {
        private List<Long> projectIds;
        private List<Long> issueTypeIds;
        private String behaviourId;
        private BehaviourMappingType type;
        private Long serviceDesk;
        private List<Long> requestTypes;

        public AddMappingRequest() { }

        public List<Long> getProjectIds() { return projectIds; }
        public void setProjectIds(List<Long> projectIds) { this.projectIds = projectIds; }
        public List<Long> getIssueTypeIds() { return issueTypeIds; }
        public void setIssueTypeIds(List<Long> issueTypeIds) {
            BehaviourFixture fixture = current();
            if (fixture != null && fixture.failIssueTypeIdsSetterOnCall > 0
                    && --fixture.failIssueTypeIdsSetterOnCall == 0) {
                if (fixture.beforeInjectedSetterFailure != null) fixture.beforeInjectedSetterFailure.run();
                throw new IllegalStateException("setIssueTypeIds failed: " + PRIVATE_MARKER);
            }
            this.issueTypeIds = issueTypeIds;
        }
        public String getBehaviourId() { return behaviourId; }
        public void setBehaviourId(String behaviourId) { this.behaviourId = behaviourId; }
        public BehaviourMappingType getType() { return type; }
        public void setType(BehaviourMappingType type) { this.type = type; }
        public Long getServiceDesk() { return serviceDesk; }
        public void setServiceDesk(Long serviceDesk) { this.serviceDesk = serviceDesk; }
        public List<Long> getRequestTypes() { return requestTypes; }
        public void setRequestTypes(List<Long> requestTypes) { this.requestTypes = requestTypes; }
    }

    public static class BehaviourEditState {
        private String id;
        private String name;
        private String description;
        private String guideWorkflow;
        private boolean disabled;
        private ServerValidationField init;
        private List<FieldState> fields;

        public BehaviourEditState() {
            this.id = UUID.randomUUID().toString();
            this.fields = new ArrayList<>();
        }

        BehaviourEditState(String id, String name, boolean disabled, ServerValidationField init,
                           List<FieldState> fields) {
            this.id = id;
            this.name = name;
            this.disabled = disabled;
            this.init = init;
            this.fields = fields;
        }

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = corruptPreparedName ? name + " [corrupted]" : name; }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }
        public String getGuideWorkflow() { return guideWorkflow; }
        public void setGuideWorkflow(String guideWorkflow) { this.guideWorkflow = guideWorkflow; }
        public boolean getDisabled() { return disabled; }
        public boolean isDisabled() { return disabled; }
        public void setDisabled(boolean disabled) { this.disabled = disabled; }
        public ServerValidationField getInit() { return init; }
        public void setInit(ServerValidationField init) { this.init = init; }
        public List<FieldState> getFields() { return fields; }
        public void setFields(List<FieldState> fields) { this.fields = fields; }

        BehaviourEditState copy() {
            List<FieldState> copiedFields = fields == null ? null : fields.stream().map(FieldState::copyField).toList();
            BehaviourEditState copy = new BehaviourEditState(id, name, disabled, init == null ? null : init.copyValidation(),
                    copiedFields == null ? null : new ArrayList<>(copiedFields));
            copy.setDescription(description);
            copy.setGuideWorkflow(guideWorkflow);
            return copy;
        }
    }

    public static final class BehaviourEditStateWithWriteOnlyProperty extends BehaviourEditState {
        @SuppressWarnings("unused")
        public void setWriteOnlySecret(String value) { }
    }

    public static class ServerValidationField {
        private ScriptConfiguration script;
        private String validator;
        private String validatorMethod;
        private String uuid;

        public ServerValidationField() { }

        public ServerValidationField(ScriptConfiguration script) {
            this(script, null, null);
        }

        ServerValidationField(ScriptConfiguration script, String validator, String validatorMethod) {
            this.script = script;
            this.validator = validator;
            this.validatorMethod = validatorMethod;
        }

        public ScriptConfiguration getValidatorScript() { return script; }
        public void setValidatorScript(ScriptConfiguration script) { this.script = script; }
        public String getValidator() { return validator; }
        public void setValidator(String validator) { this.validator = validator; }
        public String getValidatorMethod() { return validatorMethod; }
        public void setValidatorMethod(String validatorMethod) { this.validatorMethod = validatorMethod; }
        public String getUuid() { return uuid; }
        public void setUuid(String uuid) { this.uuid = uuid; }

        ServerValidationField copyValidation() {
            ServerValidationField copy = new ServerValidationField(
                    script == null ? null : script.copyScript(), validator, validatorMethod);
            copy.setUuid(uuid);
            return copy;
        }
    }

    public static class FieldState extends ServerValidationField {
        private String id;
        private String name;
        private boolean readonly;
        private boolean hidden;
        private boolean required;
        private List<Condition> when;
        private List<Condition> except;

        public FieldState() {
            this.when = new ArrayList<>();
            this.except = new ArrayList<>();
        }

        FieldState(String id, boolean readonly, boolean hidden, boolean required, List<Condition> when,
                   List<Condition> except, ScriptConfiguration script, String validator, String method) {
            super(script, validator, method);
            this.id = id;
            this.readonly = readonly;
            this.hidden = hidden;
            this.required = required;
            this.when = when;
            this.except = except;
        }

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public boolean getReadonly() { return readonly; }
        public boolean isReadonly() { return readonly; }
        public void setReadonly(boolean readonly) { this.readonly = readonly; }
        public boolean getHidden() { return hidden; }
        public boolean isHidden() { return hidden; }
        public void setHidden(boolean hidden) { this.hidden = hidden; }
        public boolean getRequired() { return required; }
        public boolean isRequired() { return required; }
        public void setRequired(boolean required) { this.required = required; }
        public List<? extends Condition> getWhen() { return when; }
        public void setWhen(List<Condition> when) { this.when = when; }
        public List<? extends Condition> getExcept() { return except; }
        public void setExcept(List<Condition> except) { this.except = except; }

        FieldState copyField() {
            FieldState copy = new FieldState(id, readonly, hidden, required,
                    when == null ? null : new ArrayList<>(when),
                    except == null ? null : new ArrayList<>(except),
                    getValidatorScript() == null ? null : getValidatorScript().copyScript(),
                    getValidator(), getValidatorMethod());
            copy.setName(name);
            copy.setUuid(getUuid());
            return copy;
        }
    }

    public interface Condition {
        String getKind();
        Object getValue();
    }

    public record RoleCondition(Long role) implements Condition {
        public String getKind() { return "role"; }
        public Long getValue() { return role; }
    }

    public record OtherCondition(String kind, Object value) implements Condition {
        public String getKind() { return kind; }
        public Object getValue() { return value; }
    }

    public abstract static class AbstractScriptConfiguration {
        private String script;
        private String path;
        private boolean secure;
        private Map<String, ?> parameters;

        protected AbstractScriptConfiguration() {
            this.parameters = Map.of();
        }

        AbstractScriptConfiguration(String script, String path, boolean secure) {
            this.script = script;
            this.path = path;
            this.secure = secure;
            this.parameters = Map.of("token", PRIVATE_MARKER);
        }

        public String getScript() { return script; }
        public void setScript(String script) { this.script = script; }
        public String getScriptPath() { return path; }
        public void setScriptPath(String path) { this.path = path; }
        public boolean getSecure() { return secure; }
        public boolean isSecure() { return secure; }
        public void setSecure(boolean secure) { this.secure = secure; }
        public Map<String, ?> getParameters() { return parameters; }
        public void setParameters(Map<String, ?> parameters) { this.parameters = parameters; }
    }

    public static class ScriptConfiguration extends AbstractScriptConfiguration {
        public ScriptConfiguration() {
            super();
        }

        ScriptConfiguration(String script, String path, boolean secure) {
            super(script, path, secure);
        }

        ScriptConfiguration copyScript() {
            ScriptConfiguration copy = new ScriptConfiguration(getScript(), getScriptPath(), isSecure());
            Map<String, ?> params = getParameters();
            copy.setParameters(params == null ? null : new LinkedHashMap<>(params));
            return copy;
        }
    }

    public record BehaviourMappings(LinkedHashSet<Project> projects, LinkedHashSet<ServiceDesk> servicedesks) {
        public LinkedHashSet<Project> getProjects() { return projects; }
        public LinkedHashSet<ServiceDesk> getServicedesks() { return servicedesks; }
    }

    public interface ConfigurationAware {
        Long getId();
        String getConfiguration();
    }

    public abstract static class TopLevelEntity implements ConfigurationAware {
        private final Long id;
        private final String configuration;

        TopLevelEntity(Long id, String configuration) {
            this.id = id;
            this.configuration = configuration;
        }

        public Long getId() { return id; }
        public String getConfiguration() { return configuration; }
    }

    public static final class Project extends TopLevelEntity {
        private final Set<IssueType> types;

        Project(Long id, String configuration, Set<IssueType> types) {
            super(id, configuration);
            this.types = types;
        }

        public Set<IssueType> getIssueTypes() { return types; }
    }

    public record IssueType(Long id, String configuration) implements ConfigurationAware {
        public Long getId() { return id; }
        public String getConfiguration() { return configuration; }
    }

    public static final class ServiceDesk extends TopLevelEntity {
        private final Set<RequestType> types;

        ServiceDesk(Long id, String configuration, Set<RequestType> types) {
            super(id, configuration);
            this.types = types;
        }

        public Set<RequestType> getRequestTypes() { return types; }
    }

    public record RequestType(Long id, String configuration) implements ConfigurationAware {
        public Long getId() { return id; }
        public String getConfiguration() { return configuration; }
    }

    public static final class RequestTypeWithoutConfiguration {
        public Long getId() { return 1L; }
    }
}
