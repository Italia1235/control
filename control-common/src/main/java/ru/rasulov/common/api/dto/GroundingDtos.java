package ru.rasulov.common.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * Answers of the read-only grounding lookups ({@code list_priorities}, {@code list_issue_link_types},
 * {@code list_issue_events}, {@code lookup_principals}). {@code total} of a list is the number of matches before the
 * {@code limit}; there is nothing else (no e-mail, display name, group members or directory) in any of them.
 */
public final class GroundingDtos {

    private GroundingDtos() {
    }

    /** A priority; {@code sequence} is its position in Jira's order (null when Jira has none). */
    public static final class Priority {
        private final String id;
        private final String name;
        private final Long sequence;

        public Priority(String id, String name, Long sequence) {
            this.id = id;
            this.name = name;
            this.sequence = sequence;
        }

        @JsonProperty("id") public String getId() { return id; }
        @JsonProperty("name") public String getName() { return name; }
        @JsonProperty("sequence") public Long getSequence() { return sequence; }
    }

    /** Answer of {@code list_priorities}. */
    public static final class PriorityList {
        private final int total;
        private final List<Priority> priorities;

        public PriorityList(int total, List<Priority> priorities) {
            this.total = total;
            this.priorities = Immutables.listOf(priorities);
        }

        @JsonProperty("total") public int getTotal() { return total; }
        @JsonProperty("priorities") public List<Priority> getPriorities() { return priorities; }
    }

    /** An issue link type; {@code style} is null for ordinary user links, set for system types (sub-task, epic). */
    public static final class IssueLinkType {
        private final Long id;
        private final String name;
        private final String inward;
        private final String outward;
        private final String style;

        public IssueLinkType(Long id, String name, String inward, String outward, String style) {
            this.id = id;
            this.name = name;
            this.inward = inward;
            this.outward = outward;
            this.style = style;
        }

        @JsonProperty("id") public Long getId() { return id; }
        @JsonProperty("name") public String getName() { return name; }
        @JsonProperty("inward") public String getInward() { return inward; }
        @JsonProperty("outward") public String getOutward() { return outward; }
        @JsonProperty("style") public String getStyle() { return style; }
    }

    /** Answer of {@code list_issue_link_types}. */
    public static final class IssueLinkTypeList {
        private final boolean linkingEnabled;
        private final int total;
        private final List<IssueLinkType> issueLinkTypes;

        public IssueLinkTypeList(boolean linkingEnabled, int total, List<IssueLinkType> issueLinkTypes) {
            this.linkingEnabled = linkingEnabled;
            this.total = total;
            this.issueLinkTypes = Immutables.listOf(issueLinkTypes);
        }

        @JsonProperty("linkingEnabled") public boolean isLinkingEnabled() { return linkingEnabled; }
        @JsonProperty("total") public int getTotal() { return total; }
        @JsonProperty("issueLinkTypes") public List<IssueLinkType> getIssueLinkTypes() { return issueLinkTypes; }
    }

    /** An event type; {@code id} is the {@code eventTypeId}. */
    public static final class IssueEvent {
        private final Long id;
        private final String name;
        private final boolean system;

        public IssueEvent(Long id, String name, boolean system) {
            this.id = id;
            this.name = name;
            this.system = system;
        }

        @JsonProperty("id") public Long getId() { return id; }
        @JsonProperty("name") public String getName() { return name; }
        @JsonProperty("system") public boolean isSystem() { return system; }
    }

    /** Answer of {@code list_issue_events}. */
    public static final class IssueEventList {
        private final int total;
        private final List<IssueEvent> events;

        public IssueEventList(int total, List<IssueEvent> events) {
            this.total = total;
            this.events = Immutables.listOf(events);
        }

        @JsonProperty("total") public int getTotal() { return total; }
        @JsonProperty("events") public List<IssueEvent> getEvents() { return events; }
    }

    /** A login as asked for; {@code active} is null when the user does not exist. */
    public static final class PrincipalUser {
        private final String name;
        private final boolean exists;
        private final Boolean active;

        public PrincipalUser(String name, boolean exists, Boolean active) {
            this.name = name;
            this.exists = exists;
            this.active = active;
        }

        @JsonProperty("name") public String getName() { return name; }
        @JsonProperty("exists") public boolean isExists() { return exists; }
        @JsonProperty("active") public Boolean getActive() { return active; }
    }

    /** A group as asked for. */
    public static final class PrincipalGroup {
        private final String name;
        private final boolean exists;

        public PrincipalGroup(String name, boolean exists) {
            this.name = name;
            this.exists = exists;
        }

        @JsonProperty("name") public String getName() { return name; }
        @JsonProperty("exists") public boolean isExists() { return exists; }
    }

    /** A project role as asked for; {@code id} is null when it does not exist. */
    public static final class PrincipalRole {
        private final Long id;
        private final String name;
        private final boolean exists;

        public PrincipalRole(Long id, String name, boolean exists) {
            this.id = id;
            this.name = name;
            this.exists = exists;
        }

        @JsonProperty("id") public Long getId() { return id; }
        @JsonProperty("name") public String getName() { return name; }
        @JsonProperty("exists") public boolean isExists() { return exists; }
    }

    /** Answer of {@code lookup_principals}, every list in the order of the request. */
    public static final class PrincipalLookup {
        private final List<PrincipalUser> users;
        private final List<PrincipalGroup> groups;
        private final List<PrincipalRole> projectRoles;

        public PrincipalLookup(List<PrincipalUser> users, List<PrincipalGroup> groups, List<PrincipalRole> projectRoles) {
            this.users = Immutables.listOf(users);
            this.groups = Immutables.listOf(groups);
            this.projectRoles = Immutables.listOf(projectRoles);
        }

        @JsonProperty("users") public List<PrincipalUser> getUsers() { return users; }
        @JsonProperty("groups") public List<PrincipalGroup> getGroups() { return groups; }
        @JsonProperty("projectRoles") public List<PrincipalRole> getProjectRoles() { return projectRoles; }
    }
}
