package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.event.type.EventType;
import com.atlassian.jira.event.type.EventTypeManager;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.user.ApplicationUser;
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
import ru.rasulov.scriptrunner.impl.ListenerSource.Listener;
import ru.rasulov.scriptrunner.impl.ListenerSource.WriteSession.Pending;
import ru.rasulov.scriptrunner.impl.ListenerSource.Stored;
import ru.rasulov.scriptrunner.impl.ListenerSource.WriteSession;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static ru.rasulov.scriptrunner.impl.ScriptPreview.entry;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.maskedWarning;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.restore;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.syntaxError;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.trim;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.unverifiedVersion;
import static ru.rasulov.scriptrunner.impl.ScriptPreview.warning;

/**
 * Preview and confirmed apply of configure_listener. One apply makes at most one {@code addOrUpdate} call, never retries
 * or compensates, and its result carries no code.
 */
final class ListenerConfigurer {
    static final String OPERATION = "configure_listener";
    private static final String LOCK_NAME = "ru.rasulov.control.configure-listener";
    private static final int MAX_NAME = 255;
    private static final int MAX_SCRIPT = 50_000;
    private static final Pattern EVENT_ID = Pattern.compile("[1-9][0-9]{0,9}");

    private final AdministratorGuard guard;
    private final ListenerSource source;
    private final EventTypeManager eventTypes;
    private final ProjectManager projects;
    private final NamedLock locks;
    private final PreviewPlanExecutor executor;
    private final ActionPlanCodec codec;
    private final ChangeJournal journal;

