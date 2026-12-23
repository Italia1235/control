package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.event.type.EventType;
import com.atlassian.jira.event.type.EventTypeManager;
import com.atlassian.jira.project.ProjectManager;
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
import ru.rasulov.scriptrunner.impl.ListenerSource.Inventory;
import ru.rasulov.scriptrunner.impl.ListenerSource.Listener;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Administrator-only reading and configuring of ScriptRunner Listeners. */
@Named
public final class ListenerTools implements ToolProvider {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 50;
    /** {@code ListenerManager.ALL_PROJECTS} and {@code ALL_ISSUE_EVENTS}. */
    private static final String ALL = "";

    private final AdministratorGuard guard;
    private final ListenerSource source;
    private final EventTypeManager eventTypes;
    private final ListenerConfigurer configurer;

    @Inject
    public ListenerTools(AdministratorGuard guard, @ComponentImport PluginAccessor plugins,
                         @ComponentImport EventTypeManager eventTypes,
                         @ComponentImport ProjectManager projects, NamedLock locks, PreviewPlanExecutor executor,
                         ActionPlanCodec codec, ChangeJournal journal) {
        this.guard = guard;
        this.source = new ListenerSource(plugins);
        this.eventTypes = eventTypes;
        this.configurer = new ListenerConfigurer(
                guard, source, eventTypes, projects, locks, executor, codec, journal);
    }

    @Override
    public Map<String, ToolCall> tools() {
        return Map.of("get_listeners", this::read, ListenerConfigurer.OPERATION, configurer::configure);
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
        int limit = BehaviourTools.boundedInt(args, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);

        Inventory inventory = source.read();
        List<Listener> matching = id == null ? inventory.listeners()
                : inventory.listeners().stream().filter(listener -> listener.id().equals(id)).toList();
        if (id != null && matching.isEmpty()) {
            throw new InvalidRequestException("No ScriptRunner listener has this id. Read the list with get_listeners.");
        }
        int total = matching.size();
        int from = Math.min(offset, total);
        int to = from + Math.min(limit, total - from);

        ObjectNode result = JSON.objectNode();
        result.put("scriptRunnerVersion", inventory.version());
        result.put("verifiedFormat", inventory.verifiedFormat());
        result.put("total", total);
        result.put("offset", offset);
        result.put("limit", limit);
        if (to < total) result.put("nextOffset", to);
        else result.putNull("nextOffset");
        ArrayNode rows = result.putArray("listeners");
        Map<Long, String> eventNames = from < to ? eventNames() : Map.of();
        for (Listener listener : matching.subList(from, to)) rows.add(row(listener, eventNames, id != null));
        return result;
    }

    private Map<Long, String> eventNames() {
        Map<Long, String> names = new HashMap<>();
        for (EventType type : eventTypes.getEventTypes()) names.put(type.getId(), type.getName());
        return names;
    }

    static ObjectNode row(Listener listener, Map<Long, String> eventNames, boolean withCode) {
        ObjectNode row = JSON.objectNode();
        row.put("id", listener.id());
        row.put("version", listener.version());
        row.put("name", listener.name());
        row.put("kind", listener.kind());
        row.put("editable", listener.custom());
        row.put("enabled", !listener.disabled());
        ArrayNode events = row.putArray("events");
        boolean allEvents = false;
        for (Object event : listener.events()) {
            if (ALL.equals(event)) allEvents = true;
            else events.add(event(event, eventNames));
        }
        row.put("allIssueEvents", allEvents);
        ArrayNode projects = row.putArray("projects");
        boolean allProjects = false;
        for (String project : listener.projects()) {
            if (ALL.equals(project)) allProjects = true;
            else projects.add(project);
        }
        row.put("allProjects", allProjects);
        if (listener.custom()) row.set("script", script(listener, withCode));
        return row;
    }

    /** SR stores an event class name (it starts with "com" or "sr") or an event type ID. */
    private static ObjectNode event(Object stored, Map<Long, String> eventNames) {
        ObjectNode event = JSON.objectNode();
        String text = stored.toString();
        if (!(text.startsWith("com") || text.startsWith("sr"))) {
            try {
                long id = Long.parseLong(text);
                event.put("id", id);
                event.put("name", eventNames.get(id));
                return event;
            } catch (NumberFormatException unknown) {
                // Neither form: show it as SR keeps it.
            }
        }
        event.put("className", text);
        return event;
    }

    private static ObjectNode script(Listener listener, boolean withCode) {
        ObjectNode script = JSON.objectNode();
        script.put("kind", listener.scriptKind().name());
        boolean inline = listener.scriptKind() == ScriptKind.INLINE;
        var safe = inline ? ScriptRedaction.redactValue(listener.script()) : null;
        script.put("chars", inline ? listener.script().length() : 0);
        script.put("redacted", inline && safe.redacted());
        if (inline && withCode) script.put("text", safe.text());
        if (listener.scriptKind() == ScriptKind.FILE) script.put("scriptPath", listener.scriptPath());
        return script;
    }
}
