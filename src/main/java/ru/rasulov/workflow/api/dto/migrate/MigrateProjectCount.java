package ru.rasulov.workflow.api.dto.migrate;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Issues of one project that are on the source step. */
public final class MigrateProjectCount {

    private final String key;
    private final int issueCount;

    public MigrateProjectCount(String key, int issueCount) {
        this.key = key;
        this.issueCount = issueCount;
    }

    @JsonProperty("key")
    public String getKey() { return key; }

    @JsonProperty("issueCount")
    public int getIssueCount() { return issueCount; }
}
