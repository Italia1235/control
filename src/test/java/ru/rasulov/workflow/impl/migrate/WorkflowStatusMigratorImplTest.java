package ru.rasulov.workflow.impl.migrate;

import com.atlassian.jira.config.StatusManager;
import com.atlassian.jira.issue.IssueManager;
import com.atlassian.jira.issue.MutableIssue;
import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.issue.status.category.StatusCategory;
import com.atlassian.jira.ofbiz.OfBizDelegator;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.atlassian.jira.workflow.WorkflowException;
import com.atlassian.jira.workflow.WorkflowManager;
import com.opensymphony.workflow.loader.DescriptorFactory;
import com.opensymphony.workflow.loader.StepDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.ofbiz.core.entity.GenericValue;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.InMemoryActionPlans;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.undo.UndoTestFixture;
import ru.rasulov.workflow.api.WorkflowAssignLimits;
import ru.rasulov.workflow.api.dto.migrate.MigrateProjectCount;
import ru.rasulov.workflow.api.dto.migrate.MigrateStatus;
import ru.rasulov.workflow.api.dto.migrate.MigrateStatusErrorCode;
import ru.rasulov.workflow.api.dto.migrate.MigrateWorkflowStatusRequest;
import ru.rasulov.workflow.api.dto.migrate.MigrateWorkflowStatusResponse;
import ru.rasulov.workflow.impl.edit.StepOccupancy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Behavior of {@code migrate_workflow_status} against a stateful issue world: the selection of issues, the preview
 * and its plan, and the apply with its per-issue guards. Jira's native move is a double that changes the world.
 */
public class WorkflowStatusMigratorImplTest {
    private static final String WORKFLOW = "Flow";

    private final AdministratorGuard guard = mock(AdministratorGuard.class);
    private final NamedLock lock = mock(NamedLock.class);
    private final WorkflowManager workflowManager = mock(WorkflowManager.class);
    private final StatusManager statusManager = mock(StatusManager.class);
    private final ProjectManager projectManager = mock(ProjectManager.class);
    private final IssueManager issueManager = mock(IssueManager.class);
    private final OfBizDelegator delegator = mock(OfBizDelegator.class);
    private final StepIssues issues = mock(StepIssues.class);
    private final StepOccupancy occupancy = mock(StepOccupancy.class);
    private final ApplicationUser user = mock(ApplicationUser.class);

    private final Status open = status("1", "Open", "new");
    private final Status review = status("2", "Review", "indeterminate");
    private final Status done = status("3", "Done", "done");
    private final StepDescriptor openStep = step(1, "1", "Open");
    private final StepDescriptor reviewStep = step(2, "2", "Review");
    private final StepDescriptor doneStep = step(3, "3", "Done");
    private final WorkflowDescriptor descriptor = DescriptorFactory.getFactory().createWorkflowDescriptor();
    private final JiraWorkflow main = mock(JiraWorkflow.class);

    private final Map<Long, World> world = new TreeMap<Long, World>();
    private final Map<Long, String> projectKeys = new HashMap<Long, String>();
    private final Map<String, Integer> stepOfStatus = new HashMap<String, Integer>();
    private final List<Long> nativeCalls = new ArrayList<Long>();
    private final List<JiraWorkflow> nativeWorkflows = new ArrayList<JiraWorkflow>();
    private final List<Status> nativeStatuses = new ArrayList<Status>();
    private final Set<Long> failing = new HashSet<Long>();
    private final Set<Long> withoutEffect = new HashSet<Long>();
    private Consumer<Long> afterNativeMove;
    private JiraWorkflow draft;
    private boolean active = true;
    private UndoTestFixture fixture;
    private WorkflowStatusMigratorImpl migrator;

    /** One issue as the native tables describe it. */
    private static final class World {
        final long id;
        final String key;
        long projectId;
        String workflow = WORKFLOW;
        String statusId;
        int step;

