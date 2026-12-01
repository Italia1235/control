package ru.rasulov.customfields.api.dto.screen;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.common.api.dto.screen.FieldPlace;

/**
 * The part of a write target that is common to every screen: the tab (id as text) and the place, with the anchor for
 * AFTER. Joined with {@code {screenId}} it is an element of {@code add_field_to_screens.screens[]}, joined with
 * {@code {fieldId}} an element of {@code edit_screen_layout.moves[]}.
 */
public final class TargetPlacement {

    private final String tab;
    private final FieldPlace place;
    private final String anchor;

    public TargetPlacement(String tab, FieldPlace place, String anchor) {
        this.tab = tab;
        this.place = place;
        this.anchor = anchor;
    }

    @JsonProperty("tab")
    public String getTab() {
        return tab;
    }

    @JsonProperty("place")
    public FieldPlace getPlace() {
        return place;
    }

    /** Only for AFTER. */
    @JsonProperty("anchor")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getAnchor() {
        return anchor;
    }
}
