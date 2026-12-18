package ru.rasulov.common.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** An issue type in the {@code list_issue_types} answer. */
public final class IssueTypeResponse {

    private final String id;
    private final String name;
    private final String description;
    private final boolean subtask;
    private final String translatedName;
    private final String translatedDescription;

    public IssueTypeResponse(String id, String name, String description, boolean subtask,
                             String translatedName, String translatedDescription) {
        this.id = id;
        this.name = name;
        this.description = description;
        this.subtask = subtask;
        this.translatedName = translatedName;
        this.translatedDescription = translatedDescription;
    }

    @JsonProperty("id")
    public String getId() {
        return id;
    }

    @JsonProperty("name")
    public String getName() {
        return name;
    }

    @JsonProperty("description")
    public String getDescription() {
        return description;
    }

    @JsonProperty("subtask")
    public boolean isSubtask() {
        return subtask;
    }

    @JsonProperty("translatedName")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getTranslatedName() {
        return translatedName;
    }

    @JsonProperty("translatedDescription")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getTranslatedDescription() {
        return translatedDescription;
    }
}