        World(long id, String key, long projectId, int step, String statusId) {
            this.id = id;
            this.key = key;
            this.projectId = projectId;
            this.step = step;
            this.statusId = statusId;
        }
    }

    @Before
    public void setUp() throws Exception {
        when(user.getKey()).thenReturn("admin");
        when(user.getUsername()).thenReturn("admin");
        when(guard.requireAdministrator()).thenReturn(user);
        when(lock.run(anyString(), anyString(), any())).thenAnswer(call ->
                ((Supplier<?>) call.getArgument(2)).get());
        descriptor.addStep(openStep);
        descriptor.addStep(reviewStep);
        descriptor.addStep(doneStep);
        when(main.getName()).thenReturn(WORKFLOW);
        when(main.getDescriptor()).thenReturn(descriptor);
        when(main.isSystemWorkflow()).thenReturn(false);
        when(workflowManager.getWorkflow(WORKFLOW)).thenReturn(main);
        when(workflowManager.isActive(main)).thenAnswer(call -> active);
        when(workflowManager.getDraftWorkflow(WORKFLOW)).thenAnswer(call -> draft);
        GenericValue identity = mock(GenericValue.class);
        when(identity.getLong("id")).thenReturn(101L);
        when(delegator.findByCondition(eq("Workflow"), any(), any(), any()))
                .thenReturn(Collections.singletonList(identity));
        for (Status status : Arrays.asList(open, review, done)) {
            when(statusManager.getStatus(status.getId())).thenReturn(status);
        }
        stepOfStatus.put("1", 1);
        stepOfStatus.put("2", 2);
        stepOfStatus.put("3", 3);
        projectKeys.put(1L, "ABC");
        projectKeys.put(2L, "XYZ");
        when(projectManager.getProjectObj(anyLong())).thenAnswer(call -> {
            Project project = mock(Project.class);
            when(project.getKey()).thenReturn(projectKeys.get((Long) call.getArgument(0)));
            return project;
        });
        when(issueManager.getIssueObject(anyLong())).thenAnswer(call -> {
            Long id = call.getArgument(0);
            if (!world.containsKey(id)) return null;
            MutableIssue issue = mock(MutableIssue.class);
            when(issue.getId()).thenReturn(id);
            when(issue.getKey()).thenReturn(world.get(id).key);
            return issue;
        });
        when(issues.select(anyString(), anyInt(), anyInt())).thenAnswer(call -> select(call.getArgument(0),
                call.getArgument(1), call.getArgument(2)));
        when(issues.state(any(MutableIssue.class))).thenAnswer(call -> {
            World row = world.get(((MutableIssue) call.getArgument(0)).getId());
            return new StepIssues.State(row.key, row.projectId, "10001", row.workflow, row.statusId,
                    Collections.singletonList(row.step));
        });
        when(occupancy.occupied(eq(WORKFLOW), anySet())).thenAnswer(call -> {
            Map<Integer, Long> counts = new TreeMap<Integer, Long>();
            for (Object step : (Set<?>) call.getArgument(1)) {
                long count = 0;
                for (World row : world.values()) if (row.workflow.equals(WORKFLOW) && row.step == (Integer) step) count++;
                counts.put((Integer) step, count);
            }
            return counts;
        });
        doAnswer(call -> {
            long id = ((MutableIssue) call.getArgument(0)).getId();
            nativeCalls.add(id);
            nativeWorkflows.add(call.getArgument(1));
            nativeStatuses.add(call.getArgument(2));
            if (failing.contains(id)) throw new WorkflowException("native failure");
            if (!withoutEffect.contains(id)) {
                Status target = call.getArgument(2);
                World row = world.get(id);
                row.statusId = target.getId();
                row.step = stepOfStatus.get(target.getId());
            }
            if (afterNativeMove != null) afterNativeMove.accept(id);
            return null;
        }).when(workflowManager).migrateIssueToWorkflow(any(MutableIssue.class), any(JiraWorkflow.class),
                any(Status.class));
        fixture = UndoTestFixture.create("admin");
        migrator = new WorkflowStatusMigratorImpl(guard, lock, workflowManager, statusManager, projectManager,
                issueManager, delegator, issues, occupancy,
                new PreviewPlanExecutor(InMemoryActionPlans.create(), new ActionPlanCodec()), new ActionPlanCodec(),
                fixture.journal);
    }

