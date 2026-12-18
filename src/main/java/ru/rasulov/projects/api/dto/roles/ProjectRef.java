package ru.rasulov.projects.api.dto.roles;

import com.atlassian.jira.project.Project;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Compact project identity returned by project role tools. */
public class ProjectRef {

    @JsonProperty("id")
    private final Long id;

    @JsonProperty("key")
    private final String key;

    @JsonProperty("name")
    private final String name;

    public ProjectRef(Long id, String key, String name) {
        this.id = id;
        this.key = key;
        this.name = name;
    }

    public static ProjectRef of(Project project) {
        return new ProjectRef(project.getId(), project.getKey(), project.getName());
    }

    public Long getId() {
        return id;
    }

    public String getKey() {
        return key;
    }

    public String getName() {
        return name;
    }
}
