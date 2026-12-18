package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.event.type.EventType;
import com.atlassian.jira.event.type.EventTypeManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.issue.status.category.StatusCategory;
import com.atlassian.jira.ofbiz.OfBizDelegator;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.atlassian.jira.workflow.WorkflowManager;
import com.atlassian.jira.workflow.WorkflowSchemeManager;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.ConditionalResultDescriptor;
import com.opensymphony.workflow.loader.DescriptorFactory;
import com.opensymphony.workflow.loader.FunctionDescriptor;
import com.opensymphony.workflow.loader.ResultDescriptor;
import com.opensymphony.workflow.loader.StepDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Before;
import org.junit.Test;
import org.ofbiz.core.entity.GenericValue;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.workflow.api.dto.edit.WorkflowView;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Behavioral tests for LOCAL-030 AC-3: transition event extraction via {@link PostFunctionDescriptors} and
 * {@link WorkflowInspector}.
 */
public class WorkflowInspectorTest {

    private static final String FIRE_EVENT_CLASS = "com.atlassian.jira.workflow.function.event.FireIssueEventFunction";

    private WorkflowManager workflowManager;
    private WorkflowSchemeManager schemeManager;
    private ConstantsManager constants;
    private FieldScreenManager screens;
    private OfBizDelegator delegator;
    private EventTypeManager eventTypeManager;
    private AdministratorGuard guard;
    private WorkflowInspector inspector;

    @Before
    public void setUp() {
        workflowManager = mock(WorkflowManager.class);
        schemeManager = mock(WorkflowSchemeManager.class);
        constants = mock(ConstantsManager.class);
        screens = mock(FieldScreenManager.class);
        delegator = mock(OfBizDelegator.class);
        eventTypeManager = mock(EventTypeManager.class);
        guard = mock(AdministratorGuard.class);

        StatusCategory todo = mock(StatusCategory.class);
        when(todo.getKey()).thenReturn("new");
        Status open = mock(Status.class);
        when(open.getId()).thenReturn("1");
        when(open.getName()).thenReturn("Open");
        when(open.getDescription()).thenReturn("");
        when(open.getStatusCategory()).thenReturn(todo);
        when(constants.getStatus("1")).thenReturn(open);

        Status done = mock(Status.class);
        when(done.getId()).thenReturn("6");
        when(done.getName()).thenReturn("Done");
        when(done.getDescription()).thenReturn("");
        when(done.getStatusCategory()).thenReturn(todo);
        when(constants.getStatus("6")).thenReturn(done);

        EventType generic = mock(EventType.class);
        when(generic.getId()).thenReturn(13L);
        when(generic.getName()).thenReturn("Generic Event");
        when(eventTypeManager.getEventType(13L)).thenReturn(generic);

        EventType custom = mock(EventType.class);
        when(custom.getId()).thenReturn(10001L);
        when(custom.getName()).thenReturn("Escalated");
        when(eventTypeManager.getEventType(10001L)).thenReturn(custom);
        when(eventTypeManager.getEventType(99999L)).thenReturn(null);

        when(schemeManager.getAssignableSchemes()).thenReturn(Collections.emptyList());
        GenericValue wfRow = mock(GenericValue.class);
        when(wfRow.getLong("id")).thenReturn(101L);
        when(delegator.findByCondition(org.mockito.ArgumentMatchers.eq("Workflow"),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(Collections.singletonList(wfRow));

        inspector = new WorkflowInspector(workflowManager, schemeManager, constants, screens, delegator,
                eventTypeManager, guard);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void getWorkflowExtractsStandardFireIssueEventAndHandlesAllEdgeCases() {
        WorkflowDescriptor descriptor = DescriptorFactory.getFactory().createWorkflowDescriptor();
        StepDescriptor open = step(1, "1", "Open");
        StepDescriptor done = step(2, "6", "Done");
        descriptor.addStep(open);
        descriptor.addStep(done);

        // 11: system event (13) in unconditional-result
        ActionDescriptor tSystem = transition(11, "System Event", 2);
        tSystem.getUnconditionalResult().getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, " 13 "));
        open.getActions().add(tSystem);

        // 12: custom event (10001) in unconditional-result + unrelated post-function at action level
        ActionDescriptor tCustomWithActionFn = transition(12, "Escalate", 2);
        tCustomWithActionFn.getUnconditionalResult().getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, "10001"));
        tCustomWithActionFn.getPostFunctions().add(fireEvent("class", "com.example.ThirdPartyActionFn", "13"));
        open.getActions().add(tCustomWithActionFn);

