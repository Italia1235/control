package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.TransitionConditions;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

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
import static ru.rasulov.workflow.impl.edit.ConditionFixtures.ID_1;
import static ru.rasulov.workflow.impl.edit.ConditionFixtures.ID_2;
import static ru.rasulov.workflow.impl.edit.ConditionFixtures.and;
import static ru.rasulov.workflow.impl.edit.ConditionFixtures.nativeCondition;
import static ru.rasulov.workflow.impl.edit.ConditionFixtures.nested;
import static ru.rasulov.workflow.impl.edit.ConditionFixtures.single;
import static ru.rasulov.workflow.impl.edit.ConditionFixtures.workflow;

/** {@code get_workflow_conditions}: what a transition's conditions are read as, from the stored descriptor. */
public class WorkflowConditionReaderImplTest {

    private static final String NAME = "Support";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectMapper GETTER_BLIND = new ObjectMapper()
            .configure(MapperFeature.AUTO_DETECT_GETTERS, false)
            .configure(MapperFeature.AUTO_DETECT_IS_GETTERS, false);

    private final AdministratorGuard guard = mock(AdministratorGuard.class);
    private final WorkflowInspector inspector = mock(WorkflowInspector.class);
    private final ScriptRunnerGate gate = mock(ScriptRunnerGate.class);
    private final ProjectRoleManager roles = mock(ProjectRoleManager.class);
    private final ru.rasulov.workflow.impl.StatusCatalog statuses = mock(ru.rasulov.workflow.impl.StatusCatalog.class);
    /** The statuses that Jira has now: ID to current name. */
    private final java.util.Map<String, String> statusNames = new java.util.HashMap<String, String>();

    private WorkflowDescriptor active;
    private WorkflowDescriptor draft;
    private ScriptRunnerStatus scriptRunner = new ScriptRunnerStatus(true, true, "9.46.0", true, null);
    private WorkflowConditionReaderImpl reader;

    @Before
    public void setUp() {
        active = workflow();
        when(guard.requireAdministrator()).thenReturn(mock(ApplicationUser.class));
        when(inspector.snapshot(anyString())).thenAnswer(call -> NAME.equals(call.getArgument(0))
                ? new WorkflowInspector.Snapshot(NAME, jw(active), draft == null ? null : jw(draft), draft != null,
                false, "rev-7")
                : null);
        when(gate.conditionStatus()).thenAnswer(call -> scriptRunner);
        role(10002L, "Administrators");
        role(10101L, "Service Desk Team");
        role(10100L, "Service Desk Customers");
        when(statuses.findById(anyString())).thenAnswer(call -> {
            String name = statusNames.get(call.<String>getArgument(0));
            if (name == null) return null;
            com.atlassian.jira.issue.status.Status status = mock(com.atlassian.jira.issue.status.Status.class);
            when(status.getName()).thenReturn(name);
            return status;
        });
        reader = new WorkflowConditionReaderImpl(guard, inspector, gate, roles, statuses);
    }

    private void role(long id, String name) {
        ProjectRole role = mock(ProjectRole.class);
        when(role.getId()).thenReturn(id);
        when(role.getName()).thenReturn(name);
        when(roles.getProjectRole(id)).thenReturn(role);
    }

    private static JiraWorkflow jw(WorkflowDescriptor d) {
        JiraWorkflow workflow = mock(JiraWorkflow.class);
        when(workflow.getName()).thenReturn(NAME);
        when(workflow.getDescriptor()).thenReturn(d);
        return workflow;
    }

    private static TransitionConditions transition(WorkflowConditionsView view, int actionId) {
        for (TransitionConditions t : view.getTransitions()) if (t.getActionId() == actionId) return t;
        throw new AssertionError("transition " + actionId + " is not in the view");
    }

