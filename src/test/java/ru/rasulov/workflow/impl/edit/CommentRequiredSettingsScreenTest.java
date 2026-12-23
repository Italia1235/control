package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.workflow.WorkflowUtil;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Test;
import ru.rasulov.common.impl.settings.ControlSettingsService;
import ru.rasulov.workflow.api.dto.StatusDefinition;
import ru.rasulov.workflow.api.dto.TransitionDefinition;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.*;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowResponse;
import ru.rasulov.workflow.api.dto.configure.WorkflowDefinition;
import ru.rasulov.workflow.api.dto.edit.ScreenPatch;
import ru.rasulov.workflow.api.dto.edit.WorkflowChange;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static ru.rasulov.workflow.impl.edit.EditFixtures.DTD;
import static ru.rasulov.workflow.impl.edit.EditFixtures.HISTORY;
import static ru.rasulov.workflow.impl.edit.EditFixtures.REINDEX;
import static ru.rasulov.workflow.impl.edit.EditFixtures.STATUS;

/** Behavioural tests for GH-66: automatic substitution of Control's comment_required screen setting. */
public class CommentRequiredSettingsScreenTest {

    private static final String WF = "CommentSettingsWf";

    /**
     * Workflow with transitions:
     * 11 Start (no screen, no view, no validators)
     * 12 NoView (meta screen 50, NO view="fieldscreen")
     * 13 DeletedScreen (meta screen 999 which does not exist, view="fieldscreen")
     * 14 Usable (meta screen 50, view="fieldscreen")
     * 15 ExistingCommentNoScreen (already has captured comment_required validator, NO screen)
     * 16 PlainSecond (no screen, no view, no validators)
     */
    private static WorkflowDescriptor testWorkflow() {
        String capturedComment = "<validator name=\"\" type=\"class\">"
                + "<arg name=\"FIELD_FUNCTION_ID\">existing-comment-id</arg>"
                + "<arg name=\"canned-script\">" + CommentRequiredDescriptor.CANNED_SCRIPT + "</arg>"
                + "<arg name=\"class.name\">" + RequiredFieldsDescriptor.CLASS_NAME + "</arg></validator>";
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + DTD + "\n<workflow>"
                + "<meta name=\"jira.description\">GH-66 test</meta>"
                + "<initial-actions><action id=\"1\" name=\"Create\"><results>"
                + "<unconditional-result old-status=\"null\" status=\"open\" step=\"1\"><post-functions>"
                + EditFixtures.fn("com.atlassian.jira.workflow.function.issue.IssueCreateFunction") + REINDEX
                + "</post-functions></unconditional-result></results></action></initial-actions>"
                + "<steps>"
                + "<step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + actionXml(11, "Start", 2, "", "", "")
                + actionXml(12, "NoView", 2, "", "<meta name=\"jira.fieldscreen.id\">50</meta>", "")
                + actionXml(13, "DeletedScreen", 2, " view=\"fieldscreen\"", "<meta name=\"jira.fieldscreen.id\">999</meta>", "")
                + actionXml(14, "Usable", 2, " view=\"fieldscreen\"", "<meta name=\"jira.fieldscreen.id\">50</meta>", "")
                + actionXml(15, "ExistingCommentNoScreen", 2, "", "", capturedComment)
                + actionXml(16, "PlainSecond", 2, "", "", "")
                + "</actions></step>"
                + "<step id=\"2\" name=\"In Progress\"><meta name=\"jira.status.id\">2</meta></step>"
                + "</steps></workflow>";
        try {
            return WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String actionXml(int id, String name, int target, String viewAttr, String meta, String validators) {
        return "<action id=\"" + id + "\" name=\"" + name + "\"" + viewAttr + ">" + meta
                + (validators.isEmpty() ? "" : "<validators>" + validators + "</validators>")
                + "<results><unconditional-result old-status=\"Open\" status=\"In Progress\" step=\"" + target + "\">"
                + "<post-functions>" + STATUS + HISTORY + REINDEX + "</post-functions>"
                + "</unconditional-result></results></action>";
    }

    private static TransitionRule commentRule(int actionId, ScreenChoice screen) {
        return new TransitionRule(null, actionId, screen, null, null, null, null,
                List.of(new Validator("comment_required", null)), null, null);
    }

    private static Map<String, Object> transitionById(ConfigureWorkflowResponse response, int actionId) {
        return response.getTransitions().stream()
                .filter(t -> Integer.valueOf(actionId).equals(t.get("actionId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing transition " + actionId + " in " + response.getTransitions()));
    }

    private static void assertSucceeded(ConfigureWorkflowResponse res) {
        assertNull("Expected no errorCode, got " + res.getErrorCode() + ": " + res.getMessage(), res.getErrorCode());
        assertFalse("Expected non-FAILED status, got " + res.getMessage(), "FAILED".equals(res.getStatus()));
    }

    // --- AC-3: Substitution in preview ---

    @Test
    public void previewSubstitutesConfiguredScreenWhenScreenOmittedOrKeep() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(50, "Existing Screen", List.of("assignee"));
            f.screen(200, "Instance Comment Screen", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            for (ScreenChoice choice : new ScreenChoice[] {null, new ScreenChoice("KEEP", null, null, null)}) {
                ConfigureWorkflowResponse res = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(11, choice))));
                assertSucceeded(res);
                assertEquals("WOULD_CHANGE", res.getStatus());
                assertNotNull(res.getPlanId());

                Map<String, Object> tr = transitionById(res, 11);
                assertEquals("200", tr.get("screenId"));
                assertEquals("Instance Comment Screen", tr.get("screenName"));
                assertEquals("fieldscreen", tr.get("view"));
                assertEquals("SETTINGS", tr.get("screenSource"));

                assertTrue("Expected SET_SCREEN in diff: " + res.getDiff(),
                        res.getDiff().stream().anyMatch(d -> d.startsWith("SET_SCREEN: transition 11 ") && d.contains("-> 200")));
                assertTrue("Expected ADD_VALIDATOR in diff: " + res.getDiff(),
                        res.getDiff().contains("ADD_VALIDATOR: 11 comment_required"));
                assertTrue("Expected settings warning in warnings: " + res.getWarnings(),
                        res.getWarnings().stream().anyMatch(w -> w.contains("Control settings") && w.contains("200")));
                assertTrue("No SCREEN object should be created: " + res.getObjects(),
                        res.getObjects().stream().noneMatch(o -> "SCREEN".equals(o.get("kind"))));
            }
        }
    }

    @Test
    public void previewSubstitutesConfiguredScreenOnCreateWorkflow() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(200, "Instance Comment Screen", List.of());
            f.setCommentRequiredScreen("200");

            ConfigureWorkflowRequest req = new ConfigureWorkflowRequest(true, f.createGraph("BrandNew"), null, null,
                    List.of(new TransitionRule("start", null, null, null, null, null, null,
                            List.of(new Validator("comment_required", null)), null, null)),
                    null);
            ConfigureWorkflowResponse res = f.preview(req);
            assertSucceeded(res);
            assertEquals("WOULD_CREATE", res.getStatus());
            assertNotNull(res.getPlanId());

            Map<String, Object> tr = transitionById(res, 11);
            assertEquals("200", tr.get("screenId"));
            assertEquals("Instance Comment Screen", tr.get("screenName"));
            assertEquals("fieldscreen", tr.get("view"));
            assertEquals("SETTINGS", tr.get("screenSource"));
            assertTrue(res.getObjects().stream().noneMatch(o -> "SCREEN".equals(o.get("kind"))));
        }
    }

    @Test
    public void previewSubstitutesConfiguredScreenWhenViewMissingOrMetaScreenDeleted() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(50, "Existing Screen", List.of());
            f.screen(200, "Instance Comment Screen", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            // Action 12 has screen 50 in meta but NO view="fieldscreen"
            ConfigureWorkflowResponse noView = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(12, null))));
            assertSucceeded(noView);
            assertEquals("WOULD_CHANGE", noView.getStatus());
            Map<String, Object> tr12 = transitionById(noView, 12);
            assertEquals("200", tr12.get("screenId"));
            assertEquals("fieldscreen", tr12.get("view"));
            assertEquals("SETTINGS", tr12.get("screenSource"));

            // Action 13 has view="fieldscreen" but screen 999 does not exist
            ConfigureWorkflowResponse deleted = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(13, null))));
            assertSucceeded(deleted);
            assertEquals("WOULD_CHANGE", deleted.getStatus());
            Map<String, Object> tr13 = transitionById(deleted, 13);
            assertEquals("200", tr13.get("screenId"));
            assertEquals("fieldscreen", tr13.get("view"));
            assertEquals("SETTINGS", tr13.get("screenSource"));
        }
    }

    @Test
    public void previewSubstitutesForMultipleTransitionsAndEvaluatesRequiredFieldsAgainstSubstitutedScreen() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(200, "Comment Only", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            TransitionRule rule11 = new TransitionRule(null, 11, null, null, null, null, null,
                    List.of(new Validator("comment_required", null),
                            new Validator("required_fields", new Parameters(List.of("assignee"), null, null, null, null, null, null))),
                    null, null);
            TransitionRule rule16 = commentRule(16, null);

            ConfigureWorkflowResponse res = f.preview(f.existing(WF, "ACTIVE", List.of(rule11, rule16)));
            assertSucceeded(res);
            assertEquals("SETTINGS", transitionById(res, 11).get("screenSource"));
            assertEquals("SETTINGS", transitionById(res, 16).get("screenSource"));
            assertEquals("200", transitionById(res, 11).get("screenId"));
            assertEquals("200", transitionById(res, 16).get("screenId"));
            assertTrue("Expected missing required field warning evaluated against substituted screen 200: " + res.getWarnings(),
                    res.getWarnings().stream().anyMatch(w -> w.contains("Transition 11") && w.contains("'assignee'")));
        }
    }

    @Test
    public void previewUsesSingleSettingSnapshotAcrossMultipleTransitionsAndApplyDetectsChange() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(200, "Screen A", List.of());
            f.screen(201, "Screen B", List.of());
            f.putWorkflow(WF, testWorkflow(), false);

            AtomicInteger reads = new AtomicInteger();
            when(f.pluginSettings.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY))
                    .thenAnswer(inv -> reads.incrementAndGet() == 1 ? "200" : "201");

            ConfigureWorkflowRequest req = f.existing(WF, "ACTIVE", List.of(commentRule(11, null), commentRule(16, null)));
            ConfigureWorkflowResponse preview = f.preview(req);
            assertSucceeded(preview);
            assertEquals("200", transitionById(preview, 11).get("screenId"));
            assertEquals("SETTINGS", transitionById(preview, 11).get("screenSource"));
            assertEquals("200", transitionById(preview, 16).get("screenId"));
            assertEquals("SETTINGS", transitionById(preview, 16).get("screenSource"));
            assertEquals("Setting must be read once per preview", 1, reads.get());

            ConfigureWorkflowResponse applied = f.apply(preview);
            assertEquals("FAILED", applied.getStatus());
            assertEquals("PREVIEW_STALE", applied.getErrorCode());
            assertTrue("No native writes on PREVIEW_STALE", f.nativeCalls.isEmpty());

            // Fresh dependency check during plan.check() also detects subsequent setting change
            reads.set(0);
            WorkflowConfigurationPlan plan = f.planner.plan(req, f.journalFixture.guard.requireAdministrator());
            try {
                plan.check();
                fail("Expected StateChanged when setting changes before plan.check()");
            } catch (WorkflowConfigurationPlan.StateChanged expected) {
                assertTrue(expected.getMessage().contains(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));
            }
        }
    }

    // --- AC-4: Priorities and failures ---

    @Test
    public void emptySettingKeepsOriginalTransitionScreenMissingMessage() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.putWorkflow(WF, testWorkflow(), false);
            f.clearCommentRequiredScreen();

            ConfigureWorkflowResponse res = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(11, null))));
            assertEquals("FAILED", res.getStatus());
            assertEquals("TRANSITION_SCREEN_MISSING", res.getErrorCode());
            assertEquals("Transition 11 'Start' has comment_required but no usable final transition screen with view=\"fieldscreen\". Set or repair its screen in this configure_workflow request.",
                    res.getMessage());
        }
    }

    @Test
    public void usableTransitionScreenIsPreservedWithoutReadingSetting() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(50, "Existing Screen", List.of());
            f.screen(200, "Instance Comment Screen", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            ConfigureWorkflowResponse res = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(14, null))));
            assertSucceeded(res);
            Map<String, Object> tr14 = transitionById(res, 14);
            assertEquals("50", tr14.get("screenId"));
            assertFalse("screenSource must be absent when transition already had usable screen",
                    tr14.containsKey("screenSource"));
            assertTrue("No SET_SCREEN diff expected",
                    res.getDiff().stream().noneMatch(d -> d.startsWith("SET_SCREEN:")));
            verify(f.pluginSettings, never()).get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY);
        }
    }

    @Test
    public void explicitRequestScreenOverridesSettingAndClearStillFails() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(50, "Explicit Screen", List.of());
            f.screen(200, "Instance Comment Screen", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            // Explicit SET screenId
            ConfigureWorkflowResponse setById = f.preview(f.existing(WF, "ACTIVE",
                    List.of(commentRule(11, new ScreenChoice("SET", "50", null, null)))));
            assertSucceeded(setById);
            assertEquals("50", transitionById(setById, 11).get("screenId"));
            assertFalse(transitionById(setById, 11).containsKey("screenSource"));

            // Explicit SET screenKey with newScreens
            ConfigureWorkflowRequest setNew = new ConfigureWorkflowRequest(true, null,
                    new Existing(WF, "ACTIVE", f.revision(WF), null),
                    List.of(new NewScreen("ns1", "Brand New Screen", null, List.of())),
                    List.of(commentRule(11, new ScreenChoice("SET", null, null, "ns1"))), null);
            ConfigureWorkflowResponse setByKey = f.preview(setNew);
            assertSucceeded(setByKey);
            assertEquals("ns1", transitionById(setByKey, 11).get("screenKey"));
            assertFalse(transitionById(setByKey, 11).containsKey("screenSource"));

            // Explicit CLEAR -> must fail with TRANSITION_SCREEN_MISSING, not substitute
            ConfigureWorkflowResponse cleared = f.preview(f.existing(WF, "ACTIVE",
                    List.of(commentRule(14, new ScreenChoice("CLEAR", null, null, null)))));
            assertEquals("FAILED", cleared.getStatus());
            assertEquals("TRANSITION_SCREEN_MISSING", cleared.getErrorCode());

            // Explicit SET in existing.changes
            WorkflowChange setInChanges = new WorkflowChange("UPDATE_TRANSITION", 11, null, null, null, null,
                    null, null, null, null, new ScreenPatch("SET", 50L), null, null, null);
            ConfigureWorkflowRequest viaChanges = new ConfigureWorkflowRequest(true, null,
                    new Existing(WF, "ACTIVE", f.revision(WF), List.of(setInChanges)),
                    null, List.of(commentRule(11, null)), null);
            ConfigureWorkflowResponse resChanges = f.preview(viaChanges);
            assertSucceeded(resChanges);
            assertEquals("50", transitionById(resChanges, 11).get("screenId"));
            assertFalse(transitionById(resChanges, 11).containsKey("screenSource"));

            // Explicit CLEAR in existing.changes -> must fail with TRANSITION_SCREEN_MISSING
            WorkflowChange clearInChanges = new WorkflowChange("UPDATE_TRANSITION", 14, null, null, null, null,
                    null, null, null, null, new ScreenPatch("CLEAR", null), null, null, null);
            ConfigureWorkflowRequest viaClearChanges = new ConfigureWorkflowRequest(true, null,
                    new Existing(WF, "ACTIVE", f.revision(WF), List.of(clearInChanges)),
                    null, List.of(commentRule(14, null)), null);
            ConfigureWorkflowResponse resClearChanges = f.preview(viaClearChanges);
            assertEquals("FAILED", resClearChanges.getStatus());
            assertEquals("TRANSITION_SCREEN_MISSING", resClearChanges.getErrorCode());

            // Explicit screen in create.transitions[]
            WorkflowDefinition createDef = new WorkflowDefinition("WithScreen", "desc",
                    List.of(new StatusDefinition("Open", null, null), new StatusDefinition("In Progress", null, null)),
                    "Open",
                    List.of(new TransitionDefinition("start", "Start", "Open", false, "In Progress", "Explicit Screen", null)));
            ConfigureWorkflowRequest createReq = new ConfigureWorkflowRequest(true, createDef, null, null,
                    List.of(new TransitionRule("start", null, null, null, null, null, null,
                            List.of(new Validator("comment_required", null)), null, null)),
                    null);
            ConfigureWorkflowResponse resCreate = f.preview(createReq);
            assertSucceeded(resCreate);
            assertEquals("50", transitionById(resCreate, 11).get("screenId"));
            assertFalse(transitionById(resCreate, 11).containsKey("screenSource"));

            verify(f.pluginSettings, never()).get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY);
        }
    }

    @Test
    public void existingCommentRequiredWithoutAddingItDoesNotSubstituteAndInitialDoesNotSubstitute() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(200, "Instance Comment Screen", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            // Action 15 already has comment_required without a screen; request adds required_fields (NOT comment_required)
            TransitionRule onlyRequiredFields = new TransitionRule(null, 15, null, null, null, null, null,
                    List.of(new Validator("required_fields", new Parameters(List.of("assignee"), null, null, null, null, null, null))),
                    null, null);
            ConfigureWorkflowResponse res15 = f.preview(f.existing(WF, "ACTIVE", List.of(onlyRequiredFields)));
            assertEquals("FAILED", res15.getStatus());
            assertEquals("TRANSITION_SCREEN_MISSING", res15.getErrorCode());

            // If request DOES include comment_required in addValidators for action 15, substitution DOES apply
            ConfigureWorkflowResponse res15Repair = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(15, null))));
            assertSucceeded(res15Repair);
            assertEquals("200", transitionById(res15Repair, 15).get("screenId"));
            assertEquals("SETTINGS", transitionById(res15Repair, 15).get("screenSource"));

            // INITIAL transition (action 1) -> never substituted, fails TRANSITION_SCREEN_MISSING
            ConfigureWorkflowResponse resInitial = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(1, null))));
            assertEquals("FAILED", resInitial.getStatus());
            assertEquals("TRANSITION_SCREEN_MISSING", resInitial.getErrorCode());
        }
    }

    @Test
    public void missingCorruptedOrUnavailableSettingFailsWithExplanatoryTransitionScreenMissing() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.putWorkflow(WF, testWorkflow(), false);

            // Deleted screen ID 777
            f.setCommentRequiredScreen("777");
            ConfigureWorkflowResponse missing = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(11, null))));
            assertEquals("FAILED", missing.getStatus());
            assertEquals("TRANSITION_SCREEN_MISSING", missing.getErrorCode());
            assertTrue("Message must mention Control settings and missing id 777: " + missing.getMessage(),
                    missing.getMessage().contains("Control settings") && missing.getMessage().contains("777"));

            // Corrupted setting value
            f.setCommentRequiredScreen("not-an-id");
            ConfigureWorkflowResponse corrupted = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(11, null))));
            assertEquals("FAILED", corrupted.getStatus());
            assertEquals("TRANSITION_SCREEN_MISSING", corrupted.getErrorCode());
            assertTrue("Message must mention Control settings: " + corrupted.getMessage(),
                    corrupted.getMessage().contains("Control settings"));

            // SAL read failure
            f.failCommentRequiredScreenRead(new RuntimeException("SAL timeout"));
            ConfigureWorkflowResponse unavailable = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(11, null))));
            assertEquals("FAILED", unavailable.getStatus());
            assertEquals("TRANSITION_SCREEN_MISSING", unavailable.getErrorCode());
            assertTrue("Message must mention Control settings: " + unavailable.getMessage(),
                    unavailable.getMessage().contains("Control settings"));

            assertTrue("No native writes on failed preview", f.nativeCalls.isEmpty());
        }
    }

    // --- AC-5: Apply and staleness ---

    @Test
    public void applyWritesSubstitutedScreenAndValidatorInSingleSave() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(200, "Instance Comment Screen", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            ConfigureWorkflowResponse preview = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(11, null))));
            assertSucceeded(preview);
            assertNotNull(preview.getPlanId());

            ConfigureWorkflowResponse applied = f.apply(preview);
            assertSucceeded(applied);
            assertEquals("UPDATED_INACTIVE", applied.getStatus());
            assertEquals(List.of("workflow-save"), f.nativeCalls);

            ActionDescriptor saved = DescriptorFacts.locate(f.main.get(WF)).get(11).action();
            assertEquals("200", DescriptorFacts.meta(saved).get(DescriptorFacts.SCREEN_META));
            assertEquals("fieldscreen", saved.getView());
            assertTrue(CommentRequiredDescriptor.present(saved));
        }
    }

    @Test
    public void applyReturnsPreviewStaleWhenSettingChangesClearedOrScreenDeleted() {
        // 1. Setting changed to another screen
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(200, "Screen A", List.of());
            f.screen(201, "Screen B", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            ConfigureWorkflowResponse preview = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(11, null))));
            assertSucceeded(preview);

            f.setCommentRequiredScreen("201");
            ConfigureWorkflowResponse applied = f.apply(preview);
            assertEquals("FAILED", applied.getStatus());
            assertEquals("PREVIEW_STALE", applied.getErrorCode());
            assertTrue("No native writes on PREVIEW_STALE", f.nativeCalls.isEmpty());
        }

        // 2. Setting cleared
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(200, "Screen A", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            ConfigureWorkflowResponse preview = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(11, null))));
            assertSucceeded(preview);

            f.clearCommentRequiredScreen();
            ConfigureWorkflowResponse applied = f.apply(preview);
            assertEquals("FAILED", applied.getStatus());
            assertEquals("PREVIEW_STALE", applied.getErrorCode());
            assertTrue(f.nativeCalls.isEmpty());
        }

        // 3. Configured screen deleted between preview and apply
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(200, "Screen A", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            ConfigureWorkflowResponse preview = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(11, null))));
            assertSucceeded(preview);

            f.screenStore.remove(200L);
            ConfigureWorkflowResponse applied = f.apply(preview);
            assertEquals("FAILED", applied.getStatus());
            assertEquals("PREVIEW_STALE", applied.getErrorCode());
            assertTrue(f.nativeCalls.isEmpty());
        }
    }

    @Test
    public void applyReturnsPreviewStaleWhenSubstitutedScreenLayoutChanges() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            FieldScreen screen = f.screen(200, "Screen A", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            ConfigureWorkflowResponse preview = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(11, null))));
            assertSucceeded(preview);

            // Change only the screen's tab layout/fields, keeping ID 200 and name "Screen A"
            screen.getTabs().get(0).addFieldScreenLayoutItem("description");
            f.nativeCalls.clear();

            ConfigureWorkflowResponse applied = f.apply(preview);
            assertEquals("FAILED", applied.getStatus());
            assertEquals("PREVIEW_STALE", applied.getErrorCode());
            assertTrue("No native writes on PREVIEW_STALE", f.nativeCalls.isEmpty());
        }
    }

    @Test
    public void changingSettingDoesNotInvalidatePlansWithUsableOrExplicitScreen() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.screen(50, "Existing Screen", List.of());
            f.screen(200, "Screen A", List.of());
            f.screen(201, "Screen B", List.of());
            f.putWorkflow(WF, testWorkflow(), false);
            f.setCommentRequiredScreen("200");

            // AC-4(b): usable screen already on transition 14
            ConfigureWorkflowResponse previewUsable = f.preview(f.existing(WF, "ACTIVE", List.of(commentRule(14, null))));
            assertSucceeded(previewUsable);
            f.setCommentRequiredScreen("201");
            ConfigureWorkflowResponse applyUsable = f.apply(previewUsable);
            assertSucceeded(applyUsable);

            // AC-4(c): explicit screen SET on transition 11
            ConfigureWorkflowResponse previewExplicit = f.preview(f.existing(WF, "ACTIVE",
                    List.of(commentRule(11, new ScreenChoice("SET", "50", null, null)))));
            assertSucceeded(previewExplicit);
            f.clearCommentRequiredScreen();
            ConfigureWorkflowResponse applyExplicit = f.apply(previewExplicit);
            assertSucceeded(applyExplicit);
        }
    }
}
