package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;

/** AC-1…AC-6: reading and configuring ScriptRunner Listeners through MCP. */
public class ListenerToolsTest {
    private static final String CODE = "log.warn(\"changed ${issue.key}\")\ndef password = \"s3cr3t-value\"\n";

    private ListenerFixture sr;

    @Before
    public void setUp() throws Exception {
        sr = new ListenerFixture();
        sr.add(ListenerFixture.custom("a", "Assignee sync", CODE, List.of(2, "com.acme.SomeEvent", 999), List.of("NDA")));
        ListenerFixture.SlackMessageListenerConfiguration slack = new ListenerFixture.SlackMessageListenerConfiguration();
        slack.setId("b");
        slack.setNote("Slack");
        slack.setDisabled(true);
        slack.setVersion(3);
        slack.setEvents(List.of(""));
        slack.setProjects(List.of(""));
        sr.add(slack);
    }

    @After
    public void tearDown() throws Exception {
        sr.close();
    }

    /** A valid create request; {@code changes} replace or (with a null value) remove its fields. */
    private static String create(Object... changes) {
        ObjectNode request = BehaviourFixture.JSON.createObjectNode().put("dryRun", true).put("name", "New listener")
                .put("script", "log.warn(\"x\")");
        request.putArray("events").add("2");
        request.putArray("projects").add("nda");
        return with(request, changes);
    }

    private static String update(String id, Object... changes) {
        return with(BehaviourFixture.JSON.createObjectNode().put("dryRun", true).put("id", id), changes);
    }

    private static String with(ObjectNode request, Object[] changes) {
        for (int i = 0; i < changes.length; i += 2) {
            String field = (String) changes[i];
            if (changes[i + 1] == null) request.remove(field);
            else request.set(field, BehaviourFixture.JSON.valueToTree(changes[i + 1]));
        }
        return request.toString();
    }

    private JsonNode applyPreview(String request) throws Exception {
        JsonNode preview = sr.preview(request);
        assertTrue(preview.toString(), preview.hasNonNull("planId"));
        JsonNode operation = sr.apply(preview.path("planId").asText());
        assertEquals(operation.toString(), "COMPLETED", operation.path("status").asText());
        assertFalse(operation.toString(), operation.toString().contains(BehaviourFixture.PRIVATE_MARKER));
        return operation.path("result");
    }

    private ListenerFixture.CustomListenerConfiguration stored(String id) {
        return (ListenerFixture.CustomListenerConfiguration) sr.stored.get(id);
    }

    private static List<String> kinds(JsonNode list) {
        List<String> kinds = new ArrayList<>();
        list.forEach(item -> kinds.add(item.path("kind").asText()));
        return kinds;
    }

    private void assertBlocked(String request, String kind) throws Exception {
        JsonNode preview = sr.preview(request);
        assertEquals(preview.toString(), "BLOCKED", preview.path("status").asText());
        assertEquals(preview.toString(), List.of(kind), kinds(preview.path("conflicts")));
        assertFalse(preview.has("planId"));
        assertFalse(preview.has("planExpiresAt"));
        assertEquals(0, sr.writes);
    }

    @Test
    public void createWritesOnceAfterConfirmationAndNeverDuplicates() throws Exception {
        String code = "def x = 1\n".repeat(3_000) + "log.warn(x)";
        JsonNode preview = sr.preview(create("script", code, "events",
                List.of("2", "com.atlassian.jira.event.type.EventType")));

        assertEquals("WOULD_CREATE", preview.path("status").asText());
        assertTrue(preview.path("before").isNull());
        assertFalse(preview.path("after").has("id"));
        assertEquals(code, preview.at("/after/script/text").asText());
        assertEquals("[\"NDA\"]", preview.at("/after/projects").toString());
        assertTrue(preview.at("/after/enabled").asBoolean());
        assertEquals(List.of("SERVER_CODE", "EVENT_WITHOUT_PROJECT"), kinds(preview.path("warnings")));
        assertEquals(0, sr.writes);

        String planId = preview.path("planId").asText();
        JsonNode operation = sr.apply(planId);
        JsonNode result = operation.path("result");

        assertEquals(operation.toString(), "CREATED", result.path("status").asText());
        assertEquals(1, sr.writes);
        assertFalse(operation.toString(), operation.toString().contains("def x"));
        String id = result.path("listenerId").asText();
        assertEquals("New listener", result.path("name").asText());
        assertEquals(0, result.path("version").asInt());
        assertTrue(result.path("enabled").asBoolean());
        JsonNode read = sr.listeners("{\"id\":\"" + id + "\"}").at("/listeners/0");
        assertEquals(code, read.at("/script/text").asText());
        assertEquals(List.of(2, "com.atlassian.jira.event.type.EventType"), stored(id).getEvents());
        assertEquals(List.of("NDA"), stored(id).getProjects());

        assertTrue(sr.start(planId).path("alreadyStarted").asBoolean());
        assertEquals(1, sr.writes);
        JsonNode again = sr.preview(create());
        assertEquals("BLOCKED", again.path("status").asText());
        assertEquals("NAME_EXISTS", again.at("/conflicts/0/kind").asText());
        assertEquals(id, again.at("/conflicts/0/listenerId").asText());
    }

