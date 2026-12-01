package ru.rasulov.customfields.api.dto.screen;

import com.fasterxml.jackson.annotation.JsonProperty;

/** How many screens of the selection fall into each {@link PlacementStatus}. */
public final class PlacementSummary {

    private final int missing;
    private final int okAfterAnchor;
    private final int okFirstNoAnchor;
    private final int misplaced;

    public PlacementSummary(int missing, int okAfterAnchor, int okFirstNoAnchor, int misplaced) {
        this.missing = missing;
        this.okAfterAnchor = okAfterAnchor;
        this.okFirstNoAnchor = okFirstNoAnchor;
        this.misplaced = misplaced;
    }

    @JsonProperty("missing")
    public int getMissing() {
        return missing;
    }

    @JsonProperty("okAfterAnchor")
    public int getOkAfterAnchor() {
        return okAfterAnchor;
    }

    @JsonProperty("okFirstNoAnchor")
    public int getOkFirstNoAnchor() {
        return okFirstNoAnchor;
    }

    @JsonProperty("misplaced")
    public int getMisplaced() {
        return misplaced;
    }
}
