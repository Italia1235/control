package ru.rasulov.customfields.impl.screen;

import com.atlassian.beehive.ClusterLock;
import com.atlassian.jira.issue.CustomFieldManager;
import com.atlassian.jira.issue.fields.CustomField;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.issue.fields.config.FieldConfigScheme;
import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenLayoutItem;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenScheme;
import com.atlassian.jira.issue.fields.screen.FieldScreenSchemeManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenTab;
import com.atlassian.jira.issue.fields.screen.issuetype.IssueTypeScreenScheme;
import com.atlassian.jira.issue.fields.screen.issuetype.IssueTypeScreenSchemeManager;
import com.atlassian.jira.issue.issuetype.IssueType;
import com.atlassian.jira.issue.operation.IssueOperations;
import com.atlassian.jira.permission.GlobalPermissionKey;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.security.GlobalPermissionManager;
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.ofbiz.core.entity.GenericValue;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;
import ru.rasulov.customfields.impl.CustomFieldTools;
import ru.rasulov.customfields.impl.JiraMocks;
import ru.rasulov.customfields.impl.SchemaFit;
import ru.rasulov.customfields.impl.context.ContextSummarizer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static ru.rasulov.customfields.impl.JiraMocks.issueType;
import static ru.rasulov.customfields.impl.JiraMocks.project;