    @Test
    public void refusalsBeforeTheWriteNameTheReason() throws Exception {
        JsonNode syntax = sr.preview(create("script", "def a = 1\ndef x = = broken("));
        assertEquals(2, syntax.at("/conflicts/0/line").asInt());
        assertTrue(syntax.at("/conflicts/0/column").asInt() > 0);
        assertFalse(syntax.path("conflicts").toString().contains("broken"));
        assertBlocked(create("script", "def x = = broken("), "SYNTAX_ERROR");
        for (String event : new String[]{"999", "02", "com.acme.Missing", "java.lang.String", "99999999999999999999"}) {
            assertBlocked(create("events", List.of(event)), "UNKNOWN_EVENT");
        }
        assertBlocked(create("projects", List.of("NOPE")), "UNKNOWN_PROJECT");
        assertBlocked(update("b", "name", "Other"), "UNSUPPORTED_KIND");
        assertBlocked(update("a", "name", "Slack"), "NAME_EXISTS");

        JsonNode missing = sr.preview(update("zzz", "enabled", false));
        assertEquals("NOT_FOUND", missing.path("status").asText());
        assertFalse(missing.has("planId"));
        JsonNode unchanged = sr.preview(update("a", "name", " Assignee sync ", "enabled", true, "projects", List.of("NDA")));
        assertEquals("UNCHANGED", unchanged.path("status").asText());
        assertFalse(unchanged.has("planId"));
        assertEquals(0, sr.writes);
    }

    @Test
    public void malformedRequestsNeverReachScriptRunner() throws Exception {
        for (String request : new String[]{"{}", "{\"dryRun\":true}", create("name", null), create("name", " "),
                create("name", "n".repeat(256)), create("script", null), create("script", ""),
                create("script", " \r\n\t"), update("a", "script", "  "),
                create("script", "x".repeat(50_001)), create("script", 5), create("events", null),
                create("events", List.of()), create("events", List.of("")), create("events", List.of("2", "2")),
                create("events", List.of(2)), create("projects", null), create("projects", List.of()),
                create("projects", List.of("NDA", "nda")), create("allProjects", true),
                create("projects", null, "allProjects", false), create("enabled", "true"), create("extra", 1),
                update(" ", "enabled", false),
                "{\"dryRun\":true,\"id\":null,\"enabled\":false}",
                "{\"dryRun\":false,\"planId\":\"p\",\"enabled\":false}"}) {
            JsonNode answer = sr.call("configure_listener", request);
            assertTrue(request + answer, answer.has("error") || answer.at("/result/isError").asBoolean());
        }
        verifyNoInteractions(sr.plugin);
    }

    @Test
    public void incompatibleStructureIsRefusedWithoutAWrite() throws Exception {
        sr.missingMethod = true;
        assertTrue(BehaviourFixture.errorText(sr.call("configure_listener", create())).contains("incompatible"));
        assertEquals(0, sr.writes);
    }

    @Test
    public void unverifiedVersionWarnsAndStillWrites() throws Exception {
        sr.version = "10.1.0";
        JsonNode preview = sr.preview(create("projects", null, "allProjects", true));

        assertFalse(preview.path("verifiedFormat").asBoolean());
        assertEquals(List.of("UNVERIFIED_SR_VERSION", "SERVER_CODE", "ALL_PROJECTS"), kinds(preview.path("warnings")));
        JsonNode result = sr.apply(preview.path("planId").asText()).path("result");
        assertEquals("CREATED", result.path("status").asText());
        assertEquals(List.of(""), stored(result.path("listenerId").asText()).getProjects());
    }

