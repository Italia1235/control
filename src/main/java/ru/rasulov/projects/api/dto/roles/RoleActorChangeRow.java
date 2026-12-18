package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.List;

/** Per-row preview or apply result in {@link SetProjectRoleActorsResponse}. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RoleActorChangeRow {

    public static final String STATE_PRESENT = "PRESENT";
    public static final String STATE_ABSENT = "ABSENT";

    public static final String STATUS_WOULD_ADD = "WOULD_ADD";
    public static final String STATUS_WOULD_REMOVE = "WOULD_REMOVE";
    public static final String STATUS_ALREADY_PRESENT = "ALREADY_PRESENT";
    public static final String STATUS_ALREADY_ABSENT = "ALREADY_ABSENT";
    public static final String STATUS_ADDED = "ADDED";
    public static final String STATUS_REMOVED = "REMOVED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_UNKNOWN = "UNKNOWN";
    public static final String STATUS_NOT_ATTEMPTED = "NOT_ATTEMPTED";

    @JsonProperty("index")
    private final int index;

    @JsonProperty("action")
    private final String action;

    @JsonProperty("role")
    private final ProjectRoleRef role;

    @JsonProperty("subjectType")
    private final String subjectType;

    @JsonProperty("userKey")
    private final String userKey;

    @JsonProperty("username")
    private final String username;

    @JsonProperty("displayName")
    private final String displayName;

    @JsonProperty("group")
    private final String group;

    @JsonProperty("before")
    private final String before;

    @JsonProperty("after")
    private final String after;

    @JsonProperty("status")
    private final String status;

    @JsonProperty("confirmed")
    private final Boolean confirmed;

    @JsonProperty("errorCode")
    private final String errorCode;

    @JsonProperty("message")
    private final String message;

    @JsonProperty("candidates")
    private final List<SubjectCandidate> candidates;

    public RoleActorChangeRow(int index, String action, ProjectRoleRef role, String subjectType,
                              String userKey, String username, String displayName, String group,
                              String before, String after, String status, Boolean confirmed,
                              String errorCode, String message, List<SubjectCandidate> candidates) {
        this.index = index;
        this.action = action;
        this.role = role;
        this.subjectType = subjectType;
        this.userKey = userKey;
        this.username = username;
        this.displayName = displayName;
        this.group = group;
        this.before = before;
        this.after = after;
        this.status = status;
        this.confirmed = confirmed;
        this.errorCode = errorCode;
        this.message = message;
        this.candidates = candidates == null ? null : Collections.unmodifiableList(candidates);
    }

    public int getIndex() {
        return index;
    }

    public String getAction() {
        return action;
    }

    public ProjectRoleRef getRole() {
        return role;
    }

    public String getSubjectType() {
        return subjectType;
    }

    public String getUserKey() {
        return userKey;
    }

    public String getUsername() {
        return username;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getGroup() {
        return group;
    }

    public String getBefore() {
        return before;
    }

    public String getAfter() {
        return after;
    }

    public String getStatus() {
        return status;
    }

    public Boolean getConfirmed() {
        return confirmed;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getMessage() {
        return message;
    }

    public List<SubjectCandidate> getCandidates() {
        return candidates;
    }
}