    @Test
    public void theCfltbSampleTransitionIsReadWithRoleNamesTheRevisionAndTheScriptRunnerStatus() {
        WorkflowConditionsView view = reader.read(NAME, "ACTIVE");

        assertEquals(NAME, view.getWorkflow());
        assertEquals("ACTIVE", view.getVersion());
        assertEquals("rev-7", view.getRevision());
        assertTrue(view.getScriptRunner().isSupported());
        TransitionConditions done = transition(view, 11);
        assertEquals("Done", done.getName());
        ConditionNode root = done.getRoot();
        assertEquals("COMPOUND", root.getKind());
        assertEquals("AND", root.getOperator());
        assertEquals(Arrays.asList("OTHER", "PROJECT_ROLE", "GROUP"), kinds(root));
        assertEquals(Arrays.asList(10002L), root.getChildren().get(1).getRoleIds());
        assertEquals("Administrators", root.getChildren().get(1).getRoles().get(0).getName());
        assertEquals(Boolean.FALSE, root.getChildren().get(1).getInverted());
        assertEquals("jira-administrators", root.getChildren().get(2).getGroup());
        assertEquals("com.atlassian.jira.workflow.condition.PermissionCondition", root.getChildren().get(0).getClassName());
    }

    @Test
    public void everyKindOfTransitionIsListedAndOnesWithoutConditionsHaveNoRoot() {
        WorkflowConditionsView view = reader.read(NAME, "ACTIVE");

        List<Integer> ids = new ArrayList<Integer>();
        for (TransitionConditions t : view.getTransitions()) ids.add(t.getActionId());
        assertEquals(Arrays.asList(1, 31, 41, 10, 11, 12, 13, 14, 15, 16, 17, 18, 20, 19), ids);
        assertNull(transition(view, 13).getRoot());
        assertNull(transition(view, 31).getRoot());
        assertEquals("AND", transition(view, 12).getRoot().getOperator());
        assertEquals("a common action is read like the others", "AND", transition(view, 41).getRoot().getOperator());
        assertEquals("OR", transition(view, 15).getRoot().getOperator());
        assertEquals("OR", transition(view, 14).getRoot().getChildren().get(1).getOperator());
    }

    @Test
    public void aRoleThatJiraDoesNotHaveIsShownWithItsIdAndNoName() {
        when(roles.getProjectRole(10101L)).thenReturn(null);

        WorkflowConditionsView view = reader.read(NAME, "ACTIVE");

        ConditionNode two = transition(view, 17).getRoot().getChildren().get(0);
        assertEquals(Arrays.asList(10002L, 10101L), two.getRoleIds());
        assertEquals("Administrators", two.getRoles().get(0).getName());
        assertEquals(10101L, two.getRoles().get(1).getId());
        assertNull(two.getRoles().get(1).getName());
    }

    @Test
    public void aPreviousStatusConditionIsReadWithTheCurrentNameOfItsStatusAndKeepsItsAddressWhenTheStatusIsRenamed() throws Exception {
        active = ConditionFixtures.previousStatusWorkflow();
        statusNames.put("1", "Open");

        ConditionNode before = transition(reader.read(NAME, "ACTIVE"), 23).getRoot().getChildren().get(1);

        assertEquals("PREVIOUS_STATUS", before.getKind());
        assertEquals("1", before.getStatusId());
        assertEquals("Open", before.getStatusName());
        assertEquals("IMMEDIATELY_PREVIOUS", before.getMode());
        assertNull("ScriptRunner's previous-status condition has no inversion", before.getInverted());
        assertEquals(Arrays.asList(2), before.getPath());
        JsonNode json = MAPPER.readTree(GETTER_BLIND.writeValueAsString(before));
        assertEquals(keys("position", "path", "fingerprint", "kind", "operator", "children", "group", "roleIds", "roles",
                "inverted", "type", "className", "cannedScript", "functionId", "statusId", "statusName", "mode"), names(json));
        assertEquals("1", json.get("statusId").textValue());
        assertEquals("Open", json.get("statusName").textValue());
        assertEquals("IMMEDIATELY_PREVIOUS", json.get("mode").textValue());

        statusNames.put("1", "Reopened");
        ConditionNode renamed = transition(reader.read(NAME, "ACTIVE"), 23).getRoot().getChildren().get(1);

        assertEquals("Reopened", renamed.getStatusName());
        assertEquals(before.getStatusId(), renamed.getStatusId());
        assertEquals(before.getPath(), renamed.getPath());
        assertEquals(before.getFingerprint(), renamed.getFingerprint());
    }

