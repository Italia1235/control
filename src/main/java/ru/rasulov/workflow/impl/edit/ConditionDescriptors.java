package ru.rasulov.workflow.impl.edit;

import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.ConditionsDescriptor;
import com.opensymphony.workflow.loader.DescriptorFactory;
import com.opensymphony.workflow.loader.RestrictionDescriptor;
import ru.rasulov.workflow.api.dto.edit.EditErrorCode;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.RoleRef;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.regex.Pattern;

/**
 * The supported Jira and ScriptRunner conditions as they stand in a workflow descriptor: recognition, tree read-out,
 * idempotence and append operations. Knows only the descriptor, never ScriptRunner.
 */
final class ConditionDescriptors {

    static final String GROUP_CLASS = "com.atlassian.jira.workflow.condition.UserInGroupCondition";
    static final String ROLE_CANNED = "com.onresolve.scriptrunner.canned.jira.workflow.conditions.ProjectRoleCondition";
    static final String ROLE_CLASS = "com.onresolve.jira.groovy.GroovyCondition";
    /** Joins several role ids in {@code FIELD_PROJECT_ROLE_IDS}, as captured on ScriptRunner 9.46.0. */
    static final String SEPARATOR = "|||";
    /** The value of {@code FIELD_INVERT_CONDITION} when the box is ticked, as captured; unticked is the empty string. */
    static final String INVERT_ON = "on";

    private static final String ARG_CLASS = "class.name";
    private static final String ARG_GROUP = "group";
    private static final String ARG_ROLES = "FIELD_PROJECT_ROLE_IDS";
    private static final String ARG_FUNCTION_ID = "FIELD_FUNCTION_ID";
    private static final String ARG_INVERT = "FIELD_INVERT_CONDITION";
    private static final String ARG_CANNED = "canned-script";
    private static final String TYPE_CLASS = "class";
    private static final String AND = "AND";
    private static final String OR = "OR";
    private static final Pattern ROLE_ID = Pattern.compile("[0-9]{1,18}");
    private static final Pattern CUSTOM_FIELD_ID = Pattern.compile("customfield_[0-9]+");
    private static final Pattern LIST_SEPARATOR = Pattern.compile(Pattern.quote(SEPARATOR));
    static final Set<String> USER_SYSTEM_FIELDS = Set.of("assignee", "reporter", "watches");

    /** The arguments of the captured forms: no other argument, no other type. */
    private static final Set<String> NATIVE_ARGS = Set.of(ARG_CLASS);
    private static final Set<String> GROUP_ARGS = Collections.unmodifiableSet(new LinkedHashSet<String>(
            Arrays.asList(ARG_CLASS, ARG_GROUP)));
    private static final Set<String> ROLE_ARGS = Collections.unmodifiableSet(new LinkedHashSet<String>(
            Arrays.asList(ARG_ROLES, ARG_FUNCTION_ID, ARG_INVERT, ARG_CANNED, ARG_CLASS)));

    private static final Function<String, String> NO_STATUS_NAMES = id -> null;
    static final String PREVIOUS_STATUS_CANNED = "com.onresolve.scriptrunner.canned.jira.workflow.conditions.PreviousStatusCondition";
    private static final String ARG_STATUS_ID = "FIELD_STATUS_ID";
    private static final String ARG_IMMEDIATELY_PREVIOUS = "FIELD_IMMEDIATELY_PREVIOUS";
    private static final Set<String> PREVIOUS_STATUS_ARGS = Set.of(ARG_CLASS, ARG_CANNED, ARG_FUNCTION_ID, ARG_STATUS_ID, ARG_IMMEDIATELY_PREVIOUS);
    /** The Jira ID of a status: 1 to 18 digits. */
    static final Pattern STATUS_ID = Pattern.compile("[0-9]{1,18}");

    enum Outcome { ADD, UNCHANGED, UNSUPPORTED }

    /**
     * Which statuses of the history count for ScriptRunner's previous-status condition: IMMEDIATELY_PREVIOUS (its box
     * ticked) is the status the issue came from at its last status change; ANY_PREVIOUS is any status the issue has ever
     * been in, the current stay included.
     */
    enum PreviousMode {
        IMMEDIATELY_PREVIOUS, ANY_PREVIOUS;

        /** The mode of this exact name; null for anything else. */
        static PreviousMode of(String name) {
            for (PreviousMode mode : values()) if (mode.name().equals(name)) return mode;
            return null;
        }
    }

    enum NativeCondition {
        REPORTER("only_reporter", "AllowOnlyReporter"),
        ASSIGNEE("only_assignee", "AllowOnlyAssignee"),
        HIDE("hide_transition", "AlwaysFalseCondition");

        final String template;
        final String className;

        NativeCondition(String template, String className) {
            this.template = template;
            this.className = "com.atlassian.jira.workflow.condition." + className;
        }