    @Test
    public void disablingAndEnablingKeepsEverythingElse() throws Exception {
        stored("a").getScriptConfig().setParameters(new LinkedHashMap<>(Map.of("canned", "value")));
        List<Object> events = List.copyOf(stored("a").getEvents());

        for (boolean enabled : new boolean[]{false, true}) {
            JsonNode preview = sr.preview(update("a", "enabled", enabled));
            assertEquals("WOULD_UPDATE", preview.path("status").asText());
            assertEquals("[\"enabled\"]", preview.path("changes").toString());
            assertFalse(preview.path("before").path("script").has("text"));
            JsonNode result = sr.apply(preview.path("planId").asText()).path("result");
            assertEquals("UPDATED", result.path("status").asText());
            assertEquals("a", result.path("listenerId").asText());
            assertEquals(enabled, result.path("enabled").asBoolean());
            assertEquals(!enabled, stored("a").getDisabled());
        }

        assertEquals(2, sr.writes);
        assertEquals(2, sr.stored.size());
        assertEquals(CODE, stored("a").getScriptConfig().getScript());
        assertEquals(events, stored("a").getEvents());
        assertEquals(List.of("NDA"), stored("a").getProjects());
        assertEquals(Map.of("canned", "value"), stored("a").getScriptConfig().getParameters());
    }

    @Test
    public void secureAndFileListenersAreDisabledWithoutShowingOrLosingCode() throws Exception {
        ListenerFixture.CustomListenerConfiguration secure =
                ListenerFixture.custom("s", "Secure", "HIDDEN_SOURCE", List.of(999), List.of("GONE"));
        secure.getScriptConfig().setSecure(true);
        ListenerFixture.CustomListenerConfiguration file =
                ListenerFixture.custom("f", "File", null, List.of(2), List.of("NDA"));
        file.getScriptConfig().setScriptPath("com/acme/L.groovy");
        sr.add(secure).add(file);

        for (String id : new String[]{"s", "f"}) {
            assertBlocked(update(id, "script", "log.warn(1)"), "SCRIPT_NOT_EDITABLE");
            int before = sr.writes;
            JsonNode preview = sr.preview(update(id, "enabled", false));
            assertFalse(preview.toString(), preview.toString().contains("HIDDEN_SOURCE"));
            assertFalse(preview.path("after").path("script").has("text"));
            JsonNode operation = sr.apply(preview.path("planId").asText());
            assertEquals("UPDATED", operation.at("/result/status").asText());
            assertFalse(operation.toString(), operation.toString().contains("HIDDEN_SOURCE"));
            assertTrue(stored(id).getDisabled());
            assertEquals(before + 1, sr.writes);
            sr.writes = 0;
        }
        assertEquals("HIDDEN_SOURCE", stored("s").getScriptConfig().getScript());
        assertTrue(stored("s").getScriptConfig().getSecure());
        assertEquals("com/acme/L.groovy", stored("f").getScriptConfig().getScriptPath());
        assertEquals(List.of("GONE"), stored("s").getProjects());
    }

    @Test
    public void changedCodeIsShownBeforeAndAfter() throws Exception {
        JsonNode preview = sr.preview(update("a", "script", "log.warn(\"new\")"));

        assertEquals(CODE.replace("s3cr3t-value", "[REDACTED]"), preview.at("/before/script/text").asText());
        assertEquals("log.warn(\"new\")", preview.at("/after/script/text").asText());
        assertEquals("[\"script\"]", preview.path("changes").toString());
        assertEquals("UPDATED", sr.apply(preview.path("planId").asText()).at("/result/status").asText());
        assertEquals("log.warn(\"new\")", stored("a").getScriptConfig().getScript());
        assertEquals(1, stored("a").getVersion().intValue());
    }

    @Test
    public void foreignEditBeforeApplyMakesThePreviewStale() throws Exception {
        String planId = sr.preview(update("a", "enabled", false)).path("planId").asText();
        stored("a").setNote("Renamed in SR");
        stored("a").setVersion(1);

        assertEquals("PREVIEW_STALE", sr.apply(planId).at("/result/errorCode").asText());

        assertEquals(0, sr.writes);
        assertEquals("Renamed in SR", stored("a").getNote());
        assertFalse(stored("a").getDisabled());
    }