    @After
    public void close() {
        fixture.close();
    }

    @Test
    public void previewCountsTheIssuesOfTheStepInEveryProjectAndMovesNothing() throws Exception {
        add(11, "ABC-89", 1, 1);
        add(12, "XYZ-88", 2, 1);
        add(13, "XYZ-87", 2, 1);
        add(14, "ABC-86", 1, 2);
        add(15, "ABC-85", 1, 1);
        add(16, "XYZ-84", 2, 1);

        MigrateWorkflowStatusResponse preview = preview(1, 2);

        assertEquals(MigrateStatus.WOULD_MIGRATE, preview.getStatus());
        assertTrue(preview.isDryRun());
        assertNotNull(preview.getPlanId());
        assertNotNull(preview.getExpiresAt());
        assertEquals(WORKFLOW, preview.getWorkflow());
        assertEquals(Integer.valueOf(5), preview.getIssueCount());
        assertEquals(Arrays.asList("XYZ", "ABC"), projectKeysOf(preview));
        assertEquals(Arrays.asList(3, 2), projectCountsOf(preview));
        assertEquals(Integer.valueOf(2), preview.getProjectsTotal());
        assertFalse(preview.isProjectsTruncated());
        assertEquals(Arrays.asList("ABC-89", "XYZ-88", "XYZ-87", "ABC-85", "XYZ-84"), preview.getIssueKeys());
        assertEquals(1, preview.getFrom().getStepId());
        assertEquals("1", preview.getFrom().getStatusId());
        assertEquals("Open", preview.getFrom().getStatusName());
        assertEquals("new", preview.getFrom().getCategory());
        assertEquals(2, preview.getTo().getStepId());
        assertEquals("2", preview.getTo().getStatusId());
        assertEquals("Review", preview.getTo().getStatusName());
        assertEquals("indeterminate", preview.getTo().getCategory());
        assertTrue(preview.getMessage(), preview.getMessage().contains("post-functions"));
        assertTrue(preview.getMessage(), preview.getMessage().contains("Undo"));
        assertTrue(nativeCalls.isEmpty());
        verify(workflowManager, never()).migrateIssueToWorkflow(any(MutableIssue.class), any(JiraWorkflow.class),
                any(Status.class));
    }

    @Test
    public void previewShowsAtMostTenProjectsAndTenIssueKeys() {
        for (long project = 1; project <= 11; project++) projectKeys.put(project, "P" + (char) ('A' + project));
        for (long id = 1; id <= 12; id++) add(id, "I-" + id, Math.min(id, 11), 1);

        MigrateWorkflowStatusResponse preview = preview(1, 2);

        assertEquals(WorkflowAssignLimits.MAX_PROJECTS_SHOWN, preview.getProjects().size());
        assertEquals(Integer.valueOf(11), preview.getProjectsTotal());
        assertTrue(preview.isProjectsTruncated());
        assertEquals(WorkflowAssignLimits.MAX_ISSUE_KEYS_SHOWN, preview.getIssueKeys().size());
        assertEquals("I-1", preview.getIssueKeys().get(0));
        assertEquals(Integer.valueOf(12), preview.getIssueCount());
    }

