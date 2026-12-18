package ru.rasulov.common.impl.tools;

import com.atlassian.plugin.Plugin;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.plugin.PluginInformation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.Logger;
import ru.rasulov.common.api.dto.ProjectRef;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.BusyException;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The MCP protocol a tool server needs, against a registry with tools made for the test. */
public class McpServerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AdministratorGuard guard = mock(AdministratorGuard.class);
    private final Map<String, JsonNode> received = new LinkedHashMap<String, JsonNode>();
    private McpServer server;

    @Before
    public void setUp() {
        Plugin plugin = mock(Plugin.class);
        PluginInformation information = mock(PluginInformation.class);
        when(information.getVersion()).thenReturn("1.2.3");
        when(plugin.getPluginInformation()).thenReturn(information);
        PluginAccessor accessor = mock(PluginAccessor.class);
        when(accessor.getPlugin(ToolCatalog.PLUGIN_KEY)).thenReturn(plugin);

        ToolProvider provider = () -> {
            Map<String, ToolCall> tools = new LinkedHashMap<String, ToolCall>();
            tools.put("get_operation", arguments -> undoPayload());
            tools.put("assign_workflow", arguments -> undoPayload());
            tools.put("get_resolutions", arguments -> {
                received.put("get_resolutions", arguments);
                char[] text = new char[arguments.get("size").asInt()];
                java.util.Arrays.fill(text, 'x');
                return new String(text);
            });
            tools.put("list_projects", arguments -> {
                received.put("list_projects", arguments);
                return new ProjectRef("ABC", "Alpha");
            });
            tools.put("list_issue_types", arguments -> {
                throw new InvalidRequestException("nope, bad arguments");
            });
            tools.put("list_statuses", arguments -> {
                throw new BusyException("busy");
            });
            tools.put("configure_workflow", arguments -> {
                throw new IllegalStateException("Jira text that must not leak");
            });
            return tools;
        };
        server = new McpServer(guard, new ToolCatalog(accessor), new ToolRegistry(Collections.singletonList(provider)));
    }

    private JsonNode send(String json) throws Exception {
        String answer = server.handle(json);
        return answer == null ? null : MAPPER.readTree(answer);
    }

    private JsonNode call(String tool, String arguments) throws Exception {
        return send("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\""
                + (arguments == null ? "" : ",\"arguments\":" + arguments) + "}}");
    }

    // --- handshake -----------------------------------------------------------------------------------------------

    @Test
    public void initializeAnswersWithTheClientsVersionTheToolsCapabilityTheServerVersionAndTheRules() throws Exception {
        JsonNode answer = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":"
                + "{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"kilo\"}}}");

        assertEquals("2.0", answer.get("jsonrpc").textValue());
        assertEquals(1, answer.get("id").intValue());
        JsonNode result = answer.get("result");
        assertEquals("2025-03-26", result.get("protocolVersion").textValue());
        assertNotNull(result.get("capabilities").get("tools"));
        assertEquals("1.2.3", result.get("serverInfo").get("version").textValue());
        assertFalse(result.get("instructions").textValue().trim().isEmpty());
    }

    @Test
    public void aProtocolVersionThisServerDoesNotKnowGetsTheNewestOne() throws Exception {
        JsonNode answer = send("{\"jsonrpc\":\"2.0\",\"id\":\"a\",\"method\":\"initialize\",\"params\":"
                + "{\"protocolVersion\":\"2099-01-01\"}}");

        assertEquals(McpServer.NEWEST_PROTOCOL, answer.get("result").get("protocolVersion").textValue());
        assertEquals("a string id is answered as it came", "a", answer.get("id").textValue());
    }

    @Test
    public void notificationsAreNotAnswered() throws Exception {
        assertNull(send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
        assertNull("an unknown notification is not an error either", send("{\"jsonrpc\":\"2.0\",\"method\":\"whatever\"}"));
        assertNull("an answer of the client is ignored", send("{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{}}"));
    }

    @Test
    public void pingAnswersWithAnEmptyResult() throws Exception {
        JsonNode answer = send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}");

        assertEquals(0, answer.get("result").size());
    }

    // --- tools ---------------------------------------------------------------------------------------------------

    @Test
    public void toolsListHasEveryToolWithItsSchemaAndAnnotations() throws Exception {
        JsonNode tools = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").get("result").get("tools");

        assertEquals("list_projects", tools.get(0).get("name").textValue());
        assertNotNull(tools.get(0).get("inputSchema"));
        assertTrue(tools.get(0).get("annotations").get("readOnlyHint").booleanValue());
    }

    @Test
    public void listenerKnowledgeToolsAreAdvertisedAsReadOnlyWithTheirContextArguments() throws Exception {
        JsonNode expectedKinds = MAPPER.readTree("[\"select\",\"listener\",\"post_function\",\"validator\",\"condition\","
                + "\"behaviour\",\"scheduled_job\",\"script_field\",\"jql_function\",\"mail_handler\",\"rest_endpoint\","
                + "\"fragment\",\"console\"]");
        JsonNode tools = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").at("/result/tools");
        Map<String, JsonNode> knowledge = new LinkedHashMap<>();
        for (JsonNode tool : tools) {
            String name = tool.path("name").asText();
            if (name.startsWith("get_scriptrunner_") || name.equals("search_scriptrunner_knowledge")) {
                knowledge.put(name, tool);
                assertTrue(name, tool.at("/annotations/readOnlyHint").asBoolean());
            }
        }
        assertEquals(java.util.Set.of("get_scriptrunner_knowledge", "search_scriptrunner_knowledge"), knowledge.keySet());
        JsonNode search = knowledge.get("search_scriptrunner_knowledge").at("/inputSchema/properties");
        assertEquals(expectedKinds, search.at("/kind/enum"));
        assertTrue(search.at("/types/items/enum").valueStream().anyMatch(type -> "reference".equals(type.asText())));
        assertFalse(search.has("query"));
        JsonNode get = knowledge.get("get_scriptrunner_knowledge").path("inputSchema");
        assertEquals(expectedKinds, get.at("/properties/kind/enum"));
        java.util.Set<String> required = new java.util.HashSet<>();
        get.path("required").forEach(field -> required.add(field.asText()));
        assertEquals(java.util.Set.of("kind", "target", "kbVersion", "ids"), required);
        assertEquals(5, get.at("/properties/ids/maxItems").asInt());
    }

    @Test
    public void aToolResultIsTheJsonOfTheServiceAnswerAsTextAndNotAnError() throws Exception {
        JsonNode result = call("list_projects", "{\"query\":\"a\"}").get("result");

        assertFalse(result.get("isError").booleanValue());
        assertEquals("text", result.get("content").get(0).get("type").textValue());
        JsonNode payload = MAPPER.readTree(result.get("content").get(0).get("text").textValue());
        assertEquals("ABC", payload.get("key").textValue());
    }

    @Test
    public void aCallWithoutArgumentsGetsAnEmptyObject() throws Exception {
        call("list_projects", null);

        assertEquals(0, received.get("list_projects").size());
    }

    @Test
    public void aRefusedCallIsAnErrorResultWithTheMessageForTheModel() throws Exception {
        JsonNode bad = call("list_issue_types", "{}").get("result");
        JsonNode busy = call("list_statuses", "{}").get("result");

        assertTrue(bad.get("isError").booleanValue());
        assertEquals("nope, bad arguments", bad.get("content").get(0).get("text").textValue());
        assertTrue(busy.get("isError").booleanValue());
        assertEquals("busy", busy.get("content").get(0).get("text").textValue());
    }

    @Test
    public void aBugInAToolIsAnErrorResultWithoutTheTextOfTheException() throws Exception {
        JsonNode result = call("configure_workflow", "{}").get("result");

        assertTrue(result.get("isError").booleanValue());
        assertFalse(result.get("content").get(0).get("text").textValue().contains("must not leak"));
    }

    @Test
    public void anUnknownToolIsAnInvalidParamsError() throws Exception {
        JsonNode answer = call("drop_database", "{}");

        assertEquals(McpServer.INVALID_PARAMS, answer.get("error").get("code").intValue());
        assertEquals(7, answer.get("id").intValue());
        assertNull(answer.get("result"));
    }

    @Test
    public void frozenCommandsCannotBeCalledEvenWhenTheirInternalHandlersExist() throws Exception {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        Map<String, ToolCall> internal = new LinkedHashMap<String, ToolCall>();
        for (String name : java.util.Arrays.asList("rollback_changes", "cancel_operation",
                "create_change_session", "list_change_sessions", "begin_change_set",
                "finish_change_set", "list_session_changes")) {
            internal.put(name, arguments -> {
                calls.incrementAndGet();
                return Collections.emptyMap();
            });
        }
        server = new McpServer(guard, new ToolCatalog(mock(PluginAccessor.class)),
                new ToolRegistry(Collections.singletonList(() -> internal)));
        for (String name : internal.keySet()) {
            JsonNode answer = call(name, "{}");
            assertEquals(name, McpServer.INVALID_PARAMS, answer.path("error").path("code").asInt());
            assertNull(answer.get("result"));
        }
        assertEquals(0, calls.get());
    }

    @Test
    public void argumentsThatAreNotAnObjectAreRefused() throws Exception {
        assertEquals(McpServer.INVALID_PARAMS, call("list_projects", "[1]").get("error").get("code").intValue());
        JsonNode noName = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{}}");
        assertEquals(McpServer.INVALID_PARAMS, noName.get("error").get("code").intValue());
    }

    // --- errors of the protocol ----------------------------------------------------------------------------------

    @Test
    public void anUnknownMethodWithAnIdIsMethodNotFound() throws Exception {
        JsonNode answer = send("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"resources/list\"}");

        assertEquals(McpServer.METHOD_NOT_FOUND, answer.get("error").get("code").intValue());
        assertEquals(5, answer.get("id").intValue());
    }

    @Test
    public void aBodyThatIsNotJsonIsAParseErrorWithANullId() throws Exception {
        JsonNode answer = send("{not json");

        assertEquals(McpServer.PARSE_ERROR, answer.get("error").get("code").intValue());
        assertTrue(answer.get("id").isNull());
        assertEquals(McpServer.PARSE_ERROR, send("").get("error").get("code").intValue());
    }

    @Test
    public void aMessageThatIsNotAnObjectOrHasNoMethodIsAnInvalidRequest() throws Exception {
        assertEquals(McpServer.INVALID_REQUEST, send("42").get("error").get("code").intValue());
        assertEquals(McpServer.INVALID_REQUEST, send("{\"id\":1}").get("error").get("code").intValue());
    }

    @Test
    public void aBatchIsAnsweredMessageByMessageWithoutTheNotifications() throws Exception {
        JsonNode answers = send("[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"},"
                + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"},"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}]");

        assertEquals(2, answers.size());
        assertEquals(1, answers.get(0).get("id").intValue());
        assertEquals(2, answers.get(1).get("id").intValue());
        assertNull("a batch of notifications has no answer", send("[{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}]"));
    }

    @Test
    public void nothingIsServedToAnyoneButAnAdministrator() throws Exception {
        when(guard.requireAdministrator()).thenThrow(new AccessException("no", false));

        try {
            send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}");
            fail("expected AccessException");
        } catch (AccessException expected) {
            assertTrue(received.isEmpty());
        }
    }

    @Test
    public void confirmedPreviewCannotBypassManagedOperationThroughDirectMcpApply() throws Exception {
        for (String name : java.util.Arrays.asList("configure_workflow", "update_field_contexts", "create_field_context")) {
            java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
            ToolProvider domain = () -> Collections.singletonMap(name, args -> {
                writes.incrementAndGet();
                return Collections.singletonMap("status", "UPDATED");
            });
            server = new McpServer(guard, new ToolCatalog(mock(PluginAccessor.class)),
                    new ToolRegistry(Collections.singletonList(domain)));
            JsonNode result = call(name, "{\"dryRun\":false,\"planId\":\"confirmed-plan\"}").get("result");
            assertNotNull(name + " must be published and refuse direct apply", result);
            assertTrue(result.get("isError").booleanValue());
            assertEquals(0, writes.get());
        }
    }

    // --- bounded transport ---------------------------------------------------------------------------------------

    @Test
    public void anOversizeRequestIsRefusedWithoutRunningAnyTool() throws Exception {
        String padding = new String(new char[McpLimits.MAX_REQUEST_CHARS]).replace('\0', ' ');
        JsonNode answer = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":"
                + "\"list_projects\",\"arguments\":{\"query\":\"a\"}}}" + padding);

        assertEquals(McpServer.INVALID_REQUEST, answer.get("error").get("code").intValue());
        assertTrue(answer.get("error").get("message").textValue().contains("too large"));
        assertFalse(received.containsKey("list_projects"));
    }

    @Test
    public void excessiveJsonNestingIsRejectedBeforeRunningAnyTool() throws Exception {
        String nested = "[".repeat(1100) + "0" + "]".repeat(1100);
        JsonNode answer = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"list_projects\",\"arguments\":{\"query\":" + nested + "}}}");

        assertEquals(McpServer.PARSE_ERROR, answer.path("error").path("code").intValue());
        assertTrue(answer.path("id").isNull());
        assertFalse(received.containsKey("list_projects"));
    }

    @Test
    public void aBatchOverTheLimitIsRefusedWhole() throws Exception {
        JsonNode answer = send(pings(McpLimits.MAX_BATCH_MESSAGES + 1));

        assertEquals(McpServer.INVALID_REQUEST, answer.get("error").get("code").intValue());
        assertTrue(answer.get("error").get("message").textValue().contains("batch"));
    }

    @Test
    public void aBatchAtTheLimitIsAnswered() throws Exception {
        assertEquals(McpLimits.MAX_BATCH_MESSAGES, send(pings(McpLimits.MAX_BATCH_MESSAGES)).size());
    }

    private static String pings(int count) {
        StringBuilder batch = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            batch.append(i == 0 ? "" : ",").append("{\"jsonrpc\":\"2.0\",\"id\":").append(i)
                    .append(",\"method\":\"ping\"}");
        }
        return batch.append("]").toString();
    }

    @Test
    public void aReadResultOverTheLimitIsAnExplicitErrorNotATruncatedList() throws Exception {
        JsonNode result = call("get_resolutions", "{\"size\":" + (McpLimits.MAX_READ_RESULT_CHARS + 1) + "}")
                .get("result");

        assertTrue(result.get("isError").booleanValue());
        String text = result.get("content").get(0).get("text").textValue();
        assertTrue(text, text.contains("too large"));
        assertTrue("the oversize payload must not be echoed", text.length() < 2000);
    }

    @Test
    public void aReadResultWithinTheLimitIsReturnedWhole() throws Exception {
        JsonNode result = call("get_resolutions", "{\"size\":1000}").get("result");

        assertFalse(result.get("isError").booleanValue());
    }

    private static Map<String, Object> undoPayload() {
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("name", "a");
        item.put("undoWarning", "This scope cannot be rolled back through Undo");
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("results", Collections.singletonList(item));
        result.put("undoWarning", "Cannot be undone");
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("operationId", "op");
        payload.put("status", "COMPLETED");
        payload.put("rollbackRequested", false);
        payload.put("undoExpiresAt", 123L);
        payload.put("result", result);
        return payload;
    }

    @Test
    public void undoDetailsOfAnyDepthNeverReachTheModelWhateverTheTool() throws Exception {
        for (String tool : new String[] {"get_operation", "assign_workflow"}) {
            String text = call(tool, "{\"operationId\":\"x\",\"dryRun\":true}").get("result").get("content").get(0)
                    .get("text").textValue();

            assertFalse(tool + ": " + text, text.toLowerCase().contains("undo"));
            assertFalse(tool + ": " + text, text.contains("rollback"));
            assertTrue(tool + ": " + text, text.contains("\"status\":\"COMPLETED\"") && text.contains("\"name\":\"a\""));
        }
    }

    // --- trace (GH-11) ---------------------------------------------------------------------------------------------

    private static final String TRACE_LOGGER = "ru.rasulov.control.mcp.trace";
    private static void assertNotEquals(String unexpected, String actual) {
        assertFalse("must differ: " + actual, unexpected.equals(actual));
    }

    private static final Pattern UUID_RE =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern HASH_RE = Pattern.compile("sha256:[0-9a-f]{16}");
    private static final List<String> DISPATCH_KEYS = Arrays.asList("dispatch", "attempt", "session", "rpcId", "batch",
            "method", "tool", "args", "outcome", "ms");

    /**
     * Collects what is logged to the trace logger while the test runs. The unit-test classpath has no SLF4J provider,
     * so the logger of {@link McpTrace} is swapped for one that records every message and its level.
     */
    private static final class TraceCapture implements AutoCloseable {
        final List<String> lines = new ArrayList<String>();
        final List<String> levels = new ArrayList<String>();
        private final Logger previous;

        TraceCapture() {
            Logger recording = mock(Logger.class, invocation -> {
                String method = invocation.getMethod().getName();
                if (method.startsWith("is") && method.endsWith("Enabled")) {
                    return "isInfoEnabled".equals(method);
                }
                if (invocation.getArguments().length > 0 && invocation.getArguments()[0] instanceof String) {
                    lines.add((String) invocation.getArguments()[0]);
                    levels.add(method.toUpperCase(Locale.ROOT));
                }
                return null;
            });
            previous = McpTrace.useLogger(recording);
        }

        void clear() {
            lines.clear();
            levels.clear();
        }

        @Override
        public void close() {
            McpTrace.useLogger(previous);
        }
    }

    private static Map<String, String> fields(String line) {
        Map<String, String> fields = new LinkedHashMap<String, String>();
        for (String part : line.substring("mcp ".length()).split(" ")) {
            int eq = part.indexOf('=');
            fields.put(part.substring(0, eq), part.substring(eq + 1));
        }
        return fields;
    }

    private static String sha16(String text) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder("sha256:");
        for (int i = 0; i < 8; i++) {
            hex.append(String.format("%02x", hash[i]));
        }
        return hex.toString();
    }

    private static Map<String, String> only(TraceCapture capture) {
        assertEquals(capture.lines.toString(), 1, capture.lines.size());
        assertEquals("INFO", capture.levels.get(0));
        assertTrue(capture.lines.get(0), capture.lines.get(0).startsWith("mcp dispatch="));
        return fields(capture.lines.get(0));
    }

    private String argsFingerprint(TraceCapture capture, String arguments) throws Exception {
        capture.clear();
        call("list_projects", arguments);
        String args = only(capture).get("args");
        assertTrue(args, HASH_RE.matcher(args).matches());
        return args;
    }

    private ToolCatalog catalogForTest() {
        Plugin plugin = mock(Plugin.class);
        PluginInformation information = mock(PluginInformation.class);
        when(information.getVersion()).thenReturn("1.2.3");
        when(plugin.getPluginInformation()).thenReturn(information);
        PluginAccessor accessor = mock(PluginAccessor.class);
        when(accessor.getPlugin(ToolCatalog.PLUGIN_KEY)).thenReturn(plugin);
        return new ToolCatalog(accessor);
    }

    @Test
    public void ac1_oneInfoLineWithTheFieldsInOrderForAToolCall() throws Exception {
        assertEquals("the name an administrator raises to INFO", TRACE_LOGGER, McpTrace.LOGGER);
        try (TraceCapture capture = new TraceCapture()) {
            call("list_projects", "{\"a\":1}");

            Map<String, String> line = only(capture);
            assertEquals(DISPATCH_KEYS, new ArrayList<String>(line.keySet()));
            assertTrue(UUID_RE.matcher(line.get("dispatch")).matches());
            assertTrue(UUID_RE.matcher(line.get("attempt")).matches());
            assertEquals("-", line.get("session"));
            assertEquals("7", line.get("rpcId"));
            assertEquals("1/1", line.get("batch"));
            assertEquals("tools/call", line.get("method"));
            assertEquals("list_projects", line.get("tool"));
            assertTrue(HASH_RE.matcher(line.get("args")).matches());
            assertEquals("ok", line.get("outcome"));
            assertTrue(line.get("ms"), line.get("ms").matches("\\d+"));
        }
    }

    @Test
    public void ac1_outcomesOfToolErrorsRpcErrorsPingAndNotifications() throws Exception {
        try (TraceCapture capture = new TraceCapture()) {
            for (String tool : new String[] {"list_issue_types", "list_statuses", "configure_workflow"}) {
                capture.clear();
                call(tool, "{}");
                assertEquals(tool, "tool_error", only(capture).get("outcome"));
                assertEquals(tool, tool, only(capture).get("tool"));
            }

            capture.clear();
            call("no_such_tool", "{}");
            assertEquals("rpc_error", only(capture).get("outcome"));

            capture.clear();
            send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}");
            Map<String, String> ping = only(capture);
            assertEquals("ping", ping.get("method"));
            assertEquals("-", ping.get("tool"));
            assertEquals("-", ping.get("args"));
            assertEquals("ok", ping.get("outcome"));
            assertEquals("2", ping.get("rpcId"));

            capture.clear();
            send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            Map<String, String> notification = only(capture);
            assertEquals("-", notification.get("rpcId"));
            assertEquals("no_reply", notification.get("outcome"));
            assertEquals("notifications/initialized", notification.get("method"));
        }
    }

    @Test
    public void ac2_aBatchGetsOneAttemptAndOneDispatchPerMessage() throws Exception {
        try (TraceCapture capture = new TraceCapture()) {
            send("[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"},"
                    + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"list_projects\"}},"
                    + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}]");

            assertEquals(capture.lines.toString(), 3, capture.lines.size());
            Map<String, String> first = fields(capture.lines.get(0));
            Map<String, String> second = fields(capture.lines.get(1));
            Map<String, String> third = fields(capture.lines.get(2));
            assertEquals("1/3", first.get("batch"));
            assertEquals("2/3", second.get("batch"));
            assertEquals("3/3", third.get("batch"));
            assertEquals(first.get("attempt"), second.get("attempt"));
            assertEquals(first.get("attempt"), third.get("attempt"));
            assertEquals(3, new HashSet<String>(Arrays.asList(first.get("dispatch"), second.get("dispatch"),
                    third.get("dispatch"))).size());
            assertEquals("ping", first.get("method"));
            assertEquals("list_projects", second.get("tool"));
            assertEquals("no_reply", third.get("outcome"));
        }
    }

    @Test
    public void ac3_aTransportRepeatAndANewDecisionAreToldApart() throws Exception {
        try (TraceCapture capture = new TraceCapture()) {
            String body = "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"list_projects\","
                    + "\"arguments\":{\"a\":1}}}";
            server.handle(body, "s-1");
            server.handle(body, "s-1");
            server.handle(body.replace("\"id\":5", "\"id\":6"), "s-1");

            assertEquals(capture.lines.toString(), 3, capture.lines.size());
            Map<String, String> first = fields(capture.lines.get(0));
            Map<String, String> repeat = fields(capture.lines.get(1));
            Map<String, String> next = fields(capture.lines.get(2));
            for (Map<String, String> line : Arrays.asList(first, repeat, next)) {
                assertEquals("s-1", line.get("session"));
                assertEquals("list_projects", line.get("tool"));
                assertEquals(first.get("args"), line.get("args"));
            }
            assertEquals("5", first.get("rpcId"));
            assertEquals("5", repeat.get("rpcId"));
            assertNotEquals(first.get("attempt"), repeat.get("attempt"));
            assertNotEquals(first.get("dispatch"), repeat.get("dispatch"));
            assertEquals("6", next.get("rpcId"));
            assertNotEquals(first.get("attempt"), next.get("attempt"));
        }
    }

    @Test
    public void ac4_theArgumentsFingerprintIsCanonical() throws Exception {
        try (TraceCapture capture = new TraceCapture()) {
            String nested = argsFingerprint(capture, "{\"a\":1,\"b\":{\"x\":1,\"y\":2}}");
            assertEquals(nested, argsFingerprint(capture, "{\"b\":{\"y\":2,\"x\":1},\"a\":1}"));
            assertNotEquals(argsFingerprint(capture, "{\"a\":1}"), argsFingerprint(capture, "{\"a\":2}"));
            assertNotEquals(argsFingerprint(capture, "{\"a\":[1,2]}"), argsFingerprint(capture, "{\"a\":[2,1]}"));
            assertNotEquals(nested, argsFingerprint(capture, "{\"a\":1,\"b\":{\"x\":1,\"y\":3}}"));
            assertEquals(argsFingerprint(capture, null), argsFingerprint(capture, "{}"));
            assertEquals(sha16("{}"), argsFingerprint(capture, "{}"));
        }
    }

    @Test
    public void ac5_theTraceHoldsNoArgumentValuesResultsPlansOrExceptionText() throws Exception {
        Map<String, ToolCall> tools = new LinkedHashMap<String, ToolCall>();
        tools.put("get_resolutions", arguments -> "RESULT-MARKER-3");
        tools.put("configure_workflow", arguments -> {
            throw new IllegalStateException("EXCEPTION-MARKER-5");
        });
        McpServer marked = new McpServer(guard, catalogForTest(),
                new ToolRegistry(Collections.singletonList((ToolProvider) () -> tools)));
        try (TraceCapture capture = new TraceCapture()) {
            String arguments = "{\"script\":\"SECRET-MARKER-1\",\"planId\":\"PLAN-MARKER-2\"}";
            String ok = marked.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                    + "{\"name\":\"get_resolutions\",\"arguments\":" + arguments + "}}");
            marked.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                    + "{\"name\":\"configure_workflow\",\"arguments\":" + arguments + "}}");

            assertTrue(ok, ok.contains("RESULT-MARKER-3"));
            assertEquals(capture.lines.toString(), 2, capture.lines.size());
            String all = String.join("\n", capture.lines);
            for (String marker : new String[] {"SECRET-MARKER-1", "PLAN-MARKER-2", "RESULT-MARKER-3",
                    "EXCEPTION-MARKER-5", "planId", "script"}) {
                assertFalse(marker + " leaked: " + all, all.contains(marker));
            }
        }
    }

    @Test
    public void ac5_clientValuesThatCouldBreakALogLineAreHashed() throws Exception {
        String longValue = String.join("", Collections.nCopies(129, "a"));
        String[] unsafe = {"a b", "x\r\ny", longValue};
        try (TraceCapture capture = new TraceCapture()) {
            for (String value : unsafe) {
                String quoted = MAPPER.writeValueAsString(value);
                capture.clear();
                server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", value);
                assertEquals(sha16(value), only(capture).get("session"));
                assertFalse(capture.lines.get(0).contains("\n") || capture.lines.get(0).contains("\r"));

                capture.clear();
                send("{\"jsonrpc\":\"2.0\",\"id\":" + quoted + ",\"method\":\"ping\"}");
                assertEquals(sha16(value), only(capture).get("rpcId"));
                assertFalse(capture.lines.get(0).contains("\n") || capture.lines.get(0).contains("\r"));

                capture.clear();
                send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":" + quoted + "}}");
                Map<String, String> unknown = only(capture);
                assertEquals(sha16(value), unknown.get("tool"));
                assertEquals("rpc_error", unknown.get("outcome"));
                assertFalse(capture.lines.get(0).contains("\n") || capture.lines.get(0).contains("\r"));
            }
            capture.clear();
            send("{\"jsonrpc\":\"2.0\",\"id\":\"req-1.a:b/c_d\",\"method\":\"ping\"}");
            assertEquals("a safe string id stays comparable as it is", "req-1.a:b/c_d", only(capture).get("rpcId"));

            capture.clear();
            send("{\"jsonrpc\":\"2.0\",\"id\":1.5,\"method\":\"ping\"}");
            assertEquals(sha16("1.5"), only(capture).get("rpcId"));
        }
    }

    @Test
    public void ac6_aToolCallResultCarriesTheIdsOfItsTraceLine() throws Exception {
        try (TraceCapture capture = new TraceCapture()) {
            for (String tool : new String[] {"list_projects", "list_issue_types"}) {
                capture.clear();
                JsonNode result = call(tool, "{}").get("result");
                Map<String, String> line = only(capture);
                JsonNode meta = result.get("_meta");
                assertNotNull(tool, meta);
                assertEquals(line.get("dispatch"), meta.get("ru.rasulov.control/dispatch").textValue());
                assertEquals(line.get("attempt"), meta.get("ru.rasulov.control/attempt").textValue());
                assertEquals(tool.equals("list_projects") ? "ok" : "tool_error", line.get("outcome"));
                assertEquals(tool.equals("list_issue_types"), result.get("isError").booleanValue());
                assertEquals("text", result.get("content").get(0).get("type").textValue());
            }
            for (String message : new String[] {
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}",
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}",
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"}) {
                assertNull(message, send(message).get("result").get("_meta"));
            }
            JsonNode error = call("no_such_tool", "{}");
            assertNull(error.get("result"));
            assertNull(error.get("error").get("_meta"));
        }
    }

    @Test
    public void ac7_anOperationIdOfTheResultIsTracedOnlyForTheOperationTools() throws Exception {
        try (TraceCapture capture = new TraceCapture()) {
            call("get_operation", "{\"operationId\":\"ignored\",\"planId\":\"PLAN-MARKER-2\"}");
            String line = capture.lines.get(0);
            assertTrue(line, line.endsWith(" operationId=op"));
            assertFalse(line, line.contains("PLAN-MARKER-2") || line.contains("planId"));

            capture.clear();
            call("list_projects", "{}");
            assertFalse(capture.lines.get(0), capture.lines.get(0).contains("operationId"));
        }
    }

    @Test
    public void ac8_aRequestRefusedBeforeParsingIsOneLineWithoutTheBody() throws Exception {
        String[] bodies = {String.join("", Collections.nCopies(McpLimits.MAX_REQUEST_CHARS + 1, "x")),
                "BODY-MARKER{", "", pings(McpLimits.MAX_BATCH_MESSAGES + 1)};
        String[] reasons = {"too_large", "parse", "parse", "batch_limit"};
        try (TraceCapture capture = new TraceCapture()) {
            for (int i = 0; i < bodies.length; i++) {
                capture.clear();
                String answer = server.handle(bodies[i], "s-8");

                assertNotNull(answer);
                assertNotNull(MAPPER.readTree(answer).get("error"));
                assertEquals(capture.lines.toString(), 1, capture.lines.size());
                assertEquals("INFO", capture.levels.get(0));
                assertTrue(capture.lines.get(0), capture.lines.get(0).startsWith("mcp dispatch=- attempt="));
                Map<String, String> line = fields(capture.lines.get(0));
                assertEquals(Arrays.asList("dispatch", "attempt", "session", "rejected", "chars", "ms"),
                        new ArrayList<String>(line.keySet()));
                assertTrue(UUID_RE.matcher(line.get("attempt")).matches());
                assertEquals("s-8", line.get("session"));
                assertEquals(reasons[i], line.get("rejected"));
                assertEquals(String.valueOf(bodies[i].length()), line.get("chars"));
                assertTrue(line.get("ms").matches("\\d+"));
                assertFalse(capture.lines.get(0), capture.lines.get(0).contains("BODY-MARKER"));
            }
        }
    }
}
