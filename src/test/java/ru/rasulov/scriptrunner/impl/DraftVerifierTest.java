package ru.rasulov.scriptrunner.impl;

import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.Test;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;

public class DraftVerifierTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOOL = "check_scriptrunner_draft";
    private static final String JIRA = "10.3.24";
    private static final String SR = "9.47.0";
    private static final String POST_FUNCTION_SR = "9.46.0";
    private static final List<String> CONCRETE_KINDS = List.of(
            "listener", "post_function", "validator", "condition",
            "behaviour", "scheduled_job", "script_field", "jql_function",
            "mail_handler", "rest_endpoint", "fragment", "console");

    private final KnowledgeCorpus corpus = KnowledgeCorpus.load();
    private final AtomicReference<KnowledgeTools.Instance> instance = new AtomicReference<>(
            new KnowledgeTools.Instance(JIRA, new KnowledgeTools.ScriptRunner(true, true, SR)));

    private McpServer newServer() {
        KnowledgeTools tools = KnowledgeToolsTest.offlineTools(instance::get, corpus);
        return new McpServer(mock(AdministratorGuard.class), new ToolCatalog(mock(PluginAccessor.class)),
                new ToolRegistry(List.of(tools)));
    }

    private ObjectNode req(String kind, String source) {
        ObjectNode node = JSON.createObjectNode();
        node.put("kind", kind);
        node.putObject("target").put("jira", JIRA).put("scriptRunner", SR);
        node.put("kbVersion", corpus.version());
        node.put("source", source);
        return node;
    }

    private String rawCall(McpServer server, ObjectNode args) throws Exception {
        ObjectNode rpc = JSON.createObjectNode();
        rpc.put("jsonrpc", "2.0");
        rpc.put("id", 1);
        rpc.put("method", "tools/call");
        ObjectNode params = rpc.putObject("params");
        params.put("name", TOOL);
        params.set("arguments", args);
        return server.handle(JSON.writeValueAsString(rpc));
    }

    private JsonNode callResult(McpServer server, ObjectNode args) throws Exception {
        String raw = rawCall(server, args);
        JsonNode root = JSON.readTree(raw);
        assertFalse("Expected MCP result, got: " + raw, root.path("result").isMissingNode());
        return root.path("result");
    }

    private JsonNode ok(McpServer server, ObjectNode args) throws Exception {
        JsonNode result = callResult(server, args);
        assertFalse("Expected isError=false, got: " + result, result.path("isError").asBoolean(true));
        return JSON.readTree(result.at("/content/0/text").asText());
    }

    private String fail(McpServer server, ObjectNode args, String... expectedFragments) throws Exception {
        JsonNode result = callResult(server, args);
        assertTrue("Expected isError=true, got: " + result, result.path("isError").asBoolean(false));
        String message = result.at("/content/0/text").asText();
        for (String fragment : expectedFragments) {
            assertTrue("Expected '" + fragment + "' in: " + message, message.contains(fragment));
        }
        return message;
    }

    private record ExpectedFinding(String ruleId, String fixCardId) {
        static ExpectedFinding of(String ruleId) { return new ExpectedFinding(ruleId, null); }
        static ExpectedFinding withFix(String ruleId, String fixCardId) { return new ExpectedFinding(ruleId, fixCardId); }
    }

    private static void assertExactResult(JsonNode payload, String expectedStatus,
                                          List<ExpectedFinding> errors,
                                          List<ExpectedFinding> warnings,
                                          List<ExpectedFinding> questions,
                                          List<String> notCheckableIds) {
        assertEquals(expectedStatus, payload.path("status").asText());
        assertFindingArray("errors", payload.get("errors"), errors);
        assertFindingArray("warnings", payload.get("warnings"), warnings);
        assertFindingArray("questions", payload.get("questions"), questions);
        assertNotCheckableArray(payload.get("notCheckable"), notCheckableIds);
    }

    private static void assertFindingArray(String name, JsonNode actual, List<ExpectedFinding> expected) {
        assertNotNull(name + " array must be present", actual);
        assertTrue(name + " must be array", actual.isArray());
        assertEquals(name + " count mismatch: " + actual, expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            JsonNode item = actual.get(i);
            ExpectedFinding exp = expected.get(i);
            assertEquals(name + "[" + i + "].ruleId", exp.ruleId(), item.path("ruleId").asText());
            assertFalse(name + "[" + i + "].message must be nonblank", item.path("message").asText("").isBlank());
            if (exp.fixCardId() == null) {
                assertFalse(name + "[" + i + "] must not have fixCardId", item.has("fixCardId"));
            } else {
                assertEquals(name + "[" + i + "].fixCardId", exp.fixCardId(), item.path("fixCardId").asText());
            }
        }
    }

    private static void assertNotCheckableArray(JsonNode actual, List<String> expectedIds) {
        assertNotNull("notCheckable array must be present", actual);
        assertTrue("notCheckable must be array", actual.isArray());
        List<String> actualIds = new ArrayList<>();
        for (JsonNode item : actual) {
            String id = item.path("ruleId").asText();
            assertTrue("notCheckable ID must start with NC_: " + id, id.startsWith("NC_"));
            assertFalse("notCheckable message must be nonblank", item.path("message").asText("").isBlank());
            assertFalse("notCheckable must not contain fixCardId", item.has("fixCardId"));
            actualIds.add(id);
        }
        assertEquals("notCheckable exact ordered IDs", expectedIds, actualIds);
    }

    private static final List<String> NC_LISTENER = List.of("NC_ACTOR", "NC_SCOPE", "NC_REPEAT", "NC_RECURSION", "NC_INDEX", "NC_EFFECTS");
    private static final List<String> NC_PF = List.of("NC_ORDER", "NC_ACTOR", "NC_EFFECTS", "NC_INDEX");
    private static final List<String> NC_VAL_COND = List.of("NC_BINDINGS", "NC_OUTCOME");
    private static final List<String> NC_BEHAVIOUR = List.of("NC_FORM", "NC_BINDINGS", "NC_OUTCOME");
    private static final List<String> NC_SCRIPT_FIELD = List.of("NC_VISIBILITY", "NC_CACHE", "NC_INDEX");
    private static final List<String> NC_JOB = List.of("NC_ACTOR", "NC_SCOPE", "NC_REPEAT", "NC_EFFECTS");
    private static final List<String> NC_CONSOLE = List.of("NC_ACTOR", "NC_SCOPE", "NC_EFFECTS");
    private static final List<String> NC_JQL = List.of("NC_VISIBILITY", "NC_SCOPE", "NC_INDEX");
    private static final List<String> NC_MAIL = List.of("NC_ACTOR", "NC_BINDINGS", "NC_REPEAT");
    private static final List<String> NC_REST = List.of("NC_ACTOR", "NC_OUTCOME");
    private static final List<String> NC_FRAGMENT = List.of("NC_FORM", "NC_ACTOR");

    // ========== AC1: MCP contract, validation, boundaries, confidentiality ==========

    @Test
    public void ac1_toolPublishedOnceAsReadOnlyWithStrictSchemaAndNoAlias() throws Exception {
        McpServer server = newServer();
        JsonNode listed = JSON.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .at("/result/tools");
        List<JsonNode> matches = new ArrayList<>();
        for (JsonNode tool : listed) {
            String name = tool.path("name").asText();
            assertFalse("Alias check_scriptrunner_script must not exist", "check_scriptrunner_script".equals(name));
            if (TOOL.equals(name)) {
                matches.add(tool);
            }
        }
        assertEquals("check_scriptrunner_draft must be published exactly once", 1, matches.size());
        JsonNode tool = matches.get(0);
        JsonNode annotations = tool.path("annotations");
        assertTrue(annotations.path("readOnlyHint").asBoolean(false));
        assertFalse(annotations.path("destructiveHint").asBoolean(true));
        assertTrue(annotations.path("idempotentHint").asBoolean(false));
        assertFalse(new ToolCatalog(mock(PluginAccessor.class)).isDomainMutation(TOOL));
        assertFalse(annotations.path("openWorldHint").asBoolean(true));

        JsonNode schema = tool.path("inputSchema");
        assertEquals("object", schema.path("type").asText());
        assertFalse(schema.path("additionalProperties").asBoolean(true));
        assertEquals(JSON.valueToTree(CONCRETE_KINDS), schema.at("/properties/kind/enum"));
        assertFalse(schema.at("/properties/dryRun").isObject());
        assertFalse(schema.at("/properties/planId").isObject());
        assertFalse(schema.at("/properties/target/additionalProperties").asBoolean(true));
        assertFalse(schema.at("/properties/config/additionalProperties").asBoolean(true));
        // R10: uniqueItems on all 4 config arrays + allOf per-kind constraints
        for (String arr : List.of("events", "projects", "hooks", "controlledFields")) {
            assertTrue("uniqueItems required on config." + arr,
                    schema.at("/properties/config/properties/" + arr + "/uniqueItems").asBoolean(false));
        }
        assertTrue("allOf per-kind constraints must be present", schema.path("allOf").isArray() && schema.path("allOf").size() == 6);
    }

    @Test
    public void ac1_validationRejectionsAndOrderAndBoundaries() throws Exception {
        McpServer server = newServer();

        fail(server, req("console", "return 1").put("draftId", " "), "draftId");
        fail(server, req("console", "return 1").put("taskSummary", "x".repeat(513)), "taskSummary");
        ok(server, req("console", "return 1").put("draftId", "block-1").put("taskSummary", "Цель"));
        // select and unknown kind -> KIND_NOT_SUPPORTED (checked before kbVersion)
        ObjectNode selectReq = req("select", "def x = 1");
        selectReq.put("kbVersion", "stale-version");
        fail(server, selectReq, "KIND_NOT_SUPPORTED");

        ObjectNode unknownKind = req("escalation", "def x = 1");
        fail(server, unknownKind, "KIND_NOT_SUPPORTED");

        // kbVersion checked before target
        ObjectNode badKb = req("listener", "def x = 1");
        badKb.put("kbVersion", "outdated");
        badKb.putObject("target").put("jira", "9.0.0").put("scriptRunner", "1.0.0");
        fail(server, badKb, "KB_VERSION_CHANGED");

        // target outside allowed pairs -> VERSION_NOT_VERIFIED
        ObjectNode badTarget = req("listener", "def x = 1");
        badTarget.putObject("target").put("jira", "9.9.9").put("scriptRunner", "1.2.3");
        fail(server, badTarget, "VERSION_NOT_VERIFIED");

        // empty / blank / null source
        fail(server, req("listener", ""));
        fail(server, req("listener", "   \r\n\t  "));
        ObjectNode nullSource = req("listener", "def x = 1");
        nullSource.putNull("source");
        fail(server, nullSource);

        // wrong types (no coercion)
        ObjectNode numSource = req("listener", "def x = 1");
        numSource.put("source", 42);
        fail(server, numSource);

        ObjectNode badBool = req("listener", "def x = 1");
        badBool.putObject("config").put("excludeCreate", "true");
        fail(server, badBool);

        ObjectNode badLimitStr = req("scheduled_job", "def x = 1");
        badLimitStr.putObject("config").put("limit", "10");
        fail(server, badLimitStr);

        ObjectNode badLimitZero = req("scheduled_job", "def x = 1");
        badLimitZero.putObject("config").put("limit", 0);
        fail(server, badLimitZero);

        ObjectNode badLimitFloat = req("scheduled_job", "def x = 1");
        badLimitFloat.putObject("config").put("limit", 1.5);
        fail(server, badLimitFloat);

        // explicit null config or field
        ObjectNode nullConfig = req("listener", "def x = 1");
        nullConfig.putNull("config");
        fail(server, nullConfig);

        // kind/config mismatch & non-config kind rejecting keys
        ObjectNode pfWithListenerKey = req("post_function", "def x = 1");
        pfWithListenerKey.putObject("config").put("excludeCreate", true);
        fail(server, pfWithListenerKey);

        ObjectNode consoleWithKey = req("console", "def x = 1");
        consoleWithKey.putObject("config").put("actor", "bot");
        fail(server, consoleWithKey);

        // empty {} config allowed for console and equivalent to absent
        ObjectNode consoleEmptyConfig = req("console", "def x = 1");
        consoleEmptyConfig.putObject("config");
        assertEquals(ok(server, req("console", "def x = 1")), ok(server, consoleEmptyConfig));

        // duplicate items in array & >100 items & >256 UTF-16 chars
        ObjectNode dupEvents = req("listener", "def x = 1");
        ArrayNode ev = dupEvents.putObject("config").putArray("events");
        ev.add("ISSUE_UPDATED").add("ISSUE_UPDATED");
        fail(server, dupEvents);

        ObjectNode tooMany = req("listener", "def x = 1");
        ArrayNode proj = tooMany.putObject("config").putArray("projects");
        for (int i = 0; i < 101; i++) proj.add("P" + i);
        fail(server, tooMany);

        ObjectNode tooLongText = req("scheduled_job", "def x = 1");
        tooLongText.putObject("config").put("actor", "a".repeat(257));
        fail(server, tooLongText);

        // source length boundaries: 50_000 and 50_001 ASCII and surrogate pairs
        String ascii50k = "a".repeat(50_000);
        assertEquals("CHECKED", ok(server, req("console", ascii50k)).path("status").asText());
        fail(server, req("console", ascii50k + "a"));

        // 25_000 surrogate pairs = 50_000 UTF-16 code units (inside string literal so valid tokens)
        String emojiBody = "\uD83D\uDE00".repeat(24_999); // 49_998 UTF-16 code units
        String surrogate50k = "'" + emojiBody + "'"; // 50_000 UTF-16 code units
        assertEquals(50_000, surrogate50k.length());
        assertEquals("CHECKED", ok(server, req("console", surrogate50k)).path("status").asText());
        String surrogate50001 = "'" + emojiBody + "x'"; // 50_001 UTF-16 code units
        assertEquals(50_001, surrogate50001.length());
        fail(server, req("console", surrogate50001));

        // explicit target stays available on MISMATCH and NO_SCRIPTRUNNER
        instance.set(new KnowledgeTools.Instance(JIRA, new KnowledgeTools.ScriptRunner(true, true, "9.99.0")));
        JsonNode mismatch = ok(server, req("listener", "def x = 1"));
        assertEquals("MISMATCH", mismatch.at("/context/instanceMatch").asText());
        assertEquals("VERIFIED_ON_PAIR", mismatch.at("/context/assurance").asText());

        instance.set(new KnowledgeTools.Instance(JIRA, new KnowledgeTools.ScriptRunner(false, false, null)));
        JsonNode noSr = ok(server, req("listener", "def x = 1"));
        assertEquals("NO_SCRIPTRUNNER", noSr.at("/context/instanceMatch").asText());
        assertEquals("VERIFIED_ON_PAIR", noSr.at("/context/assurance").asText());
    }

    @Test
    public void ac1_confidentialityNoMarkersLeakedInRpcOrServerLogs() throws Exception {
        McpServer server = newServer();
        List<String> capturedLogs = new ArrayList<>();
        LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
        AbstractAppender appender = new AbstractAppender("DraftVerifierTestCapture", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                capturedLogs.add(event.getMessage().getFormattedMessage());
                if (event.getThrown() != null) {
                    capturedLogs.add(String.valueOf(event.getThrown()));
                }
            }
        };
        appender.start();
        Level prevLevel = ctx.getRootLogger().getLevel();
        ctx.getRootLogger().addAppender(appender);
        ctx.getRootLogger().setLevel(Level.ALL);

        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        try {
            record Case(String marker, ObjectNode args, boolean expectError, String expectStatus) {}
            List<Case> cases = List.of(
                    new Case("SECRET_SRC_CHECKED_91A", req("listener", "def SECRET_SRC_CHECKED_91A = 1"), false, "CHECKED"),
                    new Case("SECRET_SRC_LEN_92B", req("listener", "SECRET_SRC_LEN_92B" + "x".repeat(50_000)), true, null),
                    new Case("SECRET_SRC_UNP_93C", req("listener", "def x = 'SECRET_SRC_UNP_93C"), false, "UNPARSEABLE"),
                    new Case("SECRET_ARG_KEY_94D", req("listener", "def x = 1").put("SECRET_ARG_KEY_94D", 1), true, null),
                    new Case("SECRET_CFG_KEY_95E", withExtraConfigKey(req("listener", "def x = 1"), "SECRET_CFG_KEY_95E"), true, null),
                    new Case("SECRET_TGT_KEY_96F", withExtraTargetKey(req("listener", "def x = 1"), "SECRET_TGT_KEY_96F"), true, null),
                    new Case("SECRET_POS_VAL_97G", withConfigPosition(req("post_function", "def x = 1"), "SECRET_POS_VAL_97G"), true, null),
                    new Case("SECRET_TGT_VAL_98H", withTarget(req("listener", "def x = 1"), "SECRET_TGT_VAL_98H", "9.99.9"), true, null),
                    new Case("SECRET_PROJ_OK_99I", withProject(req("listener", "def x = 1"), "SECRET_PROJ_OK_99I"), false, "CHECKED")
            );
            for (Case c : cases) {
                capturedLogs.clear();
                outBuf.reset();
                errBuf.reset();
                String raw = rawCall(server, c.args());
                JsonNode res = JSON.readTree(raw).path("result");
                assertEquals("isError mismatch for " + c.marker(), c.expectError(), res.path("isError").asBoolean());
                if (c.expectStatus() != null) {
                    JsonNode payload = JSON.readTree(res.at("/content/0/text").asText());
                    assertEquals(c.expectStatus(), payload.path("status").asText());
                }
                assertFalse("Marker leaked in raw RPC: " + c.marker(), raw.contains(c.marker()));
                String allLogs = String.join("\n", capturedLogs) + "\n" + outBuf.toString(StandardCharsets.UTF_8)
                        + "\n" + errBuf.toString(StandardCharsets.UTF_8);
                assertFalse("Marker leaked in server log: " + c.marker(), allLogs.contains(c.marker()));
            }
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
            ctx.getRootLogger().removeAppender(appender);
            ctx.getRootLogger().setLevel(prevLevel);
            appender.stop();
        }
    }

    private static ObjectNode withExtraConfigKey(ObjectNode req, String key) {
        req.putObject("config").put(key, true);
        return req;
    }

    private static ObjectNode withExtraTargetKey(ObjectNode req, String key) {
        ((ObjectNode) req.get("target")).put(key, "v");
        return req;
    }

    private static ObjectNode withConfigPosition(ObjectNode req, String pos) {
        req.putObject("config").put("position", pos);
        return req;
    }

    private static ObjectNode withTarget(ObjectNode req, String jira, String sr) {
        req.putObject("target").put("jira", jira).put("scriptRunner", sr);
        return req;
    }

    private static ObjectNode withProject(ObjectNode req, String project) {
        req.putObject("config").putArray("projects").add(project);
        return req;
    }

    // ========== AC2: Lexer modes, differential fixtures, UNPARSEABLE, bounded stress ==========

    @Test
    public void ac2_lexerModesStringsCommentsImportsAndUnparseableClearsAllFindings() throws Exception {
        McpServer server = newServer();

        // Strings, triple strings, slashy, dollar-slashy, shebang, import do NOT trigger rules
        String noFalsePositives = String.join("\r\n",
                "#!/usr/bin/env groovy",
                "import com.atlassian.jira.component.ComponentAccessor as CA",
                "import static com.atlassian.jira.event.type.EventType.*",
                "def s1 = 'Users.runAs(\\'admin\\')'",
                "def s2 = \"Users.runAs(\\\"admin\\\")\"",
                "def s3 = '''Users.runAs('admin')'''",
                "def s4 = \"\"\"Users.runAs('admin')\"\"\"",
                "def s5 = /Users.runAs('admin')\\//",
                "def s6 = $/Users.runAs('admin') $$/ $$ /$/$ ",
                "def u1 = 'https://jira.example.test/browse/R4-1'",
                "def u2 = \"https://jira.example.test/*not-comment*/\"",
                "def x = 10 / 2",
                "x /= 5",
                "def g = \"ok ${1 + 2} \\$admin $x\""
        );
        assertExactResult(ok(server, req("console", noFalsePositives)),
                "CHECKED", List.of(), List.of(), List.of(), NC_CONSOLE);

        // Comments trigger ONLY COMMENTS_IN_SOURCE and still do NOT trigger inner code rules
        assertExactResult(ok(server, req("console", "// Users.runAs('admin')\ndef x = 1")),
                "CHECKED", List.of(ExpectedFinding.of("COMMENTS_IN_SOURCE")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "/* Users.runAs('admin') */\ndef x = 1")),
                "CHECKED", List.of(ExpectedFinding.of("COMMENTS_IN_SOURCE")), List.of(), List.of(), NC_CONSOLE);

        // Adjacent real marker after each string/comment triggers rule
        String adjacentReal = "def s = $/hello/$\nimport com.onresolve.scriptrunner.runner.HAPI\n"
                + "import com.atlassian.jira.component.ComponentAccessor\n"
                + "ComponentAccessor.userManager.getUserByName('admin')";
        assertExactResult(ok(server, req("console", adjacentReal)),
                "CHECKED", List.of(ExpectedFinding.withFix("PREFER_HAPI", "reference.matrix.hapi-boundary")),
                List.of(ExpectedFinding.of("HARDCODED_ADMIN")), List.of(), NC_CONSOLE);

        // GString nested code inside ${...} IS scanned as code
        String gstringNested = "import com.atlassian.jira.component.ComponentAccessor\n"
                + "def msg = \"u=${ComponentAccessor.userManager.getUserByName('admin')}\"";
        assertExactResult(ok(server, req("console", gstringNested)),
                "CHECKED", List.of(ExpectedFinding.withFix("PREFER_HAPI", "reference.matrix.hapi-boundary")),
                List.of(ExpectedFinding.of("HARDCODED_ADMIN")), List.of(), NC_CONSOLE);

        // Unclosed string/comment/delimiters -> UNPARSEABLE clears ALL findings including config-only, preserves notCheckable
        ObjectNode unpWithConfig = req("listener", "def s = 'unclosed");
        ArrayNode bothEvents = unpWithConfig.putObject("config").putArray("events");
        bothEvents.add("ISSUE_ASSIGNED").add("ISSUE_UPDATED");
        assertExactResult(ok(server, unpWithConfig),
                "UNPARSEABLE", List.of(), List.of(), List.of(), NC_LISTENER);

        assertEquals("UNPARSEABLE", ok(server, req("console", "/* unclosed comment")).path("status").asText());
        assertEquals("UNPARSEABLE", ok(server, req("console", "def a = (1 + 2")).path("status").asText());
        assertEquals("UNPARSEABLE", ok(server, req("console", "def s = $/unclosed")).path("status").asText());
        assertEquals("UNPARSEABLE", ok(server, req("console", "def s = \"${1 + 2\"")).path("status").asText());
    }

    @Test
    public void ac2_boundedStressDeepNestingAndOver100LiteralIds() throws Exception {
        McpServer server = newServer();
        String deep = "(".repeat(2000) + "1" + ")".repeat(2000);
        assertExactResult(ok(server, req("console", deep)),
                "CHECKED", List.of(), List.of(), List.of(), NC_CONSOLE);

        StringBuilder manyIds = new StringBuilder();
        for (int i = 0; i < 105; i++) {
            manyIds.append("def f").append(i).append(" = 'customfield_").append(10000 + i).append("'\n");
        }
        JsonNode payload = ok(server, req("console", manyIds.toString()));
        List<ExpectedFinding> expectedQuestions = new ArrayList<>();
        for (int i = 0; i < 100; i++) expectedQuestions.add(ExpectedFinding.of("LITERAL_JIRA_ID"));
        expectedQuestions.add(ExpectedFinding.of("LITERAL_JIRA_ID_MORE"));
        assertExactResult(payload, "CHECKED", List.of(), List.of(), expectedQuestions, NC_CONSOLE);
    }

    // ========== AC3: Rules, paired regressions, LOCAL-026/029 replays ==========

    @Test
    public void ac3_doubleFireSubscriptionAndPairedRegressions() throws Exception {
        McpServer server = newServer();

        // Both events, no eventTypeId -> ERROR
        ObjectNode errReq = req("listener", "log.info('hi')");
        errReq.putObject("config").putArray("events").add("ISSUE_ASSIGNED").add("ISSUE_UPDATED");
        assertExactResult(ok(server, errReq), "CHECKED",
                List.of(ExpectedFinding.of("DOUBLE_FIRE_SUBSCRIPTION")), List.of(), List.of(), NC_LISTENER);

        // LOCAL-026 practice #01: both events + eventTypeId used without recognized guard -> WARNING
        ObjectNode warnReq = req("listener", "if (event.eventTypeId == 1L) { log.info('a') }");
        warnReq.putObject("config").putArray("events").add("ISSUE_ASSIGNED").add("ISSUE_UPDATED");
        assertExactResult(ok(server, warnReq), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("DOUBLE_FIRE_SUBSCRIPTION")), List.of(), NC_LISTENER);

        // Suppressed by exact early top-level guard with return or { return }
        String guard1 = "import com.atlassian.jira.event.type.EventType\n"
                + "if (event.eventTypeId != EventType.ISSUE_ASSIGNED_ID) return\n"
                + "log.info('ok')";
        ObjectNode okReq1 = req("listener", guard1);
        okReq1.putObject("config").putArray("events").add("ISSUE_ASSIGNED").add("ISSUE_UPDATED");
        assertExactResult(ok(server, okReq1), "CHECKED", List.of(), List.of(), List.of(), NC_LISTENER);

        String guard2 = "import com.atlassian.jira.event.type.EventType\n"
                + "import com.atlassian.jira.event.issue.IssueEvent\n"
                + "if (event == null || !(event instanceof IssueEvent) || event.eventTypeId != EventType.ISSUE_UPDATED_ID) { return }\n"
                + "log.info('ok')";
        ObjectNode okReq2 = req("listener", guard2);
        okReq2.putObject("config").putArray("events").add("ISSUE_ASSIGNED").add("ISSUE_UPDATED");
        assertExactResult(ok(server, okReq2), "CHECKED", List.of(), List.of(), List.of(), NC_LISTENER);

        // Paired regression: Mail.send before return inside guard body -> WARNING (not suppressed)
        String bodyHasStmt = "import com.atlassian.jira.event.type.EventType\n"
                + "if (event.eventTypeId != EventType.ISSUE_ASSIGNED_ID) { Mail.send { }; return }\n"
                + "Mail.send { }";
        ObjectNode notSuppressed1 = req("listener", bodyHasStmt);
        notSuppressed1.putObject("config").putArray("events").add("ISSUE_ASSIGNED").add("ISSUE_UPDATED");
        assertExactResult(ok(server, notSuppressed1), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("DOUBLE_FIRE_SUBSCRIPTION")), List.of(), NC_LISTENER);

        // Paired regression: extra call in guard disjunction -> WARNING (not suppressed)
        String extraCallInDisj = "import com.atlassian.jira.event.type.EventType\n"
                + "if (helper() || event.eventTypeId != EventType.ISSUE_ASSIGNED_ID) return\n";
        ObjectNode notSuppressed2 = req("listener", extraCallInDisj);
        notSuppressed2.putObject("config").putArray("events").add("ISSUE_ASSIGNED").add("ISSUE_UPDATED");
        assertExactResult(ok(server, notSuppressed2), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("DOUBLE_FIRE_SUBSCRIPTION")), List.of(), NC_LISTENER);
    }

    @Test
    public void ac3_timestampInsteadOfBundleAndIndependentEffectGuard() throws Exception {
        McpServer server = newServer();

        // LOCAL-026 context #01: excludeCreate=true + .created comparison -> WARNING
        ObjectNode tsReq = req("listener", "if (issue.created.after(since)) return");
        tsReq.putObject("config").put("excludeCreate", true);
        assertExactResult(ok(server, tsReq), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("TIMESTAMP_INSTEAD_OF_BUNDLE")), List.of(), NC_LISTENER);

        // Mere bundle name / binding.hasVariable('bundle') does NOT suppress
        ObjectNode tsNotSuppressed = req("listener", "if (binding.hasVariable('bundle')) { log.info('b') }\n"
                + "if (issue.created == issue.updated) return");
        tsNotSuppressed.putObject("config").put("excludeCreate", true);
        assertExactResult(ok(server, tsNotSuppressed), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("TIMESTAMP_INSTEAD_OF_BUNDLE")), List.of(), NC_LISTENER);

        // Suppressed by bundle.events checking ISSUE_CREATED_ID
        ObjectNode tsSuppressed = req("listener", "import com.atlassian.jira.event.type.EventType\n"
                + "if (bundle.events.any { it.eventTypeId == EventType.ISSUE_CREATED_ID }) return\n"
                + "if (issue.created == issue.updated) return");
        tsSuppressed.putObject("config").put("excludeCreate", true);
        assertExactResult(ok(server, tsSuppressed), "CHECKED", List.of(), List.of(), List.of(), NC_LISTENER);

        // LOCAL-029 #13: early top-level guard before Users.runAs(actor) { .addComment } + Mail.send -> WARNING
        String replay13 = "import com.adaptavist.hapi.jira.users.Users\n"
                + "import com.adaptavist.hapi.jira.mail.Mail\n"
                + "import com.atlassian.jira.permission.ProjectPermissions\n"
                + "if (!actor?.active || !pm.hasPermission(ProjectPermissions.ADD_COMMENTS, issue, actor)) return\n"
                + "Users.runAs(actor) { issue.addComment('ok') }\n"
                + "Mail.send { setTo('a@b.invalid') }";
        assertExactResult(ok(server, req("listener", replay13)), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("INDEPENDENT_EFFECT_GUARD")), List.of(), NC_LISTENER);

        // Positive pair: guard inside runAs -> no finding
        String replay13Fixed = "import com.adaptavist.hapi.jira.users.Users\n"
                + "import com.adaptavist.hapi.jira.mail.Mail\n"
                + "Users.runAs(actor) {\n"
                + "  if (!actor?.active) return\n"
                + "  issue.addComment('ok')\n"
                + "}\n"
                + "Mail.send { setTo('a@b.invalid') }";
        assertExactResult(ok(server, req("listener", replay13Fixed)), "CHECKED",
                List.of(), List.of(), List.of(), NC_LISTENER);

        // LOCAL-026 practice #03: watcher before label, label before watcher inside same runAs -> WARNING
        String replay03 = "import com.adaptavist.hapi.jira.users.Users\n"
                + "import com.atlassian.jira.component.ComponentAccessor\n"
                + "def watcher = ComponentAccessor.userManager.getUserByName(login)\n"
                + "if (!watcher?.active) return\n"
                + "Users.runAs(bot) {\n"
                + "  issue.update { setLabels { add('x') } }\n"
                + "  issue.addWatcher(login)\n"
                + "}";
        assertExactResult(ok(server, req("listener", replay03)), "CHECKED",
                List.of(ExpectedFinding.withFix("PREFER_HAPI", "reference.matrix.hapi-boundary")),
                List.of(ExpectedFinding.of("INDEPENDENT_EFFECT_GUARD")), List.of(), NC_LISTENER);
    }

    @Test
    public void ac3_viewerSensitiveCachedFieldPairedRegressions() throws Exception {
        McpServer server = newServer();

        // context #08: viewer-sensitive without enableCache = { -> false } -> ERROR
        String viewerSrc = "import com.atlassian.jira.component.ComponentAccessor\n"
                + "def u = ComponentAccessor.jiraAuthenticationContext.loggedInUser\n"
                + "return 1";
        assertExactResult(ok(server, req("script_field", viewerSrc)), "CHECKED",
                List.of(ExpectedFinding.of("VIEWER_SENSITIVE_CACHED_FIELD"),
                        ExpectedFinding.withFix("PREFER_HAPI", "reference.matrix.hapi-boundary")), List.of(), List.of(), NC_SCRIPT_FIELD);

        // Paired regression: if (hidden) return null BEFORE enableCache = { -> false } -> ERROR
        String returnBeforeDisable = "if (hidden) return null\n"
                + "enableCache = { -> false }\n"
                + "return ctx.loggedInUser?.name";
        assertExactResult(ok(server, req("script_field", returnBeforeDisable)), "CHECKED",
                List.of(ExpectedFinding.of("VIEWER_SENSITIVE_CACHED_FIELD")), List.of(), List.of(), NC_SCRIPT_FIELD);

        // Reverse order: enableCache = { -> false } BEFORE if (hidden) return null -> no finding
        String disableBeforeReturn = "enableCache = { -> false }\n"
                + "if (hidden) return null\n"
                + "return ctx.loggedInUser?.name";
        assertExactResult(ok(server, req("script_field", disableBeforeReturn)), "CHECKED",
                List.of(), List.of(), List.of(), NC_SCRIPT_FIELD);

        // return inside preceding closure does NOT count as script return -> no finding
        String closureReturnBeforeDisable = "def items = list.collect { if (!it) return 0; it }\n"
                + "enableCache = { -> false }\n"
                + "return ctx.loggedInUser?.name";
        assertExactResult(ok(server, req("script_field", closureReturnBeforeDisable)), "CHECKED",
                List.of(), List.of(), List.of(), NC_SCRIPT_FIELD);

        // Later write to enableCache cancels suppression -> ERROR
        String laterOverwrite = "enableCache = { -> false }\n"
                + "enableCache = { -> true }\n"
                + "return ctx.loggedInUser?.name";
        assertExactResult(ok(server, req("script_field", laterOverwrite)), "CHECKED",
                List.of(ExpectedFinding.of("VIEWER_SENSITIVE_CACHED_FIELD")), List.of(), List.of(), NC_SCRIPT_FIELD);
    }

    @Test
    public void ac3_writeInReadonlyPostFunctionBehaviourJobCloudRestHardcodedAdminAndLiteralId() throws Exception {
        McpServer server = newServer();

        // WRITE_IN_READONLY_KIND
        assertExactResult(ok(server, req("condition", "issue.update { setSummary('x') }")), "CHECKED",
                List.of(ExpectedFinding.of("WRITE_IN_READONLY_KIND")), List.of(), List.of(), NC_VAL_COND);
        assertExactResult(ok(server, req("validator", "def issue = myObj; issue.update { }")), "CHECKED",
                List.of(ExpectedFinding.withFix("UNKNOWN_BINDING", "contract.validator")), List.of(), List.of(), NC_VAL_COND);

        // SELF_UPDATE_OR_TRANSITION & SET_AFTER_SAVE
        assertExactResult(ok(server, req("post_function", "issue.update { setSummary('x') }")), "CHECKED",
                List.of(ExpectedFinding.of("SELF_UPDATE_OR_TRANSITION")), List.of(), List.of(), NC_PF);
        assertExactResult(ok(server, req("post_function", "parent.update { setSummary('x') }")), "CHECKED",
                List.of(ExpectedFinding.withFix("UNKNOWN_BINDING", "contract.post-function")), List.of(), List.of(), NC_PF);

        ObjectNode pfAfter = req("post_function", "issue.set { setDueDate(now) }");
        pfAfter.putObject("config").put("position", "after_save");
        assertExactResult(ok(server, pfAfter), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("SET_AFTER_SAVE")), List.of(), NC_PF);

        // Behaviour: ISSUE_WRITE_IN_BEHAVIOUR, PRIORITY_TO_STRING_COMPARISON (practice #07), UNSAFE_UNDERLYING_ISSUE
        assertExactResult(ok(server, req("behaviour", "issue.update { setSummary('x') }")), "CHECKED",
                List.of(ExpectedFinding.of("ISSUE_WRITE_IN_BEHAVIOUR")), List.of(), List.of(), NC_BEHAVIOUR);

        String priorityReplay = "def prio = getFieldById('priority')\n"
                + "def val = prio.getValue()?.toString()\n"
                + "reason.setHidden(val != 'High')";
        assertExactResult(ok(server, req("behaviour", priorityReplay)), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("PRIORITY_TO_STRING_COMPARISON")), List.of(), NC_BEHAVIOUR);

        String prioritySafe = "def p = getFieldById('priority').getValue() as Priority\n"
                + "reason.setHidden(p?.name != 'High')";
        assertExactResult(ok(server, req("behaviour", prioritySafe)), "CHECKED",
                List.of(), List.of(), List.of(), NC_BEHAVIOUR);

        assertExactResult(ok(server, req("behaviour", "def k = underlyingIssue.key")), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("UNSAFE_UNDERLYING_ISSUE")), List.of(), NC_BEHAVIOUR);
        assertExactResult(ok(server, req("behaviour", "if (underlyingIssue != null) { def k = underlyingIssue.key }")), "CHECKED",
                List.of(), List.of(), List.of(), NC_BEHAVIOUR);

        // scheduled_job: FOREIGN_BINDING (ERROR suppresses WARNING) & UNBOUNDED_JQL_SEARCH
        assertExactResult(ok(server, req("scheduled_job", "def a = binding.event; def b = event.issue")), "CHECKED",
                List.of(ExpectedFinding.of("FOREIGN_BINDING")), List.of(), List.of(), NC_JOB);
        assertExactResult(ok(server, req("console", "def b = event.issue")), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("FOREIGN_BINDING")), List.of(), NC_CONSOLE);

        ObjectNode jobUnbounded = req("scheduled_job",
                "import com.adaptavist.hapi.jira.issues.Issues\nIssues.search('project = OPS').each { log.info(it.key) }");
        jobUnbounded.putObject("config").put("limit", 50);
        assertExactResult(ok(server, jobUnbounded), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("UNBOUNDED_JQL_SEARCH")), List.of(), NC_JOB);
        assertExactResult(ok(server, req("scheduled_job",
                "import com.adaptavist.hapi.jira.issues.Issues\nIssues.search('project = OPS').take(50).each { }")), "CHECKED",
                List.of(), List.of(), List.of(), NC_JOB);

        // CLOUD_REST_IN_DC: both forms in either order -> only ERROR, no WARNING; fixCardId on listener
        String cloudBoth1 = "import com.atlassian.jira.component.ComponentAccessor\n"
                + "get('/rest/api/2/issue/OPS-1')\n"
                + "get(ComponentAccessor.applicationProperties.getString('jira.baseurl') + '/rest/api/3/issue/OPS-1')";
        String cloudBoth2 = "import com.atlassian.jira.component.ComponentAccessor\n"
                + "get(ComponentAccessor.applicationProperties.getString('jira.baseurl') + '/rest/api/3/issue/OPS-1')\n"
                + "get('/rest/api/2/issue/OPS-1')";
        assertExactResult(ok(server, req("listener", cloudBoth1)), "CHECKED",
                List.of(ExpectedFinding.withFix("CLOUD_REST_IN_DC", "pitfall.cloud-api-in-dc")), List.of(), List.of(), NC_LISTENER);
        assertExactResult(ok(server, req("listener", cloudBoth2)), "CHECKED",
                List.of(ExpectedFinding.withFix("CLOUD_REST_IN_DC", "pitfall.cloud-api-in-dc")), List.of(), List.of(), NC_LISTENER);

        // Relative literal only -> WARNING
        assertExactResult(ok(server, req("listener", "get('/rest/api/2/issue/OPS-1')")), "CHECKED",
                List.of(), List.of(ExpectedFinding.withFix("CLOUD_REST_IN_DC", "pitfall.cloud-api-in-dc")), List.of(), NC_LISTENER);

        // LITERAL_JIRA_ID: repeated literals produce repeated findings in source order; optionId in setOptionId/setCustomFieldValue
        String literalIds = "def a = 'customfield_10100'\n"
                + "def b = 'customfield_10100'\n"
                + "issue.update { setCustomFieldValue('X') { setOptionId(42) } }\n"
                + "log.info('42')";
        assertExactResult(ok(server, req("console", literalIds)), "CHECKED",
                List.of(), List.of(),
                List.of(ExpectedFinding.of("LITERAL_JIRA_ID"), ExpectedFinding.of("LITERAL_JIRA_ID"), ExpectedFinding.of("LITERAL_JIRA_ID")),
                NC_CONSOLE);

        // LITERAL_JIRA_ID: numeric custom field id as first arg (one finding per use; local constant flagged per use)
        String numericFieldIds = "issue.getCustomFieldValue(10106L)\n"
                + "issue.getCustomFieldValue(10107)\n"
                + "issue.setCustomFieldValue(24202L, 5)\n"
                + "issue.clearCustomField(24202L)\n"
                + "final Long X = 10106L\n"
                + "issue.getCustomFieldValue(X)\n"
                + "issue.getCustomFieldValue(X)";
        assertExactResult(ok(server, req("console", numericFieldIds)), "CHECKED",
                List.of(), List.of(),
                List.of(ExpectedFinding.of("LITERAL_JIRA_ID"), ExpectedFinding.of("LITERAL_JIRA_ID"), ExpectedFinding.of("LITERAL_JIRA_ID"),
                        ExpectedFinding.of("LITERAL_JIRA_ID"), ExpectedFinding.of("LITERAL_JIRA_ID"), ExpectedFinding.of("LITERAL_JIRA_ID")),
                NC_CONSOLE);

        String numericFieldIdsNegative = "def a = 1\n"
                + "def b = 10106L + 1\n"
                + "issue.getCustomFieldValue(a + 1)\n"
                + "issue.setCustomFieldValue(fieldId, 5)\n"
                + "issue.setCustomFieldValue(fieldId, 10106L)\n"
                + "issue.getCustomFieldValue('<FIELD_ID>'.toLong())\n"
                + "def n = 10106L\n"
                + "issue.getCustomFieldValue(n + 1)\n"
                + "log.info(String.valueOf(24202L))";
        assertExactResult(ok(server, req("console", numericFieldIdsNegative)), "CHECKED",
                List.of(), List.of(), List.of(), NC_CONSOLE);

        // Verify notCheckable for remaining kinds
        assertExactResult(ok(server, req("jql_function", "def x = 1")), "CHECKED", List.of(), List.of(), List.of(), NC_JQL);
        assertExactResult(ok(server, req("mail_handler", "def x = 1")), "CHECKED", List.of(), List.of(), List.of(), NC_MAIL);
        assertExactResult(ok(server, req("rest_endpoint", "def x = 1")), "CHECKED", List.of(), List.of(), List.of(), NC_REST);
        assertExactResult(ok(server, req("fragment", "def x = 1")), "CHECKED", List.of(), List.of(), List.of(), NC_FRAGMENT);
    }

    @Test
    public void reviewRegressions_r01ThroughR09() throws Exception {
        McpServer server = newServer();

        // R01: conditional enableCache = { -> false } on same line AND next line must NOT suppress ERROR
        ObjectNode r01Same = req("script_field", "if (flag) enableCache = { -> false }\nreturn ctx.loggedInUser");
        r01Same.putObject("config").put("viewerDependent", true);
        assertExactResult(ok(server, r01Same), "CHECKED",
                List.of(ExpectedFinding.of("VIEWER_SENSITIVE_CACHED_FIELD")), List.of(), List.of(), NC_SCRIPT_FIELD);

        ObjectNode r01Next = req("script_field", "if (flag)\n    enableCache = { -> false }\nreturn ctx.loggedInUser");
        r01Next.putObject("config").put("viewerDependent", true);
        assertExactResult(ok(server, r01Next), "CHECKED",
                List.of(ExpectedFinding.of("VIEWER_SENSITIVE_CACHED_FIELD")), List.of(), List.of(), NC_SCRIPT_FIELD);

        // R02: deeply nested `if` blocks in behaviour must not StackOverflow
        String deepIfClean = "if (a) { ".repeat(1500) + "def x = 1" + " }".repeat(1500);
        assertExactResult(ok(server, req("behaviour", deepIfClean)), "CHECKED",
                List.of(), List.of(), List.of(), NC_BEHAVIOUR);
        String deepIfUnsafe = "if (a) { ".repeat(1500) + "def k = underlyingIssue.key" + " }".repeat(1500);
        assertExactResult(ok(server, req("behaviour", deepIfUnsafe)), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("UNSAFE_UNDERLYING_ISSUE")), List.of(), NC_BEHAVIOUR);

        // R03: linear-time check on many numbers and many repeated guards
        String manyNums = "1;".repeat(5000);
        assertExactResult(ok(server, req("console", manyNums)), "CHECKED", List.of(), List.of(), List.of(), NC_CONSOLE);
        String manyGuards = "if (!actor.active) return\n".repeat(1000);
        assertExactResult(ok(server, req("listener", manyGuards)), "CHECKED", List.of(), List.of(), List.of(), NC_LISTENER);

        // R05: slashy '\${...}' interpolates in Groovy, double-quoted "\${...}" does NOT
        assertExactResult(ok(server, req("condition", "def s = /\\${issue.update { }}/")), "CHECKED",
                List.of(ExpectedFinding.of("WRITE_IN_READONLY_KIND")), List.of(), List.of(), NC_VAL_COND);
        assertExactResult(ok(server, req("condition", "def s = \"\\${issue.update { }}\"")), "CHECKED",
                List.of(), List.of(), List.of(), NC_VAL_COND);

        // R06: local `def issue` without initializer followed by newline vs semicolon both shadow binding
        assertExactResult(ok(server, req("validator", "def issue\nissue = local\nissue.update { }")), "CHECKED",
                List.of(ExpectedFinding.withFix("UNKNOWN_BINDING", "contract.validator")), List.of(), List.of(), NC_VAL_COND);
        assertExactResult(ok(server, req("validator", "def issue; issue = local; issue.update { }")), "CHECKED",
                List.of(ExpectedFinding.withFix("UNKNOWN_BINDING", "contract.validator")), List.of(), List.of(), NC_VAL_COND);

        // R07: HAPI classes require explicit canonical import, alias, or FQCN (not bare name or foreign class)
        assertExactResult(ok(server, req("console", "Users.runAs('admin') { }")), "CHECKED",
                List.of(), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "import my.pkg.Users\nUsers.runAs('admin') { }")), "CHECKED",
                List.of(), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "import com.adaptavist.hapi.jira.users.Users as U\nU.runAs('admin') { }")), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("HARDCODED_ADMIN")), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "com.adaptavist.hapi.jira.users.Users.runAs('admin') { }")), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("HARDCODED_ADMIN")), List.of(), NC_CONSOLE);

        // GH-29: ApplicationUsers.admin() does not exist (ERROR); extra HARDCODED_ADMIN shapes
        assertExactResult(ok(server, req("console", "import com.atlassian.jira.user.ApplicationUsers\nApplicationUsers.admin()")), "CHECKED",
                List.of(ExpectedFinding.of("APPLICATION_USERS_ADMIN_MISSING")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "com.atlassian.jira.user.ApplicationUsers.admin()")), "CHECKED",
                List.of(ExpectedFinding.of("APPLICATION_USERS_ADMIN_MISSING")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "import com.atlassian.jira.user.ApplicationUsers\nApplicationUsers.from(user)")), "CHECKED",
                List.of(), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "ApplicationUsers.admin()")), "CHECKED",
                List.of(), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "import com.adaptavist.hapi.jira.users.Users\nUsers.getByName('admin')")), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("HARDCODED_ADMIN")), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "import com.adaptavist.hapi.jira.users.Users\nUsers.getByKey('admin')")), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("HARDCODED_ADMIN")), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "import com.adaptavist.hapi.jira.users.Users\nUsers.getByName('svc-bot')")), "CHECKED",
                List.of(), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "import com.atlassian.jira.component.ComponentAccessor\nComponentAccessor.userManager.getUserByKey('admin')")), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("HARDCODED_ADMIN")), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "import com.atlassian.jira.component.ComponentAccessor\nComponentAccessor.getUserManager().getUserByKey('admin')")), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("HARDCODED_ADMIN")), List.of(), NC_CONSOLE);

        // R08: logging [bundle.events, event.eventTypeId, EventType.ISSUE_CREATED_ID] does NOT suppress TIMESTAMP_INSTEAD_OF_BUNDLE
        ObjectNode r08Log = req("listener", "import com.atlassian.jira.event.type.EventType\n"
                + "log.info([bundle.events, event.eventTypeId, EventType.ISSUE_CREATED_ID])\n"
                + "if (issue.created == since) return");
        r08Log.putObject("config").put("excludeCreate", true);
        assertExactResult(ok(server, r08Log), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("TIMESTAMP_INSTEAD_OF_BUNDLE")), List.of(), NC_LISTENER);

        // R09: sibling closure with same variable name does not suppress; comparison before declaration does not trigger
        String r09Sibling = "def prio = getFieldById('priority')\n"
                + "def val = prio.getValue()?.toString()\n"
                + "reason.setHidden(val != 'High')\n"
                + "items.each { def val = 'other' }";
        assertExactResult(ok(server, req("behaviour", r09Sibling)), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("PRIORITY_TO_STRING_COMPARISON")), List.of(), NC_BEHAVIOUR);

        String r09BeforeDecl = "reason.setHidden(val != 'High')\n"
                + "def prio = getFieldById('priority')\n"
                + "def val = prio.getValue()?.toString()";
        assertExactResult(ok(server, req("behaviour", r09BeforeDecl)), "CHECKED",
                List.of(), List.of(), List.of(), NC_BEHAVIOUR);
    }

    @Test
    public void stdoutPrintCommentsAndSetLabelsBulkRules() throws Exception {
        McpServer server = newServer();

        // STDOUT_PRINT: ERROR in console for command-expressions, parenthesized calls, System.out/err
        assertExactResult(ok(server, req("console", "println \"hello\"")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "println(x)")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "print x")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "printf('%s', x)")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "System.out.println('hi')")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "System.err.print('err')")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "lines.each { println it }")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "if (ok) println summary")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "println")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "println\nreturn 'ok'")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "if (ok) println;")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);
        assertExactResult(ok(server, req("console", "items.each { println }")), "CHECKED",
                List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), List.of(), NC_CONSOLE);

        // STDOUT_PRINT: WARNING in non-console kinds
        assertExactResult(ok(server, req("post_function", "println 'debug'")), "CHECKED",
                List.of(), List.of(ExpectedFinding.of("STDOUT_PRINT")), List.of(), NC_PF);

        // STDOUT_PRINT: no false positives on string literals, local variables, custom writer
        String noStdoutFalsePositives = String.join("\n",
                "def a = 'println'",
                "def b = \"print System.out.println\"",
                "def println = 'value'",
                "println",
                "def print = [1, 2]",
                "def first = print[0]",
                "writer.println('to buffer')",
                "return [println, first].join('\\n')"
        );
        assertExactResult(ok(server, req("console", noStdoutFalsePositives)), "CHECKED",
                List.of(), List.of(), List.of(), NC_CONSOLE);

        // COMMENTS_IN_SOURCE: ERROR across kinds, no false positives on https:// or /* */ inside strings/regex
        assertExactResult(ok(server, req("post_function", "// header comment\nissue.set { setSummary('ok') }")), "CHECKED",
                List.of(ExpectedFinding.of("COMMENTS_IN_SOURCE")), List.of(), List.of(), NC_PF);
        assertExactResult(ok(server, req("listener", "/* block comment */\nlog.info('ok')")), "CHECKED",
                List.of(ExpectedFinding.of("COMMENTS_IN_SOURCE")), List.of(), List.of(), NC_LISTENER);
        String urlsInStrings = "def a = 'https://example.test/a//b'\n"
                + "def b = \"https://example.test/*c*/\"\n"
                + "def r = /https:\\/\\/example.test/\n"
                + "return a + b";
        assertExactResult(ok(server, req("console", urlsInStrings)), "CHECKED",
                List.of(), List.of(), List.of(), NC_CONSOLE);

        // SET_LABELS_BULK_METHOD: WARNING on removeAll/addAll inside setLabels { ... }, clean on each { remove(it) }
        assertExactResult(ok(server, req("post_function", "issue.set { setLabels { removeAll(found) } }")), "CHECKED",
                List.of(), List.of(ExpectedFinding.withFix("SET_LABELS_BULK_METHOD", "reference.matrix.hapi-boundary")),
                List.of(), NC_PF);
        assertExactResult(ok(server, req("post_function", "issue.set { setLabels { addAll(items) } }")), "CHECKED",
                List.of(), List.of(ExpectedFinding.withFix("SET_LABELS_BULK_METHOD", "reference.matrix.hapi-boundary")),
                List.of(), NC_PF);
        assertExactResult(ok(server, req("post_function", "issue.set { setLabels { found.each { remove(it) } } }")), "CHECKED",
                List.of(), List.of(), List.of(), NC_PF);

        // Replay of dialogSR1 post-function (comments + removeAll) and console script (comments + println)
        String dialogSr1PostFunction = String.join("\n",
                "// ScriptRunner DC - Custom script post-function",
                "final List<String> labelsToRemove = ['A', 'B']",
                "final Set<String> currentLabels = (issue.labels ?: []).collect { it.label } as Set<String>",
                "final Set<String> found = currentLabels.intersect(labelsToRemove as Set<String>)",
                "if (found.isEmpty()) { return }",
                "issue.set {",
                "    setLabels { removeAll(found) }",
                "}"
        );
        assertExactResult(ok(server, req("post_function", dialogSr1PostFunction)), "CHECKED",
                List.of(ExpectedFinding.of("COMMENTS_IN_SOURCE")),
                List.of(ExpectedFinding.withFix("SET_LABELS_BULK_METHOD", "reference.matrix.hapi-boundary")),
                List.of(), NC_PF);

        String dialogSr1Console = String.join("\n",
                "// ScriptRunner DC - Script Console",
                "final String jql = 'project = R4'",
                "println \"JQL: ${jql}\"",
                "final List<String> lines = []",
                "lines.take(500).each { println it }",
                "final String summary = \"total=${lines.size()}\"",
                "println summary",
                "return summary"
        );
        assertExactResult(ok(server, req("console", dialogSr1Console)), "CHECKED",
                List.of(ExpectedFinding.of("COMMENTS_IN_SOURCE"), ExpectedFinding.of("STDOUT_PRINT")),
                List.of(), List.of(), NC_CONSOLE);
    }

    @Test
    public void dialog151226_issueServiceAssignmentRequiresHapi() throws Exception {
        McpServer server = newServer();
        String issueService = String.join("\n",
                "import com.atlassian.jira.component.ComponentAccessor",
                "import com.atlassian.jira.event.issue.IssueEvent",
                "import com.atlassian.jira.event.type.EventType",
                "if (!(event instanceof IssueEvent) || event.eventTypeId != EventType.ISSUE_CREATED_ID) return",
                "if (event.issue.projectObject.key != 'SA') return",
                "def actor = event.user",
                "if (!actor) return",
                "def issueService = ComponentAccessor.issueService",
                "def readResult = issueService.getIssue(actor, event.issue.id)",
                "if (!readResult.valid) return",
                "def issue = readResult.issue",
                "if (issue.assignee != null) return",
                "def lead = issue.projectObject.projectLead",
                "if (!lead?.active) return",
                "def validation = issueService.validateAssign(actor, issue.id, lead.key)",
                "if (!validation.valid) return",
                "issueService.assign(actor, validation)");
        JsonNode rejected = ok(server, req("listener", issueService));
        assertEquals(rejected.toString(), 1, rejected.path("errors").size());
        JsonNode error = rejected.at("/errors/0");
        assertEquals("PREFER_HAPI", error.path("ruleId").asText());
        assertEquals("reference.matrix.hapi-boundary", error.path("fixCardId").asText());
        assertTrue(error.toString(), error.path("message").asText().contains("Issues.getByKey")
                && error.path("message").asText().contains("setAssignee"));

        String hapi = String.join("\n",
                "import com.adaptavist.hapi.jira.issues.Issues",
                "import com.adaptavist.hapi.jira.users.Users",
                "import com.atlassian.jira.event.issue.IssueEvent",
                "import com.atlassian.jira.event.type.EventType",
                "if (!(event instanceof IssueEvent) || event.eventTypeId != EventType.ISSUE_CREATED_ID) return",
                "if (event.issue.projectObject.key != 'SA' || !event.user) return",
                "Users.runAs(event.user.name) {",
                "    def issue = Issues.getByKey(event.issue.key)",
                "    def lead = issue.projectObject.projectLead",
                "    if (issue.assignee || !lead?.active) return",
                "    issue.update { setAssignee(lead) }",
                "}");
        JsonNode accepted = ok(server, req("listener", hapi));
        assertEquals(accepted.toString(), 0, accepted.path("errors").size());
        assertFalse(accepted.toString(), accepted.path("warnings").toString().contains("PREFER_HAPI"));

        String typedService = String.join("\n",
                "import com.atlassian.jira.bc.issue.IssueService",
                "import com.atlassian.jira.component.ComponentAccessor",
                "IssueService service = ComponentAccessor.getComponent(IssueService)",
                "def result = service.getIssue(event.user, event.issue.id)");
        JsonNode typed = ok(server, req("listener", typedService));
        assertTrue(typed.toString(), typed.toString().contains("PREFER_HAPI"));
    }

    @Test
    public void dialog101226_unknownBindingAndPreferHapi() throws Exception {
        McpServer server = newServer();
        ExpectedFinding unknownPf = ExpectedFinding.withFix("UNKNOWN_BINDING", "contract.post-function");
        ExpectedFinding preferHapi = ExpectedFinding.withFix("PREFER_HAPI", "reference.matrix.hapi-boundary");

        String hapiWithField = String.join("\n",
                "import com.atlassian.jira.user.ApplicationUser",
                "final Long fieldId = field as Long",
                "def value = issue.getCustomFieldValue(fieldId) as ApplicationUser",
                "if (!value) return",
                "issue.set { setAssignee(value) }");
        assertExactResult(ok(server, req("post_function", hapiWithField)), "CHECKED",
                List.of(unknownPf), List.of(), List.of(), NC_PF);

        String componentAccessorWithField = String.join("\n",
                "import com.atlassian.jira.component.ComponentAccessor",
                "import com.atlassian.jira.user.ApplicationUser",
                "def customField = ComponentAccessor.customFieldManager.getCustomFieldObject(field as String)",
                "if (!customField) return",
                "def value = issue.getCustomFieldValue(customField) as ApplicationUser",
                "if (!value) return",
                "issue.setAssignee(value)");
        assertExactResult(ok(server, req("post_function", componentAccessorWithField)), "CHECKED",
                List.of(unknownPf), List.of(preferHapi), List.of(), NC_PF);

        String strippedPrefix = String.join("\n",
                "import com.atlassian.jira.user.ApplicationUser",
                "final String rawField = field as String",
                "final Long fieldId = (rawField.startsWith('customfield_') ? rawField.substring('customfield_'.length()) : rawField) as Long",
                "def value = issue.getCustomFieldValue(fieldId) as ApplicationUser",
                "if (!value) return",
                "issue.set {",
                "    setAssignee(value)",
                "}");
        JsonNode stripped = ok(server, req("post_function", strippedPrefix));
        assertExactResult(stripped, "CHECKED", List.of(unknownPf), List.of(), List.of(), NC_PF);
        assertTrue(stripped.toString(), stripped.path("errors").get(0).path("message").asText().contains(": field."));

        String literalId = String.join("\n",
                "import com.atlassian.jira.user.ApplicationUser",
                "final Long testerFieldId = 10220L",
                "def tester = issue.getCustomFieldValue(testerFieldId) as ApplicationUser",
                "if (!tester) return",
                "issue.set {",
                "    setAssignee(tester)",
                "}");
        assertExactResult(ok(server, req("post_function", literalId)), "CHECKED",
                List.of(), List.of(), List.of(ExpectedFinding.of("LITERAL_JIRA_ID")), NC_PF);

        String scopes = String.join("\n",
                "import static java.lang.Math.max",
                "final Map<String, List<String>> byKey = [a: ['x']]",
                "def (left, right) = [1, 2]",
                "for (String key in byKey.keySet()) { log.info(key + left + max(left, right)) }",
                "try { issue.summary } catch (Exception e) { log.warn(e.message) }",
                "def total(int a) { a + 1 }",
                "passesCondition = byKey.isEmpty() && java.time.LocalDate.now() != null && total(right) > 0",
                "issue.labels.each { label -> log.info(label.label + undeclaredInsideClosure) }");
        assertExactResult(ok(server, req("condition", scopes)), "CHECKED", List.of(),
                List.of(ExpectedFinding.of("LOOP_NOT_EACH")), List.of(), NC_VAL_COND);
        assertExactResult(ok(server, req("validator", "if (originalIssue && issue.summary != target) { return }")), "CHECKED",
                List.of(ExpectedFinding.withFix("UNKNOWN_BINDING", "contract.validator")), List.of(), List.of(), NC_VAL_COND);
        assertExactResult(ok(server, req("console", "def x = field as Long")), "CHECKED",
                List.of(), List.of(), List.of(), NC_CONSOLE);

        String optionsScenario = String.join("\n",
                "import com.atlassian.jira.component.ComponentAccessor",
                "def cf = ComponentAccessor.customFieldManager.getCustomFieldObject(10100L)",
                "def options = ComponentAccessor.optionsManager.getOptions(cf.getRelevantConfig(issue))");
        assertExactResult(ok(server, req("post_function", optionsScenario)), "CHECKED",
                List.of(), List.of(), List.of(), NC_PF);
        assertExactResult(ok(server, req("listener", "import com.atlassian.jira.component.ComponentAccessor\n"
                        + "def u = ComponentAccessor.jiraAuthenticationContext.loggedInUser\n"
                        + "ComponentAccessor.issueManager.updateIssue(u, event.issue, null, false)")), "CHECKED",
                List.of(preferHapi), List.of(preferHapi), List.of(), NC_LISTENER);
    }

    @Test
    public void dialog151226_hapiAliasesAndValidationFallback() throws Exception {
        McpServer server = newServer();
        ExpectedFinding hapi = ExpectedFinding.withFix("PREFER_HAPI", "reference.matrix.hapi-boundary");
        String ca = "import com.atlassian.jira.component.ComponentAccessor as CA\n";
        for (String source : List.of(
                "def auth = CA.getJiraAuthenticationContext(); return auth.loggedInUser",
                "import com.atlassian.jira.bc.issue.search.SearchService\n"
                        + "def ss = CA.getComponent(SearchService); ss.search(user, query, pager)",
                "def im = CA.issueManager; return im.getIssueByCurrentKey(key).summary",
                "def im = CA.getIssueManager(); def found = im.getIssueObject(id); return found.key",
                "def om = CA.optionsManager; issue.setCustomFieldValue(cf, om.findByOptionId(optionId))",
                "def om = CA.optionsManager; def opt = om.getOptions(config).find { it.optionId == optionId }\n"
                        + "issue.setCustomFieldValue(cf, opt)")) {
            assertExactResult(ok(server, req("console", ca + source)), "CHECKED",
                    List.of(hapi), List.of(), List.of(), NC_CONSOLE);
        }
        for (String source : List.of(
                "def im = CA.issueManager; items.each { im.updateIssue(Users.loggedInUser, it, null, false) }",
                "def cfm = CA.customFieldManager; def cf = cfm.getCustomFieldObject(id); cf.updateValue(null, issue, change, holder)",
                "def im = CA.issueManager; def mutable = im.getIssueObject(id); mutable.setSummary(value)\n"
                        + "im.updateIssue(Users.loggedInUser, mutable, null, false)")) {
            assertExactResult(ok(server, req("console", ca + source)), "CHECKED",
                    List.of(), List.of(hapi), List.of(), NC_CONSOLE);
        }
        assertExactResult(ok(server, req("console", ca + "def im = CA.issueManager\n"
                + "items.each { im -> im.updateIssue(a,b,c,d) }\nim = other\nim.getIssueObject(id)\n"
                + "def om = CA.optionsManager; return om.getOptions(config).find { it.optionId == id }")),
                "CHECKED", List.of(), List.of(), List.of(), NC_CONSOLE);
    }

    @Test
    public void loopsMustUseEach() throws Exception {
        McpServer server = newServer();
        List<ExpectedFinding> loop = List.of(ExpectedFinding.of("LOOP_NOT_EACH"));
        for (String source : List.of(
                "for (def x in [1, 2]) { log.info(\"${x}\") }",
                "for (int i = 0; i < 3; i++) { log.info(\"${i}\") }",
                "def it = [1].iterator()\nwhile (it.hasNext()) { log.info(\"${it.next()}\") }",
                "int i = 0\ndo { i++ } while (i < 3)\nfor (def x : [1]) { log.info(\"${x}\") }")) {
            assertExactResult(ok(server, req("console", source)), "CHECKED", List.of(), loop, List.of(), NC_CONSOLE);
        }
        String clean = String.join("\n",
                "def m = [for: 1, while: 2]",
                "def s = 'for (x in y) while (true)'",
                "def lines = []",
                "[1, 2].take(1).each { if (it > 1) return; lines << \"${it}\" }",
                "return lines.join(s) + m");
        assertExactResult(ok(server, req("console", clean)), "CHECKED", List.of(), List.of(), List.of(), NC_CONSOLE);
    }

    @Test
    public void knowledgeBaseWorkflowExamplesHaveNoUnknownBindings() {
        Pattern groovyBlock = Pattern.compile("```groovy\\n(.*?)```", Pattern.DOTALL);
        int checked = 0;
        for (KnowledgeCorpus.Card card : corpus.cards()) {
            for (String kind : List.of("post_function", "validator", "condition")) {
                if (!"contract".equals(card.text().type()) || !card.kinds().contains(kind)) continue;
                Matcher m = groovyBlock.matcher(card.text().body());
                while (m.find()) {
                    DraftVerifier.Result result = DraftVerifier.verify(kind, m.group(1), null, id -> true);
                    assertTrue(card.text().id() + " / " + kind + ": " + result.errors(),
                            result.errors().stream().noneMatch(f -> f.ruleId().equals("UNKNOWN_BINDING")));
                    checked++;
                }
            }
        }
        assertTrue("no workflow KB examples found", checked > 0);
    }

    @Test
    public void assignFromUserFieldRecipePassesDraftCheck() throws Exception {
        String id = "recipe.field.assign-from-user-field";
        var target = new KnowledgeCorpus.Target(JIRA, POST_FUNCTION_SR);
        var card = corpus.resolve("post_function", target, List.of(id)).get(0).text();
        var blocks = ScriptRunnerCorpusCompileSupport.extractGroovyBlocks(id, card.type(), card.body());
        assertEquals("Expected one Groovy example in " + id, 1, blocks.size());

        JsonNode result = ok(newServer(), withTarget(req("post_function", blocks.get(0).code()),
                target.jira(), target.scriptRunner()));
        assertEquals("CHECKED", result.path("status").asText());
        assertFindingArray("errors", result.get("errors"), List.of());
    }
}
