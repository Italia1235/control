package ru.rasulov.workflow.api.dto.edit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.common.api.dto.Immutables;

import java.util.List;

/**
 * Output of {@code get_workflow_conditions}: the conditions of every transition of one version of a workflow as a tree
 * in descriptor order. Recognizes supported native Jira and ScriptRunner conditions. Other conditions are reported
 * without their raw arguments.
 */
public final class WorkflowConditionsView {
    /** A Jira {@code UserInGroupCondition} in the captured form. */
    public static final String GROUP = "GROUP";
    /** A ScriptRunner "Project role(s) condition" in the captured form. */
    public static final String PROJECT_ROLE = "PROJECT_ROLE";
    public static final String ONLY_REPORTER = "ONLY_REPORTER";
    public static final String ONLY_ASSIGNEE = "ONLY_ASSIGNEE";
    public static final String HIDE_TRANSITION = "HIDE_TRANSITION";
    public static final String USERS = "USERS";
    public static final String USER_IN_FIELDS = "USER_IN_FIELDS";
    /** The Control condition "issue in previous status" in the exact form that {@code configure_workflow} writes. */
    public static final String PREVIOUS_STATUS = "PREVIOUS_STATUS";
    /** A nested or root group of conditions joined by AND or OR. */
    public static final String COMPOUND = "COMPOUND";
    /** Every other condition. */
    public static final String OTHER = "OTHER";

    private final String workflow;
    private final String version;
    private final String revision;
    private final ScriptRunnerStatus scriptRunner;
    private final boolean otherDetailsTruncated;
    private final List<TransitionConditions> transitions;

    public WorkflowConditionsView(String workflow, String version, String revision, ScriptRunnerStatus scriptRunner,
                                  List<TransitionConditions> transitions) {
        this(workflow, version, revision, scriptRunner, false, transitions);
    }

    public WorkflowConditionsView(String workflow, String version, String revision, ScriptRunnerStatus scriptRunner,
                                  boolean otherDetailsTruncated, List<TransitionConditions> transitions) {
        this.workflow = workflow;
        this.version = version;
        this.revision = revision;
        this.scriptRunner = scriptRunner;
        this.otherDetailsTruncated = otherDetailsTruncated;
        this.transitions = Immutables.listOf(transitions);
    }

    @JsonProperty("workflow") public String getWorkflow() { return workflow; }
    @JsonProperty("version") public String getVersion() { return version; }
    /** The revision of get_workflow for the same workflow: pass it as expectedRevision. */
    @JsonProperty("revision") public String getRevision() { return revision; }
    @JsonProperty("scriptRunner") public ScriptRunnerStatus getScriptRunner() { return scriptRunner; }
    @JsonProperty("otherDetailsTruncated") public boolean isOtherDetailsTruncated() { return otherDetailsTruncated; }
    @JsonProperty("transitions") public List<TransitionConditions> getTransitions() { return transitions; }

    /** One transition with the root of its conditions; {@code root} is null when the transition has none. */
    public static final class TransitionConditions {
        private final int actionId;
        private final String name;
        private final ConditionNode root;
        private final String expression;

        public TransitionConditions(int actionId, String name, ConditionNode root) {
            this.actionId = actionId;
            this.name = name;
            this.root = root;
            this.expression = root == null ? null : ConditionExpressions.of(root);
        }

        @JsonProperty("actionId") public int getActionId() { return actionId; }
        @JsonProperty("name") public String getName() { return name; }
        @JsonProperty("root") public ConditionNode getRoot() { return root; }
        /** The whole tree as one string with parentheses around every group; null when the transition has no conditions. */
        @JsonProperty("expression") public String getExpression() { return expression; }
    }

    /** A role of a PROJECT_ROLE node; {@code name} is null when Jira has no such role any more. */
    public static final class RoleRef {
        private final long id;
        private final String name;

        public RoleRef(long id, String name) {
            this.id = id;
            this.name = name;
        }

        @JsonProperty("id") public long getId() { return id; }
        @JsonProperty("name") public String getName() { return name; }
    }

    /**
     * One node. {@code position} counts from 1 inside its parent (the root is 1). GROUP fills {@code group};
     * PROJECT_ROLE fills {@code roleIds}, {@code roles} and {@code inverted}; COMPOUND fills {@code operator} and
     * {@code children}; OTHER fills {@code type}, {@code className} and {@code cannedScript}. USERS fills
     * {@code userKeys}, USER_IN_FIELDS fills {@code fieldIds}, and both fill {@code inverted}. PREVIOUS_STATUS fills
     * {@code statusId}, {@code statusName} (the current name of the status; null when Jira has no such status any more),
     * {@code mode} ({@code IMMEDIATELY_PREVIOUS} or {@code ANY_PREVIOUS}); it is ScriptRunner's built-in condition
     * "Checks the issue has been in a status previously", which has no inversion.
     */
    public static final class ConditionNode {
        private final int position;
        private final String kind;
        private final String operator;
        private final List<ConditionNode> children;
        private final String group;
        private final List<Long> roleIds;
        private final List<RoleRef> roles;
        private final Boolean inverted;
        private final String type;
        private final String className;
        private final String cannedScript;
        private final List<String> userKeys;
        private final List<String> fieldIds;
        private final String statusId;
        private final String statusName;
        private final String mode;
        private final List<Integer> path;
        private final String fingerprint;
        private final String functionId;
        private final OtherRuleDetails details;