        static NativeCondition forTemplate(String template) {
            if (REPORTER.template.equals(template)) return REPORTER;
            if (ASSIGNEE.template.equals(template)) return ASSIGNEE;
            if (HIDE.template.equals(template)) return HIDE;
            return null;
        }

        ConditionNode describe(int position) {
            return switch (this) {
                case REPORTER -> ConditionNode.onlyReporter(position);
                case ASSIGNEE -> ConditionNode.onlyAssignee(position);
                case HIDE -> ConditionNode.hideTransition(position);
            };
        }
    }

    enum UserTemplate {
        USERS("users", "UserCondition", "FIELD_USER_IDS", ARG_INVERT),
        FIELDS("user_in_fields", "UserInFieldCondition", "FIELD_USER_IN_FIELDS", "FIELD_USERS_NOT_IN");

        final String template, cannedClass, listArg, invertArg;
        final Set<String> args;

        UserTemplate(String template, String cannedClass, String listArg, String invertArg) {
            this.template = template;
            this.cannedClass = "com.onresolve.scriptrunner.canned.jira.workflow.conditions." + cannedClass;
            this.listArg = listArg;
            this.invertArg = invertArg;
            this.args = Set.of(ARG_CLASS, ARG_CANNED, ARG_FUNCTION_ID, listArg, invertArg);
        }

        static UserTemplate forTemplate(String template) {
            if (USERS.template.equals(template)) return USERS;
            if (FIELDS.template.equals(template)) return FIELDS;
            return null;
        }

        boolean acceptsId(String id) {
            return this == USERS ? !id.isBlank() && id.indexOf('|') < 0 && id.equals(id.trim())
                    : USER_SYSTEM_FIELDS.contains(id) || CUSTOM_FIELD_ID.matcher(id).matches();
        }
    }

    record UserList(UserTemplate template, List<String> ids, boolean inverted) {
        ConditionNode describe(int position) {
            return template == UserTemplate.USERS ? ConditionNode.users(position, ids, inverted)
                    : ConditionNode.userInFields(position, ids, inverted);
        }
    }

    /** A recognized ScriptRunner {@code previous_status} condition: the status ID and the mode. */
    record PreviousStatus(String statusId, PreviousMode mode) {
        ConditionNode describe(int position, String statusName) {
            return ConditionNode.previousStatus(position, statusId, statusName, mode.name());
        }

        @Override public String toString() {
            return "previous_status statusId " + statusId + " mode " + mode;
        }
    }

    record Candidate(String group, List<Long> roleIds, boolean invert, NativeCondition nativeCondition, UserList userList,
                     PreviousStatus previousStatus) {
        static Candidate group(String group) {
            return new Candidate(group, null, false, null, null, null);
        }

        static Candidate roles(List<Long> roleIds, boolean invert) {
            return new Candidate(null, List.copyOf(roleIds), invert, null, null, null);
        }

        static Candidate nativeCondition(NativeCondition nativeCondition) {
            return new Candidate(null, null, false, nativeCondition, null, null);
        }

        static Candidate users(UserTemplate template, List<String> ids, boolean invert) {
            return new Candidate(null, null, false, null, new UserList(template, List.copyOf(ids), invert), null);
        }

        static Candidate previousStatus(String statusId, PreviousMode mode) {
            return new Candidate(null, null, false, null, null, new PreviousStatus(statusId, mode));
        }

        boolean usesScriptRunner() {
            return roleIds != null || userList != null || previousStatus != null;
        }

        boolean isGroup() {
            return group != null;
        }

        String functionIdSeed() {
            return userList == null ? toString() : userList.template.template + ":" + userList.inverted + ":"
                    + String.join(SEPARATOR, userList.ids);
        }

        @Override public String toString() {
            if (nativeCondition != null) return nativeCondition.template;
            if (previousStatus != null) return previousStatus.toString();
            if (userList != null) return userList.template.template + " " + userList.ids + (userList.inverted ? " (inverted)" : "");
            // Also used as the seed of existing ScriptRunner function IDs.
            return "Candidate[group=" + group + ", roleIds=" + roleIds + ", invert=" + invert + "]";
        }
    }

    /** {@code reason} says why the descriptor is refused; {@code groupInRoot}: a GROUP is a direct child of the AND root. */
    record Check(Outcome outcome, String reason, boolean groupInRoot) { }

    /** A recognized ScriptRunner role condition. */
    private record RoleForm(List<Long> ids, boolean inverted) { }

    private ConditionDescriptors() { }

    // ---- reading ------------------------------------------------------------------------------------------------

    /** The root of the transition's conditions as a tree; null when the transition has none. */
    static ConditionNode read(ActionDescriptor action, LongFunction<String> roleName) {
        return read(action, roleName, NO_STATUS_NAMES, new RuleDescriptorSupport.Budget());
    }

