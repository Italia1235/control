package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.List;

/** Preview or apply response for {@code set_project_role_actors}. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SetProjectRoleActorsResponse {

    public static final String STATUS_WOULD_CHANGE = "WOULD_CHANGE";
    public static final String STATUS_NO_CHANGE = "NO_CHANGE";
    public static final String STATUS_CHANGED = "CHANGED";
    public static final String STATUS_PARTIALLY_CHANGED = "PARTIALLY_CHANGED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_UNKNOWN = "UNKNOWN";

    public static final String ERROR_VALIDATION = "VALIDATION_ERROR";
    public static final String ERROR_UNKNOWN_PROJECT = "UNKNOWN_PROJECT";
    public static final String ERROR_FORBIDDEN = "FORBIDDEN";
    public static final String ERROR_ROW_ERRORS = "ROW_ERRORS";
    public static final String ERROR_PREVIEW_STALE = "PREVIEW_STALE";
    public static final String ERROR_JIRA = "JIRA_ERROR";

    public static final String ROW_ERROR_UNKNOWN_ROLE = "UNKNOWN_ROLE";
    public static final String ROW_ERROR_AMBIGUOUS_ROLE = "AMBIGUOUS_ROLE";
    public static final String ROW_ERROR_UNKNOWN_SUBJECT = "UNKNOWN_SUBJECT";
    public static final String ROW_ERROR_AMBIGUOUS_SUBJECT = "AMBIGUOUS_SUBJECT";
    public static final String ROW_ERROR_INACTIVE_USER = "INACTIVE_USER";
    public static final String ROW_ERROR_CONFLICTING_CHANGES = "CONFLICTING_CHANGES";
    public static final String ROW_ERROR_DUPLICATE_CHANGE = "DUPLICATE_CHANGE";

    @JsonProperty("dryRun")
    private final boolean dryRun;

    @JsonProperty("status")
    private final String status;

    @JsonProperty("errorCode")
    private final String errorCode;

    @JsonProperty("message")
    private final String message;

    @JsonProperty("planId")
    private final String planId;

    @JsonProperty("planExpiresAt")
    private final Long planExpiresAt;

    @JsonProperty("project")
    private final ProjectRef project;

    @JsonProperty("rows")
    private final List<RoleActorChangeRow> rows;

    @JsonProperty("roles")
    private final List<AffectedRoleSummary> roles;

    @JsonProperty("warnings")
    private final List<RoleActorWarning> warnings;

    public SetProjectRoleActorsResponse(boolean dryRun, String status, String errorCode, String message,
                                        String planId, Long planExpiresAt, ProjectRef project,
                                        List<RoleActorChangeRow> rows, List<AffectedRoleSummary> roles,
                                        List<RoleActorWarning> warnings) {
        this.dryRun = dryRun;
        this.status = status;
        this.errorCode = errorCode;
        this.message = message;
        this.planId = planId;
        this.planExpiresAt = planExpiresAt;
        this.project = project;
        this.rows = rows == null ? null : Collections.unmodifiableList(rows);
        this.roles = roles == null ? null : Collections.unmodifiableList(roles);
        this.warnings = warnings == null ? null : Collections.unmodifiableList(warnings);
    }

    public static SetProjectRoleActorsResponse failed(boolean dryRun, String errorCode, String message) {
        return new SetProjectRoleActorsResponse(dryRun, STATUS_FAILED, errorCode, message,
                null, null, null, null, null, null);
    }

    public static SetProjectRoleActorsResponse failedRows(ProjectRef project, List<RoleActorChangeRow> rows,
                                                          List<RoleActorWarning> warnings, String message) {
        return new SetProjectRoleActorsResponse(true, STATUS_FAILED, ERROR_ROW_ERRORS, message,
                null, null, project, rows, null, warnings);
    }

    public SetProjectRoleActorsResponse withPlan(String planId, Long planExpiresAt) {
        return new SetProjectRoleActorsResponse(dryRun, status, errorCode, message,
                planId, planExpiresAt, project, rows, roles, warnings);
    }

    public boolean isDryRun() {
        return dryRun;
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

    public String getPlanId() {
        return planId;
    }

    public Long getPlanExpiresAt() {
        return planExpiresAt;
    }

    public ProjectRef getProject() {
        return project;
    }

    public List<RoleActorChangeRow> getRows() {
        return rows;
    }

    public List<AffectedRoleSummary> getRoles() {
        return roles;
    }

    public List<RoleActorWarning> getWarnings() {
        return warnings;
    }
}
