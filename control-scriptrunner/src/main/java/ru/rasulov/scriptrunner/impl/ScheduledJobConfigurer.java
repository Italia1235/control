package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.api.exception.ServiceException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.tools.ToolArguments;
import ru.rasulov.common.impl.undo.ChangeJournal;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ScriptKind;
import ru.rasulov.scriptrunner.impl.ScheduledJobSource.Job;
import ru.rasulov.scriptrunner.impl.ScheduledJobSource.Stored;
import ru.rasulov.scriptrunner.impl.ScheduledJobSource.WriteSession;
import ru.rasulov.scriptrunner.impl.ScheduledJobTools.ScheduleKind;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static ru.rasulov.scriptrunner.impl.ScriptPreview.entry;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.maskedWarning;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.restore;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.syntaxError;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.trim;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.unverifiedVersion;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.warning;

/**
 * Preview and confirmed apply of configure_scheduled_job. One apply makes at most one {@code addOrUpdate} call, never
 * retries or compensates, never runs a job, and its result carries no code.
 */
final class ScheduledJobConfigurer {
    static final String OPERATION = "configure_scheduled_job";
    private static final String LOCK_NAME = "ru.rasulov.control.configure-scheduled-job";
    private static final int MAX_NAME = 255;
    private static final int MAX_USERNAME = 256;
    private static final int MAX_CRON = 255;
    private static final int MAX_SCRIPT = 50_000;
    private static final Pattern SINGLE_SECOND = Pattern.compile("[0-9]+");
    private static final String[] CRON_FIELDS =
            {"seconds", "minutes", "hours", "day of month", "month", "day of week", "year"};
    private static final String ZONE = " (time zone: default of the Jira scheduler)";

    private final AdministratorGuard guard;
    private final ScheduledJobSource source;
    private final UserManager users;
    private final NamedLock locks;
    private final PreviewPlanExecutor executor;
    private final ActionPlanCodec codec;
    private final ChangeJournal journal;

    ScheduledJobConfigurer(AdministratorGuard guard, ScheduledJobSource source, UserManager users, NamedLock locks,
                           PreviewPlanExecutor executor, ActionPlanCodec codec, ChangeJournal journal) {
        this.guard = guard;
        this.source = source;
        this.users = users;
        this.locks = locks;
        this.executor = executor;
        this.codec = codec;
        this.journal = journal;
    }

    Object configure(JsonNode args) {
        ApplicationUser actor = guard.requireAdministrator();
        BehaviourTools.rejectNulls(args);
        JsonNode dryRun = args.get("dryRun");
        if (dryRun == null || !dryRun.isBoolean()) throw new InvalidRequestException("The argument 'dryRun' must be a boolean.");
        if (!dryRun.booleanValue()) {
            ToolArguments.allowOnly(args, "dryRun", "planId");
            String planId = text(args, "planId");
            if (planId == null || planId.isBlank()) throw new InvalidRequestException("The argument 'planId' is required.");
            return apply(actor, planId);
        }
        Request request = parse(args);
        Plan plan = plan(request, source.openWrite());
        if (!plan.writable()) return previewResponse(plan, null, null);
        return executor.issue(OPERATION, actor.getKey(), args, plan.fingerprint(),
                (planId, expiresAt) -> previewResponse(plan, planId, expiresAt));
    }

    // ---- input ----

    /** A validated preview request; a {@code null} field was not passed. */
    private record Request(String id, String name, String username, String cron, String script, Boolean enabled) { }

