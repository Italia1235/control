package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** Preview or apply request for {@code set_project_role_actors}. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SetProjectRoleActorsRequest {

    @JsonProperty("dryRun")
    private Boolean dryRun;

    @JsonProperty("planId")
    private String planId;

    @JsonProperty("project")
    private String project;

    @JsonProperty("changes")
    private List<RoleActorChangeInput> changes;

    public SetProjectRoleActorsRequest() {
    }

    public static SetProjectRoleActorsRequest preview(String project, List<RoleActorChangeInput> changes) {
        SetProjectRoleActorsRequest request = new SetProjectRoleActorsRequest();
        request.dryRun = Boolean.TRUE;
        request.project = project;
        request.changes = changes;
        return request;
    }

    public static SetProjectRoleActorsRequest apply(String planId) {
        SetProjectRoleActorsRequest request = new SetProjectRoleActorsRequest();
        request.dryRun = Boolean.FALSE;
        request.planId = planId;
        return request;
    }

    public Boolean getDryRun() {
        return dryRun;
    }

    public void setDryRun(Boolean dryRun) {
        this.dryRun = dryRun;
    }

    public String getPlanId() {
        return planId;
    }

    public void setPlanId(String planId) {
        this.planId = planId;
    }

    public String getProject() {
        return project;
    }

    public void setProject(String project) {
        this.project = project;
    }

    public List<RoleActorChangeInput> getChanges() {
        return changes;
    }

    public void setChanges(List<RoleActorChangeInput> changes) {
        this.changes = changes;
    }
}
