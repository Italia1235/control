package ru.rasulov.customfields.api.dto.screen;

import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.common.api.dto.Immutables;

import java.util.List;

/** What the project filter of a plan did: the asked projects the field does not reach, and the screens left out. */
public final class ScreenFilterInfo {

    private final List<String> projectsWithoutContext;
    private final int excludedScreens;

    public ScreenFilterInfo(List<String> projectsWithoutContext, int excludedScreens) {
        this.projectsWithoutContext = Immutables.listOf(projectsWithoutContext);
        this.excludedScreens = excludedScreens;
    }

    /** Keys from {@code projects} that have no active project and issue type pair in the contexts of the field. */
    @JsonProperty("projectsWithoutContext")
    public List<String> getProjectsWithoutContext() {
        return projectsWithoutContext;
    }

    /** Screens the field's contexts reach that the filter removed from the selection. */
    @JsonProperty("excludedScreens")
    public int getExcludedScreens() {
        return excludedScreens;
    }
}
