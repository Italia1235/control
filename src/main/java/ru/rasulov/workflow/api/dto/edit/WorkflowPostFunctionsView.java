package ru.rasulov.workflow.api.dto.edit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.common.api.dto.Immutables;

import java.util.List;

/**
 * Output of {@code get_workflow_postfunctions}: the post-functions of the unconditional result of every transition of
 * one version of a workflow, in descriptor order. Other functions are reported by class name without their arguments.
 */
public final class WorkflowPostFunctionsView {
    private final String workflow;
    private final String version;
    private final String revision;
    private final boolean otherDetailsTruncated;
    private final List<TransitionPostFunctions> transitions;

    public WorkflowPostFunctionsView(String workflow, String version, String revision,
                                     List<TransitionPostFunctions> transitions) {
        this(workflow, version, revision, false, transitions);
    }

    public WorkflowPostFunctionsView(String workflow, String version, String revision, boolean otherDetailsTruncated,
                                     List<TransitionPostFunctions> transitions) {
        this.workflow = workflow;
        this.version = version;
        this.revision = revision;
        this.otherDetailsTruncated = otherDetailsTruncated;
        this.transitions = Immutables.listOf(transitions);
    }

    @JsonProperty("workflow") public String getWorkflow() { return workflow; }
    @JsonProperty("version") public String getVersion() { return version; }
    /** The revision of get_workflow for the same workflow: pass it as expectedRevision. */
    @JsonProperty("revision") public String getRevision() { return revision; }
    @JsonProperty("otherDetailsTruncated") public boolean isOtherDetailsTruncated() { return otherDetailsTruncated; }
    @JsonProperty("transitions") public List<TransitionPostFunctions> getTransitions() { return transitions; }

    /** One transition; {@code kind} is INITIAL, LOCAL, GLOBAL or COMMON of the transition itself. */
    public static final class TransitionPostFunctions {
        private final int actionId;
        private final String name;
        private final String kind;
        private final boolean hasConditionalResults;
        private final List<PostFunctionNode> postFunctions;

        public TransitionPostFunctions(int actionId, String name, String kind, boolean hasConditionalResults,
                                       List<PostFunctionNode> postFunctions) {
            this.actionId = actionId;
            this.name = name;
            this.kind = kind;
            this.hasConditionalResults = hasConditionalResults;
            this.postFunctions = Immutables.listOf(postFunctions);
        }

        @JsonProperty("actionId") public int getActionId() { return actionId; }
        @JsonProperty("name") public String getName() { return name; }
        @JsonProperty("kind") public String getKind() { return kind; }
        @JsonProperty("hasConditionalResults") public boolean getHasConditionalResults() { return hasConditionalResults; }
        @JsonProperty("postFunctions") public List<PostFunctionNode> getPostFunctions() { return postFunctions; }
    }

    /**
     * One function. {@code kind}: UPDATE_ISSUE_FIELD (fills {@code fieldId} and {@code value}), ASSIGN_TO_REPORTER,
     * ASSIGN_TO_CURRENT_USER, STANDARD (Jira's own functions) or OTHER (everything else, with {@code className}).
     */
    public static final class PostFunctionNode {
        private final int position;
        private final String kind;
        private final String className;
        private final String cannedScript;
        private final String fieldId;
        private final String value;
        private final String fingerprint;
        private final boolean removable;
        private final String functionId;
        private final OtherRuleDetails details;

        public PostFunctionNode(int position, String kind, String className, String fieldId, String value) {
            this(position, kind, className, null, fieldId, value, null, false, null, null);
        }

        public PostFunctionNode(int position, String kind, String className, String cannedScript, String fieldId,
                                String value, String fingerprint, boolean removable, String functionId,
                                OtherRuleDetails details) {
            this.position = position;
            this.kind = kind;
            this.className = className;
            this.cannedScript = cannedScript;
            this.fieldId = fieldId;
            this.value = value;
            this.fingerprint = fingerprint;
            this.removable = removable;
            this.functionId = functionId;
            this.details = details;
        }

        @JsonProperty("position") public int getPosition() { return position; }
        @JsonProperty("kind") public String getKind() { return kind; }
        @JsonProperty("className") public String getClassName() { return className; }
        @JsonProperty("cannedScript") public String getCannedScript() { return cannedScript; }
        @JsonProperty("fieldId") public String getFieldId() { return fieldId; }
        @JsonProperty("value") public String getValue() { return value; }
        @JsonProperty("fingerprint") public String getFingerprint() { return fingerprint; }
        @JsonProperty("removable") public boolean isRemovable() { return removable; }
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("functionId") public String getFunctionId() { return functionId; }
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("details") public OtherRuleDetails getDetails() { return details; }
    }
}
