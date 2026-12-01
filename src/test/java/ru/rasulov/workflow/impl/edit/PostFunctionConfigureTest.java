package ru.rasulov.workflow.impl.edit;

import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Test;
import ru.rasulov.workflow.api.dto.TransitionDefinition;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.Existing;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.PostFunction;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.PostFunctionParameters;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.TransitionRule;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowResponse;
import ru.rasulov.workflow.api.dto.configure.WorkflowDefinition;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.when;
import static ru.rasulov.workflow.impl.edit.PostFunctionFixtures.*;

/** AC-2..AC-10 of LOCAL-022 through the real planner, writer and preview cache. */
public class PostFunctionConfigureTest {

    private static final PostFunction REPORTER_FN = new PostFunction("assign_to_reporter", null);
    private static final PostFunction CURRENT_FN = new PostFunction("assign_to_current_user", new PostFunctionParameters(null, null));

    private static PostFunction update(String field, String value) {
        return new PostFunction("update_issue_field", new PostFunctionParameters(field, value));
    }

    private static TransitionRule rule(int id, PostFunction... functions) {
        return new TransitionRule(null, id, null, null, null, Arrays.asList(functions));
    }

    private static ConfigureWorkflowRequest request(WorkflowConfigurationFixture f, TransitionRule... rules) {
        return f.existing("W", "ACTIVE", Arrays.asList(rules));
    }

    private static WorkflowConfigurationFixture fixture(boolean active) {
        WorkflowConfigurationFixture f = new WorkflowConfigurationFixture();
        f.putWorkflow("W", workflow(), active);
        return f;
    }

    private static void refused(WorkflowConfigurationFixture f, ConfigureWorkflowRequest request, String code, String... mentions) {
        int calls = f.nativeCalls.size();
        ConfigureWorkflowResponse result = f.preview(request);
        assertEquals(result.getMessage(), code, result.getErrorCode());
        assertNull(result.getPlanId());
        assertEquals("nothing is written", calls, f.nativeCalls.size());
        for (String text : mentions) assertTrue(result.getMessage(), result.getMessage().contains(text));
    }

    private static void saved(WorkflowConfigurationFixture f, ConfigureWorkflowRequest request) {
        ConfigureWorkflowResponse preview = f.preview(request);
        assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
        assertNotNull(preview.getPlanId());
        ConfigureWorkflowResponse done = f.apply(preview);
        assertEquals(done.getMessage(), "UPDATED_INACTIVE", done.getStatus());
    }

    private static Map<Integer, String> others(WorkflowDescriptor d, int except) {
        Map<Integer, String> xml = new LinkedHashMap<Integer, String>();
        for (DescriptorFacts.Located l : DescriptorFacts.locate(d).values()) {
            if (l.id() != except) xml.put(l.id(), DescriptorFacts.xml(l.action()));
        }
        return xml;
    }

    @Test
    public void assignToReporterIsAddedOnceRightBeforeTheHistoryAndNothingElseChanges() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            Map<Integer, String> untouched = others(f.main.get("W"), 10);
            List<String> before = xml(action(f.main.get("W"), 10));
            String wholeBefore = DescriptorFacts.xml(action(f.main.get("W"), 10));

