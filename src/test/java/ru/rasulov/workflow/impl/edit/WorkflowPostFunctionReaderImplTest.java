package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.workflow.api.dto.edit.WorkflowPostFunctionsView;
import ru.rasulov.workflow.api.dto.edit.WorkflowPostFunctionsView.PostFunctionNode;
import ru.rasulov.workflow.api.dto.edit.WorkflowPostFunctionsView.TransitionPostFunctions;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static ru.rasulov.workflow.impl.edit.PostFunctionFixtures.workflow;

/** {@code get_workflow_postfunctions} (AC-1): what a transition's post-functions are read as, from the stored descriptor. */
public class WorkflowPostFunctionReaderImplTest {

    private static final String NAME = "Support";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AdministratorGuard guard = mock(AdministratorGuard.class);
    private final WorkflowInspector inspector = mock(WorkflowInspector.class);

    private WorkflowDescriptor active;
    private WorkflowDescriptor draft;
    private WorkflowPostFunctionReaderImpl reader;

    @Before
    public void setUp() {
        active = workflow();
        when(guard.requireAdministrator()).thenReturn(mock(ApplicationUser.class));
        when(inspector.snapshot(anyString())).thenAnswer(call -> NAME.equals(call.getArgument(0))
                ? new WorkflowInspector.Snapshot(NAME, jw(active), draft == null ? null : jw(draft), draft != null,
                false, "rev-7")
                : null);
        reader = new WorkflowPostFunctionReaderImpl(guard, inspector);
    }

    private static JiraWorkflow jw(WorkflowDescriptor d) {
        JiraWorkflow workflow = mock(JiraWorkflow.class);
        when(workflow.getName()).thenReturn(NAME);
        when(workflow.getDescriptor()).thenReturn(d);
        return workflow;
    }

    private static TransitionPostFunctions transition(WorkflowPostFunctionsView view, int actionId) {
        for (TransitionPostFunctions t : view.getTransitions()) if (t.getActionId() == actionId) return t;
        throw new AssertionError("transition " + actionId + " is not in the view");
    }

    private static List<String> kinds(TransitionPostFunctions t) {
        List<String> kinds = new ArrayList<String>();
        for (PostFunctionNode n : t.getPostFunctions()) kinds.add(n.getKind());
        return kinds;
    }

    @Test
    public void everyTransitionIsListedWithItsKindTheRevisionAndTheFunctionsInDescriptorOrder() {
        WorkflowPostFunctionsView view = reader.read(NAME, "ACTIVE");

        assertEquals(NAME, view.getWorkflow());
        assertEquals("ACTIVE", view.getVersion());
        assertEquals("rev-7", view.getRevision());
        List<Integer> ids = new ArrayList<Integer>();
        for (TransitionPostFunctions t : view.getTransitions()) ids.add(t.getActionId());
        assertEquals(Arrays.asList(1, 31, 41, 10, 11, 12, 13, 14, 15, 16, 17), ids);
        assertEquals("INITIAL", transition(view, 1).getKind());
        assertEquals("GLOBAL", transition(view, 31).getKind());
        assertEquals("COMMON", transition(view, 41).getKind());
        assertEquals("LOCAL", transition(view, 10).getKind());
        assertEquals("Mixed", transition(view, 12).getName());
        assertEquals(Arrays.asList("STANDARD", "STANDARD"), kinds(transition(view, 1)));
    }

    @Test
    public void positionsKindsAndFieldsFollowTheDescriptorIncludingTheResolutionWriterAndAForeignFunction() {
        WorkflowPostFunctionsView view = reader.read(NAME, "ACTIVE");

        TransitionPostFunctions mixed = transition(view, 12);
        assertEquals(Arrays.asList("STANDARD", "ASSIGN_TO_REPORTER", "UPDATE_ISSUE_FIELD", "OTHER", "STANDARD", "STANDARD",
                "STANDARD"), kinds(mixed));
        for (int i = 0; i < mixed.getPostFunctions().size(); i++) assertEquals(i + 1, mixed.getPostFunctions().get(i).getPosition());
        PostFunctionNode update = mixed.getPostFunctions().get(2);
        assertEquals("priority", update.getFieldId());
        assertEquals("3", update.getValue());
        assertEquals(PostFunctionDescriptors.UPDATE_CLASS, update.getClassName());
        PostFunctionNode foreign = mixed.getPostFunctions().get(3);
        assertEquals("com.onresolve.jira.groovy.GroovyFunction", foreign.getClassName());
        assertNull(foreign.getFieldId());
        assertNull(foreign.getValue());

        PostFunctionNode writer = transition(view, 11).getPostFunctions().get(1);
        assertEquals("UPDATE_ISSUE_FIELD", writer.getKind());
        assertEquals("resolution", writer.getFieldId());
        assertEquals("1", writer.getValue());
        assertEquals("ASSIGN_TO_CURRENT_USER", transition(view, 15).getPostFunctions().get(1).getKind());
    }

