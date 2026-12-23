package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.impl.undo.UndoTestFixture;
import ru.rasulov.scriptrunner.impl.ScheduledJobFixture.EscalationServiceCommand;
import ru.rasulov.scriptrunner.impl.ScheduledJobFixture.IssueArchivingCommand;
import ru.rasulov.scriptrunner.impl.ScheduledJobFixture.JiraCustomScheduledJobCommand;
import ru.rasulov.scriptrunner.impl.ScheduledJobFixture.ScheduleType;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** AC-1…AC-6: reading and configuring ScriptRunner Jobs through MCP. */
public class ScheduledJobToolsTest {
    private static final String CODE = "log.warn(\"tick\")\ndef password = \"s3cr3t-value\"\n";
    private static final String DAILY = "0 0 3 * * ?";
    private static final String ALICE = "JIRAUSER10100";
    private static final long FUTURE = 4_102_444_800_000L;

    private ScheduledJobFixture sr;
    private String lastPlan;

    @Before
    public void setUp() throws Exception {
        sr = new ScheduledJobFixture();
        sr.add(ScheduledJobFixture.custom("a", "Nightly", ALICE, DAILY, CODE));
        EscalationServiceCommand escalation = new EscalationServiceCommand();
        escalation.setId("b");
        escalation.setNotes("Escalate");
        escalation.setUserId("JIRAUSER99999");
        escalation.setCronExpression(DAILY);
        escalation.setDisabled(true);
        escalation.setVersion(3);
        sr.add(escalation);
    }

    @After
    public void tearDown() throws Exception {
        sr.close();
    }