        private ConditionNode(int position, String kind, String operator, List<ConditionNode> children, String group,
                              List<Long> roleIds, List<RoleRef> roles, Boolean inverted, String type, String className,
                              String cannedScript, List<String> userKeys, List<String> fieldIds) {
            this(position, kind, operator, children, group, roleIds, roles, inverted, type, className, cannedScript,
                    userKeys, fieldIds, null, null, null, List.of(), null, null, null);
        }

        private ConditionNode(int position, String kind, String operator, List<ConditionNode> children, String group,
                              List<Long> roleIds, List<RoleRef> roles, Boolean inverted, String type, String className,
                              String cannedScript, List<String> userKeys, List<String> fieldIds,
                              String statusId, String statusName, String mode,
                              List<Integer> path, String fingerprint, String functionId, OtherRuleDetails details) {
            this.position = position;
            this.kind = kind;
            this.operator = operator;
            this.children = children == null ? null : Immutables.listOf(children);
            this.group = group;
            this.roleIds = roleIds == null ? null : Immutables.listOf(roleIds);
            this.roles = roles == null ? null : Immutables.listOf(roles);
            this.inverted = inverted;
            this.type = type;
            this.className = className;
            this.cannedScript = cannedScript;
            this.userKeys = userKeys == null ? null : Immutables.listOf(userKeys);
            this.fieldIds = fieldIds == null ? null : Immutables.listOf(fieldIds);
            this.statusId = statusId;
            this.statusName = statusName;
            this.mode = mode;
            this.path = Immutables.listOf(path);
            this.fingerprint = fingerprint;
            this.functionId = functionId;
            this.details = details;
        }

        public ConditionNode withAddressing(List<Integer> path, String fingerprint, String functionId, OtherRuleDetails details) {
            return new ConditionNode(position, kind, operator, children, group, roleIds, roles, inverted, type, className,
                    cannedScript, userKeys, fieldIds, statusId, statusName, mode, path, fingerprint, functionId, details);
        }

        public static ConditionNode compound(int position, String operator, List<ConditionNode> children) {
            return new ConditionNode(position, COMPOUND, operator, children, null, null, null, null, null, null, null, null, null);
        }

        public static ConditionNode group(int position, String group) {
            return new ConditionNode(position, GROUP, null, null, group, null, null, null, null, null, null, null, null);
        }

        public static ConditionNode projectRole(int position, List<Long> roleIds, List<RoleRef> roles, boolean inverted) {
            return new ConditionNode(position, PROJECT_ROLE, null, null, null, roleIds, roles, inverted, null, null, null, null, null);
        }

        public static ConditionNode onlyReporter(int position) {
            return new ConditionNode(position, ONLY_REPORTER, null, null, null, null, null, null, null, null, null, null, null);
        }

        public static ConditionNode onlyAssignee(int position) {
            return new ConditionNode(position, ONLY_ASSIGNEE, null, null, null, null, null, null, null, null, null, null, null);
        }

        public static ConditionNode hideTransition(int position) {
            return new ConditionNode(position, HIDE_TRANSITION, null, null, null, null, null, null, null, null, null, null, null);
        }

        public static ConditionNode users(int position, List<String> userKeys, boolean inverted) {
            return new ConditionNode(position, USERS, null, null, null, null, null, inverted, null, null, null, userKeys, null);
        }

        public static ConditionNode userInFields(int position, List<String> fieldIds, boolean inverted) {
            return new ConditionNode(position, USER_IN_FIELDS, null, null, null, null, null, inverted, null, null, null, null, fieldIds);
        }

        public static ConditionNode previousStatus(int position, String statusId, String statusName, String mode) {
            return new ConditionNode(position, PREVIOUS_STATUS, null, null, null, null, null, null, null, null, null, null, null,
                    statusId, statusName, mode, List.of(), null, null, null);
        }

        public static ConditionNode other(int position, String type, String className, String cannedScript) {
            return new ConditionNode(position, OTHER, null, null, null, null, null, null, type, className, cannedScript, null, null);
        }

        @JsonProperty("position") public int getPosition() { return position; }
        @JsonProperty("kind") public String getKind() { return kind; }
        /** COMPOUND: {@code AND} or {@code OR}. */
        @JsonProperty("operator") public String getOperator() { return operator; }
        @JsonProperty("children") public List<ConditionNode> getChildren() { return children; }
        @JsonProperty("group") public String getGroup() { return group; }
        @JsonProperty("roleIds") public List<Long> getRoleIds() { return roleIds; }
        @JsonProperty("roles") public List<RoleRef> getRoles() { return roles; }
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("userKeys") public List<String> getUserKeys() { return userKeys; }
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("fieldIds") public List<String> getFieldIds() { return fieldIds; }
        /** True when the corresponding membership check is inverted. */
        @JsonProperty("inverted") public Boolean getInverted() { return inverted; }
        @JsonProperty("type") public String getType() { return type; }
        @JsonProperty("className") public String getClassName() { return className; }
        @JsonProperty("cannedScript") public String getCannedScript() { return cannedScript; }
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("statusId") public String getStatusId() { return statusId; }
        /** PREVIOUS_STATUS: the current name of the status; absent when Jira has no such status any more. */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("statusName") public String getStatusName() { return statusName; }
        /** PREVIOUS_STATUS: {@code IMMEDIATELY_PREVIOUS} or {@code ANY_PREVIOUS}. */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("mode") public String getMode() { return mode; }
        @JsonProperty("path") public List<Integer> getPath() { return path; }
        @JsonProperty("fingerprint") public String getFingerprint() { return fingerprint; }
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("functionId") public String getFunctionId() { return functionId; }
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("details") public OtherRuleDetails getDetails() { return details; }
    }
}
