package ru.rasulov.customfields.api.dto.screen;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.common.api.dto.screen.FieldPlace;

/** Where {@code ensurePlacement} puts the field: the tab and the place, with the anchor for {@code AFTER}. */
public final class FieldDestination {

    private final long tabId;
    private final String tabName;
    private final FieldPlace place;
    private final String anchor;

    public FieldDestination(long tabId, String tabName, FieldPlace place, String anchor) {
        this.tabId = tabId;
        this.tabName = tabName;
        this.place = place;
        this.anchor = anchor;
    }

    @JsonProperty("tabId")
    public long getTabId() {
        return tabId;
    }

    @JsonProperty("tabName")
    public String getTabName() {
        return tabName;
    }

    @JsonProperty("place")
    public FieldPlace getPlace() {
        return place;
    }

    /** Only for {@code AFTER}. */
    @JsonProperty("anchor")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getAnchor() {
        return anchor;
    }
}