    ListenerConfigurer(AdministratorGuard guard, ListenerSource source, EventTypeManager eventTypes,
                       ProjectManager projects, NamedLock locks, PreviewPlanExecutor executor, ActionPlanCodec codec,
                       ChangeJournal journal) {
        this.guard = guard;
        this.source = source;
        this.eventTypes = eventTypes;
        this.projects = projects;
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

    /** A validated preview request; a {@code null} field was not passed. {@code projects} is {@code [""]} for all. */
    private record Request(String id, String name, String script, List<String> events, List<String> projects,
                           Boolean enabled) { }

    private static Request parse(JsonNode args) {
        ToolArguments.allowOnly(args, "dryRun", "id", "name", "script", "events", "projects", "allProjects", "enabled");
        String id = text(args, "id");
        if (id != null && id.isBlank()) throw new InvalidRequestException("The argument 'id' cannot be blank.");
        String name = text(args, "name");
        if (name != null) {
            name = name.trim();
            if (name.isEmpty() || name.length() > MAX_NAME) {
                throw new InvalidRequestException("The argument 'name' must have 1 to 255 characters.");
            }
        }
        String script = text(args, "script");
        if (script != null && (script.isBlank() || script.length() > MAX_SCRIPT)) {
            throw new InvalidRequestException("The argument 'script' must have 1 to 50000 characters.");
        }
        List<String> events = strings(args, "events");
        List<String> projects = strings(args, "projects");
        JsonNode all = args.get("allProjects");
        if (all != null) {
            if (!all.isBoolean() || !all.booleanValue()) {
                throw new InvalidRequestException("The argument 'allProjects' can only be true.");
            }
            if (projects != null) throw new InvalidRequestException("Pass either projects or allProjects, not both.");
            projects = List.of("");
        }
        JsonNode enabled = args.get("enabled");
        if (enabled != null && !enabled.isBoolean()) {
            throw new InvalidRequestException("The argument 'enabled' must be a boolean.");
        }
        if (id == null && (name == null || script == null || events == null || projects == null)) {
            throw new InvalidRequestException(
                    "A new listener needs name, script, events, and either projects or allProjects.");
        }
        return new Request(id, name, script, events, projects, enabled == null ? null : enabled.booleanValue());
    }

    private static String text(JsonNode args, String field) {
        JsonNode value = args.get(field);
        if (value == null) return null;
        if (!value.isTextual()) throw new InvalidRequestException("The argument '" + field + "' must be a string.");
        return value.textValue();
    }

    private static List<String> strings(JsonNode args, String field) {
        JsonNode value = args.get(field);
        if (value == null) return null;
        List<String> values = new ArrayList<>(value.size());
        Set<String> seen = new HashSet<>();
        if (value.isArray()) {
            for (JsonNode item : value) {
                if (!item.isTextual() || item.textValue().isBlank()
                        || !seen.add(item.textValue().toLowerCase(java.util.Locale.ROOT))) break;
                values.add(item.textValue());
            }
        }
        if (values.isEmpty() || values.size() != value.size()) {
            throw new InvalidRequestException(
                    "The argument '" + field + "' must be a non-empty array of distinct non-blank strings.");
        }
        return values;
    }

    // ---- planning ----

    private enum Status { WOULD_CREATE, WOULD_UPDATE, UNCHANGED, NOT_FOUND, BLOCKED }

    private record Plan(Status status, WriteSession session, Stored current, Listener target, List<String> changes,
                        List<Map<String, Object>> conflicts, List<Map<String, Object>> warnings, String fingerprint) {
        boolean writable() {
            return status == Status.WOULD_CREATE || status == Status.WOULD_UPDATE;
        }
    }

    private Plan plan(Request request, WriteSession session) {
        Stored stored = request.id() == null ? null : session.fetch(request.id());
        List<Map<String, Object>> conflicts = new ArrayList<>();
        List<Map<String, Object>> warnings = new ArrayList<>();
        if (!session.verifiedFormat()) {
            warnings.add(unverifiedVersion(session.version()));
        }
        warnings.add(warning("SERVER_CODE",
                "Listener code runs on the Jira server without a sandbox; there is no undo."));
        if (request.id() != null && stored == null) {
            return new Plan(Status.NOT_FOUND, session, null, null, List.of(), conflicts, warnings, null);
        }
        Listener current = stored == null ? null : stored.listener();
        if (current != null && !current.custom()) {
            Map<String, Object> conflict = entry("UNSUPPORTED_KIND");
            conflict.put("listenerKind", current.kind());
            conflicts.add(conflict);
        }

        String name = request.name() == null ? current.name() : request.name();
        boolean renamed = current == null || request.name() != null && !name.equals(trim(current.name()));
        if (renamed) {
            for (Listener other : session.load()) {
                if (name.equals(trim(other.name())) && (current == null || !other.id().equals(current.id()))) {
                    Map<String, Object> conflict = entry("NAME_EXISTS");
                    conflict.put("listenerId", other.id());
                    conflicts.add(conflict);
                    break;
                }
            }
        }

        String script = current == null ? null : current.script();
        ScriptKind scriptKind = current == null ? ScriptKind.NONE : current.scriptKind();
        String scriptPath = current == null ? null : current.scriptPath();
        boolean scriptChanged = false;
        if (request.script() != null && (current == null || current.custom())) {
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
                }
                scriptChanged = !next.equals(script);
                if (scriptChanged) {
                    if (restored.code() != null) checkSyntax(session, next, conflicts);
                    script = next;
                    scriptKind = ScriptKind.INLINE;
                }
            }
        }

        List<Object> events = request.events() == null ? current.events() : events(request.events(), session, conflicts);
        List<String> keys = request.projects() == null ? current.projects() : projectKeys(request.projects(), conflicts);
        boolean disabled = request.enabled() == null ? current != null && current.disabled() : !request.enabled();

        List<String> changes = new ArrayList<>();
        if (renamed) changes.add("name");
        if (scriptChanged) changes.add("script");
        if (current == null || !texts(events).equals(texts(current.events()))) changes.add("events");
        if (current == null || !keys.equals(current.projects())) changes.add("projects");
        if (current == null || disabled != current.disabled()) changes.add("enabled");

