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
    public void theSerializedViewKeepsEveryKeyExposesCannedScriptFingerprintRemovableAndOtherDetails() throws Exception {
        WorkflowPostFunctionsView view = reader.read(NAME, "ACTIVE");
        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsString(view));
        assertEquals(java.util.Set.of("workflow", "version", "revision", "otherDetailsTruncated", "transitions"), names(json));
        assertFalse(json.get("otherDetailsTruncated").booleanValue());
        JsonNode mixed = null;
        for (JsonNode t : json.get("transitions")) if (t.get("actionId").intValue() == 12) mixed = t;
        assertEquals(java.util.Set.of("actionId", "name", "kind", "hasConditionalResults", "postFunctions"), names(mixed));

        // STANDARD: removable=false, cannedScript=null, no details
        JsonNode std = mixed.get("postFunctions").get(0);
        assertEquals(java.util.Set.of("position", "kind", "className", "cannedScript", "fieldId", "value", "fingerprint", "removable"), names(std));
        assertTrue(std.get("cannedScript").isNull());
        assertFalse(std.get("removable").booleanValue());
        assertEquals(64, std.get("fingerprint").textValue().length());

        // ASSIGN_TO_REPORTER on LOCAL transition: removable=true, cannedScript=null, no details
        JsonNode reporter = mixed.get("postFunctions").get(1);
        assertEquals(java.util.Set.of("position", "kind", "className", "cannedScript", "fieldId", "value", "fingerprint", "removable"), names(reporter));
        assertTrue(reporter.get("cannedScript").isNull());
        assertTrue(reporter.get("fieldId").isNull());
        assertTrue(reporter.get("value").isNull());
        assertTrue(reporter.get("removable").booleanValue());
        assertEquals(64, reporter.get("fingerprint").textValue().length());

        // UPDATE_ISSUE_FIELD: removable=true
        JsonNode update = mixed.get("postFunctions").get(2);
        assertEquals("priority", update.get("fieldId").textValue());
        assertTrue(update.get("removable").booleanValue());

        // ScriptRunner OTHER: cannedScript + functionId + fingerprint + removable=true
        JsonNode sr = mixed.get("postFunctions").get(3);
        assertEquals("TOP-SECRET-SCRIPT", sr.get("cannedScript").textValue());
        assertEquals("7f1d2c9e", sr.get("functionId").textValue());
        assertTrue(sr.get("removable").booleanValue());
        assertEquals(64, sr.get("fingerprint").textValue().length());
        assertFalse("no extra args besides class/canned/functionId -> no details", sr.has("details"));

        // Unsupported transitions (INITIAL=1, COMMON=41, conditional=14) -> all functions have removable=false
        for (int actionId : new int[]{1, 41, 14}) {
            for (PostFunctionNode node : transition(view, actionId).getPostFunctions()) {
                assertFalse("transition " + actionId + " pos " + node.getPosition() + " must not be removable",
                        node.isRemovable());
            }
        }
        // Resolution writer on plain LOCAL transition 11 -> removable=false: the resolution is managed by UPDATE_TRANSITION.resolution
        assertFalse(transition(view, 11).getPostFunctions().get(1).isRemovable());
        // every other function of a supported transition keeps its baseline value
        assertTrue(transition(view, 12).getPostFunctions().get(2).isRemovable());
        assertTrue(transition(view, 15).getPostFunctions().get(1).isRemovable());
    }

    @Test
    public void postFunctionDuplicatesShareFingerprintDifferByPositionAndRedactSecretsWithinBudget() throws Exception {
        String customFn = "<function type=\"class\">"
                + "<arg name=\"FIELD_FUNCTION_ID\">ffff1111-2222-3333-4444-555555555555</arg>"
                + "<arg name=\"FIELD_NOTES\">Sync external</arg>"
                + "<arg name=\"FIELD_SCRIPT_FILE_OR_SCRIPT\">{\"script\":\"def k = 'Authorization: Bearer my-secret-token-99'\",\"scriptPath\":\"https://u:FnPass@host/pf.groovy\"}</arg>"
                + "<arg name=\"canned-script\">com.onresolve.scriptrunner.canned.jira.workflow.postfunctions.CustomScriptFunction</arg>"
                + "<arg name=\"class.name\">com.onresolve.jira.groovy.GroovyFunctionPlugin</arg></function>";
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + EditFixtures.DTD
                + "\n<workflow><initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" status=\"open\" step=\"1\"/></results></action></initial-actions>"
                + "<steps><step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + "<action id=\"80\" name=\"Done\"><results><unconditional-result old-status=\"a\" status=\"b\" step=\"1\">"
                + "<post-functions>" + customFn + customFn + EditFixtures.HISTORY + "</post-functions>"
                + "</unconditional-result></results></action></actions></step></steps></workflow>";
        active = com.atlassian.jira.workflow.WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);

        WorkflowPostFunctionsView view = reader.read(NAME, "ACTIVE");
        List<PostFunctionNode> fns = transition(view, 80).getPostFunctions();
        assertEquals(3, fns.size());
        assertEquals(1, fns.get(0).getPosition());
        assertEquals(2, fns.get(1).getPosition());
        assertEquals("identical post-functions share fingerprint and differ by position",
                fns.get(0).getFingerprint(), fns.get(1).getFingerprint());
        assertEquals("com.onresolve.scriptrunner.canned.jira.workflow.postfunctions.CustomScriptFunction", fns.get(0).getCannedScript());
        assertTrue(fns.get(0).isRemovable());
        assertFalse("STANDARD history is not removable", fns.get(2).isRemovable());
        assertEquals("Sync external", fns.get(0).getDetails().getNote());
        assertEquals("https://u:[REDACTED]@host/pf.groovy", fns.get(0).getDetails().getScriptPath());
        assertEquals(Boolean.TRUE, fns.get(0).getDetails().getRedacted());

        String json = MAPPER.writeValueAsString(view);
        assertFalse(json, json.contains("my-secret-token-99"));
        assertFalse(json, json.contains("FnPass"));

        // Large workflow budget exhaustion
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 35; i++) {
            many.append("<function type=\"class\">")
                    .append("<arg name=\"FIELD_FUNCTION_ID\">fid-").append(i).append("</arg>")
                    .append("<arg name=\"FIELD_NOTES\">Note ").append(i).append(" ").append("N".repeat(200)).append("</arg>")
                    .append("<arg name=\"FIELD_SCRIPT\">").append("P".repeat(550)).append("</arg>")
                    .append("<arg name=\"canned-script\">com.onresolve.scriptrunner.canned.jira.workflow.postfunctions.CustomScriptFunction</arg>")
                    .append("<arg name=\"class.name\">com.onresolve.jira.groovy.GroovyFunctionPlugin</arg></function>");
        }
        String bigXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + EditFixtures.DTD
                + "\n<workflow><initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" status=\"open\" step=\"1\"/></results></action></initial-actions>"
                + "<steps><step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + "<action id=\"81\" name=\"BigPf\"><results><unconditional-result old-status=\"a\" status=\"b\" step=\"1\">"
                + "<post-functions>" + many + "</post-functions></unconditional-result></results></action>"
                + "</actions></step></steps></workflow>";
        active = com.atlassian.jira.workflow.WorkflowUtil.convertXMLtoWorkflowDescriptor(bigXml);

        WorkflowPostFunctionsView bigView = reader.read(NAME, "ACTIVE");
        assertTrue(bigView.isOtherDetailsTruncated());
        List<PostFunctionNode> bigList = transition(bigView, 81).getPostFunctions();
        assertEquals(35, bigList.size());
        int totalChars = 0;
        int omitted = 0;
        for (int i = 0; i < bigList.size(); i++) {
            PostFunctionNode f = bigList.get(i);
            assertEquals(i + 1, f.getPosition());
            assertEquals("OTHER", f.getKind());
            assertEquals("com.onresolve.jira.groovy.GroovyFunctionPlugin", f.getClassName());
            assertEquals("com.onresolve.scriptrunner.canned.jira.workflow.postfunctions.CustomScriptFunction", f.getCannedScript());
            assertEquals("fid-" + i, f.getFunctionId());
            assertEquals(64, f.getFingerprint().length());
            assertTrue(f.isRemovable());
            if (Boolean.TRUE.equals(f.getDetails().getOmittedDueToBudget())) omitted++;
            else totalChars += OtherRuleDetailsTest.countBudgetChars(f.getDetails());
        }
        assertTrue(omitted > 0);
        assertTrue("budget <= 16000, got " + totalChars, totalChars <= 16_000);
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
