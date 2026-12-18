package ru.rasulov.common.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A project in the {@code list_projects} answer. Issue types are expanded only for an unambiguous project match. */
public final class ProjectResponse {

    private final String key;
    private final String name;
    private final boolean issueTypesIncluded;
    private final int issueTypesTotal;
    private final List<String> issueTypes;
    private final Map<String, String> issueTypeTranslations;

    public ProjectResponse(String key, String name, boolean issueTypesIncluded, int issueTypesTotal,
                           List<String> issueTypes, Map<String, String> issueTypeTranslations) {
        this.key = key;
        this.name = name;
        this.issueTypesIncluded = issueTypesIncluded;
        this.issueTypesTotal = issueTypesTotal;
        this.issueTypes = Immutables.listOf(issueTypes);
        this.issueTypeTranslations = issueTypeTranslations.isEmpty() ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(issueTypeTranslations));
    }

    @JsonProperty("key")
    public String getKey() {
        return key;
    }

    @JsonProperty("name")
    public String getName() {
        return name;
    }

    /** False when several projects matched; narrow the query to one project before inspecting its issue types. */
    @JsonProperty("issueTypesIncluded")
    public boolean isIssueTypesIncluded() {
        return issueTypesIncluded;
    }

    @JsonProperty("issueTypesTotal")
    public int getIssueTypesTotal() {
        return issueTypesTotal;
    }

    @JsonProperty("issueTypes")
    public List<String> getIssueTypes() {
        return issueTypes;
    }

    @JsonProperty("issueTypeTranslations")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, String> getIssueTypeTranslations() {
        return issueTypeTranslations;
    }
}
