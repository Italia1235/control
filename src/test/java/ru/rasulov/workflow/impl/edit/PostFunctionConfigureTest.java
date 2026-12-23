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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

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
    private static final PostFunction CURRENT_FN = new PostFunction("assign_to_current_user", new PostFunctionParameters(null, null, null, null, null, null));

    private static PostFunction update(String field, String value) {
        return new PostFunction("update_issue_field", new PostFunctionParameters(field, value, null, null, null, null));
    }

    private static TransitionRule rule(int id, PostFunction... functions) {
        return new TransitionRule(null, id, null,null,null,null, null, null, null, Arrays.asList(functions));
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
            refused(f, request(f, new TransitionRule(null, 10, null,null,null,null, null, null, null, eleven)), "VALIDATION_ERROR", "addPostFunctions");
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
                    new TransitionRule("start", null, null,null,null,null, null, null, null, List.of(REPORTER_FN, update("priority", "3"))),
                    new TransitionRule("back", null, null,null,null,null, null, null, null, List.of(CURRENT_FN))), null);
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
                    List.of(new TransitionRule("create", null, null,null,null,null, null, null, null, List.of(REPORTER_FN))), null);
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
            refused(f, request(f, rule(10, new PostFunction("assign_to_reporter", new PostFunctionParameters("priority", "3", null, null, null, null)))),
                    "VALIDATION_ERROR", "assign_to_reporter");
            refused(f, request(f, rule(10, new PostFunction("assign_to_current_user", new PostFunctionParameters(null, "x", null, null, null, null)))),
                    "VALIDATION_ERROR", "assign_to_current_user");
        }
    }

    @Test
    public void postFunctionsDoNotChangeWhatValidatorsAndConditionsDo() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.putWorkflow("W", ConditionFixtures.workflow(), false);
            ConfigureWorkflowRequest request = f.existing("W", "ACTIVE", List.of(new TransitionRule(null, 13, null,null,null,null, null, null,
                    new ConfigureWorkflowRequest.Conditions("AND", List.of(new ConfigureWorkflowRequest.Condition("group",
                            new ConfigureWorkflowRequest.Parameters(null, "admins", null, null, null, null, null)))), List.of(REPORTER_FN))));
            ConfigureWorkflowResponse preview = f.preview(request);
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());
            ActionDescriptor plain = action(f.main.get("W"), 13);
            assertNotNull(plain.getRestriction());
            assertTrue(classes(plain).contains(PostFunctionDescriptors.REPORTER_CLASS));
        }
    }

    // ---- GH-5: removePostFunctions -------------------------------------------------------------------------------------

    private static final String[] MODES = {"inactive", "active", "draft"};
    private static final String PLUGIN_CLASS = "com.onresolve.jira.groovy.GroovyFunctionPlugin";
    private static final String PLUGIN_CANNED = "com.onresolve.scriptrunner.canned.jira.workflow.postfunctions.CustomScriptFunction";
    private static final String PLUGIN = EditFixtures.fn(PLUGIN_CLASS, "FIELD_NOTES", "Sync external",
            "FIELD_SCRIPT_FILE_OR_SCRIPT", "TOP-SECRET-BODY", "canned-script", PLUGIN_CANNED);

    private static WorkflowConfigurationFixture world(String mode) {
        WorkflowConfigurationFixture f = fixture(!mode.equals("inactive"));
        if (mode.equals("draft")) f.drafts.put("W", WorkflowConfigurationFixture.copy(f.main.get("W")));
        return f;
    }

    private static WorkflowDescriptor savedOf(WorkflowConfigurationFixture f, String mode) {
        return mode.equals("inactive") ? f.main.get("W") : f.drafts.get("W");
    }

    private static WorkflowDescriptor sourceOf(WorkflowConfigurationFixture f, String mode) {
        return mode.equals("draft") ? f.drafts.get("W") : f.main.get("W");
    }

    private static String applied(String mode) {
        return mode.equals("inactive") ? "UPDATED_INACTIVE" : "DRAFT_SAVED";
    }

    private static TransitionRule removing(int id, ConfigureWorkflowRequest.RemovePostFunction... removals) {
        return new TransitionRule(null, id, null, null, null, null, Arrays.asList(removals), null, null, null);
    }

    private static TransitionRule replacing(int id, List<ConfigureWorkflowRequest.RemovePostFunction> removals, PostFunction... added) {
        return new TransitionRule(null, id, null, null, null, null, removals, null, null, Arrays.asList(added));
    }

    private static ConfigureWorkflowRequest in(WorkflowConfigurationFixture f, String mode, TransitionRule... rules) {
        return f.existing("W", WorkflowConfigurationFixture.version(mode), Arrays.asList(rules));
    }

    private static List<String> lines(ConfigureWorkflowResponse response, String prefix) {
        List<String> lines = new ArrayList<String>();
        for (String line : response.getDiff()) if (line.startsWith(prefix)) lines.add(line);
        return lines;
    }

    private static Map<Integer, DescriptorFacts.ResolutionRule> resolutionRules(WorkflowDescriptor d) {
        Map<Integer, DescriptorFacts.ResolutionRule> rules = new LinkedHashMap<Integer, DescriptorFacts.ResolutionRule>();
        for (DescriptorFacts.Located l : DescriptorFacts.locate(d).values()) rules.put(l.id(), DescriptorFacts.rule(l.action()));
        return rules;
    }

    /** AC-6: the saved definition survives Jira's XML round trip and the functions read back identically. */
    private static void assertRoundTrip(WorkflowDescriptor saved) throws Exception {
        WorkflowDescriptor again = WorkflowConfigurationFixture.copy(saved);
        assertEquals(DescriptorFacts.definition(saved), DescriptorFacts.definition(again));
        for (DescriptorFacts.Located l : DescriptorFacts.locate(saved).values()) {
            List<PostFunctionDescriptors.Entry> left = PostFunctionDescriptors.read(l.action());
            List<PostFunctionDescriptors.Entry> right = PostFunctionDescriptors.read(action(again, l.id()));
            assertEquals(left.size(), right.size());
            for (int i = 0; i < left.size(); i++) {
                assertEquals(left.get(i).position(), right.get(i).position());
                assertEquals(left.get(i).kind(), right.get(i).kind());
                assertEquals(left.get(i).className(), right.get(i).className());
                assertEquals(RuleDescriptorSupport.functionFingerprint(left.get(i).function()),
                        RuleDescriptorSupport.functionFingerprint(right.get(i).function()));
            }
        }
    }

    private static void assertTransitionViewEqualsTheReader(ConfigureWorkflowResponse preview, WorkflowConfigurationFixture f, String mode, int actionId) {
        Map<String, Object> view = null;
        for (Map<String, Object> t : preview.getTransitions()) if (((Number) t.get("actionId")).intValue() == actionId) view = t;
        assertNotNull(preview.getTransitions().toString(), view);
        @SuppressWarnings("unchecked") List<Map<String, Object>> shown = (List<Map<String, Object>>) view.get("postFunctions");
        assertNotNull(shown);
        List<ru.rasulov.workflow.api.dto.edit.WorkflowPostFunctionsView.PostFunctionNode> read = f.postFunctions("W",
                WorkflowConfigurationFixture.savedVersion(mode)).getTransitions().stream().filter(t -> t.getActionId() == actionId)
                .findFirst().orElseThrow().getPostFunctions();
        assertEquals(read.size(), shown.size());
        for (int i = 0; i < read.size(); i++) {
            Map<String, Object> one = shown.get(i);
            assertEquals(read.get(i).getPosition(), ((Number) one.get("position")).intValue());
            assertEquals(read.get(i).getKind(), one.get("kind"));
            assertEquals(read.get(i).getClassName(), one.get("className"));
            assertEquals(read.get(i).getCannedScript(), one.get("cannedScript"));
            assertEquals(read.get(i).getFieldId(), one.get("fieldId"));
            assertEquals(read.get(i).getValue(), one.get("value"));
        }
    }

    @Test
    public void supportedFunctionsAreRemovedInEverySaveModeWithDetailsWarningFinalListAndNothingElseChanged() throws Exception {
        for (String mode : MODES) {
            try (WorkflowConfigurationFixture f = world(mode)) {
                f.screen(9, "Form", List.of());
                String version = WorkflowConfigurationFixture.version(mode);
                WorkflowDescriptor source = sourceOf(f, mode);
                Map<Integer, String> untouched = others(source, 12);
                untouched.remove(13);
                Map<Integer, DescriptorFacts.ResolutionRule> rulesBefore = resolutionRules(source);
                List<String> before = xml(action(source, 12));
                ConfigureWorkflowRequest.RemovePostFunction reporter = f.removePostFunction("W", version, 12, 2);
                ConfigureWorkflowRequest.RemovePostFunction priority = f.removePostFunction("W", version, 12, 3);
                TransitionRule screenOnly = new TransitionRule(null, 13, new ConfigureWorkflowRequest.ScreenChoice("SET", "9", null, null),
                        null, null, null, null, null, null, null);

                ConfigureWorkflowResponse preview = f.preview(in(f, mode, removing(12, priority, reporter), screenOnly));
                assertEquals(mode + ": " + preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
                assertEquals(mode, List.of(
                        "REMOVE_POST_FUNCTION: 12 position 2 ASSIGN_TO_REPORTER fingerprint " + reporter.expectedFingerprint(),
                        "REMOVE_POST_FUNCTION: 12 position 3 UPDATE_ISSUE_FIELD fingerprint " + priority.expectedFingerprint()
                                + " fieldId priority value '3'"), lines(preview, "REMOVE_POST_FUNCTION"));
                String warning = preview.getWarnings().stream().filter(w -> w.startsWith("Removing post-functions changes what transition(s)"))
                        .findFirst().orElse("");
                assertTrue(mode + ": " + preview.getWarnings(), warning.contains("[12]") && warning.contains("every project that uses or will use this workflow")
                        && warning.contains("consumers"));
                assertEquals(mode, !mode.equals("inactive"), warning.contains("publish_workflow_draft"));
                assertNotNull(preview.getConsumers());
                for (Map<String, Object> t : preview.getTransitions()) {
                    assertEquals(t.toString(), ((Number) t.get("actionId")).intValue() == 12, t.containsKey("postFunctions"));
                }

                assertEquals(mode, applied(mode), f.apply(preview).getStatus());
                WorkflowDescriptor saved = savedOf(f, mode);
                ActionDescriptor mixed = action(saved, 12);
                assertEquals(Arrays.asList(STATUS_CLASS, SCRIPTRUNNER_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(mixed));
                List<String> expected = new ArrayList<String>(before);
                expected.remove(2);
                expected.remove(1);
                assertEquals(expected, xml(mixed));
                Map<Integer, String> after = others(saved, 12);
                after.remove(13);
                assertEquals(untouched, after);
                assertEquals("the resolution rule of every transition is as it was", rulesBefore, resolutionRules(saved));
                assertTransitionViewEqualsTheReader(preview, f, mode, 12);
                assertRoundTrip(saved);
                if (!mode.equals("inactive")) assertEquals("the active version stays", DescriptorFacts.definition(source), DescriptorFacts.definition(sourceOf(f, "inactive")));
            }
        }
    }

    @Test
    public void anUnrecognizedFunctionIsRemovedWithItsClassAndCannedScriptAndNeverItsRawArguments() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.putWorkflow("W", single(REPORTER + PLUGIN + UPDATE_EXTRA), false);
            ConfigureWorkflowRequest.RemovePostFunction plugin = f.removePostFunction("W", "ACTIVE", 10, 3);
            ConfigureWorkflowRequest.RemovePostFunction extra = f.removePostFunction("W", "ACTIVE", 10, 4);
            ConfigureWorkflowResponse preview = f.preview(request(f, removing(10, plugin, extra)));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertEquals(List.of(
                    "REMOVE_POST_FUNCTION: 10 position 3 OTHER fingerprint " + plugin.expectedFingerprint() + " className " + PLUGIN_CLASS
                            + " cannedScript " + PLUGIN_CANNED + " note \"Sync external\"",
                    "REMOVE_POST_FUNCTION: 10 position 4 OTHER fingerprint " + extra.expectedFingerprint() + " className "
                            + PostFunctionDescriptors.UPDATE_CLASS), lines(preview, "REMOVE_POST_FUNCTION"));
            String everything = preview.getDiff() + " " + preview.getWarnings() + " " + preview.getTransitions();
            assertFalse(everything, everything.contains("TOP-SECRET"));
            assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());
            assertEquals(Arrays.asList(STATUS_CLASS, PostFunctionDescriptors.REPORTER_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS),
                    classes(action(f.main.get("W"), 10)));
        }
    }

    @Test
    public void aGlobalTransitionTakesTheRemovalWithoutScriptRunnerAndTheAssignFunctionsShowTheirKind() throws Exception {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            saved(f, request(f, rule(31, REPORTER_FN)));
            when(f.gate.status()).thenReturn(new ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus(false, false, null, false, "not installed"));
            when(f.gate.conditionStatus()).thenReturn(new ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus(false, false, null, false, "not installed"));
            ConfigureWorkflowRequest.RemovePostFunction reporter = f.removePostFunction("W", "ACTIVE", 31, 2);
            ConfigureWorkflowRequest.RemovePostFunction current = f.removePostFunction("W", "ACTIVE", 15, 2);
            ConfigureWorkflowResponse preview = f.preview(request(f, removing(31, reporter), removing(15, current)));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertEquals(List.of("REMOVE_POST_FUNCTION: 15 position 2 ASSIGN_TO_CURRENT_USER fingerprint " + current.expectedFingerprint(),
                    "REMOVE_POST_FUNCTION: 31 position 2 ASSIGN_TO_REPORTER fingerprint " + reporter.expectedFingerprint()), sortedByAction(lines(preview, "REMOVE_POST_FUNCTION")));
            assertTrue(preview.getWarnings().toString(), preview.getWarnings().stream().anyMatch(w -> w.contains("transition(s) [31, 15]") || w.contains("transition(s) [15, 31]")));
            assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());
            assertEquals(Arrays.asList(STATUS_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(action(f.main.get("W"), 31)));
            assertEquals(Arrays.asList(STATUS_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(action(f.main.get("W"), 15)));
            assertRoundTrip(f.main.get("W"));
        }
    }

    private static List<String> sortedByAction(List<String> lines) {
        List<String> sorted = new ArrayList<String>(lines);
        java.util.Collections.sort(sorted);
        return sorted;
    }

    @Test
    public void everySystemFunctionIsRefusedAloneOrNextToAnAllowedRemovalAndNothingIsPlanned() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            String before = DescriptorFacts.definition(f.main.get("W"));
            Object[][] rows = {{12, 1, "UpdateIssueStatusFunction"}, {12, 5, "GenerateChangeHistoryFunction"}, {12, 6, "IssueReindexFunction"},
                    {12, 7, "FireIssueEventFunction"}, {10, 2, "CreateCommentFunction"}};
            for (Object[] row : rows) {
                int id = (Integer) row[0];
                ConfigureWorkflowRequest.RemovePostFunction system = f.removePostFunction("W", "ACTIVE", id, (Integer) row[1]);
                String name = (String) row[2];
                refused(f, request(f, removing(id, system)), "UNSUPPORTED_DESCRIPTOR", name);
                if (id == 12) {
                    refused(f, request(f, removing(id, f.removePostFunction("W", "ACTIVE", 12, 2), system)), "UNSUPPORTED_DESCRIPTOR", name);
                    refused(f, request(f, removing(id, system, f.removePostFunction("W", "ACTIVE", 12, 3))), "UNSUPPORTED_DESCRIPTOR", name);
                }
            }
            refused(f, request(f, removing(1, f.removePostFunction("W", "ACTIVE", 1, 1))), "UNSUPPORTED_DESCRIPTOR");
            assertEquals(before, DescriptorFacts.definition(f.main.get("W")));
        }
    }

    @Test
    public void theResolutionWriterIsNeverRemovedHereAndTheResolutionChangeOfTheSameTransitionIsNotCombined() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            f.status("5", "Resolved", "DONE");
            ConfigureWorkflowRequest.RemovePostFunction writer = f.removePostFunction("W", "ACTIVE", 11, 2);
            refused(f, request(f, removing(11, writer)), "VALIDATION_ERROR", "UPDATE_TRANSITION", "resolution");
            refused(f, request(f, removing(11, writer), removing(12, f.removePostFunction("W", "ACTIVE", 12, 2))), "VALIDATION_ERROR", "UPDATE_TRANSITION");

            ConfigureWorkflowRequest.RemovePostFunction reporter = f.removePostFunction("W", "ACTIVE", 12, 2);
            ConfigureWorkflowRequest.RemovePostFunction current = f.removePostFunction("W", "ACTIVE", 15, 2);
            ConfigureWorkflowRequest.Existing existing = new ConfigureWorkflowRequest.Existing("W", "ACTIVE", f.revision("W"),
                    List.of(EditFixtures.resolution(12, "SET", "1")));
            ConfigureWorkflowResponse alone = f.preview(new ConfigureWorkflowRequest(true, null, existing, null, null, null));
            assertEquals("the resolution change alone is a valid plan: " + alone.getMessage(), "WOULD_CHANGE", alone.getStatus());
            refused(f, new ConfigureWorkflowRequest(true, null, existing, null, List.of(removing(12, reporter)), null), "VALIDATION_ERROR",
                    "get_workflow_postfunctions");
            ConfigureWorkflowResponse other = f.preview(new ConfigureWorkflowRequest(true, null, existing, null, List.of(removing(15, current)), null));
            assertEquals(other.getMessage(), "WOULD_CHANGE", other.getStatus());
            assertEquals("UPDATED_INACTIVE", f.apply(other).getStatus());
            assertEquals(Arrays.asList(STATUS_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(action(f.main.get("W"), 15)));
            assertEquals("1", DescriptorFacts.rule(action(f.main.get("W"), 12)).value());
        }
    }

    @Test
    public void aReplacementIsOnePlanAndTheSameFunctionRemovedAndAddedIsARearrangement() throws Exception {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            WorkflowDescriptor source = f.main.get("W");
            Map<Integer, DescriptorFacts.ResolutionRule> rulesBefore = resolutionRules(source);
            ConfigureWorkflowRequest.RemovePostFunction reporter = f.removePostFunction("W", "ACTIVE", 12, 2);
            ConfigureWorkflowResponse preview = f.preview(request(f, replacing(12, List.of(reporter), CURRENT_FN)));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            int removed = -1, added = -1;
            for (int i = 0; i < preview.getDiff().size(); i++) {
                String line = preview.getDiff().get(i);
                if (line.startsWith("REMOVE_POST_FUNCTION") && line.contains("ASSIGN_TO_REPORTER")) removed = i;
                if (line.startsWith("ADD_POST_FUNCTION: 12 assign_to_current_user at position ")) added = i;
            }
            assertTrue(preview.getDiff().toString(), removed >= 0 && added > removed);
            assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());
            assertEquals(Arrays.asList(STATUS_CLASS, PostFunctionDescriptors.UPDATE_CLASS, SCRIPTRUNNER_CLASS,
                    PostFunctionDescriptors.CURRENT_USER_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(action(f.main.get("W"), 12)));
            assertRoundTrip(f.main.get("W"));
            assertEquals(rulesBefore, resolutionRules(f.main.get("W")));
        }
        try (WorkflowConfigurationFixture f = fixture(false)) {
            ConfigureWorkflowRequest.RemovePostFunction current = f.removePostFunction("W", "ACTIVE", 15, 2);
            ConfigureWorkflowResponse preview = f.preview(request(f, replacing(15, List.of(current), REPORTER_FN)));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());
            assertEquals(Arrays.asList(STATUS_CLASS, PostFunctionDescriptors.REPORTER_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS),
                    classes(action(f.main.get("W"), 15)));
        }
        try (WorkflowConfigurationFixture f = fixture(false)) {
            ConfigureWorkflowRequest.RemovePostFunction priority = f.removePostFunction("W", "ACTIVE", 12, 3);
            ConfigureWorkflowResponse preview = f.preview(request(f, replacing(12, List.of(priority), update("priority", "2"))));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());
            ActionDescriptor mixed = action(f.main.get("W"), 12);
            assertEquals(Arrays.asList(STATUS_CLASS, PostFunctionDescriptors.REPORTER_CLASS, SCRIPTRUNNER_CLASS,
                    PostFunctionDescriptors.UPDATE_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(mixed));
            assertEquals("2", PostFunctionDescriptors.read(mixed).get(3).value());
            assertRoundTrip(f.main.get("W"));
        }
        try (WorkflowConfigurationFixture f = fixture(false)) {
            refused(f, request(f, replacing(12, List.of(f.removePostFunction("W", "ACTIVE", 12, 2)), REPORTER_FN)), "VALIDATION_ERROR");
            refused(f, request(f, replacing(15, List.of(f.removePostFunction("W", "ACTIVE", 15, 2)), CURRENT_FN)), "VALIDATION_ERROR");
            refused(f, request(f, replacing(12, List.of(f.removePostFunction("W", "ACTIVE", 12, 3)), update("priority", "3"))), "VALIDATION_ERROR");
            refused(f, request(f, rule(12, CURRENT_FN)), "VALIDATION_ERROR");
            refused(f, request(f, rule(12, update("priority", "2"))), "VALIDATION_ERROR");
        }
    }

    @Test
    public void anAddressThatIsNotTheFunctionThatWasReadIsRefusedWithoutRevealingTheActualFingerprint() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            String reporter = f.postFunction("W", "ACTIVE", 12, 2).getFingerprint();
            String priority = f.postFunction("W", "ACTIVE", 12, 3).getFingerprint();
            ConfigureWorkflowRequest.RemovePostFunction neighbour = new ConfigureWorkflowRequest.RemovePostFunction(2, priority);
            ConfigureWorkflowResponse wrong = f.preview(request(f, removing(12, neighbour)));
            assertEquals(wrong.getMessage(), "VALIDATION_ERROR", wrong.getErrorCode());
            assertFalse(wrong.getMessage(), wrong.getMessage().contains(reporter));
            assertTrue(wrong.getMessage(), wrong.getMessage().contains("12") && wrong.getMessage().contains("2")
                    && wrong.getMessage().contains("get_workflow_postfunctions"));
            ConfigureWorkflowRequest.RemovePostFunction good = new ConfigureWorkflowRequest.RemovePostFunction(2, reporter);
            ConfigureWorkflowRequest.RemovePostFunction[] bad = {
                    new ConfigureWorkflowRequest.RemovePostFunction(0, reporter), new ConfigureWorkflowRequest.RemovePostFunction(8, reporter),
                    new ConfigureWorkflowRequest.RemovePostFunction(-1, reporter), new ConfigureWorkflowRequest.RemovePostFunction(null, reporter),
                    new ConfigureWorkflowRequest.RemovePostFunction(2, null), new ConfigureWorkflowRequest.RemovePostFunction(2, "abc"),
                    new ConfigureWorkflowRequest.RemovePostFunction(2, reporter.toUpperCase()), new ConfigureWorkflowRequest.RemovePostFunction(2, reporter.substring(1)),
                    new ConfigureWorkflowRequest.RemovePostFunction(2, "0".repeat(64))};
            for (ConfigureWorkflowRequest.RemovePostFunction one : bad) refused(f, request(f, removing(12, one)), "VALIDATION_ERROR");
            refused(f, request(f, removing(12, good, good)), "VALIDATION_ERROR", "more than once");
            refused(f, request(f, removing(12, (ConfigureWorkflowRequest.RemovePostFunction) null)), "VALIDATION_ERROR");
            refused(f, request(f, removing(41, new ConfigureWorkflowRequest.RemovePostFunction(1, reporter))), "UNSUPPORTED_DESCRIPTOR");
            refused(f, request(f, removing(14, new ConfigureWorkflowRequest.RemovePostFunction(1, reporter))), "UNSUPPORTED_DESCRIPTOR");
            refused(f, request(f, removing(1, new ConfigureWorkflowRequest.RemovePostFunction(1, reporter))), "UNSUPPORTED_DESCRIPTOR");
            f.mutateWorkflowSource("W", d -> action(d, 13).setId(10));
            refused(f, f.existing("W", "ACTIVE", List.of(removing(10, new ConfigureWorkflowRequest.RemovePostFunction(1, reporter)))), "UNSUPPORTED_DESCRIPTOR");
        }
    }

    @Test
    public void aChangeAfterThePreviewIsStaleAndAnOldAddressIsRefusedAfterTheApply() {
        try (WorkflowConfigurationFixture f = fixture(false)) {
            ConfigureWorkflowRequest.RemovePostFunction reporter = f.removePostFunction("W", "ACTIVE", 12, 2);
            ConfigureWorkflowResponse preview = f.preview(request(f, removing(12, reporter)));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            f.mutateWorkflowSource("W", d -> DescriptorFacts.postFunctions(action(d, 12).getUnconditionalResult()).remove(2));
            ConfigureWorkflowResponse result = f.apply(preview);
            assertEquals(result.getMessage(), "PREVIEW_STALE", result.getErrorCode());
            assertTrue(f.nativeCalls.isEmpty());
        }
        try (WorkflowConfigurationFixture f = fixture(false)) {
            ConfigureWorkflowRequest.RemovePostFunction reporter = f.removePostFunction("W", "ACTIVE", 12, 2);
            saved(f, request(f, removing(12, reporter)));
            refused(f, request(f, removing(12, reporter)), "VALIDATION_ERROR", "get_workflow_postfunctions");
        }
    }

    @Test
    public void createAndTransitionKeyRulesCannotRemoveAndAnAddedFunctionIsShownInTheFinalList() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            ConfigureWorkflowRequest.RemovePostFunction any = new ConfigureWorkflowRequest.RemovePostFunction(1, "0".repeat(64));
            refused(f, new ConfigureWorkflowRequest(true, f.createGraph("Fresh"), null, null, List.of(new TransitionRule("start", null, null, null, null, null,
                    List.of(any), null, null, null)), null), "VALIDATION_ERROR", "get_workflow_postfunctions");
        }
        try (WorkflowConfigurationFixture f = fixture(false)) {
            ConfigureWorkflowResponse preview = f.preview(request(f, rule(10, REPORTER_FN)));
            Map<String, Object> view = preview.getTransitions().stream().filter(t -> ((Number) t.get("actionId")).intValue() == 10).findFirst().orElseThrow();
            @SuppressWarnings("unchecked") List<Map<String, Object>> shown = (List<Map<String, Object>>) view.get("postFunctions");
            assertEquals(6, shown.size());
            assertEquals("ASSIGN_TO_REPORTER", shown.get(2).get("kind"));
            assertTrue(preview.getWarnings().toString(), preview.getWarnings().stream().noneMatch(w -> w.startsWith("Removing post-functions")));
        }
    }

    // ---- GH-37: copy_existing ------------------------------------------------------------------------------------------

    private static WorkflowConfigurationFixture copyWorld(String mode) {
        WorkflowConfigurationFixture f = new WorkflowConfigurationFixture();
        f.putWorkflow("W", copyWorkflow(), !mode.equals("inactive"));
        if (mode.equals("draft")) f.drafts.put("W", WorkflowConfigurationFixture.copy(f.main.get("W")));
        return f;
    }

    private static PostFunction copy(WorkflowConfigurationFixture f, String mode, int from, int position, Map<String, String> overrides) {
        String fingerprint = f.postFunction("W", WorkflowConfigurationFixture.version(mode), from, position).getFingerprint();
        return copyWith(from, position, fingerprint, overrides);
    }

    private static PostFunction copyWith(Integer from, Integer position, String fingerprint, Map<String, String> overrides) {
        List<ConfigureWorkflowRequest.ArgOverride> list = null;
        if (overrides != null) {
            list = new ArrayList<ConfigureWorkflowRequest.ArgOverride>();
            for (Map.Entry<String, String> e : overrides.entrySet()) list.add(new ConfigureWorkflowRequest.ArgOverride(e.getKey(), e.getValue()));
        }
        return new PostFunction("copy_existing", new PostFunctionParameters(null, null, from, position, fingerprint, list));
    }

    private static Map<String, String> argsOf(WorkflowDescriptor d, int actionId, int index) {
        Map<String, String> args = new LinkedHashMap<String, String>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) DescriptorFacts.postFunctions(action(d, actionId).getUnconditionalResult()).get(index).getArgs()).entrySet())
            args.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
        return args;
    }

    @Test
    public void theScriptFunctionIsCopiedToThreeTransitionsBeforeTheHistoryWithTheReplacedArgumentOnly() throws Exception {
        for (String mode : MODES) {
            try (WorkflowConfigurationFixture f = copyWorld(mode)) {
                WorkflowDescriptor source = sourceOf(f, mode);
                Map<String, String> original = argsOf(source, 31, 1);
                Map<Integer, String> untouched = others(source, 32);
                untouched.keySet().removeAll(List.of(33, 34));
                Map<String, String> overrides = Map.of("field", "customfield_10220");
                ConfigureWorkflowResponse preview = f.preview(in(f, mode,
                        rule(32, copy(f, mode, 31, 2, overrides)), rule(33, copy(f, mode, 31, 2, overrides)), rule(34, copy(f, mode, 31, 2, null))));
                assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
                List<String> added = lines(preview, "ADD_POST_FUNCTION: ");
                String head = " copy_existing GroovyFunctionPlugin CustomScriptFunction copied from 31 position 2 at position 2, right before GenerateChangeHistoryFunction";
                assertEquals(added.toString(), List.of("ADD_POST_FUNCTION: 32" + head + "; argOverrides field 'customfield_11900' -> 'customfield_10220'",
                        "ADD_POST_FUNCTION: 33" + head + "; argOverrides field 'customfield_11900' -> 'customfield_10220'",
                        "ADD_POST_FUNCTION: 34" + head), added);
                assertNoScript(preview);
                assertEquals(3, preview.getWarnings().stream().filter(w -> w.contains("the copied post-function GroovyFunctionPlugin runs on every execution of the transition, as on transition 31")).count());
                ConfigureWorkflowResponse done = f.apply(preview);
                assertEquals(done.getMessage(), applied(mode), done.getStatus());

                WorkflowDescriptor saved = savedOf(f, mode);
                Set<String> ids = new HashSet<String>();
                ids.add(original.get("FIELD_FUNCTION_ID"));
                for (int id : new int[]{32, 33, 34}) {
                    assertEquals(Arrays.asList(STATUS_CLASS, SR_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(action(saved, id)));
                    Map<String, String> copied = argsOf(saved, id, 1);
                    assertTrue("a new function id", ids.add(copied.remove("FIELD_FUNCTION_ID")));
                    Map<String, String> expected = new LinkedHashMap<String, String>(original);
                    expected.remove("FIELD_FUNCTION_ID");
                    if (id != 34) expected.put("field", "customfield_10220");
                    assertEquals(expected, copied);
                    assertEquals("class", DescriptorFacts.postFunctions(action(saved, id).getUnconditionalResult()).get(1).getType());
                    assertTransitionViewEqualsTheReader(preview, f, mode, id);
                }
                assertEquals("the source is as it was", DescriptorFacts.xml(action(source, 31)), DescriptorFacts.xml(action(saved, 31)));
                Map<Integer, String> after = others(saved, 32);
                after.keySet().removeAll(List.of(33, 34));
                assertEquals(untouched, after);
                assertRoundTrip(saved);
            }
        }
    }

    private static void assertNoScript(ConfigureWorkflowResponse response) {
        String all = String.valueOf(response.getDiff()) + response.getWarnings() + response.getMessage() + response.getTransitions();
        assertFalse("the script text is never shown: " + all, all.contains("TOP-SECRET-BODY"));
    }

    @Test
    public void theValueOfASensitiveArgumentIsNeverShown() {
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            ConfigureWorkflowResponse preview = f.preview(request(f, rule(32, copy(f, "inactive", 21, 2, Map.of("apiToken", "new-token-2")))));
            assertEquals(preview.getMessage(), "VALIDATION_ERROR", preview.getErrorCode());
            assertNull(preview.getPlanId());
            assertTrue(preview.getMessage(), preview.getMessage().contains("apiToken"));
            String all = String.valueOf(preview.getDiff()) + preview.getWarnings() + preview.getMessage();
            assertFalse(all, all.contains("old-token-1") || all.contains("new-token-2"));
            assertNoScript(preview);
            ConfigureWorkflowResponse refused = f.preview(request(f, rule(32, copy(f, "inactive", 21, 2, Map.of("nope", "x")))));
            assertEquals("VALIDATION_ERROR", refused.getErrorCode());
            assertNoScript(refused);
            assertFalse(refused.getMessage(), refused.getMessage().contains("old-token-1"));
            for (String key : new String[]{"FIELD_ADDITIONAL_SCRIPT", "field_additional_script", "myScriptBody", "Field_Condition"}) {
                ConfigureWorkflowResponse code = f.preview(request(f, rule(32, copy(f, "inactive", 21, 2, Map.of(key, "NEW-CODE")))));
                assertEquals(key, "VALIDATION_ERROR", code.getErrorCode());
                assertTrue(code.getMessage(), code.getMessage().contains(key));
                String shown = code.getMessage() + code.getDiff() + code.getWarnings();
                assertFalse(shown, shown.contains("TOP-SECRET") || shown.contains("NEW-CODE"));
            }
            ConfigureWorkflowResponse plain = f.preview(request(f, rule(32, copy(f, "inactive", 21, 2, Map.of("field", "customfield_10220")))));
            assertEquals(plain.getMessage(), "WOULD_CHANGE", plain.getStatus());
            String shown = String.valueOf(plain.getDiff()) + plain.getWarnings();
            assertFalse(shown, shown.contains("TOP-SECRET"));
        }
    }

    @Test
    public void aScriptFileSourceShowsItsPathAndNeverAScriptBody() {
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            ConfigureWorkflowResponse preview = f.preview(request(f, rule(32, copy(f, "inactive", 20, 2, null))));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertEquals(preview.getDiff().toString(), 1, lines(preview, "ADD_POST_FUNCTION: 32 copy_existing GroovyFunctionPlugin CustomScriptFunction script ru/m1440/global/postfunctions/assigne_from_field.groovy copied from 20 position 2 at position 2").size());
        }
    }

    @Test
    public void aWrongAddressOfTheSourceIsRefusedWithoutAPlan() {
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            String right = f.postFunction("W", "ACTIVE", 31, 2).getFingerprint();
            String other = "a".repeat(64);
            refused(f, request(f, rule(32, copyWith(31, 2, other, null))), "VALIDATION_ERROR", "not the one that was read", "get_workflow_postfunctions");
            refused(f, request(f, rule(32, copyWith(31, 3, right, null))), "VALIDATION_ERROR", "not the one that was read");
            refused(f, request(f, rule(32, copyWith(31, 0, right, null))), "VALIDATION_ERROR", "outside 1..5");
            refused(f, request(f, rule(32, copyWith(31, 6, right, null))), "VALIDATION_ERROR", "outside 1..5");
            refused(f, request(f, rule(32, copyWith(31, 2, right.toUpperCase(), null))), "VALIDATION_ERROR", "64 lowercase hex");
            refused(f, request(f, rule(32, copyWith(31, 2, "not-hex", null))), "VALIDATION_ERROR", "64 lowercase hex");
            refused(f, request(f, rule(32, copyWith(999, 2, right, null))), "UNKNOWN_TRANSITION", "999");
        }
    }

    @Test
    public void onlyAPlainScriptFunctionOfALocalOrGlobalTransitionIsASource() {
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            String zeros = "0".repeat(64);
            refused(f, request(f, rule(32, copyWith(41, 1, zeros, null))), "UNSUPPORTED_DESCRIPTOR", "common");
            refused(f, request(f, rule(32, copyWith(1, 1, zeros, null))), "UNSUPPORTED_DESCRIPTOR", "initial");
            refused(f, request(f, rule(32, copyWith(14, 2, zeros, null))), "UNSUPPORTED_DESCRIPTOR", "conditional");
            refused(f, request(f, rule(32, copy(f, "inactive", 31, 1, null))), "UNSUPPORTED_DESCRIPTOR", "UpdateIssueStatusFunction");
            refused(f, request(f, rule(32, copy(f, "inactive", 11, 2, null))), "VALIDATION_ERROR", "resolution");
            refused(f, request(f, rule(32, copy(f, "inactive", 10, 2, null))), "VALIDATION_ERROR", "assign_to_reporter");
            refused(f, request(f, rule(32, copy(f, "inactive", 10, 3, null))), "VALIDATION_ERROR", "update_issue_field");
            refused(f, request(f, rule(41, copy(f, "inactive", 31, 2, null))), "UNSUPPORTED_DESCRIPTOR");
        }
    }

    @Test
    public void argOverridesChangeOnlyExistingArgumentsThatAreNotTheScriptOrItsIdentity() {
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            refused(f, request(f, rule(32, copy(f, "inactive", 31, 2, Map.of("field", "x", "nope", "y")))), "VALIDATION_ERROR", "nope", "field");
            for (String key : new String[]{"class.name", "canned-script", "FIELD_FUNCTION_ID", "FIELD_NOTES", "FIELD_SCRIPT_FILE_OR_SCRIPT", "full.module.key", "scriptPath", "FIELD_ADDITIONAL_SCRIPT", "field_additional_script", "myScriptBody"}) {
                refused(f, request(f, rule(32, copy(f, "inactive", 31, 2, Map.of(key, "x")))), "VALIDATION_ERROR", key);
            }
            refused(f, request(f, rule(32, copy(f, "inactive", 31, 2, Map.of("field", "x".repeat(1001))))), "VALIDATION_ERROR", "1000");
            refused(f, request(f, rule(32, copy(f, "inactive", 31, 2, Map.of("field", "bad\u0001text")))), "VALIDATION_ERROR", "XML");
            String right = f.postFunction("W", "ACTIVE", 31, 2).getFingerprint();
            List<ConfigureWorkflowRequest.ArgOverride> twice = List.of(new ConfigureWorkflowRequest.ArgOverride("field", "a"), new ConfigureWorkflowRequest.ArgOverride("field", "b"));
            refused(f, request(f, rule(32, new PostFunction("copy_existing", new PostFunctionParameters(null, null, 31, 2, right, twice)))), "VALIDATION_ERROR", "more than once", "field");
            List<ConfigureWorkflowRequest.ArgOverride> empty = List.of(new ConfigureWorkflowRequest.ArgOverride("", "a"));
            refused(f, request(f, rule(32, new PostFunction("copy_existing", new PostFunctionParameters(null, null, 31, 2, right, empty)))), "VALIDATION_ERROR", "nonempty key");
        }
    }

    @Test
    public void aChangeOfTheSourceAfterThePreviewIsStaleAndAPreviewWithTheOldFingerprintIsRefused() {
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            PostFunction copy = copy(f, "inactive", 31, 2, Map.of("field", "customfield_10220"));
            ConfigureWorkflowResponse preview = f.preview(request(f, rule(32, copy)));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            f.mutateWorkflowSource("W", d -> DescriptorFacts.postFunctions(action(d, 31).getUnconditionalResult()).get(1).getArgs().put("field", "customfield_77777"));
            ConfigureWorkflowResponse result = f.apply(preview);
            assertEquals(result.getMessage(), "PREVIEW_STALE", result.getErrorCode());
            assertTrue(f.nativeCalls.isEmpty());
            refused(f, request(f, rule(32, copy)), "VALIDATION_ERROR", "not the one that was read");
        }
    }

    @Test
    public void aCopyThatAlreadyStandsIsNotDuplicatedAndARearrangementIsRefused() {
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            ConfigureWorkflowResponse same = f.preview(request(f, rule(31, copy(f, "inactive", 31, 2, null))));
            assertEquals(same.getMessage(), "UNCHANGED", same.getStatus());
            assertNull(same.getPlanId());

            saved(f, request(f, rule(32, copy(f, "inactive", 31, 2, null))));
            ConfigureWorkflowResponse again = f.preview(request(f, rule(32, copy(f, "inactive", 31, 2, null))));
            assertEquals(again.getMessage(), "UNCHANGED", again.getStatus());
            assertNull(again.getPlanId());
            ConfigureWorkflowResponse mixed = f.preview(request(f, rule(32, copy(f, "inactive", 31, 2, null), REPORTER_FN)));
            assertEquals(mixed.getMessage(), "WOULD_CHANGE", mixed.getStatus());
            assertEquals(mixed.getDiff().toString(), 1, lines(mixed, "UNCHANGED_POST_FUNCTION: 32 copy_existing GroovyFunctionPlugin CustomScriptFunction copied from 31 position 2").size());
            assertEquals(1, lines(mixed, "ADD_POST_FUNCTION: 32 assign_to_reporter").size());
            assertEquals("the copy is not added a second time", 5, classes(action(f.main.get("W"), 32)).size());

            ConfigureWorkflowRequest.RemovePostFunction removal = f.removePostFunction("W", "ACTIVE", 32, 2);
            refused(f, request(f, replacing(32, List.of(removal), copy(f, "inactive", 31, 2, null))), "VALIDATION_ERROR", "rearrangement");
        }
    }

    @Test
    public void twoCopiesOfOneSourceWithDifferentOverridesGetDifferentIdsAndAnIdClashIsRefused() {
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            saved(f, request(f, rule(32, copy(f, "inactive", 31, 2, Map.of("field", "customfield_1")), copy(f, "inactive", 31, 2, Map.of("field", "customfield_2")))));
            Map<String, String> first = argsOf(f.main.get("W"), 32, 1), second = argsOf(f.main.get("W"), 32, 2);
            assertEquals(Arrays.asList(STATUS_CLASS, SR_CLASS, SR_CLASS, HISTORY_CLASS, REINDEX_CLASS, EVENT_CLASS), classes(action(f.main.get("W"), 32)));
            assertEquals("customfield_1", first.get("field"));
            assertEquals("customfield_2", second.get("field"));
            assertTrue(first.get("FIELD_FUNCTION_ID") + " vs " + second.get("FIELD_FUNCTION_ID"), !first.get("FIELD_FUNCTION_ID").equals(second.get("FIELD_FUNCTION_ID")));
            // a third one in a separate plan, and the same request again is not duplicated
            saved(f, request(f, rule(32, copy(f, "inactive", 31, 2, Map.of("field", "customfield_3")))));
            assertEquals(3, classes(action(f.main.get("W"), 32)).stream().filter(SR_CLASS::equals).count());
            ConfigureWorkflowResponse again = f.preview(request(f, rule(32, copy(f, "inactive", 31, 2, Map.of("field", "customfield_3")))));
            assertEquals(again.getMessage(), "UNCHANGED", again.getStatus());
            // the same id with another argument: not equal, so not UNCHANGED, and the id is taken
            f.mutateWorkflowSource("W", d -> DescriptorFacts.postFunctions(action(d, 32).getUnconditionalResult()).get(1).getArgs().put("field", "customfield_other"));
            refused(f, request(f, rule(32, copy(f, "inactive", 31, 2, Map.of("field", "customfield_1")))), "VALIDATION_ERROR", "function id");
        }
    }

    @Test
    public void theShapeOfTheRequestIsChecked() {
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            String right = f.postFunction("W", "ACTIVE", 31, 2).getFingerprint();
            refused(f, request(f, rule(32, copyWith(null, 2, right, null))), "VALIDATION_ERROR", "fromActionId");
            refused(f, request(f, rule(32, copyWith(31, null, right, null))), "VALIDATION_ERROR", "position");
            refused(f, request(f, rule(32, copyWith(31, 2, null, null))), "VALIDATION_ERROR", "expectedFingerprint");
            refused(f, request(f, rule(32, new PostFunction("copy_existing", null))), "VALIDATION_ERROR", "fromActionId");
            refused(f, request(f, rule(32, new PostFunction("copy_existing", new PostFunctionParameters("priority", "3", 31, 2, right, null)))), "VALIDATION_ERROR", "fieldId");
            refused(f, request(f, rule(32, new PostFunction("assign_to_reporter", new PostFunctionParameters(null, null, 31, null, null, null)))), "VALIDATION_ERROR", "copy_existing");
            refused(f, request(f, rule(32, new PostFunction("update_issue_field", new PostFunctionParameters("priority", "3", null, null, null, List.of(new ConfigureWorkflowRequest.ArgOverride("field", "x")))))), "VALIDATION_ERROR", "copy_existing");
            when(f.gate.status()).thenReturn(new ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus(false, false, null, false, "not installed"));
            refused(f, request(f, rule(32, copyWith(31, 2, right, null))), "SCRIPTRUNNER_UNAVAILABLE", "not installed");
        }
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            refused(f, new ConfigureWorkflowRequest(true, f.createGraph("Fresh"), null, null, List.of(new TransitionRule("start", null, null, null, null, null,
                    null, null, null, List.of(copyWith(31, 2, "0".repeat(64), null)))), null), "VALIDATION_ERROR", "existing");
        }
    }

    // ---- GH-68: the argOverrides white list and the full preview ----------------------------------------------------

    private static WorkflowConfigurationFixture copyWorldWith(String reopenFunction) {
        WorkflowConfigurationFixture f = new WorkflowConfigurationFixture();
        f.putWorkflow("W", copyWorkflow(reopenFunction), false);
        return f;
    }

    private static com.opensymphony.workflow.loader.FunctionDescriptor reopenFunction(WorkflowDescriptor d) {
        return DescriptorFacts.postFunctions(action(d, 31).getUnconditionalResult()).get(1);
    }

    private static ConfigureWorkflowResponse overriding(WorkflowConfigurationFixture f, Map<String, String> overrides) {
        return f.preview(request(f, rule(32, copy(f, "inactive", 31, 2, overrides))));
    }

    private static String refusal(WorkflowConfigurationFixture f, Map<String, String> overrides, String... mentions) {
        ConfigureWorkflowResponse result = overriding(f, overrides);
        assertEquals(result.getMessage(), "VALIDATION_ERROR", result.getErrorCode());
        assertNull(result.getPlanId());
        assertTrue("nothing is written", f.nativeCalls.isEmpty());
        for (String text : mentions) assertTrue(text + " in: " + result.getMessage(), result.getMessage().contains(text));
        return result.getMessage();
    }

    private static String scriptFunction(String... extra) {
        List<String> args = new ArrayList<String>(List.of("FIELD_FUNCTION_ID", SR_ID, "FIELD_SCRIPT_FILE_OR_SCRIPT", "TOP-SECRET-BODY"));
        args.addAll(Arrays.asList(extra));
        return EditFixtures.fn(SR_CLASS, args.toArray(new String[0]));
    }

    @Test
    public void argumentsOfAFunctionOutsideTheWhiteListAreNeverReplaced() {
        record Source(String xml, Consumer<com.opensymphony.workflow.loader.FunctionDescriptor> change, String key, String reason) { }
        Consumer<com.opensymphony.workflow.loader.FunctionDescriptor> keep = x -> { };
        List<Source> sources = List.of(
                new Source(EditFixtures.ACME, keep, "channel", "com.acme.jira.NotifyFunction"),
                new Source(UPDATE_EXTRA, keep, "field.value", PostFunctionDescriptors.UPDATE_CLASS),
                new Source(scriptFunction("canned-script", "com.acme.OtherScript", "field", "customfield_11900"), keep, "field", "'com.acme.OtherScript'"),
                new Source(scriptFunction("field", "customfield_11900"), keep, "field", "no canned-script"),
                new Source(scriptFunction("canned-script", "", "field", "customfield_11900"), keep, "field", "no canned-script"),
                new Source(SR_INLINE, x -> x.setType("spring"), "field", "type 'spring'"),
                new Source(EditFixtures.ACME, x -> x.setType("spring"), "channel", "type 'spring'"),
                new Source(SR_INLINE, x -> x.getArgs().remove("class.name"), "field", "no class.name"));
        for (Source source : sources) {
            try (WorkflowConfigurationFixture f = copyWorldWith(source.xml())) {
                f.mutateWorkflowSource("W", d -> source.change().accept(reopenFunction(d)));
                String message = refusal(f, Map.of(source.key(), "NEW-VALUE"), "'" + source.key() + "'", source.reason(), "without argOverrides");
                for (String value : new String[]{"NEW-VALUE", "customfield_11900", "TOP-SECRET", "ops"}) assertFalse(message, message.contains(value));
            }
        }
    }

    @Test
    public void aFunctionOutsideTheWhiteListIsStillCopiedWithoutOverrides() {
        for (Map<String, String> none : Arrays.asList(null, Map.<String, String>of())) {
            try (WorkflowConfigurationFixture f = copyWorldWith(EditFixtures.ACME)) {
                Map<String, String> source = argsOf(f.main.get("W"), 31, 1);
                saved(f, request(f, rule(32, copy(f, "inactive", 31, 2, none))));
                assertEquals(source, argsOf(f.main.get("W"), 32, 1));
            }
        }
    }

    @Test
    public void onlyTheFieldArgumentOfTheScriptFunctionIsReplacedAndTheFirstViolationIsReported() {
        try (WorkflowConfigurationFixture f = copyWorldWith(scriptFunction("canned-script", SR_CANNED, "field", "customfield_11900", "mode", "strict"))) {
            for (String key : new String[]{"mode", "Field", "class.name", "canned-script", "FIELD_NOTES", "nope"}) {
                String message = refusal(f, Map.of(key, "NEW-VALUE"), "'" + key + "'", "can be replaced: field.");
                for (String value : new String[]{"NEW-VALUE", "strict", "customfield_11900", "TOP-SECRET"}) assertFalse(message, message.contains(value));
            }
            refusal(f, Map.of("zzz", "x", "mode", "y"), "'mode'");
            refusal(f, Map.of("field", "x".repeat(1001), "zzz", "x"), "'zzz'");
        }
        try (WorkflowConfigurationFixture f = copyWorldWith(scriptFunction("canned-script", SR_CANNED))) {
            refusal(f, Map.of("field", "NEW-VALUE"), "'field' is not an argument of the source", "can be replaced: none.");
        }
        try (WorkflowConfigurationFixture f = copyWorldWith(EditFixtures.ACME)) {
            refusal(f, Map.of("zzz", "x", "channel", "y"), "'channel'", "com.acme.jira.NotifyFunction");
            String right = f.postFunction("W", "ACTIVE", 31, 2).getFingerprint();
            List<ConfigureWorkflowRequest.ArgOverride> twice = List.of(new ConfigureWorkflowRequest.ArgOverride("channel", "a"), new ConfigureWorkflowRequest.ArgOverride("channel", "b"));
            refused(f, request(f, rule(32, new PostFunction("copy_existing", new PostFunctionParameters(null, null, 31, 2, right, twice)))), "VALIDATION_ERROR", "more than once");
        }
    }

    @Test
    public void anOverrideKeyOfTheRequestIsEscapedAndCutInEveryRefusal() {
        // The surrogate pair straddles the limit of 100 characters, so it is left out as a whole.
        Map<String, String> shown = Map.of("a\n'b", "'a\\n\\'b'",
                "k".repeat(99) + "\uD83D\uDE00" + "t".repeat(5000), "'" + "k".repeat(99) + "\u2026'",
                "k".repeat(101), "'" + "k".repeat(100) + "\u2026'");
        for (Map.Entry<String, String> key : shown.entrySet()) {
            for (String xml : new String[]{EditFixtures.ACME, scriptFunction("canned-script", SR_CANNED, "field", "customfield_11900")}) {
                try (WorkflowConfigurationFixture f = copyWorldWith(xml)) {
                    String message = refusal(f, Map.of(key.getKey(), "NEW-VALUE"), "cannot replace " + key.getValue());
                    assertFalse(message, message.contains("\n"));
                    String right = f.postFunction("W", "ACTIVE", 31, 2).getFingerprint();
                    List<ConfigureWorkflowRequest.ArgOverride> twice = List.of(new ConfigureWorkflowRequest.ArgOverride(key.getKey(), "a"),
                            new ConfigureWorkflowRequest.ArgOverride(key.getKey(), "b"));
                    refused(f, request(f, rule(32, new PostFunction("copy_existing", new PostFunctionParameters(null, null, 31, 2, right, twice)))),
                            "VALIDATION_ERROR", "argOverrides key " + key.getValue() + " is listed more than once");
                }
            }
        }
    }

    private static final String COPY_HEAD = "ADD_POST_FUNCTION: 32 copy_existing GroovyFunctionPlugin CustomScriptFunction copied from 31 position 2 at position 2, right before GenerateChangeHistoryFunction";

    @Test
    public void theOldAndTheNewValueOfAnOverrideAreShownInFull() {
        String old = "customfield_" + "1".repeat(100), next = "n".repeat(999) + "Z";
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            f.mutateWorkflowSource("W", d -> reopenFunction(d).getArgs().put("field", old));
            ConfigureWorkflowResponse preview = overriding(f, Map.of("field", next));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertEquals(List.of(COPY_HEAD + "; argOverrides field '" + old + "' -> '" + next + "'"), lines(preview, "ADD_POST_FUNCTION: "));
        }
    }

    @Test
    public void aCarriageReturnThatTheDescriptorCannotKeepGivesNoPlan() {
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            ConfigureWorkflowResponse preview = overriding(f, Map.of("field", "a\rb"));
            assertEquals(preview.getMessage(), "FAILED", preview.getStatus());
            assertTrue(preview.getMessage(), preview.getMessage().contains("Jira round-trip changes the final descriptor"));
            assertNull(preview.getPlanId());
            assertTrue("nothing is written", f.nativeCalls.isEmpty());
        }
    }

    @Test
    public void nothingOfAnOverrideIsHiddenInThePreviewAndTheRawValueIsWritten() {
        String next = "a\nbc\td\\e'f\u202eg\u200bh\u00a0i\udb40\udc01j ы";
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            f.mutateWorkflowSource("W", d -> reopenFunction(d).getArgs().put("field", "o'ld\\x"));
            ConfigureWorkflowResponse preview = overriding(f, Map.of("field", next));
            assertEquals(preview.getMessage(), "WOULD_CHANGE", preview.getStatus());
            assertEquals(List.of(COPY_HEAD + "; argOverrides field 'o\\'ld\\\\x' -> 'a\\nbc\\td\\\\e\\'f\\u202eg\\u200bh\\u00a0i\\udb40\\udc01j ы'"),
                    lines(preview, "ADD_POST_FUNCTION: "));
            ConfigureWorkflowResponse done = f.apply(preview);
            assertEquals(done.getMessage(), "UPDATED_INACTIVE", done.getStatus());
            assertEquals(next, argsOf(f.main.get("W"), 32, 1).get("field"));
        }
        try (WorkflowConfigurationFixture f = copyWorld("inactive")) {
            String message = refusal(f, Map.of("field", "x secret=\"evil()\""), "'field'");
            assertFalse(message, message.contains("evil"));
        }
    }
}
