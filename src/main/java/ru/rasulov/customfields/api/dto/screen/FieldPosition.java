package ru.rasulov.customfields.api.dto.screen;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Where a field stands on a screen: the tab and Jira's native position, as {@code get_screen_contents} shows it. */
public final class FieldPosition {

    private final long tabId;
    private final String tabName;
    private final int position;

    public FieldPosition(long tabId, String tabName, int position) {
        this.tabId = tabId;
        this.tabName = tabName;
        this.position = position;
    }

    @JsonProperty("tabId")
    public long getTabId() {
        return tabId;
    }

    @JsonProperty("tabName")
    public String getTabName() {
        return tabName;
    }

    @JsonProperty("position")
    public int getPosition() {
        return position;
    }
}
