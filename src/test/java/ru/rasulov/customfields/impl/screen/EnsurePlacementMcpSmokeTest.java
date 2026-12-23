package ru.rasulov.customfields.impl.screen;

import com.atlassian.jira.util.thread.JiraThreadLocalUtil;
import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.applies.ApplyEvent;
import ru.rasulov.common.impl.applies.ApplyJournal;
import ru.rasulov.common.impl.tools.ChangeTools;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.OperationRunner;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;
import ru.rasulov.customfields.impl.CustomFieldTools;
import ru.rasulov.customfields.impl.FieldJournalTestSupport;
import ru.rasulov.customfields.impl.SchemaFit;
import ru.rasulov.customfields.impl.screen.ScreenWorld.NativeTab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.ANCHOR;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.FIELD;

/**
 * LOCAL-021 AC-6 smoke: JSON-RPC -> McpServer -> real CustomFieldTools, FieldScreenServiceImpl, ScreenWriter,
 * OperationRunner and the change journal; only Jira's screens are doubles. One call of {@code add_field_to_screens} with
 * {@code ensurePlacement} puts the field right under the anchor on six screens of two projects (needs adding, needs
 * moving, already in place, no anchor), and one {@code start_operation} writes them.
 */
public class EnsurePlacementMcpSmokeTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    public void oneModePreviewAndOneOperationBringMixedScreensToTheRule() throws Exception {
        ScreenWorld world = new ScreenWorld();
        Semaphore finished = new Semaphore(0);
        int submitted = 0;
        OperationRunner runner = null;
        try {
            // project A (anchor present) and project B (no anchor): create, edit, view screens, and a control screen
            NativeTab aCreate = world.tab(11, "Main", "summary", ANCHOR, "description");
            NativeTab aEdit = world.tab(21, "Main", ANCHOR, "description", FIELD);
            NativeTab aView = world.tab(31, "Main", ANCHOR, FIELD);
            NativeTab bCreate = world.tab(41, "Main", "summary");
            NativeTab bEdit = world.tab(51, "Main", "summary", FIELD);
            NativeTab bView = world.tab(61, "Main", FIELD, "summary");
            NativeTab control = world.tab(71, "Main", "summary", "description");
            world.screen(1, "A create", aCreate);
            world.screen(2, "A edit", aEdit);
            world.screen(3, "A view", aView);
            world.screen(4, "B create", bCreate, world.tab(42, "Details", "labels"));
            world.screen(5, "B edit", bEdit);
            world.screen(6, "B view", bView);
            world.screen(7, "Control", control);

            ToolCatalog catalog = new ToolCatalog(mock(PluginAccessor.class));
            ToolRegistry[] registry = new ToolRegistry[1];
            JiraThreadLocalUtil locals = mock(JiraThreadLocalUtil.class);
            doAnswer(call -> { finished.release(); return null; }).when(locals).postCall(any(org.slf4j.Logger.class));
            ApplyJournal applies = mock(ApplyJournal.class);
            AdministratorGuard guard = new AdministratorGuard(world.authenticationContext, world.permissions,
                    ru.rasulov.common.impl.TestControlSettings.disabled());
            runner = new OperationRunner(world.journal, guard, () -> registry[0], catalog, world.authenticationContext,
                    locals, world.plans, applies);
            CustomFieldTools tools = new CustomFieldTools(mock(ru.rasulov.customfields.api.CustomFieldCreator.class),
                    world.service, mock(ru.rasulov.customfields.api.FieldRequirementService.class),
                    mock(ru.rasulov.customfields.api.FieldConfigurationCloneService.class),
                    mock(ru.rasulov.customfields.impl.assets.AssetsFieldConfiguration.class), guard,
                    mock(ru.rasulov.customfields.api.FieldContextReader.class),
                    mock(ru.rasulov.customfields.api.FieldContextScopeService.class),
                    mock(ru.rasulov.customfields.api.FieldContextCreator.class));
            ChangeTools changes = new ChangeTools(world.journal, guard, runner, world.plans, applies);
            registry[0] = new ToolRegistry(Arrays.asList(tools, changes));
            McpServer server = new McpServer(guard, catalog, registry[0]);

            // the published schema takes exactly this call
            ObjectNode arguments = modeArguments(1, 2, 3, 4, 5, 6);
            JsonNode published = null;
            for (JsonNode each : catalog.mcpTools()) {
                if ("add_field_to_screens".equals(each.get("name").textValue())) published = each.get("inputSchema");
            }
            SchemaFit.assertFits(published, arguments);

            // 1. one preview for all six screens
            JsonNode preview = call(server, "add_field_to_screens", arguments);
            assertEquals(preview.toString(), List.of("WOULD_ADD", "WOULD_MOVE", "ALREADY_OK", "WOULD_ADD", "WOULD_MOVE",
                    "ALREADY_OK"), statuses(preview));
            JsonNode results = preview.get("fields").get(0).get("results");
            assertEquals(JSON.readTree("{\"tabId\":11,\"tabName\":\"Main\",\"place\":\"AFTER\",\"anchor\":\"" + ANCHOR + "\"}"),
                    results.get(0).get("to"));
            assertEquals(JSON.readTree("{\"tabId\":21,\"tabName\":\"Main\",\"position\":2}"), results.get(1).get("from"));
            assertEquals(JSON.readTree("{\"tabId\":21,\"tabName\":\"Main\",\"place\":\"AFTER\",\"anchor\":\"" + ANCHOR + "\"}"),
                    results.get(1).get("to"));
            assertEquals(JSON.readTree("{\"tabId\":31,\"tabName\":\"Main\",\"position\":1}"), results.get(2).get("from"));
            assertFalse(results.get(2).has("to"));
            assertEquals(JSON.readTree("{\"tabId\":41,\"tabName\":\"Main\",\"place\":\"FIRST\"}"), results.get(3).get("to"));
            assertEquals(JSON.readTree("{\"tabId\":51,\"tabName\":\"Main\",\"place\":\"FIRST\"}"), results.get(4).get("to"));
            assertTrue(preview.get("planId").isTextual());
            assertEquals("a preview writes nothing", Arrays.asList("summary", ANCHOR, "description"), aCreate.fieldIds());
            assertEquals(Arrays.asList(ANCHOR, "description", FIELD), aEdit.fieldIds());

            // 2. one operation with that plan
            JsonNode applied = operation(server, start(server, preview.get("planId").textValue()));
            submitted++;
            assertEquals(applied.toString(), "COMPLETED", applied.path("status").asText());
            assertEquals(List.of("ADDED", "MOVED", "ALREADY_OK", "ADDED", "MOVED", "ALREADY_OK"),
                    statuses(applied.get("result")));
            assertEquals(Arrays.asList("summary", ANCHOR, FIELD, "description"), aCreate.fieldIds());
            assertEquals(Arrays.asList(ANCHOR, FIELD, "description"), aEdit.fieldIds());
            assertEquals(Arrays.asList(ANCHOR, FIELD), aView.fieldIds());
            assertEquals(Arrays.asList(FIELD, "summary"), bCreate.fieldIds());
            assertEquals(Arrays.asList(FIELD, "summary"), bEdit.fieldIds());
            assertEquals(Arrays.asList(FIELD, "summary"), bView.fieldIds());
            assertEquals("the control screen is outside the plan", Arrays.asList("summary", "description"),
                    control.fieldIds());
            assertEquals("screens already in place are not written", 0,
                    aView.removes + aView.adds + bView.removes + bView.adds);
            for (NativeTab tab : Arrays.asList(aCreate, aEdit, bCreate, bEdit)) {
                for (int i = 0; i < tab.items.size(); i++) assertEquals(i, tab.items.get(i).getPosition());
            }
            ArgumentCaptor<ApplyEvent> event = ArgumentCaptor.forClass(ApplyEvent.class);
            verify(applies, atLeastOnce()).record(event.capture());
            assertEquals("MIXED", event.getValue().domainStatus);

            // 3. the same call again finds everything in place: no plan to apply
            JsonNode again = call(server, "add_field_to_screens", arguments);
            assertEquals(List.of("ALREADY_OK", "ALREADY_OK", "ALREADY_OK", "ALREADY_OK", "ALREADY_OK", "ALREADY_OK"),
                    statuses(again));
            assertTrue(again.get("planId") == null || again.get("planId").isNull());

            // 4. a layout change between preview and start is PREVIEW_STALE and writes nothing
            java.util.Collections.swap(aEdit.items, 0, 1);
            aEdit.resequence(0);
            JsonNode moveAgain = call(server, "add_field_to_screens", modeArguments(2));
            assertEquals("WOULD_MOVE", statuses(moveAgain).get(0));
            aEdit.insert("labels", 3);
            JsonNode stale = operation(server, start(server, moveAgain.get("planId").textValue()));
            submitted++;
            assertEquals(stale.toString(), "PREVIEW_STALE", stale.path("result").path("errorCode").asText());

            // 5. a wrong shape is an error result, nothing is previewed
            ObjectNode bad = modeArguments(1);
            bad.remove("ensurePlacement");
            JsonNode refused = result(server, "add_field_to_screens", bad);
            assertTrue(refused.toString(), refused.path("isError").asBoolean());
            assertTrue(refused.toString(), refused.toString().contains("ensurePlacement"));
        } finally {
            try {
                if (runner != null) runner.destroy();
                assertTrue("Background workers did not finish before closing AO/HSQL",
                        finished.tryAcquire(submitted, 20, TimeUnit.SECONDS));
            } finally {
                FieldJournalTestSupport.close();
                world.close();
            }
        }
    }

    private static ObjectNode modeArguments(long... screenIds) {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.put("dryRun", true);
        arguments.putArray("fieldIds").add(FIELD);
        arguments.put("ensurePlacement", true);
        ObjectNode placement = arguments.putObject("placement");
        placement.put("anchor", ANCHOR);
        placement.put("fallback", "FIRST");
        ArrayNode screens = arguments.putArray("screens");
        for (long id : screenIds) screens.addObject().put("screenId", id);
        return arguments;
    }

    private static List<String> statuses(JsonNode response) {
        List<String> statuses = new ArrayList<>();
        for (JsonNode result : response.get("fields").get(0).get("results")) statuses.add(result.get("status").textValue());
        return statuses;
    }

    private static String start(McpServer server, String planId) throws Exception {
        ObjectNode apply = JSON.createObjectNode();
        apply.put("dryRun", false);
        apply.put("planId", planId);
        ObjectNode start = JSON.createObjectNode();
        start.put("toolName", "add_field_to_screens");
        start.set("arguments", apply);
        return call(server, "start_operation", start).path("operationId").asText();
    }

    private static JsonNode operation(McpServer server, String operationId) throws Exception {
        ObjectNode args = JSON.createObjectNode();
        args.put("operationId", operationId);
        args.put("waitSeconds", 20);
        return call(server, "get_operation", args);
    }

    private static JsonNode result(McpServer server, String tool, JsonNode args) throws Exception {
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", tool);
        params.set("arguments", args);
        JsonNode response = JSON.readTree(server.handle(request.toString()));
        assertFalse(response.toString(), response.has("error"));
        return response.get("result");
    }

    private static JsonNode call(McpServer server, String tool, JsonNode args) throws Exception {
        JsonNode result = result(server, tool, args);
        assertFalse(result.toString(), result.path("isError").asBoolean());
        return JSON.readTree(result.get("content").get(0).get("text").asText());
    }
}
