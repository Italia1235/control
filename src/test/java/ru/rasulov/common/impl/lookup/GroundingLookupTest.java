package ru.rasulov.common.impl.lookup;

import com.atlassian.crowd.embedded.api.Group;
import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.event.type.EventType;
import com.atlassian.jira.event.type.EventTypeManager;
import com.atlassian.jira.issue.link.IssueLinkManager;
import com.atlassian.jira.issue.link.IssueLinkType;
import com.atlassian.jira.issue.link.IssueLinkTypeManager;
import com.atlassian.jira.issue.priority.Priority;
import com.atlassian.jira.permission.GlobalPermissionKey;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.plugin.Plugin;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.plugin.PluginInformation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.api.LookupLimits;
import ru.rasulov.common.api.dto.GroundingDtos;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;
import ru.rasulov.customfields.impl.JiraMocks;
import ru.rasulov.workflow.api.WorkflowReader;
import ru.rasulov.workflow.api.dto.edit.WorkflowView;
import ru.rasulov.workflow.impl.edit.WorkflowConfigurationFixture;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Behavioral tests for LOCAL-030 AC-1, AC-2, AC-4 and AC-5: read-only grounding lookups, catalog descriptions,
 * rules.md grounding contract, and in-process MCP smoke.
 */
public class GroundingLookupTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JiraMocks.Wiring w;

    @Before
    public void setUp() {
        w = new JiraMocks.Wiring();
    }

    // --- AC-1: list_priorities, list_issue_link_types, list_issue_events -----------------------------------------

    @Test
    public void listPrioritiesFiltersByProjectPrioritySchemeAndRejectsUnknownProject() {
        com.atlassian.jira.project.Project proj = mock(com.atlassian.jira.project.Project.class);
        when(w.projectManager.getProjectObjByKeyIgnoreCase("OPS")).thenReturn(proj);
        com.atlassian.jira.issue.fields.config.FieldConfigScheme scheme =
                mock(com.atlassian.jira.issue.fields.config.FieldConfigScheme.class);
        com.atlassian.jira.issue.fields.config.FieldConfig config =
                mock(com.atlassian.jira.issue.fields.config.FieldConfig.class);
        Priority high = priority("2", "High", 2L);
        Priority low = priority("4", "Low", 4L);
        when(w.prioritySchemeManager.getScheme(proj)).thenReturn(scheme);
        when(w.prioritySchemeManager.getFieldConfigForDefaultMapping(scheme)).thenReturn(config);
        when(w.prioritySchemeManager.getOptions(config)).thenReturn(Arrays.asList("4", "2"));
        when(w.prioritySchemeManager.getPrioritiesFromIds(Arrays.asList("4", "2")))
                .thenReturn(Arrays.asList(low, high));

        GroundingDtos.PriorityList scoped = w.lookup.listPriorities(null, null, "OPS");
        assertEquals(2, scoped.getTotal());
        assertEquals(Arrays.asList("4", "2"),
                Arrays.asList(scoped.getPriorities().get(0).getId(), scoped.getPriorities().get(1).getId()));

        try {
            w.lookup.listPriorities(null, null, "MISSING");
            fail("expected InvalidRequestException");
        } catch (InvalidRequestException expected) {
            assertTrue(expected.getMessage().contains("MISSING"));
        }
    }

    @Test
    public void listPrioritiesSortsBySequenceThenIdFiltersAndAppliesLimit() {
        Priority lowest = priority("5", "Lowest", 5L);
        Priority high = priority("2", "High", 2L);
        Priority highest = priority("1", "Highest", 1L);
        Priority noSeqB = priority("9", "Unranked B", null);
        Priority noSeqA = priority("8", "Unranked A", null);
        when(w.constantsManager.getPriorities()).thenReturn(Arrays.asList(lowest, noSeqB, high, highest, noSeqA));

        GroundingDtos.PriorityList all = w.lookup.listPriorities(null, null);
        assertEquals(5, all.getTotal());
        assertEquals(Arrays.asList("1", "2", "5", "8", "9"),
                Arrays.asList(all.getPriorities().get(0).getId(), all.getPriorities().get(1).getId(),
                        all.getPriorities().get(2).getId(), all.getPriorities().get(3).getId(),
                        all.getPriorities().get(4).getId()));
        assertEquals(Long.valueOf(1L), all.getPriorities().get(0).getSequence());
        assertNull(all.getPriorities().get(3).getSequence());

        GroundingDtos.PriorityList byName = w.lookup.listPriorities("high", 1);
        assertEquals(2, byName.getTotal());
        assertEquals(1, byName.getPriorities().size());
        assertEquals("Highest", byName.getPriorities().get(0).getName());

        GroundingDtos.PriorityList byId = w.lookup.listPriorities("2", null);
        assertEquals(1, byId.getTotal());
        assertEquals("High", byId.getPriorities().get(0).getName());

        when(w.constantsManager.getPriorities()).thenReturn(null);
        GroundingDtos.PriorityList empty = w.lookup.listPriorities(null, null);
        assertEquals(0, empty.getTotal());
        assertTrue(empty.getPriorities().isEmpty());
    }

    @Test
    public void listIssueLinkTypesIncludesSystemLinksLinkingEnabledAndSortsByNameThenId() {
        IssueLinkType relates = linkType(10003L, "Relates", "relates to", "relates to", null);
        IssueLinkType blocks = linkType(10000L, "Blocks", "is blocked by", "blocks", "");
        IssueLinkType subtask = linkType(10100L, "jira_subtask_link", "jira_subtask_inward", "jira_subtask_outward", "jira_subtask");
        when(w.linkManager.isLinkingEnabled()).thenReturn(true);
        when(w.linkTypeManager.getIssueLinkTypes(false)).thenReturn(Arrays.asList(relates, subtask, blocks));

        GroundingDtos.IssueLinkTypeList all = w.lookup.listIssueLinkTypes(null, null);
        assertTrue(all.isLinkingEnabled());
        assertEquals(3, all.getTotal());
        assertEquals("Blocks", all.getIssueLinkTypes().get(0).getName());
        assertNull(all.getIssueLinkTypes().get(0).getStyle());
        assertEquals("jira_subtask_link", all.getIssueLinkTypes().get(1).getName());
        assertEquals("jira_subtask", all.getIssueLinkTypes().get(1).getStyle());
        assertEquals("Relates", all.getIssueLinkTypes().get(2).getName());

        GroundingDtos.IssueLinkTypeList byInward = w.lookup.listIssueLinkTypes("blocked by", null);
        assertEquals(1, byInward.getTotal());
        assertEquals(Long.valueOf(10000L), byInward.getIssueLinkTypes().get(0).getId());

        when(w.linkManager.isLinkingEnabled()).thenReturn(false);
        when(w.linkTypeManager.getIssueLinkTypes(false)).thenReturn(null);
        GroundingDtos.IssueLinkTypeList disabled = w.lookup.listIssueLinkTypes(null, null);
        assertFalse(disabled.isLinkingEnabled());
        assertEquals(0, disabled.getTotal());
    }

    @Test
    public void listIssueEventsSortsByIdAscFiltersAndOmitsActiveField() throws Exception {
        EventType custom = eventType(10001L, "Escalated", false);
        EventType created = eventType(1L, "Issue Created", true);
        EventType generic = eventType(13L, "Generic Event", true);
        when(w.eventTypeManager.getEventTypes()).thenReturn(Arrays.asList(custom, generic, created));

        GroundingDtos.IssueEventList all = w.lookup.listIssueEvents(null, null);
        assertEquals(3, all.getTotal());
        assertEquals(Long.valueOf(1L), all.getEvents().get(0).getId());
        assertEquals(Long.valueOf(13L), all.getEvents().get(1).getId());
        assertEquals(Long.valueOf(10001L), all.getEvents().get(2).getId());
        assertTrue(all.getEvents().get(0).isSystem());
        assertFalse(all.getEvents().get(2).isSystem());

        JsonNode serialized = MAPPER.valueToTree(all);
        assertEquals(new TreeSet<String>(Arrays.asList("id", "name", "system")),
                fieldNames(serialized.path("events").get(0)));

        GroundingDtos.IssueEventList byId = w.lookup.listIssueEvents("10001", null);
        assertEquals(1, byId.getTotal());
        assertEquals("Escalated", byId.getEvents().get(0).getName());

        when(w.eventTypeManager.getEventTypes()).thenReturn(null);
        GroundingDtos.IssueEventList empty = w.lookup.listIssueEvents(null, null);
        assertEquals(0, empty.getTotal());
        assertTrue(empty.getEvents().isEmpty());
    }

    @Test
    public void listLookupsRejectOutOfRangeLimitAndNonAdmin() {
        for (int bad : new int[]{0, -1, 101}) {
            try { w.lookup.listPriorities(null, bad); fail("priorities limit " + bad); }
            catch (InvalidRequestException expected) { }
            try { w.lookup.listIssueLinkTypes(null, bad); fail("links limit " + bad); }
            catch (InvalidRequestException expected) { }
            try { w.lookup.listIssueEvents(null, bad); fail("events limit " + bad); }
            catch (InvalidRequestException expected) { }
        }

        when(w.permissions.hasPermission(GlobalPermissionKey.ADMINISTER, w.admin)).thenReturn(false);
        try { w.lookup.listPriorities(null, null); fail("non-admin priorities"); }
        catch (AccessException expected) { }
        try { w.lookup.listIssueLinkTypes(null, null); fail("non-admin links"); }
        catch (AccessException expected) { }
        try { w.lookup.listIssueEvents(null, null); fail("non-admin events"); }
        catch (AccessException expected) { }
        try { w.lookup.lookupPrincipals(Collections.singletonList("ops-bot"), null, null); fail("non-admin principals"); }
        catch (AccessException expected) { }
    }

    // --- AC-2: lookup_principals ---------------------------------------------------------------------------------

    @Test
    public void lookupPrincipalsResolvesCanonicalNamesInOrderWithoutPii() throws Exception {
        ApplicationUser activeUser = mock(ApplicationUser.class);
        when(activeUser.getName()).thenReturn("Ops-Bot");
        when(activeUser.isActive()).thenReturn(true);
        ApplicationUser inactiveUser = mock(ApplicationUser.class);
        when(inactiveUser.getName()).thenReturn("former-user");
        when(inactiveUser.isActive()).thenReturn(false);
        when(w.userManager.getUserByName("ops-bot")).thenReturn(activeUser);
        when(w.userManager.getUserByName("former-user")).thenReturn(inactiveUser);
        when(w.userManager.getUserByName("ghost")).thenReturn(null);

        Group jiraAdmins = mock(Group.class);
        when(jiraAdmins.getName()).thenReturn("jira-administrators");
        when(w.groupManager.getGroup("jira-administrators")).thenReturn(jiraAdmins);
        when(w.groupManager.getGroup("missing-group")).thenReturn(null);

        ProjectRole devs = projectRole(10002L, "Developers");
        when(w.projectRoleManager.getProjectRoles()).thenReturn(Collections.singletonList(devs));

        GroundingDtos.PrincipalLookup result = w.lookup.lookupPrincipals(
                Arrays.asList(" ops-bot ", "former-user", "ghost"),
                Arrays.asList("jira-administrators", "missing-group"),
                Arrays.asList("developers", "Unknown Role"));

        assertEquals(3, result.getUsers().size());
        assertEquals("Ops-Bot", result.getUsers().get(0).getName());
        assertTrue(result.getUsers().get(0).isExists());
        assertEquals(Boolean.TRUE, result.getUsers().get(0).getActive());
        assertEquals("former-user", result.getUsers().get(1).getName());
        assertTrue(result.getUsers().get(1).isExists());
        assertEquals(Boolean.FALSE, result.getUsers().get(1).getActive());
        assertEquals("ghost", result.getUsers().get(2).getName());
        assertFalse(result.getUsers().get(2).isExists());
        assertNull(result.getUsers().get(2).getActive());

        assertEquals(2, result.getGroups().size());
        assertTrue(result.getGroups().get(0).isExists());
        assertFalse(result.getGroups().get(1).isExists());
        assertEquals("missing-group", result.getGroups().get(1).getName());

        assertEquals(2, result.getProjectRoles().size());
        assertEquals(Long.valueOf(10002L), result.getProjectRoles().get(0).getId());
        assertEquals("Developers", result.getProjectRoles().get(0).getName());
        assertTrue(result.getProjectRoles().get(0).isExists());
        assertNull(result.getProjectRoles().get(1).getId());
        assertEquals("Unknown Role", result.getProjectRoles().get(1).getName());
        assertFalse(result.getProjectRoles().get(1).isExists());

        JsonNode json = MAPPER.valueToTree(result);
        assertEquals(new TreeSet<String>(Arrays.asList("name", "exists", "active")),
                fieldNames(json.path("users").get(0)));
        assertEquals(new TreeSet<String>(Arrays.asList("name", "exists")),
                fieldNames(json.path("groups").get(0)));
        assertEquals(new TreeSet<String>(Arrays.asList("id", "name", "exists")),
                fieldNames(json.path("projectRoles").get(0)));

        GroundingDtos.PrincipalLookup usersOnly = w.lookup.lookupPrincipals(
                Collections.singletonList("ops-bot"), null, Collections.<String>emptyList());
        assertEquals(1, usersOnly.getUsers().size());
        assertTrue(usersOnly.getGroups().isEmpty());
        assertTrue(usersOnly.getProjectRoles().isEmpty());
    }

    @Test
    public void lookupPrincipalsValidatesCountLengthBlanksAndCaseInsensitiveDuplicates() {
        try { w.lookup.lookupPrincipals(null, null, null); fail("0 items"); }
        catch (InvalidRequestException expected) { }

        List<String> eleven = new ArrayList<String>();
        for (int i = 0; i < LookupLimits.MAX_PRINCIPAL_LOOKUP_ITEMS + 1; i++) eleven.add("u" + i);
        try { w.lookup.lookupPrincipals(eleven, null, null); fail(">10 items"); }
        catch (InvalidRequestException expected) { }

        try { w.lookup.lookupPrincipals(Collections.singletonList("   "), null, null); fail("blank"); }
        catch (InvalidRequestException expected) { }

        char[] tooLong = new char[257];
        Arrays.fill(tooLong, 'a');
        try { w.lookup.lookupPrincipals(Collections.singletonList(new String(tooLong)), null, null); fail(">256"); }
        catch (InvalidRequestException expected) { }

        try { w.lookup.lookupPrincipals(Arrays.asList("ops-bot", " OPS-BOT "), null, null); fail("ci dup user"); }
        catch (InvalidRequestException expected) { }

        try { w.lookup.lookupPrincipals(null, Arrays.asList("devs", "DEVS"), null); fail("ci dup group"); }
        catch (InvalidRequestException expected) { }

        try { w.lookup.lookupPrincipals(null, null, Arrays.asList("Developers", "developers")); fail("ci dup role"); }
        catch (InvalidRequestException expected) { }

        // Positive boundaries: exactly 10 items across arrays, 256-char name, same name across different arrays, null roles collection
        char[] exact256 = new char[256];
        Arrays.fill(exact256, 'b');
        when(w.projectRoleManager.getProjectRoles()).thenReturn(null);
        GroundingDtos.PrincipalLookup atLimit = w.lookup.lookupPrincipals(
                Arrays.asList("shared", "u2", "u3", new String(exact256)),
                Arrays.asList("shared", "g2", "g3"),
                Arrays.asList("shared", "r2", "r3"));
        assertEquals(4, atLimit.getUsers().size());
        assertEquals(3, atLimit.getGroups().size());
        assertEquals(3, atLimit.getProjectRoles().size());
        assertFalse(atLimit.getProjectRoles().get(0).isExists());
    }

    @Test
    public void lookupToolsRejectInvalidArgumentTypes() throws Exception {
        LookupTools tools = new LookupTools(w.lookup);
        String[][] badCalls = {
                {"lookup_principals", "{\"usernames\":[123]}"},
                {"lookup_principals", "{\"usernames\":\"ops-bot\"}"},
                {"list_priorities", "{\"limit\":\"20\"}"},
                {"list_issue_events", "{\"query\":123}"},
        };
        for (String[] pair : badCalls) {
            try {
                tools.tools().get(pair[0]).call(MAPPER.readTree(pair[1]));
                fail("expected InvalidRequestException for " + pair[0] + " " + pair[1]);
            } catch (InvalidRequestException expected) {
            }
        }
    }

    // --- AC-4 & AC-5: ToolCatalog descriptions and rules.md grounding contract -----------------------------------

    @Test
    public void toolCatalogPublishesAllFourGroundingToolsAndExactDescriptionMarkers() {
        ToolCatalog catalog = new ToolCatalog(mock(PluginAccessor.class));
        Map<String, JsonNode> byName = new HashMap<String, JsonNode>();
        for (JsonNode tool : catalog.mcpTools()) {
            byName.put(tool.path("name").asText(), tool);
        }

        for (String name : Arrays.asList("list_priorities", "list_issue_link_types", "list_issue_events", "lookup_principals")) {
            assertTrue("published: " + name, catalog.isPublished(name));
            assertFalse("not a domain mutation: " + name, catalog.isDomainMutation(name));
            JsonNode tool = byName.get(name);
            assertNotNull("missing from mcpTools(): " + name, tool);
            assertTrue(name + " readOnlyHint", tool.path("annotations").path("readOnlyHint").booleanValue());
            assertFalse(name + " openWorldHint", tool.path("annotations").path("openWorldHint").booleanValue());
            assertFalse(name + " additionalProperties", tool.path("inputSchema").path("additionalProperties").booleanValue());
        }

        assertMarkers(byName.get("list_priorities"), "Priority Scheme", "exact match");
        assertMarkers(byName.get("list_issue_link_types"), "style", "inward", "outward");
        assertMarkers(byName.get("list_issue_events"), "eventTypeId");
        assertMarkers(byName.get("lookup_principals"), "projectRoles", "only when", "explicitly");
        assertMarkers(byName.get("get_workflow"), "eventTypeId", "eventTypeName");
    }

    @Test
    public void rulesDocumentFullGroundingPolicy() {
        String rules = new ToolCatalog(mock(PluginAccessor.class)).instructions();
        String[] required = {
                "SCRIPTRUNNER GROUNDING",
                "list_priorities",
                "list_issue_link_types",
                "list_issue_events",
                "lookup_principals",
                "get_workflow",
                "get_field_contexts",
                "exactly one exact match",
                "unless the user targets another Jira",
                "total",
                "substring",
                "NO_SCRIPTRUNNER",
                "SCRIPTRUNNER_ABSENT",
                "MISMATCH",
                "ops-bot",
                "email",
        };
        for (String marker : required) {
            assertTrue("missing from rules.md: " + marker, rules.contains(marker));
        }
    }

    // --- AC-5: In-process MCP smoke (tools/list + tools/call for 4 new tools + get_workflow) ---------------------

    @Test
    public void inProcessMcpSmokeCoversBehaviourAndListenerGroundingFixtures() throws Exception {
        List<Priority> priorities = Arrays.asList(
                priority("1", "Highest", 1L),
                priority("2", "High", 2L),
                priority("3", "Major Incident", 3L));
        when(w.constantsManager.getPriorities()).thenReturn(priorities);
        when(w.linkManager.isLinkingEnabled()).thenReturn(true);
        List<IssueLinkType> linkTypes = Collections.singletonList(
                linkType(10003L, "Relates", "relates to", "relates to", null));
        when(w.linkTypeManager.getIssueLinkTypes(false)).thenReturn(linkTypes);
        List<EventType> events = Arrays.asList(
                eventType(13L, "Generic Event", true),
                eventType(10001L, "Escalated", false));
        when(w.eventTypeManager.getEventTypes()).thenReturn(events);
        ProjectRole devs = projectRole(10002L, "Developers");
        when(w.projectRoleManager.getProjectRoles()).thenReturn(Collections.singletonList(devs));

        WorkflowReader workflowReader = (workflow, version) -> new WorkflowView(
                workflow, version, "rev-1", 1L, "", false, true, false,
                Collections.singletonList(new WorkflowView.StepView(1, "1", "Open", "new", "", true)),
                Collections.singletonList(new WorkflowView.TransitionView(11, "LOCAL", "Escalate",
                        Collections.singletonList(1), Collections.singletonList(2), null,
                        new WorkflowView.Rule("PRESERVE", null, null, null), Collections.<String>emptyList(),
                        new WorkflowView.EventInfo(10001L, "Escalated"))),
                Collections.<String>emptyList(), new WorkflowView.Consumers(1, 1, null, null, false),
                Collections.<String>emptyList());

        McpServer server = mcpServer(w.lookup, workflowReader);

        JsonNode list = MAPPER.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
        Set<String> listed = new TreeSet<String>();
        for (JsonNode tool : list.path("result").path("tools")) {
            listed.add(tool.path("name").asText());
        }
        for (String name : Arrays.asList("list_priorities", "list_issue_link_types", "list_issue_events",
                "lookup_principals", "get_workflow")) {
            assertTrue("tools/list missing " + name, listed.contains(name));
        }

        // Behaviour fixture: High + Highest both match "High"; Major matches only substring "Major Incident"
        JsonNode highResp = callOk(server, "list_priorities", "{\"query\":\"High\"}");
        assertEquals(2, highResp.path("total").asInt());
        assertEquals("Highest", highResp.path("priorities").get(0).path("name").asText());
        assertEquals("High", highResp.path("priorities").get(1).path("name").asText());
        assertEquals("2", highResp.path("priorities").get(1).path("id").asText());

        JsonNode majorResp = callOk(server, "list_priorities", "{\"query\":\"Major\"}");
        assertEquals(1, majorResp.path("total").asInt());
        assertEquals("Major Incident", majorResp.path("priorities").get(0).path("name").asText());

        // Listener fixture: Relates link type + events + project role + get_workflow transition event
        JsonNode linksResp = callOk(server, "list_issue_link_types", "{\"query\":\"Relates\"}");
        assertTrue(linksResp.path("linkingEnabled").booleanValue());
        assertEquals("relates to", linksResp.path("issueLinkTypes").get(0).path("inward").asText());
        assertEquals("relates to", linksResp.path("issueLinkTypes").get(0).path("outward").asText());
        assertNull(linksResp.path("issueLinkTypes").get(0).get("style"));

        JsonNode eventsResp = callOk(server, "list_issue_events", "{\"query\":\"Escalated\"}");
        assertEquals(10001L, eventsResp.path("events").get(0).path("id").asLong());

        JsonNode principalsResp = callOk(server, "lookup_principals", "{\"projectRoles\":[\"Developers\"]}");
        assertEquals(10002L, principalsResp.path("projectRoles").get(0).path("id").asLong());
        assertTrue(principalsResp.path("projectRoles").get(0).path("exists").booleanValue());

        JsonNode wfResp = callOk(server, "get_workflow", "{\"workflow\":\"OPS Workflow\",\"version\":\"ACTIVE\"}");
        assertEquals(10001L, wfResp.path("transitions").get(0).path("event").path("eventTypeId").asLong());
        assertEquals("Escalated", wfResp.path("transitions").get(0).path("event").path("eventTypeName").asText());

        // Validation error via MCP (unknown key)
        JsonNode bad = MAPPER.readTree(server.handle(
                "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"lookup_principals\",\"arguments\":{\"bad\":1}}}"));
        assertTrue(bad.path("result").path("isError").booleanValue());
    }

    private static McpServer mcpServer(LookupServiceImpl lookup, WorkflowReader workflowReader) {
        Plugin plugin = mock(Plugin.class);
        PluginInformation info = mock(PluginInformation.class);
        when(info.getVersion()).thenReturn("1.2.5");
        when(plugin.getPluginInformation()).thenReturn(info);
        PluginAccessor accessor = mock(PluginAccessor.class);
        when(accessor.getPlugin(org.mockito.ArgumentMatchers.anyString())).thenReturn(plugin);
        AdministratorGuard guard = mock(AdministratorGuard.class);
        ToolRegistry registry = new ToolRegistry(Arrays.asList(
                new LookupTools(lookup),
                () -> Collections.singletonMap("get_workflow", args -> workflowReader.read(
                        args.path("workflow").asText(), args.path("version").asText()))));
        return new McpServer(guard, new ToolCatalog(accessor), registry);
    }

    private static JsonNode callOk(McpServer server, String name, String argsJson) throws Exception {
        String raw = server.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\""
                + name + "\",\"arguments\":" + argsJson + "}}");
        JsonNode root = MAPPER.readTree(raw);
        assertFalse(raw, root.path("result").path("isError").booleanValue());
        return MAPPER.readTree(root.path("result").path("content").get(0).path("text").asText());
    }

    private static void assertMarkers(JsonNode tool, String... markers) {
        assertNotNull("tool must exist", tool);
        String desc = tool.path("description").asText();
        for (String marker : markers) {
            assertTrue(tool.path("name").asText() + " description missing '" + marker + "'", desc.contains(marker));
        }
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new TreeSet<String>();
        for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
            names.add(it.next());
        }
        return names;
    }

    private static Priority priority(String id, String name, Long sequence) {
        Priority p = mock(Priority.class);
        when(p.getId()).thenReturn(id);
        when(p.getName()).thenReturn(name);
        when(p.getSequence()).thenReturn(sequence);
        return p;
    }

    private static IssueLinkType linkType(Long id, String name, String inward, String outward, String style) {
        IssueLinkType t = mock(IssueLinkType.class);
        when(t.getId()).thenReturn(id);
        when(t.getName()).thenReturn(name);
        when(t.getInward()).thenReturn(inward);
        when(t.getOutward()).thenReturn(outward);
        when(t.getStyle()).thenReturn(style);
        return t;
    }

    private static EventType eventType(Long id, String name, boolean system) {
        EventType e = mock(EventType.class);
        when(e.getId()).thenReturn(id);
        when(e.getName()).thenReturn(name);
        when(e.isSystemEventType()).thenReturn(system);
        return e;
    }

    private static ProjectRole projectRole(Long id, String name) {
        ProjectRole r = mock(ProjectRole.class);
        when(r.getId()).thenReturn(id);
        when(r.getName()).thenReturn(name);
        return r;
    }
}
