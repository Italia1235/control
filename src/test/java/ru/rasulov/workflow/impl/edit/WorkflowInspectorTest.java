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
    public void getWorkflowRequiresAdministrator() {
        doThrow(new AccessException("admin required", false)).when(guard).requireAdministrator();
        try {
            inspector.read("OPS Workflow", "ACTIVE");
            fail("expected AccessException");
        } catch (AccessException expected) {
        }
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
