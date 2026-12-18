package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.List;

/** Single-role paginated actor response for {@code get_project_roles}. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProjectRoleActorsResponse extends ProjectRolesResponse {

    @JsonProperty("role")
    private final ProjectRoleRef role;

    @JsonProperty("actors")
    private final List<RoleActorView> actors;

    @JsonProperty("total")
    private final int total;

    @JsonProperty("startAt")
    private final int startAt;

    @JsonProperty("limit")
    private final int limit;

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @JsonProperty("nextStartAt")
    private final Integer nextStartAt;

    @JsonProperty("membership")
    private final RoleMembershipView membership;

    public ProjectRoleActorsResponse(ProjectRef project, ProjectRoleRef role, List<RoleActorView> actors,
                                     int total, int startAt, int limit, Integer nextStartAt,
                                     RoleMembershipView membership) {
        super(STATUS_READ, null, null, project, null);
        this.role = role;
        this.actors = actors == null ? Collections.<RoleActorView>emptyList() : Collections.unmodifiableList(actors);
        this.total = total;
        this.startAt = startAt;
        this.limit = limit;
        this.nextStartAt = nextStartAt;
        this.membership = membership;
    }

    public ProjectRoleRef getRole() {
        return role;
    }

    public List<RoleActorView> getActors() {
        return actors;
    }

    public int getTotal() {
        return total;
    }

    public int getStartAt() {
        return startAt;
    }

    public int getLimit() {
        return limit;
    }

    public Integer getNextStartAt() {
        return nextStartAt;
    }

    public RoleMembershipView getMembership() {
        return membership;
    }
}
