package ru.rasulov.customfields.api.dto.screen;

import ru.rasulov.common.api.dto.Immutables;

import java.util.List;

/**
 * Everything {@code plan_field_screens} takes besides the field: a continuation, the recommendation filter, the anchor
 * field whose position on every screen is wanted, and the project filter. Absent parts are {@code null}.
 */
public final class ScreenPlanRequest {

    private final String cursor;
    private final Recommendation recommendation;
    private final String anchorFieldId;
    private final List<String> projects;
    private final List<ScreenExclusion> exclude;

    public ScreenPlanRequest(String cursor, Recommendation recommendation, String anchorFieldId,
                             List<String> projects, List<ScreenExclusion> exclude) {
        this.cursor = cursor;
        this.recommendation = recommendation;
        this.anchorFieldId = anchorFieldId;
        this.projects = projects == null ? null : Immutables.listOf(projects);
        this.exclude = exclude == null ? null : Immutables.listOf(exclude);
    }

    public String getCursor() {
        return cursor;
    }

    public Recommendation getRecommendation() {
        return recommendation;
    }

    /** The anchor as the caller wrote it; the service replaces it with the normalized id before planning. */
    public String getAnchorFieldId() {
        return anchorFieldId;
    }

    public List<String> getProjects() {
        return projects;
    }

    public List<ScreenExclusion> getExclude() {
        return exclude;
    }

    public boolean isAnchored() {
        return anchorFieldId != null;
    }

    public boolean isFiltered() {
        return projects != null || exclude != null;
    }

    public ScreenPlanRequest withAnchor(String normalizedAnchor) {
        return new ScreenPlanRequest(cursor, recommendation, normalizedAnchor, projects, exclude);
    }
}
