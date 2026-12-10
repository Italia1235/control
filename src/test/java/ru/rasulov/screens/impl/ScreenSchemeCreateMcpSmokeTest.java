package ru.rasulov.screens.impl;

import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.util.thread.JiraThreadLocalUtil;
import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import ru.rasulov.common.impl.ActionPlanStore;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.applies.ApplyEvent;
import ru.rasulov.common.impl.applies.ApplyJournal;
import ru.rasulov.common.impl.applies.ApplyTarget;
import ru.rasulov.common.impl.tools.ChangeTools;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.OperationRunner;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;
import ru.rasulov.common.impl.undo.UndoTestFixture;
import ru.rasulov.screens.api.IssueTypeScreenSchemeAssigner;
import ru.rasulov.screens.api.IssueTypeScreenSchemeMappingEditor;
import ru.rasulov.screens.api.ProjectOperationScreenAssigner;
import ru.rasulov.screens.api.ScreenContentsReader;
import ru.rasulov.screens.api.ScreenFieldRemover;
import ru.rasulov.screens.api.ScreenLayoutEditor;
import ru.rasulov.screens.api.ScreenSchemeOperationEditor;
import ru.rasulov.screens.api.ScreenSchemeService;
import ru.rasulov.screens.api.StandaloneScreenCreator;

import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * JSON-RPC -> real ScreenTools -> real creator/planner/writer -> OperationRunner -> ChangeJournal on AO/HSQL for
 * {@code create_screen_scheme}. Only Jira's managers are doubles; {@link ScreenSchemeCreateWorld} is the truth.
 */
public class ScreenSchemeCreateMcpSmokeTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOOL = "create_screen_scheme";

    @Test
    public void previewOneConfirmationOneOperationCreatesOneUnconnectedSchemeAndRecordsTheApplyWithItsName() throws Exception {
        ScreenSchemeCreateWorld world = new ScreenSchemeCreateWorld();
        Semaphore finished = new Semaphore(0);
        int submitted = 0;
        OperationRunner runner = null;
        try (UndoTestFixture f = UndoTestFixture.create("admin")) {
            ToolCatalog catalog = new ToolCatalog(mock(PluginAccessor.class));
            ToolRegistry[] registry = new ToolRegistry[1];
            JiraThreadLocalUtil locals = mock(JiraThreadLocalUtil.class);
            doAnswer(call -> { finished.release(); return null; }).when(locals).postCall(any(org.slf4j.Logger.class));
            ApplyJournal applies = mock(ApplyJournal.class);
            runner = new OperationRunner(f.journal, f.guard, () -> registry[0], catalog,
                    mock(JiraAuthenticationContext.class), locals, f.plans, applies);
            ScreenSchemeCreatorImpl creator = new ScreenSchemeCreatorImpl(f.guard, f.locks,
                    new ScreenSchemeCreatePlanner(world.fields, world.screenManager, world.codec),
                    new ScreenSchemeCreateWriter(world.factory, world.fields, world.tops),
                    new PreviewPlanExecutor(f.plans, world.codec));
            registry[0] = new ToolRegistry(Arrays.asList(
                    new ScreenTools(mock(ScreenSchemeService.class), mock(StandaloneScreenCreator.class),
                            mock(ProjectOperationScreenAssigner.class), mock(ScreenContentsReader.class),
                            mock(ScreenFieldRemover.class), mock(ScreenLayoutEditor.class),
                            mock(IssueTypeScreenSchemeMappingEditor.class), mock(ScreenSchemeOperationEditor.class),
                            mock(IssueTypeScreenSchemeAssigner.class), creator,
                            mock(ScreenCatalog.class)),
                    new ChangeTools(f.journal, f.guard, runner, f.plans, applies)));
            McpServer server = new McpServer(f.guard, catalog, registry[0]);
            int schemes = world.storedCount();
            try {
                // 0. a validation failure is an MCP error result with the code, and no plan
                JsonNode taken = response(server, TOOL, preview("Vacation Scheme", "Default screen"));
                assertTrue(taken.toString(), taken.path("isError").asBoolean());
                JsonNode takenBody = JSON.readTree(taken.path("content").get(0).path("text").asText());
                assertEquals("NAME_TAKEN", takenBody.path("errorCode").asText());
                assertEquals(30, takenBody.path("existingScreenSchemeId").asInt());
                assertFalse(takenBody.has("planId") && !takenBody.path("planId").isNull());
                assertTrue(world.calls.isEmpty());

                // 1. ONE preview
                JsonNode preview = call(server, TOOL, preview("Smoke Scheme", "Default screen"));
                assertEquals(preview.toString(), "WOULD_CREATE", preview.path("status").asText());
                assertTrue(preview.path("planId").isTextual());
                // AC-1: the serialized preview carries the plan deadline as expiresAt, under no other name
                ActionPlanStore.Plan issued = f.plans.find(TOOL, "admin", preview.path("planId").asText());
                assertNotNull("the preview's plan is issued", issued);
                assertTrue(preview.toString(), preview.path("expiresAt").isIntegralNumber());
                assertEquals(issued.getExpiresAt(), preview.path("expiresAt").asLong());
                assertFalse(preview.toString(), preview.has("planExpiresAt"));
                assertEquals("Smoke Scheme", preview.path("name").asText());
                assertEquals("DEFAULT", preview.path("rows").get(0).path("operation").asText());
                assertEquals("EXPLICIT", preview.path("rows").get(0).path("source").asText());
                assertEquals("EXPLICIT", preview.path("rows").get(1).path("source").asText());
                assertEquals("VIA_DEFAULT", preview.path("rows").get(2).path("source").asText());
                assertEquals("NOT_ASSIGNED", preview.path("warnings").get(0).path("code").asText());
                assertTrue("a preview writes nothing", world.calls.isEmpty());

                ObjectNode apply = JSON.createObjectNode();
                apply.put("dryRun", false); apply.put("planId", preview.path("planId").asText());
                assertTrue("never applied directly", response(server, TOOL, apply).path("isError").asBoolean());
                assertTrue(world.calls.isEmpty());

                // 2. ONE managed operation; the terminal result is the read-back
                ObjectNode start = JSON.createObjectNode();
                start.put("toolName", TOOL); start.set("arguments", apply);
                String operationId = call(server, "start_operation", start).path("operationId").asText();
                submitted++;
                JsonNode terminal = operation(server, operationId);
                assertEquals(terminal.toString(), "COMPLETED", terminal.path("status").asText());
                JsonNode result = terminal.path("result");
                assertEquals(result.toString(), "CREATED", result.path("status").asText());
                assertTrue(result.path("readBack").asBoolean());
                assertEquals("Smoke Scheme", result.path("name").asText());
                assertEquals(world.created().getId().longValue(), result.path("screenSchemeId").asLong());
                assertEquals("NOT_ASSIGNED", result.path("warnings").get(0).path("code").asText());
                Map<String, Long> expected = new TreeMap<String, Long>();
                expected.put("DEFAULT", 1L); expected.put("CREATE", 2L);
                assertEquals(expected, ScreenSchemeCreateWorld.table(world.created()));
                assertEquals("exactly one new Screen Scheme", schemes + 1, world.storedCount());
                assertEquals("the connected schemes are untouched", 1, world.someTop.getEntities().size());
                verify(world.tops, never()).createIssueTypeScreenScheme(any());
                verify(world.tops, never()).createIssueTypeScreenSchemeEntity(any());
                verify(world.fields, never()).removeFieldScreenScheme(any());

                // 3. the ApplyRecord is written by OperationRunner; its target is the scheme name of type OBJECT
                ArgumentCaptor<ApplyEvent> event = ArgumentCaptor.forClass(ApplyEvent.class);
                verify(applies, atLeastOnce()).record(event.capture());
                ApplyEvent recorded = event.getValue();
                assertEquals(TOOL, recorded.toolName); assertEquals(operationId, recorded.operationRef);
                assertEquals("COMPLETED", recorded.operationState); assertEquals("CREATED", recorded.domainStatus);
                assertEquals(1, recorded.targets.size());
                ApplyTarget target = recorded.targets.get(0);
                assertEquals("OBJECT", target.type); assertEquals("Smoke Scheme", target.label);

                // 4. a reconnect reads the identical persisted result; a replay writes nothing
                McpServer reconnected = new McpServer(f.guard, catalog, registry[0]);
                assertEquals(result, operation(reconnected, operationId).path("result"));
                int writes = world.calls.size();
                JsonNode replay = call(reconnected, "start_operation", start);
                assertTrue(replay.toString(), replay.path("alreadyStarted").asBoolean());
                assertEquals(writes, world.calls.size());

                // 5. forward-only: the journal reports it as non-undoable and undoes nothing
                assertTrue("Background workers did not finish", finished.tryAcquire(submitted, 20, TimeUnit.SECONDS));
                submitted = 0;
                JsonNode rollbackPreview = JSON.valueToTree(f.journal.rollback("admin", operationId, null, null, true, null));
                assertEquals(rollbackPreview.toString(), 0, rollbackPreview.path("steps").size());
                assertEquals(1, rollbackPreview.path("nonUndoableOperations").size());
                assertEquals(TOOL, rollbackPreview.path("nonUndoableOperations").get(0).path("toolName").asText());
                JsonNode rollback = JSON.valueToTree(f.journal.rollback("admin", null, null, null, false, rollbackPreview.path("planId").asText()));
                assertEquals(rollback.toString(), "PARTIAL", rollback.path("status").asText());
                assertEquals(0, rollback.path("undoneSteps").asInt());
                assertEquals(expected, ScreenSchemeCreateWorld.table(world.created()));
                assertEquals("COMPLETED", operation(server, operationId).path("status").asText());
            } finally {
                if (runner != null) runner.destroy();
                assertTrue("Background workers did not finish before closing AO/HSQL",
                        finished.tryAcquire(submitted, 20, TimeUnit.SECONDS));
            }
        }
    }

    private static ObjectNode preview(String name, String defaultScreen) {
        ObjectNode request = JSON.createObjectNode();
        request.put("dryRun", true); request.put("name", name); request.put("description", "Created by the smoke test");
        ObjectNode screens = request.putObject("screens");
        screens.put("DEFAULT", defaultScreen); screens.put("CREATE", "2");
        return request;
    }

    private static JsonNode operation(McpServer server, String operationId) throws Exception {
        ObjectNode args = JSON.createObjectNode();
        args.put("operationId", operationId); args.put("waitSeconds", 20);
        return call(server, "get_operation", args);
    }

    private static JsonNode call(McpServer server, String tool, JsonNode args) throws Exception {
        JsonNode result = response(server, tool, args);
        assertFalse(result.toString(), result.path("isError").asBoolean());
        return JSON.readTree(result.path("content").get(0).path("text").asText());
    }

    private static JsonNode response(McpServer server, String tool, JsonNode args) throws Exception {
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0"); request.put("id", 1); request.put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", tool); params.set("arguments", args);
        JsonNode response = JSON.readTree(server.handle(request.toString()));
        assertFalse(response.toString(), response.has("error"));
        return response.path("result");
    }
}
