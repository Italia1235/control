package ru.rasulov.projects.impl.roles;

import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.util.thread.JiraThreadLocalUtil;
import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import ru.rasulov.common.impl.applies.ApplyEvent;
import ru.rasulov.common.impl.applies.ApplyJournal;
import ru.rasulov.common.impl.tools.ChangeTools;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.OperationRunner;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * JSON-RPC -> ProjectRoleTools -> ProjectRoleMembershipServiceImpl -> OperationRunner -> ChangeJournal (HSQL/AO)
 * -> ApplyJournal audit capture. Covers AC-2 and AC-5 end-to-end through the MCP protocol layer.
 */
public class ProjectRoleMcpSmokeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class Rig implements AutoCloseable {
        final ProjectRoleTestWorld world = new ProjectRoleTestWorld("admin");
        final Semaphore finished = new Semaphore(0);
        final ToolCatalog catalog = new ToolCatalog(mock(PluginAccessor.class));
        final ToolRegistry[] registry = new ToolRegistry[1];
        final ApplyJournal applies = mock(ApplyJournal.class);
        final OperationRunner runner;
        final McpServer server;
        int submitted;

        Rig() {
            JiraThreadLocalUtil locals = mock(JiraThreadLocalUtil.class);
            doAnswer(call -> { finished.release(); return null; }).when(locals).postCall(any(org.slf4j.Logger.class));
            runner = new OperationRunner(world.fixture.journal, world.fixture.guard, () -> registry[0], catalog,
                    mock(JiraAuthenticationContext.class), locals, world.fixture.plans, applies);
            registry[0] = new ToolRegistry(Arrays.asList(
                    new ProjectRoleTools(world.service),
                    new ChangeTools(world.fixture.journal, world.fixture.guard, runner, world.fixture.plans, applies)));
            server = new McpServer(world.fixture.guard, catalog, registry[0]);
        }

        JsonNode apply(String planId) throws Exception {
            ObjectNode args = JSON.createObjectNode();
            args.put("dryRun", false);
            args.put("planId", planId);
            ObjectNode start = JSON.createObjectNode();
            start.put("toolName", "set_project_role_actors");
            start.set("arguments", args);
            JsonNode started = call(server, "start_operation", start);
            String id = started.path("operationId").asText();
            assertFalse(started.path("alreadyStarted").asBoolean());
            submitted++;
            ObjectNode poll = JSON.createObjectNode();
            poll.put("operationId", id);
            poll.put("waitSeconds", 20);
            return call(server, "get_operation", poll);
        }

        @Override
        public void close() throws Exception {
            try {
                runner.destroy();
                assertTrue("Background workers did not finish before closing AO/HSQL",
                        finished.tryAcquire(submitted, 20, TimeUnit.SECONDS));
            } finally {
                world.close();
            }
        }
    }

    @Test
    public void previewStartOperationGetOperationAndApplyJournalAuditWorkEndToEnd() throws Exception {
        try (Rig rig = new Rig()) {
            rig.world.addProject(10001L, "PPU", "Payments");
            rig.world.addRole(10100L, "Tester", "QA");
            rig.world.addUser("uk-u1", "alice", "Alice QA", "alice@secret.invalid", true);
            rig.world.addGroup("ppu-qa", "uk-u1");

            // Preview via MCP JSON-RPC
            ObjectNode previewArgs = JSON.createObjectNode();
            previewArgs.put("dryRun", true);
            previewArgs.put("project", "PPU");
            ArrayNode changes = previewArgs.putArray("changes");
            changes.addObject().put("action", "ADD").put("role", "Tester").put("group", "ppu-qa");
            changes.addObject().put("action", "ADD").put("role", "Tester").put("user", "alice");

            JsonNode preview = call(rig.server, "set_project_role_actors", previewArgs);
            assertEquals("WOULD_CHANGE", preview.path("status").asText());
            String planId = preview.path("planId").asText();
            assertFalse(planId.isEmpty());
            assertEquals(0, rig.world.totalWriteCalls());

            // Direct dryRun=false is blocked by McpServer
            ObjectNode direct = JSON.createObjectNode();
            direct.put("dryRun", false);
            direct.put("planId", planId);
            assertTrue("direct apply must be refused",
                    response(rig.server, "set_project_role_actors", direct).path("isError").asBoolean());
            assertEquals(0, rig.world.totalWriteCalls());

            // Apply through start_operation -> get_operation
            JsonNode terminal = rig.apply(planId);
            assertEquals("COMPLETED", terminal.path("status").asText());
            JsonNode result = terminal.path("result");
            assertEquals("CHANGED", result.path("status").asText());
            assertEquals("PPU", result.path("project").path("key").asText());
            assertEquals(2, result.path("rows").size());
            assertEquals("ADDED", result.path("rows").get(0).path("status").asText());
            assertTrue(result.path("rows").get(0).path("confirmed").asBoolean());
            assertEquals("ADDED", result.path("rows").get(1).path("status").asText());
            assertTrue(result.path("rows").get(1).path("confirmed").asBoolean());
            String resultJson = result.toString();
            assertFalse("no email in operation result", resultJson.contains("email"));
            assertFalse("no secret email value in operation result", resultJson.contains("@secret.invalid"));

            // Actual role state updated
            assertEquals(Collections.singleton("uk-u1"), rig.world.directUserKeys(10001L, 10100L));
            assertEquals(Collections.singleton("ppu-qa"), rig.world.groupNames(10001L, 10100L));

            // ApplyJournal captured actorKey, toolName and PROJECT target
            ArgumentCaptor<ApplyEvent> eventCaptor = ArgumentCaptor.forClass(ApplyEvent.class);
            verify(rig.applies).record(eventCaptor.capture());
            ApplyEvent event = eventCaptor.getValue();
            assertEquals(rig.world.fixture.currentActor.get().getKey(), event.actorKey);
            assertEquals("set_project_role_actors", event.toolName);
            assertEquals("CHANGED", event.domainStatus);
            assertTrue("ApplyEvent targets contain PROJECT PPU",
                    event.targets.stream().anyMatch(t -> "PROJECT".equals(t.type) && "PPU".equals(t.label)));

            // Read back through MCP get_project_roles
            ObjectNode readArgs = JSON.createObjectNode();
            readArgs.put("project", "PPU");
            readArgs.put("role", "Tester");
            readArgs.put("user", "alice");
            JsonNode read = call(rig.server, "get_project_roles", readArgs);
            assertEquals("READ", read.path("status").asText());
            assertEquals(2, read.path("total").asInt());
            assertTrue(read.path("membership").path("direct").asBoolean());
            assertEquals("YES", read.path("membership").path("effective").asText());
            assertFalse(read.toString().contains("email"));
        }
    }

    private static JsonNode call(McpServer server, String tool, JsonNode args) throws Exception {
        JsonNode result = response(server, tool, args);
        assertFalse(result.toString(), result.path("isError").asBoolean());
        return JSON.readTree(result.path("content").get(0).path("text").asText());
    }

    private static JsonNode response(McpServer server, String tool, JsonNode args) throws Exception {
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", tool);
        params.put("arguments", args);
        JsonNode response = JSON.readTree(server.handle(request.toString()));
        assertFalse(response.toString(), response.has("error"));
        return response.path("result");
    }
}
