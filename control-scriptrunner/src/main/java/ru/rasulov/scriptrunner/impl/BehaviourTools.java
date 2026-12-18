package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.tools.ToolArguments;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.common.impl.tools.ToolProvider;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.Map;
import java.util.regex.Pattern;

/** Administrator-only inventory of installed ScriptRunner Behaviours. */
@Named
public final class BehaviourTools implements ToolProvider {
    private static final Pattern ISSUE_TYPE = Pattern.compile("0*([1-9][0-9]*)");
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 50;
    private static final int MAX_FILTER_LENGTH = 255;

    private final AdministratorGuard guard;
    private final BehaviourSource source;
    private final ProjectManager projects;

    @Inject
    public BehaviourTools(AdministratorGuard guard, @ComponentImport PluginAccessor plugins,
                          @ComponentImport ProjectManager projects) {
        this.guard = guard;
        this.source = new BehaviourSource(plugins);
        this.projects = projects;
    }

    @Override
    public Map<String, ToolCall> tools() {
        return Map.of("get_behaviours", this::read);
    }

    private ObjectNode read(JsonNode args) {
        guard.requireAdministrator();
        Query query = query(args);
        return BehaviourProjection.render(source.read(), query);
    }

    private Query query(JsonNode args) {
        ToolArguments.allowOnly(args, "project", "issueType", "field", "offset", "limit", "includeDetails");
        args.fields().forEachRemaining(arg -> {
            if (arg.getValue().isNull()) {
                throw new InvalidRequestException("The argument '" + arg.getKey() + "' cannot be null.");
            }
        });
        String projectKey = filter(args, "project");
        String issueType = filter(args, "issueType");
        if (issueType != null) {
            var match = ISSUE_TYPE.matcher(issueType);
            if (!match.matches()) throw new InvalidRequestException("The argument 'issueType' must be a positive decimal ID.");
            issueType = match.group(1);
        }
        String field = filter(args, "field");
        int offset = boundedInt(args, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = boundedInt(args, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
        boolean includeDetails = ToolArguments.optionalBoolean(args, "includeDetails");

        String projectId = null;
        if (projectKey != null) {
            Project project = projects.getProjectObjByKeyIgnoreCase(projectKey);
            if (project == null) throw new InvalidRequestException("The project key did not match a Jira project.");
            projectId = project.getId().toString();
        }
        return new Query(projectId, issueType, field, offset, limit, includeDetails);
    }

    record Query(String projectId, String issueType, String field, int offset, int limit, boolean includeDetails) { }

    private static String filter(JsonNode args, String name) {
        String value = ToolArguments.optionalText(args, name);
        if (value == null) return null;
        value = value.strip();
        if (value.isEmpty() || value.length() > MAX_FILTER_LENGTH) {
            throw new InvalidRequestException("The argument '" + name + "' must contain 1 to 255 characters after trimming.");
        }
        return value;
    }

    private static int boundedInt(JsonNode args, String name, int fallback, int min, int max) {
        Integer value = ToolArguments.optionalInt(args, name);
        if (value == null) return fallback;
        if (value < min || value > max) {
            throw new InvalidRequestException("The argument '" + name + "' must be between " + min + " and " + max + ".");
        }
        return value;
    }
}
