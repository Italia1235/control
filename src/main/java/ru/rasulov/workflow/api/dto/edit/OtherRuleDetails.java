package ru.rasulov.workflow.api.dto.edit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * Bounded, redacted summary of an {@code OTHER} workflow rule (validator, condition or post-function) without raw XML.
 * All optional keys are omitted from JSON when {@code null}.
 */
public final class OtherRuleDetails {

    private final String note;
    private final String scriptPath;
    private final String scriptPreview;
    private final Integer scriptLength;
    private final Boolean scriptTruncated;
    private final Map<String, String> parameters;
    private final Boolean parametersTruncated;
    private final Boolean redacted;
    private final Boolean omittedDueToBudget;

    public OtherRuleDetails(String note, String scriptPath, String scriptPreview, Integer scriptLength,
                            Boolean scriptTruncated, Map<String, String> parameters, Boolean parametersTruncated,
                            Boolean redacted, Boolean omittedDueToBudget) {
        this.note = note;
        this.scriptPath = scriptPath;
        this.scriptPreview = scriptPreview;
        this.scriptLength = scriptLength;
        this.scriptTruncated = scriptTruncated;
        this.parameters = parameters == null || parameters.isEmpty() ? null
                : Collections.unmodifiableMap(new TreeMap<String, String>(parameters));
        this.parametersTruncated = parametersTruncated;
        this.redacted = redacted;
        this.omittedDueToBudget = omittedDueToBudget;
    }

    public static OtherRuleDetails omittedDueToBudget() {
        return new OtherRuleDetails(null, null, null, null, null, null, null, null, Boolean.TRUE);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("note")
    public String getNote() { return note; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("scriptPath")
    public String getScriptPath() { return scriptPath; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("scriptPreview")
    public String getScriptPreview() { return scriptPreview; }

    /** Length of the inline script after secret redaction and before truncation. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("scriptLength")
    public Integer getScriptLength() { return scriptLength; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("scriptTruncated")
    public Boolean getScriptTruncated() { return scriptTruncated; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("parameters")
    public Map<String, String> getParameters() { return parameters; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("parametersTruncated")
    public Boolean getParametersTruncated() { return parametersTruncated; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("redacted")
    public Boolean getRedacted() { return redacted; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("omittedDueToBudget")
    public Boolean getOmittedDueToBudget() { return omittedDueToBudget; }
}