    @Test
    public void aPreviousStatusConditionOfAStatusThatJiraDoesNotHaveHasNoNameAndOtherFormsAreOther() throws Exception {
        active = ConditionFixtures.previousStatusWorkflow();

        WorkflowConditionsView view = reader.read(NAME, "ACTIVE");

        ConditionNode gone = transition(view, 27).getRoot().getChildren().get(1);
        assertEquals("PREVIOUS_STATUS", gone.getKind());
        assertEquals("999", gone.getStatusId());
        assertNull(gone.getStatusName());
        JsonNode goneJson = MAPPER.readTree(GETTER_BLIND.writeValueAsString(gone));
        assertFalse(goneJson.toString(), goneJson.has("statusName"));
        assertEquals("999", goneJson.get("statusId").textValue());
        assertEquals("ANY_PREVIOUS", goneJson.get("mode").textValue());
        assertEquals("an unknown FIELD_IMMEDIATELY_PREVIOUS", Arrays.asList("OTHER", "PREVIOUS_STATUS"), kinds(transition(view, 27).getRoot()));
        assertEquals("an extra argument", Arrays.asList("OTHER", "GROUP"), kinds(transition(view, 25).getRoot()));
        assertEquals("a negated condition and Control 1.4.0's own condition", Arrays.asList("OTHER", "OTHER"), kinds(transition(view, 28).getRoot()));
    }

    @Test
    public void readingNeedsNoScriptRunnerAndSaysWhyItCannotBeConfigured() {
        scriptRunner = new ScriptRunnerStatus(false, false, null, false, "ScriptRunner for Jira is not installed.");

        WorkflowConditionsView view = reader.read(NAME, "ACTIVE");

        assertFalse(view.getScriptRunner().isSupported());
        assertEquals("ScriptRunner for Jira is not installed.", view.getScriptRunner().getReason());
        assertEquals("PROJECT_ROLE", transition(view, 11).getRoot().getChildren().get(1).getKind());
    }

    @Test
    public void anUnsupportedScriptRunnerReportsTheConditionFormatWithoutPreventingTheRead() {
        com.atlassian.plugin.PluginAccessor plugins = mock(com.atlassian.plugin.PluginAccessor.class);
        com.atlassian.plugin.Plugin plugin = mock(com.atlassian.plugin.Plugin.class);
        com.atlassian.plugin.PluginInformation information = mock(com.atlassian.plugin.PluginInformation.class);
        when(plugins.getPlugin(ScriptRunnerGate.PLUGIN_KEY)).thenReturn(plugin);
        when(plugins.isPluginEnabled(ScriptRunnerGate.PLUGIN_KEY)).thenReturn(true);
        when(plugin.getPluginInformation()).thenReturn(information);
        when(information.getVersion()).thenReturn("9.46.1");
        WorkflowConditionReaderImpl actualGateReader =
                new WorkflowConditionReaderImpl(guard, inspector, new ScriptRunnerGate(plugins), roles, statuses);

        WorkflowConditionsView view = actualGateReader.read(NAME, "ACTIVE");

        assertFalse(view.getScriptRunner().isSupported());
        String reason = view.getScriptRunner().getReason();
        assertTrue(reason, reason.contains("Project role(s) condition"));
        assertFalse(reason, reason.contains("Field(s) required"));
        assertTrue(reason, reason.contains("9.46.1"));
        assertTrue(reason, reason.contains("9.46.0"));
        assertEquals("PROJECT_ROLE", transition(view, 11).getRoot().getChildren().get(1).getKind());
    }

    @Test
    public void anonymousAndNonAdministratorReadsAreDeniedBeforeAnyWorkflowOrPluginIsRead() {
        for (boolean anonymous : new boolean[] {true, false}) {
            AccessException denied = new AccessException(anonymous ? "Authentication required" : "Administrator required", anonymous);
            doThrow(denied).when(guard).requireAdministrator();
            try {
                reader.read(NAME, "ACTIVE");
                fail("unauthorized conditions must not be disclosed");
            } catch (AccessException expected) {
                org.junit.Assert.assertSame(denied, expected);
            }
            verifyNoInteractions(inspector, gate, roles);
        }
    }

    @Test
    public void versionDraftReadsTheDraftAndVersionActiveTheActiveOne() {
        draft = workflow();
        ConditionDescriptors.apply(ConditionFixtures.action(draft, 13), ConditionDescriptors.Candidate.group("Only-draft"),
                "11111111-2222-3333-4444-555555555555");

        WorkflowConditionsView fromDraft = reader.read(NAME, "DRAFT");
        WorkflowConditionsView fromActive = reader.read(NAME, "ACTIVE");

        assertEquals("Only-draft", transition(fromDraft, 13).getRoot().getChildren().get(0).getGroup());
        assertNull(transition(fromActive, 13).getRoot());
    }