    @Test
    public void foreignEditBetweenComparisonAndWriteIsNotOverwritten() throws Exception {
        sr.beforeWrite = () -> {
            stored("a").setNote("Renamed in SR");
            stored("a").setVersion(1);
        };

        JsonNode result = applyPreview(update("a", "enabled", false));

        assertEquals("UNKNOWN", result.path("status").asText());
        assertEquals("WRITE_UNKNOWN", result.path("errorCode").asText());
        assertEquals("a", result.path("listenerId").asText());
        assertEquals(1, sr.writes);
        assertEquals("Renamed in SR", stored("a").getNote());
        assertFalse(stored("a").getDisabled());
    }

    @Test
    public void maskedSecretIsRestoredAndNeverDisclosed() throws Exception {
        String shown = sr.listeners("{\"id\":\"a\"}").at("/listeners/0/script/text").asText();
        String edited = shown.replace("changed", "touched");
        JsonNode preview = sr.preview(update("a", "script", edited));

        assertEquals("WOULD_UPDATE", preview.path("status").asText());
        assertEquals(edited, preview.at("/after/script/text").asText());
        assertEquals(List.of("SERVER_CODE", "EVENT_WITHOUT_PROJECT", "MASKED_CODE"), kinds(preview.path("warnings")));
        assertEquals("[2]", preview.at("/warnings/2/lines").toString());
        String warning = preview.at("/warnings/2/message").asText();
        assertTrue(warning, warning.contains("executable expression"));
        assertTrue(warning, warning.contains("kept as is"));
        assertTrue(warning, warning.contains("original source"));
        assertFalse(preview.toString().contains("s3cr3t-value"));
        String planId = preview.path("planId").asText();
        String savedRequest = sr.undo.plans.peekRequest("configure_listener", "admin", planId);
        assertFalse(savedRequest, savedRequest.contains("s3cr3t-value"));

        JsonNode operation = sr.apply(planId);

        assertEquals("UPDATED", operation.at("/result/status").asText());
        assertFalse(operation.toString(), operation.toString().contains("s3cr3t-value"));
        assertFalse(operation.toString(), operation.toString().contains("touched"));
        assertEquals(CODE.replace("changed", "touched"), stored("a").getScriptConfig().getScript());
    }

    @Test
    public void unmatchedMaskIsRefused() throws Exception {
        String two = "def password = \"one-secret\"\ndef password = \"two-secret\"\n";
        String pem = "def key = '''-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----'''\n";
        sr.add(ListenerFixture.custom("two", "Two", two, List.of(2), List.of("NDA")))
                .add(ListenerFixture.custom("pem", "Pem", pem, List.of(2), List.of("NDA")));

        for (String request : new String[]{
                update("two", "script", "log.warn(1)\ndef password = \"[REDACTED]\"\n"),
                update("a", "script", "log.warn(1)\ndef token = \"[REDACTED]\"\n"),
                update("pem", "script", "log.warn(1)\ndef key = '''[REDACTED]'''\n"),
                create("script", "log.warn(1)\ndef password = \"[REDACTED]\"\n")}) {
            assertBlocked(request, "REDACTED_NOT_RESTORABLE");
            JsonNode preview = sr.preview(request);
            assertEquals(2, preview.at("/conflicts/0/line").asInt());
            assertFalse(preview.toString(), preview.toString().contains("-secret"));
        }

        JsonNode disable = sr.preview(update("pem", "enabled", false));
        assertEquals("[1,2,3]", disable.at("/warnings/1/lines").toString());
        assertFalse(disable.toString().contains("abc"));
    }

    @Test
    public void exceptionBeforeTheWriteIsFailed() throws Exception {
        sr.failBeforeWrite = true;

        JsonNode created = applyPreview(create());
        assertEquals("FAILED", created.path("status").asText());
        assertEquals("WRITE_REJECTED", created.path("errorCode").asText());
        assertFalse(created.path("listenerId").asText().isEmpty());
        assertEquals(1, sr.writes);

        JsonNode updated = applyPreview(update("a", "enabled", false));
        assertEquals("FAILED", updated.path("status").asText());
        assertEquals("a", updated.path("listenerId").asText());
        assertEquals(2, sr.writes);
    }

