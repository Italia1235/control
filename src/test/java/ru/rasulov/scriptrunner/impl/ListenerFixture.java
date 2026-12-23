package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.event.type.EventType;
import com.atlassian.jira.event.type.EventTypeManager;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.util.thread.JiraThreadLocalUtil;
import com.atlassian.plugin.Plugin;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.plugin.PluginInformation;
import com.atlassian.plugin.module.ContainerAccessor;
import com.atlassian.plugin.module.ContainerManagedPlugin;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.mockito.stubbing.Answer;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.applies.ApplyJournal;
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
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Object shape and component boundary of ScriptRunner 9.46.0 Listeners, without an SR dependency. */
public final class ListenerFixture implements AutoCloseable {
    private static final String SR = "com.onresolve.scriptrunner.";
    private static final String LISTENER = SR + "canned.jira.listener.";
    private static final Map<String, Class<?>> SHAPE = Map.of(
            LISTENER + "ListenerConfigurationService", ListenerConfigurationService.class,
            LISTENER + "CustomListenerConfiguration", CustomListenerConfiguration.class,
            LISTENER + "ListenerConfiguration", ListenerConfiguration.class,
            SR + "canned.StoredCommand", StoredCommand.class,
            SR + "model.ClassNameSupportingScriptConfiguration", ClassNameSupportingScriptConfiguration.class,
            SR + "model.AbstractScriptConfiguration", AbstractScriptConfiguration.class,
            SR + "runner.events.EventListManager", EventListManager.class,
            "org.codehaus.groovy.control.SourceUnit", org.codehaus.groovy.control.SourceUnit.class);

    final PluginAccessor plugins = mock(PluginAccessor.class);
    final Plugin plugin = mock(Plugin.class, withSettings().extraInterfaces(ContainerManagedPlugin.class));
    final UndoTestFixture undo = UndoTestFixture.create("admin");
    final AdministratorGuard guard = undo.guard;
    final EventTypeManager eventTypes = mock(EventTypeManager.class);
    final ProjectManager projects = mock(ProjectManager.class);
    private final Semaphore finished = new Semaphore(0);
    private final OperationRunner runner;
    private int submitted;
    /** Another administrator's change between Control's last comparison and SR's write. */
    Runnable beforeWrite;
    boolean failBeforeWrite;
    /** {@code ListenerManager.refresh()} fails after the object is stored. */
    boolean failAfterWrite;
    /** What happens after the failed refresh and before Control reads the listener back. */
    Runnable afterWrite;
    boolean failReadAfterWrite;
    final Map<String, ListenerConfiguration> stored = new LinkedHashMap<>();
    final McpServer server;
    String version = "9.46.0";
    boolean installed = true;
    boolean enabled = true;
    boolean missingMethod;
    boolean failLoad;
    int serviceBeans = 1;
    int reads;
    int writes;

    ListenerFixture() throws ClassNotFoundException {
        when(plugins.getPlugin(BehaviourFixture.PLUGIN_KEY)).thenAnswer(invocation -> installed ? plugin : null);
        when(plugins.getEnabledPlugin(BehaviourFixture.PLUGIN_KEY))
                .thenAnswer(invocation -> installed && enabled ? plugin : null);
        when(plugins.isPluginEnabled(BehaviourFixture.PLUGIN_KEY)).thenAnswer(invocation -> installed && enabled);
        PluginInformation info = mock(PluginInformation.class);
        when(plugin.getPluginInformation()).thenReturn(info);
        when(info.getVersion()).thenAnswer(invocation -> version);
        ContainerAccessor container = mock(ContainerAccessor.class);
        when(((ContainerManagedPlugin) plugin).getContainerAccessor()).thenReturn(container);
        when(container.getBeansOfType(any())).thenAnswer(invocation -> {
            Class<?> type = invocation.getArgument(0);
            if (type == ListenerConfigurationService.class) {
                List<Object> beans = new ArrayList<>();
                for (int i = 0; i < serviceBeans; i++) beans.add(new ListenerConfigurationService(this));
                return beans;
            }
            if (type == EventListManager.class) {
                EventListManager events = () -> Set.of(String.class, EventType.class);
                return List.of(events);
            }
            return List.of();
        });
        when(plugin.loadClass(anyString(), any())).thenAnswer((Answer<Class<?>>) invocation -> {
            String name = invocation.getArgument(0);
            if (missingMethod && (LISTENER + "ListenerConfiguration").equals(name)) return Object.class;
            Class<?> type = SHAPE.get(name);
            if (type == null) throw new ClassNotFoundException(name);
            return type;
        });
        EventType updated = mock(EventType.class);
        when(updated.getId()).thenReturn(2L);
        when(updated.getName()).thenReturn("Issue Updated");
        doReturn(List.of(updated)).when(eventTypes).getEventTypes();
        for (String key : List.of("NDA", "OPS")) {
            Project project = mock(Project.class);
            when(project.getKey()).thenReturn(key);
            when(projects.getProjectObjByKeyIgnoreCase(org.mockito.ArgumentMatchers.argThat(key::equalsIgnoreCase)))
                    .thenReturn(project);
        }
        JiraThreadLocalUtil locals = mock(JiraThreadLocalUtil.class);
        doAnswer(call -> {
            finished.release();
            return null;
        }).when(locals).postCall(any(org.slf4j.Logger.class));
        ActionPlanCodec codec = new ActionPlanCodec();
        ApplyJournal applies = mock(ApplyJournal.class);
        ToolCatalog catalog = new ToolCatalog(plugins);
        ToolRegistry[] registry = new ToolRegistry[1];
        runner = new OperationRunner(undo.journal, guard, () -> registry[0], catalog,
                mock(JiraAuthenticationContext.class), locals, undo.plans, applies);
        registry[0] = new ToolRegistry(List.of(
                new ListenerTools(guard, plugins, eventTypes, projects, undo.locks,
                        new PreviewPlanExecutor(undo.plans, codec), codec, undo.journal),
                new ChangeTools(undo.journal, guard, runner, undo.plans, applies)));
        server = new McpServer(guard, catalog, registry[0]);
    }

