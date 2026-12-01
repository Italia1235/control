package ru.rasulov.customfields.api.dto.screen;

import ru.rasulov.common.api.dto.Immutables;

import java.util.List;

/** One excluded pair set of a plan: a project (exact key) and some of its issue types (exact names or ids). */
public final class ScreenExclusion {

    private final String project;
    private final List<String> issueTypes;

    public ScreenExclusion(String project, List<String> issueTypes) {
        this.project = project;
        this.issueTypes = issueTypes == null ? null : Immutables.listOf(issueTypes);
    }

    public String getProject() {
        return project;
    }

    /** {@code null} only when the caller sent none; the service refuses that. */
    public List<String> getIssueTypes() {
        return issueTypes;
    }
}