    @Test
    public void applyMovesEveryPlannedIssueToTheTargetStatusOfTheSameWorkflowAndReadsItBack() {
        add(11, "ABC-1", 1, 1);
        add(12, "XYZ-1", 2, 1);
        add(13, "ABC-2", 1, 1);
        add(14, "ABC-3", 1, 3);

        MigrateWorkflowStatusResponse result = apply(preview(1, 2));

        assertEquals(MigrateStatus.MIGRATED, result.getStatus());
        assertFalse(result.isDryRun());
        assertEquals(Integer.valueOf(3), result.getIssueCount());
        assertEquals(Integer.valueOf(3), result.getMigrated());
        assertEquals(Integer.valueOf(0), result.getRemaining());
        assertNull(result.getErrorCode());
        assertEquals(Arrays.asList(11L, 12L, 13L), nativeCalls);
        for (JiraWorkflow workflow : nativeWorkflows) assertTrue(workflow == main);
        for (Status status : nativeStatuses) assertTrue(status == review);
        for (long id : new long[] {11, 12, 13}) {
            assertEquals("2", world.get(id).statusId);
            assertEquals(2, world.get(id).step);
            assertEquals(WORKFLOW, world.get(id).workflow);
        }
        assertEquals(3, world.get(14L).step);
        assertEquals("3", world.get(14L).statusId);
        verify(issueManager, atLeastOnce()).getIssueObject(anyLong());
        verifyNoMoreInteractions(issueManager);
    }

    @Test
    public void issuesThatEnterTheSourceStepAfterThePlanAreCountedAsRemainingAndNotMoved() {
        add(11, "ABC-1", 1, 1);
        add(12, "ABC-2", 1, 1);
        afterNativeMove = id -> {
            if (id == 12) add(20, "ABC-9", 1, 1);
        };

        MigrateWorkflowStatusResponse result = apply(preview(1, 2));

        assertEquals(MigrateStatus.MIGRATED, result.getStatus());
        assertEquals(Integer.valueOf(2), result.getMigrated());
        assertEquals(Integer.valueOf(1), result.getRemaining());
        assertTrue(result.getWarnings().toString(), result.getWarnings().toString().contains("1"));
        assertEquals(Arrays.asList(11L, 12L), nativeCalls);
        assertEquals(1, world.get(20L).step);
    }

    @Test
    public void aStepWithoutIssuesIsUnchangedWithoutAPlan() {
        add(11, "ABC-1", 1, 2);

        MigrateWorkflowStatusResponse preview = preview(1, 2);

        assertEquals(MigrateStatus.UNCHANGED, preview.getStatus());
        assertNull(preview.getPlanId());
        assertNull(preview.getExpiresAt());
        assertEquals(Integer.valueOf(0), preview.getIssueCount());
        assertTrue(nativeCalls.isEmpty());
    }

    @Test
    public void invalidRequestsFailWithTheirCodeWithoutAPlanOrAWrite() {
        add(11, "ABC-1", 1, 1);
        JiraWorkflow draftWithStep4 = mock(JiraWorkflow.class);
        WorkflowDescriptor draftDescriptor = DescriptorFactory.getFactory().createWorkflowDescriptor();
        draftDescriptor.addStep(step(4, "3", "New"));
        when(draftWithStep4.getDescriptor()).thenReturn(draftDescriptor);
        draft = draftWithStep4;

        assertFailed(migrate(new MigrateWorkflowStatusRequest(true, "Nope", 1, 2, null)),
                MigrateStatusErrorCode.UNKNOWN_WORKFLOW);
        assertFailed(preview(9, 2), MigrateStatusErrorCode.UNKNOWN_STEP);
        assertFailed(preview(1, 9), MigrateStatusErrorCode.UNKNOWN_STEP);
        MigrateWorkflowStatusResponse draftOnly = preview(1, 4);
        assertFailed(draftOnly, MigrateStatusErrorCode.UNKNOWN_STEP);
        assertEquals("a step that exists only in the draft is not a target: " + draftOnly.getMessage(), true,
                draftOnly.getMessage().contains("4"));
        assertFailed(preview(2, 2), MigrateStatusErrorCode.VALIDATION_ERROR);
        active = false;
        MigrateWorkflowStatusResponse inactive = preview(1, 2);
        assertFailed(inactive, MigrateStatusErrorCode.VALIDATION_ERROR);
        assertTrue(inactive.getMessage(), inactive.getMessage().contains("configure_workflow"));
        assertTrue(inactive.getMessage(), inactive.getMessage().contains("REPLACE_STATUS"));
        assertTrue(nativeCalls.isEmpty());
    }

