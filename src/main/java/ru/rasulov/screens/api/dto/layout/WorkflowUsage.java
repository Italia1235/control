package ru.rasulov.screens.api.dto.layout;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.common.api.dto.Immutables;
import ru.rasulov.common.api.dto.ProjectRef;

import java.util.List;

/**
 * Where a screen is bound to workflow transitions ({@code jira.fieldscreen.id}), as found by one bounded traversal.
 * The counts are exact for what was read; lists are capped and {@code truncated} says so. {@code UNKNOWN} means
 * the traversal was incomplete, so the figures are a lower bound.
 */
public final class WorkflowUsage {
    public enum Status { USED, NOT_USED, UNKNOWN }

    public enum Reason { READ_ERROR, ACTION_LIMIT_EXCEEDED }

    private final Status status;
    private final int workflows;
    private final int transitions;
    private final int projects;
    private final List<Item> workflowItems;
    private final List<ProjectRef> projectNames;
    private final boolean truncated;
    private final Reason reason;

    public WorkflowUsage(Status status, int workflows, int transitions, int projects, List<Item> workflowItems,
                         List<ProjectRef> projectNames, boolean truncated, Reason reason) {
        this.status = status;
        this.workflows = workflows;
        this.transitions = transitions;
        this.projects = projects;
        this.workflowItems = Immutables.listOf(workflowItems);
        this.projectNames = Immutables.listOf(projectNames);
        this.truncated = truncated;
        this.reason = reason;
    }

    public static WorkflowUsage notUsed() {
        return new WorkflowUsage(Status.NOT_USED, 0, 0, 0, List.of(), List.of(), false, null);
    }

    @JsonProperty("status") public Status getStatus() { return status; }
    @JsonProperty("workflows") public int getWorkflows() { return workflows; }
    @JsonProperty("transitions") public int getTransitions() { return transitions; }
    @JsonProperty("projects") public int getProjects() { return projects; }
    @JsonProperty("workflowItems") public List<Item> getWorkflowItems() { return workflowItems; }
    @JsonProperty("projectNames") public List<ProjectRef> getProjectNames() { return projectNames; }
    @JsonProperty("truncated") public boolean isTruncated() { return truncated; }
    @JsonProperty("reason") @JsonInclude(JsonInclude.Include.NON_NULL) public Reason getReason() { return reason; }

    /** One workflow version (live or draft) with transitions bound to the screen. */
    public static final class Item {
        private final String name;
        private final boolean draft;
        private final boolean active;
        private final int transitionCount;
        private final List<Transition> transitions;

        public Item(String name, boolean draft, boolean active, int transitionCount, List<Transition> transitions) {
            this.name = name;
            this.draft = draft;
            this.active = active;
            this.transitionCount = transitionCount;
            this.transitions = Immutables.listOf(transitions);
        }

        @JsonProperty("name") public String getName() { return name; }
        @JsonProperty("draft") public boolean isDraft() { return draft; }
        @JsonProperty("active") public boolean isActive() { return active; }
        @JsonProperty("transitionCount") public int getTransitionCount() { return transitionCount; }
        @JsonProperty("transitions") public List<Transition> getTransitions() { return transitions; }
    }

    public static final class Transition {
        private final int id;
        private final String name;

        public Transition(int id, String name) {
            this.id = id;
            this.name = name;
        }

        @JsonProperty("id") public int getId() { return id; }
        @JsonProperty("name") public String getName() { return name; }
    }
}