    /** The root of the transition's conditions as a tree; {@code statusName} gives the current name of a status ID, null when there is none. */
    static ConditionNode read(ActionDescriptor action, LongFunction<String> roleName, Function<String, String> statusName) {
        return read(action, roleName, statusName, new RuleDescriptorSupport.Budget());
    }

    /** The root of the transition's conditions as a tree, sharing one per-response budget for OTHER details. */
    static ConditionNode read(ActionDescriptor action, LongFunction<String> roleName, Function<String, String> statusName,
                              RuleDescriptorSupport.Budget budget) {
        ConditionsDescriptor root = root(action);
        return root == null ? null : compound(root, 1, List.of(), roleName, statusName, budget);
    }

    /** The single conditions of the transition's restriction at every depth, in descriptor order; the groups are not among them. */
    static List<ConditionDescriptor> leaves(ActionDescriptor action) {
        List<ConditionDescriptor> leaves = new ArrayList<ConditionDescriptor>();
        ConditionsDescriptor root = root(action);
        if (root != null) collectLeaves(root, leaves);
        return leaves;
    }

    private static void collectLeaves(ConditionsDescriptor group, List<ConditionDescriptor> into) {
        for (Object child : children(group)) {
            if (child instanceof ConditionsDescriptor) collectLeaves((ConditionsDescriptor) child, into);
            else into.add((ConditionDescriptor) child);
        }
    }

    private static ConditionNode compound(ConditionsDescriptor group, int position, List<Integer> path,
                                          LongFunction<String> roleName, Function<String, String> statusName,
                                          RuleDescriptorSupport.Budget budget) {
        List<ConditionNode> children = new ArrayList<ConditionNode>();
        List<String> childFingerprints = new ArrayList<String>();
        int index = 0;
        for (Object child : children(group)) {
            index++;
            List<Integer> childPath = new ArrayList<Integer>(path.size() + 1);
            childPath.addAll(path);
            childPath.add(index);
            ConditionNode node = child instanceof ConditionsDescriptor
                    ? compound((ConditionsDescriptor) child, index, childPath, roleName, statusName, budget)
                    : leaf((ConditionDescriptor) child, index, childPath, roleName, statusName, budget);
            children.add(node);
            childFingerprints.add(node.getFingerprint());
        }
        String op = operator(group);
        String fingerprint = RuleDescriptorSupport.compoundFingerprint(op, childFingerprints);
        return ConditionNode.compound(position, op, children).withAddressing(path, fingerprint, null, null);
    }

    private static ConditionNode leaf(ConditionDescriptor condition, int position, List<Integer> path,
                                      LongFunction<String> roleName, Function<String, String> statusName,
                                      RuleDescriptorSupport.Budget budget) {
        String fingerprint = RuleDescriptorSupport.conditionFingerprint(condition);
        Map<?, ?> args = condition.getArgs();
        String functionId = RuleDescriptorSupport.functionId(args);
        String group = capturedGroup(condition);
        if (group != null) return ConditionNode.group(position, group).withAddressing(path, fingerprint, functionId, null);
        NativeCondition nativeCondition = capturedNative(condition);
        if (nativeCondition != null) return nativeCondition.describe(position).withAddressing(path, fingerprint, functionId, null);
        UserList userList = capturedUserList(condition);
        if (userList != null) return userList.describe(position).withAddressing(path, fingerprint, functionId, null);
        PreviousStatus previous = capturedPreviousStatus(condition);
        if (previous != null) return previous.describe(position, statusName.apply(previous.statusId()))
                .withAddressing(path, fingerprint, functionId, null);
        RoleForm role = capturedRole(condition);
        if (role != null) return describe(Candidate.roles(role.ids(), role.inverted()), position, roleName)
                .withAddressing(path, fingerprint, functionId, null);
        return ConditionNode.other(position, blankToNull(condition.getType()), text(args.get(ARG_CLASS)),
                text(args.get(ARG_CANNED)))
                .withAddressing(path, fingerprint, functionId, RuleDescriptorSupport.extractOtherDetails(args, budget));
    }

    /** The node that reading the descriptor gives for a condition of this candidate, once it has been added. */
    static ConditionNode describe(Candidate candidate, int position, LongFunction<String> roleName) {
        if (candidate.isGroup()) return ConditionNode.group(position, candidate.group());
        if (candidate.nativeCondition() != null) return candidate.nativeCondition().describe(position);
        if (candidate.userList() != null) return candidate.userList().describe(position);
        if (candidate.previousStatus() != null) return candidate.previousStatus().describe(position, null);
        List<RoleRef> refs = new ArrayList<RoleRef>();
        for (Long id : candidate.roleIds()) refs.add(new RoleRef(id, roleName.apply(id)));
        return ConditionNode.projectRole(position, candidate.roleIds(), refs, candidate.invert());
    }