    @Test
    public void exceptionAfterTheWriteIsPartial() throws Exception {
        sr.failAfterWrite = true;

        JsonNode result = applyPreview(create());

        assertEquals("PARTIAL", result.path("status").asText());
        assertEquals("ACTIVATION_UNCONFIRMED", result.path("errorCode").asText());
        assertTrue(sr.stored.containsKey(result.path("listenerId").asText()));
        assertEquals(1, sr.writes);
    }

    @Test
    public void failedReadBackIsUnknown() throws Exception {
        sr.failReadAfterWrite = true;
        String planId = sr.preview(create()).path("planId").asText();

        JsonNode result = sr.apply(planId).path("result");

        assertEquals("UNKNOWN", result.path("status").asText());
        assertEquals("WRITE_UNKNOWN", result.path("errorCode").asText());
        assertTrue(sr.stored.containsKey(result.path("listenerId").asText()));
        assertEquals(1, sr.writes);
    }

    @Test
    public void foreignEditAfterAFailedRefreshIsUnknownNotFailed() throws Exception {
        sr.failAfterWrite = true;
        sr.afterWrite = () -> {
            stored("a").setNote("Fixed by another admin");
            stored("a").setVersion(2);
        };

        JsonNode result = applyPreview(update("a", "enabled", false));

        assertEquals("UNKNOWN", result.path("status").asText());
        assertEquals("WRITE_UNKNOWN", result.path("errorCode").asText());
        assertEquals("a", result.path("listenerId").asText());
        assertEquals(1, sr.writes);
        assertEquals("Fixed by another admin", stored("a").getNote());
    }

    @Test
    public void listShowsEveryListenerWithoutCode() throws Exception {
        JsonNode page = sr.listeners("{}");

        assertEquals("9.46.0", page.path("scriptRunnerVersion").asText());
        assertTrue(page.path("verifiedFormat").asBoolean());
        assertEquals(2, page.path("total").asInt());
        assertTrue(page.path("nextOffset").isNull());

        JsonNode custom = page.at("/listeners/0");
        assertEquals("a", custom.path("id").asText());
        assertEquals(0, custom.path("version").asInt());
        assertEquals("Assignee sync", custom.path("name").asText());
        assertEquals("CUSTOM", custom.path("kind").asText());
        assertTrue(custom.path("editable").asBoolean());
        assertTrue(custom.path("enabled").asBoolean());
        assertEquals(BehaviourFixture.JSON.readTree("[{\"id\":2,\"name\":\"Issue Updated\"},"
                + "{\"className\":\"com.acme.SomeEvent\"},{\"id\":999,\"name\":null}]"), custom.path("events"));
        assertFalse(custom.path("allIssueEvents").asBoolean());
        assertEquals("[\"NDA\"]", custom.path("projects").toString());
        assertFalse(custom.path("allProjects").asBoolean());
        assertEquals("INLINE", custom.at("/script/kind").asText());
        assertEquals(CODE.length(), custom.at("/script/chars").asInt());
        assertTrue(custom.at("/script/redacted").asBoolean());
        assertFalse(custom.path("script").has("text"));
        assertFalse(page.toString().contains("changed"));

        JsonNode other = page.at("/listeners/1");
        assertEquals("b", other.path("id").asText());
        assertEquals(3, other.path("version").asInt());
        assertEquals("SlackMessageListener", other.path("kind").asText());
        assertFalse(other.path("editable").asBoolean());
        assertFalse(other.path("enabled").asBoolean());
        assertTrue(other.path("allIssueEvents").asBoolean());
        assertEquals(0, other.path("events").size());
        assertTrue(other.path("allProjects").asBoolean());
        assertEquals(0, other.path("projects").size());
        assertFalse(other.has("script"));
        assertEquals(0, sr.writes);
    }

    @Test
    public void byIdReturnsTheWholeCodeMasked() throws Exception {
        String longCode = "def x = 1\n".repeat(5_000) + "def password = \"s3cr3t-value\"\n";
        sr.add(ListenerFixture.custom("c", "Long", longCode, List.of(2), List.of("NDA")));

        JsonNode page = sr.listeners("{\"id\":\"c\"}");

        assertEquals(1, page.path("total").asInt());
        assertEquals(1, page.path("listeners").size());
        assertEquals(longCode.replace("s3cr3t-value", "[REDACTED]"), page.at("/listeners/0/script/text").asText());
        assertFalse(page.toString().contains("s3cr3t-value"));
    }