    /** A valid create request; {@code changes} replace or (with a null value) remove its fields. */
    private static String create(Object... changes) {
        ObjectNode request = BehaviourFixture.JSON.createObjectNode().put("dryRun", true).put("name", "New job")
                .put("username", "alice").put("cronExpression", DAILY).put("script", "log.warn(\"x\")");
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

    private String planOf(String request) throws Exception {
        JsonNode preview = sr.preview(request);
        assertTrue(preview.toString(), preview.hasNonNull("planId"));
        return preview.path("planId").asText();
    }

    private JsonNode applyPreview(String request) throws Exception {
        JsonNode operation = sr.apply(planOf(request));
        assertEquals(operation.toString(), "COMPLETED", operation.path("status").asText());
        assertNoSecrets(operation);
        return operation.path("result");
    }

    /** Either start_operation refuses at once or the started operation ends with the same code. */
    private static void assertStale(JsonNode answer) {
        JsonNode outcome = answer.has("result") ? answer.path("result") : answer;
        assertEquals(answer.toString(), "PREVIEW_STALE", outcome.path("errorCode").asText());
    }

    private static void assertNoSecrets(JsonNode answer) {
        String text = answer.toString();
        assertFalse(text, text.contains(BehaviourFixture.PRIVATE_MARKER));
        assertFalse(text, text.contains("s3cr3t-value"));
        assertFalse(text, text.contains("log.warn"));
    }

    private JiraCustomScheduledJobCommand stored(String id) {
        return (JiraCustomScheduledJobCommand) sr.stored.get(id);
    }

    private static List<String> kinds(JsonNode list) {
        List<String> kinds = new ArrayList<>();
        list.forEach(item -> kinds.add(item.path("kind").asText()));
        return kinds;
    }

    private JsonNode assertBlocked(String request, String... expected) throws Exception {
        int before = sr.writes;
        JsonNode preview = sr.preview(request);
        assertEquals(preview.toString(), "BLOCKED", preview.path("status").asText());
        assertEquals(preview.toString(), List.of(expected), kinds(preview.path("conflicts")));
        assertFalse(preview.has("planId"));
        assertFalse(preview.has("planExpiresAt"));
        assertEquals(before, sr.writes);
        return preview;
    }

    private void assertToolError(String tool, String arguments) throws Exception {
        JsonNode answer = sr.call(tool, arguments);
        assertTrue(arguments + answer, answer.has("error") || answer.at("/result/isError").asBoolean());
        assertFalse(answer.toString(), answer.toString().contains(BehaviourFixture.PRIVATE_MARKER));
    }

    private JiraCustomScheduledJobCommand once(String id, long date) {
        JiraCustomScheduledJobCommand job = ScheduledJobFixture.custom(id, "Once " + id, ALICE, null, "log.warn(1)");
        job.setScheduleType(ScheduleType.INTERVAL);
        job.setRunOnceDate(new Date(date));
        return job;
    }

    // ---- AC-1 ----

    @Test
    public void listShowsEveryKindInIdOrderWithoutCode() throws Exception {
        sr.add(ScheduledJobFixture.custom("d", "Every five", "JIRAUSER00000", "5", "x()")).add(once("e", FUTURE));
        IssueArchivingCommand archiving = new IssueArchivingCommand();
        archiving.setId("c");
        sr.add(archiving);

        JsonNode page = sr.jobs("{}");

        assertEquals("9.46.0", page.path("scriptRunnerVersion").asText());
        assertTrue(page.path("verifiedFormat").asBoolean());
        assertEquals(5, page.path("total").asInt());
        assertEquals(20, page.path("limit").asInt());
        assertTrue(page.path("nextOffset").isNull());
        JsonNode custom = page.at("/jobs/0");
        assertEquals(BehaviourFixture.JSON.readTree("{\"id\":\"a\",\"version\":0,\"name\":\"Nightly\","
                + "\"kind\":\"CUSTOM\",\"editable\":true,\"enabled\":true,\"username\":\"alice\","
                + "\"userKey\":\"JIRAUSER10100\",\"scheduleType\":\"CRON\",\"cronExpression\":\"0 0 3 * * ?\","
                + "\"runOnceDate\":null,\"nextRunTime\":null,\"script\":{\"kind\":\"INLINE\",\"chars\":" + CODE.length()
                + ",\"redacted\":true}}"), custom);
        JsonNode escalation = page.at("/jobs/1");
        assertEquals("EscalationServiceCommand", escalation.path("kind").asText());
        assertFalse(escalation.path("editable").asBoolean());
        assertFalse(escalation.path("enabled").asBoolean());
        assertEquals(3, escalation.path("version").asInt());
        assertTrue(escalation.path("username").isNull());
        assertFalse(escalation.has("script"));
        assertEquals("IssueArchivingCommand", page.at("/jobs/2/kind").asText());
        assertEquals("UNKNOWN", page.at("/jobs/2/scheduleType").asText());
        assertEquals("INTERVAL", page.at("/jobs/3/scheduleType").asText());
        assertEquals("5", page.at("/jobs/3/cronExpression").asText());
        assertTrue(page.at("/jobs/3/username").isNull());
        assertEquals("ONCE", page.at("/jobs/4/scheduleType").asText());
        assertEquals(FUTURE, page.at("/jobs/4/runOnceDate").asLong());
        assertFalse(page.toString().contains("tick"));
        assertEquals(0, sr.writes);
    }

    @Test
    public void pagesAreBoundedAndByIdReturnsTheWholeMaskedCode() throws Exception {
        for (int i = 0; i < 49; i++) {
            sr.add(ScheduledJobFixture.custom(String.format("p%02d", i), "P" + i, ALICE, DAILY, "x()"));
        }
        JsonNode first = sr.jobs("{\"limit\":1}");
        assertEquals("a", first.at("/jobs/0/id").asText());
        assertEquals(1, first.path("nextOffset").asInt());
        assertEquals(20, sr.jobs("{}").path("jobs").size());
        JsonNode full = sr.jobs("{\"limit\":50}");
        assertEquals(51, full.path("total").asInt());
        assertEquals(50, full.path("jobs").size());
        assertEquals(1, sr.jobs("{\"offset\":50,\"limit\":50}").path("jobs").size());
        assertEquals(0, sr.jobs("{\"offset\":99}").path("jobs").size());

        String longCode = "def x = 1\n".repeat(4_990) + "def password = \"s3cr3t-value\"\n";
        stored("a").getScriptConfig().setScript(longCode);
        JsonNode one = sr.jobs("{\"id\":\"a\"}");
        assertEquals(1, one.path("total").asInt());
        assertEquals(1, one.path("jobs").size());
        assertEquals(longCode.replace("s3cr3t-value", "[REDACTED]"), one.at("/jobs/0/script/text").asText());
        assertFalse(one.toString().contains("s3cr3t-value"));

        for (String arguments : new String[]{"{\"id\":null}", "{\"id\":\" \"}", "{\"id\":5}", "{\"extra\":1}",
                "{\"offset\":-1}", "{\"limit\":0}", "{\"limit\":51}", "{\"limit\":\"2\"}",
                "{\"id\":\"a\",\"limit\":1}", "{\"id\":\"a\",\"offset\":0}"}) {
            assertToolError("get_scheduled_jobs", arguments);
        }
        assertTrue(BehaviourFixture.errorText(sr.call("get_scheduled_jobs", "{\"id\":\"zzz\"}"))
                .contains("get_scheduled_jobs"));
    }

    @Test
    public void fileAndSecureScriptsDiscloseNoCode() throws Exception {
        JiraCustomScheduledJobCommand file = ScheduledJobFixture.custom("f", "File", ALICE, DAILY, null);
        file.getScriptConfig().setScriptPath("com/acme/J.groovy");
        JiraCustomScheduledJobCommand secure = ScheduledJobFixture.custom("s", "Secure", ALICE, DAILY, "HIDDEN_SOURCE");
        secure.getScriptConfig().setSecure(true);
        sr.add(file).add(secure).add(ScheduledJobFixture.custom("n", "None", ALICE, DAILY, null));

        JsonNode fileScript = sr.jobs("{\"id\":\"f\"}").at("/jobs/0/script");
        assertEquals("FILE", fileScript.path("kind").asText());
        assertEquals("com/acme/J.groovy", fileScript.path("scriptPath").asText());
        assertFalse(fileScript.has("text"));
        JsonNode hidden = sr.jobs("{\"id\":\"s\"}");
        assertEquals("UNKNOWN", hidden.at("/jobs/0/script/kind").asText());
        assertFalse(hidden.toString().contains("HIDDEN_SOURCE"));
        assertEquals("NONE", sr.jobs("{\"id\":\"n\"}").at("/jobs/0/script/kind").asText());

        for (String id : new String[]{"f", "s"}) {
            assertBlocked(update(id, "script", "log.warn(1)"), "SCRIPT_NOT_EDITABLE");
            JsonNode preview = sr.preview(update(id, "enabled", false));
            assertFalse(preview.toString().contains("HIDDEN_SOURCE"));
            assertEquals("UPDATED", sr.apply(preview.path("planId").asText()).at("/result/status").asText());
        }
        assertEquals("HIDDEN_SOURCE", stored("s").getScriptConfig().getScript());
        assertTrue(stored("s").getScriptConfig().getSecure());
        assertEquals("com/acme/J.groovy", stored("f").getScriptConfig().getScriptPath());
        stored("n").setDisabled(true);
        assertBlocked(update("n", "enabled", true), "SCRIPT_MISSING");
    }

    @Test
    public void nextRunTimeComesFromTheCommandThenTheCalculatorOrIsNull() throws Exception {
        sr.calculated = 5_000L;
        assertEquals(5_000L, sr.jobs("{\"id\":\"a\"}").at("/jobs/0/nextRunTime").asLong());
        stored("a").setNextRunTime(7_000L);
        assertEquals(7_000L, sr.jobs("{\"id\":\"a\"}").at("/jobs/0/nextRunTime").asLong());

        stored("a").setNextRunTime(null);
        sr.failCalculator = true;
        assertTrue(sr.jobs("{\"id\":\"a\"}").at("/jobs/0/nextRunTime").isNull());
        sr.failCalculator = false;
        sr.calculatorBeans = 0;
        assertTrue(sr.jobs("{\"id\":\"a\"}").at("/jobs/0/nextRunTime").isNull());

        sr.calculatorBeans = 1;
        sr.calculatorCalls = 0;
        assertTrue(sr.jobs("{\"id\":\"b\"}").at("/jobs/0/nextRunTime").isNull());
        sr.jobs("{\"offset\":1}");
        assertEquals("the calculator is asked only for enabled jobs of the page", 0, sr.calculatorCalls);
    }

    @Test
    public void withoutScriptRunnerBothToolsRefuseAndOtherToolsWork() throws Exception {
        sr.failLoad = true;
        assertToolError("get_scheduled_jobs", "{}");
        sr.failLoad = false;
        sr.missingReadMethod = true;
        assertTrue(BehaviourFixture.errorText(sr.call("get_scheduled_jobs", "{}")).contains("incompatible"));
        sr.missingReadMethod = false;
        for (int beans : new int[]{0, 2}) {
            sr.managerBeans = beans;
            assertToolError("get_scheduled_jobs", "{}");
            assertToolError("configure_scheduled_job", create());
        }
        sr.managerBeans = 1;
        sr.enabled = false;
        assertTrue(BehaviourFixture.errorText(sr.call("get_scheduled_jobs", "{}")).contains("disabled"));
        sr.installed = false;
        assertTrue(BehaviourFixture.errorText(sr.call("get_scheduled_jobs", "{}")).contains("not installed"));
        assertTrue(BehaviourFixture.errorText(sr.call("configure_scheduled_job", create())).contains("not installed"));
        assertTrue(BehaviourFixture.errorText(sr.call("get_operation", "{\"operationId\":\"none\"}"))
                .contains("operation is unavailable"));
        assertEquals(0, sr.writes);
    }

    @Test
    public void nonAdministratorIsRefusedWithoutTouchingScriptRunner() throws Exception {
        doThrow(new AccessException("Jira administrator permission is required.", false))
                .when(sr.guard).requireAdministrator();
        for (String[] call : new String[][]{{"get_scheduled_jobs", "{}"}, {"configure_scheduled_job", create()}}) {
            try {
                sr.call(call[0], call[1]);
                fail("Expected the administrator guard to reject the call");
            } catch (AccessException denied) {
                verifyNoInteractions(sr.plugins, sr.plugin);
            }
        }
    }

    // ---- AC-2 ----

    @Test
    public void createStoresTheUserKeyAndOneJobAfterConfirmation() throws Exception {
        JsonNode preview = sr.preview(create("cronExpression", "0/5 * * * * ?", "script", "  log.warn(\"x\")\n"));

        assertEquals("WOULD_CREATE", preview.path("status").asText());
        assertTrue(preview.path("before").isNull());
        JsonNode after = preview.path("after");
        assertFalse(after.has("id"));
        assertEquals("alice", after.path("username").asText());
        assertEquals(ALICE, after.path("userKey").asText());
        assertEquals("CRON", after.path("scheduleType").asText());
        assertEquals("  log.warn(\"x\")\n", after.at("/script/text").asText());
        assertTrue(after.path("nextRunTime").isNull());
        assertTrue(after.path("enabled").asBoolean());
        String schedule = after.path("scheduleDescription").asText();
        assertTrue(schedule, schedule.contains("described 0/5 * * * * ?"));
        assertTrue(schedule, schedule.contains("Jira scheduler"));
        assertEquals(List.of("SERVER_CODE", "FREQUENT_SCHEDULE"), kinds(preview.path("warnings")));
        assertEquals(0, sr.writes);
        assertEquals(2, sr.stored.size());

        String planId = preview.path("planId").asText();
        JsonNode operation = sr.apply(planId);
        JsonNode result = operation.path("result");

        assertEquals(operation.toString(), "CREATED", result.path("status").asText());
        assertNoSecrets(operation);
        assertEquals(1, sr.writes);
        assertEquals(0, result.path("version").asInt());
        assertTrue(result.path("enabled").asBoolean());
        String id = result.path("jobId").asText();
        assertEquals(ALICE, stored(id).getUserId());
        assertEquals("New job", stored(id).getNotes());
        assertEquals("0/5 * * * * ?", stored(id).getCronExpression());
        assertEquals("  log.warn(\"x\")\n", stored(id).getScriptConfig().getScript());
        assertFalse(stored(id).getDisabled());

        assertTrue(sr.start(planId).path("alreadyStarted").asBoolean());
        assertEquals(1, sr.writes);
        assertEquals(3, sr.stored.size());
        JsonNode again = assertBlocked(create("name", " new JOB "), "NAME_EXISTS");
        assertEquals(id, again.at("/conflicts/0/jobId").asText());
    }

    @Test
    public void onlyASingleSecondFieldIsQuietAndTheDescriptionHasAFallback() throws Exception {
        assertEquals(List.of("SERVER_CODE"), kinds(sr.preview(create()).path("warnings")));
        for (String cron : new String[]{"* 0 3 * * ?", "0,30 0 3 * * ?", "1-5 0 3 * * ?"}) {
            assertEquals(List.of("SERVER_CODE", "FREQUENT_SCHEDULE"),
                    kinds(sr.preview(create("cronExpression", cron)).path("warnings")));
        }
        sr.failDescription = true;
        String fallback = sr.preview(create()).at("/after/scheduleDescription").asText();
        assertTrue(fallback, fallback.contains("seconds=0, minutes=0, hours=3, day of month=*, month=*, day of week=?"));
    }

    // ---- AC-3 ----

    @Test
    public void refusalsBeforeTheWriteNameTheReason() throws Exception {
        for (String cron : new String[]{"nonsense", "15", "0 0 3"}) {
            assertBlocked(create("cronExpression", cron), "INVALID_CRON");
        }
        assertBlocked(create("username", "nobody"), "UNKNOWN_USER");
        assertBlocked(create("username", "carol", "enabled", false), "INACTIVE_USER");
        JsonNode syntax = assertBlocked(create("script", "def a = 1\ndef x = = broken("), "SYNTAX_ERROR");
        assertEquals(2, syntax.at("/conflicts/0/line").asInt());
        assertTrue(syntax.at("/conflicts/0/column").asInt() > 0);
        assertFalse(syntax.path("conflicts").toString().contains("broken"));
        assertBlocked(create("name", "ESCALATE"), "NAME_EXISTS");
        assertBlocked(update("b", "name", "Other"), "UNSUPPORTED_KIND");
        assertBlocked(update("a", "cronExpression", "nonsense"), "INVALID_CRON");

        JsonNode missing = sr.preview(update("zzz", "enabled", false));
        assertEquals("NOT_FOUND", missing.path("status").asText());
        assertFalse(missing.has("planId"));
        JsonNode unchanged = sr.preview(update("a", "name", " Nightly ", "enabled", true, "username", "alice"));
        assertEquals("UNCHANGED", unchanged.path("status").asText());
        assertFalse(unchanged.has("planId"));
        assertEquals(0, sr.writes);
    }

    @Test
    public void malformedRequestsNeverReachScriptRunner() throws Exception {
        for (String request : new String[]{"{}", "{\"dryRun\":true}", create("name", null), create("name", " "),
                create("name", "n".repeat(256)), create("username", null), create("username", ""),
                create("username", "u".repeat(257)), create("cronExpression", null), create("cronExpression", " "),
                create("cronExpression", "0".repeat(256)), create("script", null), create("script", " \r\n\t"),
                create("script", "x".repeat(50_001)), create("script", 5), create("enabled", "true"),
                create("runOnceDate", 5), update("a"), update(" ", "enabled", false),
                "{\"dryRun\":true,\"id\":null,\"enabled\":false}",
                "{\"dryRun\":false,\"planId\":\"p\",\"enabled\":false}", "{\"dryRun\":false,\"planId\":\" \"}"}) {
            assertToolError("configure_scheduled_job", request);
        }
        verifyNoInteractions(sr.plugin);
    }

    @Test
    public void anotherVersionWarnsAndWritesButAMissingWriteComponentRefuses() throws Exception {
        sr.missingWriteComponent = true;
        assertToolError("configure_scheduled_job", create());
        assertEquals(2, sr.jobs("{}").path("total").asInt());
        sr.missingWriteComponent = false;

        sr.version = "10.1.0";
        JsonNode preview = sr.preview(create("enabled", false));
        assertFalse(preview.path("verifiedFormat").asBoolean());
        assertEquals(List.of("UNVERIFIED_SR_VERSION", "SERVER_CODE"), kinds(preview.path("warnings")));
        assertEquals("CREATED", sr.apply(preview.path("planId").asText()).at("/result/status").asText());
    }

    // ---- AC-4 ----

    @Test
    public void everyFieldCanChangeAloneAndTogetherKeepingTheRest() throws Exception {
        stored("a").setOwnedBy("owner-key");
        stored("a").getScriptConfig().setParameters(new LinkedHashMap<>(Map.of("canned", "value")));
        Object[][] changes = {{"name", "Renamed"}, {"username", "bob"}, {"cronExpression", "0 0 4 * * ?"},
                {"script", "log.warn(2)"}, {"enabled", false}};
        int version = 0;
        for (Object[] change : changes) {
            JsonNode preview = sr.preview(update("a", change));
            assertEquals("[\"" + change[0] + "\"]", preview.path("changes").toString());
            JsonNode result = sr.apply(preview.path("planId").asText()).path("result");
            assertEquals("UPDATED", result.path("status").asText());
            assertEquals("a", result.path("jobId").asText());
            assertEquals(++version, result.path("version").asInt());
        }
        JsonNode all = applyPreview(update("a", "name", "Back", "username", "alice", "cronExpression", DAILY,
                "script", CODE.replace("s3cr3t-value", "other"), "enabled", true));
        assertEquals("UPDATED", all.path("status").asText());

        assertEquals("Back", stored("a").getNotes());
        assertEquals(ALICE, stored("a").getUserId());
        assertEquals("owner-key", stored("a").getOwnedBy());
        assertEquals(Map.of("canned", "value"), stored("a").getScriptConfig().getParameters());
        assertEquals(3, sr.stored.get("b").getVersion().intValue());
        assertEquals("Escalate", sr.stored.get("b").getNotes());
    }

    @Test
    public void disablingWorksWithoutTheUserOrAValidCronAndEnablingDoesNot() throws Exception {
        stored("a").setUserId("JIRAUSER_GONE");
        stored("a").setCronExpression("broken");

        assertEquals("UPDATED", applyPreview(update("a", "enabled", false)).path("status").asText());
        assertBlocked(update("a", "enabled", true), "UNKNOWN_USER", "INVALID_CRON");
        stored("a").setUserId("JIRAUSER10300");
        assertBlocked(update("a", "enabled", true, "cronExpression", DAILY), "INACTIVE_USER");
        assertEquals("UPDATED", applyPreview(update("a", "enabled", true, "username", "bob", "cronExpression", DAILY))
                .path("status").asText());
    }

    @Test
    public void aNumericIntervalSurvivesEditsAndCanBecomeCron() throws Exception {
        stored("a").setCronExpression("5");
        JsonNode preview = sr.preview(update("a", "enabled", false));
        assertEquals("every 5 minutes", preview.at("/after/scheduleDescription").asText());
        applyPreview(update("a", "enabled", false));
        applyPreview(update("a", "enabled", true));
        assertEquals("5", stored("a").getCronExpression());

        applyPreview(update("a", "cronExpression", DAILY));
        assertEquals(DAILY, stored("a").getCronExpression());
    }

    @Test
    public void aOneTimeJobKeepsItsDateAndIsNeverConvertedOrRevived() throws Exception {
        sr.add(once("e", FUTURE)).add(once("o", 1_000L));
        stored("o").setDisabled(true);

        assertBlocked(update("e", "cronExpression", DAILY), "UNSUPPORTED_SCHEDULE");
        assertBlocked(update("o", "enabled", true), "UNSUPPORTED_SCHEDULE");
        applyPreview(update("e", "enabled", false, "name", "Later"));
        applyPreview(update("e", "enabled", true));
        applyPreview(update("o", "name", "Past"));

        assertEquals(ScheduleType.INTERVAL, stored("e").getScheduleType());
        assertEquals(FUTURE, stored("e").getRunOnceDate().getTime());
        assertEquals(null, stored("e").getCronExpression());
        assertEquals(1_000L, stored("o").getRunOnceDate().getTime());
        assertTrue(stored("o").getDisabled());
    }

    @Test
    public void anUnreadableScheduleBlocksEveryWrite() throws Exception {
        stored("a").setRunOnceDate(new Date(FUTURE));
        assertBlocked(update("a", "enabled", false), "UNSUPPORTED_SCHEDULE");
        stored("a").setRunOnceDate(null);
        stored("a").setScheduleType(ScheduleType.INTERVAL);
        assertBlocked(update("a", "name", "x"), "UNSUPPORTED_SCHEDULE");
        stored("a").setScheduleType(ScheduleType.CRON_EXPRESSION);
        stored("a").setCronExpression(null);
        assertBlocked(update("a", "enabled", false), "UNSUPPORTED_SCHEDULE");
    }

    // ---- review round 1 ----

    @Test
    public void hiddenAndFileCodeIsAnnouncedAsUninspectedWithTheFullServerWarning() throws Exception {
        JiraCustomScheduledJobCommand file = ScheduledJobFixture.custom("f", "File", ALICE, DAILY, null);
        file.getScriptConfig().setScriptPath("com/acme/J.groovy");
        JiraCustomScheduledJobCommand secure = ScheduledJobFixture.custom("s", "Secure", ALICE, DAILY, "x()");
        secure.getScriptConfig().setSecure(true);
        sr.add(file).add(secure);

        for (String id : new String[]{"f", "s"}) {
            stored(id).setDisabled(true);
            JsonNode preview = sr.preview(update(id, "enabled", true));
            assertEquals(List.of("SERVER_CODE", "UNINSPECTED_CODE"), kinds(preview.path("warnings")));
            String server = preview.at("/warnings/0/message").asText();
            for (String part : new String[]{"sandbox", "permissions", "repeat", "Disabling", "undo"}) {
                assertTrue(server, server.contains(part));
            }
        }
        assertFalse("inline code was inspected",
                kinds(sr.preview(update("a", "enabled", false)).path("warnings")).contains("UNINSPECTED_CODE"));
    }

    @Test
    public void anUnknownScheduleTypeIsShownAsUnknownAndNeverWritten() throws Exception {
        for (ScheduleType type : new ScheduleType[]{null, ScheduleType.DAILY_WINDOW}) {
            stored("a").setScheduleType(type);
            assertEquals("UNKNOWN", sr.jobs("{\"id\":\"a\"}").at("/jobs/0/scheduleType").asText());
            assertBlocked(update("a", "name", "Renamed"), "UNSUPPORTED_SCHEDULE");
            assertBlocked(update("a", "enabled", false), "UNSUPPORTED_SCHEDULE");
        }
    }

    @Test
    public void aCommandThatDiffersFromTheConfirmedStateIsNeverSaved() throws Exception {
        String[] requests = {update("a", "name", "Renamed"), update("a", "name", "Renamed"),
                update("a", "script", "  log.warn(3)\n")};
        ScheduledJobFixture.SetterFault[] faults = {ScheduledJobFixture.SetterFault.IGNORES_NAME,
                ScheduledJobFixture.SetterFault.TOUCHES_NEIGHBOUR, ScheduledJobFixture.SetterFault.NORMALIZES_SCRIPT};
        for (int i = 0; i < faults.length; i++) {
            assertNotSaved(requests[i], faults[i]);
        }
        assertNotSaved(create(), ScheduledJobFixture.SetterFault.IGNORES_NAME);
        assertNotSaved(create("script", "  log.warn(3)\n"), ScheduledJobFixture.SetterFault.NORMALIZES_SCRIPT);
    }

    private void assertNotSaved(String request, ScheduledJobFixture.SetterFault fault) throws Exception {
        ScheduledJobFixture.setterFault = ScheduledJobFixture.SetterFault.NONE;
        String planId = planOf(request);
        ScheduledJobFixture.setterFault = fault;

        JsonNode operation = sr.apply(planId);

        assertEquals(fault + " " + operation, "FAILED", operation.at("/result/status").asText());
        assertEquals("WRITE_REJECTED", operation.at("/result/errorCode").asText());
        assertEquals(0, sr.writes);
        assertNoSecrets(operation);
    }

    @Test
    public void theBoundUserIsPartOfThePreviewEvenWhenTheRequestDoesNotNameOne() throws Exception {
        Runnable[] changes = {
                () -> sr.users.remove("alice"),
                () -> when(sr.users.get("alice").isActive()).thenReturn(false),
        };
        for (Runnable change : changes) {
            sr.user("alice", ALICE, true);
            String planId = planOf(update("a", "enabled", false));
            change.run();

            assertStale(sr.apply(planId));
            assertEquals(0, sr.writes);
        }
        sr.users.remove("alice");
        assertEquals("UPDATED", applyPreview(update("a", "enabled", false)).path("status").asText());
    }

    @Test
    public void bothSidesCarryTheStoredAndTheExpectedVersion() throws Exception {
        stored("a").setVersion(4);
        JsonNode update = sr.preview(update("a", "enabled", false));
        assertEquals(4, update.at("/before/version").asInt());
        assertEquals(5, update.at("/after/version").asInt(-1));
        JsonNode create = sr.preview(create());
        assertEquals(0, create.at("/after/version").asInt(-1));
        assertFalse(create.path("after").has("id"));
        JsonNode unchanged = sr.preview(update("a", "enabled", true));
        assertEquals("UNCHANGED", unchanged.path("status").asText());
        assertEquals(4, unchanged.at("/after/version").asInt(-1));
    }

    @Test
    public void storedTextThatDiffersOnlyByOuterSpacesIsNotAChange() throws Exception {
        stored("a").setNotes(" Nightly ");
        stored("a").setCronExpression(" " + DAILY + " ");
        ObjectNode request = (ObjectNode) new ObjectMapper().readTree(update("a", "enabled", false));
        request.put("name", "Nightly").put("cronExpression", DAILY).put("username", " alice ");

        JsonNode preview = sr.preview(request.toString());
        assertEquals("[\"enabled\"]", preview.path("changes").toString());
        assertEquals("UPDATED", sr.apply(preview.path("planId").asText()).at("/result/status").asText());
        assertEquals(" Nightly ", stored("a").getNotes());
        assertEquals(" " + DAILY + " ", stored("a").getCronExpression());
        assertTrue(stored("a").getDisabled());
    }

    @Test
    public void aRunOnceDateIsShownAsOnceEvenWithAnUnknownScheduleTypeButNeverWritten() throws Exception {
        stored("a").setRunOnceDate(new Date(System.currentTimeMillis() + 3_600_000));
        for (ScheduleType type : new ScheduleType[]{null, ScheduleType.DAILY_WINDOW}) {
            stored("a").setScheduleType(type);
            assertEquals("ONCE", sr.jobs("{\"id\":\"a\"}").at("/jobs/0/scheduleType").asText());
            assertBlocked(update("a", "name", "Renamed"), "UNSUPPORTED_SCHEDULE");
            assertBlocked(update("a", "enabled", false), "UNSUPPORTED_SCHEDULE");
        }
    }

    // ---- AC-5 ----

    @Test
    public void bothSidesCarryTheWholeMaskedCodeAndTheSecretIsRestored() throws Exception {
        String head = "def password = \"s3cr3t-value\"\n";
        String stored = head + "// " + "a".repeat(50_000 - head.length() - 3);
        stored("a").getScriptConfig().setScript(stored);
        String shown = sr.jobs("{\"id\":\"a\"}").at("/jobs/0/script/text").asText();
        String edited = shown.substring(0, 40_000) + "b".repeat(9_000);

        JsonNode disable = sr.preview(update("a", "enabled", false));
        assertEquals(shown, disable.at("/before/script/text").asText());
        assertEquals(shown, disable.at("/after/script/text").asText());

        JsonNode preview = sr.preview(update("a", "script", edited));
        assertEquals("WOULD_UPDATE", preview.path("status").asText());
        assertEquals(shown, preview.at("/before/script/text").asText());
        assertEquals(edited, preview.at("/after/script/text").asText());
        assertEquals(List.of("SERVER_CODE", "MASKED_CODE"), kinds(preview.path("warnings")));
        assertEquals("[1]", preview.at("/warnings/1/lines").toString());
        String planId = preview.path("planId").asText();
        String saved = sr.undo.plans.peekRequest("configure_scheduled_job", "admin", planId);
        assertFalse(saved.contains("s3cr3t-value"));

        JsonNode operation = sr.apply(planId);
        assertEquals("UPDATED", operation.at("/result/status").asText());
        assertFalse(operation.toString().contains("s3cr3t-value"));
        assertFalse(operation.toString().contains("aaaa"));
        assertEquals(edited.replace("[REDACTED]", "s3cr3t-value"), stored("a").getScriptConfig().getScript());
    }

    @Test
    public void anAmbiguousOrMultilineMaskIsRefused() throws Exception {
        String two = "def password = \"one-secret\"\ndef password = \"two-secret\"\n";
        String pem = "def key = '''-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----'''\n";
        sr.add(ScheduledJobFixture.custom("two", "Two", ALICE, DAILY, two))
                .add(ScheduledJobFixture.custom("pem", "Pem", ALICE, DAILY, pem));

        for (String request : new String[]{
                update("two", "script", "log.warn(1)\ndef password = \"[REDACTED]\"\n"),
                update("a", "script", "log.warn(1)\ndef token = \"[REDACTED]\"\n"),
                update("pem", "script", "log.warn(1)\ndef key = '''[REDACTED]'''\n"),
                create("script", "log.warn(1)\ndef password = \"[REDACTED]\"\n")}) {
            JsonNode preview = assertBlocked(request, "REDACTED_NOT_RESTORABLE");
            assertEquals(2, preview.at("/conflicts/0/line").asInt());
            assertFalse(preview.toString().contains("-secret"));
        }
    }

    @Test
    public void anyChangeOfTheJobOrItsUserMakesThePreviewStale() throws Exception {
        Runnable[] changes = {
                () -> stored("a").setVersion(1),
                () -> stored("a").getScriptConfig().setScript(CODE.replace("s3cr3t-value", "rotated")),
                () -> stored("a").setOwnedBy("someone"),
                () -> when(sr.users.get("alice").isActive()).thenReturn(false),
                () -> sr.user("alice", "JIRAUSER_OTHER", true),
                () -> sr.stored.remove("a"),
                () -> sr.undo.plans.remove(lastPlan),
        };
        for (Runnable change : changes) {
            sr.add(ScheduledJobFixture.custom("a", "Nightly", ALICE, DAILY, CODE));
            sr.user("alice", ALICE, true);
            String planId = planOf(update("a", "name", "Renamed", "username", "alice"));
            lastPlan = planId;
            change.run();

            JsonNode operation = sr.apply(planId);

            assertStale(operation);
            assertEquals(0, sr.writes);
        }
    }

    @Test
    public void aForeignActorCannotUseThePlanAndAMovingNextRunTimeDoesNotExpireIt() throws Exception {
        String foreign = planOf(update("a", "enabled", false));
        sr.undo.currentActor.set(UndoTestFixture.user("other"));
        assertStale(sr.apply(foreign));
        assertEquals(0, sr.writes);
        sr.undo.currentActor.set(UndoTestFixture.user("admin"));

        stored("a").setNextRunTime(1_000L);
        String planId = planOf(update("a", "enabled", false));
        stored("a").setNextRunTime(2_000L);
        assertEquals("UPDATED", sr.apply(planId).at("/result/status").asText());
    }

    // ---- AC-6 ----

    @Test
    public void aRejectionBeforeStoringIsFailed() throws Exception {
        sr.failBeforeWrite = true;

        JsonNode created = applyPreview(create());
        assertEquals("FAILED", created.path("status").asText());
        assertEquals("WRITE_REJECTED", created.path("errorCode").asText());
        assertFalse(created.path("jobId").asText().isEmpty());
        assertEquals(1, sr.writes);

        JsonNode updated = applyPreview(update("a", "enabled", false));
        assertEquals("FAILED", updated.path("status").asText());
        assertEquals("a", updated.path("jobId").asText());
        assertEquals(2, sr.writes);
        assertEquals(2, sr.stored.size());
    }

    @Test
    public void aFailedRefreshAfterStoringIsPartialAndCannotBeUndone() throws Exception {
        sr.failAfterWrite = true;
        String planId = planOf(create());

        JsonNode operation = sr.apply(planId);
        JsonNode result = operation.path("result");

        assertNoSecrets(operation);
        assertEquals("PARTIAL", result.path("status").asText());
        assertEquals("ACTIVATION_UNCONFIRMED", result.path("errorCode").asText());
        assertTrue(sr.stored.containsKey(result.path("jobId").asText()));
        assertEquals(1, sr.writes);
        assertTrue(sr.start(planId).path("alreadyStarted").asBoolean());
        assertEquals(1, sr.writes);
        Map<String, Object> undo = sr.undo.journal.rollback(
                "admin", operation.path("operationId").asText(), null, null, true, null);
        List<?> forwardOnly = (List<?>) undo.get("nonUndoableOperations");
        assertNotNull(undo.toString(), forwardOnly);
        assertEquals(1, forwardOnly.size());
    }

    @Test
    public void anUnreadableOrForeignResultIsUnknown() throws Exception {
        sr.beforeWrite = () -> {
            stored("a").setNotes("Renamed in SR");
            stored("a").setVersion(1);
        };
        JsonNode raced = applyPreview(update("a", "enabled", false));
        assertEquals("UNKNOWN", raced.path("status").asText());
        assertEquals("WRITE_UNKNOWN", raced.path("errorCode").asText());
        assertEquals("a", raced.path("jobId").asText());
        assertEquals("Renamed in SR", stored("a").getNotes());
        assertEquals(1, sr.writes);

        sr.beforeWrite = null;
        sr.failAfterWrite = true;
        sr.afterWrite = () -> stored("a").setNotes("Fixed by another admin");
        JsonNode refreshed = applyPreview(update("a", "enabled", false));
        assertEquals("UNKNOWN", refreshed.path("status").asText());

        sr.failAfterWrite = false;
        sr.afterWrite = null;
        sr.writes = 0;
        sr.failReadAfterWrite = true;
        JsonNode unread = applyPreview(create("name", "Lost"));
        assertEquals("UNKNOWN", unread.path("status").asText());
        assertEquals("WRITE_UNKNOWN", unread.path("errorCode").asText());
        assertTrue(sr.stored.containsKey(unread.path("jobId").asText()));
        assertEquals(1, sr.writes);
    }
}