        Listener target = new Listener(request.id(), current == null ? 0 : current.version(), name,
                current == null || current.custom(), current == null ? "CUSTOM" : current.kind(), disabled, events, keys,
                scriptKind, current != null && current.secure(), script, scriptPath,
                current == null ? null : current.parameters());

        if (keys.contains("")) {
            warnings.add(warning("ALL_PROJECTS", "The listener runs for every project."));
        } else if (!keys.isEmpty() && events.stream().anyMatch(event -> isClassName(event.toString()))) {
            warnings.add(warning("EVENT_WITHOUT_PROJECT",
                    "The project filter does not apply to events that have no project."));
        }
        if (scriptKind == ScriptKind.INLINE) maskedWarning(script, warnings);

        Status status = !conflicts.isEmpty() ? Status.BLOCKED
                : changes.isEmpty() ? Status.UNCHANGED
                : current == null ? Status.WOULD_CREATE : Status.WOULD_UPDATE;
        String fingerprint = status == Status.WOULD_CREATE || status == Status.WOULD_UPDATE
                ? codec.fingerprint(Arrays.asList(session.version(),
                        current == null ? null : state(current), state(target)))
                : null;
        return new Plan(status, session, stored, target, changes, conflicts, warnings, fingerprint);
    }

    private static List<Object> state(Listener listener) {
        return Arrays.asList(listener.id(), listener.version(), listener.name(), listener.kind(), listener.disabled(),
                texts(listener.events()), listener.projects(), listener.scriptKind(), listener.secure(),
                listener.script(), listener.scriptPath(), String.valueOf(listener.parameters()));
    }

    private static void checkSyntax(WriteSession session, String code, List<Map<String, Object>> conflicts) {
        ListenerSyntax.Problem problem = session.checkSyntax(code);
        if (problem != null) conflicts.add(syntaxError(problem));
    }

    /** IDs are stored as {@code Integer}: SR compares them so. A class name is matched against SR's catalog only. */
    private List<Object> events(List<String> requested, WriteSession session, List<Map<String, Object>> conflicts) {
        Set<Long> ids = new HashSet<>();
        for (EventType type : eventTypes.getEventTypes()) ids.add(type.getId());
        Set<String> classNames = null;
        List<Object> events = new ArrayList<>(requested.size());
        for (String event : requested) {
            Object known = null;
            if (EVENT_ID.matcher(event).matches()) {
                long id = Long.parseLong(event);
                if (id <= Integer.MAX_VALUE && ids.contains(id)) known = (int) id;
            } else if (isClassName(event)) {
                if (classNames == null) classNames = session.eventClassNames();
                if (classNames.contains(event)) known = event;
            }
            if (known == null) {
                Map<String, Object> conflict = entry("UNKNOWN_EVENT");
                conflict.put("event", event);
                conflicts.add(conflict);
            }
            events.add(known == null ? event : known);
        }
        return events;
    }

    /** SR treats a stored event starting with "com" or "sr" as a class name. */
    private static boolean isClassName(String event) {
        return event.startsWith("com") || event.startsWith("sr");
    }

    private List<String> projectKeys(List<String> requested, List<Map<String, Object>> conflicts) {
        if (requested.equals(List.of(""))) return requested;
        List<String> keys = new ArrayList<>(requested.size());
        for (String key : requested) {
            Project project = projects.getProjectObjByKeyIgnoreCase(key);
            if (project == null) {
                Map<String, Object> conflict = entry("UNKNOWN_PROJECT");
                conflict.put("project", key);
                conflicts.add(conflict);
            }
            keys.add(project == null ? key : project.getKey());
        }
        return keys;
    }

    private static List<String> texts(List<Object> events) {
        return events.stream().map(Object::toString).toList();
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
        response.put("scriptRunnerVersion", plan.session().version());
        response.put("verifiedFormat", plan.session().verifiedFormat());
        ObjectNode before = null;
        ObjectNode after = null;
        if (plan.target() != null) {
            Map<Long, String> names = new HashMap<>();
            for (EventType type : eventTypes.getEventTypes()) names.put(type.getId(), type.getName());
            if (plan.current() != null) {
                before = ListenerTools.row(plan.current().listener(), names, plan.changes().contains("script"));
            }
            after = ListenerTools.row(plan.target(), names, true);
            after.remove("version");
            if (plan.current() == null) after.remove("id");
        }
        // An explicit JSON null: a creation has no "before".
        response.put("before", before == null ? NullNode.instance : before);
        response.put("after", after == null ? NullNode.instance : after);
        response.put("changes", plan.changes());
        response.put("conflicts", plan.conflicts());
        response.put("warnings", plan.warnings());
        return response;
    }

    // ---- apply ----

    private Map<String, Object> apply(ApplicationUser actor, String planId) {
        return journal.execute(OPERATION, actor.getKey(), () ->
                locks.run(LOCK_NAME, "ScriptRunner Listeners", () ->
                        executor.apply(OPERATION, actor.getKey(), planId, ObjectNode.class, ListenerConfigurer::stale,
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
        Pending pending = session.prepare(plan.current(), plan.target(), plan.changes());
        Listener intended = pending.listener();
        boolean saved = pending.save();

        Listener actual = null;
        boolean read = true;
        try {
            actual = session.get(intended.id());
        } catch (ServiceException unreadable) {
            read = false;
        }

        boolean create = plan.current() == null;
        String status;
        String errorCode = null;
        String message = null;
        if (actual != null && sameState(actual, intended)) {
            if (saved) {
                status = create ? "CREATED" : "UPDATED";
            } else {
                status = "PARTIAL";
                errorCode = "ACTIVATION_UNCONFIRMED";
                message = "The listener is stored, but ScriptRunner may not have refreshed its active listeners. "
                        + "Read it by listenerId with get_listeners.";
            }
        } else if (!saved && read && (create ? actual == null : unchanged(actual, plan.current().listener()))) {
            status = "FAILED";
            errorCode = "WRITE_REJECTED";
            message = "ScriptRunner rejected the write; reading back found the previous state.";
        } else {
            status = "UNKNOWN";
            errorCode = "WRITE_UNKNOWN";
            message = "The outcome of the write could not be confirmed. Read the listener by listenerId with "
                    + "get_listeners before any further change.";
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", status);
        response.put("dryRun", false);
        response.put("listenerId", intended.id());
        response.put("name", actual == null ? intended.name() : actual.name());
        if (actual != null) {
            response.put("enabled", !actual.disabled());
            response.put("version", actual.version());
        }
        response.put("changes", plan.changes());
        if (errorCode != null) {
            response.put("errorCode", errorCode);
            response.put("message", message);
        }
        return response;
    }

    private static boolean unchanged(Listener actual, Listener before) {
        return actual != null && actual.version() == before.version() && sameState(actual, before);
    }

    private static boolean sameState(Listener actual, Listener expected) {
        return Objects.equals(actual.name(), expected.name()) && actual.custom() == expected.custom()
                && actual.disabled() == expected.disabled() && texts(actual.events()).equals(texts(expected.events()))
                && actual.projects().equals(expected.projects()) && actual.scriptKind() == expected.scriptKind()
                && actual.secure() == expected.secure() && Objects.equals(actual.script(), expected.script())
                && Objects.equals(actual.scriptPath(), expected.scriptPath())
                && Objects.equals(actual.parameters(), expected.parameters());
    }

    private static Map<String, Object> stale() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "FAILED");
        response.put("dryRun", false);
        response.put("errorCode", "PREVIEW_STALE");
        response.put("message", "The preview is missing, expired or consumed, belongs to another administrator, or the "
                + "listener or its dependencies changed. Build a fresh preview and obtain new confirmation.");
        return response;
    }
}