    @Test
    public void moreIssuesThanOnePlanMayMoveIsRefusedWithoutAPartialPlan() {
        for (long id = 1; id <= WorkflowAssignLimits.MAX_ISSUES_TO_MIGRATE + 1; id++) add(id, "ABC-" + id, 1, 1);

        MigrateWorkflowStatusResponse preview = preview(1, 2);

        assertFailed(preview, MigrateStatusErrorCode.TOO_MANY_ISSUES);
        assertTrue(preview.getMessage(), preview.getMessage().contains(
                String.valueOf(WorkflowAssignLimits.MAX_ISSUES_TO_MIGRATE)));
        assertTrue(nativeCalls.isEmpty());
    }

    @Test
    public void exactlyTheLimitOfIssuesIsPlanned() {
        for (long id = 1; id <= WorkflowAssignLimits.MAX_ISSUES_TO_MIGRATE; id++) add(id, "ABC-" + id, 1, 1);

        MigrateWorkflowStatusResponse preview = preview(1, 2);

        assertEquals(MigrateStatus.WOULD_MIGRATE, preview.getStatus());
        assertEquals(Integer.valueOf(WorkflowAssignLimits.MAX_ISSUES_TO_MIGRATE), preview.getIssueCount());
    }

    @Test
    public void aModeThatIsNotExplicitOrCarriesForeignFieldsIsAnInvalidRequest() {
        expectInvalid(new MigrateWorkflowStatusRequest(null, WORKFLOW, 1, 2, null));
        expectInvalid(new MigrateWorkflowStatusRequest(true, WORKFLOW, 1, 2, "plan"));
        expectInvalid(new MigrateWorkflowStatusRequest(false, WORKFLOW, null, null, "plan"));
        expectInvalid(new MigrateWorkflowStatusRequest(false, null, 1, null, "plan"));
        expectInvalid(new MigrateWorkflowStatusRequest(false, null, null, null, null));
        expectInvalid(new MigrateWorkflowStatusRequest(false, null, null, null, "  "));
        expectInvalid(null);
        assertTrue(nativeCalls.isEmpty());
    }

    @Test
    public void onlyAnAdministratorMayPlanOrApply() {
        add(11, "ABC-1", 1, 1);
        doThrow(new AccessException("admin required", false)).when(guard).requireAdministrator();
        try {
            preview(1, 2);
            fail("expected AccessException");
        } catch (AccessException expected) {
            assertTrue(nativeCalls.isEmpty());
        }
    }

    @Test
    public void aNewIssueOnTheSourceStepAfterThePreviewMakesTheApplyStale() {
        add(11, "ABC-1", 1, 1);
        MigrateWorkflowStatusResponse preview = preview(1, 2);
        add(12, "ABC-2", 1, 1);

        assertStale(apply(preview));
    }

    @Test
    public void anIssueThatLeftTheSourceStepAfterThePreviewMakesTheApplyStale() {
        add(11, "ABC-1", 1, 1);
        add(12, "ABC-2", 1, 1);
        MigrateWorkflowStatusResponse preview = preview(1, 2);
        world.get(12L).step = 3;
        world.get(12L).statusId = "3";

        assertStale(apply(preview));
    }

    @Test
    public void aChangeOfTheMainVersionAfterThePreviewMakesTheApplyStale() {
        add(11, "ABC-1", 1, 1);
        MigrateWorkflowStatusResponse preview = preview(1, 2);
        doneStep.setName("Finished");

        assertStale(apply(preview));
    }

