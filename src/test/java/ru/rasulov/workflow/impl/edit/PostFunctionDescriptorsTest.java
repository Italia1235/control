package ru.rasulov.workflow.impl.edit;

import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.FunctionDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Test;
import ru.rasulov.workflow.impl.edit.PostFunctionDescriptors.Candidate;
import ru.rasulov.workflow.impl.edit.PostFunctionDescriptors.Check;
import ru.rasulov.workflow.impl.edit.PostFunctionDescriptors.Entry;
import ru.rasulov.workflow.impl.edit.PostFunctionDescriptors.Kind;
import ru.rasulov.workflow.impl.edit.PostFunctionDescriptors.Outcome;
import ru.rasulov.workflow.impl.edit.PostFunctionDescriptors.Placement;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static ru.rasulov.workflow.impl.edit.PostFunctionFixtures.*;

/** AC-1 (descriptor side), AC-2..AC-6: recognition, idempotence, conflicts and placement of the three functions. */
public class PostFunctionDescriptorsTest {

    private static List<Kind> kinds(List<Entry> entries) {
        List<Kind> kinds = new ArrayList<Kind>();
        for (Entry e : entries) kinds.add(e.kind());
        return kinds;
    }

    @Test
    public void everyFunctionOfTheUnconditionalResultIsReadInOrderWithItsKind() {
        WorkflowDescriptor d = workflow();
        List<Entry> mixed = PostFunctionDescriptors.read(action(d, 12));

        assertEquals(Arrays.asList(Kind.STANDARD, Kind.ASSIGN_TO_REPORTER, Kind.UPDATE_ISSUE_FIELD, Kind.OTHER,
                Kind.STANDARD, Kind.STANDARD, Kind.STANDARD), kinds(mixed));
        for (int i = 0; i < mixed.size(); i++) assertEquals(i + 1, mixed.get(i).position());
        assertEquals(STATUS_CLASS, mixed.get(0).className());
        assertEquals(PostFunctionDescriptors.REPORTER_CLASS, mixed.get(1).className());
        assertNull(mixed.get(1).fieldId());
        assertNull(mixed.get(1).value());
        assertEquals("priority", mixed.get(2).fieldId());
        assertEquals("3", mixed.get(2).value());
        assertEquals(SCRIPTRUNNER_CLASS, mixed.get(3).className());
        assertNull(mixed.get(3).fieldId());
        assertNull(mixed.get(3).value());
    }

    @Test
    public void theResolutionWriterIsAnUpdateIssueFieldAndTheCreateFunctionIsStandard() {
        WorkflowDescriptor d = workflow();
        List<Entry> resolve = PostFunctionDescriptors.read(action(d, 11));
        assertEquals(Kind.UPDATE_ISSUE_FIELD, resolve.get(1).kind());
        assertEquals("resolution", resolve.get(1).fieldId());
        assertEquals("1", resolve.get(1).value());

        List<Entry> create = PostFunctionDescriptors.read(action(d, 1));
        assertEquals(Arrays.asList(Kind.STANDARD, Kind.STANDARD), kinds(create));
        assertEquals(CREATE_CLASS, create.get(0).className());
        assertEquals(Arrays.asList(Kind.STANDARD, Kind.STANDARD, Kind.STANDARD, Kind.STANDARD, Kind.STANDARD),
                kinds(PostFunctionDescriptors.read(action(d, 10))));
    }

    @Test
    public void aFunctionInAnotherFormIsOtherAndItsArgumentsAreNeverExposed() {
        List<Entry> odd = PostFunctionDescriptors.read(action(workflow(), 16));
        assertEquals(Arrays.asList(Kind.STANDARD, Kind.OTHER, Kind.OTHER, Kind.STANDARD, Kind.STANDARD, Kind.STANDARD),
                kinds(odd));
        assertEquals(PostFunctionDescriptors.REPORTER_CLASS, odd.get(1).className());
        assertEquals(PostFunctionDescriptors.UPDATE_CLASS, odd.get(2).className());
        assertNull(odd.get(2).fieldId());
        assertNull(odd.get(2).value());
        assertEquals("the bare current-user form (no module key) is still the supported function",
                Kind.ASSIGN_TO_CURRENT_USER, PostFunctionDescriptors.read(action(workflow(), 15)).get(1).kind());
    }

