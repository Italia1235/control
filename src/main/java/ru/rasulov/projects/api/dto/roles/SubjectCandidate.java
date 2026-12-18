package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** One disambiguation candidate returned for {@code AMBIGUOUS_SUBJECT}. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SubjectCandidate {

    @JsonProperty("subjectType")
    private final String subjectType;

    @JsonProperty("userKey")
    private final String userKey;

    @JsonProperty("username")
    private final String username;

    @JsonProperty("group")
    private final String group;

    private SubjectCandidate(String subjectType, String userKey, String username, String group) {
        this.subjectType = subjectType;
        this.userKey = userKey;
        this.username = username;
        this.group = group;
    }

    public static SubjectCandidate user(String userKey, String username) {
        return new SubjectCandidate(RoleActorView.TYPE_USER, userKey, username, null);
    }

    public static SubjectCandidate group(String group) {
        return new SubjectCandidate(RoleActorView.TYPE_GROUP, null, null, group);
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

    public String getGroup() {
        return group;
    }
}