    @Test
    public void aStepThatWasRelinkedToAnotherStatusAfterThePreviewMakesTheApplyStale() {
        add(11, "ABC-1", 1, 1);
        MigrateWorkflowStatusResponse preview = preview(1, 2);
        reviewStep.getMetaAttributes().put("jira.status.id", "3");

        assertStale(apply(preview));
    }

    @Test
    public void aChangeOfOnlyTheDraftDoesNotStaleThePlan() {
        add(11, "ABC-1", 1, 1);
        MigrateWorkflowStatusResponse preview = preview(1, 2);
        draft = mock(JiraWorkflow.class);

        MigrateWorkflowStatusResponse result = apply(preview);

        assertEquals(MigrateStatus.MIGRATED, result.getStatus());
        assertEquals(Integer.valueOf(1), result.getMigrated());
    }

    @Test
    public void aPlanIsUsedOnce() {
        add(11, "ABC-1", 1, 1);
        MigrateWorkflowStatusResponse preview = preview(1, 2);

        assertEquals(MigrateStatus.MIGRATED, apply(preview).getStatus());
        MigrateWorkflowStatusResponse second = apply(preview);
        assertEquals(MigrateStatus.FAILED, second.getStatus());
        assertEquals(MigrateStatusErrorCode.PREVIEW_STALE, second.getErrorCode());
        assertEquals(1, nativeCalls.size());
    }

    @Test
    public void anIssueThatChangedBeforeItsTurnStopsTheRunAndNothingAfterItIsTouched() {
        add(11, "ABC-1", 1, 1);
        add(12, "ABC-2", 1, 1);
        add(13, "ABC-3", 1, 1);
        afterNativeMove = id -> {
            if (id == 11) {
                world.get(12L).step = 3;
                world.get(12L).statusId = "3";
            }
        };

        MigrateWorkflowStatusResponse result = apply(preview(1, 2));

        assertEquals(MigrateStatus.PARTIALLY_CHANGED, result.getStatus());
        assertEquals(Integer.valueOf(1), result.getMigrated());
        assertTrue(result.getMessage(), result.getMessage().contains("ABC-2"));
        assertEquals(Collections.singletonList(11L), nativeCalls);
        assertEquals(2, world.get(11L).step);
        assertEquals(3, world.get(12L).step);
        assertEquals(1, world.get(13L).step);
        assertEquals("1", world.get(13L).statusId);
    }

    @Test
    public void anIssueWhoseStatusDisagreesWithItsStepIsStaleAndNothingIsMovedWhenItIsFirst() {
        add(11, "ABC-1", 1, 1);
        world.get(11L).statusId = "3";

        MigrateWorkflowStatusResponse result = apply(preview(1, 2));

        assertEquals(MigrateStatus.FAILED, result.getStatus());
        assertEquals(MigrateStatusErrorCode.PREVIEW_STALE, result.getErrorCode());
        assertTrue(result.getMessage(), result.getMessage().contains("ABC-1"));
        assertTrue(nativeCalls.isEmpty());
    }

    @Test
    public void aNativeFailureIsUnknownWithTheKeyAndTheCountAlreadyConfirmedAndStopsTheRun() {
        add(11, "ABC-1", 1, 1);
        add(12, "ABC-2", 1, 1);
        add(13, "ABC-3", 1, 1);
        failing.add(12L);

        MigrateWorkflowStatusResponse result = apply(preview(1, 2));

        assertEquals(MigrateStatus.UNKNOWN, result.getStatus());
        assertEquals(Integer.valueOf(1), result.getMigrated());
        assertTrue(result.getMessage(), result.getMessage().contains("ABC-2"));
        assertEquals(Arrays.asList(11L, 12L), nativeCalls);
        assertEquals(1, world.get(13L).step);
    }