    @Test
    public void aMissingDraftAWrongVersionAnUnknownWorkflowAndABlankNameAreRefusedWithoutSubstitution() {
        for (String[] args : new String[][] {{NAME, "DRAFT"}, {NAME, "BOTH"}, {NAME, null}, {"Nope", "ACTIVE"}, {" ", "ACTIVE"},
                {null, "ACTIVE"}}) {
            try {
                reader.read(args[0], args[1]);
                fail(Arrays.toString(args));
            } catch (InvalidRequestException expected) {
                assertTrue(expected.getMessage(), !expected.getMessage().isEmpty());
            }
        }
    }

    @Test
    public void theAnswerSerializesWithAllDocumentedKeysIncludingNulls() throws Exception {
        WorkflowConditionsView view = reader.read(NAME, "ACTIVE");

        JsonNode json = MAPPER.readTree(GETTER_BLIND.writeValueAsString(view));

        assertEquals(keys("workflow", "version", "revision", "scriptRunner", "otherDetailsTruncated", "transitions"), names(json));
        assertFalse(json.get("otherDetailsTruncated").booleanValue());
        JsonNode transition = json.get("transitions").get(4);
        assertEquals(keys("actionId", "name", "root", "expression"), names(transition));
        Set<String> baseKeys = keys("position", "path", "fingerprint", "kind", "operator", "children", "group",
                "roleIds", "roles", "inverted", "type", "className", "cannedScript");
        JsonNode root = transition.get("root");
        assertEquals(baseKeys, names(root));
        assertEquals("[]", root.get("path").toString());
        assertEquals(64, root.get("fingerprint").textValue().length());
        // Child 0: OTHER PermissionCondition has details
        JsonNode perm = root.get("children").get(0);
        assertEquals("[1]", perm.get("path").toString());
        assertEquals("RESOLVE_ISSUES", perm.get("details").get("parameters").get("permission").textValue());
        // Child 1: PROJECT_ROLE has functionId, no details
        JsonNode roleNode = root.get("children").get(1);
        assertEquals("[2]", roleNode.get("path").toString());
        assertEquals(ConditionFixtures.ID_1, roleNode.get("functionId").textValue());
        assertFalse(roleNode.has("details"));
        assertEquals(keys("id", "name"), names(roleNode.get("roles").get(0)));
        // Child 2: GROUP has neither functionId nor details
        JsonNode groupNode = root.get("children").get(2);
        assertEquals(baseKeys, names(groupNode));
        assertEquals("[3]", groupNode.get("path").toString());
        assertTrue(groupNode.get("roleIds").isNull());
        assertTrue(json.get("transitions").get(6).get("root").isNull());
    }

    @Test
    public void conditionTreeProvidesPathsFingerprintsDuplicateAddressingAndOtherDetailsWithRedaction() throws Exception {
        WorkflowConditionsView view = reader.read(NAME, "ACTIVE");

        // Nested tree: action 14 = AND -> [1] PermissionCondition, [2] OR -> [2, 1] group Inner, [2, 2] role 10100
        ConditionNode nestedRoot = transition(view, 14).getRoot();
        assertEquals(List.of(), nestedRoot.getPath());
        assertEquals(64, nestedRoot.getFingerprint().length());
        assertEquals(List.of(1), nestedRoot.getChildren().get(0).getPath());
        ConditionNode innerOr = nestedRoot.getChildren().get(1);
        assertEquals(List.of(2), innerOr.getPath());
        assertEquals(64, innerOr.getFingerprint().length());
        assertEquals(List.of(2, 1), innerOr.getChildren().get(0).getPath());
        assertEquals(List.of(2, 2), innerOr.getChildren().get(1).getPath());
        assertEquals(ConditionFixtures.ID_4, innerOr.getChildren().get(1).getFunctionId());
        assertNull(innerOr.getChildren().get(1).getDetails());

        // CustomScriptCondition duplicates on same transition + BlockInProgressApprovalCondition (no extra args -> details null)
        String customCond = "<condition type=\"class\">"
                + "<arg name=\"FIELD_FUNCTION_ID\">cccccccc-1111-2222-3333-444444444444</arg>"
                + "<arg name=\"FIELD_NOTES\">Block Cancelled -> Cancelled</arg>"
                + "<arg name=\"FIELD_SCRIPT_FILE_OR_SCRIPT\">{\"script\":\"issue.status.name != 'Cancelled' // password = \\\"a b c\\\"\",\"scriptPath\":\"https://u:PathSecret@host/c.groovy\"}</arg>"
                + "<arg name=\"canned-script\">com.onresolve.scriptrunner.canned.jira.workflow.conditions.CustomScriptCondition</arg>"
                + "<arg name=\"class.name\">com.onresolve.jira.groovy.GroovyCondition</arg></condition>";
        String bareOther = "<condition type=\"class\"><arg name=\"class.name\">com.atlassian.servicedesk.plugins.approvals.internal.workflow.BlockInProgressApprovalCondition</arg></condition>";
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + EditFixtures.DTD
                + "\n<workflow><initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" status=\"open\" step=\"1\"/></results></action></initial-actions>"
                + "<steps><step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + "<action id=\"70\" name=\"Cancel\"><restrict-to><conditions type=\"AND\">"
                + customCond + customCond + bareOther
                + "</conditions></restrict-to><results><unconditional-result old-status=\"a\" status=\"b\" step=\"1\"/></results></action>"
                + "</actions></step></steps></workflow>";
        active = com.atlassian.jira.workflow.WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);

