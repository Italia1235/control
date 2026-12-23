package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static ru.rasulov.scriptrunner.impl.BehaviourFixture.*;
import static ru.rasulov.scriptrunner.impl.BehaviourSnapshotTest.scopes;

/** The actual MCP surface, backed by SR's object/component shape rather than prepared tool results. */
public class BehaviourToolsTest {
    private static final String KNOWLEDGE = "search_scriptrunner_knowledge";
    private static final String KNOWLEDGE_QUERY = "{\"kind\":\"listener\",\"target\":{\"jira\":\"10.3.24\",\"scriptRunner\":\"9.47.0\"}}";

    @Test
    public void ac1_administratorSeesAStrictReadOnlySchema() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        JsonNode tools = f.rpc("tools/list", "{}").at("/result/tools");
        List<JsonNode> published = tools.valueStream().filter(t -> TOOL.equals(t.path("name").textValue())).toList();
        assertEquals("Expected exactly one advertised " + TOOL, 1, published.size());
        JsonNode tool = published.get(0);
        assertEquals(JSON.getNodeFactory().booleanNode(true), tool.at("/annotations/readOnlyHint"));
        JsonNode schema = tool.path("inputSchema");
        assertEquals("object", schema.path("type").textValue());
        assertEquals(JSON.getNodeFactory().booleanNode(false), schema.path("additionalProperties"));
        assertTrue("{} must be valid", schema.path("required").isMissingNode() || schema.path("required").isEmpty());
        Map<String, String> types = Map.of("id", "string", "project", "string", "issueType", "string", "field", "string",
                "offset", "integer", "limit", "integer", "includeDetails", "boolean");
        JsonNode properties = schema.path("properties");
        assertEquals(types.size(), properties.size());
        types.forEach((key, type) -> assertEquals(key, type, properties.path(key).path("type").textValue()));
        assertEquals(0, properties.at("/offset/minimum").intValue());
        assertEquals(Integer.MAX_VALUE, properties.at("/offset/maximum").intValue());
        assertEquals(1, properties.at("/limit/minimum").intValue());
        assertEquals(50, properties.at("/limit/maximum").intValue());
    }

    @Test
    public void exactIssueTypeNamePreservesTheIdFilterAndProjectScope() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        f.add(behaviour("match", field("summary")))
                .add(behaviour("cross", field("summary")))
                .project(10, null, new IssueType(2L, "match"), new IssueType(1L, "cross"))
                .project(20, null, new IssueType(2L, "cross"));
        JsonNode byId = f.page("{\"project\":\"NDA\",\"issueType\":\"002\"}");
        assertEquals(List.of("match"), ids(byId));
        verifyNoInteractions(f.issueTypes);

        var feature = jiraType("2", "Feature Request");
        var other = jiraType("1", "Feature Request Review");
        when(f.issueTypes.getIssueTypes()).thenReturn(List.of(feature, other));
        assertEquals(byId, f.page("{\"project\":\"NDA\",\"issueType\":\" Feature Request \"}"));
    }

    @Test
    public void missingAndAmbiguousNamesNeverReadAnUnfilteredInventory() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        var first = jiraType("1", "Feature Request");
        var second = jiraType("2", "Feature Request");
        when(f.issueTypes.getIssueTypes()).thenReturn(List.of(first, second));
        for (String name : List.of("Feature", "feature request", "Unknown", "Feature Request")) {
            String error = errorText(f.call("{\"issueType\":\"" + name + "\"}"));
            assertTrue(error, error.contains("issueType"));
            assertEquals(error, name.equals("Feature Request"), error.contains("ambiguous"));
        }
        verifyNoInteractions(f.plugins, f.plugin);
    }

    private static com.atlassian.jira.issue.issuetype.IssueType jiraType(String id, String name) {
        var type = mock(com.atlassian.jira.issue.issuetype.IssueType.class);
        when(type.getId()).thenReturn(id);
        when(type.getName()).thenReturn(name);
        return type;
    }

    @Test
    public void ac1_readsEmptyAndMixedCatalogsThroughJsonRpc() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        JsonNode empty = f.page("{}");
        assertEquals(JSON.getNodeFactory().numberNode(0), empty.path("total"));
        assertEquals(JSON.getNodeFactory().numberNode(0), empty.path("offset"));
        assertEquals(JSON.getNodeFactory().numberNode(20), empty.path("limit"));
        assertTrue(empty.path("nextOffset").isNull());
        assertEquals(List.of(), ids(empty));

        FieldState first = new FieldState("summary", true, false, true, List.of(new RoleCondition(12345L)),
                List.of(), null, null, null);
        f.add(behaviour("z", field("summary")))
                .add(new BehaviourEditState("a", "Contract rules", true, null, List.of(first, field("description"))))
                .add(behaviour("B", field("environment")))
                .project(10, "a", new IssueType(2L, "B"))
                .portal(20, "B", new RequestType(3L, "a"));
        JsonNode page = f.page("{}");
        assertEquals(List.of("B", "a", "z"), ids(page));
        assertEquals(3, page.path("total").intValue());
        JsonNode portal = page.at("/behaviours/0");
        assertEquals(Set.of("PROJECT:10:2", "SERVICE_DESK:20:*"), scopes(portal));
        JsonNode contract = page.at("/behaviours/1");
        assertEquals("Contract rules", contract.path("name").textValue());
        assertTrue(contract.path("disabled").booleanValue());
        assertTrue(contract.path("shared").booleanValue());
        assertEquals(Set.of("PROJECT:10:*", "SERVICE_DESK:20:3"), scopes(contract));
        assertEquals(List.of("summary", "description"), orderedIds(contract.path("fields")));
        JsonNode summary = contract.at("/fields/0");
        assertEquals(JSON.getNodeFactory().booleanNode(true), summary.path("required"));
        assertEquals(JSON.getNodeFactory().booleanNode(true), summary.path("readOnly"));
        assertEquals(JSON.getNodeFactory().booleanNode(false), summary.path("hidden"));
        assertEquals(1, summary.path("whenCount").intValue());
        assertEquals("NONE", contract.at("/initialiser/kind").textValue());
        JsonNode unbound = page.at("/behaviours/2");
        assertEquals(Set.of(), scopes(unbound));
        assertEquals(JSON.getNodeFactory().booleanNode(false), unbound.path("shared"));
        assertEquals(JSON.getNodeFactory().booleanNode(false), unbound.path("disabled"));
    }

    @Test
    public void ac4_onlyDetailsExposeSafeScriptsAndConditionValues() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        String token = "SECRETtoken9876543210";
        String inline = "X".repeat(1988) + " Bearer " + token + "\n" + "Z".repeat(50);
        String file = "groovy/contracts/NeverReadThisFile.groovy";
        FieldState amount = new FieldState("customfield_42", false, true, false,
                List.of(new RoleCondition(23456L), new OtherCondition("issueStatus", Map.of("raw", PRIVATE_MARKER))),
                List.of(new RoleCondition(67890L)), new ScriptConfiguration(null, file, false), null, null);
        f.add(new BehaviourEditState("safe", "Details", false,
                new ServerValidationField(new ScriptConfiguration(inline, null, false), null, null), List.of(amount,
                scripted("secure", new ScriptConfiguration(PRIVATE_MARKER + "_SECURE", null, true), null, null),
                scripted("legacy", null, PRIVATE_MARKER + "_VALIDATOR", PRIVATE_MARKER + "_METHOD"),
                scripted("mixed", new ScriptConfiguration(PRIVATE_MARKER + "_INLINE", PRIVATE_MARKER + ".groovy", false), null, null),
                scripted("emoji", new ScriptConfiguration("X".repeat(1999) + "😀 tail", null, false), null, null),
                field("none"))));

        JsonNode brief = f.page("{}").at("/behaviours/0");
        assertEquals("INLINE", brief.at("/initialiser/kind").textValue());
        assertEquals("FILE", brief.at("/fields/0/script/kind").textValue());
        assertFalse(brief.toString(), brief.toString().contains(file));
        assertFalse(brief.toString(), brief.toString().contains("Bearer"));
        assertFalse(brief.toString(), brief.toString().contains(PRIVATE_MARKER));
        assertTrue(brief.findValues("text").isEmpty());
        assertTrue(brief.findValues("scriptPath").isEmpty());
        assertTrue(brief.at("/fields/0/when").isMissingNode());
        assertTrue(brief.at("/fields/0/except").isMissingNode());
        assertEquals(2, brief.at("/fields/0/whenCount").intValue());
        assertEquals(1, brief.at("/fields/0/exceptCount").intValue());

        JsonNode details = f.page("{\"includeDetails\":true}").at("/behaviours/0");
        JsonNode init = details.path("initialiser");
        assertScript(init, "INLINE", true);
        assertTrue(init.path("redacted").booleanValue());
        assertTrue(init.path("truncated").booleanValue());
        String text = init.path("text").textValue();
        assertTrue(text.length() <= 2000);
        assertTrue(text.startsWith("X".repeat(1988) + " Bearer "));
        assertFalse("Even a partial secret must be absent", text.contains("SECR"));
        assertTrue(details.path("hasUnsupportedScripts").booleanValue());
        JsonNode rules = details.at("/fields/0");
        assertEquals("role", rules.at("/when/0/kind").textValue());
        assertEquals(JSON.getNodeFactory().numberNode(23456), rules.at("/when/0/value"));
        assertEquals("issueStatus", rules.at("/when/1/kind").textValue());
        assertTrue(rules.at("/when/1/unsupported").booleanValue());
        assertTrue(rules.at("/when/1/value").isMissingNode());
        assertEquals("role", rules.at("/except/0/kind").textValue());
        assertEquals(JSON.getNodeFactory().numberNode(67890), rules.at("/except/0/value"));
        JsonNode fileScript = rules.path("script");
        assertScript(fileScript, "FILE", true);
        assertEquals(file, fileScript.path("scriptPath").textValue());
        assertEquals(JSON.getNodeFactory().booleanNode(false), fileScript.path("redacted"));
        assertEquals(JSON.getNodeFactory().booleanNode(false), fileScript.path("truncated"));
        assertTrue(fileScript.path("text").isMissingNode());
        for (int i = 1; i <= 3; i++) {
            JsonNode unknown = details.at("/fields/" + i + "/script");
            assertScript(unknown, "UNKNOWN", true);
            assertTrue(unknown.path("text").isMissingNode());
            assertTrue(unknown.path("scriptPath").isMissingNode());
        }
        JsonNode emoji = details.at("/fields/4/script");
        assertTrue(emoji.path("truncated").booleanValue());
        assertEquals("X".repeat(1999), emoji.path("text").textValue());
        assertScript(details.at("/fields/5/script"), "NONE", false);
        assertFalse(details.toString(), details.toString().contains(PRIVATE_MARKER));
        assertEquals("Inspection must not call SR execution methods", 0, f.executions);
    }

    @Test
    public void ac5_escapedPayloadsAndOneOversizeEntryStillAdvanceThePage() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        String text = "Ж😀\"\\\n".repeat(205);
        for (int i = 104; i > 0; i--) {
            String id = String.format(Locale.ROOT, "b%03d", i);
            f.add(behaviour(id, scripted("summary", new ScriptConfiguration(text, null, false), null, null)));
        }
        List<FieldState> fields = new ArrayList<>();
        for (int i = 0; i < 120; i++) fields.add(field("extra-" + i + "-" + "\"\\".repeat(99)));
        fields.add(field("summary"));
        f.add(new BehaviourEditState("b000", "Большое правило 😀", false, null, fields));
        for (int i = 1000; i < 1950; i++) f.project(i, "b000");
        f.project(20, null, new IssueType(2L, "b000"));

        List<String> seen = new ArrayList<>();
        boolean budgetCutPage = false;
        for (int requests = 0, offset = 0; requests < 105; requests++) {
            String raw = successText(f.call("{\"includeDetails\":true,\"limit\":50,\"offset\":" + offset + "}"));
            assertTrue("Escaped content[0].text has " + raw.length() + " characters", raw.length() <= 48_000);
            JsonNode page = JSON.readTree(raw);
            assertEquals(105, page.path("total").intValue());
            assertEquals(JSON.getNodeFactory().numberNode(offset), page.path("offset"));
            List<String> batch = ids(page);
            assertTrue("Nonempty page needed at offset " + offset, !batch.isEmpty() && batch.size() <= 50);
            if (offset == 0) {
                JsonNode large = page.at("/behaviours/0");
                assertTruncated(large);
                assertEquals("b000", large.path("id").textValue());
                assertFalse(large.path("disabled").booleanValue());
                assertTrue(large.path("shared").booleanValue());
            } else {
                assertEquals(JSON.getNodeFactory().booleanNode(false), page.at("/behaviours/0/truncated"));
                assertEquals(text, page.at("/behaviours/0/fields/0/script/text").textValue());
            }
            seen.addAll(batch);
            offset += batch.size();
            assertEquals(requests + 1, f.configReads);
            assertEquals(requests + 1, f.mappingReads);
            assertEquals(0, f.pointReads);
            if (offset == 105) {
                assertTrue(page.path("nextOffset").isNull());
                break;
            }
            budgetCutPage |= requests > 0 && batch.size() < 50;
            assertEquals(JSON.getNodeFactory().numberNode(offset), page.path("nextOffset"));
        }
        assertTrue("At least one ordinary page should be limited by its serialized size, not count", budgetCutPage);
        assertEquals(f.configurations.keySet().stream().sorted().toList(), seen);

        JsonNode matched = f.page("{\"project\":\"OPS\",\"issueType\":\"2\",\"field\":\"summary\",\"limit\":1}");
        assertEquals(1, matched.path("total").intValue());
        JsonNode entry = matched.at("/behaviours/0");
        assertTruncated(entry);
        assertEquals("20", entry.at("/mappings/0/projectId").textValue());
        assertEquals("2", entry.at("/mappings/0/issueTypeId").textValue());
        assertEquals("summary", entry.at("/fields/0/id").textValue());
        assertTrue(matched.path("nextOffset").isNull());
    }

    @Test
    public void ac3_readsCrossAxisWildcardOverlapsFromBeyondTheFirstPage() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        List<FieldState> heavyFields = new ArrayList<>();
        heavyFields.add(field("summary"));
        for (int i = 1; i < 96; i++) heavyFields.add(field("customfield_" + i));
        IssueType[] globalTypes = new IssueType[192 + 103];
        for (int i = 0; i < 192; i++) globalTypes[i] = new IssueType(1000L + i, "b000");
        for (int i = 103; i >= 1; i--) {
            String id = String.format(Locale.ROOT, "b%03d", i);
            f.add(behaviour(id, field("summary")));
            globalTypes[191 + i] = new IssueType((long) i, id);
        }
        f.add(new BehaviourEditState("b000", "Large off-page rule", false, null, heavyFields))
                .add(behaviour("a-target", field("summary")))
                .project(-1, null, globalTypes);
        for (int i = 1; i <= 104; i++) f.project(i, "a-target");

        JsonNode page = f.page("{\"limit\":1}");
        assertEquals(List.of("a-target"), ids(page));
        assertEquals(JSON.getNodeFactory().numberNode(105), page.path("total"));
        assertEquals(JSON.getNodeFactory().numberNode(1), page.path("nextOffset"));
        JsonNode row = page.at("/behaviours/0");
        assertEquals(JSON.getNodeFactory().numberNode(104), row.path("overlapCount"));
        assertEquals(JSON.valueToTree(List.of("b000", "b001", "b002", "b003", "b004", "b005", "b006", "b007",
                "b008", "b009")), row.path("overlapIds"));
        assertEquals(1, f.configReads);
        assertEquals(1, f.mappingReads);
        assertEquals(0, f.pointReads);
    }

    @Test
    public void ac6_versionsDescribeTheCompatibleFormatEvenOnAnEmptyPage() throws Exception {
        BehaviourFixture f = new BehaviourFixture().add(behaviour("rule", field("summary")));
        for (String version : new String[]{"9.46.0", "9.46.7", "9.47.0", null}) {
            f.version = version;
            for (int offset : List.of(0, 1)) {
                JsonNode page = f.page("{\"offset\":" + offset + "}");
                assertEquals(version == null ? JSON.getNodeFactory().nullNode() : JSON.getNodeFactory().textNode(version),
                        page.path("scriptRunnerVersion"));
                assertEquals(JSON.getNodeFactory().booleanNode(version != null && version.startsWith("9.46.")),
                        page.path("verifiedFormat"));
                assertEquals(1, page.path("total").intValue());
                assertEquals(offset == 0 ? List.of("rule") : List.of(), ids(page));
            }
        }
    }

    @Test
    public void ac6_deniesAccessAndRejectsBadArgumentsBeforeReadingSr() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        for (boolean anonymous : List.of(true, false)) {
            String reason = anonymous ? "Authentication is required." : "Jira administrator permission is required.";
            when(f.guard.requireAdministrator()).thenThrow(new AccessException(reason, anonymous));
            try {
                f.call("{}");
                fail("Expected the MCP administrator guard to reject the call");
            } catch (AccessException denied) {
                assertEquals(reason, denied.getMessage());
                assertEquals(anonymous, denied.isAnonymous());
            }
            verifyNoInteractions(f.plugins, f.plugin, f.projects);
            reset(f.guard);
        }
        List<String> malformed = List.of("{\"groovy\":\"return 1\"}", "{\"dryRun\":true}", "{\"project\":null}",
                "{\"includeDetails\":null}", "{\"issueType\":null}", "{\"field\":null}", "{\"limit\":null}", "{\"offset\":null}",
                "{\"field\":\"   \"}", "{\"project\":\"   \"}", "{\"issueType\":\"   \"}", "{\"field\":\"" + "x".repeat(256) + "\"}",
                "{\"field\":false}", "{\"project\":{}}", "{\"issueType\":1}", "{\"issueType\":\"0\"}", "{\"issueType\":\"1.5\"}",
                "{\"issueType\":\"-1\"}", "{\"includeDetails\":\"true\"}", "{\"offset\":-1}", "{\"offset\":2147483648}",
                "{\"limit\":0}", "{\"limit\":51}", "{\"limit\":2.5}", "{\"limit\":\"2\"}");
        for (String query : malformed) {
            errorText(f.call(query));
            verifyNoInteractions(f.plugins, f.plugin, f.projects);
        }
        String unknownProject = errorText(f.call("{\"project\":\"MISSING\"}"));
        assertTrue(unknownProject, unknownProject.toLowerCase(Locale.ROOT).contains("project"));
        verify(f.projects).getProjectObjByKeyIgnoreCase("MISSING");
        assertEquals(0, f.configReads);
        assertEquals(0, f.mappingReads);
    }

    @Test
    public void ac6_failsSafelyOnIncompatibleOrUnavailableSourcesAndKeepsOtherReads() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        Set<String> causes = new HashSet<>();
        f.installed = false;
        assertTrue(causes.add(errorText(f.call("{}"))));
        f.installed = true;
        f.enabled = false;
        assertTrue(causes.add(errorText(f.call("{}"))));
        f.enabled = true;
        f.missingComponent = true;
        assertTrue(causes.add(errorText(f.call("{}"))));
        f.missingComponent = false;
        f.missingMethod = true;
        String incompatible = errorText(f.call("{}"));
        assertTrue(causes.add(incompatible));
        f.missingMethod = false;
        assertEquals(List.of(), ids(f.page("{}")));

        f.add(behaviour("valid", field("summary")));
        putMalformedSecondRecord(f.configurations);
        errorText(f.call("{\"limit\":1}"));
        f.configurations.remove("z-invalid");
        f.project(10, "missing-config");
        assertTrue(causes.add(errorText(f.call("{}"))));
        f.mappings.getProjects().clear();

        f.failMappings = true;
        int configs = f.configReads;
        int mappings = f.mappingReads;
        assertTrue(causes.add(failedReadWithoutLoggingMarker(f)));
        assertEquals(configs + 1, f.configReads);
        assertEquals(mappings + 1, f.mappingReads);
        JsonNode independent = JSON.readTree(successText(f.call(KNOWLEDGE, KNOWLEDGE_QUERY)));
        assertEquals("listener", independent.at("/context/kind").textValue());
        f.failMappings = false;
        assertEquals(List.of("valid"), ids(f.page("{}")));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void putMalformedSecondRecord(Map<String, BehaviourEditState> configurations) {
        ((Map) configurations).put("z-invalid", PRIVATE_MARKER);
    }

    private static String failedReadWithoutLoggingMarker(BehaviourFixture f) throws Exception {
        List<String> logs = new ArrayList<>();
        long testThread = Thread.currentThread().getId();
        var root = ((LoggerContext) LogManager.getContext(false)).getRootLogger();
        AbstractAppender capture = new AbstractAppender("BehaviourToolsTestCapture", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getThreadId() != testThread) return;
                logs.add(event.getMessage().getFormattedMessage());
                for (Throwable thrown = event.getThrown(); thrown != null; thrown = thrown.getCause()) {
                    logs.add(String.valueOf(thrown.getMessage()));
                }
            }
        };
        capture.start();
        root.addAppender(capture);
        try {
            String error = errorText(f.call("{}"));
            assertFalse("Log leaked ScriptRunner configuration: " + logs, logs.stream().anyMatch(s -> s.contains(PRIVATE_MARKER)));
            return error;
        } finally {
            root.removeAppender(capture);
            capture.stop();
        }
    }

    private static FieldState scripted(String id, ScriptConfiguration script, String validator, String method) {
        return new FieldState(id, false, false, false, List.of(), List.of(), script, validator, method);
    }

    private static void assertScript(JsonNode script, String kind, boolean unsupported) {
        assertEquals(kind, script.path("kind").textValue());
        assertEquals(JSON.getNodeFactory().booleanNode(unsupported), script.path("unsupported"));
    }

    private static void assertTruncated(JsonNode entry) {
        assertTrue(entry.path("truncated").booleanValue());
        assertEquals(951, entry.path("mappingCount").intValue());
        assertEquals(121, entry.path("fieldCount").intValue());
        assertTrue(entry.path("mappings").isArray() && !entry.path("mappings").isEmpty());
        assertTrue(entry.path("fields").isArray() && !entry.path("fields").isEmpty());
        assertTrue("Record must be reduced to fit", entry.path("mappings").size() < 951 || entry.path("fields").size() < 121);
    }
}
