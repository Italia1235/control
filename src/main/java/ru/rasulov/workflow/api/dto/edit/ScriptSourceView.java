package ru.rasulov.workflow.api.dto.edit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Output of {@code get_script_source}: the text of one script after redaction of secrets, at most
 * {@link #MAX_TEXT_CHARS} characters of it. {@code length} is the length of the redacted text before the cut, so a
 * reader sees that the text is cut without learning how long a redacted secret was.
 */
public final class ScriptSourceView {

    /** Where the text came from: a file inside the script roots, or the inline script of a workflow rule. */
    public static final String FILE = "FILE";
    public static final String INLINE = "INLINE";
    /** The most characters of {@code text} one answer carries. */
    public static final int MAX_TEXT_CHARS = 100_000;

    private final String origin;
    private final String scriptPath;
    private final String root;
    private final String text;
    private final int length;
    private final boolean truncated;
    private final boolean redacted;
    private final String workflow;
    private final String version;
    private final Integer actionId;
    private final String ruleType;
    private final String fingerprint;

    public ScriptSourceView(String origin, String scriptPath, String root, String text, int length, boolean truncated,
                            boolean redacted, String workflow, String version, Integer actionId, String ruleType,
                            String fingerprint) {
        this.origin = origin;
        this.scriptPath = scriptPath;
        this.root = root;
        this.text = text;
        this.length = length;
        this.truncated = truncated;
        this.redacted = redacted;
        this.workflow = workflow;
        this.version = version;
        this.actionId = actionId;
        this.ruleType = ruleType;
        this.fingerprint = fingerprint;
    }

    /** This view addressed to the rule that it was read from. */
    public ScriptSourceView forRule(String workflow, String version, int actionId, String ruleType, String fingerprint) {
        return new ScriptSourceView(origin, scriptPath, root, text, length, truncated, redacted, workflow, version,
                Integer.valueOf(actionId), ruleType, fingerprint);
    }

    @JsonProperty("origin") public String getOrigin() { return origin; }
    @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("scriptPath") public String getScriptPath() { return scriptPath; }
    @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("root") public String getRoot() { return root; }
    @JsonProperty("text") public String getText() { return text; }
    @JsonProperty("length") public int getLength() { return length; }
    @JsonProperty("truncated") public boolean isTruncated() { return truncated; }
    @JsonProperty("redacted") public boolean isRedacted() { return redacted; }
    @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("workflow") public String getWorkflow() { return workflow; }
    @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("version") public String getVersion() { return version; }
    @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("actionId") public Integer getActionId() { return actionId; }
    @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("ruleType") public String getRuleType() { return ruleType; }
    @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("fingerprint") public String getFingerprint() { return fingerprint; }
}
