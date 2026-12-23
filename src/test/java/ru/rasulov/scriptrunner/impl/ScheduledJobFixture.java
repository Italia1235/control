package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.user.ApplicationUser;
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
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Object shape and component boundary of ScriptRunner 9.46.0 Jobs, without an SR dependency. */
public final class ScheduledJobFixture implements AutoCloseable {
    private static final String SR = "com.onresolve.scriptrunner.";
    private static final Map<String, Class<?>> SHAPE = Map.of(
            SR + "scheduled.ScheduledScriptJobManager", ScheduledScriptJobManager.class,
            SR + "scheduled.model.AbstractScheduledJobCommand", AbstractScheduledJobCommand.class,
            SR + "scheduled.model.AbstractCustomScheduledJobCommand", AbstractCustomScheduledJobCommand.class,
            SR + "scheduled.model.JiraCustomScheduledJobCommand", JiraCustomScheduledJobCommand.class,
            SR + "model.ScriptConfiguration", ScriptConfiguration.class,
            SR + "model.AbstractScriptConfiguration", AbstractScriptConfiguration.class,
            SR + "scheduled.CronExpressionHelper", CronExpressionHelper.class,
            SR + "jobs.NextRunCalculator", NextRunCalculator.class,
            "org.codehaus.groovy.control.SourceUnit", org.codehaus.groovy.control.SourceUnit.class);

    final PluginAccessor plugins = mock(PluginAccessor.class);
    final Plugin plugin = mock(Plugin.class, withSettings().extraInterfaces(ContainerManagedPlugin.class));
    final UndoTestFixture undo = UndoTestFixture.create("admin");
    final AdministratorGuard guard = undo.guard;
    final McpServer server;
    private final Semaphore finished = new Semaphore(0);
    private final OperationRunner runner;
    private int submitted;

    /** Users by login; a user's key differs from the login. */
    final Map<String, ApplicationUser> users = new LinkedHashMap<>();
    final Map<String, AbstractScheduledJobCommand> stored = new LinkedHashMap<>();
    /** Another administrator's change between Control's last comparison and SR's write. */
    Runnable beforeWrite;
    boolean failBeforeWrite;
    /** The scheduler refresh fails after the object is stored. */
    boolean failAfterWrite;
    /** What happens after the failed refresh and before Control reads the job back. */
    Runnable afterWrite;
    boolean failReadAfterWrite;
    String version = "9.46.0";
    boolean installed = true;
    boolean enabled = true;
    boolean missingReadMethod;
    boolean missingWriteComponent;
    boolean failLoad;
    int managerBeans = 1;
    int calculatorBeans = 1;
    boolean failCalculator;
    Long calculated;
    boolean failDescription;
    int calculatorCalls;
    int reads;
    int writes;