    @Test
    public void aNativeFailureOnTheFirstIssueIsStillUnknownNotAFailure() {
        add(11, "ABC-1", 1, 1);
        failing.add(11L);

        MigrateWorkflowStatusResponse result = apply(preview(1, 2));

        assertEquals(MigrateStatus.UNKNOWN, result.getStatus());
        assertEquals(Integer.valueOf(0), result.getMigrated());
        assertTrue(result.getMessage(), result.getMessage().contains("ABC-1"));
    }

    @Test
    public void aMoveThatTheReadBackDoesNotConfirmIsUnknownAndIsNotRepeated() {
        add(11, "ABC-1", 1, 1);
        add(12, "ABC-2", 1, 1);
        withoutEffect.add(11L);

        MigrateWorkflowStatusResponse result = apply(preview(1, 2));

        assertEquals(MigrateStatus.UNKNOWN, result.getStatus());
        assertEquals(Integer.valueOf(0), result.getMigrated());
        assertTrue(result.getMessage(), result.getMessage().contains("ABC-1"));
        assertEquals(Collections.singletonList(11L), nativeCalls);
    }

    @Test
    public void aMoveThatChangesTheProjectOfTheIssueIsNotConfirmed() {
        add(11, "ABC-1", 1, 1);
        afterNativeMove = id -> world.get(id).projectId = 2;

        MigrateWorkflowStatusResponse result = apply(preview(1, 2));

        assertEquals(MigrateStatus.UNKNOWN, result.getStatus());
        assertEquals(Integer.valueOf(0), result.getMigrated());
    }

    @Test
    public void aJiraErrorBeforeTheFirstNativeCallFailsWithJiraErrorAndWritesNothing() {
        add(11, "ABC-1", 1, 1);
        MigrateWorkflowStatusResponse preview = preview(1, 2);
        doThrow(new IllegalStateException("database down")).when(issues).state(any(MutableIssue.class));

        MigrateWorkflowStatusResponse result = apply(preview);

        assertEquals(MigrateStatus.FAILED, result.getStatus());
        assertEquals(MigrateStatusErrorCode.JIRA_ERROR, result.getErrorCode());
        assertTrue(nativeCalls.isEmpty());
    }

    @Test
    public void aJiraErrorAfterSomeIssuesWereMovedKeepsThemAndReportsPartialChange() {
        add(11, "ABC-1", 1, 1);
        add(12, "ABC-2", 1, 1);
        MigrateWorkflowStatusResponse preview = preview(1, 2);
        afterNativeMove = id -> doThrow(new IllegalStateException("database down")).when(issueManager)
                .getIssueObject(12L);

        MigrateWorkflowStatusResponse result = apply(preview);

        assertEquals(MigrateStatus.PARTIALLY_CHANGED, result.getStatus());
        assertEquals(Integer.valueOf(1), result.getMigrated());
        assertTrue("the unreadable issue is named by its id: " + result.getMessage(),
                result.getMessage().contains("12"));
        assertEquals(Collections.singletonList(11L), nativeCalls);
        assertEquals(2, world.get(11L).step);
        assertEquals(1, world.get(12L).step);
    }

    @Test
    public void aDifferentCategoryAndADraftAreWarningsThatDoNotBlockThePreview() {
        add(11, "ABC-1", 1, 1);
        draft = mock(JiraWorkflow.class);

        MigrateWorkflowStatusResponse preview = preview(1, 3);

        assertEquals(MigrateStatus.WOULD_MIGRATE, preview.getStatus());
        assertNotNull(preview.getPlanId());
        String warnings = preview.getWarnings().toString();
        assertTrue(warnings, warnings.contains("Resolution"));
        assertTrue(warnings, warnings.contains("draft"));
        assertTrue(warnings, warnings.contains("publish_workflow_draft"));
    }

