package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.List;

/** Read response for {@code get_project_roles} (either all roles, a single role page, or a domain failure). */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProjectRolesResponse {

    public static final String STATUS_READ = "READ";
    public static final String STATUS_FAILED = "FAILED";

    public static final String ERROR_UNKNOWN_PROJECT = "UNKNOWN_PROJECT";
    public static final String ERROR_UNKNOWN_ROLE = "UNKNOWN_ROLE";
    public static final String ERROR_AMBIGUOUS_ROLE = "AMBIGUOUS_ROLE";
    public static final String ERROR_UNKNOWN_USER = "UNKNOWN_USER";
    public static final String ERROR_VALIDATION = "VALIDATION_ERROR";
    public static final String ERROR_FORBIDDEN = "FORBIDDEN";
    public static final String ERROR_JIRA = "JIRA_ERROR";

    @JsonProperty("status")
    private final String status;

    @JsonProperty("errorCode")
    private final String errorCode;

    @JsonProperty("message")
    private final String message;

    @JsonProperty("project")
    private final ProjectRef project;

    @JsonProperty("roles")
    private final List<ProjectRoleSummary> roles;

    protected ProjectRolesResponse(String status, String errorCode, String message, ProjectRef project,
                                   List<ProjectRoleSummary> roles) {
        this.status = status;
        this.errorCode = errorCode;
        this.message = message;
        this.project = project;
        this.roles = roles == null ? null : Collections.unmodifiableList(roles);
    }

    public static ProjectRolesResponse list(ProjectRef project, List<ProjectRoleSummary> roles) {
        return new ProjectRolesResponse(STATUS_READ, null, null, project, roles);
    }

    public static ProjectRolesResponse failed(String errorCode, String message) {
        return new ProjectRolesResponse(STATUS_FAILED, errorCode, message, null, null);
    }

    public String getStatus() {
        return status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getMessage() {
        return message;
    }

    public ProjectRef getProject() {
        return project;
    }

    public List<ProjectRoleSummary> getRoles() {
        return roles;
    }
}
