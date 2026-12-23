package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.config.IssueTypeManager;
import com.atlassian.jira.issue.issuetype.IssueType;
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
    private final IssueTypeManager issueTypes;

    @Inject
    public BehaviourTools(AdministratorGuard guard, @ComponentImport PluginAccessor plugins,
                          @ComponentImport ProjectManager projects, @ComponentImport IssueTypeManager issueTypes) {
        this.guard = guard;
        this.source = new BehaviourSource(plugins);
        this.projects = projects;
        this.issueTypes = issueTypes;
    }

    @Override
    public Map<String, ToolCall> tools() {
        return Map.of("get_behaviours", this::read);
    }

    private ObjectNode read(JsonNode args) {
        guard.requireAdministrator();
        ToolArguments.allowOnly(args, "id", "project", "issueType", "field", "offset", "limit", "includeDetails");
        rejectNulls(args);
        String id = ToolArguments.optionalText(args, "id");
        if (id != null) {
            if (id.isBlank()) {
                throw new InvalidRequestException("The argument 'id' cannot be blank.");
            }
            if (args.has("project") || args.has("issueType") || args.has("offset")
                    || args.has("limit") || args.has("includeDetails")) {
                throw new InvalidRequestException("With 'id', only 'field' may be passed.");
            }
            String field = filter(args, "field");
            return BehaviourProjection.renderById(source.read(), id, field);
        }
        Query query = query(args);
        return BehaviourProjection.render(source.read(), query);
    }

    private Query query(JsonNode args) {
        String projectKey = filter(args, "project");
        String issueType = filter(args, "issueType");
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
        return new Query(projectId, issueTypeId(issueType), field, offset, limit, includeDetails);
    }

    private String issueTypeId(String value) {
        if (value == null) return null;
        var id = ISSUE_TYPE.matcher(value);
        if (id.matches()) return id.group(1);

        IssueType match = null;
        for (IssueType candidate : issueTypes.getIssueTypes()) {
            if (!value.equals(candidate.getName())) continue;
            if (match != null) {
                throw new InvalidRequestException("The issueType name is ambiguous. Use a positive decimal ID from list_issue_types.");
            }
            match = candidate;
        }
        if (match == null) {
            throw new InvalidRequestException("No Jira issue type matches issueType exactly. Use an exact name or a positive decimal ID from list_issue_types.");
        }
        return match.getId();
    }

    record Query(String projectId, String issueType, String field, int offset, int limit, boolean includeDetails) { }

    static void rejectNulls(JsonNode args) {
        args.fields().forEachRemaining(arg -> {
            if (arg.getValue().isNull()) {
                throw new InvalidRequestException("The argument '" + arg.getKey() + "' cannot be null.");
            }
        });
    }

    private static String filter(JsonNode args, String name) {
        String value = ToolArguments.optionalText(args, name);
        if (value == null) return null;
        value = value.strip();
        if (value.isEmpty() || value.length() > MAX_FILTER_LENGTH) {
            throw new InvalidRequestException("The argument '" + name + "' must contain 1 to 255 characters after trimming.");
        }
        return value;
    }

    static int boundedInt(JsonNode args, String name, int fallback, int min, int max) {
        Integer value = ToolArguments.optionalInt(args, name);
        if (value == null) return fallback;
        if (value < min || value > max) {
            throw new InvalidRequestException("The argument '" + name + "' must be between " + min + " and " + max + ".");
        }
        return value;
    }
}
