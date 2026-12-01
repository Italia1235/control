package ru.rasulov.customfields.api.dto.screen;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The one rule of {@code add_field_to_screens} in {@code ensurePlacement} mode, common to all screens of the call: the
 * field stands right after {@code anchor} on the anchor's tab; on a screen without the anchor it goes to the place named
 * by {@code fallback} ({@code FIRST} or {@code LAST}) of the first tab. The fallback is text so that a wrong value is a
 * request error of the service, not a parse failure.
 */
public final class PlacementRule {

    private final String anchor;
    private final String fallback;

    @JsonCreator
    public PlacementRule(@JsonProperty("anchor") String anchor, @JsonProperty("fallback") String fallback) {
        this.anchor = anchor;
        this.fallback = fallback;
    }

    /** Field id: {@code customfield_N} (a bare number is accepted) or a system field id such as {@code summary}. */
    @JsonProperty("anchor")
    public String getAnchor() {
        return anchor;
    }

    /** {@code FIRST} or {@code LAST}: where the field goes on a screen that has no anchor. */
    @JsonProperty("fallback")
    public String getFallback() {
        return fallback;
    }
}