    private static Request parse(JsonNode args) {
        ToolArguments.allowOnly(args, "dryRun", "id", "name", "username", "cronExpression", "script", "enabled");
        String id = text(args, "id");
        if (id != null && id.isBlank()) throw new InvalidRequestException("The argument 'id' cannot be blank.");
        String name = trimmed(args, "name", MAX_NAME);
        String username = trimmed(args, "username", MAX_USERNAME);
        String cron = trimmed(args, "cronExpression", MAX_CRON);
        String script = text(args, "script");
        if (script != null && (script.isBlank() || script.length() > MAX_SCRIPT)) {
            throw new InvalidRequestException("The argument 'script' must have 1 to 50000 characters.");
        }
        JsonNode enabled = args.get("enabled");
        if (enabled != null && !enabled.isBoolean()) {
            throw new InvalidRequestException("The argument 'enabled' must be a boolean.");
        }
        if (id == null && (name == null || username == null || cron == null || script == null)) {
            throw new InvalidRequestException("A new job needs name, username, cronExpression and script.");
        }
        if (id != null && name == null && username == null && cron == null && script == null && enabled == null) {
            throw new InvalidRequestException("Pass at least one field to change.");
        }
        return new Request(id, name, username, cron, script, enabled == null ? null : enabled.booleanValue());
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

    // ---- planning ----

    private enum Status { WOULD_CREATE, WOULD_UPDATE, UNCHANGED, NOT_FOUND, BLOCKED }

    private record Plan(Status status, WriteSession session, Stored current, Job target, List<String> changes,
                        List<Map<String, Object>> conflicts, List<Map<String, Object>> warnings, String fingerprint) {
        boolean writable() {
            return status == Status.WOULD_CREATE || status == Status.WOULD_UPDATE;
        }
    }

    private Plan plan(Request request, WriteSession session) {
        Stored stored = request.id() == null ? null : session.read.fetch(request.id());
        List<Map<String, Object>> conflicts = new ArrayList<>();
        List<Map<String, Object>> warnings = new ArrayList<>();
        if (!session.read.verifiedFormat()) warnings.add(unverifiedVersion(session.read.version()));
        warnings.add(warning("SERVER_CODE", "Job code runs on the Jira server without a sandbox, with the permissions "
                + "of the shown user; its effects can repeat on every launch of the schedule. Disabling the job does not "
                + "revert what has already been done, and there is no undo."));
        if (request.id() != null && stored == null) {
            return new Plan(Status.NOT_FOUND, session, null, null, List.of(), conflicts, warnings, null);
        }
        Job current = stored == null ? null : stored.job();
        if (current != null
                && (current.scriptKind() == ScriptKind.FILE || current.scriptKind() == ScriptKind.UNKNOWN)) {
            warnings.add(warning("UNINSPECTED_CODE", "The code of this job is in a file or is hidden: its source was "
                    + "not inspected and is not shown. Check the original before confirming."));
        }
        if (current != null && !current.custom()) {
            Map<String, Object> conflict = entry("UNSUPPORTED_KIND");
            conflict.put("jobKind", current.kind());
            conflicts.add(conflict);
            return new Plan(Status.BLOCKED, session, stored, current, List.of(), conflicts, warnings, null);
        }

        // Input is trimmed: text that differs from the stored one only by outer spaces is not a change, so the target
        // keeps the stored text, which no setter will touch.
        boolean renamed = current == null || request.name() != null && !request.name().equals(trim(current.name()));
        String name = renamed ? request.name() : current.name();
        if (renamed) nameConflict(name, current, session, conflicts);

        boolean disabled = request.enabled() == null ? current != null && current.disabled() : !request.enabled();
        boolean enabling = !disabled && (current == null || current.disabled());
        if (current != null && !preservable(current)) conflicts.add(entry("UNSUPPORTED_SCHEDULE"));

        // The user must exist for a new binding and for a job that stays or becomes enabled; disabling never needs it.
        ApplicationUser user = null;
        if (request.username() != null) user = activeUser(users.getUserByName(request.username()), conflicts);
        else if (!disabled) {
            user = activeUser(current.userKey() == null ? null : users.getUserByKey(current.userKey()), conflicts);
        }
        String userKey = request.username() != null && user != null ? user.getKey()
                : current == null ? null : current.userKey();

        String cron = current == null ? null : current.cronExpression();
        boolean cronChanged = request.cron() != null && !request.cron().equals(trim(cron));
        Long once = current == null ? null : current.runOnceDate();
        if (cronChanged) {
            if (current != null && ScheduledJobTools.scheduleKind(current) == ScheduleKind.ONCE) {
                conflicts.add(entry("UNSUPPORTED_SCHEDULE"));
                cronChanged = false;
            } else {
                cron = request.cron();
                if (ScheduledJobTools.minutes(cron) != null || !session.validCron(cron)) {
                    conflicts.add(entry("INVALID_CRON"));
                }
            }
        } else if (enabling) {
            if (once != null && once <= System.currentTimeMillis()) {
                if (preservable(current)) conflicts.add(entry("UNSUPPORTED_SCHEDULE"));
            } else if (current != null && ScheduledJobTools.scheduleKind(current) == ScheduleKind.CRON
                    && !session.validCron(cron)) {
                conflicts.add(entry("INVALID_CRON"));
            }
        }

        String script = current == null ? null : current.script();
        ScriptKind scriptKind = current == null ? ScriptKind.NONE : current.scriptKind();
        boolean scriptChanged = false;
        boolean checkable = true;
        if (request.script() != null) {
            if (scriptKind == ScriptKind.FILE || scriptKind == ScriptKind.UNKNOWN) {
                conflicts.add(entry("SCRIPT_NOT_EDITABLE"));
            } else {
                ScriptPreview.Restored restored = restore(request.script(), script);
                String next = restored.code();
                if (next == null) {
                    Map<String, Object> conflict = entry("REDACTED_NOT_RESTORABLE");
                    conflict.put("line", restored.line());
                    conflicts.add(conflict);
                    next = request.script();
                    checkable = false;
                }
                scriptChanged = !next.equals(script);
                if (scriptChanged) {
                    script = next;
                    scriptKind = ScriptKind.INLINE;
                }
            }
        }
        if (checkable && scriptKind == ScriptKind.INLINE && (scriptChanged || enabling)) {
            ListenerSyntax.Problem problem = session.checkSyntax(script);
            if (problem != null) conflicts.add(syntaxError(problem));
        }
        if (enabling && scriptKind == ScriptKind.NONE) conflicts.add(entry("SCRIPT_MISSING"));

        List<String> changes = new ArrayList<>();
        if (renamed) changes.add("name");
        if (current == null || !Objects.equals(userKey, current.userKey())) changes.add("username");
        if (current == null || cronChanged) changes.add("cronExpression");
        if (scriptChanged) changes.add("script");
        if (current == null || disabled != current.disabled()) changes.add("enabled");

        // A new SR command has the CRON_EXPRESSION schedule type and version 0.
        Job target = new Job(request.id(), current == null ? 0 : current.version(), name, true, "CUSTOM", disabled,
                userKey, current == null ? "CRON_EXPRESSION" : current.scheduleType(), cron, once,
                current == null ? null : current.ownedBy(), scriptKind, current != null && current.secure(), script,
                current == null ? null : current.scriptPath(), current == null ? null : current.parameters());

        if (ScheduledJobTools.scheduleKind(target) == ScheduleKind.CRON
                && !SINGLE_SECOND.matcher(cron.split("\\s+", 2)[0]).matches()) {
            warnings.add(warning("FREQUENT_SCHEDULE", "The seconds field of the cron expression allows several launches "
                    + "within a minute: check the load and whether one run can overlap the next."));
        }
        if (scriptKind == ScriptKind.INLINE) maskedWarning(script, warnings);

        Status status = !conflicts.isEmpty() ? Status.BLOCKED
                : changes.isEmpty() ? Status.UNCHANGED
                : current == null ? Status.WOULD_CREATE : Status.WOULD_UPDATE;
        String fingerprint = status == Status.WOULD_CREATE || status == Status.WOULD_UPDATE
                ? codec.fingerprint(Arrays.asList(session.read.version(),
                        current == null ? null : Arrays.asList(current.version(), state(current)),
                        state(target), boundUser(userKey)))
                : null;
        return new Plan(status, session, stored, target, changes, conflicts, warnings, fingerprint);
    }

    /**
     * The user the job will be bound to, as the preview shows it; resolved even when the request does not name one and
     * the user is not required, for example when disabling.
     */
    private List<Object> boundUser(String userKey) {
        ApplicationUser user = userKey == null ? null : users.getUserByKey(userKey);
        return user == null ? null : Arrays.asList(user.getKey(), user.getName(), user.isActive());
    }

    private static void nameConflict(String name, Job current, WriteSession session,
                                     List<Map<String, Object>> conflicts) {
        for (Stored other : session.read.load()) {
            Job job = other.job();
            if (name.equalsIgnoreCase(trim(job.name())) && (current == null || !job.id().equals(current.id()))) {
                Map<String, Object> conflict = entry("NAME_EXISTS");
                conflict.put("jobId", job.id());
                conflicts.add(conflict);
                return;
            }
        }
    }

    private static ApplicationUser activeUser(ApplicationUser user, List<Map<String, Object>> conflicts) {
        if (user == null) conflicts.add(entry("UNKNOWN_USER"));
        else if (!user.isActive()) conflicts.add(entry("INACTIVE_USER"));
        else return user;
        return null;
    }

    /**
     * A write keeps the schedule only if SR's representation is complete: a date with the run-once type, or an
     * expression without either.
     */
    private static boolean preservable(Job job) {
        return job.runOnceDate() != null ? "INTERVAL".equals(job.scheduleType())
                : "CRON_EXPRESSION".equals(job.scheduleType())
                && job.cronExpression() != null && !job.cronExpression().isBlank();
    }

    /** The persisted fields except the version; {@code nextRunTime} moves by itself and is not part of the state. */
    private static List<Object> state(Job job) {
        return Arrays.asList(job.id(), job.name(), job.kind(), job.disabled(), job.userKey(), job.scheduleType(),
                job.cronExpression(), job.runOnceDate(), job.ownedBy(), job.scriptKind(), job.secure(), job.script(),
                job.scriptPath(), job.parameters() == null ? Map.of() : canonical(job.parameters()));
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), canonical(item)));
            return sorted;
        }
        if (value instanceof Collection<?> items) return items.stream().map(ScheduledJobConfigurer::canonical).toList();
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) return value;
        return String.valueOf(value);
    }

    // ---- preview ----

    private Map<String, Object> previewResponse(Plan plan, String planId, Long expiresAt) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", plan.status().name());
        response.put("dryRun", true);
        if (planId != null) {
            response.put("planId", planId);
            response.put("planExpiresAt", expiresAt);
        }
        response.put("scriptRunnerVersion", plan.session().read.version());
        response.put("verifiedFormat", plan.session().read.verifiedFormat());
        ObjectNode before = null;
        ObjectNode after = null;
        if (plan.target() != null) {
            if (plan.current() != null) {
                before = side(plan.session(), plan.current().job(), plan.session().read.nextRunTime(plan.current()));
            }
            after = side(plan.session(), plan.target(), null);
            // SR assigns the ID of a new job, whose version is 0; a write increments the version of an existing one.
            if (plan.current() == null) after.remove("id");
            else if (plan.status() == Status.WOULD_UPDATE) after.put("version", plan.target().version() + 1);
        }
        // An explicit JSON null: a creation has no "before".
        response.put("before", before == null ? NullNode.instance : before);
        response.put("after", after == null ? NullNode.instance : after);
        response.put("changes", plan.changes());
        response.put("conflicts", plan.conflicts());
        response.put("warnings", plan.warnings());
        return response;
    }

    private ObjectNode side(WriteSession session, Job job, Long nextRunTime) {
        ObjectNode side = ScheduledJobTools.row(job, ScheduledJobTools.username(users, job.userKey()), nextRunTime, true);
        side.put("scheduleDescription", describe(session, job));
        return side;
    }

    private static String describe(WriteSession session, Job job) {
        return switch (ScheduledJobTools.scheduleKind(job)) {
            case CRON -> {
                String described = session.describeCron(job.cronExpression());
                if (described == null) described = fields(job.cronExpression());
                yield described == null ? null : described + ZONE;
            }
            case INTERVAL -> "every " + job.cronExpression() + " minutes";
            case ONCE -> job.runOnceDate() == null ? null : "once at " + Instant.ofEpochMilli(job.runOnceDate());
            case UNKNOWN -> null;
        };
    }

    /** The exact expression with its field names; {@code null} if it does not have a cron number of fields. */
    private static String fields(String expression) {
        String[] parts = expression.trim().split("\\s+");
        if (parts.length < 6 || parts.length > CRON_FIELDS.length) return null;
        StringBuilder text = new StringBuilder("cron ");
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) text.append(", ");
            text.append(CRON_FIELDS[i]).append('=').append(parts[i]);
        }
        return text.toString();
    }

    // ---- apply ----

    private Map<String, Object> apply(ApplicationUser actor, String planId) {
        return journal.execute(OPERATION, actor.getKey(), () ->
                locks.run(LOCK_NAME, "ScriptRunner Jobs", () ->
                        executor.apply(OPERATION, actor.getKey(), planId, ObjectNode.class, ScheduledJobConfigurer::stale,
                                this::replan, plan -> plan != null && plan.writable(), Plan::fingerprint, this::write)));
    }

    /** {@code null} if the saved request can no longer be planned. */
    private Plan replan(ObjectNode saved) {
        try {
            return plan(parse(saved), source.openWrite());
        } catch (ServiceException unavailable) {
            return null;
        }
    }

    private Map<String, Object> write(Plan plan) {
        WriteSession session = plan.session();
        WriteSession.Pending pending = session.prepare(plan.current(), plan.target(), plan.changes());
        // prepare() mutates the fetched object; keep the previous state from the detached record.
        Job previous = plan.current() == null ? null : plan.current().job();
        // The confirmed state, with the ID SR gave a new job. Only exactly this may be saved and reported as stored.
        Job intended = previous == null ? plan.target().withId(pending.job().id()) : plan.target();
        if (pending.job().version() != intended.version() || !state(pending.job()).equals(state(intended))) {
            return refused(plan, intended);
        }
        boolean saved = pending.save();

        Stored actual = null;
        boolean read = true;
        try {
            actual = session.read.fetch(intended.id());
        } catch (ServiceException unreadable) {
            read = false;
        }
        Job found = actual == null ? null : actual.job();

        boolean create = previous == null;
        String status;
        String errorCode = null;
        String message = null;
        if (found != null && found.version() == (create ? 0 : previous.version() + 1)
                && state(found).equals(state(intended))) {
            if (saved) {
                status = create ? "CREATED" : "UPDATED";
            } else {
                status = "PARTIAL";
                errorCode = "ACTIVATION_UNCONFIRMED";
                message = "The job is stored, but ScriptRunner may not have rescheduled its jobs. "
                        + "Read it by jobId with get_scheduled_jobs.";
            }
        } else if (!saved && read && (create ? found == null
                : found != null && found.version() == previous.version() && state(found).equals(state(previous)))) {
            status = "FAILED";
            errorCode = "WRITE_REJECTED";
            message = "ScriptRunner rejected the write; reading back found the previous state.";
        } else {
            status = "UNKNOWN";
            errorCode = "WRITE_UNKNOWN";
            message = "The outcome of the write could not be confirmed. Read the job by jobId with "
                    + "get_scheduled_jobs before any further change.";
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", status);
        response.put("dryRun", false);
        response.put("jobId", intended.id());
        response.put("name", found == null ? intended.name() : found.name());
        if (found != null) {
            response.put("enabled", !found.disabled());
            response.put("version", found.version());
            response.put("nextRunTime", session.read.nextRunTime(actual));
        }
        response.put("changes", plan.changes());
        if (errorCode != null) {
            response.put("errorCode", errorCode);
            response.put("message", message);
        }
        return response;
    }

    private static Map<String, Object> refused(Plan plan, Job intended) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "FAILED");
        response.put("dryRun", false);
        if (plan.current() != null) response.put("jobId", intended.id());
        response.put("name", intended.name());
        response.put("changes", plan.changes());
        response.put("errorCode", "WRITE_REJECTED");
        response.put("message", "ScriptRunner prepared a command that differs from the confirmed state; "
                + "nothing was written.");
        return response;
    }

    private static Map<String, Object> stale() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "FAILED");
        response.put("dryRun", false);
        response.put("errorCode", "PREVIEW_STALE");
        response.put("message", "The preview is missing, expired or consumed, belongs to another administrator, or the "
                + "job or its dependencies changed. Build a fresh preview and obtain new confirmation.");
        return response;
    }
}
