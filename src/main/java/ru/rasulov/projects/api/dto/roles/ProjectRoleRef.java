package ru.rasulov.projects.api.dto.roles;

import com.atlassian.jira.security.roles.ProjectRole;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Compact Jira project role identity (description omitted when null). */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProjectRoleRef {

    @JsonProperty("id")
    private final Long id;

    @JsonProperty("name")
    private final String name;

    @JsonProperty("description")
    private final String description;

    public ProjectRoleRef(Long id, String name, String description) {
        this.id = id;
        this.name = name;
        this.description = description;
    }

    public static ProjectRoleRef of(ProjectRole role) {
        return new ProjectRoleRef(role.getId(), role.getName(), role.getDescription() == null ? "" : role.getDescription());
    }

    public static ProjectRoleRef shortOf(ProjectRole role) {
        return new ProjectRoleRef(role.getId(), role.getName(), null);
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
}
