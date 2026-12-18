package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Before/after direct user and group counts for an affected role in a preview/apply response. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AffectedRoleSummary {

    @JsonProperty("id")
    private final Long id;

    @JsonProperty("name")
    private final String name;

    @JsonProperty("directUsersBefore")
    private final int directUsersBefore;

    @JsonProperty("directUsersAfter")
    private final Integer directUsersAfter;

    @JsonProperty("groupsBefore")
    private final int groupsBefore;

    @JsonProperty("groupsAfter")
    private final Integer groupsAfter;

    public AffectedRoleSummary(Long id, String name, int directUsersBefore, Integer directUsersAfter,
                               int groupsBefore, Integer groupsAfter) {
        this.id = id;
        this.name = name;
        this.directUsersBefore = directUsersBefore;
        this.directUsersAfter = directUsersAfter;
        this.groupsBefore = groupsBefore;
        this.groupsAfter = groupsAfter;
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public int getDirectUsersBefore() {
        return directUsersBefore;
    }

    public Integer getDirectUsersAfter() {
        return directUsersAfter;
    }

    public int getGroupsBefore() {
        return groupsBefore;
    }

    public Integer getGroupsAfter() {
        return groupsAfter;
    }
}
