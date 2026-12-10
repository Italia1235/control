package ru.rasulov.screens.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/** One screen of the Jira screen catalog: identity and size only, never its fields. */
public final class ScreenListEntry {
    private final Long id;
    private final String name;
    private final String description;
    private final int tabCount;
    private final int fieldCount;

    public ScreenListEntry(Long id, String name, String description, int tabCount, int fieldCount) {
        this.id = id;
        this.name = name;
        this.description = description;
        this.tabCount = tabCount;
        this.fieldCount = fieldCount;
    }

    @JsonProperty("id") public Long getId() { return id; }
    @JsonProperty("name") public String getName() { return name; }
    @JsonProperty("description") public String getDescription() { return description; }
    @JsonProperty("tabCount") public int getTabCount() { return tabCount; }
    @JsonProperty("fieldCount") public int getFieldCount() { return fieldCount; }
}
