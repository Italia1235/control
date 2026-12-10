package ru.rasulov.screens.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.common.api.dto.Immutables;

import java.util.List;

/** Screens matching a {@code list_screens} query; {@code total} counts every match, {@code screens} only the first page. */
public final class ScreenListResponse {
    private final int total;
    private final List<ScreenListEntry> screens;

    public ScreenListResponse(int total, List<ScreenListEntry> screens) {
        this.total = total;
        this.screens = Immutables.listOf(screens);
    }

    @JsonProperty("total") public int getTotal() { return total; }
    @JsonProperty("screens") public List<ScreenListEntry> getScreens() { return screens; }
}