    /** The full root-child node (with path, fingerprint and functionId) that reading gives after {@code apply}. */
    static ConditionNode describe(Candidate candidate, int position, String functionId, LongFunction<String> roleName) {
        ConditionDescriptor descriptor = createCondition(candidate, functionId);
        return describe(candidate, position, roleName).withAddressing(
                List.of(position),
                RuleDescriptorSupport.conditionFingerprint(descriptor),
                RuleDescriptorSupport.functionId(descriptor.getArgs()),
                null);
    }

    // ---- removing -----------------------------------------------------------------------------------------------

    /** What removing a node does to the access to the transition. */
    enum Effect { WIDENS, NARROWS, REMOVES_ALL }

    /** A node of the condition tree as get_workflow_conditions reports it: its 1-based path and its fingerprint. */
    record Address(List<Integer> path, String fingerprint) { }

    /** A node that was removed because the request addressed it; {@code node} is it as it was read, {@code note} the redacted note of an OTHER condition. */
    record Removed(List<Integer> path, ConditionNode node, Effect effect, String note) { }

    /** A group that lost its last child and was removed with it (never the root). */
    record Emptied(List<Integer> path, String operator) { }

    /** A group whose type was set to AND; {@code from} is the type it had, empty when it had none. */
    record Normalized(List<Integer> path, String from) { }

    /** All paths are those of the tree as it was read. {@code cleared}: the root lost all its children, no restrict-to is left. */
    record Removal(List<Removed> removed, List<Emptied> emptied, boolean cleared, List<Normalized> normalized) { }

    private record Cut(ConditionsDescriptor parent, Object child) { }

    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");

    static boolean hasConditions(ActionDescriptor action) {
        return root(action) != null;
    }