        // 13: missing in EventTypeManager -> eventTypeId=99999, eventTypeName=null
        ActionDescriptor tMissingName = transition(13, "Missing Name", 2);
        tMissingName.getUnconditionalResult().getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, "99999"));
        open.getActions().add(tMissingName);

        // 14: no FireIssueEventFunction -> event=null
        ActionDescriptor tNoEvent = transition(14, "Silent", 2);
        open.getActions().add(tNoEvent);

        // 15: FireIssueEventFunction ONLY at action level -> event=null
        ActionDescriptor tActionLevelOnly = transition(15, "Action Level Only", 2);
        tActionLevelOnly.getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, "13"));
        open.getActions().add(tActionLevelOnly);

        // 16: conditional results -> event=null
        ActionDescriptor tConditional = transition(16, "Conditional", 2);
        tConditional.getUnconditionalResult().getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, "13"));
        ConditionalResultDescriptor cond = DescriptorFactory.getFactory().createConditionalResultDescriptor();
        cond.setStep(2);
        tConditional.getConditionalResults().add(cond);
        open.getActions().add(tConditional);

        // 17: duplicated FireIssueEventFunction in unconditional-result -> event=null
        ActionDescriptor tDuplicate = transition(17, "Duplicate", 2);
        tDuplicate.getUnconditionalResult().getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, "13"));
        tDuplicate.getUnconditionalResult().getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, "10001"));
        open.getActions().add(tDuplicate);

        // 18: non-numeric eventTypeId -> event=null
        ActionDescriptor tBadId = transition(18, "Bad Id", 2);
        tBadId.getUnconditionalResult().getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, "not-a-number"));
        open.getActions().add(tBadId);

        // 19: wrong type ("beanshell") -> event=null
        ActionDescriptor tWrongType = transition(19, "Wrong Type", 2);
        tWrongType.getUnconditionalResult().getPostFunctions().add(fireEvent("beanshell", FIRE_EVENT_CLASS, "13"));
        open.getActions().add(tWrongType);

        // 20: missing eventTypeId (null) -> event=null
        ActionDescriptor tMissingId = transition(20, "Missing Id", 2);
        tMissingId.getUnconditionalResult().getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, null));
        open.getActions().add(tMissingId);

        // 21: blank eventTypeId ("   ") -> event=null
        ActionDescriptor tBlankId = transition(21, "Blank Id", 2);
        tBlankId.getUnconditionalResult().getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, "   "));
        open.getActions().add(tBlankId);

        JiraWorkflow jw = mock(JiraWorkflow.class);
        when(jw.getName()).thenReturn("OPS Workflow");
        when(jw.getDescriptor()).thenReturn(descriptor);
        when(jw.getDescription()).thenReturn("Test workflow");
        when(jw.isSystemWorkflow()).thenReturn(false);
        when(jw.isActive()).thenReturn(true);
        when(workflowManager.getWorkflow("OPS Workflow")).thenReturn(jw);
        when(workflowManager.isActive(jw)).thenReturn(true);

        WorkflowView view = inspector.read("OPS Workflow", "ACTIVE");
        assertEquals("OPS Workflow", view.getWorkflow());
        assertEquals("ACTIVE", view.getVersion());
        assertTrue(view.isActive());
        assertFalse(view.isSystem());
        assertNotNull(view.getCapabilities());

        Map<Integer, WorkflowView.TransitionView> byId = new HashMap<Integer, WorkflowView.TransitionView>();
        for (WorkflowView.TransitionView t : view.getTransitions()) {
            byId.put(t.getActionId(), t);
        }

        assertNotNull(byId.get(11).getEvent());
        assertEquals(Long.valueOf(13L), byId.get(11).getEvent().getEventTypeId());
        assertEquals("Generic Event", byId.get(11).getEvent().getEventTypeName());

        assertNotNull(byId.get(12).getEvent());
        assertEquals(Long.valueOf(10001L), byId.get(12).getEvent().getEventTypeId());
        assertEquals("Escalated", byId.get(12).getEvent().getEventTypeName());

        assertNotNull(byId.get(13).getEvent());
        assertEquals(Long.valueOf(99999L), byId.get(13).getEvent().getEventTypeId());
        assertNull(byId.get(13).getEvent().getEventTypeName());

        assertNull("no event function", byId.get(14).getEvent());
        assertNull("action-level only", byId.get(15).getEvent());
        assertNull("conditional results", byId.get(16).getEvent());
        assertNull("duplicate event functions", byId.get(17).getEvent());
        assertNull("non-numeric eventTypeId", byId.get(18).getEvent());
        assertNull("wrong function type", byId.get(19).getEvent());
        assertNull("missing eventTypeId", byId.get(20).getEvent());
        assertNull("blank eventTypeId", byId.get(21).getEvent());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void getWorkflowHandlesSystemWorkflowWithoutQueryingSchemes() {
        WorkflowDescriptor descriptor = DescriptorFactory.getFactory().createWorkflowDescriptor();
        StepDescriptor open = step(1, "1", "Open");
        StepDescriptor done = step(2, "6", "Done");
        descriptor.addStep(open);
        descriptor.addStep(done);
        ActionDescriptor tResolve = transition(5, "Resolve Issue", 2);
        tResolve.getUnconditionalResult().getPostFunctions().add(fireEvent("class", FIRE_EVENT_CLASS, "13"));
        open.getActions().add(tResolve);

        JiraWorkflow wf = mock(JiraWorkflow.class);
        when(wf.getName()).thenReturn("jira");
        when(wf.getDescription()).thenReturn("The default Jira workflow.");
        when(wf.isSystemWorkflow()).thenReturn(true);
        when(wf.getDescriptor()).thenReturn(descriptor);
        when(workflowManager.getWorkflow("jira")).thenReturn(wf);
        when(workflowManager.isActive(wf)).thenReturn(true);
        when(schemeManager.getSchemesForWorkflowIncludingDrafts(wf))
                .thenThrow(new IllegalArgumentException("Can't get schemes for system workflow"));

        WorkflowView view = inspector.read("jira", "ACTIVE");

        assertTrue(view.isSystem());
        assertEquals(0, view.getConsumers().getSchemeCount());
        assertEquals(0, view.getConsumers().getProjectCount());
        assertEquals(1, view.getTransitions().size());
        assertNotNull(view.getTransitions().get(0).getEvent());
        assertEquals(Long.valueOf(13L), view.getTransitions().get(0).getEvent().getEventTypeId());
        assertEquals("Generic Event", view.getTransitions().get(0).getEvent().getEventTypeName());
    }

    @Test
    public void getWorkflowOfAnActiveWorkflowPointsOccupiedStepsToMigrateWorkflowStatus() {
        WorkflowDescriptor descriptor = DescriptorFactory.getFactory().createWorkflowDescriptor();
        descriptor.addStep(step(1, "1", "Open"));
        descriptor.addStep(step(2, "6", "Done"));
        JiraWorkflow jw = mock(JiraWorkflow.class);
        when(jw.getName()).thenReturn("OPS Workflow");
        when(jw.getDescriptor()).thenReturn(descriptor);
        when(jw.isSystemWorkflow()).thenReturn(false);
        when(workflowManager.getWorkflow("OPS Workflow")).thenReturn(jw);
        when(workflowManager.isActive(jw)).thenReturn(true);

        List<String> capabilities = inspector.read("OPS Workflow", "ACTIVE").getCapabilities();

        String replaceOrRemove = null;
        for (String line : capabilities) {
            if (line.contains("REPLACE_STATUS") && line.contains("REMOVE_STATUS")) replaceOrRemove = line;
        }
        assertNotNull(capabilities.toString(), replaceOrRemove);
        assertTrue(replaceOrRemove, replaceOrRemove.contains("migrate_workflow_status"));
    }

    @Test
    public void getWorkflowRequiresAdministrator() {
        doThrow(new AccessException("admin required", false)).when(guard).requireAdministrator();
        try {
            inspector.read("OPS Workflow", "ACTIVE");
            fail("expected AccessException");
        } catch (AccessException expected) {
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void getWorkflowReadsStepPropertiesWithKindsAndEmptyValuesInActiveAndDraft() {
        WorkflowDescriptor activeDesc = DescriptorFactory.getFactory().createWorkflowDescriptor();
        StepDescriptor activeOpen = step(1, "1", "Open");
        activeOpen.getMetaAttributes().put("jira.issue.editable", "false");
        activeOpen.getMetaAttributes().put("jira.permission.comment.group", "g");
        activeOpen.getMetaAttributes().put("acme.flag", "");
        activeOpen.getMetaAttributes().put("acme.x", "y");
        StepDescriptor activeDone = step(2, "6", "Done");
        activeDesc.addStep(activeOpen);
        activeDesc.addStep(activeDone);

        WorkflowDescriptor draftDesc = DescriptorFactory.getFactory().createWorkflowDescriptor();
        StepDescriptor draftOpen = step(1, "1", "Open");
        draftOpen.getMetaAttributes().put("jira.issue.editable", "true");
        draftOpen.getMetaAttributes().put("jira.permission.comment.group", "g");
        draftOpen.getMetaAttributes().put("acme.flag", "");
        draftOpen.getMetaAttributes().put("acme.added", "v");
        StepDescriptor draftDone = step(2, "6", "Done");
        draftDesc.addStep(draftOpen);
        draftDesc.addStep(draftDone);

        JiraWorkflow main = mock(JiraWorkflow.class);
        when(main.getName()).thenReturn("Props Flow");
        when(main.getDescriptor()).thenReturn(activeDesc);
        when(main.getDescription()).thenReturn("Props");
        when(main.isSystemWorkflow()).thenReturn(false);
        JiraWorkflow draft = mock(JiraWorkflow.class);
        when(draft.getName()).thenReturn("Props Flow");
        when(draft.getDescriptor()).thenReturn(draftDesc);
        when(draft.getDescription()).thenReturn("Props");
        when(draft.isDraftWorkflow()).thenReturn(true);

        when(workflowManager.getWorkflow("Props Flow")).thenReturn(main);
        when(workflowManager.isActive(main)).thenReturn(true);
        when(workflowManager.getDraftWorkflow("Props Flow")).thenReturn(draft);

        WorkflowView activeView = inspector.read("Props Flow", "ACTIVE");
        List<WorkflowView.StepPropertyView> openProps = activeView.getSteps().get(0).getProperties();
        assertEquals(5, openProps.size());
        assertEquals("acme.flag", openProps.get(0).getKey());
        assertEquals("", openProps.get(0).getValue());
        assertEquals("OTHER", openProps.get(0).getKind());
        assertEquals("acme.x", openProps.get(1).getKey());
        assertEquals("y", openProps.get(1).getValue());
        assertEquals("OTHER", openProps.get(1).getKind());
        assertEquals("jira.issue.editable", openProps.get(2).getKey());
        assertEquals("false", openProps.get(2).getValue());
        assertEquals("EDIT_LOCK", openProps.get(2).getKind());
        assertEquals("jira.permission.comment.group", openProps.get(3).getKey());
        assertEquals("g", openProps.get(3).getValue());
        assertEquals("PERMISSION", openProps.get(3).getKind());
        assertEquals("jira.status.id", openProps.get(4).getKey());
        assertEquals("1", openProps.get(4).getValue());
        assertEquals("SYSTEM", openProps.get(4).getKind());

        List<WorkflowView.StepPropertyView> doneProps = activeView.getSteps().get(1).getProperties();
        assertEquals(1, doneProps.size());
        assertEquals("jira.status.id", doneProps.get(0).getKey());
        assertEquals("6", doneProps.get(0).getValue());
        assertEquals("SYSTEM", doneProps.get(0).getKind());

        WorkflowView draftView = inspector.read("Props Flow", "DRAFT");
        List<WorkflowView.StepPropertyView> draftOpenProps = draftView.getSteps().get(0).getProperties();
        assertEquals(5, draftOpenProps.size());
        assertEquals("acme.added", draftOpenProps.get(0).getKey());
        assertEquals("v", draftOpenProps.get(0).getValue());
        assertEquals("OTHER", draftOpenProps.get(0).getKind());
        assertEquals("jira.issue.editable", draftOpenProps.get(2).getKey());
        assertEquals("true", draftOpenProps.get(2).getValue());

        List<String> diff = activeView.getDraftDiff();
        assertTrue(diff.toString(), diff.contains("step 1 property 'acme.added' absent -> 'v'"));
        assertTrue(diff.toString(), diff.contains("step 1 property 'acme.x' 'y' -> absent"));
        assertTrue(diff.toString(), diff.contains("step 1 property 'jira.issue.editable' 'false' -> 'true'"));
        assertEquals(3, diff.size());
    }

    @SuppressWarnings("unchecked")
    private static StepDescriptor step(int id, String statusId, String name) {
        StepDescriptor step = DescriptorFactory.getFactory().createStepDescriptor();
        step.setId(id);
        step.setName(name);
        step.getMetaAttributes().put("jira.status.id", statusId);
        return step;
    }

    private static ActionDescriptor transition(int id, String name, int targetStep) {
        ActionDescriptor action = DescriptorFactory.getFactory().createActionDescriptor();
        action.setId(id);
        action.setName(name);
        ResultDescriptor result = DescriptorFactory.getFactory().createResultDescriptor();
        result.setStep(targetStep);
        action.setUnconditionalResult(result);
        return action;
    }

    @SuppressWarnings("unchecked")
    private static FunctionDescriptor fireEvent(String type, String className, String eventTypeId) {
        FunctionDescriptor fn = DescriptorFactory.getFactory().createFunctionDescriptor();
        fn.setType(type);
        fn.getArgs().put("class.name", className);
        if (eventTypeId != null) {
            fn.getArgs().put("eventTypeId", eventTypeId);
        }
        return fn;
    }
}
