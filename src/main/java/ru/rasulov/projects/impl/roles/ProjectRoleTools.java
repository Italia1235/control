package ru.rasulov.projects.impl.roles;

import com.fasterxml.jackson.databind.JsonNode;
import ru.rasulov.common.impl.tools.ToolArguments;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.common.impl.tools.ToolProvider;
import ru.rasulov.projects.api.ProjectRoleMembershipService;
import ru.rasulov.projects.api.dto.roles.GetProjectRolesRequest;
import ru.rasulov.projects.api.dto.roles.SetProjectRoleActorsRequest;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.LinkedHashMap;
import java.util.Map;

/** MCP tools for reading and updating Jira project role actors. */
@Named
public class ProjectRoleTools implements ToolProvider {

    private final ProjectRoleMembershipService service;

    @Inject
    public ProjectRoleTools(ProjectRoleMembershipService service) {
        this.service = service;
    }

    @Override
    public Map<String, ToolCall> tools() {
        Map<String, ToolCall> tools = new LinkedHashMap<String, ToolCall>();
        tools.put("get_project_roles", this::getProjectRoles);
        tools.put("set_project_role_actors", this::setProjectRoleActors);
        return tools;
    }

    private Object getProjectRoles(JsonNode arguments) {
        ToolArguments.allowOnly(arguments, "project", "role", "user", "userKey", "startAt", "limit");
        GetProjectRolesRequest request = new GetProjectRolesRequest(
                ToolArguments.text(arguments, "project"),
                ToolArguments.optionalText(arguments, "role"),
                ToolArguments.optionalText(arguments, "user"),
                ToolArguments.optionalText(arguments, "userKey"),
                ToolArguments.optionalInt(arguments, "startAt"),
                ToolArguments.optionalInt(arguments, "limit")
        );
        return service.getProjectRoles(request);
    }

    private Object setProjectRoleActors(JsonNode arguments) {
        return service.setRoleActors(ToolArguments.parse(arguments, SetProjectRoleActorsRequest.class));
    }
}
