package ru.rasulov.customfields.api.dto.screen;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** How many screens of the plan fall into each {@link Recommendation}; enough for a one-line message to the user. */
public final class ScreenSummary {

    private final int recommended;
    private final int caution;
    private final int notRecommended;
    private final int alreadyPresent;
    private final PlacementSummary placement;

    public ScreenSummary(int recommended, int caution, int notRecommended, int alreadyPresent) {
        this(recommended, caution, notRecommended, alreadyPresent, null);
    }

    public ScreenSummary(int recommended, int caution, int notRecommended, int alreadyPresent,
                         PlacementSummary placement) {
        this.recommended = recommended;
        this.caution = caution;
        this.notRecommended = notRecommended;
        this.alreadyPresent = alreadyPresent;
        this.placement = placement;
    }

    @JsonProperty("recommended")
    public int getRecommended() {
        return recommended;
    }

    @JsonProperty("caution")
    public int getCaution() {
        return caution;
    }

    @JsonProperty("notRecommended")
    public int getNotRecommended() {
        return notRecommended;
    }

    @JsonProperty("alreadyPresent")
    public int getAlreadyPresent() {
        return alreadyPresent;
    }

    /** Present only when the plan was asked for an anchor; counts over the whole selection, not one page. */
    @JsonProperty("placement")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public PlacementSummary getPlacement() {
        return placement;
    }
}