    @Test
    public void noWarningsAreShownForTheSameCategoryWithoutADraft() {
        add(11, "ABC-1", 1, 1);
        statusSameCategory();

        MigrateWorkflowStatusResponse preview = preview(1, 2);

        assertEquals(MigrateStatus.WOULD_MIGRATE, preview.getStatus());
        assertTrue(preview.getWarnings().toString(), preview.getWarnings().isEmpty());
    }

    private void statusSameCategory() {
        StatusCategory same = review.getStatusCategory();
        when(open.getStatusCategory()).thenReturn(same);
    }

    private void add(long id, String key, long projectId, int step) {
        world.put(id, new World(id, key, projectId, step, String.valueOf(step)));
    }

    private StepIssues.Selection select(String workflow, int step, int limit) {
        List<Long> ids = new ArrayList<Long>();
        Map<Long, Integer> byProject = new TreeMap<Long, Integer>();
        for (World row : world.values()) {
            if (!row.workflow.equals(workflow) || row.step != step) continue;
            if (ids.size() == limit) return new StepIssues.Selection(Collections.<Long>emptyList(),
                    Collections.<Long, Integer>emptyMap(), true);
            ids.add(row.id);
            byProject.merge(row.projectId, 1, Integer::sum);
        }
        return new StepIssues.Selection(ids, byProject, false);
    }

    private MigrateWorkflowStatusResponse preview(int from, int to) {
        return migrate(new MigrateWorkflowStatusRequest(true, WORKFLOW, from, to, null));
    }

    private MigrateWorkflowStatusResponse apply(MigrateWorkflowStatusResponse preview) {
        assertNotNull("the preview must carry a plan: " + preview.getMessage(), preview.getPlanId());
        return migrate(new MigrateWorkflowStatusRequest(false, null, null, null, preview.getPlanId()));
    }

    private MigrateWorkflowStatusResponse migrate(MigrateWorkflowStatusRequest request) {
        return migrator.migrate(request);
    }

    private void expectInvalid(MigrateWorkflowStatusRequest request) {
        try {
            migrate(request);
            fail("expected InvalidRequestException");
        } catch (InvalidRequestException expected) {
            // the request shape is wrong
        }
    }

    private static void assertFailed(MigrateWorkflowStatusResponse response, MigrateStatusErrorCode code) {
        assertEquals(response.getMessage(), MigrateStatus.FAILED, response.getStatus());
        assertEquals(response.getMessage(), code, response.getErrorCode());
        assertNull(response.getPlanId());
    }

    private void assertStale(MigrateWorkflowStatusResponse result) {
        assertEquals(MigrateStatus.FAILED, result.getStatus());
        assertEquals(MigrateStatusErrorCode.PREVIEW_STALE, result.getErrorCode());
        assertTrue(nativeCalls.isEmpty());
    }

    private static List<String> projectKeysOf(MigrateWorkflowStatusResponse response) {
        List<String> keys = new ArrayList<String>();
        for (MigrateProjectCount project : response.getProjects()) keys.add(project.getKey());
        return keys;
    }

    private static List<Integer> projectCountsOf(MigrateWorkflowStatusResponse response) {
        List<Integer> counts = new ArrayList<Integer>();
        for (MigrateProjectCount project : response.getProjects()) counts.add(project.getIssueCount());
        return counts;
    }

    private static Status status(String id, String name, String category) {
        Status status = mock(Status.class);
        StatusCategory statusCategory = mock(StatusCategory.class);
        when(statusCategory.getKey()).thenReturn(category);
        when(status.getId()).thenReturn(id);
        when(status.getName()).thenReturn(name);
        when(status.getStatusCategory()).thenReturn(statusCategory);
        return status;
    }

    private static StepDescriptor step(int id, String statusId, String name) {
        StepDescriptor step = DescriptorFactory.getFactory().createStepDescriptor();
        step.setId(id);
        step.setName(name);
        step.getMetaAttributes().put("jira.status.id", statusId);
        return step;
    }
}