    @Test
    public void aNewAssignFunctionGoesRightBeforeTheHistoryFunctionInTheStandsForm() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor start = action(d, 10);
        List<String> before = xml(start);

        Placement placed = PostFunctionDescriptors.apply(start, Candidate.reporter());

        assertEquals(3, placed.position());
        assertEquals("GenerateChangeHistoryFunction", placed.before());
        assertEquals(Arrays.asList(STATUS_CLASS, COMMENT_CLASS, PostFunctionDescriptors.REPORTER_CLASS, HISTORY_CLASS,
                REINDEX_CLASS, EVENT_CLASS), classes(start));
        FunctionDescriptor created = DescriptorFacts.postFunctions(start.getUnconditionalResult()).get(2);
        assertEquals("class", created.getType());
        assertEquals(2, created.getArgs().size());
        assertEquals(PostFunctionDescriptors.REPORTER_MODULE, created.getArgs().get("full.module.key"));
        assertEquals(PostFunctionDescriptors.REPORTER_CLASS, created.getArgs().get("class.name"));
        List<String> after = xml(start);
        after.remove(2);
        assertEquals("the other functions stay byte for byte", before, after);

        ActionDescriptor resolve = action(d, 11);
        PostFunctionDescriptors.apply(resolve, Candidate.currentUser());
        FunctionDescriptor current = DescriptorFacts.postFunctions(resolve.getUnconditionalResult()).get(2);
        assertEquals(PostFunctionDescriptors.CURRENT_USER_MODULE, current.getArgs().get("full.module.key"));
        assertEquals(PostFunctionDescriptors.CURRENT_USER_CLASS, current.getArgs().get("class.name"));
    }

    @Test
    public void anUpdateFunctionCarriesFieldNameFieldValueAndClassAndSeveralKeepTheRequestOrder() {
        WorkflowDescriptor d = workflow();
        ActionDescriptor start = action(d, 10);

        PostFunctionDescriptors.apply(start, Candidate.currentUser());
        PostFunctionDescriptors.apply(start, Candidate.update("summary", "Fixed & <done>"));
        Placement last = PostFunctionDescriptors.apply(start, Candidate.update("priority", "3"));

        assertEquals(5, last.position());
        assertEquals(Arrays.asList(STATUS_CLASS, COMMENT_CLASS, PostFunctionDescriptors.CURRENT_USER_CLASS,
                PostFunctionDescriptors.UPDATE_CLASS, PostFunctionDescriptors.UPDATE_CLASS, HISTORY_CLASS,
                REINDEX_CLASS, EVENT_CLASS), classes(start));
        FunctionDescriptor summary = DescriptorFacts.postFunctions(start.getUnconditionalResult()).get(3);
        assertEquals(3, summary.getArgs().size());
        assertEquals("summary", summary.getArgs().get("field.name"));
        assertEquals("Fixed & <done>", summary.getArgs().get("field.value"));
        assertEquals(PostFunctionDescriptors.UPDATE_CLASS, summary.getArgs().get("class.name"));
    }

    @Test
    public void withoutAHistoryFunctionTheNewOneIsAppended() {
        ActionDescriptor bare = action(workflow(), 13);
        Placement placed = PostFunctionDescriptors.apply(bare, Candidate.reporter());
        assertEquals(2, placed.position());
        assertNull(placed.before());
        assertEquals(Arrays.asList(STATUS_CLASS, PostFunctionDescriptors.REPORTER_CLASS), classes(bare));
    }

    @Test
    public void theSameFunctionIsUnchangedAndAnotherKeyOfTheSameClassIsAdded() {
        WorkflowDescriptor d = workflow();
        assertEquals(Outcome.UNCHANGED, PostFunctionDescriptors.check(action(d, 12), Candidate.reporter()).outcome());
        assertEquals(Outcome.UNCHANGED, PostFunctionDescriptors.check(action(d, 15), Candidate.currentUser()).outcome());
        assertEquals(Outcome.UNCHANGED, PostFunctionDescriptors.check(action(d, 12), Candidate.update("priority", "3")).outcome());
        assertEquals(Outcome.ADD, PostFunctionDescriptors.check(action(d, 12), Candidate.update("summary", "S")).outcome());
        assertEquals("a resolution writer is another key of the same class",
                Outcome.ADD, PostFunctionDescriptors.check(action(d, 11), Candidate.update("priority", "3")).outcome());
        assertEquals(Outcome.ADD, PostFunctionDescriptors.check(action(d, 10), Candidate.reporter()).outcome());
    }

    @Test
    public void conflictsAreReportedAndNothingIsChangedByCheck() {
        WorkflowDescriptor d = workflow();
        Check otherValue = PostFunctionDescriptors.check(action(d, 12), Candidate.update("priority", "2"));
        assertEquals(Outcome.CONFLICT, otherValue.outcome());
        assertTrue(otherValue.reason(), otherValue.reason().contains("priority"));
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(action(d, 15), Candidate.reporter()).outcome());
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(action(d, 12), Candidate.currentUser()).outcome());
        assertEquals(Arrays.asList(STATUS_CLASS, PostFunctionDescriptors.REPORTER_CLASS, PostFunctionDescriptors.UPDATE_CLASS,
                SCRIPTRUNNER_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(action(d, 12)));
    }

    @Test
    public void aFunctionOfTheSameKeyInAnotherFormIsUnsupported() {
        WorkflowDescriptor d = workflow();
        Check reporter = PostFunctionDescriptors.check(action(d, 16), Candidate.reporter());
        assertEquals(Outcome.UNSUPPORTED, reporter.outcome());
        assertTrue(reporter.reason(), !reporter.reason().contains("TOP-SECRET"));
        Check priority = PostFunctionDescriptors.check(action(d, 16), Candidate.update("priority", "3"));
        assertEquals(Outcome.UNSUPPORTED, priority.outcome());
        assertTrue(priority.reason(), !priority.reason().contains("TOP-SECRET"));
        assertEquals("another field of the same class is not the same key",
                Outcome.ADD, PostFunctionDescriptors.check(action(d, 16), Candidate.update("summary", "S")).outcome());
    }

    @Test
    public void aMatchWithOneFunctionDoesNotHideAConflictWithAnotherOfTheSameKey() {
        ActionDescriptor twoValues = action(single(updateKeyed("priority", "3") + update("priority", "2")), 10);
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(twoValues, Candidate.update("priority", "3")).outcome());
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(twoValues, Candidate.update("priority", "2")).outcome());
        ActionDescriptor reversed = action(single(update("priority", "2") + updateKeyed("priority", "3")), 10);
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(reversed, Candidate.update("priority", "3")).outcome());
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(reversed, Candidate.update("priority", "2")).outcome());

        ActionDescriptor reporterFirst = action(single(REPORTER + CURRENT_USER_BARE), 10);
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(reporterFirst, Candidate.reporter()).outcome());
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(reporterFirst, Candidate.currentUser()).outcome());
        ActionDescriptor currentFirst = action(single(CURRENT_USER + REPORTER_BARE), 10);
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(currentFirst, Candidate.reporter()).outcome());
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(currentFirst, Candidate.currentUser()).outcome());

        assertEquals("the same value twice is not a conflict", Outcome.UNCHANGED, PostFunctionDescriptors.check(
                action(single(updateKeyed("priority", "3") + update("priority", "3")), 10), Candidate.update("priority", "3")).outcome());
    }

    private static String overridesText(String key, String old, String next) {
        return new PostFunctionDescriptors.Copy(31, 2, "class", null, java.util.Map.of(), java.util.Map.of(key, next), java.util.Map.of(key, old)).overridesText();
    }

    @Test
    public void anUnpairedSurrogateAndACarriageReturnAreShownAsCodes() {
        assertEquals("; argOverrides field '\\ud800' -> 'a\\rb'", overridesText("field", "\ud800", "a\rb"));
    }

    @Test
    public void hiddenCharactersOfVisibleCategoriesAreShownAsCodes() {
        assertEquals("; argOverrides field '\\u034f\\u115f\\u1160\\u17b4\\u17b5\\u180b\\u180f\\u2800\\u3164' -> '\\ufe00\\ufe0f\\uffa0\\udb40\\udd00\\udb40\\uddef e\u0301'",
                overridesText("field", "\u034F\u115F\u1160\u17B4\u17B5\u180B\u180F\u2800\u3164", "\uFE00\uFE0F\uFFA0\uDB40\uDD00\uDB40\uDDEF e\u0301"));
    }

    @Test
    public void bothValuesOfASensitiveArgumentAreRedacted() {
        assertEquals("; argOverrides apiToken '[REDACTED]' -> '[REDACTED]'", overridesText("apiToken", "old-token-1", "new-token-2"));
    }

    @Test
    public void theKeyedAndTheBareFormOfEveryTemplateAreTheSameFunction() {
        WorkflowDescriptor d = single(updateKeyed("priority", "3") + REPORTER_BARE);
        ActionDescriptor start = action(d, 10);
        List<String> before = xml(start);

        List<Entry> read = PostFunctionDescriptors.read(start);
        assertEquals(Arrays.asList(Kind.STANDARD, Kind.UPDATE_ISSUE_FIELD, Kind.ASSIGN_TO_REPORTER, Kind.STANDARD,
                Kind.STANDARD, Kind.STANDARD), kinds(read));
        assertEquals("priority", read.get(1).fieldId());
        assertEquals("3", read.get(1).value());
        assertEquals(Outcome.UNCHANGED, PostFunctionDescriptors.check(start, Candidate.update("priority", "3")).outcome());
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(start, Candidate.update("priority", "2")).outcome());
        assertEquals(Outcome.ADD, PostFunctionDescriptors.check(start, Candidate.update("summary", "S")).outcome());
        assertEquals(Outcome.UNCHANGED, PostFunctionDescriptors.check(start, Candidate.reporter()).outcome());
        assertEquals(Outcome.CONFLICT, PostFunctionDescriptors.check(start, Candidate.currentUser()).outcome());
        assertEquals("a check never rewrites", before, xml(start));

        ActionDescriptor keyed = action(single(REPORTER + CURRENT_USER_BARE + updateKeyed("resolution", "1")), 10);
        assertEquals(Arrays.asList(Kind.STANDARD, Kind.ASSIGN_TO_REPORTER, Kind.ASSIGN_TO_CURRENT_USER,
                Kind.UPDATE_ISSUE_FIELD, Kind.STANDARD, Kind.STANDARD, Kind.STANDARD), kinds(PostFunctionDescriptors.read(keyed)));
        assertEquals("a keyed resolution writer is not a conflict for another field",
                Outcome.ADD, PostFunctionDescriptors.check(keyed, Candidate.update("priority", "3")).outcome());
    }

    @Test
    public void aModuleKeyOtherThanTheExpectedOneOrAnExtraOrMissingArgumentIsNotTheFunctionOfTheTemplate() {
        Object[][] rows = {
                {REPORTER_WRONG_KEY, Candidate.reporter()},
                {CURRENT_USER_WRONG_KEY, Candidate.currentUser()},
                {REPORTER_EXTRA, Candidate.reporter()},
                {UPDATE_WRONG_KEY, Candidate.update("priority", "3")},
                {UPDATE_KEYED_EXTRA, Candidate.update("priority", "3")},
                {UPDATE_EXTRA, Candidate.update("priority", "3")},
                {UPDATE_NO_VALUE, Candidate.update("priority", "3")}};
        for (Object[] row : rows) {
            ActionDescriptor start = action(single((String) row[0]), 10);
            String label = ((Candidate) row[1]).label();
            Entry entry = PostFunctionDescriptors.read(start).get(1);
            assertEquals(label, Kind.OTHER, entry.kind());
            assertNull(label, entry.fieldId());
            assertNull(label, entry.value());
            Check check = PostFunctionDescriptors.check(start, (Candidate) row[1]);
            assertEquals(label, Outcome.UNSUPPORTED, check.outcome());
            assertTrue(check.reason(), !check.reason().contains("TOP-SECRET"));
        }
    }

    /** AC-2 at descriptor level: all six system classes are refused, in any form, and the resolution writer of any kind too. */
    @Test
    public void everySystemClassAndEveryResolutionWriterIsRefusedForRemoval() {
        WorkflowDescriptor d = workflow();
        java.util.Set<String> standard = new java.util.TreeSet<String>();
        for (int id : new int[]{1, 10, 11, 12, 16}) {
            for (Entry e : PostFunctionDescriptors.read(action(d, id))) {
                if (e.kind() != Kind.STANDARD) continue;
                standard.add(e.className());
                assertEquals(e.className(), PostFunctionDescriptors.Refusal.STANDARD, PostFunctionDescriptors.removalRefusal(e));
            }
        }
        assertEquals(java.util.Set.of(CREATE_CLASS, STATUS_CLASS, COMMENT_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), standard);

        List<Entry> resolve = PostFunctionDescriptors.read(action(d, 11));
        assertEquals(PostFunctionDescriptors.Refusal.RESOLUTION_WRITER, PostFunctionDescriptors.removalRefusal(resolve.get(1)));
        Entry foreign = PostFunctionDescriptors.read(action(single(EditFixtures.fn("com.acme.jira.WriteFunction",
                "field.name", "resolution", "field.value", "1")), 10)).get(1);
        assertEquals(Kind.OTHER, foreign.kind());
        assertEquals("a resolution writer of any kind is refused", PostFunctionDescriptors.Refusal.RESOLUTION_WRITER,
                PostFunctionDescriptors.removalRefusal(foreign));

        for (Entry e : PostFunctionDescriptors.read(action(d, 12))) {
            if (e.kind() == Kind.STANDARD) continue;
            assertEquals(e.kind().name(), PostFunctionDescriptors.Refusal.NONE, PostFunctionDescriptors.removalRefusal(e));
        }
        assertEquals(PostFunctionDescriptors.Refusal.NONE,
                PostFunctionDescriptors.removalRefusal(PostFunctionDescriptors.read(action(d, 15)).get(1)));
    }

    /** AC-6 at descriptor level: removal by descending position keeps the rest as it was and survives the XML round trip. */
    @Test
    public void removalKeepsTheOtherFunctionsInTheirOrderAndSurvivesTheXmlRoundTrip() throws Exception {
        WorkflowDescriptor d = workflow();
        ActionDescriptor mixed = action(d, 12);
        List<String> before = xml(mixed);
        List<Entry> removed = PostFunctionDescriptors.remove(mixed, java.util.Set.of(4, 2));
        assertEquals(Arrays.asList(2, 4), Arrays.asList(removed.get(0).position(), removed.get(1).position()));
        assertEquals(Arrays.asList(Kind.ASSIGN_TO_REPORTER, Kind.OTHER), kinds(removed));
        List<String> expected = new ArrayList<String>(before);
        expected.remove(3);
        expected.remove(1);
        assertEquals(expected, xml(mixed));
        assertEquals(Arrays.asList(STATUS_CLASS, PostFunctionDescriptors.UPDATE_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(mixed));

        WorkflowDescriptor again = com.atlassian.jira.workflow.WorkflowUtil.convertXMLtoWorkflowDescriptor(
                com.atlassian.jira.workflow.WorkflowUtil.convertDescriptorToXML(d));
        List<Entry> left = PostFunctionDescriptors.read(mixed);
        List<Entry> roundTripped = PostFunctionDescriptors.read(action(again, 12));
        assertEquals(left.size(), roundTripped.size());
        for (int i = 0; i < left.size(); i++) {
            assertEquals(left.get(i).position(), roundTripped.get(i).position());
            assertEquals(left.get(i).kind(), roundTripped.get(i).kind());
            assertEquals(left.get(i).className(), roundTripped.get(i).className());
            assertEquals(RuleDescriptorSupport.functionFingerprint(left.get(i).function()),
                    RuleDescriptorSupport.functionFingerprint(roundTripped.get(i).function()));
        }
    }

    /** Nothing is removed when one of the addressed functions is refused: the refusal comes before the first mutation. */
    @Test
    public void aRefusedAddressLeavesTheDescriptorUntouched() {
        ActionDescriptor mixed = action(workflow(), 12);
        List<String> before = xml(mixed);
        try {
            PostFunctionDescriptors.remove(mixed, java.util.Set.of(2, 1));
            org.junit.Assert.fail("position 1 is UpdateIssueStatusFunction");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("UpdateIssueStatusFunction"));
        }
        assertEquals(before, xml(mixed));
    }
}