    @Test
    public void fileSecureAndAbsentScriptsDiscloseNoCode() throws Exception {
        ListenerFixture.CustomListenerConfiguration file =
                ListenerFixture.custom("f", "File", null, List.of(2), List.of("NDA"));
        file.getScriptConfig().setScriptPath("com/acme/L.groovy");
        ListenerFixture.CustomListenerConfiguration secure =
                ListenerFixture.custom("s", "Secure", "HIDDEN_SOURCE", List.of(2), List.of("NDA"));
        secure.getScriptConfig().setSecure(true);
        sr.add(file).add(secure).add(ListenerFixture.custom("n", "None", null, List.of(2), List.of("NDA")));

        JsonNode fileScript = sr.listeners("{\"id\":\"f\"}").at("/listeners/0/script");
        assertEquals("FILE", fileScript.path("kind").asText());
        assertEquals("com/acme/L.groovy", fileScript.path("scriptPath").asText());
        assertFalse(fileScript.has("text"));

        String secureAnswer = sr.listeners("{\"id\":\"s\"}").toString();
        assertTrue(secureAnswer, secureAnswer.contains("\"UNKNOWN\""));
        assertFalse(secureAnswer, secureAnswer.contains("HIDDEN_SOURCE"));

        assertEquals("NONE", sr.listeners("{\"id\":\"n\"}").at("/listeners/0/script/kind").asText());
    }

    @Test
    public void pagesInIdOrder() throws Exception {
        JsonNode first = sr.listeners("{\"limit\":1}");
        assertEquals("a", first.at("/listeners/0/id").asText());
        assertEquals(1, first.path("nextOffset").asInt());
        JsonNode second = sr.listeners("{\"offset\":1,\"limit\":1}");
        assertEquals("b", second.at("/listeners/0/id").asText());
        assertTrue(second.path("nextOffset").isNull());
        assertEquals(0, sr.listeners("{\"offset\":7}").path("listeners").size());
    }

    @Test
    public void unverifiedVersionIsStillRead() throws Exception {
        sr.version = "10.1.0";

        JsonNode page = sr.listeners("{}");

        assertFalse(page.path("verifiedFormat").asBoolean());
        assertEquals(2, page.path("total").asInt());
    }

    @Test
    public void badArgumentsAreRefusedBeforeScriptRunnerIsAsked() throws Exception {
        for (String arguments : new String[]{"{\"id\":null}", "{\"id\":\" \"}", "{\"id\":5}", "{\"extra\":1}",
                "{\"offset\":-1}", "{\"limit\":0}", "{\"limit\":51}", "{\"id\":\"a\",\"limit\":1}"}) {
            JsonNode answer = sr.call("get_listeners", arguments);
            assertTrue(arguments + answer, answer.has("error") || answer.at("/result/isError").asBoolean());
        }
        assertEquals(0, sr.reads);
        BehaviourFixture.errorText(sr.call("get_listeners", "{\"id\":\"missing\"}"));
    }

    @Test
    public void nonAdministratorIsRefusedWithoutTouchingScriptRunner() throws Exception {
        doThrow(new AccessException("Jira administrator permission is required.", false)).when(sr.guard).requireAdministrator();

        try {
            sr.call("get_listeners", "{}");
            fail("Expected the administrator guard to reject the call");
        } catch (AccessException denied) {
            verifyNoInteractions(sr.plugins, sr.plugin);
        }
        assertEquals(0, sr.reads);
    }

    @Test
    public void unusableScriptRunnerIsRefusedWithoutItsExceptionText() throws Exception {
        sr.failLoad = true;
        BehaviourFixture.errorText(sr.call("get_listeners", "{}"));
        sr.failLoad = false;
        sr.missingMethod = true;
        assertTrue(BehaviourFixture.errorText(sr.call("get_listeners", "{}")).contains("incompatible"));
        sr.missingMethod = false;
        sr.serviceBeans = 2;
        BehaviourFixture.errorText(sr.call("get_listeners", "{}"));
        sr.serviceBeans = 0;
        BehaviourFixture.errorText(sr.call("get_listeners", "{}"));
        sr.enabled = false;
        assertTrue(BehaviourFixture.errorText(sr.call("get_listeners", "{}")).contains("disabled"));
        sr.installed = false;
        assertTrue(BehaviourFixture.errorText(sr.call("get_listeners", "{}")).contains("not installed"));
    }
}
