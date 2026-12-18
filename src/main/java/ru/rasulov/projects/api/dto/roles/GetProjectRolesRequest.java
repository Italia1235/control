package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Request payload for {@code get_project_roles}. */
public class GetProjectRolesRequest {

    @JsonProperty("project")
    private String project;

    @JsonProperty("role")
    private String role;

    @JsonProperty("user")
    private String user;

    @JsonProperty("userKey")
    private String userKey;

    @JsonProperty("startAt")
    private Integer startAt;

    @JsonProperty("limit")
    private Integer limit;

    public GetProjectRolesRequest() {
    }

    public GetProjectRolesRequest(String project, String role, String user, String userKey,
                                  Integer startAt, Integer limit) {
        this.project = project;
        this.role = role;
        this.user = user;
        this.userKey = userKey;
        this.startAt = startAt;
        this.limit = limit;
    }

    public String getProject() {
        return project;
    }

    public void setProject(String project) {
        this.project = project;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public String getUserKey() {
        return userKey;
    }

    public void setUserKey(String userKey) {
        this.userKey = userKey;
    }

    public Integer getStartAt() {
        return startAt;
    }

    public void setStartAt(Integer startAt) {
        this.startAt = startAt;
    }

    public Integer getLimit() {
        return limit;
    }

    public void setLimit(Integer limit) {
        this.limit = limit;
    }
}
