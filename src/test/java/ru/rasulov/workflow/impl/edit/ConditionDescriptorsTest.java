package ru.rasulov.workflow.impl.edit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.ConditionsDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Test;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;
import ru.rasulov.workflow.api.dto.edit.EditErrorCode;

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
}
