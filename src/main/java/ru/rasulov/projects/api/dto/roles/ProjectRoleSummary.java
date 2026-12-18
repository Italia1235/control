package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Summary of one project role when listing all roles of a project. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProjectRoleSummary {

    @JsonProperty("id")
    private final Long id;

    @JsonProperty("name")
    private final String name;

    @JsonProperty("description")
    private final String description;

    @JsonProperty("directUserCount")
    private final int directUserCount;

    @JsonProperty("groupCount")
    private final int groupCount;

    @JsonProperty("membership")
    private final RoleMembershipView membership;

    public ProjectRoleSummary(Long id, String name, String description, int directUserCount, int groupCount,
                              RoleMembershipView membership) {
        this.id = id;
        this.name = name;
        this.description = description;
        this.directUserCount = directUserCount;
        this.groupCount = groupCount;
        this.membership = membership;
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public int getDirectUserCount() {
        return directUserCount;
    }

    public int getGroupCount() {
        return groupCount;
    }

    public RoleMembershipView getMembership() {
        return membership;
    }
}