            ConfigureWorkflowResponse preview = f.preview(request(f, rule(10, REPORTER_FN)));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertFalse("an inactive workflow is saved in place: no draft to publish", preview.getWarnings().stream().anyMatch(w -> w.contains("publish_workflow_draft")));
            assertTrue(preview.getDiff().toString(), preview.getDiff().stream().anyMatch(d -> d.contains("assign_to_reporter")
                    && d.contains("GenerateChangeHistoryFunction")));
            assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());

            ActionDescriptor start = action(f.main.get("W"), 10);
            assertEquals(Arrays.asList(STATUS_CLASS, COMMENT_CLASS, PostFunctionDescriptors.REPORTER_CLASS, HISTORY_CLASS,
                    REINDEX_CLASS, EVENT_CLASS), classes(start));
            List<String> after = xml(start);
            after.remove(2);
            assertEquals(before, after);
            assertEquals(untouched, others(f.main.get("W"), 10));
            assertEquals("the whole transition (meta, conditions, validators, pre-functions, results) is as it was, "
                    + "but for the added function", wholeBefore, xmlWithoutAdded(start, before, reporterAt(2)));
        }
    }

    @Test
    public void assignToCurrentUserWithEmptyParametersIsAddedOnAGlobalTransition() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            saved(f, request(f, rule(31, CURRENT_FN)));
            assertEquals(Arrays.asList(STATUS_CLASS, PostFunctionDescriptors.CURRENT_USER_CLASS, HISTORY_CLASS, REINDEX_CLASS,
                    EVENT_CLASS), classes(action(f.main.get("W"), 31)));
        }
    }

    @Test
    public void everyAllowedFieldIsWrittenWithItsNameValueAndClass() {
        for (String[] row : new String[][]{{"priority", "3"}, {"summary", "Short title"}, {"description", "Multi\nline text"},
                {"environment", "prod"}}) {
            try (WorkflowConfigurationFixture f = fixture(false)) {
                ConfigureWorkflowResponse preview = f.preview(request(f, rule(10, update(row[0], row[1]))));
                assertEquals(row[0] + ": " + preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
                assertTrue(preview.getWarnings().toString(), preview.getWarnings().stream()
                        .anyMatch(w -> w.contains("overwritten") && w.contains(row[0])));
                assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());
                ActionDescriptor start = action(f.main.get("W"), 10);
                assertEquals(Arrays.asList(STATUS_CLASS, COMMENT_CLASS, PostFunctionDescriptors.UPDATE_CLASS, HISTORY_CLASS,
                        REINDEX_CLASS, EVENT_CLASS), classes(start));
                Map<?, ?> args = DescriptorFacts.postFunctions(start.getUnconditionalResult()).get(2).getArgs();
                assertEquals(3, args.size());
                assertEquals(row[0], args.get("field.name"));
                assertEquals(row[1], args.get("field.value"));
                assertEquals(PostFunctionDescriptors.UPDATE_CLASS, args.get("class.name"));
            }
        }
    }

    @Test
    public void unsupportedFieldsAndValuesAreRefusedWithoutAPlan() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            refused(f, request(f, rule(10, update("resolution", "1"))), "VALIDATION_ERROR", "resolution");
            refused(f, request(f, rule(10, update("assignee", "admin"))), "VALIDATION_ERROR", "assign");
            refused(f, request(f, rule(10, update("reporter", "admin"))), "VALIDATION_ERROR", "assign");
            refused(f, request(f, rule(10, update("customfield_10000", "x"))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, update("priority", "99"))), "VALIDATION_ERROR", "priority");
            refused(f, request(f, rule(10, update("priority", " 3"))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, update("summary", ""))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, update("summary", "   "))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, update("summary", "a".repeat(256)))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, update("summary", "two\nlines"))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, update("description", " "))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, update("environment", ""))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, update("description", "Hello ${issue.key}"))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, new PostFunction("update_issue_field", null))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, update(null, "x"))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, update("summary", null))), "VALIDATION_ERROR");
            assertTrue(f.nativeCalls.isEmpty());
            ConfigureWorkflowResponse longest = f.preview(request(f, rule(10, update("summary", "a".repeat(255)))));
            assertEquals(longest.getMessage(), "WOULD_CHANGE", longest.getStatus());
        }
    }

    @Test
    public void severalFunctionsOfOneRuleGoInRequestOrderRightBeforeTheHistory() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            saved(f, request(f, rule(10, CURRENT_FN, update("summary", "S"), update("priority", "3"))));
            ActionDescriptor start = action(f.main.get("W"), 10);
            assertEquals(Arrays.asList(STATUS_CLASS, COMMENT_CLASS, PostFunctionDescriptors.CURRENT_USER_CLASS,
                    PostFunctionDescriptors.UPDATE_CLASS, PostFunctionDescriptors.UPDATE_CLASS, HISTORY_CLASS, REINDEX_CLASS,
                    EVENT_CLASS), classes(start));
            List<PostFunctionDescriptors.Entry> read = PostFunctionDescriptors.read(start);
            assertEquals("summary", read.get(3).fieldId());
            assertEquals("priority", read.get(4).fieldId());
        }
    }

    @Test
    public void tooManyFunctionsAreRefused() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            List<PostFunction> eleven = new ArrayList<PostFunction>();
            for (int i = 0; i < 11; i++) eleven.add(update("summary", "S" + i));
            refused(f, request(f, new TransitionRule(null, 10, null, null, null, eleven)), "VALIDATION_ERROR", "addPostFunctions");
        }
    }

    @Test
    public void aFunctionAlreadyThereIsNotDuplicatedAndNothingChangedMeansUnchangedWithoutADraft() {
        try (WorkflowConfigurationFixture f = fixture(true)) {
            ConfigureWorkflowResponse same = f.preview(request(f, rule(12, REPORTER_FN, update("priority", "3"))));
            assertEquals(same.getMessage(), "UNCHANGED", same.getStatus());
            assertNull(same.getPlanId());
            assertTrue(f.nativeCalls.isEmpty());
            assertTrue(f.drafts.isEmpty());
        }
    }

    @Test
    public void aMixedRequestAddsOnlyTheMissingFunctionAndShowsTheOtherAsUnchanged() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            ConfigureWorkflowResponse preview = f.preview(request(f, rule(12, REPORTER_FN, update("description", "D"))));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertTrue(preview.getDiff().toString(), preview.getDiff().stream()
                    .anyMatch(d -> d.startsWith("UNCHANGED_POST_FUNCTION") && d.contains("assign_to_reporter")));
            assertTrue(preview.getDiff().toString(), preview.getDiff().stream()
                    .anyMatch(d -> d.startsWith("ADD_POST_FUNCTION") && d.contains("description")));
            assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());
        }
    }

    @Test
    public void priorityIsAddedNextToAnExistingResolutionWriterWhichStaysAsItWas() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            List<String> before = xml(action(f.main.get("W"), 11));
            saved(f, request(f, rule(11, update("priority", "3"))));
            ActionDescriptor resolve = action(f.main.get("W"), 11);
            assertEquals(Arrays.asList(STATUS_CLASS, PostFunctionDescriptors.UPDATE_CLASS, PostFunctionDescriptors.UPDATE_CLASS,
                    HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(resolve));
            assertEquals(before.get(1), xml(resolve).get(1));
            DescriptorFacts.ResolutionRule rule = DescriptorFacts.rule(resolve);
            assertEquals("SET", rule.action());
            assertEquals("1", rule.value());
        }
    }

    @Test
    public void conflictsAreRefusedWithoutAPlan() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            refused(f, request(f, rule(10, REPORTER_FN, CURRENT_FN)), "VALIDATION_ERROR");
            refused(f, request(f, rule(15, REPORTER_FN)), "VALIDATION_ERROR");
            refused(f, request(f, rule(12, CURRENT_FN)), "VALIDATION_ERROR");
            refused(f, request(f, rule(12, update("priority", "2"))), "VALIDATION_ERROR", "priority");
            refused(f, request(f, rule(10, update("summary", "A"), update("summary", "B"))), "VALIDATION_ERROR", "summary");
            assertTrue(f.nativeCalls.isEmpty());
        }
    }

    @Test
    public void aFunctionOfTheSameKeyInAnotherFormIsUnsupported() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            refused(f, request(f, rule(16, REPORTER_FN)), "UNSUPPORTED_DESCRIPTOR");
            refused(f, request(f, rule(16, update("priority", "3"))), "UNSUPPORTED_DESCRIPTOR");
        }
    }

    @Test
    public void aKeyedFunctionIsTheSameFunctionAsTheBareOneAndIsNotRewritten() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.putWorkflow("W", single(updateKeyed("priority", "3") + REPORTER), true);
            // the keyed update function and the keyed reporter function stand: nothing to add, no draft, no plan
            ConfigureWorkflowResponse same = f.preview(request(f, rule(10, update("priority", "3"), REPORTER_FN)));
            assertEquals(same.getMessage(), "UNCHANGED", same.getStatus());
            assertNull(same.getPlanId());
            assertTrue(f.nativeCalls.isEmpty());
            assertTrue(f.drafts.isEmpty());
            refused(f, request(f, rule(10, update("priority", "2"))), "VALIDATION_ERROR", "priority");
            refused(f, request(f, rule(10, CURRENT_FN)), "VALIDATION_ERROR");
        }
    }

    @Test
    public void aKeyOtherThanTheExpectedOrAnExtraArgumentIsRefusedWithoutAPlanForEveryTemplate() {
        String[][] rows = {{REPORTER_WRONG_KEY, "r"}, {CURRENT_USER_WRONG_KEY, "c"}, {UPDATE_WRONG_KEY, "u"},
                {UPDATE_KEYED_EXTRA, "u"}, {UPDATE_NO_VALUE, "u"}};
        for (String[] row : rows) {
            try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
                f.putWorkflow("W", single(row[0]), false);
                PostFunction asked = row[1].equals("r") ? REPORTER_FN : row[1].equals("c") ? CURRENT_FN : update("priority", "3");
                refused(f, request(f, rule(10, asked)), "UNSUPPORTED_DESCRIPTOR");
            }
        }
    }

    @Test
    public void otherRulesTransitionsAndFunctionsStayByteForByteAndTheResolutionIsStillRead() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.putWorkflow("W", ConditionFixtures.workflow(), false);
            Map<Integer, String> untouched = others(f.main.get("W"), 11);
            String wholeBefore = DescriptorFacts.xml(action(f.main.get("W"), 11));
            List<String> functionsBefore = xml(action(f.main.get("W"), 11));
            saved(f, request(f, rule(11, REPORTER_FN, update("priority", "3"))));
            WorkflowDescriptor saved = f.main.get("W");
            assertEquals("conditions, validators and the other transitions are as they were", untouched, others(saved, 11));
            assertEquals(Arrays.asList("OTHER", "PROJECT_ROLE", "GROUP"), kinds(ConditionDescriptors
                    .read(action(saved, 11), id -> "role").getChildren()));
            assertEquals("PRESERVE", DescriptorFacts.rule(action(saved, 11)).action());
            assertEquals("the whole transition (meta, conditions, validators, pre-functions, results) is as it was, "
                    + "but for the two added functions", wholeBefore,
                    xmlWithoutAdded(action(saved, 11), functionsBefore, reporterAt(1), updateAt(2, "priority", "3")));
        }
        try (WorkflowConfigurationFixture f = fixture(false)) {
            String wholeBefore = DescriptorFacts.xml(action(f.main.get("W"), 12));
            List<String> functionsBefore = xml(action(f.main.get("W"), 12));
            Map<Integer, String> untouched = others(f.main.get("W"), 12);
            saved(f, request(f, rule(12, update("environment", "E"))));
            assertEquals(untouched, others(f.main.get("W"), 12));
            ActionDescriptor mixed = action(f.main.get("W"), 12);
            assertEquals(Arrays.asList(STATUS_CLASS, PostFunctionDescriptors.REPORTER_CLASS, PostFunctionDescriptors.UPDATE_CLASS,
                    SCRIPTRUNNER_CLASS, PostFunctionDescriptors.UPDATE_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS),
                    classes(mixed));
            assertEquals("the ScriptRunner function keeps its arguments", xml(action(workflow(), 12)).get(3), xml(mixed).get(3));
            assertEquals("the whole transition (meta, conditions, validators, pre-functions, results) is as it was, "
                    + "but for the added function", wholeBefore, xmlWithoutAdded(mixed, functionsBefore, updateAt(4, "environment", "E")));
        }
    }

    @Test
    public void aFunctionNobodyAskedForMakesTheWholeTransitionComparisonRed() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            String wholeBefore = DescriptorFacts.xml(action(f.main.get("W"), 10));
            List<String> before = xml(action(f.main.get("W"), 10));
            saved(f, request(f, rule(10, REPORTER_FN)));
            ActionDescriptor start = action(f.main.get("W"), 10);
            assertEquals("the expected insertion alone is accepted", wholeBefore, xmlWithoutAdded(start, before, reporterAt(2)));

            assertRed("a wrong position", () -> xmlWithoutAdded(start, before, reporterAt(1)));
            assertRed("wrong arguments", () -> xmlWithoutAdded(start, before, currentUserAt(2)));
            assertRed("a missing insertion", () -> xmlWithoutAdded(start, before));
            assertRed("a missing insertion and a stray one", () -> xmlWithoutAdded(start, before, reporterAt(2), reporterAt(3)));

            PostFunctionDescriptors.apply(start, PostFunctionDescriptors.Candidate.update("summary", "NOT ASKED FOR"));
            assertRed("a function that nobody asked for", () -> xmlWithoutAdded(start, before, reporterAt(2)));
        }
    }

    private static void assertRed(String what, Runnable comparison) {
        try {
            comparison.run();
        } catch (AssertionError expected) {
            return;
        }
        throw new AssertionError("the comparison must be red for " + what);
    }

    @Test
    public void aMatchWithOneFunctionDoesNotHideAConflictWithAnotherOfTheSameKey() {
        String twoValues = updateKeyed("priority", "3") + PostFunctionFixtures.update("priority", "2");
        String reporterThenCurrentUser = REPORTER + CURRENT_USER_BARE;
        String currentUserThenReporter = CURRENT_USER + REPORTER_BARE;
        Object[][] rows = {
                {twoValues, update("priority", "3")}, {twoValues, update("priority", "2")},
                {PostFunctionFixtures.update("priority", "2") + PostFunctionFixtures.update("priority", "3"), update("priority", "3")},
                {reporterThenCurrentUser, REPORTER_FN}, {reporterThenCurrentUser, CURRENT_FN},
                {currentUserThenReporter, REPORTER_FN}, {currentUserThenReporter, CURRENT_FN}};
        for (Object[] row : rows) {
            try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
                f.putWorkflow("W", single((String) row[0]), false);
                PostFunction asked = (PostFunction) row[1];
                refused(f, request(f, rule(10, asked)), "VALIDATION_ERROR");
                refused(f, request(f, rule(10, asked, update("summary", "S"))), "VALIDATION_ERROR");
                refused(f, request(f, rule(10, update("summary", "S"), asked)), "VALIDATION_ERROR");
            }
        }
    }

    private static List<String> kinds(List<ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode> nodes) {
        List<String> kinds = new ArrayList<String>();
        for (ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode n : nodes) kinds.add(n.getKind());
        return kinds;
    }

    @Test
    public void anActiveWorkflowWithoutADraftGetsADraftAndTheActiveVersionStays() {
        try (WorkflowConfigurationFixture f = fixture(true)) {
            String active = DescriptorFacts.definition(f.main.get("W"));
            ConfigureWorkflowResponse preview = f.preview(request(f, rule(10, REPORTER_FN)));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertTrue(preview.getWarnings().toString(), preview.getWarnings().stream().anyMatch(w -> w.contains("draft") && w.contains("publish_workflow_draft") && w.contains("rollback")));
            ConfigureWorkflowResponse done = f.apply(preview);
            assertEquals(done.getMessage(), "DRAFT_SAVED", done.getStatus());
            assertEquals("DRAFT", done.getTargetVersion());
            assertEquals(active, DescriptorFacts.definition(f.main.get("W")));
            assertEquals(1, java.util.Collections.frequency(f.nativeCalls, "draft"));
            assertTrue(classes(action(f.drafts.get("W"), 10)).contains(PostFunctionDescriptors.REPORTER_CLASS));
            assertFalse(classes(action(f.main.get("W"), 10)).contains(PostFunctionDescriptors.REPORTER_CLASS));
        }
    }

    @Test
    public void anActiveWorkflowWithADraftIsRefusedUntilTheDraftIsAskedFor() {
        try (WorkflowConfigurationFixture f = fixture(true)) {
            f.drafts.put("W", WorkflowConfigurationFixture.copy(f.main.get("W")));
            refused(f, request(f, rule(10, REPORTER_FN)), "DRAFT_EXISTS");
            ConfigureWorkflowResponse preview = f.preview(f.existing("W", "DRAFT", List.of(rule(10, REPORTER_FN))));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertEquals("DRAFT_SAVED", f.apply(preview).getStatus());
            assertTrue(classes(action(f.drafts.get("W"), 10)).contains(PostFunctionDescriptors.REPORTER_CLASS));
        }
    }

    @Test
    public void aStaleRevisionIsRefusedAndAChangeAfterThePreviewIsStale() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            ConfigureWorkflowRequest stale = new ConfigureWorkflowRequest(true, null, new Existing("W", "ACTIVE", "old-revision", null),
                    null, List.of(rule(10, REPORTER_FN)), null);
            refused(f, stale, "VERSION_CONFLICT");

            ConfigureWorkflowResponse priority = f.preview(request(f, rule(10, update("priority", "3"))));
            assertEquals(priority.getMessage(), "WOULD_CHANGE", priority.getStatus());
            when(f.constants.getPriorityObject("3")).thenReturn(null);
            ConfigureWorkflowResponse result = f.apply(priority);
            assertEquals(result.getMessage(), "PREVIEW_STALE", result.getErrorCode());
            assertTrue(f.nativeCalls.isEmpty());
        }
        try (WorkflowConfigurationFixture f = fixture(false)) {
            ConfigureWorkflowResponse preview = f.preview(request(f, rule(10, REPORTER_FN)));
            f.main.get("W").getMetaAttributes().put("external", "changed");
            assertEquals("PREVIEW_STALE", f.apply(preview).getErrorCode());
            assertTrue(f.nativeCalls.isEmpty());
        }
    }

    @Test
    public void createPutsTheFunctionsBeforeTheHistoryOfANewTransitionAndTheCreateTransitionCannotBeAddressed() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            WorkflowDefinition base = f.createGraph("Fresh");
            WorkflowDefinition graph = new WorkflowDefinition("Fresh", "d", base.getStatuses(), "Open", List.of(
                    new TransitionDefinition("start", "Start", "Open", false, "In Progress", null, null),
                    new TransitionDefinition("back", "Back", null, true, "Open", null, null)));
            ConfigureWorkflowRequest request = new ConfigureWorkflowRequest(true, graph, null, null, List.of(
                    new TransitionRule("start", null, null, null, null, List.of(REPORTER_FN, update("priority", "3"))),
                    new TransitionRule("back", null, null, null, null, List.of(CURRENT_FN))), null);
            ConfigureWorkflowResponse preview = f.preview(request);
            assertEquals(preview.getMessage(), "WOULD_CREATE", preview.getStatus());
            assertEquals(preview.getMessage(), "CREATED", f.apply(preview).getStatus());
            List<String> start = classes(action(f.main.get("Fresh"), 11));
            assertEquals(Arrays.asList(STATUS_CLASS, COMMENT_CLASS, PostFunctionDescriptors.REPORTER_CLASS,
                    PostFunctionDescriptors.UPDATE_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), start);
            assertTrue(classes(action(f.main.get("Fresh"), 21)).contains(PostFunctionDescriptors.CURRENT_USER_CLASS));
        }
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            ConfigureWorkflowRequest byAction = new ConfigureWorkflowRequest(true, f.createGraph("Fresh"), null, null,
                    List.of(rule(1, REPORTER_FN)), null);
            refused(f, byAction, "UNKNOWN_TRANSITION");
            ConfigureWorkflowRequest byKey = new ConfigureWorkflowRequest(true, f.createGraph("Fresh"), null, null,
                    List.of(new TransitionRule("create", null, null, null, null, List.of(REPORTER_FN))), null);
            refused(f, byKey, "UNKNOWN_TRANSITION");
        }
    }

    @Test
    public void initialCommonDuplicatedAndConditionalTransitionsAreUnsupported() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            refused(f, request(f, rule(1, REPORTER_FN)), "UNSUPPORTED_DESCRIPTOR");
            refused(f, request(f, rule(41, REPORTER_FN)), "UNSUPPORTED_DESCRIPTOR");
            refused(f, request(f, rule(14, REPORTER_FN)), "UNSUPPORTED_DESCRIPTOR");
            f.mutateWorkflowSource("W", d -> action(d, 13).setId(10));
            refused(f, f.existing("W", "ACTIVE", List.of(rule(10, REPORTER_FN))), "UNSUPPORTED_DESCRIPTOR");
        }
    }

    @Test
    public void unknownTemplatesAndParametersOfTheAssignTemplatesAreRefused() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            refused(f, request(f, rule(10, new PostFunction("create_comment", null))), "VALIDATION_ERROR", "template");
            refused(f, request(f, rule(10, new PostFunction(null, null))), "VALIDATION_ERROR");
            refused(f, request(f, rule(10, new PostFunction("assign_to_reporter", new PostFunctionParameters("priority", "3")))),
                    "VALIDATION_ERROR", "assign_to_reporter");
            refused(f, request(f, rule(10, new PostFunction("assign_to_current_user", new PostFunctionParameters(null, "x")))),
                    "VALIDATION_ERROR", "assign_to_current_user");
        }
    }

    @Test
    public void postFunctionsDoNotChangeWhatValidatorsAndConditionsDo() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.putWorkflow("W", ConditionFixtures.workflow(), false);
            ConfigureWorkflowRequest request = f.existing("W", "ACTIVE", List.of(new TransitionRule(null, 13, null, null,
                    new ConfigureWorkflowRequest.Conditions("AND", List.of(new ConfigureWorkflowRequest.Condition("group",
                            new ConfigureWorkflowRequest.Parameters(null, "admins", null, null, null)))), List.of(REPORTER_FN))));
            ConfigureWorkflowResponse preview = f.preview(request);
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());
            ActionDescriptor plain = action(f.main.get("W"), 13);
            assertNotNull(plain.getRestriction());
            assertTrue(classes(plain).contains(PostFunctionDescriptors.REPORTER_CLASS));
        }
    }
}