    JsonNode preview(String arguments) throws Exception {
        return BehaviourFixture.JSON.readTree(BehaviourFixture.successText(call("configure_listener", arguments)));
    }

    JsonNode start(String planId) throws Exception {
        ObjectNode start = BehaviourFixture.JSON.createObjectNode().put("toolName", "configure_listener");
        start.putObject("arguments").put("dryRun", false).put("planId", planId);
        JsonNode started = BehaviourFixture.JSON.readTree(BehaviourFixture.successText(
                call("start_operation", BehaviourFixture.JSON.writeValueAsString(start))));
        if (!started.path("alreadyStarted").asBoolean() && started.hasNonNull("operationId")) submitted++;
        return started;
    }

    /** The finished operation of a confirmed plan. */
    JsonNode apply(String planId) throws Exception {
        String operationId = start(planId).path("operationId").asText();
        ObjectNode poll = BehaviourFixture.JSON.createObjectNode()
                .put("operationId", operationId).put("waitSeconds", 20);
        return BehaviourFixture.JSON.readTree(BehaviourFixture.successText(
                call("get_operation", BehaviourFixture.JSON.writeValueAsString(poll))));
    }

    @Override
    public void close() throws Exception {
        try {
            runner.destroy();
            assertTrue("OperationRunner workers did not finish", finished.tryAcquire(submitted, 20, TimeUnit.SECONDS));
        } finally {
            undo.close();
        }
    }

    static CustomListenerConfiguration custom(String id, String name, String script, List<Object> events,
                                              List<String> projects) {
        CustomListenerConfiguration listener = new CustomListenerConfiguration();
        listener.setId(id);
        listener.setNote(name);
        listener.setEvents(events);
        listener.setProjects(projects);
        ClassNameSupportingScriptConfiguration config = new ClassNameSupportingScriptConfiguration();
        config.setScript(script);
        listener.setScriptConfig(config);
        return listener;
    }

    ListenerFixture add(ListenerConfiguration listener) {
        stored.put(listener.getId(), listener);
        return this;
    }