        WorkflowConditionsView customView = reader.read(NAME, "ACTIVE");
        ConditionNode root = transition(customView, 70).getRoot();
        ConditionNode first = root.getChildren().get(0);
        ConditionNode second = root.getChildren().get(1);
        ConditionNode bare = root.getChildren().get(2);

        assertEquals(List.of(1), first.getPath());
        assertEquals(List.of(2), second.getPath());
        assertEquals("identical conditions on same transition share fingerprint and differ by path",
                first.getFingerprint(), second.getFingerprint());
        assertEquals("Block Cancelled -> Cancelled", first.getDetails().getNote());
        assertEquals("https://u:[REDACTED]@host/c.groovy", first.getDetails().getScriptPath());
        assertEquals(Boolean.TRUE, first.getDetails().getRedacted());
        assertNull("OTHER without extra non-empty args has null details", bare.getDetails());

        String json = GETTER_BLIND.writeValueAsString(customView);
        assertFalse(json, json.contains("a b c"));
        assertFalse(json, json.contains("PathSecret"));
    }

    @Test
    public void largeConditionWorkflowTruncatesOtherDetailsWithinBudgetAndPreservesPathsAndFingerprints() throws Exception {
        StringBuilder conds = new StringBuilder();
        for (int i = 0; i < 35; i++) {
            conds.append("<condition type=\"class\">")
                    .append("<arg name=\"FIELD_FUNCTION_ID\">cid-").append(i).append("</arg>")
                    .append("<arg name=\"FIELD_NOTES\">Note ").append(i).append(" ").append("N".repeat(200)).append("</arg>")
                    .append("<arg name=\"FIELD_SCRIPT\">").append("C".repeat(550)).append("</arg>")
                    .append("<arg name=\"canned-script\">com.onresolve.scriptrunner.canned.jira.workflow.conditions.CustomScriptCondition</arg>")
                    .append("<arg name=\"class.name\">com.onresolve.jira.groovy.GroovyCondition</arg></condition>");
        }
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + EditFixtures.DTD
                + "\n<workflow><initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" status=\"open\" step=\"1\"/></results></action></initial-actions>"
                + "<steps><step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + "<action id=\"71\" name=\"BigCond\"><restrict-to><conditions type=\"AND\">" + conds
                + "</conditions></restrict-to><results><unconditional-result old-status=\"a\" status=\"b\" step=\"1\"/></results></action>"
                + "</actions></step></steps></workflow>";
        active = com.atlassian.jira.workflow.WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);

        WorkflowConditionsView view = reader.read(NAME, "ACTIVE");
        assertTrue(view.isOtherDetailsTruncated());
        List<ConditionNode> children = transition(view, 71).getRoot().getChildren();
        assertEquals(35, children.size());
        int totalChars = 0;
        int omitted = 0;
        for (int i = 0; i < children.size(); i++) {
            ConditionNode c = children.get(i);
            assertEquals(i + 1, c.getPosition());
            assertEquals(List.of(i + 1), c.getPath());
            assertEquals("OTHER", c.getKind());
            assertEquals("class", c.getType());
            assertEquals("com.onresolve.jira.groovy.GroovyCondition", c.getClassName());
            assertEquals("com.onresolve.scriptrunner.canned.jira.workflow.conditions.CustomScriptCondition", c.getCannedScript());
            assertEquals("cid-" + i, c.getFunctionId());
            assertEquals(64, c.getFingerprint().length());
            if (Boolean.TRUE.equals(c.getDetails().getOmittedDueToBudget())) omitted++;
            else totalChars += OtherRuleDetailsTest.countBudgetChars(c.getDetails());
        }
        assertTrue(omitted > 0);
        assertTrue("budget <= 16000, got " + totalChars, totalChars <= 16_000);
    }

    @Test
    public void everyTransitionHasADeterministicExpressionWithParenthesesAroundEveryGroupAndNullWithoutConditions() throws Exception {
        WorkflowConditionsView view = reader.read(NAME, "ACTIVE");

        assertEquals("(OTHER@1 AND project_role [10002] AND group \"jira-administrators\")", transition(view, 11).getExpression());
        assertEquals("a root without a type is AND, a single child is still a group", "(OTHER@1)", transition(view, 12).getExpression());
        assertEquals("(OTHER@1 AND (group \"Inner\" OR NOT project_role [10100]))", transition(view, 14).getExpression());
        assertEquals("(group \"Team-A\" OR OTHER@2)", transition(view, 15).getExpression());
        assertEquals("(group \"Team-A\")", transition(view, 16).getExpression());
        assertEquals("(project_role [10002, 10101] AND NOT project_role [10100])", transition(view, 17).getExpression());
        assertNull(transition(view, 13).getExpression());
        assertNull(transition(view, 31).getExpression());
        assertEquals(transition(view, 14).getExpression(), reader.read(NAME, "ACTIVE").getTransitions().stream()
                .filter(t -> t.getActionId() == 14).findFirst().get().getExpression());
        JsonNode json = GETTER_BLIND.readTree(GETTER_BLIND.writeValueAsString(view));
        for (JsonNode transition : json.get("transitions")) {
            assertTrue(transition.toString(), transition.has("expression"));
            assertEquals(transition.get("root").isNull(), transition.get("expression").isNull());
        }
    }

    @Test
    public void aSavedAndOrTreeIsReadWithItsOperatorsOrderAndInversionAndTheTruthTableComesFromTheNodes() {
        String assignee = nativeCondition(ConditionDescriptors.NativeCondition.ASSIGNEE);
        active = single(and(nested("OR", assignee, ConditionFixtures.role(ID_1, "10001", "")), ConditionFixtures.role(ID_2, "10002", "on")));

        ConditionNode root = transition(reader.read(NAME, "ACTIVE"), 5).getRoot();

        assertEquals("COMPOUND", root.getKind());
        assertEquals("AND", root.getOperator());
        assertEquals(Arrays.asList("COMPOUND", "PROJECT_ROLE"), kinds(root));
        ConditionNode or = root.getChildren().get(0);
        assertEquals("OR", or.getOperator());
        assertEquals(Arrays.asList(1), or.getPath());
        assertEquals(1, or.getPosition());
        assertEquals(64, or.getFingerprint().length());
        assertEquals(Arrays.asList("ONLY_ASSIGNEE", "PROJECT_ROLE"), kinds(or));
        assertEquals(Arrays.asList(1, 2), or.getChildren().get(1).getPath());
        assertEquals(Boolean.FALSE, or.getChildren().get(1).getInverted());
        assertEquals(Arrays.asList(10002L), root.getChildren().get(1).getRoleIds());
        assertEquals(Boolean.TRUE, root.getChildren().get(1).getInverted());
        assertEquals("Administrators", root.getChildren().get(1).getRoles().get(0).getName());
        assertEquals("00101010", ConditionTruthTable.of(root, 10001L, 10002L));
        assertEquals("((only_assignee OR project_role [10001]) AND NOT project_role [10002])",
                transition(reader.read(NAME, "ACTIVE"), 5).getExpression());
    }

    private static List<String> kinds(ConditionNode node) {
        List<String> kinds = new ArrayList<String>();
        for (ConditionNode child : node.getChildren()) kinds.add(child.getKind());
        return kinds;
    }

    private static Set<String> keys(String... names) {
        return new TreeSet<String>(Arrays.asList(names));
    }

    private static Set<String> names(JsonNode object) {
        Set<String> names = new TreeSet<String>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
