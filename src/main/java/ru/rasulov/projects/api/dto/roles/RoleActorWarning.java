package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.List;

/** Preview warning attached to a change row. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RoleActorWarning {

    public static final String CODE_GROUP_GRANT = "GROUP_GRANT";
    public static final String CODE_ACCESS_RETAINED_VIA_GROUP = "ACCESS_RETAINED_VIA_GROUP";
    public static final String CODE_ACCESS_RETENTION_UNKNOWN = "ACCESS_RETENTION_UNKNOWN";
    public static final String CODE_GROUP_REMOVAL_SCOPE = "GROUP_REMOVAL_SCOPE";
    public static final String CODE_AFFECTS_INITIATOR = "AFFECTS_INITIATOR";
    public static final String CODE_SAME_NAME_OTHER_TYPE = "SAME_NAME_OTHER_TYPE";
    public static final String CODE_STALE_ASSIGNMENT = "STALE_ASSIGNMENT";

    @JsonProperty("code")
    private final String code;

    @JsonProperty("rowIndex")
    private final int rowIndex;

    @JsonProperty("message")
    private final String message;

    @JsonProperty("groups")
    private final List<String> groups;

    protected RoleActorWarning(String code, int rowIndex, String message, List<String> groups) {
        this.code = code;
        this.rowIndex = rowIndex;
        this.message = message;
        this.groups = groups == null ? null : Collections.unmodifiableList(groups);
    }

    public static RoleActorWarning of(String code, int rowIndex, String message) {
        return new RoleActorWarning(code, rowIndex, message, null);
    }

    public static RoleActorWarning withGroups(String code, int rowIndex, String message, List<String> groups) {
        return new RoleActorWarning(code, rowIndex, message, groups);
    }

    public static GroupGrantWarning groupGrant(int rowIndex, String message, Integer memberCount) {
        return new GroupGrantWarning(rowIndex, message, memberCount);
    }

    public String getCode() {
        return code;
    }

    public int getRowIndex() {
        return rowIndex;
    }

    public String getMessage() {
        return message;
    }

    public List<String> getGroups() {
        return groups;
    }

    public Integer getMemberCount() {
        return null;
    }

    /** Subtype that always serializes {@code memberCount} (including {@code null} when unavailable). */
    public static final class GroupGrantWarning extends RoleActorWarning {

        @JsonInclude(JsonInclude.Include.ALWAYS)
        @JsonProperty("memberCount")
        private final Integer memberCount;

        public GroupGrantWarning(int rowIndex, String message, Integer memberCount) {
            super(CODE_GROUP_GRANT, rowIndex, message, null);
            this.memberCount = memberCount;
        }

        @Override
        public Integer getMemberCount() {
            return memberCount;
        }
    }
}
