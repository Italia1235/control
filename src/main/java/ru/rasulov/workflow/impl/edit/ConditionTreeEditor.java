package ru.rasulov.workflow.impl.edit;

import com.opensymphony.workflow.loader.AbstractDescriptor;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.ConditionsDescriptor;
import com.opensymphony.workflow.loader.DescriptorFactory;
import com.opensymphony.workflow.loader.RestrictionDescriptor;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.TreeNode;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.TreeSource;
import ru.rasulov.workflow.api.dto.edit.ConditionExpressions;
import ru.rasulov.workflow.api.dto.edit.EditErrorCode;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;
import ru.rasulov.workflow.impl.condition.PreviousStatusHistory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Rebuilds the condition tree of one transition from the flat rows of a {@code conditionTree} block: the rows say what the tree is
 * to be, and every existing node has to appear in them exactly once, in its original order and under its original parent, either as
 * a {@code KEEP} of the node with everything under it or as an expanded group. The old descriptors are moved into the new tree as
 * they are, never rewritten from what the reader shows. Everything is checked before the descriptor is touched, so a refusal changes nothing.
 */
final class ConditionTreeEditor {

    static final int MAX_ROWS = 100;
    static final int MAX_NODES = 100;
    static final int MAX_EDGES = 20;
    static final int MAX_NEW_LEAVES = 10;

    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");
    private static final String AND = "AND";
    private static final String OR = "OR";
    private static final String READ_AGAIN = " Read get_workflow_conditions again for this version.";

    /** What the rebuild did; the paths in the lists are final paths of the groups concerned. */
    record Result(boolean changed, ConditionNode before, ConditionNode after, List<String> diff,
                  List<List<Integer>> widenedToOr, List<List<Integer>> orWithNewAlternatives, List<List<Integer>> orWrappers,
                  List<Added> added) { }

    /** A new typed condition and the final path it gets. */
    record Added(ConditionDescriptors.Candidate candidate, List<Integer> path) { }

    private enum Kind { GROUP, KEEP, LEAF }

    private static final class Row {
        final int number;
        final TreeNode node;
        final Kind kind;
        final String operator;
        final List<Row> children = new ArrayList<Row>();
        Row parent;
        int depth;
        boolean pure;
        ConditionDescriptors.Candidate candidate;
        List<Integer> sourcePath;
        ConditionNode sourceNode;
        /** The path of the existing node that this new, equal row stands for: it is already there and is left as it is. */
        List<Integer> inPlace;
        List<Integer> finalPath;
        String functionId;

        Row(int number, TreeNode node, Kind kind, String operator) {
            this.number = number;
            this.node = node;
            this.kind = kind;
            this.operator = operator;
        }

        boolean expanded() { return kind == Kind.GROUP && sourcePath != null; }
    }

    /** An existing node in the order of the rows: {@code old} is its path, or null for a new condition that may turn out to be in place. */
    private static final class Item {
        final Row row;
        final List<Integer> old;

        Item(Row row, List<Integer> old) {
            this.row = row;
            this.old = old;
        }
    }

    /** The tree as it stands: nodes as get_workflow_conditions reads them and the descriptors behind them, by path. */
    private static final class Original {
        final Map<List<Integer>, ConditionNode> nodes = new HashMap<List<Integer>, ConditionNode>();
        final Map<List<Integer>, Object> descriptors = new HashMap<List<Integer>, Object>();
        final Map<List<Integer>, Integer> sizes = new HashMap<List<Integer>, Integer>();
        final Map<List<Integer>, Integer> heights = new HashMap<List<Integer>, Integer>();
        final Set<String> functionIds = new HashSet<String>();

