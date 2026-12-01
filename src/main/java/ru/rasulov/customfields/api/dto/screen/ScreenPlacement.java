package ru.rasulov.customfields.api.dto.screen;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Where the field and the anchor stand on one screen and what to do about it. Present on a screen only when the plan
 * was asked for an anchor. A key whose value does not exist is written as {@code null}, not left out.
 */
public final class ScreenPlacement {

    private final FieldPosition fieldPlacement;
    private final FieldPosition anchorPlacement;
    private final PlacementStatus placementStatus;
    private final TargetPlacement targetPlacement;
    private final String targetTabName;

    public ScreenPlacement(FieldPosition fieldPlacement, FieldPosition anchorPlacement, PlacementStatus placementStatus,
                           TargetPlacement targetPlacement, String targetTabName) {
        this.fieldPlacement = fieldPlacement;
        this.anchorPlacement = anchorPlacement;
        this.placementStatus = placementStatus;
        this.targetPlacement = targetPlacement;
        this.targetTabName = targetTabName;
    }

    @JsonProperty("fieldPlacement")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public FieldPosition getFieldPlacement() {
        return fieldPlacement;
    }

    @JsonProperty("anchorPlacement")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public FieldPosition getAnchorPlacement() {
        return anchorPlacement;
    }

    @JsonProperty("placementStatus")
    public PlacementStatus getPlacementStatus() {
        return placementStatus;
    }

    /** For MISSING and MISPLACED; {@code null} when the field already stands where the rule wants it. */
    @JsonProperty("targetPlacement")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public TargetPlacement getTargetPlacement() {
        return targetPlacement;
    }

    /** Name of the tab of {@code targetPlacement}; {@code null} together with it. */
    @JsonProperty("targetTabName")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public String getTargetTabName() {
        return targetTabName;
    }
}