    ScheduledJobFixture() throws ClassNotFoundException {
        when(plugins.getPlugin(BehaviourFixture.PLUGIN_KEY)).thenAnswer(invocation -> installed ? plugin : null);
        when(plugins.getEnabledPlugin(BehaviourFixture.PLUGIN_KEY))
                .thenAnswer(invocation -> installed && enabled ? plugin : null);
        PluginInformation info = mock(PluginInformation.class);
        when(plugin.getPluginInformation()).thenReturn(info);
        when(info.getVersion()).thenAnswer(invocation -> version);
        ContainerAccessor container = mock(ContainerAccessor.class);
        when(((ContainerManagedPlugin) plugin).getContainerAccessor()).thenReturn(container);
        when(container.getBeansOfType(any())).thenAnswer(invocation -> {
            Class<?> type = invocation.getArgument(0);
            List<Object> beans = new ArrayList<>();
            if (type == ScheduledScriptJobManager.class) {
                for (int i = 0; i < managerBeans; i++) beans.add(new ScheduledScriptJobManager(this));
            } else if (type == CronExpressionHelper.class) {
                if (!missingWriteComponent) beans.add(new CronExpressionHelper(this));
            } else if (type == NextRunCalculator.class) {
                NextRunCalculator calculator = command -> {
                    calculatorCalls++;
                    if (failCalculator) throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
                    return calculated == null ? null : new Date(calculated);
                };
                for (int i = 0; i < calculatorBeans; i++) beans.add(calculator);
            }
            return beans;
        });
        when(plugin.loadClass(anyString(), any())).thenAnswer((Answer<Class<?>>) invocation -> {
            String name = invocation.getArgument(0);
            if (missingReadMethod && (SR + "scheduled.model.AbstractScheduledJobCommand").equals(name)) {
                return Object.class;
            }
            Class<?> type = SHAPE.get(name);
            if (type == null) throw new ClassNotFoundException(name);
            return type;
        });
        user("alice", "JIRAUSER10100", true);
        user("bob", "JIRAUSER10200", true);
        user("carol", "JIRAUSER10300", false);
        when(undo.users.getUserByName(anyString())).thenAnswer(call -> users.get(call.<String>getArgument(0)));
        when(undo.users.getUserByKey(anyString())).thenAnswer(call -> {
            ApplicationUser actor = undo.currentActor.get();
            if (actor.getKey().equals(call.getArgument(0))) return actor;
            return users.values().stream()
                    .filter(user -> user.getKey().equals(call.getArgument(0))).findFirst().orElse(null);
        });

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
                new ScheduledJobTools(guard, plugins, undo.users, undo.locks,
                        new PreviewPlanExecutor(undo.plans, codec), codec, undo.journal),
                new ChangeTools(undo.journal, guard, runner, undo.plans, applies)));
        server = new McpServer(guard, catalog, registry[0]);
    }

    void user(String name, String key, boolean active) {
        ApplicationUser user = mock(ApplicationUser.class);
        when(user.getName()).thenReturn(name);
        when(user.getKey()).thenReturn(key);
        when(user.isActive()).thenReturn(active);
        users.put(name, user);
    }

    JsonNode call(String name, String arguments) throws Exception {
        return BehaviourFixture.JSON.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}}"));
    }

    private JsonNode success(String name, String arguments) throws Exception {
        return BehaviourFixture.JSON.readTree(BehaviourFixture.successText(call(name, arguments)));
    }

    JsonNode jobs(String arguments) throws Exception {
        return success("get_scheduled_jobs", arguments);
    }

    JsonNode preview(String arguments) throws Exception {
        return success("configure_scheduled_job", arguments);
    }

    JsonNode start(String planId) throws Exception {
        ObjectNode start = BehaviourFixture.JSON.createObjectNode().put("toolName", "configure_scheduled_job");
        start.putObject("arguments").put("dryRun", false).put("planId", planId);
        JsonNode started = success("start_operation", BehaviourFixture.JSON.writeValueAsString(start));
        if (!started.path("alreadyStarted").asBoolean() && started.hasNonNull("operationId")) submitted++;
        return started;
    }

    /** The finished operation of a confirmed plan, or the terminal answer of start_operation itself. */
    JsonNode apply(String planId) throws Exception {
        JsonNode started = start(planId);
        if (!started.hasNonNull("operationId")) return started;
        ObjectNode poll = BehaviourFixture.JSON.createObjectNode()
                .put("operationId", started.path("operationId").asText()).put("waitSeconds", 20);
        return success("get_operation", BehaviourFixture.JSON.writeValueAsString(poll));
    }

    @Override
    public void close() throws Exception {
        setterFault = SetterFault.NONE;
        try {
            runner.destroy();
            assertTrue("OperationRunner workers did not finish", finished.tryAcquire(submitted, 20, TimeUnit.SECONDS));
        } finally {
            undo.close();
        }
    }

    static JiraCustomScheduledJobCommand custom(String id, String name, String userKey, String cron, String script) {
        JiraCustomScheduledJobCommand job = new JiraCustomScheduledJobCommand();
        job.setId(id);
        job.setNotes(name);
        job.setUserId(userKey);
        job.setCronExpression(cron);
        ScriptConfiguration config = new ScriptConfiguration();
        config.setScript(script);
        job.setScriptConfig(config);
        return job;
    }

    ScheduledJobFixture add(AbstractScheduledJobCommand job) {
        stored.put(job.getId(), job);
        return this;
    }

    public abstract static class StoredCommand {
        private String id = UUID.randomUUID().toString();
        private Integer version = 0;

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public Integer getVersion() { return version; }
        public void setVersion(Integer version) { this.version = version; }
    }

    public abstract static class AbstractConfiguredItem extends StoredCommand {
        private String ownedBy;

        public String getOwnedBy() { return ownedBy; }
        public void setOwnedBy(String ownedBy) { this.ownedBy = ownedBy; }
    }

    /** {@code DAILY_WINDOW} stands for a schedule type of an SR version Control does not know. */
    public enum ScheduleType { CRON_EXPRESSION, INTERVAL, DAILY_WINDOW }

    /** An SR setter with a compatible signature that does not do exactly what it is asked to. */
    enum SetterFault { NONE, IGNORES_NAME, TOUCHES_NEIGHBOUR, NORMALIZES_SCRIPT }

    static SetterFault setterFault = SetterFault.NONE;

    public abstract static class AbstractScheduledJobCommand extends AbstractConfiguredItem {
        private String userId, cronExpression, notes;
        private ScheduleType scheduleType = ScheduleType.CRON_EXPRESSION;
        private Date runOnceDate;
        private boolean disabled;
        private Long nextRunTime;

        public String getUserId() { return userId; }
        public void setUserId(String userId) { this.userId = userId; }
        public String getCronExpression() { return cronExpression; }
        public void setCronExpression(String cronExpression) { this.cronExpression = cronExpression; }
        public ScheduleType getScheduleType() { return scheduleType; }
        public void setScheduleType(ScheduleType scheduleType) { this.scheduleType = scheduleType; }
        public String getNotes() { return notes; }
        public void setNotes(String notes) {
            if (setterFault == SetterFault.IGNORES_NAME) return;
            this.notes = notes;
            if (setterFault == SetterFault.TOUCHES_NEIGHBOUR) setOwnedBy("touched");
        }
        public Date getRunOnceDate() { return runOnceDate; }
        public void setRunOnceDate(Date runOnceDate) { this.runOnceDate = runOnceDate; }
        public boolean getDisabled() { return disabled; }
        public void setDisabled(boolean disabled) { this.disabled = disabled; }
        public Long getNextRunTime() { return nextRunTime; }
        public void setNextRunTime(Long nextRunTime) { this.nextRunTime = nextRunTime; }

        abstract AbstractScheduledJobCommand empty();

        AbstractScheduledJobCommand copy() {
            AbstractScheduledJobCommand copy = empty();
            copy.setId(getId());
            copy.setVersion(getVersion());
            copy.setOwnedBy(getOwnedBy());
            copy.setUserId(userId);
            copy.setCronExpression(cronExpression);
            copy.setScheduleType(scheduleType);
            copy.notes = notes;
            copy.setRunOnceDate(runOnceDate == null ? null : new Date(runOnceDate.getTime()));
            copy.setDisabled(disabled);
            copy.setNextRunTime(nextRunTime);
            return copy;
        }

        List<Object> state() {
            return java.util.Arrays.asList(getId(), getOwnedBy(), userId, cronExpression, scheduleType, notes,
                    runOnceDate, disabled);
        }
    }

    public abstract static class AbstractCustomScheduledJobCommand extends AbstractScheduledJobCommand {
        private ScriptConfiguration scriptConfig;

        public ScriptConfiguration getScriptConfig() { return scriptConfig; }
        public void setScriptConfig(ScriptConfiguration scriptConfig) { this.scriptConfig = scriptConfig; }

        @Override
        AbstractScheduledJobCommand copy() {
            AbstractCustomScheduledJobCommand copy = (AbstractCustomScheduledJobCommand) super.copy();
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

    public static final class JiraCustomScheduledJobCommand extends AbstractCustomScheduledJobCommand {
        @Override
        AbstractScheduledJobCommand empty() { return new JiraCustomScheduledJobCommand(); }
    }

    public static final class EscalationServiceCommand extends AbstractScheduledJobCommand {
        @Override
        AbstractScheduledJobCommand empty() { return new EscalationServiceCommand(); }
    }

    public static final class IssueArchivingCommand extends AbstractScheduledJobCommand {
        @Override
        AbstractScheduledJobCommand empty() { return new IssueArchivingCommand(); }
    }

    public abstract static class AbstractScriptConfiguration {
        private String script, scriptPath;
        private Map<String, Object> parameters = new LinkedHashMap<>();
        private boolean secure;

        public String getScript() { return script; }
        public void setScript(String script) {
            this.script = setterFault == SetterFault.NORMALIZES_SCRIPT ? script.trim() : script;
        }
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

    public static final class ScriptConfiguration extends AbstractScriptConfiguration {
        ScriptConfiguration copy() {
            ScriptConfiguration copy = new ScriptConfiguration();
            ((AbstractScriptConfiguration) copy).script = getScript();
            copy.setScriptPath(getScriptPath());
            copy.setParameters(getParameters() == null ? null : new LinkedHashMap<>(getParameters()));
            copy.setSecure(getSecure());
            return copy;
        }
    }

    public interface NextRunCalculator {
        Date getNextRunTime(AbstractScheduledJobCommand command);
    }

    public static final class CronSyntaxException extends Exception {
        CronSyntaxException() { super(BehaviourFixture.PRIVATE_MARKER); }
    }

    public static final class CronExpressionHelper {
        private final ScheduledJobFixture fixture;

        CronExpressionHelper(ScheduledJobFixture fixture) {
            this.fixture = fixture;
        }

        public void validate(String expression) throws CronSyntaxException {
            int fields = expression.split("\\s+").length;
            if (fields < 6 || fields > 7) throw new CronSyntaxException();
        }

        public String getDescription(String expression) {
            if (fixture.failDescription) throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
            return "described " + expression;
        }
    }

    /** Like SR: copies in and out, refuses a stale version, bumps the version of the passed object, returns nothing. */
    public static final class ScheduledScriptJobManager {
        private final ScheduledJobFixture fixture;

        ScheduledScriptJobManager(ScheduledJobFixture fixture) {
            this.fixture = fixture;
        }

        public List<AbstractScheduledJobCommand> load() {
            fixture.reads++;
            if (fixture.failLoad) throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
            List<AbstractScheduledJobCommand> all = new ArrayList<>();
            fixture.stored.values().forEach(job -> all.add(job.copy()));
            return all;
        }

        public AbstractScheduledJobCommand get(String id) {
            fixture.reads++;
            if (fixture.failReadAfterWrite && fixture.writes > 0) {
                throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
            }
            AbstractScheduledJobCommand job = fixture.stored.get(id);
            return job == null ? null : job.copy();
        }

        public AbstractScheduledJobCommand addOrUpdate(AbstractScheduledJobCommand value) {
            fixture.writes++;
            if (fixture.beforeWrite != null) fixture.beforeWrite.run();
            if (fixture.failBeforeWrite) throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
            AbstractScheduledJobCommand current = fixture.stored.get(value.getId());
            if (current != null) {
                if (!Objects.equals(current.getVersion(), value.getVersion())) {
                    throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
                }
                value.setVersion(current.getVersion() + 1);
            }
            fixture.stored.put(value.getId(), value.copy());
            if (fixture.failAfterWrite) {
                if (fixture.afterWrite != null) fixture.afterWrite.run();
                throw new IllegalStateException(BehaviourFixture.PRIVATE_MARKER);
            }
            return null;
        }
    }
}