        void index(ConditionNode node, Object descriptor, String label) {
            List<Integer> path = node.getPath();
            nodes.put(path, node);
            descriptors.put(path, descriptor);
            if (node.getFunctionId() != null) functionIds.add(node.getFunctionId());
            int size = 1, height = 0;
            if (WorkflowConditionsView.COMPOUND.equals(node.getKind())) {
                String operator = node.getOperator();
                if (!AND.equals(operator) && !OR.equals(operator)) {
                    throw refuse(EditErrorCode.UNSUPPORTED_DESCRIPTOR, label + ": the group at path " + path + " is joined by '" + operator
                            + "', which is neither AND nor OR, so what a change of the tree does to the access cannot be told and nothing is changed.");
                }
                List<Object> kids = ConditionDescriptors.children((ConditionsDescriptor) descriptor);
                for (int i = 0; i < node.getChildren().size(); i++) {
                    ConditionNode child = node.getChildren().get(i);
                    index(child, kids.get(i), label);
                    size += sizes.get(child.getPath());
                    height = Math.max(height, 1 + heights.get(child.getPath()));
                }
            }
            sizes.put(path, size);
            heights.put(path, height);
        }
    }

    private ConditionTreeEditor() { }

    /**
     * Applies the rows to the transition. {@code candidates} gives the typed condition of a LEAF row (and refuses what the planner refuses),
     * {@code functionIds} the function ID of a new ScriptRunner leaf from its final path.
     */
    static Result apply(ActionDescriptor action, int actionId, List<TreeNode> nodes, String label,
                        Function<TreeNode, ConditionDescriptors.Candidate> candidates,
                        BiFunction<ConditionDescriptors.Candidate, List<Integer>, String> functionIds) {
        List<Row> rows = parse(nodes, label);
        for (Row row : rows) if (row.kind == Kind.LEAF) row.candidate = candidates.apply(row.node);

        ConditionNode before = ConditionDescriptors.read(action, id -> null);
        Original original = new Original();
        if (before != null) {
            original.index(before, ConditionDescriptors.root(action), label);
            int size = original.sizes.get(before.getPath());
            if (size > MAX_NODES) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": the transition already has " + size + " condition nodes; a conditionTree block "
                        + "works on at most " + MAX_NODES + " nodes before and after the change. Remove conditions with removeConditions first (a separate plan).");
            }
        }
        resolveSources(rows, original, label);
        match(rows, original, label);
        rowPaths(rows.get(0), new ArrayList<Integer>());
        checkLimits(rows.get(0), original, label);
        newFunctionIds(rows, original, functionIds, label);
        checkPreviousStatuses(rows, original, label);

        String beforeXml = restrictionXml(action);
        Row root = rows.get(0);
        Object newRoot = build(root, original);
        if (newRoot != ConditionDescriptors.root(action)) {
            RestrictionDescriptor restriction = action.getRestriction();
            if (restriction == null) {
                restriction = new RestrictionDescriptor();
                restriction.setParent(action);
                action.setRestriction(restriction);
            }
            restriction.setConditionsDescriptor((ConditionsDescriptor) newRoot);
            ((AbstractDescriptor) newRoot).setParent(restriction);
        }
        boolean changed = !beforeXml.equals(restrictionXml(action));
        ConditionNode after = ConditionDescriptors.read(action, id -> null);
        if (!changed) return new Result(false, before, after, List.of(), List.of(), List.of(), List.of(), List.of());

        List<String> diff = new ArrayList<String>();
        List<List<Integer>> widened = new ArrayList<List<Integer>>(), alternatives = new ArrayList<List<Integer>>(), wrappers = new ArrayList<List<Integer>>();
        List<Added> added = new ArrayList<Added>();
        describe(root, actionId, diff, widened, alternatives, wrappers, added);
        diff.add("CONDITION_EXPRESSION_BEFORE: " + actionId + " " + (before == null ? "no conditions" : ConditionExpressions.of(before)));
        diff.add("CONDITION_EXPRESSION_AFTER: " + actionId + " " + (after == null ? "no conditions" : ConditionExpressions.of(after)));
        return new Result(true, before, after, diff, widened, alternatives, wrappers, added);
    }

    // ---- the shape of the rows ----------------------------------------------------------------------------------

    private static List<Row> parse(List<TreeNode> nodes, String label) {
        if (nodes == null || nodes.isEmpty()) {
            throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": conditionTree.nodes needs at least one row (the first row is the root).");
        }
        if (nodes.size() > MAX_ROWS) {
            throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": conditionTree has " + nodes.size() + " rows; at most " + MAX_ROWS + ".");
        }
        List<Row> rows = new ArrayList<Row>();
        Deque<Row> open = new ArrayDeque<Row>();
        int newLeaves = 0;
        for (int i = 0; i < nodes.size(); i++) {
            int number = i + 1;
            String at = label + ": row " + number;
            TreeNode node = nodes.get(i);
            if (node == null) throw refuse(EditErrorCode.VALIDATION_ERROR, at + " is null.");
            Kind kind = kindOf(node.kind());
            if (kind == null) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": kind must be GROUP, KEEP or LEAF, not " + quote(node.kind()) + ".");
            }
            if (node.parent() == null) throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": parent is required (the number of the parent row, 0 for the root).");
            String operator = null;
            switch (kind) {
                case GROUP -> {
                    operator = node.operator();
                    if (!AND.equals(operator) && !OR.equals(operator)) {
                        throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": a GROUP needs operator AND or OR, not " + quote(operator) + ".");
                    }
                    if (node.template() != null || node.parameters() != null) {
                        throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": a GROUP takes only operator and, to expand an existing group, source; template and parameters belong to LEAF.");
                    }
                }
                case KEEP -> {
                    if (node.source() == null) throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": a KEEP needs source {path, expectedFingerprint} of the existing node it keeps.");
                    if (node.operator() != null || node.template() != null || node.parameters() != null) {
                        throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": a KEEP takes only source.");
                    }
                }
                default -> {
                    if (node.template() == null || node.template().isBlank() || node.parameters() == null) {
                        throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": a LEAF needs template and parameters as in addConditions.rules.");
                    }
                    if (node.operator() != null || node.source() != null) {
                        throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": a LEAF takes only template and parameters; an existing condition is kept with KEEP.");
                    }
                    if (++newLeaves > MAX_NEW_LEAVES) {
                        throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": a transition takes at most " + MAX_NEW_LEAVES + " new conditions (LEAF rows) per request.");
                    }
                }
            }
            Row row = new Row(number, node, kind, operator);
            int parent = node.parent();
            if (i == 0) {
                if (parent != 0 || kind == Kind.LEAF) {
                    throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": the first row is the root: parent 0 and a GROUP (or a KEEP of the whole existing tree).");
                }
            } else {
                if (parent == 0) throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": only row 1 has parent 0; a tree has one root.");
                if (parent < 0 || parent >= number) {
                    throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": parent " + parent + " must be the number of an earlier row (a parent comes before its children).");
                }
                Row parentRow = rows.get(parent - 1);
                if (parentRow.kind != Kind.GROUP) {
                    throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": its parent, row " + parent + ", is a " + parentRow.kind + " and has no children.");
                }
                while (!open.isEmpty() && open.peek().number != parent) open.pop();
                if (open.isEmpty()) {
                    throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": parent " + parent + " is a branch that was already closed; rows follow depth-first, "
                            + "the children of a group directly after it.");
                }
                row.parent = parentRow;
                row.depth = parentRow.depth + 1;
                parentRow.children.add(row);
                if (row.depth > MAX_EDGES) {
                    throw refuse(EditErrorCode.VALIDATION_ERROR, at + " would be " + row.depth + " edges below the root; at most " + MAX_EDGES + " from the root to a leaf.");
                }
            }
            if (kind == Kind.GROUP) open.push(row);
            rows.add(row);
        }
        for (Row row : rows) {
            if (row.kind != Kind.GROUP) continue;
            String at = label + ": row " + row.number;
            if (row.children.isEmpty()) throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": a GROUP needs at least one child row; an empty group is not allowed.");
            if (OR.equals(row.operator) && row.children.size() < 2) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": an OR group needs at least two child rows: Jira does not write the type of a group with one child, "
                        + "so it would be read back as AND. Use AND for one child.");
            }
        }
        for (int i = rows.size() - 1; i >= 0; i--) {
            Row row = rows.get(i);
            row.pure = row.kind != Kind.KEEP && row.node.source() == null;
            if (row.pure) for (Row child : row.children) row.pure &= child.pure;
        }
        return rows;
    }

    private static Kind kindOf(String kind) {
        if ("GROUP".equals(kind)) return Kind.GROUP;
        if ("KEEP".equals(kind)) return Kind.KEEP;
        if ("LEAF".equals(kind)) return Kind.LEAF;
        return null;
    }

    // ---- the addresses ------------------------------------------------------------------------------------------

    private static void resolveSources(List<Row> rows, Original original, String label) {
        Map<List<Integer>, Row> used = new HashMap<List<Integer>, Row>();
        for (Row row : rows) {
            TreeSource source = row.node.source();
            if (source == null) continue;
            String at = label + ": row " + row.number + ": source";
            List<Integer> path = source.path();
            String fingerprint = source.expectedFingerprint();
            if (path == null || fingerprint == null) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, at + " needs path and expectedFingerprint exactly as get_workflow_conditions returned them." + READ_AGAIN);
            }
            if (path.size() > MAX_EDGES) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, at + " path has " + path.size() + " indexes; a tree is at most " + MAX_EDGES + " edges deep." + READ_AGAIN);
            }
            for (Integer index : path) {
                if (index == null || index < 1) {
                    throw refuse(EditErrorCode.VALIDATION_ERROR, at + " path " + path + " counts from 1 (the root is the empty path [])." + READ_AGAIN);
                }
            }
            if (!FINGERPRINT.matcher(fingerprint).matches()) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, at + " expectedFingerprint of path " + path + " must be the 64 lowercase hex characters that get_workflow_conditions returned." + READ_AGAIN);
            }
            ConditionNode node = original.nodes.get(path);
            if (node == null) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": there is no condition at path " + path + " (paths count from 1, the root is []; a transition "
                        + "without conditions has no paths)." + READ_AGAIN);
            }
            if (!node.getFingerprint().equals(fingerprint)) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": the condition at path " + path + " is not the one that was read. Nothing is changed." + READ_AGAIN
                        + " Send the path and fingerprint it returns.");
            }
            if (row.kind == Kind.GROUP && !WorkflowConditionsView.COMPOUND.equals(node.getKind())) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": the node at path " + path + " is a single condition, not a group, so it cannot be expanded; use KEEP.");
            }
            Row other = used.put(path, row);
            if (other != null) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": row " + row.number + " refers to path " + path + " again (row " + other.number
                        + " already does); every existing node appears once.");
            }
            row.sourcePath = path;
            row.sourceNode = node;
        }
        for (Row keep : rows) {
            if (keep.kind != Kind.KEEP) continue;
            for (Row other : rows) {
                if (other == keep || other.sourcePath == null) continue;
                if (other.sourcePath.size() > keep.sourcePath.size() && other.sourcePath.subList(0, keep.sourcePath.size()).equals(keep.sourcePath)) {
                    throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": row " + other.number + " refers to path " + other.sourcePath + ", inside path "
                            + keep.sourcePath + " that row " + keep.number + " keeps whole. A kept node is opaque; to change inside a group, expand it with a GROUP row that has source.");
                }
            }
        }
    }

    // ---- every old node once, in order, under its parent --------------------------------------------------------

    private static void match(List<Row> rows, Original original, String label) {
        Set<List<Integer>> referenced = new HashSet<List<Integer>>();
        for (Row row : rows) if (row.sourcePath != null) referenced.add(row.sourcePath);
        Row root = rows.get(0);

        List<Item> top = new ArrayList<Item>();
        collect(root, top);
        List<List<Integer>> topOriginals = new ArrayList<List<Integer>>();
        if (!original.nodes.isEmpty()) topOriginals.add(new ArrayList<Integer>());
        matchItems(top, topOriginals, null, referenced, original, label);

        for (Row row : rows) {
            if (!row.expanded()) continue;
            List<Item> items = new ArrayList<Item>();
            for (Row child : row.children) collect(child, items);
            List<List<Integer>> originals = new ArrayList<List<Integer>>();
            int count = row.sourceNode.getChildren().size();
            for (int i = 1; i <= count; i++) {
                List<Integer> path = new ArrayList<Integer>(row.sourcePath);
                path.add(i);
                originals.add(path);
            }
            matchItems(items, originals, row.sourcePath, referenced, original, label);
        }

        dedupe(root, original, label);
    }

    /**
     * A new condition that restates a sibling stored in the same group (kept or already in place) is not added a second time: the stored one
     * stays, with its descriptor and ID. Two equal new siblings are refused. The form is checked after the repeats are left out.
     */
    private static void dedupe(Row group, Original original, String label) {
        if (group.kind != Kind.GROUP || group.inPlace != null) return;
        // An expanded sibling is compared as it will stand, so its own repeats are left out first.
        for (Row child : group.children) dedupe(child, original, label);
        // Every sibling that is not a purely typed new row (kept, in place, expanded or a new wrapper around kept nodes) stands in the result as its content.
        List<Row> stored = new ArrayList<Row>();
        for (Row child : group.children) if (child.inPlace != null || !child.pure) stored.add(child);
        List<Row> fresh = new ArrayList<Row>();
        for (java.util.Iterator<Row> it = group.children.iterator(); it.hasNext(); ) {
            Row child = it.next();
            if (child.inPlace != null || !child.pure) continue;
            boolean repeat = false;
            for (Row sibling : stored) repeat |= restates(child, sibling, original);
            if (repeat) {
                it.remove();
                continue;
            }
            for (Row earlier : fresh) {
                if (sameNew(child, earlier)) {
                    throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": row " + child.number + " repeats the new condition of row " + earlier.number
                            + " in the same group; a new condition is added once.");
                }
            }
            fresh.add(child);
        }
        String at = label + ": row " + group.number;
        if (group.children.isEmpty()) {
            throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": a GROUP needs at least one child once the conditions it repeats from its stored siblings are left out.");
        }
        if (OR.equals(group.operator) && group.children.size() < 2) {
            throw refuse(EditErrorCode.VALIDATION_ERROR, at + ": an OR group needs at least two children once the conditions it repeats from its stored siblings are left out "
                    + "(a repeated condition is not added a second time); Jira would read an OR group with one child as AND.");
        }
    }

    /**
     * Whether the new, purely typed row is what the other row will be in the result: compared structurally with its final content, operators
     * and order, through expanded groups and new wrappers down to the kept and typed nodes.
     */
    private static boolean restates(Row fresh, Row target, Original original) {
        if (target.inPlace != null) return sameTyped(fresh, original.descriptors.get(target.inPlace));
        if (target.kind == Kind.KEEP) return sameTyped(fresh, original.descriptors.get(target.sourcePath));
        if (target.kind == Kind.LEAF) return fresh.kind == Kind.LEAF && sameNew(fresh, target);
        if (fresh.kind != Kind.GROUP || !fresh.operator.equals(target.operator) || fresh.children.size() != target.children.size()) return false;
        for (int i = 0; i < fresh.children.size(); i++) if (!restates(fresh.children.get(i), target.children.get(i), original)) return false;
        return true;
    }

    /** The rows that make the new tree: not those inside a new group that only restates a stored one (used by the checks that follow). */
    private static List<Row> live(Row root) {
        List<Row> out = new ArrayList<Row>();
        addLive(root, out);
        return out;
    }

    private static void addLive(Row row, List<Row> out) {
        out.add(row);
        if (row.inPlace == null && row.kind == Kind.GROUP) for (Row child : row.children) addLive(child, out);
    }

    /** The old nodes and the new conditions that may stand for old ones, in the order of the final tree; new groups are transparent. */
    private static void collect(Row row, List<Item> out) {
        switch (row.kind) {
            case KEEP -> out.add(new Item(row, row.sourcePath));
            case LEAF -> out.add(new Item(row, null));
            default -> {
                if (row.expanded()) out.add(new Item(row, row.sourcePath));
                else if (row.pure) out.add(new Item(row, null));
                else for (Row child : row.children) collect(child, out);
            }
        }
    }

    private static void matchItems(List<Item> items, List<List<Integer>> originals, List<Integer> context, Set<List<Integer>> referenced,
                                   Original original, String label) {
        int next = 0;
        Set<List<Integer>> done = new HashSet<List<Integer>>();
        String where = context == null ? "the transition (its root is path [])" : "the group at path " + context;
        for (Item item : items) {
            if (item.old != null) {
                if (next >= originals.size() || !item.old.equals(originals.get(next))) {
                    String expected = next >= originals.size() ? "none" : "path " + originals.get(next);
                    throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": row " + item.row.number + " refers to path " + item.old
                            + (done.contains(item.old) ? " again" : "") + ", but the next existing node of " + where + " is " + expected
                            + ". Every existing node appears exactly once, in its original order and under its original parent: keep it with KEEP, "
                            + "or expand its group with a GROUP row that has source. To delete a condition use removeConditions in a separate plan.");
                }
                done.add(item.old);
                next++;
            } else if (referenced.isEmpty() && next < originals.size() && sameTyped(item.row, original.descriptors.get(originals.get(next)))) {
                // Only a request without a single address may restore stored nodes by their values: it is then the exact no-op of the whole tree.
                item.row.inPlace = originals.get(next);
                next++;
            }
        }
        if (next < originals.size()) {
            throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": the existing node at path " + originals.get(next) + " of " + where + " is not in conditionTree. "
                    + "Keep it with a KEEP row, or expand its group with a GROUP row that has source; a tree without source rows is accepted only on a transition "
                    + "without conditions or when it is exactly the stored tree. To delete a condition use removeConditions in a separate plan.");
        }
    }

    /** Whether the new row is the stored node: same kind, operator, order and typed values; an unrecognized (OTHER) condition never is. */
    private static boolean sameTyped(Row row, Object descriptor) {
        if (row.kind == Kind.LEAF) {
            return descriptor instanceof ConditionDescriptor condition && ConditionDescriptors.sameAs(condition, row.candidate);
        }
        if (!(descriptor instanceof ConditionsDescriptor group) || row.kind != Kind.GROUP || !row.pure) return false;
        List<Object> kids = ConditionDescriptors.children(group);
        if (!row.operator.equals(ConditionDescriptors.operator(group)) || kids.size() != row.children.size()) return false;
        for (int i = 0; i < kids.size(); i++) if (!sameTyped(row.children.get(i), kids.get(i))) return false;
        return true;
    }

    private static boolean sameNew(Row a, Row b) {
        if (a.kind != b.kind) return false;
        if (a.kind == Kind.LEAF) return ConditionDescriptors.sameAs(ConditionDescriptors.createCondition(a.candidate, "x"), b.candidate);
        if (!a.operator.equals(b.operator) || a.children.size() != b.children.size()) return false;
        for (int i = 0; i < a.children.size(); i++) if (!sameNew(a.children.get(i), b.children.get(i))) return false;
        return true;
    }

    // ---- limits of the result -----------------------------------------------------------------------------------

    /** Final paths: a row is the n-th child of its parent; what stands for an old node in place needs no paths below it. */
    private static void rowPaths(Row row, List<Integer> path) {
        row.finalPath = path;
        if (row.inPlace != null || row.kind != Kind.GROUP) return;
        for (int i = 0; i < row.children.size(); i++) {
            List<Integer> childPath = new ArrayList<Integer>(path);
            childPath.add(i + 1);
            rowPaths(row.children.get(i), childPath);
        }
    }

    private static void checkLimits(Row root, Original original, String label) {
        int[] total = {0}, deepest = {0};
        measure(root, original, total, deepest);
        if (total[0] > MAX_NODES) {
            throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": the tree would have " + total[0] + " nodes (groups and conditions, with everything inside KEEP rows); "
                    + "at most " + MAX_NODES + " per transition.");
        }
        if (deepest[0] > MAX_EDGES) {
            throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": the tree would be " + deepest[0] + " edges deep once the kept nodes are counted; at most " + MAX_EDGES
                    + " from the root to a leaf.");
        }
    }

    private static void measure(Row row, Original original, int[] total, int[] deepest) {
        int depth = row.finalPath.size();
        if (row.inPlace != null || row.kind == Kind.KEEP) {
            List<Integer> path = row.inPlace != null ? row.inPlace : row.sourcePath;
            total[0] += original.sizes.get(path);
            deepest[0] = Math.max(deepest[0], depth + original.heights.get(path));
            return;
        }
        total[0]++;
        deepest[0] = Math.max(deepest[0], depth);
        if (row.kind == Kind.GROUP) for (Row child : row.children) measure(child, original, total, deepest);
    }

    private static void newFunctionIds(List<Row> rows, Original original, BiFunction<ConditionDescriptors.Candidate, List<Integer>, String> functionIds, String label) {
        Set<String> taken = new HashSet<String>(original.functionIds);
        collectNew(rows.get(0), functionIds, taken, label);
    }

    private static void collectNew(Row row, BiFunction<ConditionDescriptors.Candidate, List<Integer>, String> functionIds, Set<String> taken, String label) {
        if (row.inPlace != null) return;
        if (row.kind == Kind.LEAF && row.candidate.usesScriptRunner()) {
            String id = functionIds.apply(row.candidate, row.finalPath);
            if (id == null || !taken.add(id)) {
                throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": row " + row.number + " would get the function id " + id
                        + ", which another condition of the transition (or of this tree) already has. Nothing is changed.");
            }
            row.functionId = id;
        }
        if (row.kind == Kind.GROUP) for (Row child : row.children) collectNew(child, functionIds, taken, label);
    }

    /** Two opposite previous_status conditions in one AND group could never both hold, so the transition could never run. */
    private static void checkPreviousStatuses(List<Row> rows, Original original, String label) {
        for (Row group : live(rows.get(0))) {
            if (group.kind != Kind.GROUP || group.inPlace != null || !AND.equals(group.operator)) continue;
            List<ConditionDescriptors.PreviousStatus> seen = new ArrayList<ConditionDescriptors.PreviousStatus>();
            for (Row child : group.children) {
                ConditionDescriptors.PreviousStatus current = previousOf(child, original);
                if (current == null) continue;
                for (ConditionDescriptors.PreviousStatus other : seen) {
                    if (other.sameStatusAndMode(current) && other.inverted() != current.inverted()) {
                        throw refuse(EditErrorCode.VALIDATION_ERROR, label + ": row " + child.number + " is " + current + " and an AND group of this tree already has " + other
                                + ": the issue would have to satisfy both, so the transition could never run. Nothing is changed.");
                    }
                }
                seen.add(current);
            }
        }
    }

    private static ConditionDescriptors.PreviousStatus previousOf(Row row, Original original) {
        if (row.inPlace != null || row.kind == Kind.KEEP) {
            ConditionNode node = original.nodes.get(row.inPlace != null ? row.inPlace : row.sourcePath);
            if (!WorkflowConditionsView.PREVIOUS_STATUS.equals(node.getKind())) return null;
            return new ConditionDescriptors.PreviousStatus(node.getStatusId(), PreviousStatusHistory.Mode.valueOf(node.getMode()), Boolean.TRUE.equals(node.getInverted()));
        }
        return row.kind == Kind.LEAF ? row.candidate.previousStatus() : null;
    }

    // ---- building -----------------------------------------------------------------------------------------------

    private static String restrictionXml(ActionDescriptor action) {
        return action.getRestriction() == null ? "" : DescriptorFacts.xml(action.getRestriction());
    }

    @SuppressWarnings("unchecked")
    private static Object build(Row row, Original original) {
        if (row.inPlace != null) return original.descriptors.get(row.inPlace);
        if (row.kind == Kind.KEEP) return original.descriptors.get(row.sourcePath);
        if (row.kind == Kind.LEAF) return ConditionDescriptors.createCondition(row.candidate, row.functionId);
        List<Object> kids = new ArrayList<Object>();
        for (Row child : row.children) kids.add(build(child, original));
        ConditionsDescriptor group;
        if (row.expanded()) {
            group = (ConditionsDescriptor) original.descriptors.get(row.sourcePath);
            List<Object> now = ConditionDescriptors.children(group);
            boolean same = now.size() == kids.size() && row.operator.equals(ConditionDescriptors.operator(group));
            for (int i = 0; same && i < kids.size(); i++) same = now.get(i) == kids.get(i);
            if (same) return group;
        } else {
            group = DescriptorFactory.getFactory().createConditionsDescriptor();
        }
        group.setType(row.operator);
        group.setConditions(kids);
        for (Object kid : kids) ((AbstractDescriptor) kid).setParent(group);
        return group;
    }

    // ---- what the preview says ----------------------------------------------------------------------------------

    private static void describe(Row row, int actionId, List<String> diff, List<List<Integer>> widened, List<List<Integer>> alternatives,
                                 List<List<Integer>> wrappers, List<Added> added) {
        String prefix = actionId + " path ";
        if (row.inPlace != null) {
            diff.add("UNCHANGED_CONDITION: " + prefix + row.inPlace + " -> " + row.finalPath);
            return;
        }
        switch (row.kind) {
            case KEEP -> diff.add("KEEP_CONDITION: " + prefix + row.sourcePath + " -> " + row.finalPath + " " + ConditionExpressions.of(row.sourceNode)
                    + " fingerprint " + row.sourceNode.getFingerprint());
            case LEAF -> {
                diff.add("ADD_CONDITION: " + prefix + row.finalPath + " " + ConditionExpressions.of(ConditionDescriptors.describe(row.candidate, 1, id -> null))
                        + (row.functionId == null ? "" : " functionId " + row.functionId));
                added.add(new Added(row.candidate, row.finalPath));
            }
            default -> {
                if (row.expanded()) {
                    String from = row.sourceNode.getOperator();
                    diff.add((from.equals(row.operator) ? "KEEP_CONDITION_GROUP: " : "UPDATE_CONDITION_GROUP: ") + prefix + row.sourcePath + " -> " + row.finalPath
                            + " operator " + (from.equals(row.operator) ? from : from + " -> " + row.operator));
                    if (AND.equals(from) && OR.equals(row.operator)) widened.add(row.finalPath);
                    if (OR.equals(row.operator) && hasNewChild(row)) alternatives.add(row.finalPath);
                } else {
                    diff.add("ADD_CONDITION_GROUP: " + prefix + row.finalPath + " operator " + row.operator);
                    if (OR.equals(row.operator) && holdsOld(row)) wrappers.add(row.finalPath);
                }
                for (Row child : row.children) describe(child, actionId, diff, widened, alternatives, wrappers, added);
            }
        }
    }

    private static boolean hasNewChild(Row group) {
        for (Row child : group.children) if (child.inPlace == null && child.kind != Kind.KEEP && !child.expanded()) return true;
        return false;
    }

    private static boolean holdsOld(Row row) {
        if (row.inPlace != null) return false;
        if (row.kind == Kind.KEEP || row.expanded()) return true;
        for (Row child : row.children) if (holdsOld(child)) return true;
        return false;
    }

    private static String quote(String value) {
        return value == null ? "missing" : ConditionExpressions.quoted(value);
    }

    private static EditFailure refuse(EditErrorCode code, String message) {
        return new EditFailure(code, message);
    }
}