    JsonNode call(String name, String arguments) throws Exception {
        return BehaviourFixture.JSON.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}}"));
    }

    JsonNode listeners(String arguments) throws Exception {
        return BehaviourFixture.JSON.readTree(BehaviourFixture.successText(call("get_listeners", arguments)));
    }

    public interface VersionedIdentifiable {
        String getId();

        void setId(String id);

        Integer getVersion();

        void setVersion(Integer version);
    }

    public abstract static class StoredCommand implements VersionedIdentifiable {
        private String id = UUID.randomUUID().toString();
        private Integer version = 0;

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public Integer getVersion() { return version; }
        public void setVersion(Integer version) { this.version = version; }
    }

    public abstract static class ListenerConfiguration extends StoredCommand {
        private String note;
        private boolean disabled;
        private List<String> projects;
        private List<Object> events;

        public abstract String getCannedScript();
        public String getNote() { return note; }
        public void setNote(String note) { this.note = note; }
        public boolean getDisabled() { return disabled; }
        public void setDisabled(boolean disabled) { this.disabled = disabled; }
        public List<String> getProjects() { return projects; }
        public void setProjects(List<String> projects) { this.projects = projects; }
        public List<Object> getEvents() { return events; }
        public void setEvents(List<Object> events) { this.events = events; }

        ListenerConfiguration copy() {
            ListenerConfiguration copy = empty();
            copy.setId(getId());
            copy.setVersion(getVersion());
            copy.note = note;
            copy.disabled = disabled;
            copy.projects = projects == null ? null : new ArrayList<>(projects);
            copy.events = events == null ? null : new ArrayList<>(events);
            return copy;
        }

        abstract ListenerConfiguration empty();

        List<Object> state() {
            return java.util.Arrays.asList(note, disabled, projects, events);
        }
    }

    public static final class CustomListenerConfiguration extends ListenerConfiguration {
        private ClassNameSupportingScriptConfiguration scriptConfig;

        public String getCannedScript() { return LISTENER + "CustomListener"; }
        public ClassNameSupportingScriptConfiguration getScriptConfig() { return scriptConfig; }
        public void setScriptConfig(ClassNameSupportingScriptConfiguration scriptConfig) { this.scriptConfig = scriptConfig; }

        @Override
        ListenerConfiguration empty() { return new CustomListenerConfiguration(); }

        @Override
        ListenerConfiguration copy() {
            CustomListenerConfiguration copy = (CustomListenerConfiguration) super.copy();
            copy.scriptConfig = scriptConfig == null ? null : scriptConfig.copy();
            return copy;
        }

        @Override
        List<Object> state() {
            List<Object> state = new ArrayList<>(super.state());
            if (scriptConfig != null) state.addAll(scriptConfig.state());
            return state;
        }
    }

    public static final class SlackMessageListenerConfiguration extends ListenerConfiguration {
        public String getCannedScript() { return LISTENER + "SlackMessageListener"; }

        @Override
        ListenerConfiguration empty() { return new SlackMessageListenerConfiguration(); }
    }

    public abstract static class AbstractScriptConfiguration {
        private String script, scriptPath;
        private Map<String, Object> parameters = new LinkedHashMap<>();
        private boolean secure;

        public String getScript() { return script; }
        public void setScript(String script) { this.script = script; }
        public String getScriptPath() { return scriptPath; }
        public void setScriptPath(String scriptPath) { this.scriptPath = scriptPath; }
        public Map<String, ?> getParameters() { return parameters; }
        public void setParameters(Map<String, Object> parameters) { this.parameters = parameters; }
        public boolean getSecure() { return secure; }
        public void setSecure(boolean secure) { this.secure = secure; }

        List<Object> state() {
            return java.util.Arrays.asList(script, scriptPath, parameters, secure);
        }
    }

    public static final class ClassNameSupportingScriptConfiguration extends AbstractScriptConfiguration {
        ClassNameSupportingScriptConfiguration copy() {
            ClassNameSupportingScriptConfiguration copy = new ClassNameSupportingScriptConfiguration();
            copy.setScript(getScript());
            copy.setScriptPath(getScriptPath());
            copy.setParameters(new LinkedHashMap<>(getParameters()));
            copy.setSecure(getSecure());
            return copy;
        }
    }

    public interface EventListManager {
        @SuppressWarnings("rawtypes")
        Set<Class> getAllEventClasses();
    }

    /** Like SR: copies in and out, refuses a stale version, skips an equal object, returns nothing useful. */
    public static final class ListenerConfigurationService {
        private final ListenerFixture fixture;

        ListenerConfigurationService(ListenerFixture fixture) {
            this.fixture = fixture;
        }

        public List<VersionedIdentifiable> load() {
            fixture.reads++;
            if (fixture.failLoad) throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
            List<VersionedIdentifiable> all = new ArrayList<>();
            fixture.stored.values().forEach(listener -> all.add(listener.copy()));
            return all;
        }

        public VersionedIdentifiable get(String id) {
            fixture.reads++;
            if (fixture.failReadAfterWrite && fixture.writes > 0) {
                throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
            }
            ListenerConfiguration listener = fixture.stored.get(id);
            return listener == null ? null : listener.copy();
        }

        public <T extends VersionedIdentifiable> T addOrUpdate(VersionedIdentifiable value) {
            fixture.writes++;
            if (fixture.beforeWrite != null) fixture.beforeWrite.run();
            if (fixture.failBeforeWrite) throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
            ListenerConfiguration next = ((ListenerConfiguration) value).copy();
            ListenerConfiguration current = fixture.stored.get(next.getId());
            if (current != null) {
                if (!Objects.equals(current.getVersion(), next.getVersion())) {
                    throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
                }
                if (current.state().equals(next.state())) return null;
                next.setVersion(current.getVersion() + 1);
            }
            fixture.stored.put(next.getId(), next);
            if (fixture.failAfterWrite) {
                if (fixture.afterWrite != null) fixture.afterWrite.run();
                throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
            }
            return null;
        }
    }
}
