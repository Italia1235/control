package ru.rasulov.customfields.api.dto.screen;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.common.api.dto.Immutables;

import java.util.List;

/**
 * Input of {@code add_field_to_screens}: every field of {@code fieldIds} goes to every screen of {@code screens}. With
 * {@code ensurePlacement} the one field is also moved where it is on a screen but not where {@code placement} puts it.
 */
public final class AddToScreensRequest {

    private final List<String> fieldIds;
    private final Boolean dryRun;
    private final List<ScreenTarget> screens;
    private final String planId;
    private final Boolean ensurePlacement;
    private final PlacementRule placement;

    public AddToScreensRequest(List<String> fieldIds, boolean dryRun, List<ScreenTarget> screens) {
        this(fieldIds, dryRun, screens, null);
    }

    public AddToScreensRequest(List<String> fieldIds, Boolean dryRun, List<ScreenTarget> screens, String planId) {
        this(fieldIds, dryRun, screens, planId, null, null);
    }

    @JsonCreator
    public AddToScreensRequest(@JsonProperty("fieldIds") List<String> fieldIds,
                               @JsonProperty("dryRun") Boolean dryRun,
                               @JsonProperty("screens") List<ScreenTarget> screens,
                               @JsonProperty("planId") String planId,
                               @JsonProperty("ensurePlacement") Boolean ensurePlacement,
                               @JsonProperty("placement") PlacementRule placement) {
        this.fieldIds = Immutables.listOf(fieldIds);
        this.dryRun = dryRun;
        this.screens = Immutables.listOf(screens);
        this.planId = planId;
        this.ensurePlacement = ensurePlacement;
        this.placement = placement;
    }

    /** {@code customfield_10123}, or the bare number; each field once. */
    @JsonProperty("fieldIds")
    public List<String> getFieldIds() {
        return fieldIds;
    }

    @JsonProperty("dryRun")
    public Boolean isDryRun() {
        return dryRun;
    }

    @JsonProperty("screens")
    public List<ScreenTarget> getScreens() {
        return screens;
    }

    @JsonProperty("planId")
    public String getPlanId() { return planId; }

    /** {@code true} turns the placement mode on; {@code false} or absent is the plain add. */
    @JsonProperty("ensurePlacement")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getEnsurePlacement() { return ensurePlacement; }

    /** The rule of the placement mode; required with it, refused without it. */
    @JsonProperty("placement")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public PlacementRule getPlacement() { return placement; }

    /** Whether the placement mode is on. */
    public boolean placementMode() { return Boolean.TRUE.equals(ensurePlacement); }
}