/**
 * JSON-RPC -> real CustomFieldTools -> real FieldScreenServiceImpl and ScreenPlanner. Only Jira's managers and screens
 * are doubles: three projects with one screen each, a field with one context for all projects, one call of
 * {@code plan_field_screens} that replaces reading every screen.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public class PlanFieldScreensMcpSmokeTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FIELD = "customfield_10500";
    private static final String ANCHOR = "customfield_10501";

    private JiraAuthenticationContext authenticationContext;
    private GlobalPermissionManager permissions;
    private ApplicationUser admin;
    private McpServer server;
    private ToolCatalog catalog;
    private long nextId = 100;
    private IssueTypeScreenSchemeManager itssManager;
    private FieldScreenSchemeManager schemeManager;

    @After
    public void closeJournals() {
        JiraMocks.closeJournals();
    }

    @Before
    public void setUp() throws Exception {
        authenticationContext = mock(JiraAuthenticationContext.class);
        permissions = mock(GlobalPermissionManager.class);
        admin = mock(ApplicationUser.class);
        when(admin.getKey()).thenReturn("admin");
        when(admin.isActive()).thenReturn(true);
        when(authenticationContext.getLoggedInUser()).thenReturn(admin);
        when(permissions.hasPermission(GlobalPermissionKey.ADMINISTER, admin)).thenReturn(true);
        itssManager = mock(IssueTypeScreenSchemeManager.class);
        schemeManager = mock(FieldScreenSchemeManager.class);

        IssueType bug = issueType("1", "Bug", false);
        IssueType task = issueType("2", "Task", false);
        Project a = project(1, "A", "Project A", bug, task);
        Project b = project(2, "B", "Project B", bug);
        Project c = project(3, "C", "Project C", bug, task);
        ProjectManager projectManager = mock(ProjectManager.class);
        when(projectManager.getProjects()).thenReturn(Arrays.asList(a, b, c));
        when(projectManager.getProjectObj(1L)).thenReturn(a);
        when(projectManager.getProjectObj(2L)).thenReturn(b);
        when(projectManager.getProjectObj(3L)).thenReturn(c);

        FieldScreen screenA = screen("A screen", tab(1, "Main", 0, item(ANCHOR, 10), item(FIELD, 20)));
        FieldScreen screenB = screen("B screen", tab(2, "Main", 0, item("labels", 0)), tab(3, "Details", 1));
        FieldScreen screenC = screen("C screen", tab(4, "Main", 0, item(FIELD, 5), item(ANCHOR, 10)));
        chain(a, screenA, bug, task);
        chain(b, screenB, bug);
        chain(c, screenC, bug, task);

        FieldConfigScheme context = mock(FieldConfigScheme.class);
        when(context.getName()).thenReturn("Default");
        when(context.isAllProjects()).thenReturn(true);
        when(context.isAllIssueTypes()).thenReturn(true);
        CustomField field = mock(CustomField.class);
        when(field.getId()).thenReturn(FIELD);
        when(field.getName()).thenReturn("Severity");
        when(field.getUntranslatedName()).thenReturn("Severity");
        when(field.getConfigurationSchemes()).thenReturn(Collections.singletonList(context));
        CustomField anchor = mock(CustomField.class);
        when(anchor.getId()).thenReturn(ANCHOR);
        CustomFieldManager customFields = mock(CustomFieldManager.class);
        when(customFields.getCustomFieldObject(FIELD)).thenReturn(field);
        when(customFields.getCustomFieldObject(ANCHOR)).thenReturn(anchor);
        FieldManager fields = mock(FieldManager.class);

        ClusterLock lock = mock(ClusterLock.class);
        ActionPlanCodec codec = new ActionPlanCodec();
        AdministratorGuard guard = new AdministratorGuard(authenticationContext, permissions,
                ru.rasulov.common.impl.TestControlSettings.disabled());
        FieldScreenServiceImpl service = new FieldScreenServiceImpl(customFields, fields, guard,
                new NamedLock(JiraMocks.lockService(lock)),
                new ScreenPlanner(projectManager, schemeManager, itssManager), new ScreenWriter(mock(FieldScreenManager.class)),
                new ContextSummarizer(), new PreviewPlanExecutor(ru.rasulov.common.impl.InMemoryActionPlans.create(), codec),
                codec, ru.rasulov.customfields.impl.FieldJournalTestSupport.journal("admin"));
        catalog = new ToolCatalog(mock(PluginAccessor.class));
        CustomFieldTools tools = new CustomFieldTools(
                mock(ru.rasulov.customfields.api.CustomFieldCreator.class), service,
                mock(ru.rasulov.customfields.api.FieldRequirementService.class),
                mock(ru.rasulov.customfields.api.FieldConfigurationCloneService.class),
                mock(ru.rasulov.customfields.impl.assets.AssetsFieldConfiguration.class), guard,
                mock(ru.rasulov.customfields.api.FieldContextReader.class),
                mock(ru.rasulov.customfields.api.FieldContextScopeService.class),
                mock(ru.rasulov.customfields.api.FieldContextCreator.class));
        server = new McpServer(guard, catalog, new ToolRegistry(Arrays.<ru.rasulov.common.impl.tools.ToolProvider>asList(tools)));
    }

    @Test
    public void oneCallReturnsStatusesTargetsAndTheFilterForMixedScreens() throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.put("fieldId", FIELD).put("anchorFieldId", "10501");
        arguments.putArray("exclude").addObject().put("project", "C").putArray("issueTypes").add("Bug").add("2");

        JsonNode plan = call("plan_field_screens", arguments);

        assertEquals(2, plan.get("total").intValue());
        assertEquals(1, plan.get("filter").get("excludedScreens").intValue());
        assertEquals(0, plan.get("filter").get("projectsWithoutContext").size());
        JsonNode placement = plan.get("summary").get("placement");
        assertEquals(1, placement.get("missing").intValue());
        assertEquals(1, placement.get("okAfterAnchor").intValue());
        assertEquals(0, placement.get("okFirstNoAnchor").intValue());
        assertEquals(0, placement.get("misplaced").intValue());
        JsonNode missing = screen(plan, "B screen");
        assertEquals("MISSING", missing.get("placementStatus").textValue());
        assertTrue(missing.has("fieldPlacement") && missing.get("fieldPlacement").isNull());
        assertTrue(missing.has("anchorPlacement") && missing.get("anchorPlacement").isNull());
        assertEquals("Main", missing.get("targetTabName").textValue());
        assertFalse(missing.get("usedByExcluded").booleanValue());
        JsonNode target = missing.get("targetPlacement");
        assertEquals(JSON.readTree("{\"tab\":\"2\",\"place\":\"FIRST\"}"), target);
        JsonNode ok = screen(plan, "A screen");
        assertEquals("OK_AFTER_ANCHOR", ok.get("placementStatus").textValue());
        assertTrue(ok.has("targetPlacement") && ok.get("targetPlacement").isNull());
        assertEquals(JSON.readTree("{\"tabId\":1,\"tabName\":\"Main\",\"position\":20}"), ok.get("fieldPlacement"));
        assertEquals(JSON.readTree("{\"tabId\":1,\"tabName\":\"Main\",\"position\":10}"), ok.get("anchorPlacement"));
        assertFalse(plan.toString().contains("C screen"));

        // the target joined with the screen / the field is a ready element of the write tools
        ObjectNode screenElement = target.deepCopy();
        screenElement.put("screenId", missing.get("screenId").longValue());
        SchemaFit.assertFits(inputSchema("add_field_to_screens").get("properties").get("screens").get("items"), screenElement);
        ObjectNode move = target.deepCopy();
        move.put("fieldId", FIELD);
        SchemaFit.assertFits(inputSchema("edit_screen_layout").get("properties").get("moves").get("items"), move);
    }

    @Test
    public void aCallWithoutTheNewArgumentsAnswersAsBefore() throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.put("fieldId", FIELD);

        JsonNode plan = call("plan_field_screens", arguments);

        assertEquals(3, plan.get("total").intValue());
        assertFalse(plan.has("filter"));
        assertFalse(plan.get("summary").has("placement"));
        for (JsonNode screen : plan.get("screens")) {
            for (String key : new String[] {"fieldPlacement", "anchorPlacement", "placementStatus", "targetPlacement",
                    "targetTabName", "usedByExcluded"}) {
                assertFalse(key, screen.has(key));
            }
        }
    }

    @Test
    public void aBadAnchorOrFilterIsAnErrorResultAndAnonymousCallersAreRefused() throws Exception {
        assertRefused("{\"fieldId\":\"" + FIELD + "\",\"anchorFieldId\":\"customfield_99999\"}", "anchorFieldId");
        assertRefused("{\"fieldId\":\"" + FIELD + "\",\"anchorFieldId\":\"" + FIELD + "\"}", "anchorFieldId");
        assertRefused("{\"fieldId\":\"" + FIELD + "\",\"projects\":[\"ZZZ\"]}", "ZZZ");
        assertRefused("{\"fieldId\":\"" + FIELD + "\",\"projects\":[\"A\",\"A\"]}", "'A'");
        assertRefused("{\"fieldId\":\"" + FIELD + "\",\"exclude\":[{\"project\":\"B\",\"issueTypes\":[\"Task\"]}]}", "Task");
        when(authenticationContext.getLoggedInUser()).thenReturn(null);
        try {
            server.handle(rpc("plan_field_screens", JSON.readTree("{\"fieldId\":\"" + FIELD + "\"}")));
            fail("expected AccessException");
        } catch (AccessException expected) {
            assertTrue(expected.isAnonymous());
        }
    }

    // --- the world ----------------------------------------------------------------------------------------------

    private FieldScreenLayoutItem item(String fieldId, int position) {
        FieldScreenLayoutItem item = mock(FieldScreenLayoutItem.class);
        when(item.getId()).thenReturn(nextId++);
        when(item.getFieldId()).thenReturn(fieldId);
        when(item.getPosition()).thenReturn(position);
        return item;
    }

    private FieldScreenTab tab(long id, String name, int position, FieldScreenLayoutItem... items) {
        FieldScreenTab tab = mock(FieldScreenTab.class);
        when(tab.getId()).thenReturn(id);
        when(tab.getName()).thenReturn(name);
        when(tab.getPosition()).thenReturn(position);
        when(tab.getFieldScreenLayoutItems()).thenReturn(Arrays.asList(items));
        return tab;
    }

    private FieldScreen screen(String name, FieldScreenTab... tabs) {
        FieldScreen screen = mock(FieldScreen.class);
        when(screen.getId()).thenReturn(nextId++);
        when(screen.getName()).thenReturn(name);
        when(screen.getTabs()).thenReturn(Arrays.asList(tabs));
        for (FieldScreenTab tab : tabs) {
            for (FieldScreenLayoutItem item : tab.getFieldScreenLayoutItems()) {
                if (FIELD.equals(item.getFieldId())) when(screen.containsField(FIELD)).thenReturn(true);
            }
        }
        return screen;
    }

    /** One project with a screen scheme of its own, that maps create, edit and view of every given type to the screen. */
    private void chain(Project project, FieldScreen screen, IssueType... types) {
        IssueTypeScreenScheme itss = mock(IssueTypeScreenScheme.class);
        when(itss.getId()).thenReturn(nextId++);
        FieldScreenScheme scheme = mock(FieldScreenScheme.class);
        when(scheme.getId()).thenReturn(nextId++);
        when(scheme.getFieldScreen(IssueOperations.CREATE_ISSUE_OPERATION)).thenReturn(screen);
        when(scheme.getFieldScreen(IssueOperations.EDIT_ISSUE_OPERATION)).thenReturn(screen);
        when(scheme.getFieldScreen(IssueOperations.VIEW_ISSUE_OPERATION)).thenReturn(screen);
        for (IssueType type : types) when(itss.getEffectiveFieldScreenScheme(type)).thenReturn(scheme);
        when(itssManager.getIssueTypeScreenScheme(project)).thenReturn(itss);
        when(schemeManager.getFieldScreenSchemes(screen)).thenReturn(Collections.singletonList(scheme));
        when(itssManager.getIssueTypeScreenSchemes(scheme)).thenReturn(Arrays.asList(itss));
        Long projectId = project.getId();
        GenericValue user = mock(GenericValue.class);
        when(user.getLong("id")).thenReturn(projectId);
        when(itssManager.getProjects(itss)).thenReturn((Collection) Collections.singletonList(user));
    }

    // --- JSON-RPC -----------------------------------------------------------------------------------------------

    private String rpc(String tool, JsonNode arguments) {
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", tool);
        params.set("arguments", arguments);
        return request.toString();
    }

    private JsonNode result(String tool, JsonNode arguments) throws Exception {
        JsonNode response = JSON.readTree(server.handle(rpc(tool, arguments)));
        assertFalse(response.toString(), response.has("error"));
        return response.get("result");
    }

    private JsonNode call(String tool, JsonNode arguments) throws Exception {
        JsonNode result = result(tool, arguments);
        assertFalse(result.toString(), result.path("isError").asBoolean());
        return JSON.readTree(result.get("content").get(0).get("text").asText());
    }

    private void assertRefused(String arguments, String mention) throws Exception {
        JsonNode result = result("plan_field_screens", JSON.readTree(arguments));
        assertTrue(arguments, result.path("isError").asBoolean());
        String text = result.get("content").get(0).get("text").asText();
        assertTrue(text, text.contains(mention));
    }

    private JsonNode inputSchema(String tool) {
        for (JsonNode each : catalog.mcpTools()) {
            if (tool.equals(each.get("name").textValue())) return each.get("inputSchema");
        }
        throw new AssertionError("tool not published: " + tool);
    }

    private static JsonNode screen(JsonNode plan, String name) {
        List<String> seen = new ArrayList<String>();
        for (JsonNode screen : plan.get("screens")) {
            if (name.equals(screen.get("name").textValue())) return screen;
            seen.add(screen.get("name").textValue());
        }
        throw new AssertionError("no screen " + name + " in " + seen);
    }
}
