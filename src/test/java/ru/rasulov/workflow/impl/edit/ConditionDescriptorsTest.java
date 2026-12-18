package ru.rasulov.workflow.impl.edit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.ConditionsDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Test;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.TreeNode;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.TreeSource;
import ru.rasulov.workflow.api.dto.edit.ConditionExpressions;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.RoleRef;
import ru.rasulov.workflow.api.dto.edit.EditErrorCode;
import ru.rasulov.workflow.impl.condition.PreviousStatusHistory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongFunction;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static ru.rasulov.workflow.impl.edit.ConditionFixtures.*;

/**
 * How conditions of a transition are read from and added to a stored descriptor, on XML in the forms that were
 * exported from the stand (the descriptor part).
 */
public class ConditionDescriptorsTest {

    private static final String FID = "11111111-2222-3333-4444-555555555555";
    private static final LongFunction<String> NAMES = id -> id == 10002L ? "Administrators"
            : id == 10101L ? "Service Desk Team" : id == 10100L ? "Service Desk Customers" : null;

    // ---- reading -----------------------------------------------------------------------------------------

    @Test
    public void theCfltbSampleIsReadAsAnAndRootWithThreeNodesInTheirOriginalOrder() {
        ConditionNode root = ConditionDescriptors.read(action(workflow(), 11), NAMES);

        assertNotNull(root);
        assertEquals("COMPOUND", root.getKind());
        assertEquals("AND", root.getOperator());
        assertEquals(3, root.getChildren().size());
        ConditionNode permission = root.getChildren().get(0);
        assertEquals("OTHER", permission.getKind());
        assertEquals(1, permission.getPosition());
        assertEquals("class", permission.getType());
        assertEquals("com.atlassian.jira.workflow.condition.PermissionCondition", permission.getClassName());
        assertNull(permission.getCannedScript());
        assertNull("only type and class are shown of another condition", permission.getGroup());
        assertNull(permission.getRoleIds());
        ConditionNode role = root.getChildren().get(1);
        assertEquals("PROJECT_ROLE", role.getKind());
        assertEquals(2, role.getPosition());
        assertEquals(Arrays.asList(10002L), role.getRoleIds());
        assertEquals(1, role.getRoles().size());
        assertEquals(10002L, role.getRoles().get(0).getId());
        assertEquals("Administrators", role.getRoles().get(0).getName());
        assertEquals(Boolean.FALSE, role.getInverted());
        ConditionNode group = root.getChildren().get(2);
        assertEquals("GROUP", group.getKind());
        assertEquals(3, group.getPosition());
        assertEquals("jira-administrators", group.getGroup());
    }

    @Test
    public void aRootWithoutTypeIsAndAndATransitionWithoutConditionsHasNoRoot() {
        ConditionNode untyped = ConditionDescriptors.read(action(workflow(), 12), NAMES);

        assertEquals("AND", untyped.getOperator());
        assertEquals(1, untyped.getChildren().size());
        assertNull(ConditionDescriptors.read(action(workflow(), 13), NAMES));
        assertNull(ConditionDescriptors.read(action(workflow(), 31), NAMES));
    }

    @Test
    public void aNestedGroupIsACompoundWithItsOwnChildrenAndOperator() {
        ConditionNode root = ConditionDescriptors.read(action(workflow(), 14), NAMES);

        assertEquals(2, root.getChildren().size());
        ConditionNode inner = root.getChildren().get(1);
        assertEquals("COMPOUND", inner.getKind());
        assertEquals("OR", inner.getOperator());
        assertEquals(2, inner.getPosition());
        assertEquals("GROUP", inner.getChildren().get(0).getKind());
        assertEquals("Inner", inner.getChildren().get(0).getGroup());
        assertEquals(1, inner.getChildren().get(0).getPosition());
        assertEquals("PROJECT_ROLE", inner.getChildren().get(1).getKind());
        assertEquals(Boolean.TRUE, inner.getChildren().get(1).getInverted());
        assertNull("a leaf has no children", root.getChildren().get(0).getChildren());
    }

    @Test
    public void severalRolesAreSplitAtTheCapturedSeparatorAndAnInvertedValueIsRead() {
        ConditionNode root = ConditionDescriptors.read(action(workflow(), 17), NAMES);

        ConditionNode two = root.getChildren().get(0);
        assertEquals(Arrays.asList(10002L, 10101L), two.getRoleIds());
        assertEquals("Service Desk Team", two.getRoles().get(1).getName());
        assertEquals(Boolean.FALSE, two.getInverted());
        assertEquals(Boolean.TRUE, root.getChildren().get(1).getInverted());
    }

    @Test
    public void aRoleThatJiraNoLongerHasIsShownWithItsIdAndNoName() {
        ConditionNode root = ConditionDescriptors.read(action(workflow(), 17), id -> null);

        assertEquals(10002L, root.getChildren().get(0).getRoles().get(0).getId());
        assertNull(root.getChildren().get(0).getRoles().get(0).getName());
        assertEquals(Arrays.asList(10002L, 10101L), root.getChildren().get(0).getRoleIds());
    }

    @Test
    public void formsThatWereNotCapturedAreOtherAndNeverShowTheirArguments() throws Exception {
        ConditionNode root = ConditionDescriptors.read(action(workflow(), 18), NAMES);

        assertEquals(4, root.getChildren().size());
        for (ConditionNode node : root.getChildren()) assertEquals(String.valueOf(node.getPosition()), "OTHER", node.getKind());
        assertEquals(ConditionDescriptors.GROUP_CLASS, root.getChildren().get(0).getClassName());
        assertEquals(ConditionDescriptors.ROLE_CANNED, root.getChildren().get(1).getCannedScript());
        assertEquals(ConditionDescriptors.ROLE_CLASS, root.getChildren().get(1).getClassName());
        String json = new ObjectMapper().writeValueAsString(root.getChildren().get(0).getClassName())
                + root.getChildren().get(0).getType();
        assertFalse(json, json.contains("TOP-SECRET-ARG"));
        assertNull(root.getChildren().get(0).getGroup());
        assertNull(root.getChildren().get(3).getGroup());
    }

    @Test
    public void theInvertedStandSampleInItsExportedArgumentOrderIsReadAsInvertedAndMatchesAnInvertedAddition() {
        ActionDescriptor action = action(workflow(), 20);

        ConditionNode role = ConditionDescriptors.read(action, NAMES).getChildren().get(0);

        assertEquals("PROJECT_ROLE", role.getKind());
        assertEquals(Arrays.asList(10100L), role.getRoleIds());
        assertEquals(Boolean.TRUE, role.getInverted());
        assertEquals(ConditionDescriptors.Outcome.UNCHANGED, ConditionDescriptors.check(action,
                ConditionDescriptors.Candidate.roles(Arrays.asList(10100L), true)).outcome());
        assertEquals(ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(action,
                ConditionDescriptors.Candidate.roles(Arrays.asList(10100L), false)).outcome());
    }

    // ---- adding a group ----------------------------------------------------------------------------------

