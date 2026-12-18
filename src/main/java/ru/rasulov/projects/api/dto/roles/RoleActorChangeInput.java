package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** One ADD/REMOVE row in {@link SetProjectRoleActorsRequest}. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RoleActorChangeInput {

    public static final String ACTION_ADD = "ADD";
    public static final String ACTION_REMOVE = "REMOVE";

    @JsonProperty("action")
    private String action;

    @JsonProperty("role")
    private String role;

    @JsonProperty("subject")
    private String subject;

    @JsonProperty("user")
    private String user;

    @JsonProperty("userKey")
    private String userKey;

    @JsonProperty("group")
    private String group;

    public RoleActorChangeInput() {
    }

    public static RoleActorChangeInput bySubject(String action, String role, String subject) {
        RoleActorChangeInput row = new RoleActorChangeInput();
        row.action = action;
        row.role = role;
        row.subject = subject;
        return row;
    }

    public static RoleActorChangeInput byUser(String action, String role, String user) {
        RoleActorChangeInput row = new RoleActorChangeInput();
        row.action = action;
        row.role = role;
        row.user = user;
        return row;
    }

    public static RoleActorChangeInput byUserKey(String action, String role, String userKey) {
        RoleActorChangeInput row = new RoleActorChangeInput();
        row.action = action;
        row.role = role;
        row.userKey = userKey;
        return row;
    }

    public static RoleActorChangeInput byGroup(String action, String role, String group) {
        RoleActorChangeInput row = new RoleActorChangeInput();
        row.action = action;
        row.role = role;
        row.group = group;
        return row;
    }

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getSubject() {
        return subject;
    }

    public void setSubject(String subject) {
        this.subject = subject;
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

    public String getGroup() {
        return group;
    }

    public void setGroup(String group) {
        this.group = group;
    }
}
