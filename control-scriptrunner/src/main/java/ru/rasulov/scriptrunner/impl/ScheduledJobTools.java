package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.ScriptRedaction;
import ru.rasulov.common.impl.tools.ToolArguments;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.common.impl.tools.ToolProvider;
import ru.rasulov.common.impl.undo.ChangeJournal;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ScriptKind;
import ru.rasulov.scriptrunner.impl.ScheduledJobSource.Job;
import ru.rasulov.scriptrunner.impl.ScheduledJobSource.Session;
import ru.rasulov.scriptrunner.impl.ScheduledJobSource.Stored;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.List;
import java.util.Map;

/** Administrator-only reading and configuring of ScriptRunner Jobs. */
@Named
public final class ScheduledJobTools implements ToolProvider {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 50;

    enum ScheduleKind { CRON, INTERVAL, ONCE, UNKNOWN }

    private final AdministratorGuard guard;
    private final ScheduledJobSource source;
    private final UserManager users;
    private final ScheduledJobConfigurer configurer;

    @Inject
    public ScheduledJobTools(AdministratorGuard guard, @ComponentImport PluginAccessor plugins,
                             @ComponentImport UserManager users, NamedLock locks, PreviewPlanExecutor executor,
                             ActionPlanCodec codec, ChangeJournal journal) {
        this.guard = guard;
        this.source = new ScheduledJobSource(plugins);
        this.users = users;
        this.configurer = new ScheduledJobConfigurer(guard, source, users, locks, executor, codec, journal);
    }

    @Override
    public Map<String, ToolCall> tools() {
        return Map.of("get_scheduled_jobs", this::read, ScheduledJobConfigurer.OPERATION, configurer::configure);
    }

    private ObjectNode read(JsonNode args) {
        guard.requireAdministrator();
        ToolArguments.allowOnly(args, "id", "offset", "limit");
        BehaviourTools.rejectNulls(args);
        String id = ToolArguments.optionalText(args, "id");
        if (id != null && (id.isBlank() || args.has("offset") || args.has("limit"))) {
            throw new InvalidRequestException("Pass either a non-blank id, or offset and limit.");
        }
        int offset = BehaviourTools.boundedInt(args, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = id != null ? 1 : BehaviourTools.boundedInt(args, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);

        Session session = source.open();
        List<Stored> all = session.load();
        List<Stored> matching = id == null ? all
                : all.stream().filter(stored -> stored.job().id().equals(id)).toList();
        if (id != null && matching.isEmpty()) {
            throw new InvalidRequestException("No ScriptRunner job has this id. Read the list with get_scheduled_jobs.");
        }
        int total = matching.size();
        int from = Math.min(offset, total);
        int to = from + Math.min(limit, total - from);

        ObjectNode result = JSON.objectNode();
        result.put("scriptRunnerVersion", session.version());
        result.put("verifiedFormat", session.verifiedFormat());
        result.put("total", total);
        result.put("offset", offset);
        result.put("limit", limit);
        if (to < total) result.put("nextOffset", to);
        else result.putNull("nextOffset");
        ArrayNode rows = result.putArray("jobs");
        for (Stored stored : matching.subList(from, to)) {
            rows.add(row(stored.job(), username(users, stored.job().userKey()), session.nextRunTime(stored), id != null));
        }
        return result;
    }

    static String username(UserManager users, String key) {
        ApplicationUser user = key == null ? null : users.getUserByKey(key);
        return user == null ? null : user.getName();
    }

    /**
     * A job with a run-once date or with the {@code INTERVAL} type runs once; with the {@code CRON_EXPRESSION} type a
     * whole number is an interval in minutes. Any other type is not known.
     */
    static ScheduleKind scheduleKind(Job job) {
        if (job.runOnceDate() != null || "INTERVAL".equals(job.scheduleType())) return ScheduleKind.ONCE;
        if (!"CRON_EXPRESSION".equals(job.scheduleType())) return ScheduleKind.UNKNOWN;
        if (minutes(job.cronExpression()) != null) return ScheduleKind.INTERVAL;
        return job.cronExpression() == null || job.cronExpression().isBlank() ? ScheduleKind.UNKNOWN : ScheduleKind.CRON;
    }

    static Integer minutes(String expression) {
        if (expression == null) return null;
        try {
            return Integer.valueOf(expression);
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    static ObjectNode row(Job job, String username, Long nextRunTime, boolean withCode) {
        ObjectNode row = JSON.objectNode();
        row.put("id", job.id());
        row.put("version", job.version());
        row.put("name", job.name());
        row.put("kind", job.kind());
        row.put("editable", job.custom());
        row.put("enabled", !job.disabled());
        row.put("username", username);
        row.put("userKey", job.userKey());
        row.put("scheduleType", scheduleKind(job).name());
        row.put("cronExpression", job.cronExpression());
        row.put("runOnceDate", job.runOnceDate());
        row.put("nextRunTime", nextRunTime);
        if (job.custom()) row.set("script", script(job, withCode));
        return row;
    }

    private static ObjectNode script(Job job, boolean withCode) {
        ObjectNode script = JSON.objectNode();
        script.put("kind", job.scriptKind().name());
        boolean inline = job.scriptKind() == ScriptKind.INLINE;
        var safe = inline ? ScriptRedaction.redactValue(job.script()) : null;
        script.put("chars", inline ? job.script().length() : 0);
        script.put("redacted", inline && safe.redacted());
        if (inline && withCode) script.put("text", safe.text());
        if (job.scriptKind() == ScriptKind.FILE) script.put("scriptPath", job.scriptPath());
        return script;
    }
}