    @Test
    public void aGroupIsAppendedAsOneConditionOfTheCapturedFormAndEverythingElseStays() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 11);
        List<String> before = conditionXml(action);
        Map<Integer, String> others = actionsExcept(d, 11);

        ConditionDescriptors.Check check = ConditionDescriptors.check(action, ConditionDescriptors.Candidate.group("Team-B"));
        assertEquals(ConditionDescriptors.Outcome.ADD, check.outcome());
        int position = ConditionDescriptors.apply(action, ConditionDescriptors.Candidate.group("Team-B"), FID);

        assertEquals(4, position);
        List<String> after = conditionXml(action);
        assertEquals(4, after.size());
        assertEquals("the existing conditions and their arguments stay in their order", before, after.subList(0, 3));
        ConditionDescriptor added = conditions(action).get(3);
        assertEquals("class", added.getType());
        assertEquals(2, added.getArgs().size());
        assertEquals(ConditionDescriptors.GROUP_CLASS, added.getArgs().get("class.name"));
        assertEquals("Team-B", added.getArgs().get("group"));
        assertEquals("AND", root(action).getType());
        assertEquals(others, actionsExcept(d, 11));
        assertEquals(DescriptorFacts.definition(reloaded(d)), DescriptorFacts.definition(d));
    }

    @Test
    public void aRootWithoutTypeBecomesAnExplicitAndWhenAConditionIsAppendedBecauseJiraCannotReadBackAnEmptyType() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 12);
        List<String> before = conditionXml(action);

        ConditionDescriptors.apply(action, ConditionDescriptors.Candidate.group("Team-B"), FID);

        assertEquals("AND", root(action).getType());
        assertEquals(2, conditions(action).size());
        assertEquals(before, conditionXml(action).subList(0, 1));
        assertEquals("Team-B", conditions(action).get(1).getArgs().get("group"));
        assertEquals("AND", ConditionDescriptors.read(action, NAMES).getOperator());
        assertFalse(DescriptorFacts.xml(d), DescriptorFacts.xml(d).contains("type=\"\""));
        assertEquals(DescriptorFacts.definition(reloaded(d)), DescriptorFacts.definition(d));
    }

    @Test
    public void aSingleConditionRootThatJiraStoredWithoutATypeTakesASecondConditionAndStaysReadable() {
        WorkflowDescriptor d = reloaded(workflow());
        ActionDescriptor action = action(d, 16);

        int position = ConditionDescriptors.apply(action, ConditionDescriptors.Candidate.group("Team-B"), FID);

        assertEquals(2, position);
        assertEquals("AND", ConditionDescriptors.read(action, NAMES).getOperator());
        assertEquals(DescriptorFacts.definition(reloaded(d)), DescriptorFacts.definition(d));
        assertEquals("Team-A", conditions(action).get(0).getArgs().get("group"));
    }

    // ---- adding project roles ----------------------------------------------------------------------------

    @Test
    public void rolesAreAppendedAsTheCapturedFiveArgumentConditionWithTheCapturedSeparator() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 11);

        ConditionDescriptors.apply(action, ConditionDescriptors.Candidate.roles(Arrays.asList(10002L, 10001L), false), FID);

        ConditionDescriptor added = conditions(action).get(3);
        assertEquals("class", added.getType());
        assertEquals(5, added.getArgs().size());
        assertEquals("10002|||10001", added.getArgs().get("FIELD_PROJECT_ROLE_IDS"));
        assertEquals(FID, added.getArgs().get("FIELD_FUNCTION_ID"));
        assertEquals("", added.getArgs().get("FIELD_INVERT_CONDITION"));
        assertEquals(ConditionDescriptors.ROLE_CANNED, added.getArgs().get("canned-script"));
        assertEquals(ConditionDescriptors.ROLE_CLASS, added.getArgs().get("class.name"));
        assertEquals(DescriptorFacts.definition(reloaded(d)), DescriptorFacts.definition(d));
    }

    @Test
    public void invertWritesTheCapturedOnValueAndTheWrittenConditionIsReadBackAsTheSameNode() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 11);

        int position = ConditionDescriptors.apply(action, ConditionDescriptors.Candidate.roles(Arrays.asList(10100L), true), FID);

        assertEquals("on", conditions(action).get(3).getArgs().get("FIELD_INVERT_CONDITION"));
        ConditionNode read = ConditionDescriptors.read(action, NAMES).getChildren().get(3);
        assertEquals("PROJECT_ROLE", read.getKind());
        assertEquals(4, read.getPosition());
        assertEquals(Boolean.TRUE, read.getInverted());
        assertEquals(Arrays.asList(10100L), read.getRoleIds());
        ConditionNode described = ConditionDescriptors.describe(ConditionDescriptors.Candidate.roles(Arrays.asList(10100L), true),
                position, FID, NAMES);
        assertEquals(json(read), json(described));
    }

    @Test
    public void everyAddedConditionIsReadBackAsTheNodeThatWasDescribed() {
        for (ConditionDescriptors.Candidate candidate : Arrays.asList(ConditionDescriptors.Candidate.group("Team-B"),
                ConditionDescriptors.Candidate.roles(Arrays.asList(10002L, 10101L), false))) {
            WorkflowDescriptor d = workflow();
            ActionDescriptor action = action(d, 16);

            int position = ConditionDescriptors.apply(action, candidate, FID);

            ConditionNode read = ConditionDescriptors.read(action, NAMES).getChildren().get(position - 1);
            assertEquals(json(read),
                    json(ConditionDescriptors.describe(candidate, position, FID, NAMES)));
        }
    }

    // ---- no conditions -----------------------------------------------------------------------------------

    @Test
    public void aTransitionWithoutConditionsGetsAnAndRootWithOnlyTheAddedConditionAndNothingElseChanges() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 13);
        String results = DescriptorFacts.xml(action.getUnconditionalResult());
        String validators = String.valueOf(action.getValidators().size());
        String meta = String.valueOf(DescriptorFacts.meta(action));
        String view = action.getView();
        Map<Integer, String> others = actionsExcept(d, 13);

        assertNull(action.getRestriction());
        int position = ConditionDescriptors.apply(action, ConditionDescriptors.Candidate.group("Team-B"), FID);

        assertEquals(1, position);
        assertEquals("AND", root(action).getType());
        assertEquals(1, conditions(action).size());
        assertEquals("Team-B", conditions(action).get(0).getArgs().get("group"));
        assertEquals(results, DescriptorFacts.xml(action.getUnconditionalResult()));
        assertEquals(validators, String.valueOf(action.getValidators().size()));
        assertEquals(meta, String.valueOf(DescriptorFacts.meta(action)));
        assertEquals(view, action.getView());
        assertEquals(others, actionsExcept(d, 13));
        assertEquals(DescriptorFacts.definition(reloaded(d)), DescriptorFacts.definition(d));
    }

    @Test
    public void aGlobalTransitionWithoutConditionsGetsTheSameRoot() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 31);

        ConditionDescriptors.apply(action, ConditionDescriptors.Candidate.roles(Arrays.asList(10002L), false), FID);

        assertEquals("AND", root(action).getType());
        assertEquals(1, conditions(action).size());
        assertEquals(DescriptorFacts.definition(reloaded(d)), DescriptorFacts.definition(d));
    }

    // ---- idempotence -------------------------------------------------------------------------------------

    @Test
    public void theSameGroupInAnotherCaseIsUnchangedAndAnotherGroupIsAnAddition() {
        ActionDescriptor action = action(workflow(), 16);

        assertEquals(ConditionDescriptors.Outcome.UNCHANGED,
                ConditionDescriptors.check(action, ConditionDescriptors.Candidate.group("team-a")).outcome());
        assertEquals(ConditionDescriptors.Outcome.UNCHANGED,
                ConditionDescriptors.check(action, ConditionDescriptors.Candidate.group("Team-A")).outcome());
        assertEquals(ConditionDescriptors.Outcome.ADD,
                ConditionDescriptors.check(action, ConditionDescriptors.Candidate.group("Team-B")).outcome());
    }

    @Test
    public void theSameRolesInAnotherOrderWithTheSameInvertAreUnchangedAnythingElseIsAnAddition() {
        ActionDescriptor action = action(workflow(), 17);

        assertEquals(ConditionDescriptors.Outcome.UNCHANGED, ConditionDescriptors.check(action,
                ConditionDescriptors.Candidate.roles(Arrays.asList(10101L, 10002L), false)).outcome());
        assertEquals("another invert", ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(action,
                ConditionDescriptors.Candidate.roles(Arrays.asList(10101L, 10002L), true)).outcome());
        assertEquals("another set", ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(action,
                ConditionDescriptors.Candidate.roles(Arrays.asList(10002L), false)).outcome());
        assertEquals("the inverted condition matches only inverted", ConditionDescriptors.Outcome.UNCHANGED,
                ConditionDescriptors.check(action, ConditionDescriptors.Candidate.roles(Arrays.asList(10100L), true)).outcome());
        assertEquals(ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(action,
                ConditionDescriptors.Candidate.roles(Arrays.asList(10100L), false)).outcome());
    }

    @Test
    public void aMatchingConditionInsideACompoundDoesNotCount() {
        ActionDescriptor action = action(workflow(), 19);

        assertEquals(ConditionDescriptors.Outcome.ADD,
                ConditionDescriptors.check(action, ConditionDescriptors.Candidate.group("Team-A")).outcome());
        assertEquals(ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(action,
                ConditionDescriptors.Candidate.roles(Arrays.asList(10002L), false)).outcome());
        ActionDescriptor nested = action(workflow(), 14);
        assertEquals(ConditionDescriptors.Outcome.ADD,
                ConditionDescriptors.check(nested, ConditionDescriptors.Candidate.group("Inner")).outcome());
    }

    @Test
    public void conditionsThatWereNotCapturedNeverMakeAnAdditionUnchanged() {
        ActionDescriptor action = action(workflow(), 18);

        assertEquals(ConditionDescriptors.Outcome.ADD,
                ConditionDescriptors.check(action, ConditionDescriptors.Candidate.group("Odd")).outcome());
        assertEquals(ConditionDescriptors.Outcome.ADD,
                ConditionDescriptors.check(action, ConditionDescriptors.Candidate.group("Negated")).outcome());
        assertEquals(ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(action,
                ConditionDescriptors.Candidate.roles(Arrays.asList(10002L), false)).outcome());
    }

    // ---- an OR root --------------------------------------------------------------------------------------

    @Test
    public void anOrRootIsRefusedForEveryTemplateEvenWhenTheConditionIsInIt() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 15);
        String before = DescriptorFacts.definition(d);

        for (ConditionDescriptors.Candidate candidate : Arrays.asList(ConditionDescriptors.Candidate.group("Team-A"),
                ConditionDescriptors.Candidate.group("Other"),
                ConditionDescriptors.Candidate.roles(Arrays.asList(10002L), false))) {
            ConditionDescriptors.Check check = ConditionDescriptors.check(action, candidate);
            assertEquals(ConditionDescriptors.Outcome.UNSUPPORTED, check.outcome());
            assertTrue(check.reason(), check.reason().contains("OR"));
        }
        assertEquals("a check never changes the descriptor", before, DescriptorFacts.definition(d));
    }

    // ---- the group in the root (warning) -----------------------------------------------------------

    @Test
    public void theCheckSaysWhetherTheAndRootAlreadyHasAGroupConditionAmongItsDirectChildren() {
        WorkflowDescriptor d = workflow();
        ConditionDescriptors.Candidate candidate = ConditionDescriptors.Candidate.group("Other");

        assertTrue(ConditionDescriptors.check(action(d, 11), candidate).groupInRoot());
        assertTrue(ConditionDescriptors.check(action(d, 16), candidate).groupInRoot());
        assertFalse(ConditionDescriptors.check(action(d, 17), candidate).groupInRoot());
        assertFalse("a group inside a nested OR is not in the root", ConditionDescriptors.check(action(d, 14), candidate).groupInRoot());
        assertFalse(ConditionDescriptors.check(action(d, 13), candidate).groupInRoot());
        assertFalse("a group that was not captured is not a GROUP", ConditionDescriptors.check(action(d, 18), candidate).groupInRoot());
    }

    // ---- other parts of the workflow ---------------------------------------------------------------------

    @Test
    public void onlyTheRootOfTheTargetTransitionChanges() {
        for (int target : new int[] {11, 12, 13, 16, 31}) {
            WorkflowDescriptor d = workflow();
            Map<Integer, String> others = actionsExcept(d, target);
            ActionDescriptor action = action(d, target);
            String results = DescriptorFacts.xml(action.getUnconditionalResult());
            String initial = DescriptorFacts.xml(action(d, 1));

            ConditionDescriptors.apply(action, ConditionDescriptors.Candidate.group("Team-Z"), FID);

            List<ConditionDescriptor> now = conditions(action);
            assertEquals("action " + target + ": the one condition is appended", "Team-Z",
                    now.get(now.size() - 1).getArgs().get("group"));
            assertEquals("action " + target, others, actionsExcept(d, target));
            assertEquals(results, DescriptorFacts.xml(action.getUnconditionalResult()));
            assertEquals(initial, DescriptorFacts.xml(action(d, 1)));
            assertEquals(1, action.getValidators().size());
            assertTrue(DescriptorFacts.xml(d).contains("<meta name=\"jira.description\">keep " + target + "</meta>"));
        }
    }

    // ---- removing (GH-4) -----------------------------------------------------------------------------------

    /** The address of the node at {@code path}, taken from reading the tree as get_workflow_conditions does. */
    private static ConditionDescriptors.Address at(WorkflowDescriptor d, int actionId, int... path) {
        ConditionNode node = ConditionDescriptors.read(action(d, actionId), NAMES);
        List<Integer> address = new ArrayList<Integer>();
        for (int index : path) {
            address.add(index);
            node = node.getChildren().get(index - 1);
        }
        return new ConditionDescriptors.Address(address, node.getFingerprint());
    }

    private static ConditionDescriptors.Removal remove(WorkflowDescriptor d, int actionId, ConditionDescriptors.Address... addresses) {
        return ConditionDescriptors.remove(action(d, actionId), Arrays.asList(addresses), "Transition " + actionId);
    }

    private static List<Integer> path(int... path) {
        List<Integer> list = new ArrayList<Integer>();
        for (int index : path) list.add(index);
        return list;
    }

    /** Refused with this code, and the descriptor stays exactly as it was. */
    private static EditFailure refused(EditErrorCode code, WorkflowDescriptor d, int actionId, ConditionDescriptors.Address... addresses) {
        String before = DescriptorFacts.xml(d);
        try {
            remove(d, actionId, addresses);
        } catch (EditFailure e) {
            assertEquals(e.getMessage(), code, e.getCode());
            assertEquals("nothing changed", before, DescriptorFacts.xml(d));
            return e;
        }
        fail("removal should be refused with " + code);
        return null;
    }

    /** The shape every saved tree must have, and the tree Jira reads back from the XML it writes. */
    private static void assertNormalForm(WorkflowDescriptor d, int actionId) {
        ActionDescriptor action = action(d, actionId);
        if (action.getRestriction() != null) {
            ConditionsDescriptor root = action.getRestriction().getConditionsDescriptor();
            assertNotNull("a restriction without a root cannot be written", root);
            assertNormalGroup(root);
        }
        WorkflowDescriptor reloaded = reloaded(d);
        assertEquals(DescriptorFacts.definition(d), DescriptorFacts.definition(reloaded));
        ConditionNode now = ConditionDescriptors.read(action, NAMES), later = ConditionDescriptors.read(action(reloaded, actionId), NAMES);
        assertEquals(now == null ? null : json(now), later == null ? null : json(later));
    }

    private static void assertNormalGroup(ConditionsDescriptor group) {
        List<?> children = group.getConditions();
        assertTrue("no empty group", children != null && !children.isEmpty());
        if (children.size() > 1) assertTrue("a group of several is AND or OR: " + group.getType(),
                "AND".equals(group.getType()) || "OR".equals(group.getType()));
        for (Object child : children) if (child instanceof ConditionsDescriptor) assertNormalGroup((ConditionsDescriptor) child);
    }

    @Test
    public void aLeafOfAnAndRootIsRemovedWidensAccessAndTheOthersKeepTheirXmlAndOrder() {
        WorkflowDescriptor d = workflow();
        List<String> before = conditionXml(action(d, 11));

        ConditionDescriptors.Removal removal = remove(d, 11, at(d, 11, 1));

        assertEquals(1, removal.removed().size());
        assertEquals(path(1), removal.removed().get(0).path());
        assertEquals("OTHER", removal.removed().get(0).node().getKind());
        assertEquals(ConditionDescriptors.Effect.WIDENS, removal.removed().get(0).effect());
        assertTrue(removal.emptied().isEmpty());
        assertFalse(removal.cleared());
        assertTrue(removal.normalized().isEmpty());
        assertEquals(before.subList(1, 3), conditionXml(action(d, 11)));
        assertEquals("AND", root(action(d, 11)).getType());
        assertNormalForm(d, 11);
    }

    @Test
    public void aLeafOfAnOrGroupNarrowsAccessAndTheGroupLeftWithOneChildBecomesAnd() {
        WorkflowDescriptor d = workflow();

        ConditionDescriptors.Removal removal = remove(d, 14, at(d, 14, 2, 1));

        assertEquals(ConditionDescriptors.Effect.NARROWS, removal.removed().get(0).effect());
        assertEquals("GROUP", removal.removed().get(0).node().getKind());
        assertEquals(Arrays.asList(new ConditionDescriptors.Normalized(path(2), "OR")), removal.normalized());
        assertTrue(removal.emptied().isEmpty());
        ConditionsDescriptor inner = (ConditionsDescriptor) root(action(d, 14)).getConditions().get(1);
        assertEquals("AND", inner.getType());
        assertEquals(1, inner.getConditions().size());
        assertEquals("PROJECT_ROLE", ConditionDescriptors.read(action(d, 14), NAMES).getChildren().get(1).getChildren().get(0).getKind());
        assertNormalForm(d, 14);
    }

    @Test
    public void removingEveryChildOfAGroupRemovesTheGroupAndTheEffectIsThatOfTheGroupsParent() {
        WorkflowDescriptor d = workflow();

        ConditionDescriptors.Removal removal = remove(d, 14, at(d, 14, 2, 1), at(d, 14, 2, 2));

        assertEquals(2, removal.removed().size());
        for (ConditionDescriptors.Removed removed : removal.removed()) {
            assertEquals("the group that vanishes sits in an AND root", ConditionDescriptors.Effect.WIDENS, removed.effect());
        }
        assertEquals(Arrays.asList(new ConditionDescriptors.Emptied(path(2), "OR")), removal.emptied());
        assertFalse(removal.cleared());
        assertTrue("the AND root keeps its type", removal.normalized().isEmpty());
        ConditionsDescriptor root = root(action(d, 14));
        assertEquals("AND", root.getType());
        assertEquals(1, root.getConditions().size());
        assertTrue(root.getConditions().get(0) instanceof ConditionDescriptor);
        assertNormalForm(d, 14);
    }

    @Test
    public void aWholeGroupIsRemovedWithItsSubtreeByTheFingerprintOfTheGroup() {
        WorkflowDescriptor d = workflow();

        ConditionDescriptors.Removal removal = remove(d, 14, at(d, 14, 2));

        assertEquals("COMPOUND", removal.removed().get(0).node().getKind());
        assertEquals("OR", removal.removed().get(0).node().getOperator());
        assertEquals(2, removal.removed().get(0).node().getChildren().size());
        assertEquals(ConditionDescriptors.Effect.WIDENS, removal.removed().get(0).effect());
        assertEquals(1, root(action(d, 14)).getConditions().size());
        assertNormalForm(d, 14);
    }

    @Test
    public void aLeafOfANestedAndKeepsItsGroupAndItsTypeUntouchedAndNothingIsReported() {
        WorkflowDescriptor d = workflow();

        ConditionDescriptors.Removal removal = remove(d, 19, at(d, 19, 1, 2));

        assertEquals(ConditionDescriptors.Effect.WIDENS, removal.removed().get(0).effect());
        assertTrue("the nested group was AND already", removal.normalized().isEmpty());
        ConditionsDescriptor nested = (ConditionsDescriptor) root(action(d, 19)).getConditions().get(0);
        assertEquals("AND", nested.getType());
        assertEquals(1, nested.getConditions().size());
        assertEquals("GROUP", ConditionDescriptors.read(action(d, 19), NAMES).getChildren().get(0).getChildren().get(0).getKind());
        assertNormalForm(d, 19);
    }

    @Test
    public void anOrRootLeftWithOneChildBecomesAndAndRemovingFromItNarrows() {
        WorkflowDescriptor d = workflow();

        ConditionDescriptors.Removal removal = remove(d, 15, at(d, 15, 2));

        assertEquals(ConditionDescriptors.Effect.NARROWS, removal.removed().get(0).effect());
        assertEquals(Arrays.asList(new ConditionDescriptors.Normalized(path(), "OR")), removal.normalized());
        assertEquals("AND", root(action(d, 15)).getType());
        assertEquals(1, root(action(d, 15)).getConditions().size());
        assertNormalForm(d, 15);
    }

    @Test
    public void anOrRootWithThreeChildrenKeepsOrAndNarrows() {
        WorkflowDescriptor d = removalWorkflow();

        ConditionDescriptors.Removal removal = remove(d, 24, at(d, 24, 3));

        assertEquals(ConditionDescriptors.Effect.NARROWS, removal.removed().get(0).effect());
        assertTrue(removal.normalized().isEmpty());
        assertEquals("OR", root(action(d, 24)).getType());
        assertEquals(2, root(action(d, 24)).getConditions().size());
        assertNormalForm(d, 24);
    }

    @Test
    public void removingTheOnlyConditionRemovesTheRestrictionAndTheEffectIsRemovesAll() {
        for (int[] target : new int[][]{{16, 1}, {12, 1}}) {
            WorkflowDescriptor d = workflow();

            ConditionDescriptors.Removal removal = remove(d, target[0], at(d, target[0], target[1]));

            assertEquals("action " + target[0], ConditionDescriptors.Effect.REMOVES_ALL, removal.removed().get(0).effect());
            assertTrue(removal.cleared());
            assertNull("action " + target[0], action(d, target[0]).getRestriction());
            assertFalse(DescriptorFacts.xml(action(d, target[0])).contains("restrict-to"));
            assertFalse(ConditionDescriptors.hasConditions(action(d, target[0])));
            assertNull(ConditionDescriptors.read(action(d, target[0]), NAMES));
            assertNormalForm(d, target[0]);
        }
    }

    @Test
    public void anEmptiedGroupVanishesWithItsRootWhenItWasTheOnlyChild() {
        WorkflowDescriptor d = removalWorkflow();

        ConditionDescriptors.Removal removal = remove(d, 19, at(d, 19, 1, 1), at(d, 19, 1, 2));

        assertEquals(Arrays.asList(new ConditionDescriptors.Emptied(path(1), "AND")), removal.emptied());
        assertTrue(removal.cleared());
        for (ConditionDescriptors.Removed removed : removal.removed()) {
            assertEquals(ConditionDescriptors.Effect.REMOVES_ALL, removed.effect());
        }
        assertNull(action(d, 19).getRestriction());
        assertNormalForm(d, 19);
    }

    @Test
    public void anEmptiedGroupInAnOrRootNarrowsAndTheRootLeftWithOneChildBecomesAnd() {
        WorkflowDescriptor d = removalWorkflow();

        ConditionDescriptors.Removal removal = remove(d, 33, at(d, 33, 2, 1), at(d, 33, 2, 2));

        assertEquals(Arrays.asList(new ConditionDescriptors.Emptied(path(2), "AND")), removal.emptied());
        for (ConditionDescriptors.Removed removed : removal.removed()) {
            assertEquals(ConditionDescriptors.Effect.NARROWS, removed.effect());
        }
        assertEquals(Arrays.asList(new ConditionDescriptors.Normalized(path(), "OR")), removal.normalized());
        assertEquals("AND", root(action(d, 33)).getType());
        assertNormalForm(d, 33);
    }

    @Test
    public void aRootWithoutATypeGetsTheExplicitAndWhenAChildIsRemoved() {
        // The DTD has no group without a type, but a descriptor built in memory can have one: Jira reads it as AND.
        WorkflowDescriptor d = workflow();
        root(action(d, 11)).setType(null);

        ConditionDescriptors.Removal removal = remove(d, 11, at(d, 11, 3));

        assertEquals(Arrays.asList(new ConditionDescriptors.Normalized(path(), "")), removal.normalized());
        assertEquals("AND", root(action(d, 11)).getType());
        assertEquals(2, root(action(d, 11)).getConditions().size());
        assertNormalForm(d, 11);

        WorkflowDescriptor single = workflow();
        root(action(single, 11)).setType(null);
        remove(single, 11, at(single, 11, 2), at(single, 11, 3));
        assertEquals("a single child is written without a type; in memory it is AND", "AND", root(action(single, 11)).getType());
        assertNormalForm(single, 11);
    }

    @Test
    public void everyKindOfNodeIsRemovedAndRemainsDescribedAsItWasRead() {
        WorkflowDescriptor d = removalWorkflow();
        ConditionNode read = ConditionDescriptors.read(action(d, 30), NAMES);
        ConditionDescriptors.Address[] all = new ConditionDescriptors.Address[6];
        for (int i = 0; i < 6; i++) all[i] = at(d, 30, i + 1);

        ConditionDescriptors.Removal removal = remove(d, 30, all);

        List<String> kinds = new ArrayList<String>();
        for (ConditionDescriptors.Removed removed : removal.removed()) {
            kinds.add(removed.node().getKind());
            assertEquals(ConditionDescriptors.Effect.REMOVES_ALL, removed.effect());
            assertEquals(read.getChildren().get(removed.path().get(0) - 1).getFingerprint(), removed.node().getFingerprint());
        }
        assertEquals(Arrays.asList("ONLY_REPORTER", "ONLY_ASSIGNEE", "HIDE_TRANSITION", "USERS", "USER_IN_FIELDS", "PROJECT_ROLE"), kinds);
        assertTrue(removal.cleared());
        assertNormalForm(d, 30);
    }

    @Test
    public void theOrderOfTheAddressesInTheRequestDoesNotChangeWhatIsRemoved() {
        WorkflowDescriptor forward = workflow(), backward = workflow();

        remove(forward, 14, at(forward, 14, 2, 1), at(forward, 14, 2, 2), at(forward, 14, 1));
        remove(backward, 14, at(backward, 14, 1), at(backward, 14, 2, 2), at(backward, 14, 2, 1));

        assertFalse("everything went", ConditionDescriptors.hasConditions(action(forward, 14)));
        assertEquals(DescriptorFacts.xml(action(forward, 14)), DescriptorFacts.xml(action(backward, 14)));
        assertNormalForm(forward, 14);
    }

    @Test
    public void aWrongFingerprintOrAnAddressThatDoesNotExistIsRefusedAndNothingChanges() {
        WorkflowDescriptor d = workflow();
        ConditionDescriptors.Address neighbour = new ConditionDescriptors.Address(path(1), at(d, 11, 2).fingerprint());
        ConditionDescriptors.Address group = new ConditionDescriptors.Address(path(2, 1), at(d, 14, 2).fingerprint());
        String actual = at(d, 11, 1).fingerprint();

        for (ConditionDescriptors.Address wrong : Arrays.asList(neighbour,
                new ConditionDescriptors.Address(path(1), "0".repeat(64)))) {
            EditFailure e = refused(EditErrorCode.VALIDATION_ERROR, d, 11, wrong);
            assertFalse("the actual fingerprint is never shown", e.getMessage().contains(actual));
            assertTrue(e.getMessage(), e.getMessage().contains("11") && e.getMessage().contains("[1]"));
        }
        refused(EditErrorCode.VALIDATION_ERROR, d, 14, group);
        for (int[] missing : new int[][]{{0}, {-1}, {99}, {1, 1}, {2, 3}}) {
            refused(EditErrorCode.VALIDATION_ERROR, d, 14, new ConditionDescriptors.Address(path(missing), actual));
        }
        refused(EditErrorCode.VALIDATION_ERROR, d, 14, new ConditionDescriptors.Address(path(), actual));
        refused(EditErrorCode.VALIDATION_ERROR, d, 13, new ConditionDescriptors.Address(path(1), actual));
    }

    @Test
    public void aMalformedFingerprintARepeatedPathAndAPathInsideARemovedGroupAreRefused() {
        WorkflowDescriptor d = workflow();
        ConditionDescriptors.Address one = at(d, 14, 1), group = at(d, 14, 2), inside = at(d, 14, 2, 1);

        for (String malformed : Arrays.asList("abc", one.fingerprint().toUpperCase(), one.fingerprint().substring(1), one.fingerprint() + "0", "")) {
            refused(EditErrorCode.VALIDATION_ERROR, d, 14, new ConditionDescriptors.Address(one.path(), malformed));
        }
        refused(EditErrorCode.VALIDATION_ERROR, d, 14, one, one);
        refused(EditErrorCode.VALIDATION_ERROR, d, 14, group, inside);
        refused(EditErrorCode.VALIDATION_ERROR, d, 14, inside, group);
    }

    @Test
    public void aParentWhoseTypeIsNeitherAndNorOrIsRefusedAsUnsupported() {
        // The DTD allows only AND and OR, so such a group exists only in memory.
        WorkflowDescriptor d = workflow();
        ((ConditionsDescriptor) root(action(d, 14)).getConditions().get(1)).setType("XOR");

        refused(EditErrorCode.UNSUPPORTED_DESCRIPTOR, d, 14, at(d, 14, 2, 1));
        ConditionDescriptors.Removal sibling = remove(d, 14, at(d, 14, 1));
        assertEquals("a sibling of the odd group is removable", ConditionDescriptors.Effect.WIDENS, sibling.removed().get(0).effect());

        WorkflowDescriptor odd = workflow();
        root(action(odd, 14)).setType("XOR");
        refused(EditErrorCode.UNSUPPORTED_DESCRIPTOR, odd, 14, at(odd, 14, 1));
    }

    // ---- GH-58: previous_status ---------------------------------------------------------------------------------

    private static final java.util.function.Function<String, String> STATUS_NAMES = id -> "1".equals(id) ? "Open" : null;

    private static ConditionDescriptors.Candidate previous(String status, PreviousStatusHistory.Mode mode, boolean invert) {
        return ConditionDescriptors.Candidate.previousStatus(status, mode, invert);
    }

    @Test
    public void thePreviousStatusConditionIsReadWithItsStatusCurrentNameModeAndInversion() {
        ConditionNode root = ConditionDescriptors.read(action(previousStatusWorkflow(), 23), NAMES, STATUS_NAMES);

        assertEquals(Arrays.asList("GROUP", "PREVIOUS_STATUS", "PROJECT_ROLE"), kinds(root));
        ConditionNode node = root.getChildren().get(1);
        assertEquals(2, node.getPosition());
        assertEquals(Arrays.asList(2), node.getPath());
        assertEquals("1", node.getStatusId());
        assertEquals("Open", node.getStatusName());
        assertEquals("IMMEDIATELY_PREVIOUS", node.getMode());
        assertEquals(Boolean.FALSE, node.getInverted());
        assertNull(node.getClassName());
        assertNull(node.getDetails());

        ConditionNode gone = ConditionDescriptors.read(action(previousStatusWorkflow(), 27), NAMES, STATUS_NAMES).getChildren().get(1);
        assertEquals("PREVIOUS_STATUS", gone.getKind());
        assertEquals("999", gone.getStatusId());
        assertNull("Jira has no status 999 any more", gone.getStatusName());
        assertTrue(json(gone), !json(gone).contains("statusName") && json(gone).contains("\"statusId\":\"999\"") && json(gone).contains("\"mode\":\"ANY_PREVIOUS\""));
    }

    @Test
    public void renamingTheStatusChangesTheNameAndNothingTheNodeIsAddressedBy() {
        WorkflowDescriptor d = previousStatusWorkflow();
        ConditionNode before = ConditionDescriptors.read(action(d, 23), NAMES, STATUS_NAMES).getChildren().get(1);
        ConditionNode renamed = ConditionDescriptors.read(action(d, 23), NAMES, id -> "Reopened").getChildren().get(1);

        assertEquals("Open", before.getStatusName());
        assertEquals("Reopened", renamed.getStatusName());
        assertEquals(before.getStatusId(), renamed.getStatusId());
        assertEquals(before.getFingerprint(), renamed.getFingerprint());
        assertEquals(before.getPath(), renamed.getPath());
    }

    @Test
    public void everyFormThatIsNotTheExactOneIsAnOtherConditionAndIsNotMatchedByARequest() {
        WorkflowDescriptor d = previousStatusWorkflow();
        ConditionNode extra = ConditionDescriptors.read(action(d, 25), NAMES, STATUS_NAMES);
        assertEquals(Arrays.asList("OTHER", "GROUP"), kinds(extra));
        assertEquals(PreviousStatusHistory.CONDITION_CLASS, extra.getChildren().get(0).getClassName());
        ConditionNode forms = ConditionDescriptors.read(action(d, 28), NAMES, STATUS_NAMES);
        assertEquals("a negated and a mistyped condition", Arrays.asList("OTHER", "OTHER"), kinds(forms));
        assertEquals(Arrays.asList("OTHER", "PREVIOUS_STATUS"), kinds(ConditionDescriptors.read(action(d, 27), NAMES, STATUS_NAMES)));
    }

    @Test
    public void theUnknownModeIsRecognizedAsOtherAndRequestedShapesAreRefusedInTheTree() {
        WorkflowDescriptor d = previousStatusWorkflow();
        for (int id : new int[] {25, 27, 28}) {
            assertTrue("transition " + id, ConditionDescriptors.leaves(action(d, id)).stream().anyMatch(
                    c -> ConditionDescriptors.unrecognizedShape(c, previous("1", PreviousStatusHistory.Mode.ANY_PREVIOUS, false))));
        }
        for (int id : new int[] {21, 23, 26}) {
            assertFalse("transition " + id, ConditionDescriptors.leaves(action(d, id)).stream().anyMatch(
                    c -> ConditionDescriptors.unrecognizedShape(c, previous("1", PreviousStatusHistory.Mode.ANY_PREVIOUS, false))));
        }
    }

    @Test
    public void thePreviousStatusConditionIsAppendedLastInTheCapturedFormAndEverythingElseStays() {
        for (PreviousStatusHistory.Mode mode : PreviousStatusHistory.Mode.values()) {
            for (boolean invert : new boolean[] {false, true}) {
                WorkflowDescriptor d = previousStatusWorkflow();
                ActionDescriptor action = action(d, 21);
                List<String> before = conditionXml(action);
                Map<Integer, String> others = actionsExcept(d, 21);

                assertEquals(ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(action, previous("1", mode, invert)).outcome());
                assertEquals(3, ConditionDescriptors.apply(action, previous("1", mode, invert), null));

                List<String> after = conditionXml(action);
                assertEquals(before, after.subList(0, 2));
                ConditionDescriptor added = conditions(action).get(2);
                Map<String, String> expected = new LinkedHashMap<String, String>();
                expected.put("class.name", PreviousStatusHistory.CONDITION_CLASS);
                expected.put("statusId", "1");
                expected.put("mode", mode.name());
                expected.put("invert", Boolean.toString(invert));
                assertEquals(expected, new LinkedHashMap<Object, Object>(added.getArgs()));
                assertEquals("class", added.getType());
                assertEquals("", added.getName());
                assertFalse(added.isNegate());
                assertEquals("AND", root(action).getType());
                assertEquals(others, actionsExcept(d, 21));

                ConditionNode node = ConditionDescriptors.read(action, NAMES, STATUS_NAMES).getChildren().get(2);
                assertEquals("PREVIOUS_STATUS", node.getKind());
                assertEquals(mode.name(), node.getMode());
                assertEquals(Boolean.valueOf(invert), node.getInverted());
                ConditionNode reloaded = ConditionDescriptors.read(action(reloaded(d), 21), NAMES, STATUS_NAMES).getChildren().get(2);
                assertEquals("Jira's XML round trip does not change what is read", json(node), json(reloaded));
                assertEquals(DescriptorFacts.definition(d), DescriptorFacts.definition(reloaded(d)));
            }
        }
    }

    @Test
    public void aTransitionWithoutConditionsGetsAnAndRootWithTheOnePreviousStatusCondition() {
        WorkflowDescriptor d = previousStatusWorkflow();
        ActionDescriptor action = action(d, 22);

        assertEquals(ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(action, previous("1", PreviousStatusHistory.Mode.ANY_PREVIOUS, false)).outcome());
        assertEquals(1, ConditionDescriptors.apply(action, previous("1", PreviousStatusHistory.Mode.ANY_PREVIOUS, false), null));

        ConditionNode root = ConditionDescriptors.read(action(reloaded(d), 22), NAMES, STATUS_NAMES);
        assertEquals("AND", root.getOperator());
        assertEquals(Arrays.asList("PREVIOUS_STATUS"), kinds(root));
    }

    @Test
    public void theSameConditionIsUnchangedAndTheOppositeInversionOfTheSameStatusAndModeIsAConflict() {
        WorkflowDescriptor d = previousStatusWorkflow();
        ActionDescriptor held = action(d, 26);
        ActionDescriptor back = action(d, 23);

        assertEquals(ConditionDescriptors.Outcome.UNCHANGED, ConditionDescriptors.check(held, previous("1", PreviousStatusHistory.Mode.ANY_PREVIOUS, false)).outcome());
        assertEquals(ConditionDescriptors.Outcome.UNCHANGED, ConditionDescriptors.check(back, previous("1", PreviousStatusHistory.Mode.IMMEDIATELY_PREVIOUS, false)).outcome());
        ConditionDescriptors.Check conflict = ConditionDescriptors.check(held, previous("1", PreviousStatusHistory.Mode.ANY_PREVIOUS, true));
        assertEquals(ConditionDescriptors.Outcome.CONFLICT, conflict.outcome());
        assertTrue(conflict.reason(), conflict.reason().contains("never run"));
        assertEquals(ConditionDescriptors.Outcome.CONFLICT, ConditionDescriptors.check(back, previous("1", PreviousStatusHistory.Mode.IMMEDIATELY_PREVIOUS, true)).outcome());
        // Another mode, another status, or another transition is another condition.
        assertEquals(ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(held, previous("1", PreviousStatusHistory.Mode.IMMEDIATELY_PREVIOUS, true)).outcome());
        assertEquals(ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(held, previous("2", PreviousStatusHistory.Mode.ANY_PREVIOUS, true)).outcome());
        assertEquals(ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(action(d, 21), previous("1", PreviousStatusHistory.Mode.ANY_PREVIOUS, true)).outcome());
        // A condition that is not in the exact form is not a match, whatever its arguments say.
        assertEquals(ConditionDescriptors.Outcome.ADD, ConditionDescriptors.check(action(d, 25), previous("1", PreviousStatusHistory.Mode.ANY_PREVIOUS, false)).outcome());
    }

    @Test
    public void anOrRootIsRefusedForThePreviousStatusConditionAsForAnyOther() {
        ConditionDescriptors.Check check = ConditionDescriptors.check(action(previousStatusWorkflow(), 24), previous("1", PreviousStatusHistory.Mode.ANY_PREVIOUS, false));

        assertEquals(ConditionDescriptors.Outcome.UNSUPPORTED, check.outcome());
        assertTrue(check.reason(), check.reason().contains("OR"));
    }

    @Test
    public void thePreviousStatusConditionIsRemovedLikeAnyOtherNodeAndItsNeighboursStay() {
        WorkflowDescriptor d = previousStatusWorkflow();
        ActionDescriptor action = action(d, 23);
        List<String> before = conditionXml(action);

        ConditionDescriptors.Removal removal = remove(d, 23, at(d, 23, 2));

        assertEquals(1, removal.removed().size());
        ConditionDescriptors.Removed removed = removal.removed().get(0);
        assertEquals("PREVIOUS_STATUS", removed.node().getKind());
        assertEquals(ConditionDescriptors.Effect.WIDENS, removed.effect());
        assertEquals("1", removed.node().getStatusId());
        assertEquals("IMMEDIATELY_PREVIOUS", removed.node().getMode());
        assertEquals(Arrays.asList(before.get(0), before.get(2)), conditionXml(action));
        assertEquals(Arrays.asList("GROUP", "PROJECT_ROLE"), kinds(ConditionDescriptors.read(action, NAMES)));
    }

    private static List<String> kinds(ConditionNode root) {
        List<String> kinds = new ArrayList<String>();
        for (ConditionNode child : root.getChildren()) kinds.add(child.getKind());
        return kinds;
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private static ConditionsDescriptor root(ActionDescriptor action) {
        return action.getRestriction().getConditionsDescriptor();
    }

    private static List<ConditionDescriptor> conditions(ActionDescriptor action) {
        List<ConditionDescriptor> list = new ArrayList<ConditionDescriptor>();
        for (Object o : root(action).getConditions()) list.add((ConditionDescriptor) o);
        return list;
    }

    private static List<String> conditionXml(ActionDescriptor action) {
        List<String> xml = new ArrayList<String>();
        for (Object o : root(action).getConditions()) xml.add(DescriptorFacts.xml((com.opensymphony.workflow.util.XMLizable) o));
        return xml;
    }

    private static Map<Integer, String> actionsExcept(WorkflowDescriptor d, int skip) {
        Map<Integer, String> xml = new LinkedHashMap<Integer, String>();
        for (DescriptorFacts.Located located : DescriptorFacts.locate(d).values()) {
            if (located.id() != skip) xml.put(located.id(), DescriptorFacts.xml(located.action()));
        }
        return xml;
    }

    /** A node as JSON text, to compare two nodes by what the model sees. */
    private static String json(ConditionNode node) {
        try {
            return new ObjectMapper().writeValueAsString(node);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- GH-52: the condition tree ------------------------------------------------------------------------------

    private static final String LABEL = "Transition 5 'Edit'";
    private static final java.util.function.BiFunction<ConditionDescriptors.Candidate, List<Integer>, String> FUNCTION_IDS =
            (candidate, path) -> java.util.UUID.nameUUIDFromBytes(("t:" + path + ":" + candidate.functionIdSeed())
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();

    private static ConditionDescriptors.Candidate candidateOf(TreeNode row) {
        ConfigureWorkflowRequest.Parameters parameters = row.parameters();
        boolean invert = Boolean.TRUE.equals(parameters.invert());
        switch (row.template()) {
            case "group":
                return ConditionDescriptors.Candidate.group(parameters.group());
            case "only_assignee":
                return ConditionDescriptors.Candidate.nativeCondition(ConditionDescriptors.NativeCondition.ASSIGNEE);
            case "only_reporter":
                return ConditionDescriptors.Candidate.nativeCondition(ConditionDescriptors.NativeCondition.REPORTER);
            case "project_role": {
                List<Long> ids = new ArrayList<Long>();
                for (String id : parameters.roles()) ids.add(Long.valueOf(id));
                return ConditionDescriptors.Candidate.roles(ids, invert);
            }
            case "previous_status":
                return ConditionDescriptors.Candidate.previousStatus(parameters.statusId(),
                        PreviousStatusHistory.Mode.valueOf(parameters.mode()), invert);
            default:
                throw new AssertionError("template " + row.template());
        }
    }

    private static ConditionTreeEditor.Result edit(ActionDescriptor action, TreeNode... rows) {
        return ConditionTreeEditor.apply(action, 5, Arrays.asList(rows), LABEL, ConditionDescriptorsTest::candidateOf, FUNCTION_IDS);
    }

    /** Refused with this code, naming the transition; the descriptor stays exactly as it was. */
    private static EditFailure refusedTree(EditErrorCode code, ActionDescriptor action, List<TreeNode> rows) {
        String before = DescriptorFacts.xml(action);
        try {
            ConditionTreeEditor.apply(action, 5, rows, LABEL, ConditionDescriptorsTest::candidateOf, FUNCTION_IDS);
        } catch (EditFailure e) {
            assertEquals(e.getMessage(), code, e.getCode());
            assertTrue(e.getMessage(), e.getMessage().contains(LABEL));
            assertEquals("nothing changed", before, DescriptorFacts.xml(action));
            return e;
        }
        fail("the tree should be refused with " + code + ": " + rows);
        return null;
    }

    private static EditFailure refusedTree(ActionDescriptor action, TreeNode... rows) {
        return refusedTree(EditErrorCode.VALIDATION_ERROR, action, Arrays.asList(rows));
    }

    private static ConditionNode node(ActionDescriptor action, int... path) {
        ConditionNode node = ConditionDescriptors.read(action, NAMES);
        for (int index : path) node = node.getChildren().get(index - 1);
        return node;
    }

    private static TreeSource source(ConditionNode node) {
        return new TreeSource(node.getPath(), node.getFingerprint());
    }

    private static TreeNode andRow(int parent) { return new TreeNode(parent, "GROUP", "AND", null, null, null); }
    private static TreeNode orRow(int parent) { return new TreeNode(parent, "GROUP", "OR", null, null, null); }
    private static TreeNode expandRow(int parent, String operator, ConditionNode source) {
        return new TreeNode(parent, "GROUP", operator, source(source), null, null);
    }
    private static TreeNode keepRow(int parent, ConditionNode source) { return new TreeNode(parent, "KEEP", null, source(source), null, null); }
    private static TreeNode assigneeRow(int parent) {
        return new TreeNode(parent, "LEAF", null, null, "only_assignee", new ConfigureWorkflowRequest.Parameters(null, null, null, null, null, null, null));
    }
    private static TreeNode groupRow(int parent, String name) {
        return new TreeNode(parent, "LEAF", null, null, "group", new ConfigureWorkflowRequest.Parameters(null, name, null, null, null, null, null));
    }
    private static TreeNode roleRow(int parent, boolean invert, String... roles) {
        return new TreeNode(parent, "LEAF", null, null, "project_role",
                new ConfigureWorkflowRequest.Parameters(null, null, Arrays.asList(roles), invert ? Boolean.TRUE : null, null, null, null));
    }
    private static TreeNode previousRow(int parent, boolean invert) {
        return new TreeNode(parent, "LEAF", null, null, "previous_status",
                new ConfigureWorkflowRequest.Parameters(null, null, null, invert ? Boolean.TRUE : null, null, "1", "ANY_PREVIOUS"));
    }

    private static List<TreeNode> rows(TreeNode... rows) {
        return Arrays.asList(rows);
    }

    @Test
    public void theExampleOnATransitionWithoutConditionsReadsBackWithTheRightTruthTableAfterAnXmlRoundTrip() {
        WorkflowDescriptor d = single("");
        ActionDescriptor action = action(d, 5);

        ConditionTreeEditor.Result result = edit(action, andRow(0), orRow(1), assigneeRow(2), roleRow(2, false, "10001"),
                roleRow(1, true, "10002"));

        assertTrue(result.changed());
        assertNormalForm(d, 5);
        ConditionNode root = ConditionDescriptors.read(action(reloaded(d), 5), NAMES);
        assertEquals("AND", root.getOperator());
        assertEquals(Arrays.asList("COMPOUND", "PROJECT_ROLE"), kinds(root));
        ConditionNode or = root.getChildren().get(0);
        assertEquals("OR", or.getOperator());
        assertEquals(path(1), or.getPath());
        assertEquals(Arrays.asList("ONLY_ASSIGNEE", "PROJECT_ROLE"), kinds(or));
        assertEquals(Arrays.asList(10001L), or.getChildren().get(1).getRoleIds());
        assertEquals(Boolean.FALSE, or.getChildren().get(1).getInverted());
        assertEquals(Arrays.asList(10002L), root.getChildren().get(1).getRoleIds());
        assertEquals(Boolean.TRUE, root.getChildren().get(1).getInverted());
        assertEquals("the same role must not be read as another", "Administrators", root.getChildren().get(1).getRoles().get(0).getName());
        assertEquals("00101010", ConditionTruthTable.of(root, 10001L, 10002L));
        assertEquals("((only_assignee OR project_role [10001]) AND NOT project_role [10002])", ConditionExpressions.of(root));
        assertNotEquals(or.getChildren().get(1).getFunctionId(), root.getChildren().get(1).getFunctionId());
    }

    @Test
    public void anExpressionPutsEveryGroupInParenthesesAndNotOnlyBeforeAnInvertedLeafAndQuotesWhatCouldBeReadAsSyntax() {
        ConditionNode other = ConditionNode.other(6, "class", "x.Secret", "canned").withAddressing(path(2, 6), "ab", null, null);
        ConditionNode tree = ConditionNode.compound(1, "AND", Arrays.asList(
                ConditionNode.group(1, "a) OR (b"),
                ConditionNode.compound(2, "OR", Arrays.asList(
                        ConditionNode.projectRole(1, Arrays.asList(10002L, 10101L), Collections.<RoleRef>emptyList(), true),
                        ConditionNode.users(2, Arrays.asList("al\"ice", "bob"), false),
                        ConditionNode.userInFields(3, Arrays.asList("assignee"), true),
                        ConditionNode.group(4, "x\\y"),
                        ConditionNode.projectRole(5, Arrays.asList(1L), Collections.<RoleRef>emptyList(), false))),
                ConditionNode.onlyReporter(3), ConditionNode.hideTransition(4),
                ConditionNode.previousStatus(5, "3", "Done", "ANY_PREVIOUS", true),
                other));

        assertEquals("(group \"a) OR (b\" AND (NOT project_role [10002, 10101] OR users [\"al\\\"ice\", \"bob\"] "
                + "OR NOT user_in_fields [\"assignee\"] OR group \"x\\\\y\" OR project_role [1]) AND only_reporter AND hide_transition "
                + "AND NOT previous_status 3 ANY_PREVIOUS AND OTHER@2.6)", ConditionExpressions.of(tree));
        assertEquals("a single child is still a group", "(only_assignee)",
                ConditionExpressions.of(ConditionNode.compound(1, "AND", Arrays.asList(ConditionNode.onlyAssignee(1)))));
        assertFalse("an OTHER condition shows neither class nor script", ConditionExpressions.of(tree).contains("Secret")
                || ConditionExpressions.of(tree).contains("canned"));
    }

    @Test
    public void wrappingTheOrRootKeepsItsChildrenByteForByteAndMovesTheirAddresses() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 15);
        ConditionNode before = node(action);
        String orXml = DescriptorFacts.xml(root(action));
        Map<Integer, String> neighbours = actionsExcept(d, 15);

        ConditionTreeEditor.Result result = edit(action, andRow(0), keepRow(1, before), assigneeRow(1));

        assertTrue(result.changed());
        assertEquals(neighbours, actionsExcept(d, 15));
        assertNormalForm(d, 15);
        ConditionNode after = node(action);
        assertEquals("AND", after.getOperator());
        assertEquals(Arrays.asList("COMPOUND", "ONLY_ASSIGNEE"), kinds(after));
        ConditionNode kept = after.getChildren().get(0);
        assertEquals("OR", kept.getOperator());
        assertEquals("the kept group is the old root, not a rebuilt copy", before.getFingerprint(), kept.getFingerprint());
        assertEquals(orXml, DescriptorFacts.xml((com.opensymphony.workflow.util.XMLizable) root(action).getConditions().get(0)));
        assertEquals(path(1, 1), kept.getChildren().get(0).getPath());
        assertEquals("the address of a moved node changes, its content does not", before.getChildren().get(1).getFingerprint(),
                kept.getChildren().get(1).getFingerprint());
        assertEquals(path(1, 2), kept.getChildren().get(1).getPath());
        assertNotEquals(before.getFingerprint(), after.getFingerprint());
        assertTrue(result.widenedToOr().isEmpty() && result.orWithNewAlternatives().isEmpty() && result.orWrappers().isEmpty());
        assertEquals("((group \"Team-A\" OR OTHER@1.2) AND only_assignee)", ConditionExpressions.of(after));
    }

    @Test
    public void anAlternativeIsAppendedToTheOrRootAndTheOldBranchesStayInTheirOrder() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 15);
        ConditionNode before = node(action);
        List<String> oldXml = conditionXml(action);

        ConditionTreeEditor.Result result = edit(action, expandRow(0, "OR", before), keepRow(1, node(action, 1)),
                keepRow(1, node(action, 2)), roleRow(1, false, "10001"));

        assertNormalForm(d, 15);
        assertEquals(oldXml, conditionXml(action).subList(0, 2));
        ConditionNode after = node(action);
        assertEquals("OR", after.getOperator());
        assertEquals(Arrays.asList("GROUP", "OTHER", "PROJECT_ROLE"), kinds(after));
        assertEquals(path(3), after.getChildren().get(2).getPath());
        assertEquals(Arrays.asList(path()), result.orWithNewAlternatives());
        assertTrue(result.widenedToOr().isEmpty());
        assertEquals(before.getChildren().get(0).getFingerprint(), after.getChildren().get(0).getFingerprint());
        assertNotEquals("the group that gained a child has another hash", before.getFingerprint(), after.getFingerprint());
    }

    @Test
    public void theOperatorOfAnExpandedGroupChangesOnlyWhenARowSaysSoAndItsChildrenStay() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 11);
        ConditionNode before = node(action);
        List<String> oldXml = conditionXml(action);

        ConditionTreeEditor.Result result = edit(action, expandRow(0, "OR", before), keepRow(1, node(action, 1)),
                keepRow(1, node(action, 2)), keepRow(1, node(action, 3)));

        assertNormalForm(d, 11);
        assertEquals(oldXml, conditionXml(action));
        assertEquals("OR", node(action).getOperator());
        assertEquals(Arrays.asList(path()), result.widenedToOr());
        assertTrue(result.orWithNewAlternatives().isEmpty());
        assertEquals("(OTHER@1 OR project_role [10002] OR group \"jira-administrators\")", ConditionExpressions.of(node(action)));

        ActionDescriptor nested = action(d, 14);
        ConditionNode tree = node(nested);
        ConditionTreeEditor.Result narrowed = edit(nested, expandRow(0, "AND", tree), keepRow(1, node(nested, 1)),
                expandRow(1, "AND", node(nested, 2)), keepRow(3, node(nested, 2, 1)), keepRow(3, node(nested, 2, 2)));
        assertNormalForm(d, 14);
        assertEquals("AND", node(nested, 2).getOperator());
        assertTrue("OR to AND is no widening", narrowed.widenedToOr().isEmpty());
    }

    @Test
    public void adjacentChildrenAreWrappedInANewOrGroupAndTheNeighbourStays() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 11);
        ConditionNode before = node(action);
        ConditionNode first = node(action, 1), second = node(action, 2), third = node(action, 3);

        ConditionTreeEditor.Result result = edit(action, expandRow(0, "AND", before), keepRow(1, first), orRow(1),
                keepRow(3, second), keepRow(3, third));

        assertNormalForm(d, 11);
        ConditionNode after = node(action);
        assertEquals(Arrays.asList("OTHER", "COMPOUND"), kinds(after));
        assertEquals(first.getFingerprint(), after.getChildren().get(0).getFingerprint());
        ConditionNode wrapper = after.getChildren().get(1);
        assertEquals("OR", wrapper.getOperator());
        assertEquals(second.getFingerprint(), wrapper.getChildren().get(0).getFingerprint());
        assertEquals(third.getFingerprint(), wrapper.getChildren().get(1).getFingerprint());
        assertEquals(path(2, 2), wrapper.getChildren().get(1).getPath());
        assertEquals(Arrays.asList(path(2)), result.orWrappers());
        assertEquals("(OTHER@1 AND (project_role [10002] OR group \"jira-administrators\"))", ConditionExpressions.of(after));
    }

    @Test
    public void aNestedGroupIsExpandedAndExtendedInsideItsParent() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 14);
        ConditionNode before = node(action), inner = node(action, 2);

        ConditionTreeEditor.Result result = edit(action, expandRow(0, "AND", before), keepRow(1, node(action, 1)),
                expandRow(1, "OR", inner), keepRow(3, node(action, 2, 1)), keepRow(3, node(action, 2, 2)), groupRow(3, "Team-B"));

        assertNormalForm(d, 14);
        ConditionNode after = node(action, 2);
        assertEquals("OR", after.getOperator());
        assertEquals(3, after.getChildren().size());
        assertEquals(path(2, 3), after.getChildren().get(2).getPath());
        assertEquals(Arrays.asList(path(2)), result.orWithNewAlternatives());
        assertEquals(before.getChildren().get(0).getFingerprint(), node(action, 1).getFingerprint());
    }

    @Test
    public void equalLeavesInDifferentBranchesStayDistinguishableAndRemovalByAFreshPathTouchesOnlyOne() {
        WorkflowDescriptor d = single(and(group("Same"), nested("OR", group("Same"), group("Other"))));
        ActionDescriptor action = action(d, 5);
        ConditionNode before = node(action);
        assertEquals("equal leaves share a hash and differ by path", node(action, 1).getFingerprint(), node(action, 2, 1).getFingerprint());

        edit(action, expandRow(0, "AND", before), keepRow(1, node(action, 1)), expandRow(1, "OR", node(action, 2)),
                keepRow(3, node(action, 2, 1)), keepRow(3, node(action, 2, 2)), groupRow(3, "Extra"));

        assertNormalForm(d, 5);
        ConditionNode after = node(action);
        assertEquals(after.getChildren().get(0).getFingerprint(), after.getChildren().get(1).getChildren().get(0).getFingerprint());
        assertEquals(path(1), after.getChildren().get(0).getPath());
        assertEquals(path(2, 1), after.getChildren().get(1).getChildren().get(0).getPath());
        assertEquals(Arrays.asList("GROUP", "COMPOUND"), kinds(after));
        assertEquals("(group \"Same\" AND (group \"Same\" OR group \"Other\" OR group \"Extra\"))", ConditionExpressions.of(after));

        ConditionDescriptors.Removal removal = ConditionDescriptors.remove(action,
                Arrays.asList(new ConditionDescriptors.Address(path(1), node(action, 1).getFingerprint())), LABEL);
        assertEquals(path(1), removal.removed().get(0).path());
        ConditionNode left = node(action);
        assertEquals(1, left.getChildren().size());
        assertEquals("the equal leaf of the other branch is untouched", "Same", left.getChildren().get(0).getChildren().get(0).getGroup());
        assertEquals(path(1, 1), left.getChildren().get(0).getChildren().get(0).getPath());
    }

    @Test
    public void anOtherConditionWithItsArgumentsSurvivesAWrapUnchanged() {
        WorkflowDescriptor d = removalWorkflow();
        ActionDescriptor action = action(d, 22);
        ConditionNode before = node(action);
        String script = DescriptorFacts.xml(ConditionDescriptors.leaves(action).get(0));
        assertTrue(script, script.contains("TOP-SECRET-SCRIPT"));
        Map<Integer, String> neighbours = actionsExcept(d, 22);

        edit(action, andRow(0), keepRow(1, before), assigneeRow(1));

        assertNormalForm(d, 22);
        assertEquals(neighbours, actionsExcept(d, 22));
        assertEquals(script, DescriptorFacts.xml(ConditionDescriptors.leaves(action).get(0)));
        assertEquals(before.getChildren().get(0).getFingerprint(), node(action, 1, 1).getFingerprint());
        assertEquals("OTHER", node(action, 1, 1).getKind());
        assertEquals("the ScriptRunner function id stays", before.getChildren().get(0).getFunctionId(), node(action, 1, 1).getFunctionId());
    }

    // ---- refusals of the references ---------------------------------------------------------------------------

    @Test
    public void aReferencedNodeThatIsRepeatedSkippedReorderedOrMovedIsRefusedWithTheRowOrPath() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 11);
        ConditionNode root = node(action), a = node(action, 1), b = node(action, 2), c = node(action, 3);

        String repeated = refusedTree(action, expandRow(0, "AND", root), keepRow(1, a), keepRow(1, a), keepRow(1, b), keepRow(1, c)).getMessage();
        assertTrue(repeated, repeated.contains("row 3") && repeated.contains("[1]"));
        String skipped = refusedTree(action, expandRow(0, "AND", root), keepRow(1, a), keepRow(1, c)).getMessage();
        assertTrue(skipped, skipped.contains("[2]") && skipped.contains("removeConditions"));
        String lost = refusedTree(action, expandRow(0, "AND", root), keepRow(1, a), keepRow(1, b)).getMessage();
        assertTrue(lost, lost.contains("[3]"));
        String reordered = refusedTree(action, expandRow(0, "AND", root), keepRow(1, b), keepRow(1, a), keepRow(1, c)).getMessage();
        assertTrue(reordered, reordered.contains("row 2") || reordered.contains("row 3"));
        refusedTree(action, andRow(0), keepRow(1, a), assigneeRow(1));
        refusedTree(action, andRow(0), keepRow(1, a), keepRow(1, b), keepRow(1, c));
        refusedTree(action, expandRow(0, "AND", root), keepRow(1, a), keepRow(1, b), keepRow(1, c), keepRow(1, root));

        ActionDescriptor nested = action(d, 14);
        ConditionNode tree = node(nested), permission = node(nested, 1), inner = node(nested, 2), x = node(nested, 2, 1), y = node(nested, 2, 2);
        refusedTree(nested, expandRow(0, "AND", tree), keepRow(1, permission), keepRow(1, inner), keepRow(1, x));
        refusedTree(nested, expandRow(0, "AND", tree), keepRow(1, permission), keepRow(1, x), expandRow(1, "OR", inner),
                keepRow(4, y));
        refusedTree(nested, expandRow(0, "AND", tree), keepRow(1, permission), expandRow(1, "OR", inner), keepRow(3, y), keepRow(3, x));
        refusedTree(nested, expandRow(0, "AND", tree), expandRow(1, "OR", inner), keepRow(2, x), keepRow(2, y), keepRow(1, permission));
        String dropped = refusedTree(action(d, 15), expandRow(0, "OR", node(action(d, 15))), keepRow(1, node(action(d, 15), 1)),
                assigneeRow(1)).getMessage();
        assertTrue("the lost OTHER condition is named by its path: " + dropped, dropped.contains("[2]"));
    }

    @Test
    public void equalHashesDoNotIdentifyTheIntentAndThePathDecides() {
        WorkflowDescriptor d = single(and(group("Same"), group("Same"), group("Last")));
        ActionDescriptor action = action(d, 5);
        ConditionNode root = node(action), first = node(action, 1), second = node(action, 2), last = node(action, 3);
        assertEquals(first.getFingerprint(), second.getFingerprint());

        refusedTree(action, expandRow(0, "AND", root), keepRow(1, second), keepRow(1, first), keepRow(1, last));
        refusedTree(action, expandRow(0, "AND", root), keepRow(1, first), keepRow(1, first), keepRow(1, last));
        refusedTree(action, expandRow(0, "AND", root), keepRow(1, first), keepRow(1, last));

        WorkflowDescriptor two = single(and(nested("AND", group("X")), nested("AND", group("Y"))));
        ActionDescriptor target = action(two, 5);
        ConditionNode other = node(target, 2);
        TreeSource wrongBranch = new TreeSource(path(1), other.getFingerprint());
        String message = refusedTree(target, new TreeNode(0, "KEEP", null, wrongBranch, null, null)).getMessage();
        assertTrue(message, message.contains("path [1]") && message.contains("get_workflow_conditions"));
        assertFalse("the actual hash is not suggested", message.contains(node(target, 1).getFingerprint()));
    }

    @Test
    public void anAddressThatIsNotTheOneThatWasReadIsRefusedWithoutNamingTheActualFingerprint() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 11);
        ConditionNode root = node(action), a = node(action, 1);
        List<TreeSource> bad = Arrays.asList(
                new TreeSource(path(4), a.getFingerprint()),
                new TreeSource(path(0), a.getFingerprint()),
                new TreeSource(path(-1), a.getFingerprint()),
                new TreeSource(path(1, 1), a.getFingerprint()),
                new TreeSource(path(1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1), a.getFingerprint()),
                new TreeSource(path(1), a.getFingerprint().toUpperCase()),
                new TreeSource(path(1), a.getFingerprint().substring(1)),
                new TreeSource(path(1), a.getFingerprint() + "0"),
                new TreeSource(path(1), null),
                new TreeSource(null, a.getFingerprint()),
                new TreeSource(path(1), "0".repeat(64)),
                new TreeSource(path(1), root.getFingerprint()),
                new TreeSource(path(1), node(action, 2).getFingerprint()));
        for (TreeSource address : bad) {
            String message = refusedTree(action, new TreeNode(0, "KEEP", null, address, null, null)).getMessage();
            assertFalse(message, message.contains(a.getFingerprint()) || message.contains(root.getFingerprint()));
            assertTrue(message, message.contains("get_workflow_conditions"));
        }
    }

    @Test
    public void aStaleFingerprintIsRefusedEvenWhenTheTreeWouldBeUnchanged() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 11);
        ConditionNode root = node(action);
        TreeSource stale = new TreeSource(path(), "0".repeat(64));

        refusedTree(action, new TreeNode(0, "GROUP", "AND", stale, null, null), keepRow(1, node(action, 1)), keepRow(1, node(action, 2)),
                keepRow(1, node(action, 3)));
        refusedTree(action, new TreeNode(0, "KEEP", null, stale, null, null));
        refusedTree(action, expandRow(0, "AND", root), keepRow(1, node(action, 1)), keepRow(1, node(action, 2)),
                new TreeNode(1, "KEEP", null, new TreeSource(path(3), "f".repeat(64)), null, null));
    }

    // ---- refusals of the shape -------------------------------------------------------------------------------

    @Test
    public void aMalformedTreeIsRefusedNamingTheRowAndNothingChanges() {
        ActionDescriptor action = action(single(""), 5);
        ActionDescriptor withTree = action(workflow(), 12);
        ConditionNode keptLeaf = node(withTree, 1);
        Object[][] cases = {
                {rows(), "at least one"},
                {rows(assigneeRow(0)), "row 1"},
                {rows(andRow(0), assigneeRow(1), assigneeRow(0)), "row 3"},
                {rows(andRow(0), andRow(2)), "row 2"},
                {rows(andRow(0), assigneeRow(3)), "row 2"},
                {rows(andRow(0), assigneeRow(9)), "row 2"},
                {rows(andRow(0), assigneeRow(-1)), "row 2"},
                {rows(andRow(0), orRow(1), assigneeRow(2), assigneeRow(1), roleRow(2, false, "10001")), "row 5"},
                {rows(andRow(0), assigneeRow(1), roleRow(2, false, "10001")), "row 3"},
                {rows(andRow(0), orRow(1), assigneeRow(1)), "row 2"},
                {rows(andRow(0), orRow(1), assigneeRow(2)), "row 2"},
                {rows(new TreeNode(0, "GROUP", "XOR", null, null, null), assigneeRow(1)), "row 1"},
                {rows(new TreeNode(0, "GROUP", "and", null, null, null), assigneeRow(1)), "row 1"},
                {rows(new TreeNode(0, "GROUP", null, null, null, null), assigneeRow(1)), "row 1"},
                {rows(new TreeNode(0, "BLOCK", "AND", null, null, null), assigneeRow(1)), "row 1"},
                {rows(new TreeNode(0, null, "AND", null, null, null), assigneeRow(1)), "row 1"},
                {rows(new TreeNode(null, "GROUP", "AND", null, null, null), assigneeRow(1)), "row 1"},
                {rows(new TreeNode(0, "GROUP", "AND", null, "group", null), assigneeRow(1)), "row 1"},
                {rows(new TreeNode(0, "GROUP", "AND", null, null, new ConfigureWorkflowRequest.Parameters(null, null, null, null, null, null, null)), assigneeRow(1)), "row 1"},
                {rows(andRow(0), new TreeNode(1, "LEAF", "AND", null, "only_assignee", new ConfigureWorkflowRequest.Parameters(null, null, null, null, null, null, null))), "row 2"},
                {rows(andRow(0), new TreeNode(1, "LEAF", null, new TreeSource(path(1), "a".repeat(64)), "only_assignee", new ConfigureWorkflowRequest.Parameters(null, null, null, null, null, null, null))), "row 2"},
                {rows(andRow(0), new TreeNode(1, "LEAF", null, null, null, new ConfigureWorkflowRequest.Parameters(null, null, null, null, null, null, null))), "row 2"},
                {rows(andRow(0), new TreeNode(1, "LEAF", null, null, "only_assignee", null)), "row 2"},
                {rows(andRow(0), new TreeNode(1, "KEEP", null, null, null, null)), "row 2"},
                {rows(andRow(0), new TreeNode(1, "KEEP", "AND", source(keptLeaf), null, null)), "row 2"},
                {rows(andRow(0), new TreeNode(1, "KEEP", null, source(keptLeaf), "group", null)), "row 2"},
                {rows(andRow(0), new TreeNode(1, "KEEP", null, source(keptLeaf), null, new ConfigureWorkflowRequest.Parameters(null, null, null, null, null, null, null))), "row 2"},
        };
        for (Object[] c : cases) {
            @SuppressWarnings("unchecked") List<TreeNode> rows = (List<TreeNode>) c[0];
            ActionDescriptor target = rows.stream().anyMatch(r -> r != null && r.source() != null && r.source().path() != null && !r.source().path().isEmpty())
                    ? withTree : action;
            String message = refusedTree(EditErrorCode.VALIDATION_ERROR, target, rows).getMessage();
            assertTrue(c[1] + " in " + message, message.contains((String) c[1]));
        }
        String keepChild = refusedTree(withTree, keepRow(0, node(withTree)), assigneeRow(1)).getMessage();
        assertTrue(keepChild, keepChild.contains("row 2"));
        String sourceOfLeaf = refusedTree(withTree, expandRow(0, "AND", node(withTree)), new TreeNode(1, "GROUP", "AND", source(keptLeaf), null, null),
                assigneeRow(2)).getMessage();
        assertTrue(sourceOfLeaf, sourceOfLeaf.contains("row 2"));
    }

    @Test
    public void anOrGroupWithOneChildIsRefusedAndAnAndGroupWithOneChildIsAccepted() {
        WorkflowDescriptor d = single("");
        ActionDescriptor action = action(d, 5);

        String message = refusedTree(action, orRow(0), assigneeRow(1)).getMessage();
        assertTrue(message, message.contains("row 1") && message.contains("OR"));
        refusedTree(action, andRow(0), orRow(1), assigneeRow(2));

        edit(action, andRow(0), assigneeRow(1));

        assertNormalForm(d, 5);
        assertEquals("(only_assignee)", ConditionExpressions.of(node(action)));
    }

    @Test
    public void theLimitsOfTwentyEdgesOneHundredNodesAndTenNewLeavesAreExactAtBothSides() {
        for (int edges : new int[] {20, 21}) {
            WorkflowDescriptor chained = single("");
            ActionDescriptor action = action(chained, 5);
            List<TreeNode> chain = new ArrayList<TreeNode>();
            for (int i = 0; i < edges; i++) chain.add(andRow(i));
            chain.add(assigneeRow(edges));
            if (edges == 20) {
                edit(action, chain.toArray(new TreeNode[0]));
                assertNormalForm(chained, 5);
                assertEquals(20, depth(node(action)));
            } else {
                String message = refusedTree(EditErrorCode.VALIDATION_ERROR, action, chain).getMessage();
                assertTrue(message, message.contains("20"));
            }
        }

        String deep = group("deep");
        for (int i = 0; i < 18; i++) deep = nested("AND", deep);
        WorkflowDescriptor tall = single(and(deep));
        ActionDescriptor tallAction = action(tall, 5);
        assertEquals("the deepest leaf is 19 edges below the root", 19, depth(node(tallAction)));
        edit(tallAction, andRow(0), keepRow(1, node(tallAction)));
        assertEquals(20, depth(node(tallAction)));
        ActionDescriptor tooTall = action(single(and(deep)), 5);
        String sum = refusedTree(EditErrorCode.VALIDATION_ERROR, tooTall, rows(andRow(0), andRow(1), keepRow(2, node(tooTall)))).getMessage();
        assertTrue(sum, sum.contains("20"));

        for (int extra : new int[] {1, 2}) {
            ActionDescriptor action = action(single(and(leaves(97))), 5);
            assertEquals(98, count(node(action)));
            List<TreeNode> wrap = new ArrayList<TreeNode>(rows(andRow(0), keepRow(1, node(action))));
            for (int i = 0; i < extra; i++) wrap.add(groupRow(1, "extra" + i));
            if (extra == 1) {
                edit(action, wrap.toArray(new TreeNode[0]));
                assertEquals(100, count(node(action)));
            } else {
                String message = refusedTree(EditErrorCode.VALIDATION_ERROR, action, wrap).getMessage();
                assertTrue(message, message.contains("100"));
            }
        }
        ActionDescriptor big = action(single(and(leaves(100))), 5);
        assertEquals(101, count(node(big)));
        String before = refusedTree(EditErrorCode.VALIDATION_ERROR, big, rows(keepRow(0, node(big)))).getMessage();
        assertTrue("an old tree over the limit cannot be changed by a tree block: " + before, before.contains("100"));

        ActionDescriptor full = action(single(and(leaves(99))), 5);
        List<TreeNode> hundred = new ArrayList<TreeNode>();
        hundred.add(expandRow(0, "AND", node(full)));
        for (int i = 1; i <= 99; i++) hundred.add(keepRow(1, node(full, i)));
        assertEquals(100, hundred.size());
        assertFalse("the 100 rows keep every node: nothing changes", edit(full, hundred.toArray(new TreeNode[0])).changed());
        ActionDescriptor over = action(single(and(leaves(99))), 5);
        List<TreeNode> hundredOne = new ArrayList<TreeNode>(hundred);
        hundredOne.add(groupRow(1, "one-more"));
        String rowsMessage = refusedTree(EditErrorCode.VALIDATION_ERROR, over, hundredOne).getMessage();
        assertTrue(rowsMessage, rowsMessage.contains("100"));

        for (int leaves : new int[] {10, 11}) {
            ActionDescriptor action = action(single(""), 5);
            List<TreeNode> list = new ArrayList<TreeNode>(rows(andRow(0)));
            for (int i = 0; i < leaves; i++) list.add(groupRow(1, "G" + i));
            if (leaves == 10) {
                edit(action, list.toArray(new TreeNode[0]));
                assertEquals(11, count(node(action)));
            } else {
                String message = refusedTree(EditErrorCode.VALIDATION_ERROR, action, list).getMessage();
                assertTrue(message, message.contains("10"));
            }
        }
    }

    @Test
    public void aTreeWithoutReferencesIsAcceptedOnlyOnAnEmptyTransitionOrAsAnExactNoOp() {
        WorkflowDescriptor d = single(and(group("Team-A"), role(ID_1, "10002", ""), nested("OR", group("Team-B"), group("Team-C"))));
        ActionDescriptor action = action(d, 5);
        String xml = DescriptorFacts.xml(action);
        ConditionNode before = node(action);
        List<TreeNode> same = rows(andRow(0), groupRow(1, "team-a"), roleRow(1, false, "10002"), orRow(1), groupRow(4, "Team-B"), groupRow(4, "Team-C"));

        ConditionTreeEditor.Result noop = ConditionTreeEditor.apply(action, 5, same, LABEL, ConditionDescriptorsTest::candidateOf, FUNCTION_IDS);

        assertFalse(noop.changed());
        assertTrue(noop.diff().isEmpty());
        assertEquals("the old descriptors and their ids are kept", xml, DescriptorFacts.xml(action));
        assertEquals(before.getFingerprint(), node(action).getFingerprint());

        String different = refusedTree(action, andRow(0), groupRow(1, "Team-A"), roleRow(1, true, "10002"), orRow(1), groupRow(4, "Team-B"),
                groupRow(4, "Team-C")).getMessage();
        assertTrue(different, different.contains("source"));
        refusedTree(action, andRow(0), groupRow(1, "Team-A"), roleRow(1, false, "10002"), orRow(1), groupRow(4, "Team-C"), groupRow(4, "Team-B"));
        refusedTree(action, andRow(0), groupRow(1, "Team-A"), roleRow(1, false, "10002"));
        refusedTree(action, orRow(0), groupRow(1, "Team-A"), roleRow(1, false, "10002"), orRow(1), groupRow(4, "Team-B"), groupRow(4, "Team-C"));
        refusedTree(action, andRow(0), assigneeRow(1));

        ActionDescriptor withOther = action(workflow(), 12);
        String other = refusedTree(withOther, andRow(0), assigneeRow(1)).getMessage();
        assertTrue(other, other.contains("source"));
        refusedTree(withOther, andRow(0), groupRow(1, "Whatever"));
    }

    @Test
    public void aRepeatedPlanWithFreshAddressesChangesNothingAndEqualNewSiblingsAreRefused() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 15);
        ConditionNode first = node(action);
        edit(action, expandRow(0, "OR", first), keepRow(1, node(action, 1)), keepRow(1, node(action, 2)), groupRow(1, "Team-X"),
                andRow(1), groupRow(5, "Team-Y"), roleRow(5, false, "10001"));
        assertNormalForm(d, 15);
        String saved = DescriptorFacts.xml(action);
        ConditionNode now = node(action);
        assertEquals(4, now.getChildren().size());

        ConditionTreeEditor.Result again = edit(action, expandRow(0, "OR", now), keepRow(1, node(action, 1)), keepRow(1, node(action, 2)),
                keepRow(1, node(action, 3)), keepRow(1, node(action, 4)));

        assertFalse(again.changed());
        assertTrue(again.diff().isEmpty());
        assertEquals("the function ids stay", saved, DescriptorFacts.xml(action));

        String twice = refusedTree(action, expandRow(0, "OR", now), keepRow(1, node(action, 1)), keepRow(1, node(action, 2)),
                keepRow(1, node(action, 3)), keepRow(1, node(action, 4)), groupRow(1, "Team-N"), groupRow(1, "Team-N")).getMessage();
        assertTrue(twice, twice.contains("row 7"));
        String groups = refusedTree(action, expandRow(0, "OR", now), keepRow(1, node(action, 1)), keepRow(1, node(action, 2)),
                keepRow(1, node(action, 3)), keepRow(1, node(action, 4)), andRow(1), groupRow(6, "Team-M"), andRow(1), groupRow(8, "Team-M")).getMessage();
        assertTrue(groups, groups.contains("row 8"));
    }

    @Test
    public void storedNodesAreNotRestoredByValueOnceTheTreeHasAnAddress() {
        ActionDescriptor action = action(single(and(group("Team-A"), group("Team-B"))), 5);
        String xml = DescriptorFacts.xml(action);

        String message = refusedTree(action, expandRow(0, "AND", node(action)), keepRow(1, node(action, 1)), groupRow(1, "Team-B"),
                groupRow(1, "Team-C")).getMessage();

        assertTrue("the second stored node was given by value, without its address: " + message, message.contains("path [2]") && message.contains("KEEP"));
        String wrapped = refusedTree(action, andRow(0), expandRow(1, "AND", node(action)), keepRow(2, node(action, 1)), groupRow(2, "Team-B"),
                groupRow(1, "Team-C")).getMessage();
        assertTrue(wrapped, wrapped.contains("path [2]"));
        assertEquals(xml, DescriptorFacts.xml(action));
        assertFalse("a tree without a single address that equals the stored one stays an exact no-op",
                edit(action, andRow(0), groupRow(1, "Team-A"), groupRow(1, "Team-B")).changed());
        assertEquals(xml, DescriptorFacts.xml(action));
    }

    @Test
    public void aNewConditionEqualToAKeptSiblingIsNotAddedTwiceAndTheGroupFormIsCheckedWithoutTheRepeat() {
        ActionDescriptor one = action(single(and(group("Team-A"))), 5);
        String xml = DescriptorFacts.xml(one);

        ConditionTreeEditor.Result repeated = edit(one, expandRow(0, "AND", node(one)), keepRow(1, node(one, 1)), groupRow(1, "team-a"));

        assertFalse("the stored leaf stays alone", repeated.changed());
        assertEquals("the stored descriptor and its ids are kept", xml, DescriptorFacts.xml(one));
        ActionDescriptor before = action(single(and(group("Team-A"))), 5);
        edit(before, expandRow(0, "AND", node(before)), groupRow(1, "Team-A"), keepRow(1, node(before, 1)), groupRow(1, "Team-B"));
        assertEquals("(group \"Team-A\" AND group \"Team-B\")", ConditionExpressions.of(node(before)));

        ActionDescriptor or = action(single(and(group("Team-A"))), 5);
        String orOfOne = refusedTree(or, expandRow(0, "OR", node(or)), keepRow(1, node(or, 1)), groupRow(1, "Team-A")).getMessage();
        assertTrue("an OR of one condition and its repeat is still an OR of one: " + orOfOne, orOfOne.contains("row 1") && orOfOne.contains("OR"));

        ActionDescriptor wholeGroup = action(single(and(group("Team-A"), nested("OR", group("Team-B"), group("Team-C")))), 5);
        String groups = DescriptorFacts.xml(wholeGroup);
        ConditionTreeEditor.Result again = edit(wholeGroup, expandRow(0, "AND", node(wholeGroup)), keepRow(1, node(wholeGroup, 1)),
                keepRow(1, node(wholeGroup, 2)), orRow(1), groupRow(4, "Team-B"), groupRow(4, "Team-C"));
        assertFalse("a whole equal group is not added next to the stored one", again.changed());
        assertEquals(groups, DescriptorFacts.xml(wholeGroup));
        ConditionTreeEditor.Result extra = edit(wholeGroup, expandRow(0, "AND", node(wholeGroup)), keepRow(1, node(wholeGroup, 1)),
                keepRow(1, node(wholeGroup, 2)), orRow(1), groupRow(4, "Team-B"), groupRow(4, "Team-C"), groupRow(1, "Team-D"));
        assertTrue(extra.changed());
        assertEquals("(group \"Team-A\" AND (group \"Team-B\" OR group \"Team-C\") AND group \"Team-D\")", ConditionExpressions.of(node(wholeGroup)));
    }

    @Test
    public void aTypedCopyOfAnExpandedStoredGroupIsNotAddedNextToItAsItWillStand() {
        ActionDescriptor action = action(single(and(nested("OR", group("Team-A"), group("Team-B")))), 5);
        String xml = DescriptorFacts.xml(action);

        ConditionTreeEditor.Result again = edit(action, expandRow(0, "AND", node(action)), expandRow(1, "OR", node(action, 1)), keepRow(2, node(action, 1, 1)),
                keepRow(2, node(action, 1, 2)), orRow(1), groupRow(5, "Team-A"), groupRow(5, "Team-B"));

        assertFalse("the expanded group is unchanged and its typed copy is a repeat", again.changed());
        assertTrue(again.diff().isEmpty());
        assertEquals("the stored descriptors and ids stay", xml, DescriptorFacts.xml(action));

        ConditionTreeEditor.Result grown = edit(action, expandRow(0, "AND", node(action)), expandRow(1, "OR", node(action, 1)), keepRow(2, node(action, 1, 1)),
                keepRow(2, node(action, 1, 2)), groupRow(2, "Team-C"), orRow(1), groupRow(6, "Team-A"), groupRow(6, "Team-B"), groupRow(6, "Team-C"));
        assertTrue(grown.changed());
        assertEquals("the copy of what the group now is is a repeat too, and the group was changed once",
                "((group \"Team-A\" OR group \"Team-B\" OR group \"Team-C\"))", ConditionExpressions.of(node(action)));

        ConditionTreeEditor.Result different = edit(action, expandRow(0, "AND", node(action)), expandRow(1, "OR", node(action, 1)), keepRow(2, node(action, 1, 1)),
                keepRow(2, node(action, 1, 2)), keepRow(2, node(action, 1, 3)), orRow(1), groupRow(6, "Team-A"), groupRow(6, "Team-D"));
        assertTrue("a group that is not what the stored one is stays", different.changed());
        assertEquals("((group \"Team-A\" OR group \"Team-B\" OR group \"Team-C\") AND (group \"Team-A\" OR group \"Team-D\"))", ConditionExpressions.of(node(action)));
    }

    @Test
    public void aTypedCopyOfAnExpandedGroupWithANewWrapperAroundKeptNodesIsNotAddedNextToIt() {
        WorkflowDescriptor d = single(and(nested("OR", group("Team-A"), group("Team-B"))));
        ActionDescriptor action = action(d, 5);
        ConditionNode root = node(action);
        ConditionNode or = node(action, 1), a = node(action, 1, 1), b = node(action, 1, 2);
        List<String> storedLeaves = new ArrayList<String>();
        for (ConditionDescriptor leaf : ConditionDescriptors.leaves(action)) storedLeaves.add(DescriptorFacts.xml(leaf));
        assertEquals(2, storedLeaves.size());

        ConditionTreeEditor.Result result = edit(action, expandRow(0, "AND", root), expandRow(1, "OR", or), andRow(2), keepRow(3, a), groupRow(3, "Team-C"),
                keepRow(2, b), orRow(1), andRow(7), groupRow(8, "Team-A"), groupRow(8, "Team-C"), groupRow(7, "Team-B"));

        assertTrue(result.changed());
        assertEquals("exactly one OR group is left and C is added once",
                "(((group \"Team-A\" AND group \"Team-C\") OR group \"Team-B\"))", ConditionExpressions.of(node(action)));
        List<String> now = new ArrayList<String>();
        for (ConditionDescriptor leaf : ConditionDescriptors.leaves(action)) now.add(DescriptorFacts.xml(leaf));
        assertEquals(3, now.size());
        assertEquals("the original A descriptor", storedLeaves.get(0), now.get(0));
        assertEquals("the original B descriptor", storedLeaves.get(1), now.get(2));
        assertNormalForm(d, 5);
    }

    @Test
    public void anUnknownOperatorOfTheSourceTreeIsUnsupportedNotAValidationError() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor action = action(d, 15);
        root(action).setType("XOR");
        ConditionNode weird = node(action);
        assertEquals("XOR", weird.getOperator());

        refusedTree(EditErrorCode.UNSUPPORTED_DESCRIPTOR, action, rows(andRow(0), keepRow(1, weird), assigneeRow(1)));
        refusedTree(EditErrorCode.UNSUPPORTED_DESCRIPTOR, action, rows(keepRow(0, weird)));
    }

    @Test
    public void equalNewScriptRunnerLeavesInOtherBranchesGetDistinctFunctionIdsAndACollisionIsRefused() {
        WorkflowDescriptor d = single("");
        ActionDescriptor action = action(d, 5);

        edit(action, andRow(0), orRow(1), roleRow(2, false, "10001"), assigneeRow(2), orRow(1), roleRow(5, false, "10001"), groupRow(5, "G"));

        assertNormalForm(d, 5);
        ConditionNode first = node(action, 1, 1), second = node(action, 2, 1);
        assertEquals("PROJECT_ROLE", first.getKind());
        assertNotNull(first.getFunctionId());
        assertNotEquals("the same leaf in another branch is another condition", first.getFunctionId(), second.getFunctionId());
        assertNotEquals(first.getFingerprint(), second.getFingerprint());
        ActionDescriptor again = action(single(""), 5);
        edit(again, andRow(0), orRow(1), roleRow(2, false, "10001"), assigneeRow(2), orRow(1), roleRow(5, false, "10001"), groupRow(5, "G"));
        assertEquals("the id is bound to the final place, so it is the same on every plan", first.getFunctionId(), node(again, 1, 1).getFunctionId());
        assertEquals(second.getFunctionId(), node(again, 2, 1).getFunctionId());
    }

    @Test
    public void aFunctionIdThatTwoNewLeavesOrANewAndAKeptLeafWouldShareIsRefused() {
        java.util.function.BiFunction<ConditionDescriptors.Candidate, List<Integer>, String> constant = (candidate, p) -> ID_3;
        ActionDescriptor action = action(single(""), 5);
        try {
            ConditionTreeEditor.apply(action, 5, rows(andRow(0), roleRow(1, false, "10001"), roleRow(1, false, "10002")), LABEL,
                    ConditionDescriptorsTest::candidateOf, constant);
            fail("two leaves must not share a function id");
        } catch (EditFailure e) {
            assertEquals(EditErrorCode.VALIDATION_ERROR, e.getCode());
            assertTrue(e.getMessage(), e.getMessage().contains(LABEL) && e.getMessage().contains("function id"));
        }
        assertNull("nothing was written", action.getRestriction());

        ActionDescriptor kept = action(single(and(role(ID_3, "10002", ""))), 5);
        String before = DescriptorFacts.xml(kept);
        try {
            ConditionTreeEditor.apply(kept, 5, rows(andRow(0), keepRow(1, node(kept)), roleRow(1, false, "10001")), LABEL,
                    ConditionDescriptorsTest::candidateOf, constant);
            fail("a new leaf must not take the function id of a kept one");
        } catch (EditFailure e) {
            assertEquals(EditErrorCode.VALIDATION_ERROR, e.getCode());
        }
        assertEquals(before, DescriptorFacts.xml(kept));
    }

    @Test
    public void oppositePreviousStatusConditionsInOneAndGroupAreRefusedAndAllowedUnderOr() {
        ActionDescriptor action = action(single(""), 5);
        String conflict = refusedTree(action, andRow(0), previousRow(1, false), previousRow(1, true)).getMessage();
        assertTrue(conflict, conflict.contains("previous_status") && conflict.contains("never run"));
        refusedTree(action, andRow(0), assigneeRow(1), andRow(1), previousRow(3, true), previousRow(3, false));

        edit(action, orRow(0), previousRow(1, false), previousRow(1, true));
        assertEquals("OR", node(action).getOperator());

        ActionDescriptor old = action(single(and(previousStatus("1", "ANY_PREVIOUS", "false"))), 5);
        refusedTree(old, expandRow(0, "AND", node(old)), keepRow(1, node(old, 1)), previousRow(1, true));
        ActionDescriptor viaOr = action(single(and(previousStatus("1", "ANY_PREVIOUS", "false"))), 5);
        edit(viaOr, orRow(0), keepRow(1, node(viaOr)), previousRow(1, true));
        assertEquals(Arrays.asList("COMPOUND", "PREVIOUS_STATUS"), kinds(node(viaOr)));
    }

    @Test
    public void theFlatAdditionToAnOrRootStaysRefusedAndPointsToTheConditionTree() {
        ConditionDescriptors.Check check = ConditionDescriptors.check(action(workflow(), 15), ConditionDescriptors.Candidate.group("Team-B"));

        assertEquals(ConditionDescriptors.Outcome.UNSUPPORTED, check.outcome());
        assertTrue(check.reason(), check.reason().contains("conditionTree"));
        assertFalse(check.reason(), check.reason().contains("workflow editor"));
    }

    private static String leaves(int count) {
        String[] groups = new String[count];
        for (int i = 0; i < count; i++) groups[i] = group("g" + i);
        return String.join("", groups);
    }

    private static int depth(ConditionNode node) {
        int deepest = 0;
        if (node.getChildren() != null) for (ConditionNode child : node.getChildren()) deepest = Math.max(deepest, 1 + depth(child));
        return deepest;
    }

    private static int count(ConditionNode node) {
        int total = 1;
        if (node.getChildren() != null) for (ConditionNode child : node.getChildren()) total += count(child);
        return total;
    }

    private static void assertNotEquals(Object unexpected, Object actual) {
        assertNotEquals("expected a different value than " + unexpected, unexpected, actual);
    }

    private static void assertNotEquals(String message, Object unexpected, Object actual) {
        assertFalse(message, java.util.Objects.equals(unexpected, actual));
    }

}