    /**
     * Removes the addressed nodes of the transition's tree: every path and fingerprint is checked against the tree as it
     * stands (the version that get_workflow_conditions read) before anything changes, so a refusal leaves the descriptor
     * untouched. A group left without children goes with its last child, up to the root (then no restrict-to is left); a
     * group left with one child, or with several and no type, gets the type AND. Refuses with VALIDATION_ERROR when an
     * address is not the one that was read, and with UNSUPPORTED_DESCRIPTOR when the group that loses a child is neither
     * AND nor OR, because then what the removal does to the access cannot be told.
     */
    static Removal remove(ActionDescriptor action, List<Address> addresses, String label) {
        ConditionsDescriptor root = root(action);
        if (root == null) {
            throw refuse(EditErrorCode.VALIDATION_ERROR, label + " has no conditions, so there is nothing to remove. Read get_workflow_conditions again for this version.");
        }
        ConditionNode tree = read(action, id -> null);
        Map<List<Integer>, ConditionNode> nodes = new HashMap<List<Integer>, ConditionNode>();
        index(tree, nodes);
        List<List<Integer>> paths = new ArrayList<List<Integer>>();
        for (Address address : addresses) {
            if (address == null || address.path() == null || address.fingerprint() == null) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": every removeConditions entry needs a path and an expectedFingerprint.");
            }
            List<Integer> path = new ArrayList<Integer>(address.path());
            ConditionNode node = path.isEmpty() ? null : nodes.get(path);
            if (node == null) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": there is no condition at path " + path + " (paths count from 1; the root has "
                        + "no path, to remove all conditions remove all its children). Read get_workflow_conditions again for this version.");
            }
            if (!FINGERPRINT.matcher(address.fingerprint()).matches()) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": the expectedFingerprint of path " + path + " must be the 64 lowercase hex "
                        + "characters that get_workflow_conditions returned.");
            }
            for (List<Integer> other : paths) {
                if (startsWith(path, other) || startsWith(other, path)) {
                    throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": path " + path + " and path " + other + " in removeConditions are the same node "
                            + "or one lies inside the other; list a node once, and not inside a group that is removed as a whole.");
                }
            }
            if (!node.getFingerprint().equals(address.fingerprint())) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": the condition at path " + path + " is not the one that was read. Nothing is "
                        + "removed. Read get_workflow_conditions again for this version and send the path and fingerprint it returns.");
            }
            paths.add(path);
        }
        paths.sort(ConditionDescriptors::comparePaths);
        Set<List<Integer>> emptied = new HashSet<List<Integer>>();
        vanishes(tree, new HashSet<List<Integer>>(paths), emptied);
        Set<List<Integer>> affected = new HashSet<List<Integer>>();
        List<Removed> removed = new ArrayList<Removed>();
        for (List<Integer> path : paths) {
            List<Integer> top = path;
            while (!top.isEmpty() && emptied.contains(parent(top))) top = parent(top);
            Effect effect = Effect.REMOVES_ALL;
            if (!top.isEmpty()) {
                List<Integer> parent = parent(top);
                String operator = nodes.get(parent).getOperator();
                if (AND.equals(operator)) effect = Effect.WIDENS;
                else if (OR.equals(operator)) effect = Effect.NARROWS;
                else {
                    throw refuse(EditErrorCode.UNSUPPORTED_DESCRIPTOR, label + ": the group at path " + parent + " is joined by '" + operator
                            + "', which is neither AND nor OR, so what removing from it does to the access cannot be told and nothing is removed.");
                }
                affected.add(parent);
            }
            removed.add(new Removed(path, nodes.get(path), effect, note(root, path, nodes.get(path))));
        }
        List<Cut> cuts = new ArrayList<Cut>();
        for (List<Integer> path : paths) cuts.add(cut(root, path));
        List<List<Integer>> emptiedPaths = new ArrayList<List<Integer>>(emptied);
        emptiedPaths.sort(ConditionDescriptors::comparePaths);
        List<Emptied> emptiedGroups = new ArrayList<Emptied>();
        for (List<Integer> path : emptiedPaths) {
            if (path.isEmpty()) continue;
            cuts.add(cut(root, path));
            emptiedGroups.add(new Emptied(path, nodes.get(path).getOperator()));
        }
        List<List<Integer>> affectedPaths = new ArrayList<List<Integer>>(affected);
        affectedPaths.sort(ConditionDescriptors::comparePaths);
        List<ConditionsDescriptor> touched = new ArrayList<ConditionsDescriptor>();
        for (List<Integer> path : affectedPaths) touched.add(groupAt(root, path));

        for (Cut cut : cuts) detach(cut.parent(), cut.child());
        boolean cleared = emptied.contains(Collections.<Integer>emptyList());
        if (cleared) action.setRestriction(null);
        List<Normalized> normalized = new ArrayList<Normalized>();
        for (int i = 0; i < touched.size(); i++) {
            ConditionsDescriptor group = touched.get(i);
            String type = group.getType();
            boolean untyped = type == null || type.isEmpty();
            int left = children(group).size();
            if ((left == 1 && !AND.equals(type)) || (left > 1 && untyped)) {
                group.setType(AND);
                normalized.add(new Normalized(affectedPaths.get(i), untyped ? "" : type));
            }
        }
        return new Removal(removed, emptiedGroups, cleared, normalized);
    }

    private static EditFailure refuse(EditErrorCode code, String message) {
        return new EditFailure(code, message);
    }

    private static void index(ConditionNode node, Map<List<Integer>, ConditionNode> nodes) {
        nodes.put(node.getPath(), node);
        if (node.getChildren() != null) for (ConditionNode child : node.getChildren()) index(child, nodes);
    }

    /** Whether the node (or, for a group, all its children) is removed; collects the groups that are emptied. */
    private static boolean vanishes(ConditionNode node, Set<List<Integer>> gone, Set<List<Integer>> emptied) {
        if (gone.contains(node.getPath())) return true;
        List<ConditionNode> children = node.getChildren();
        if (children == null || children.isEmpty()) return false;
        boolean all = true;
        for (ConditionNode child : children) all &= vanishes(child, gone, emptied);
        if (all) emptied.add(node.getPath());
        return all;
    }

    private static boolean startsWith(List<Integer> path, List<Integer> prefix) {
        return prefix.size() <= path.size() && path.subList(0, prefix.size()).equals(prefix);
    }

    private static List<Integer> parent(List<Integer> path) {
        return new ArrayList<Integer>(path.subList(0, path.size() - 1));
    }

    private static int comparePaths(List<Integer> a, List<Integer> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int order = Integer.compare(a.get(i), b.get(i));
            if (order != 0) return order;
        }
        return Integer.compare(a.size(), b.size());
    }

    private static ConditionsDescriptor groupAt(ConditionsDescriptor root, List<Integer> path) {
        ConditionsDescriptor group = root;
        for (int index : path) group = (ConditionsDescriptor) children(group).get(index - 1);
        return group;
    }

    private static Cut cut(ConditionsDescriptor root, List<Integer> path) {
        ConditionsDescriptor parent = groupAt(root, parent(path));
        return new Cut(parent, children(parent).get(path.get(path.size() - 1) - 1));
    }

    @SuppressWarnings("unchecked")
    private static void detach(ConditionsDescriptor parent, Object child) {
        List<Object> list = parent.getConditions();
        for (java.util.Iterator<Object> it = list.iterator(); it.hasNext(); ) {
            if (it.next() == child) {
                it.remove();
                return;
            }
        }
    }

    /** The redacted note of an OTHER condition, read from its arguments with a budget of its own; null for the rest. */
    private static String note(ConditionsDescriptor root, List<Integer> path, ConditionNode node) {
        if (!WorkflowConditionsView.OTHER.equals(node.getKind())) return null;
        ConditionsDescriptor parent = groupAt(root, parent(path));
        ConditionDescriptor condition = (ConditionDescriptor) children(parent).get(path.get(path.size() - 1) - 1);
        ru.rasulov.workflow.api.dto.edit.OtherRuleDetails details =
                RuleDescriptorSupport.extractOtherDetails(condition.getArgs(), new RuleDescriptorSupport.Budget());
        return details == null ? null : details.getNote();
    }

    // ---- checking and adding ------------------------------------------------------------------------------------

    /** Whether the candidate would be added, is already there, or the root cannot take it. Never changes the descriptor. */
    static Check check(ActionDescriptor action, Candidate candidate) {
        ConditionsDescriptor root = root(action);
        if (root == null) return new Check(Outcome.ADD, null, false);
        String type = root.getType();
        PreviousStatus requestedPrevious = candidate.previousStatus();
        if (OR.equals(type)) {
            return new Check(Outcome.UNSUPPORTED, "The conditions of this transition are joined by OR: a condition added "
                    + "to an OR root would widen access to the transition instead of narrowing it, so nothing is added "
                    + "(addConditions only adds conditions that narrow access; to add an alternative to the OR group or to change its "
                    + "operator use conditionTree, which keeps every existing node with KEEP and warns that access can widen).",
                    false);
        }
        if (!isAnd(type)) {
            return new Check(Outcome.UNSUPPORTED, "The conditions of this transition are joined by '" + type + "', which "
                    + "is neither AND nor OR, so nothing is added.", false);
        }
        boolean groupInRoot = false;
        boolean present = false;
        for (Object child : children(root)) {
            if (!(child instanceof ConditionDescriptor)) continue;
            ConditionDescriptor condition = (ConditionDescriptor) child;
            String group = capturedGroup(condition);
            if (group != null) {
                groupInRoot = true;
                if (candidate.isGroup() && group.equalsIgnoreCase(candidate.group())) present = true;
            }
            if (candidate.nativeCondition() != null) {
                if (candidate.nativeCondition() == capturedNative(condition)) present = true;
            } else if (requestedPrevious != null) {
                if (requestedPrevious.equals(capturedPreviousStatus(condition))) present = true;
            } else if (candidate.userList() != null) {
                UserList requested = candidate.userList();
                UserList stored = capturedUserList(condition);
                if (stored != null && requested.template == stored.template && requested.inverted == stored.inverted
                        && new HashSet<>(requested.ids).equals(new HashSet<>(stored.ids))) present = true;
            } else if (candidate.roleIds() != null) {
                RoleForm role = capturedRole(condition);
                if (role != null && role.inverted() == candidate.invert()
                        && new HashSet<Long>(role.ids()).equals(new HashSet<Long>(candidate.roleIds()))) {
                    present = true;
                }
            }
        }
        return new Check(present ? Outcome.UNCHANGED : Outcome.ADD, null, groupInRoot);
    }

    /**
     * Whether the stored condition is the one the candidate describes, by the same rules as {@link #check}: the group name without
     * regard to case, role and user lists as sets, the inversion exactly. An unrecognized form never equals a candidate.
     */
    static boolean sameAs(ConditionDescriptor condition, Candidate candidate) {
        if (candidate.nativeCondition() != null) return candidate.nativeCondition() == capturedNative(condition);
        if (candidate.isGroup()) {
            String group = capturedGroup(condition);
            return group != null && group.equalsIgnoreCase(candidate.group());
        }
        if (candidate.previousStatus() != null) return candidate.previousStatus().equals(capturedPreviousStatus(condition));
        if (candidate.userList() != null) {
            UserList stored = capturedUserList(condition), requested = candidate.userList();
            return stored != null && stored.template() == requested.template() && stored.inverted() == requested.inverted()
                    && new HashSet<>(stored.ids()).equals(new HashSet<>(requested.ids()));
        }
        RoleForm role = capturedRole(condition);
        return role != null && role.inverted() == candidate.invert() && new HashSet<Long>(role.ids()).equals(new HashSet<Long>(candidate.roleIds()));
    }

    /**
     * Appends one condition in the captured form at the end of the AND root; creates the root ({@code type="AND"}) when
     * the transition has no conditions. Existing conditions are not touched. A root without a type is AND already, but
     * Jira writes {@code type=""} (which it cannot read back) for an untyped root of two or more conditions, so such a
     * root gets the explicit {@code type="AND"}: the same meaning, and the form Jira itself writes. (Jira omits the type
     * of a root with a single condition when it saves; the root is still read as AND.) Returns the 1-based position of
     * the new condition in the root.
     */
    @SuppressWarnings("unchecked")
    static int apply(ActionDescriptor action, Candidate candidate, String functionId) {
        DescriptorFactory factory = DescriptorFactory.getFactory();
        RestrictionDescriptor restriction = action.getRestriction();
        if (restriction == null) {
            restriction = new RestrictionDescriptor();
            restriction.setParent(action);
            action.setRestriction(restriction);
        }
        ConditionsDescriptor root = restriction.getConditionsDescriptor();
        if (root == null) {
            root = factory.createConditionsDescriptor();
            root.setType(AND);
            root.setParent(restriction);
            restriction.setConditionsDescriptor(root);
        } else if (root.getType() == null || root.getType().isEmpty()) {
            root.setType(AND);
        }
        ConditionDescriptor created = createCondition(candidate, functionId);
        created.setParent(root);
        List<Object> list = root.getConditions();
        if (list == null) {
            list = new ArrayList<Object>();
            root.setConditions(list);
        }
        list.add(created);
        return list.size();
    }

    @SuppressWarnings("unchecked")
    static ConditionDescriptor createCondition(Candidate candidate, String functionId) {
        ConditionDescriptor created = DescriptorFactory.getFactory().createConditionDescriptor();
        created.setType(TYPE_CLASS);
        // Jira reads a condition without a name back with the empty name (and writes the same XML for both), so the
        // preview fingerprints the condition as it is saved and read, and a later removal can address it.
        created.setName("");
        Map<String, String> args = created.getArgs();
        if (candidate.isGroup()) {
            args.put(ARG_CLASS, GROUP_CLASS);
            args.put(ARG_GROUP, candidate.group());
        } else if (candidate.nativeCondition() != null) {
            args.put(ARG_CLASS, candidate.nativeCondition().className);
        } else if (candidate.previousStatus() != null) {
            PreviousStatus previous = candidate.previousStatus();
            args.put(ARG_STATUS_ID, previous.statusId());
            args.put(ARG_IMMEDIATELY_PREVIOUS, previous.mode() == PreviousMode.IMMEDIATELY_PREVIOUS ? INVERT_ON : "");
            args.put(ARG_FUNCTION_ID, functionId);
            args.put(ARG_CANNED, PREVIOUS_STATUS_CANNED);
            args.put(ARG_CLASS, ROLE_CLASS);
        } else {
            UserList userList = candidate.userList();
            if (userList == null) {
                StringBuilder ids = new StringBuilder();
                for (Long id : candidate.roleIds()) ids.append(ids.length() == 0 ? "" : SEPARATOR).append(id);
                args.put(ARG_ROLES, ids.toString());
                args.put(ARG_FUNCTION_ID, functionId);
                args.put(ARG_INVERT, candidate.invert() ? INVERT_ON : "");
                args.put(ARG_CANNED, ROLE_CANNED);
            } else {
                args.put(userList.template.listArg, String.join(SEPARATOR, userList.ids));
                args.put(ARG_FUNCTION_ID, functionId);
                args.put(userList.template.invertArg, userList.inverted ? INVERT_ON : "");
                args.put(ARG_CANNED, userList.template.cannedClass);
            }
            args.put(ARG_CLASS, ROLE_CLASS);
        }
        return created;
    }

    // ---- recognition --------------------------------------------------------------------------------------------

    static ConditionsDescriptor root(ActionDescriptor action) {
        RestrictionDescriptor restriction = action.getRestriction();
        return restriction == null ? null : restriction.getConditionsDescriptor();
    }

    @SuppressWarnings("unchecked")
    static List<Object> children(ConditionsDescriptor group) {
        List<Object> list = group.getConditions();
        return list == null ? Collections.<Object>emptyList() : list;
    }

    private static boolean isAnd(String type) {
        return type == null || type.isEmpty() || AND.equals(type);
    }

    static String operator(ConditionsDescriptor group) {
        String type = group.getType();
        return type == null || type.isEmpty() ? AND : type;
    }

    /** True when the condition has neither a name nor a negation and its arguments are exactly {@code expected}. */
    private static boolean plain(ConditionDescriptor condition, Set<String> expected) {
        if (!TYPE_CLASS.equals(condition.getType()) || condition.isNegate()) return false;
        if (condition.getName() != null && !condition.getName().isEmpty()) return false;
        Map<?, ?> args = condition.getArgs();
        if (!expected.equals(args.keySet())) return false;
        for (Object value : args.values()) {
            if (!(value instanceof String)) return false;
        }
        return true;
    }
    static boolean unrecognizedShape(ConditionDescriptor condition, Candidate candidate) {
        Map<?, ?> args = condition.getArgs();
        Object className = args.get(ARG_CLASS);
        if (candidate.isGroup()) {
            return GROUP_CLASS.equals(className) && capturedGroup(condition) == null;
        }
        if (candidate.nativeCondition() != null) {
            return candidate.nativeCondition().className.equals(className) && capturedNative(condition) == null;
        }
        if (candidate.previousStatus() != null) {
            return PREVIOUS_STATUS_CANNED.equals(args.get(ARG_CANNED)) && capturedPreviousStatus(condition) == null;
        }
        if (candidate.userList() != null) {
            return candidate.userList().template.cannedClass.equals(args.get(ARG_CANNED)) && capturedUserList(condition) == null;
        }
        return ROLE_CANNED.equals(args.get(ARG_CANNED)) && capturedRole(condition) == null;
    }

    private static NativeCondition capturedNative(ConditionDescriptor condition) {
        Object className = condition.getArgs().get(ARG_CLASS);
        NativeCondition nativeCondition = NativeCondition.REPORTER.className.equals(className) ? NativeCondition.REPORTER
                : NativeCondition.ASSIGNEE.className.equals(className) ? NativeCondition.ASSIGNEE
                : NativeCondition.HIDE.className.equals(className) ? NativeCondition.HIDE : null;
        return nativeCondition != null && plain(condition, NATIVE_ARGS) ? nativeCondition : null;
    }

    /** ScriptRunner's {@code PreviousStatusCondition} in the exact form (no negation, no name, only its five arguments); null for anything else. */
    private static PreviousStatus capturedPreviousStatus(ConditionDescriptor condition) {
        if (!plain(condition, PREVIOUS_STATUS_ARGS)) return null;
        Map<?, ?> args = condition.getArgs();
        if (!PREVIOUS_STATUS_CANNED.equals(args.get(ARG_CANNED)) || !ROLE_CLASS.equals(args.get(ARG_CLASS))) return null;
        if (((String) args.get(ARG_FUNCTION_ID)).isEmpty()) return null;
        String statusId = (String) args.get(ARG_STATUS_ID);
        if (!STATUS_ID.matcher(statusId).matches()) return null;
        String immediately = (String) args.get(ARG_IMMEDIATELY_PREVIOUS);
        if (!immediately.isEmpty() && !INVERT_ON.equals(immediately)) return null;
        return new PreviousStatus(statusId, INVERT_ON.equals(immediately) ? PreviousMode.IMMEDIATELY_PREVIOUS : PreviousMode.ANY_PREVIOUS);
    }

    private static UserList capturedUserList(ConditionDescriptor condition) {
        Map<?, ?> args = condition.getArgs();
        Object canned = args.get(ARG_CANNED);
        UserTemplate template = UserTemplate.USERS.cannedClass.equals(canned) ? UserTemplate.USERS
                : UserTemplate.FIELDS.cannedClass.equals(canned) ? UserTemplate.FIELDS : null;
        if (template == null || !ROLE_CLASS.equals(args.get(ARG_CLASS)) || !plain(condition, template.args)) return null;
        if (((String) args.get(ARG_FUNCTION_ID)).isEmpty()) return null;
        String invert = (String) args.get(template.invertArg);
        if (!invert.isEmpty() && !INVERT_ON.equals(invert)) return null;
        List<String> ids = Arrays.asList(LIST_SEPARATOR.split((String) args.get(template.listArg), -1));
        for (String id : ids) if (!template.acceptsId(id)) return null;
        return new UserList(template, ids, INVERT_ON.equals(invert));
    }

    /** The group of a Jira {@code UserInGroupCondition} in the captured form; null for anything else. */
    private static String capturedGroup(ConditionDescriptor condition) {
        if (!plain(condition, GROUP_ARGS)) return null;
        Map<?, ?> args = condition.getArgs();
        if (!GROUP_CLASS.equals(args.get(ARG_CLASS))) return null;
        String group = (String) args.get(ARG_GROUP);
        return group.isEmpty() ? null : group;
    }

    /** The roles of a ScriptRunner {@code ProjectRoleCondition} in the captured form; null for anything else. */
    private static RoleForm capturedRole(ConditionDescriptor condition) {
        if (!plain(condition, ROLE_ARGS)) return null;
        Map<?, ?> args = condition.getArgs();
        if (!ROLE_CANNED.equals(args.get(ARG_CANNED)) || !ROLE_CLASS.equals(args.get(ARG_CLASS))) return null;
        String functionId = (String) args.get(ARG_FUNCTION_ID);
        if (functionId.isEmpty()) return null;
        String invert = (String) args.get(ARG_INVERT);
        if (!invert.isEmpty() && !INVERT_ON.equals(invert)) return null;
        List<Long> ids = new ArrayList<Long>();
        for (String id : LIST_SEPARATOR.split((String) args.get(ARG_ROLES), -1)) {
            if (!ROLE_ID.matcher(id).matches()) return null;
            ids.add(Long.valueOf(id));
        }
        return new RoleForm(ids, INVERT_ON.equals(invert));
    }

    private static String text(Object value) {
        return value instanceof String ? blankToNull((String) value) : null;
    }

    private static String blankToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
