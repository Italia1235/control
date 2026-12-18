package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Role actor view without email or directory attributes. */
public abstract class RoleActorView {

    public static final String TYPE_USER = "USER";
    public static final String TYPE_GROUP = "GROUP";

    @JsonProperty("type")
    private final String type;

    @JsonProperty("exists")
    private final boolean exists;

    protected RoleActorView(String type, boolean exists) {
        this.type = type;
        this.exists = exists;
    }

    public String getType() {
        return type;
    }

    public boolean isExists() {
        return exists;
    }

    public static UserActor user(String userKey, String username, String displayName, Boolean active, boolean exists) {
        return new UserActor(userKey, username, displayName, active, exists);
    }

    public static GroupActor group(String name, boolean exists, Integer memberCount) {
        return new GroupActor(name, exists, memberCount);
    }

    public static final class UserActor extends RoleActorView {
        @JsonProperty("userKey")
        private final String userKey;

        @JsonInclude(JsonInclude.Include.ALWAYS)
        @JsonProperty("username")
        private final String username;

        @JsonInclude(JsonInclude.Include.ALWAYS)
        @JsonProperty("displayName")
        private final String displayName;

        @JsonInclude(JsonInclude.Include.ALWAYS)
        @JsonProperty("active")
        private final Boolean active;

        public UserActor(String userKey, String username, String displayName, Boolean active, boolean exists) {
            super(TYPE_USER, exists);
            this.userKey = userKey;
            this.username = username;
            this.displayName = displayName;
            this.active = active;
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

        public Boolean getActive() {
            return active;
        }
    }

    public static final class GroupActor extends RoleActorView {
        @JsonProperty("name")
        private final String name;

        @JsonInclude(JsonInclude.Include.ALWAYS)
        @JsonProperty("memberCount")
        private final Integer memberCount;

        public GroupActor(String name, boolean exists, Integer memberCount) {
            super(TYPE_GROUP, exists);
            this.name = name;
            this.memberCount = memberCount;
        }

        public String getName() {
            return name;
        }

        public Integer getMemberCount() {
            return memberCount;
        }
    }
}