    @Test
    public void onlyTheUnconditionalResultIsReadAndAConditionalTransitionIsFlagged() {
        WorkflowPostFunctionsView view = reader.read(NAME, "ACTIVE");
        TransitionPostFunctions branch = transition(view, 14);
        assertTrue(branch.getHasConditionalResults());
        assertEquals(Arrays.asList("STANDARD", "STANDARD"), kinds(branch));
        assertFalse(transition(view, 12).getHasConditionalResults());
    }

    @Test
    public void theSerializedViewKeepsEveryKeyAndNeverExposesArguments() throws Exception {
        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsString(reader.read(NAME, "ACTIVE")));
        assertEquals(java.util.Set.of("workflow", "version", "revision", "transitions"), names(json));
        JsonNode mixed = null;
        for (JsonNode t : json.get("transitions")) if (t.get("actionId").intValue() == 12) mixed = t;
        assertEquals(java.util.Set.of("actionId", "name", "kind", "hasConditionalResults", "postFunctions"), names(mixed));
        JsonNode reporter = mixed.get("postFunctions").get(1);
        assertEquals(java.util.Set.of("position", "kind", "className", "fieldId", "value"), names(reporter));
        assertTrue(reporter.get("fieldId").isNull());
        assertTrue(reporter.get("value").isNull());
        assertEquals("priority", mixed.get("postFunctions").get(2).get("fieldId").textValue());
        assertFalse(json.toString().contains("TOP-SECRET"));
        assertFalse(json.toString().contains("7f1d2c9e"));
    }

    private static java.util.Set<String> names(JsonNode object) {
        java.util.Set<String> values = new java.util.TreeSet<String>();
        object.fieldNames().forEachRemaining(values::add);
        return values;
    }

    @Test
    public void versionDraftReadsTheDraftAndVersionActiveTheActiveOne() {
        draft = workflow();
        PostFunctionDescriptors.apply(PostFunctionFixtures.action(draft, 10), PostFunctionDescriptors.Candidate.reporter());

        assertEquals(5, transition(reader.read(NAME, "ACTIVE"), 10).getPostFunctions().size());
        WorkflowPostFunctionsView view = reader.read(NAME, "DRAFT");
        assertEquals("DRAFT", view.getVersion());
        assertEquals(6, transition(view, 10).getPostFunctions().size());
        assertEquals("ASSIGN_TO_REPORTER", transition(view, 10).getPostFunctions().get(2).getKind());
    }

    @Test
    public void invalidArgumentsAndMissingVersionsAreRefusedWithoutSubstitution() {
        for (String[] args : new String[][]{{null, "ACTIVE"}, {" ", "ACTIVE"}, {NAME, null}, {NAME, "BOTH"}, {NAME, "active"},
                {"Unknown", "ACTIVE"}, {NAME, "DRAFT"}}) {
            try {
                reader.read(args[0], args[1]);
                fail(Arrays.toString(args));
            } catch (InvalidRequestException expected) {
                assertTrue(expected.getMessage(), !expected.getMessage().isEmpty());
            }
        }
    }

    @Test
    public void anonymousAndNonAdministratorReadsAreDeniedBeforeAnyWorkflowIsRead() {
        for (boolean anonymous : new boolean[]{true, false}) {
            AccessException denied = new AccessException(anonymous ? "Authentication required" : "Administrator required", anonymous);
            doThrow(denied).when(guard).requireAdministrator();
            try {
                reader.read(NAME, "ACTIVE");
                fail("unauthorized post-functions must not be disclosed");
            } catch (AccessException expected) {
                org.junit.Assert.assertSame(denied, expected);
            }
            verifyNoInteractions(inspector);
        }
    }
}
