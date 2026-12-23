package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.BehaviourEditState;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.FieldState;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.IssueType;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.OtherCondition;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.RequestType;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.RoleCondition;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.ScriptConfiguration;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.ServerValidationField;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;
import static ru.rasulov.scriptrunner.impl.BehaviourConfigurationFixture.*;
import static ru.rasulov.scriptrunner.impl.BehaviourFixture.*;

/**
 * Behavioral MCP tests for GH-70: get_behaviours full read by id/field and configure_behaviour_script.
 */
public class BehaviourScriptToolsTest {

    // ---- helpers ----

    private static List<String[]> pairs(String... flat) {
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < flat.length; i += 2) {
            out.add(new String[]{flat[i], flat[i + 1]});
        }
        return out;
    }

    private static ObjectNode createReq(String name, List<String[]> mappings, String initialiser,
                                        Map<String, String> fieldScripts, Boolean enabled) {
        ObjectNode req = JSON.createObjectNode();
        req.put("dryRun", true);
        if (name != null) req.put("name", name);
        if (mappings != null) {
            ArrayNode m = req.putArray("mappings");
            for (String[] pair : mappings) {
                m.addObject().put("project", pair[0]).put("issueType", pair[1]);
            }
        }
        if (initialiser != null) req.put("initialiser", initialiser);
        if (fieldScripts != null) {
            ArrayNode fs = req.putArray("fieldScripts");
            fieldScripts.forEach((field, script) -> fs.addObject().put("field", field).put("script", script));
        }
        if (enabled != null) req.put("enabled", enabled);
        return req;
    }

    private static ObjectNode updateReq(String id, List<String[]> mappings, String initialiser,
                                        Map<String, String> fieldScripts, Boolean enabled) {
        ObjectNode req = JSON.createObjectNode();
        req.put("dryRun", true);
        req.put("id", id);
        if (mappings != null) {
            ArrayNode m = req.putArray("mappings");
            for (String[] pair : mappings) {
                m.addObject().put("project", pair[0]).put("issueType", pair[1]);
            }
        }
        if (initialiser != null) req.put("initialiser", initialiser);
        if (fieldScripts != null) {
            ArrayNode fs = req.putArray("fieldScripts");
            fieldScripts.forEach((field, script) -> fs.addObject().put("field", field).put("script", script));
        }
        if (enabled != null) req.put("enabled", enabled);
        return req;
    }

    private static String toJson(ObjectNode node) throws Exception {
        return JSON.writeValueAsString(node);
    }

    private static List<String> kinds(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(item -> out.add(item.path("kind").asText()));
        return out;
    }

    private static JsonNode resultOf(JsonNode operationOrResult) {
        return operationOrResult.has("result") ? operationOrResult.path("result") : operationOrResult;
    }

    private static void assertToolError(BehaviourConfigurationFixture f, String tool, String argsJson) throws Exception {
        JsonNode raw = f.callRaw(tool, argsJson);
        boolean error = raw.has("error") || raw.at("/result/isError").asBoolean(false);
        assertTrue("Expected error for " + tool + "(" + argsJson + "), got: " + raw, error);
        assertFalse("Secret/marker leaked: " + raw, raw.toString().contains(PRIVATE_MARKER));
    }

    private static void assertStale(JsonNode opResponse) {
        JsonNode res = resultOf(opResponse);
        if (res.has("status")) {
            assertEquals("Expected FAILED: " + opResponse, "FAILED", res.path("status").asText());
        }
        assertEquals("Expected PREVIEW_STALE: " + opResponse, "PREVIEW_STALE", res.path("errorCode").asText());
    }

    private static ScriptConfiguration inlineScript(String code, Map<String, Object> params) {
        ScriptConfiguration sc = new ScriptConfiguration();
        sc.setScript(code);
        sc.setScriptPath(null);
        sc.setSecure(false);
        sc.setParameters(params == null ? Map.of() : new LinkedHashMap<>(params));
        return sc;
    }

    private static ScriptConfiguration fileScript(String path) {
        ScriptConfiguration sc = new ScriptConfiguration();
        sc.setScript(null);
        sc.setScriptPath(path);
        sc.setSecure(false);
        sc.setParameters(Map.of());
        return sc;
    }

    private static ScriptConfiguration secureScript(String code) {
        ScriptConfiguration sc = new ScriptConfiguration();
        sc.setScript(code);
        sc.setScriptPath(null);
        sc.setSecure(true);
        sc.setParameters(Map.of());
        return sc;
    }

    private static ServerValidationField initHandler(ScriptConfiguration sc, String uuid) {
        ServerValidationField h = new ServerValidationField(sc, "server", null);
        h.setUuid(uuid);
        return h;
    }

    private static FieldState fieldHandler(String id, String name, String uuid, boolean hidden, boolean required,
                                           boolean readonly, ScriptConfiguration sc) {
        FieldState f = new FieldState();
        f.setId(id);
        f.setName(name);
        f.setUuid(uuid);
        f.setHidden(hidden);
        f.setRequired(required);
        f.setReadonly(readonly);
        f.setValidator("server");
        f.setValidatorScript(sc);
        return f;
    }

    private static BehaviourEditState seedRichForeignBehaviour(BehaviourConfigurationFixture f) {
        Map<String, Object> initParams = Map.of("mode", "strict", "level", 2);
        ServerValidationField init = initHandler(
                inlineScript("def x = 1\ngetFieldById('description').setHelpText('init-A')", initParams),
                "uuid-init-1");
        FieldState summaryField = fieldHandler("summary", "Summary Field", "uuid-field-sum",
                false, true, false, inlineScript("def password = \"s3cr3t-init\"\ngetFieldById('summary').setHelpText('S')", Map.of("k", "v")));
        summaryField.setWhen(new ArrayList<>(List.of(new RoleCondition(10001L))));
        summaryField.setExcept(new ArrayList<>(List.of(new OtherCondition("workflow", "WF-1"))));

        FieldState fileField = fieldHandler("description", "Description Field", "uuid-field-desc",
                true, false, true, fileScript("scripts/behaviours/desc.groovy"));

        FieldState emptyField = fieldHandler("environment", "Environment Field", "uuid-field-env",
                false, false, false, null);

        BehaviourEditState state = new BehaviourEditState("foreign-1", "Foreign Rich", false, init,
                new ArrayList<>(List.of(summaryField, fileField, emptyField)));
        state.setDescription("Handcrafted description");
        state.setGuideWorkflow("Classic Workflow");
        f.sr.add(state);
        f.sr.project(10L, null, new IssueType(1L, "foreign-1"));
        f.sr.project(30L, "foreign-1"); // wildcard issueType on project 30
        f.sr.portal(500L, null, new RequestType(77L, "foreign-1"));
        return state;
    }

    // ---- AC-1: get_behaviours by id and field ----

    @Test
    public void ac1_getBehavioursByIdReturnsFullMaskedInlineOver2000And50000AndChars() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String code2001 = "def password = \"top-s3cr3t\"\n// " + "x".repeat(2001 - 31);
            assertEquals(2001, code2001.length());
            String code50000 = "// " + "y".repeat(50_000 - 3);
            assertEquals(50_000, code50000.length());

            FieldState fInline = fieldHandler("summary", "Summary", "u1", false, false, false, inlineScript(code50000, Map.of()));
            FieldState fFile = fieldHandler("description", "Description", "u2", false, false, false, fileScript("beh/f.groovy"));
            FieldState fNone = fieldHandler("environment", "Environment", "u3", false, false, false, null);
            FieldState fUnknown = fieldHandler("priority", "Priority", "u4", false, false, false, secureScript("secret()"));
            BehaviourEditState b = new BehaviourEditState("beh-id-1", "Long Inline", false,
                    initHandler(inlineScript(code2001, Map.of()), "u0"),
                    new ArrayList<>(List.of(fInline, fFile, fNone, fUnknown)));
            f.sr.add(b);
            f.sr.project(10L, null, new IssueType(1L, "beh-id-1"));

            JsonNode res = f.readBehaviours("{\"id\":\"beh-id-1\"}");
            assertEquals(1, res.path("total").asInt());
            assertEquals(0, res.path("offset").asInt());
            assertEquals(1, res.path("limit").asInt());
            assertTrue(res.path("nextOffset").isNull());
            assertEquals(1, res.path("behaviours").size());

            JsonNode row = res.at("/behaviours/0");
            assertEquals("beh-id-1", row.path("id").asText());
            assertFalse(row.path("truncated").asBoolean());

            JsonNode init = row.path("initialiser");
            assertEquals("INLINE", init.path("kind").asText());
            assertEquals(2001, init.path("chars").asInt());
            assertTrue(init.path("redacted").asBoolean());
            assertFalse(init.path("truncated").asBoolean());
            assertFalse(init.path("text").asText().contains("top-s3cr3t"));
            assertTrue(init.path("text").asText().contains("[REDACTED]"));
            assertTrue(init.path("text").asText().length() > 1990);

            JsonNode sInline = row.at("/fields/0/script");
            assertEquals("INLINE", sInline.path("kind").asText());
            assertEquals(50_000, sInline.path("chars").asInt());
            assertEquals(code50000, sInline.path("text").asText());
            assertFalse(sInline.path("truncated").asBoolean());

            JsonNode sFile = row.at("/fields/1/script");
            assertEquals("FILE", sFile.path("kind").asText());
            assertEquals("beh/f.groovy", sFile.path("scriptPath").asText());
            assertFalse(sFile.path("truncated").asBoolean());

            JsonNode sNone = row.at("/fields/2/script");
            assertEquals("NONE", sNone.path("kind").asText());
            assertTrue(sNone.path("chars").isNull());

            JsonNode sUnknown = row.at("/fields/3/script");
            assertEquals("UNKNOWN", sUnknown.path("kind").asText());
            assertTrue(sUnknown.path("chars").isNull());
            assertFalse(sUnknown.has("text"));
            assertFalse(res.toString().contains("top-s3cr3t"));
            assertEquals(0, f.sr.executions);
        }
    }

    @Test
    public void ac1_getBehavioursByIdWithFieldHandles500kLimitAndRejectsInvalidArgs() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            List<FieldState> manyFields = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                String big = "// field-" + i + "\n" + "a".repeat(45_000);
                manyFields.add(fieldHandler("customfield_" + (20000 + i), "F" + i, "u-" + i,
                        false, false, false, inlineScript(big, Map.of())));
            }
            manyFields.add(fieldHandler("description", "Desc", "u-file", false, false, false, fileScript("scripts/d.groovy")));
            BehaviourEditState huge = new BehaviourEditState("huge-1", "Huge", false,
                    initHandler(inlineScript("// init\n" + "z".repeat(3000), Map.of()), "u-init"),
                    manyFields);
            f.sr.add(huge);

            // Reading whole Behaviour exceeds McpLimits.MAX_READ_RESULT_CHARS (500,000)
            assertToolError(f, READ_TOOL, "{\"id\":\"huge-1\"}");

            // Reading by id + field succeeds and returns text ONLY for that field
            JsonNode one = f.readBehaviours("{\"id\":\"huge-1\",\"field\":\"customfield_20003\"}");
            assertEquals(1, one.path("total").asInt());
            JsonNode row = one.at("/behaviours/0");
            assertFalse(row.at("/initialiser").has("text"));
            assertFalse(row.at("/initialiser").has("scriptPath"));
            assertTrue(row.at("/initialiser/chars").asInt() > 3000);

            for (JsonNode fieldNode : row.path("fields")) {
                String fid = fieldNode.path("id").asText();
                JsonNode sc = fieldNode.path("script");
                if ("customfield_20003".equals(fid)) {
                    assertTrue(sc.has("text"));
                    assertTrue(sc.path("text").asText().startsWith("// field-3\n"));
                    assertFalse(sc.path("truncated").asBoolean());
                } else {
                    assertFalse("Unexpected text on " + fid, sc.has("text"));
                    assertFalse("Unexpected scriptPath on " + fid, sc.has("scriptPath"));
                }
            }

            // Unknown id / unknown field / forbidden combinations
            assertToolError(f, READ_TOOL, "{\"id\":\"no-such-id\"}");
            assertToolError(f, READ_TOOL, "{\"id\":\"huge-1\",\"field\":\"nonexistent_field\"}");
            assertToolError(f, READ_TOOL, "{\"id\":\"huge-1\",\"project\":\"NDA\"}");
            assertToolError(f, READ_TOOL, "{\"id\":\"huge-1\",\"issueType\":\"1\"}");
            assertToolError(f, READ_TOOL, "{\"id\":\"huge-1\",\"offset\":0}");
            assertToolError(f, READ_TOOL, "{\"id\":\"huge-1\",\"limit\":1}");
            assertToolError(f, READ_TOOL, "{\"id\":\"huge-1\",\"includeDetails\":true}");
            assertToolError(f, READ_TOOL, "{\"id\":\"\"}");
            assertToolError(f, READ_TOOL, "{\"id\":\"   \"}");

            // Non-admin rejected before SR
            f.resetReadCounters();
            f.denyAdministrator();
            try {
                f.callRaw(READ_TOOL, "{\"id\":\"huge-1\",\"field\":\"customfield_20003\"}");
                fail("Expected AccessException for non-administrator");
            } catch (ru.rasulov.common.api.exception.AccessException expected) {
                // expected
            }
            assertEquals(0, f.sr.configReads);
        }
    }

    // ---- AC-2: Creation ----

    @Test
    public void ac2_createInitialiserOnlyFieldOnlyBothDisabledAndMultipleProjects() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            // 1. Initialiser only across multiple projects
            String initCode = "getFieldById('description').setHelpText('Hello A')\r\n";
            ObjectNode req1 = createReq("Init Only",
                    List.of(new String[]{"NDA", "1"}, new String[]{"NDA", "2"}, new String[]{"OPS", "2"}),
                    initCode, null, null);
            JsonNode prev1 = f.previewScript(toJson(req1));
            assertEquals("WOULD_CREATE", prev1.path("status").asText());
            assertTrue(prev1.path("dryRun").asBoolean());
            assertTrue(prev1.path("before").isNull());
            assertFalse(prev1.path("after").has("id"));
            assertEquals("Init Only", prev1.at("/after/name").asText());
            assertTrue(prev1.at("/after/enabled").asBoolean());
            assertEquals(initCode, prev1.at("/after/initialiser/text").asText());
            assertTrue(prev1.at("/after/initialiser/changed").asBoolean());
            assertEquals(3, prev1.path("scope").size());
            prev1.path("scope").forEach(s -> assertTrue(s.path("added").asBoolean()));
            assertTrue(kinds(prev1.path("warnings")).contains("SERVER_CODE"));
            assertEquals(0, f.sr.writeCount);

            String plan1 = prev1.path("planId").asText();
            assertFalse(plan1.isEmpty());
            assertTrue(prev1.path("planExpiresAt").asLong() > 0);

            JsonNode op1 = f.applyScriptViaOperation(plan1);
            JsonNode res1 = resultOf(op1);
            assertEquals("CREATED", res1.path("status").asText());
            assertFalse(res1.path("dryRun").asBoolean());
            String id1 = res1.path("behaviourId").asText();
            assertFalse(id1.isEmpty());
            assertEquals("Init Only", res1.path("name").asText());
            assertTrue(res1.path("enabled").asBoolean());
            assertFalse(op1.toString().contains("setHelpText"));
            assertEquals(0, f.sr.createConfigCalls);
            assertEquals(1, f.sr.setConfigCalls);
            // 2 distinct projects (NDA has types 1 & 2, OPS has type 2) -> 2 addMapping calls
            assertEquals(2, f.sr.addMappingCalls);

            BehaviourEditState stored1 = f.sr.configurations.get(id1);
            assertNotNull(stored1);
            assertEquals(initCode, stored1.getInit().getValidatorScript().getScript());
            assertFalse(stored1.isDisabled());

            // Replay same start_operation does not create a second Behaviour
            int writesBeforeReplay = f.sr.writeCount;
            JsonNode replay = f.startScriptOperation(plan1);
            assertTrue(replay.path("alreadyStarted").asBoolean());
            assertEquals(writesBeforeReplay, f.sr.writeCount);
            assertEquals(1, f.sr.configurations.size());

            // 2. Field script only, disabled
            String fieldCode = "getFieldById('summary').setHelpText('P')";
            ObjectNode req2 = createReq("Field Only Disabled",
                    pairs("OPS", "3"),
                    null, Map.of("priority", fieldCode), false);
            JsonNode prev2 = f.previewScript(toJson(req2));
            assertEquals("WOULD_CREATE", prev2.path("status").asText());
            assertFalse(prev2.at("/after/enabled").asBoolean());
            assertEquals("NONE", prev2.at("/after/initialiser/kind").asText());
            assertEquals(fieldCode, prev2.at("/after/fields/0/script/text").asText());

            JsonNode res2 = resultOf(f.applyScriptViaOperation(prev2.path("planId").asText()));
            assertEquals("CREATED", res2.path("status").asText());
            assertFalse(res2.path("enabled").asBoolean());
            BehaviourEditState stored2 = f.sr.configurations.get(res2.path("behaviourId").asText());
            assertTrue(stored2.isDisabled());
            assertEquals(fieldCode, stored2.getFields().get(0).getValidatorScript().getScript());

            // 3. Both initialiser and field scripts
            ObjectNode req3 = createReq("Both Scripts",
                    pairs("OTHER", "1"),
                    "def a = 1", Map.of("summary", "def b = 2", CF_NDA_TERM, "def c = 3"), true);
            JsonNode prev3 = f.previewScript(toJson(req3));
            assertEquals("WOULD_CREATE", prev3.path("status").asText());
            JsonNode res3 = resultOf(f.applyScriptViaOperation(prev3.path("planId").asText()));
            assertEquals("CREATED", res3.path("status").asText());
            BehaviourEditState stored3 = f.sr.configurations.get(res3.path("behaviourId").asText());
            assertEquals("def a = 1", stored3.getInit().getValidatorScript().getScript());
            assertEquals(2, stored3.getFields().size());
            assertEquals(0, f.sr.createConfigCalls);
            assertEquals(0, f.sr.executions);
        }
    }

    // ---- AC-3: Update rich foreign Behaviour & no-ops ----

    @Test
    public void ac3_updateRichForeignBehaviourSeparatelyAndTogetherPreservesAllRawStateAndNeighbours() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            seedRichForeignBehaviour(f);
            BehaviourEditState neighbour = new BehaviourEditState("neighbour-1", "Untouched Neighbour", false,
                    initHandler(inlineScript("def n = 1", Map.of()), "uuid-n"), new ArrayList<>());
            f.sr.add(neighbour);
            f.sr.project(20L, null, new IssueType(3L, "neighbour-1"));
            String neighbourBefore = f.sr.fullStoreSnapshot().lines().filter(l -> l.contains("neighbour-1")).reduce("", String::concat);

            // 1. Replace initialiser only -> preserves params, uuid, description, guideWorkflow, fields, mappings
            JsonNode prevInit = f.previewScript(toJson(updateReq("foreign-1", null, "def x = 2", null, null)));
            assertEquals("WOULD_UPDATE", prevInit.path("status").asText());
            assertTrue(prevInit.at("/before/initialiser/changed").asBoolean());
            assertTrue(prevInit.at("/before/initialiser").has("text"));
            assertEquals("def x = 2", prevInit.at("/after/initialiser/text").asText());
            // Unchanged INLINE field does NOT show text, FILE field shows scriptPath
            assertFalse(prevInit.at("/before/fields/0/script").has("text"));
            assertFalse(prevInit.at("/after/fields/0/script").has("text"));
            assertEquals("scripts/behaviours/desc.groovy", prevInit.at("/before/fields/1/script/scriptPath").asText());

            JsonNode resInit = resultOf(f.applyScriptViaOperation(prevInit.path("planId").asText()));
            assertEquals("UPDATED", resInit.path("status").asText());
            BehaviourEditState after1 = f.sr.configurations.get("foreign-1");
            assertEquals("def x = 2", after1.getInit().getValidatorScript().getScript());
            assertEquals("uuid-init-1", after1.getInit().getUuid());
            assertEquals(Map.of("mode", "strict", "level", 2), after1.getInit().getValidatorScript().getParameters());
            assertEquals("Handcrafted description", after1.getDescription());
            assertEquals("Classic Workflow", after1.getGuideWorkflow());
            assertEquals("Summary Field", after1.getFields().get(0).getName());
            assertEquals("uuid-field-sum", after1.getFields().get(0).getUuid());
            assertEquals(1, after1.getFields().get(0).getWhen().size());
            assertEquals(1, after1.getFields().get(0).getExcept().size());

            // 2. Add script to NONE field + add new field + add mapping + disable together
            Map<String, String> fieldUpdates = new LinkedHashMap<>();
            fieldUpdates.put("environment", "def env = 1");
            fieldUpdates.put("priority", "def prio = 2");
            JsonNode prevCombo = f.previewScript(toJson(updateReq("foreign-1",
                    pairs("OPS", "2"), null, fieldUpdates, false)));
            assertEquals("WOULD_UPDATE", prevCombo.path("status").asText());
            JsonNode resCombo = resultOf(f.applyScriptViaOperation(prevCombo.path("planId").asText()));
            assertEquals("UPDATED", resCombo.path("status").asText());
            assertFalse(resCombo.path("enabled").asBoolean());

            BehaviourEditState after2 = f.sr.configurations.get("foreign-1");
            assertTrue(after2.isDisabled());
            assertEquals(4, after2.getFields().size());
            assertEquals("Environment Field", after2.getFields().get(2).getName());
            assertEquals("uuid-field-env", after2.getFields().get(2).getUuid());
            assertEquals("def env = 1", after2.getFields().get(2).getValidatorScript().getScript());
            assertEquals("priority", after2.getFields().get(3).getId());
            assertEquals("def prio = 2", after2.getFields().get(3).getValidatorScript().getScript());
            assertEquals("server", after2.getFields().get(3).getValidator());
            // Wildcard and Service Desk mappings preserved
            String snap = f.sr.fullStoreSnapshot();
            assertTrue(snap.contains("PROJECT:30:*=foreign-1"));
            assertTrue(snap.contains("SERVICE_DESK:500:77=foreign-1"));
            assertTrue(snap.contains("PROJECT:20:2=foreign-1"));
            // Neighbour untouched
            String neighbourAfter = snap.lines().filter(l -> l.contains("neighbour-1")).reduce("", String::concat);
            assertEquals(neighbourBefore, neighbourAfter);
        }
    }

    @Test
    public void ac3_crlfOuterSpacesAndWildcardCoveredPairAreUnchangedWithoutPlan() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String storedInit = "  def a = 1\r\ndef b = 2  ";
            BehaviourEditState b = new BehaviourEditState("norm-1", "Norm", false,
                    initHandler(inlineScript(storedInit, Map.of()), "u-i"), new ArrayList<>());
            f.sr.add(b);
            f.sr.project(10L, null, new IssueType(1L, "norm-1"));
            f.sr.project(30L, "norm-1"); // wildcard on project 30

            // Same code differing only by CRLF/LF and outer whitespace
            JsonNode prevCode = f.previewScript(toJson(updateReq("norm-1", null, "def a = 1\ndef b = 2\n", null, null)));
            assertEquals("UNCHANGED", prevCode.path("status").asText());
            assertFalse(prevCode.has("planId"));
            assertFalse(prevCode.has("planExpiresAt"));
            assertEquals(0, prevCode.path("changes").size());
            assertEquals(storedInit, f.sr.configurations.get("norm-1").getInit().getValidatorScript().getScript());

            // Pair already present (NDA:1) and pair covered by wildcard (OTHER:2 covered by 30:*)
            JsonNode prevMap = f.previewScript(toJson(updateReq("norm-1",
                    List.of(new String[]{"NDA", "1"}, new String[]{"OTHER", "2"}), null, null, null)));
            assertEquals("UNCHANGED", prevMap.path("status").asText());
            assertFalse(prevMap.has("planId"));
            assertEquals(0, f.sr.writeCount);
        }
    }

    // ---- AC-4: Conflicts, limits, XML chars, structure, SR version ----

    @Test
    public void ac4_conflictsRejectedWithoutPlanOrWrites() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            BehaviourEditState b = seedRichForeignBehaviour(f);
            // Add UNKNOWN (secure), legacy validator, duplicate field, and huge field
            FieldState dup1 = fieldHandler("customfield_10101", "Dup", "u-d1", false, false, false, inlineScript("def d = 1", Map.of()));
            FieldState dup2 = fieldHandler("customfield_10101", "Dup", "u-d2", false, false, false, inlineScript("def d = 2", Map.of()));
            FieldState sec = fieldHandler("customfield_10102", "Sec", "u-sec", false, false, false, secureScript("def s = 1"));
            FieldState legacy = new FieldState();
            legacy.setId("customfield_10103");
            legacy.setValidator("com.example.LegacyValidator");
            legacy.setValidatorMethod("run");
            b.getFields().addAll(List.of(dup1, dup2, sec, legacy));

            // 1. NAME_EXISTS (case-insensitive trim)
            JsonNode pName = f.previewScript(toJson(createReq("  foreign rich ",
                    pairs("NDA", "1"), "def a = 1", null, null)));
            assertEquals("BLOCKED", pName.path("status").asText());
            assertFalse(pName.has("planId"));
            assertEquals(List.of("NAME_EXISTS"), kinds(pName.path("conflicts")));
            assertEquals("foreign-1", pName.at("/conflicts/0/behaviourId").asText());

            // 2. SCRIPT_NOT_EDITABLE for FILE, UNKNOWN (secure), legacy validator/method, duplicate field
            for (String fid : List.of("description", "customfield_10102", "customfield_10103", "customfield_10101")) {
                JsonNode p = f.previewScript(toJson(updateReq("foreign-1", null, null, Map.of(fid, "def ok = 1"), null)));
                assertEquals("BLOCKED for " + fid, "BLOCKED", p.path("status").asText());
                assertFalse(p.has("planId"));
                assertTrue(kinds(p.path("conflicts")).contains("SCRIPT_NOT_EDITABLE"));
                assertEquals(fid, p.at("/conflicts/0/script").asText());
            }
            // Disabling and editing another INLINE script on that same Behaviour IS allowed!
            JsonNode pDisable = f.previewScript(toJson(updateReq("foreign-1", null, null, null, false)));
            assertEquals("WOULD_UPDATE", pDisable.path("status").asText());

            // 3. SYNTAX_ERROR on new code (no code quote)
            JsonNode pSyn = f.previewScript(toJson(createReq("Bad Syntax",
                    pairs("NDA", "1"), "def broken_secret_ident = = (", null, null)));
            assertEquals("BLOCKED", pSyn.path("status").asText());
            assertEquals(List.of("SYNTAX_ERROR"), kinds(pSyn.path("conflicts")));
            assertEquals("initialiser", pSyn.at("/conflicts/0/script").asText());
            assertTrue(pSyn.at("/conflicts/0/line").asInt() >= 1);
            assertTrue(pSyn.at("/conflicts/0/column").asInt() >= 1);
            assertFalse(pSyn.at("/conflicts/0").toString().contains("broken_secret_ident"));

            // 4. SYNTAX_ERROR on stored INLINE when enabling a disabled Behaviour
            BehaviourEditState badStored = new BehaviourEditState("bad-stored", "Bad Stored", true,
                    initHandler(inlineScript("def x = = broken(", Map.of()), "u-bs"), new ArrayList<>());
            f.sr.add(badStored);
            JsonNode pEnableBad = f.previewScript(toJson(updateReq("bad-stored", null, null, null, true)));
            assertEquals("BLOCKED", pEnableBad.path("status").asText());
            assertEquals(List.of("SYNTAX_ERROR"), kinds(pEnableBad.path("conflicts")));
            assertEquals("initialiser", pEnableBad.at("/conflicts/0/script").asText());

            // 5. REDACTED_NOT_RESTORABLE
            JsonNode pRed = f.previewScript(toJson(updateReq("foreign-1", null, "def a = 1\ndef x = \"[REDACTED]\"", null, null)));
            assertEquals("BLOCKED", pRed.path("status").asText());
            assertEquals(List.of("REDACTED_NOT_RESTORABLE"), kinds(pRed.path("conflicts")));
            assertEquals("initialiser", pRed.at("/conflicts/0/script").asText());
            assertEquals(2, pRed.at("/conflicts/0/line").asInt());

            // 6. CODE_TOO_LARGE: stored replaced scripts > 100,000 chars
            String big60k = "// " + "k".repeat(60_000 - 3);
            BehaviourEditState bigStored = new BehaviourEditState("big-1", "Big Stored", false,
                    initHandler(inlineScript(big60k, Map.of()), "u-b1"),
                    new ArrayList<>(List.of(fieldHandler("summary", "S", "u-b2", false, false, false, inlineScript(big60k, Map.of())))));
            f.sr.add(bigStored);
            JsonNode pBig = f.previewScript(toJson(updateReq("big-1", null, "def a = 1", Map.of("summary", "def b = 2"), null)));
            assertEquals("BLOCKED", pBig.path("status").asText());
            assertTrue(kinds(pBig.path("conflicts")).contains("CODE_TOO_LARGE"));
            assertFalse(pBig.has("planId"));

            // 7. UNVERIFIABLE_STATE: unverifiable condition value
            BehaviourEditState unv = new BehaviourEditState("unv-1", "Unverifiable", false,
                    initHandler(inlineScript("def a = 1", Map.of()), "u-u1"),
                    new ArrayList<>(List.of(fieldHandler("summary", "S", "u-u2", false, false, false, inlineScript("def b = 2", Map.of())))));
            unv.getFields().get(0).setWhen(new ArrayList<>(List.of(new OtherCondition("custom", new Object()))));
            f.sr.add(unv);
            JsonNode pUnv = f.previewScript(toJson(updateReq("unv-1", null, "def a = 2", null, null)));
            assertEquals("BLOCKED", pUnv.path("status").asText());
            assertTrue(kinds(pUnv.path("conflicts")).contains("UNVERIFIABLE_STATE"));

            // 8. UNVERIFIABLE_STATE: setter without getter on BehaviourEditState
            try (BehaviourConfigurationFixture f2 = new BehaviourConfigurationFixture()) {
                f2.sr.setterWithoutGetter = true;
                BehaviourFixture.BehaviourEditStateWithWriteOnlyProperty wop =
                        new BehaviourFixture.BehaviourEditStateWithWriteOnlyProperty();
                wop.setId("wop-1");
                wop.setName("WriteOnly");
                wop.setInit(initHandler(inlineScript("def a = 1", Map.of()), "u-wop"));
                f2.sr.add(wop);
                JsonNode pWop = f2.previewScript(toJson(updateReq("wop-1", null, "def a = 2", null, null)));
                assertEquals("BLOCKED", pWop.path("status").asText());
                assertTrue(kinds(pWop.path("conflicts")).contains("UNVERIFIABLE_STATE"));
            } finally {
                BehaviourFixture.setScoped(f.sr);
            }

            // 8b. UNVERIFIABLE_STATE: unknown subclass of FieldState
            FieldState foreignSubclass = new FieldState() { };
            foreignSubclass.setId("customfield_10104");
            foreignSubclass.setValidator("server");
            foreignSubclass.setValidatorScript(inlineScript("def sub = 1", Map.of()));
            BehaviourEditState subBeh = new BehaviourEditState("sub-1", "SubField", false, null,
                    new ArrayList<>(List.of(foreignSubclass)));
            f.sr.add(subBeh);
            JsonNode pSub = f.previewScript(toJson(updateReq("sub-1", null, null, Map.of("customfield_10104", "def sub = 2"), null)));
            assertEquals("BLOCKED", pSub.path("status").asText());
            assertTrue(kinds(pSub.path("conflicts")).contains("UNVERIFIABLE_STATE"));

            // 9. NOT_FOUND
            JsonNode pNotFound = f.previewScript(toJson(updateReq("does-not-exist", null, null, null, false)));
            assertEquals("NOT_FOUND", pNotFound.path("status").asText());
            assertFalse(pNotFound.has("planId"));
            assertEquals(0, f.sr.writeCount);
        }
    }

    @Test
    public void ac4_inputLimitsXmlCharsStructureAndUnverifiedSrVersion() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            // 50,000 ok, 50,001 rejected
            String exact50k = "// " + "a".repeat(50_000 - 3);
            JsonNode p50k = f.previewScript(toJson(createReq("Exact50k",
                    pairs("NDA", "1"), exact50k, null, null)));
            assertEquals("WOULD_CREATE", p50k.path("status").asText());
            assertToolError(f, SCRIPT_TOOL, toJson(createReq("Over50k",
                    pairs("NDA", "1"), exact50k + "x", null, null)));

            // 100,000 total ok, 100,001 rejected
            JsonNode p100k = f.previewScript(toJson(createReq("Exact100k",
                    pairs("NDA", "1"), exact50k, Map.of("summary", exact50k), null)));
            assertEquals("WOULD_CREATE", p100k.path("status").asText());
            assertToolError(f, SCRIPT_TOOL, toJson(createReq("Over100k",
                    pairs("NDA", "1"), exact50k, Map.of("summary", exact50k, "description", "x"), null)));

            // 20 fields ok, 21 rejected
            Map<String, String> fields20 = new LinkedHashMap<>();
            for (int i = 0; i < 20; i++) {
                String fid = "customfield_" + (30000 + i);
                f.registerTextCustomField(fid, "CF " + i, null);
                fields20.put(fid, "def v = " + i);
            }
            JsonNode p20 = f.previewScript(toJson(createReq("Fields20",
                    pairs("NDA", "1"), null, fields20, null)));
            assertEquals("WOULD_CREATE", p20.path("status").asText());

            f.registerTextCustomField("customfield_30020", "CF 20", null);
            fields20.put("customfield_30020", "def v = 20");
            assertToolError(f, SCRIPT_TOOL, toJson(createReq("Fields21",
                    pairs("NDA", "1"), null, fields20, null)));

            // U+0001 and unpaired surrogates rejected with field name and line number before SR
            f.resetReadCounters();
            JsonNode rawCtrl = f.callRaw(SCRIPT_TOOL, toJson(createReq("Ctrl",
                    pairs("NDA", "1"), "def a = 1\ndef b = '\u0001'", null, null)));
            String errCtrl = errorText(rawCtrl);
            assertTrue("Expected field name in error: " + errCtrl, errCtrl.contains("initialiser"));
            assertTrue("Expected line 2 in error: " + errCtrl, errCtrl.contains("2"));

            JsonNode rawHigh = f.callRaw(SCRIPT_TOOL, toJson(createReq("Bad\uD800Name",
                    pairs("NDA", "1"), "def a = 1", null, null)));
            assertTrue(errorText(rawHigh).contains("name"));

            JsonNode rawLow = f.callRaw(SCRIPT_TOOL, toJson(createReq("LowSurr",
                    pairs("NDA", "1"), null, Map.of("summary", "def a = 1\n\n\uDC00"), null)));
            String errLow = errorText(rawLow);
            assertTrue(errLow.contains("summary"));
            assertTrue(errLow.contains("3"));
            assertEquals(0, f.sr.configReads);

            // Foreign issueType for project (Bug=3 is not in NDA), duplicate field in request, name on edit
            assertToolError(f, SCRIPT_TOOL, toJson(createReq("WrongType",
                    pairs("NDA", "3"), "def a = 1", null, null)));
            assertToolError(f, SCRIPT_TOOL, "{\"dryRun\":true,\"name\":\"Dup\",\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                    + "\"fieldScripts\":[{\"field\":\"summary\",\"script\":\"def a=1\"},{\"field\":\"summary\",\"script\":\"def b=2\"}]}");
            assertToolError(f, SCRIPT_TOOL, "{\"dryRun\":true,\"id\":\"x\",\"name\":\"Rename\",\"enabled\":false}");

            // Unknown Jira field rejected when adding new field, allowed when editing already-configured field
            assertToolError(f, SCRIPT_TOOL, toJson(createReq("UnknownField",
                    pairs("NDA", "1"), null, Map.of("customfield_99999", "def a = 1"), null)));
            BehaviourEditState deletedFieldBeh = new BehaviourEditState("df-1", "Deleted Field", false, null,
                    new ArrayList<>(List.of(fieldHandler("customfield_99999", "Old CF", "u-df", false, false, false,
                            inlineScript("def old = 1", Map.of())))));
            f.sr.add(deletedFieldBeh);
            JsonNode pExistingDeletedField = f.previewScript(toJson(updateReq("df-1", null, null,
                    Map.of("customfield_99999", "def updated = 2"), null)));
            assertEquals("WOULD_UPDATE", pExistingDeletedField.path("status").asText());

            // Missing write method -> clean error, no writes
            f.sr.missingWriteMethod = true;
            assertToolError(f, SCRIPT_TOOL, toJson(createReq("NoWrite",
                    pairs("NDA", "1"), "def a = 1", null, null)));
            f.sr.missingWriteMethod = false;

            // Non-9.46 SR version works with UNVERIFIED_SR_VERSION warning
            f.sr.version = "9.50.1";
            JsonNode pVer = f.previewScript(toJson(createReq("OtherVer",
                    pairs("NDA", "1"), "def a = 1", null, null)));
            assertEquals("WOULD_CREATE", pVer.path("status").asText());
            assertFalse(pVer.path("verifiedFormat").asBoolean());
            assertTrue(kinds(pVer.path("warnings")).contains("UNVERIFIED_SR_VERSION"));
        }
    }

    // ---- AC-5: Warnings, scope kinds, redaction/restoration, 100k+100k boundary ----

    @Test
    public void ac5_warningsScopeKindsMaskRestorationAndMaxPreview() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            seedRichForeignBehaviour(f);
            // Add deleted project & deleted issueType mappings to foreign-1
            f.sr.project(9999L, null, new IssueType(8888L, "foreign-1"));
            // Add an overlapping enabled Behaviour on NDA:1 sharing field 'summary'
            BehaviourEditState overlap = new BehaviourEditState("overlap-1", "Overlapping", false,
                    null, new ArrayList<>(List.of(fieldHandler("summary", "Summary", "u-ov", false, false, false,
                    inlineScript("def o = 1", Map.of())))));
            f.sr.add(overlap);
            f.sr.project(10L, null, new IssueType(1L, "overlap-1"));

            // Non-9.46 version + masked edit of summary + adding OPS:2
            f.sr.version = "9.47.0";
            String readSummary = f.readBehaviours("{\"id\":\"foreign-1\",\"field\":\"summary\"}")
                    .at("/behaviours/0/fields/0/script/text").asText();
            assertTrue(readSummary.contains("[REDACTED]"));
            assertFalse(readSummary.contains("s3cr3t-init"));

            String editedSummary = readSummary + "\ngetFieldById('summary').setHelpText('S2')";
            JsonNode prev = f.previewScript(toJson(updateReq("foreign-1",
                    pairs("OPS", "2"), null, Map.of("summary", editedSummary), null)));
            assertEquals("WOULD_UPDATE", prev.path("status").asText());
            List<String> warnKinds = kinds(prev.path("warnings"));
            assertTrue("Missing SERVER_CODE: " + warnKinds, warnKinds.contains("SERVER_CODE"));
            assertTrue("Missing OVERLAP: " + warnKinds, warnKinds.contains("OVERLAP"));
            assertTrue("Missing UNINSPECTED_CODE: " + warnKinds, warnKinds.contains("UNINSPECTED_CODE"));
            assertTrue("Missing MASKED_CODE: " + warnKinds, warnKinds.contains("MASKED_CODE"));
            assertTrue("Missing UNVERIFIED_SR_VERSION: " + warnKinds, warnKinds.contains("UNVERIFIED_SR_VERSION"));

            // Verify OVERLAP details
            JsonNode ovWarn = findByKind(prev.path("warnings"), "OVERLAP");
            assertEquals("overlap-1", ovWarn.path("behaviourId").asText());
            assertEquals("Overlapping", ovWarn.path("behaviourName").asText());
            assertEquals("summary", ovWarn.at("/commonFields/0").asText());

            // Verify MASKED_CODE details
            JsonNode maskWarn = findByKind(prev.path("warnings"), "MASKED_CODE");
            assertEquals("summary", maskWarn.path("script").asText());
            assertEquals("[1]", maskWarn.path("lines").toString());

            // Verify scope contains wildcard, Service Desk, deleted project/type (null names), and added OPS:2
            boolean sawWildcard = false, sawSd = false, sawDeleted = false, sawAdded = false;
            for (JsonNode s : prev.path("scope")) {
                if ("SERVICE_DESK".equals(s.path("kind").asText())) sawSd = true;
                if ("*".equals(s.path("issueTypeId").asText())) sawWildcard = true;
                if ("9999".equals(s.path("projectId").asText())) {
                    assertTrue(s.path("projectName").isNull());
                    assertTrue(s.path("issueTypeName").isNull());
                    sawDeleted = true;
                }
                if ("20".equals(s.path("projectId").asText()) && "2".equals(s.path("issueTypeId").asText())) {
                    assertTrue(s.path("added").asBoolean());
                    sawAdded = true;
                }
            }
            assertTrue(sawWildcard && sawSd && sawDeleted && sawAdded);

            // Secret absent from preview, ActionPlanStore, and start_operation result
            String planId = prev.path("planId").asText();
            assertFalse(prev.toString().contains("s3cr3t-init"));
            String savedPlan = f.undo.plans.peekRequest(SCRIPT_TOOL, "admin", planId);
            assertNotNull(savedPlan);
            assertFalse(savedPlan.contains("s3cr3t-init"));

            JsonNode op = f.applyScriptViaOperation(planId);
            assertEquals("UPDATED", resultOf(op).path("status").asText());
            assertFalse(op.toString().contains("s3cr3t-init"));
            assertEquals(editedSummary.replace("[REDACTED]", "s3cr3t-init"),
                    f.sr.configurations.get("foreign-1").getFields().get(0).getValidatorScript().getScript());

            // Pure disable has NO SERVER_CODE warning
            JsonNode prevDisable = f.previewScript(toJson(updateReq("foreign-1", null, null, null, false)));
            assertFalse("Pure disable must not have SERVER_CODE", kinds(prevDisable.path("warnings")).contains("SERVER_CODE"));

            // Ambiguous & multiline mask refused
            BehaviourEditState ambig = new BehaviourEditState("ambig-1", "Ambig", false,
                    initHandler(inlineScript("def password = \"one-s\"\ndef password = \"two-s\"", Map.of()), "u-a"),
                    new ArrayList<>(List.of(fieldHandler("summary", "S", "u-m", false, false, false,
                            inlineScript("def k = '''-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----'''", Map.of())))));
            f.sr.add(ambig);
            JsonNode pAmbig = f.previewScript(toJson(updateReq("ambig-1", null, "def password = \"[REDACTED]\"\ndef x = 1", null, null)));
            assertEquals("BLOCKED", pAmbig.path("status").asText());
            assertEquals(List.of("REDACTED_NOT_RESTORABLE"), kinds(pAmbig.path("conflicts")));
            JsonNode pMulti = f.previewScript(toJson(updateReq("ambig-1", null, null,
                    Map.of("summary", "def k = '''[REDACTED]'''"), null)));
            assertEquals("BLOCKED", pMulti.path("status").asText());
            assertEquals(List.of("REDACTED_NOT_RESTORABLE"), kinds(pMulti.path("conflicts")));

            // 100,000 stored + 100,000 new boundary succeeds
            String s50a = "// " + "a".repeat(50_000 - 3);
            String s50b = "// " + "b".repeat(50_000 - 3);
            BehaviourEditState maxBeh = new BehaviourEditState("max-1", "Max100k", false,
                    initHandler(inlineScript(s50a, Map.of()), "u-m1"),
                    new ArrayList<>(List.of(fieldHandler("summary", "S", "u-m2", false, false, false, inlineScript(s50a, Map.of())))));
            f.sr.add(maxBeh);
            JsonNode pMax = f.previewScript(toJson(updateReq("max-1", null, s50b, Map.of("summary", s50b), null)));
            assertEquals("WOULD_UPDATE", pMax.path("status").asText());
            assertFalse(pMax.path("planId").asText().isEmpty());
            assertEquals(s50a, pMax.at("/before/initialiser/text").asText());
            assertEquals(s50b, pMax.at("/after/initialiser/text").asText());
        }
    }

    // ---- AC-6: Staleness, corrupted copy, live cache immutability ----

    @Test
    public void ac6_anyMutationBetweenPreviewAndApplyIsPreviewStaleWithZeroWrites() throws Exception {
        List<java.util.function.Consumer<BehaviourConfigurationFixture>> mutations = List.of(
                // 1. secret behind mask changed
                f -> f.sr.configurations.get("foreign-1").getFields().get(0).getValidatorScript()
                        .setScript("def password = \"rotated-secret\"\ngetFieldById('summary').setHelpText('S')"),
                // 2. init uuid changed
                f -> f.sr.configurations.get("foreign-1").getInit().setUuid("uuid-init-changed"),
                // 3. field uuid changed
                f -> f.sr.configurations.get("foreign-1").getFields().get(0).setUuid("uuid-field-changed"),
                // 4. field name changed
                f -> f.sr.configurations.get("foreign-1").getFields().get(0).setName("Renamed Field"),
                // 5. condition changed
                f -> f.sr.configurations.get("foreign-1").getFields().get(0)
                        .setWhen(new ArrayList<>(List.of(new RoleCondition(10001L), new RoleCondition(10002L)))),
                // 6. description changed
                f -> f.sr.configurations.get("foreign-1").setDescription("Edited outside"),
                // 7. guideWorkflow changed
                f -> f.sr.configurations.get("foreign-1").setGuideWorkflow("Other Workflow"),
                // 8. script parameter changed
                f -> f.sr.configurations.get("foreign-1").getInit().getValidatorScript()
                        .setParameters(Map.of("mode", "relaxed")),
                // 9. mapping changed
                f -> f.sr.project(20L, null, new IssueType(3L, "foreign-1")),
                // 10. overlapping Behaviour appeared
                f -> {
                    f.sr.add(new BehaviourEditState("ov-new", "New Overlap", false, null, new ArrayList<>()));
                    f.sr.project(10L, null, new IssueType(1L, "ov-new"));
                },
                // 11. disabled flag flipped
                f -> f.sr.configurations.get("foreign-1").setDisabled(true),
                // 12. target disappeared
                f -> f.sr.configurations.remove("foreign-1")
        );

        for (int i = 0; i < mutations.size(); i++) {
            try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
                seedRichForeignBehaviour(f);
                JsonNode prev = f.previewScript(toJson(updateReq("foreign-1", null, "def updated = 1", null, null)));
                assertEquals("Case " + i, "WOULD_UPDATE", prev.path("status").asText());
                String planId = prev.path("planId").asText();

                mutations.get(i).accept(f);
                String snapshotAfterForeignEdit = f.sr.fullStoreSnapshot();
                int writesBefore = f.sr.writeCount;

                JsonNode op = f.applyScriptViaOperation(planId);
                assertStale(op);
                assertEquals("Case " + i + " must not write", writesBefore, f.sr.writeCount);
                assertEquals("Case " + i + " must preserve foreign edit", snapshotAfterForeignEdit, f.sr.fullStoreSnapshot());
            }
        }

        // Different actor & expired/missing plan
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            seedRichForeignBehaviour(f);
            String plan1 = f.previewScript(toJson(updateReq("foreign-1", null, "def u = 1", null, null))).path("planId").asText();
            f.asActor("other-admin");
            assertStale(f.applyScriptViaOperation(plan1));
            assertEquals(0, f.sr.writeCount);

            f.asActor("admin");
            String plan2 = f.previewScript(toJson(updateReq("foreign-1", null, "def u = 2", null, null))).path("planId").asText();
            f.undo.plans.remove(plan2);
            assertStale(f.applyScriptViaOperation(plan2));
            assertEquals(0, f.sr.writeCount);
        }
    }

    @Test
    public void ac6_corruptedPreparedCopyRefusedAndLiveCacheObjectsNeverMutated() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            // 1. Corrupted prepared copy -> FAILED/WRITE_REJECTED, 0 writes, no behaviourId on create
            String createPlan = f.previewScript(toJson(createReq("Corrupt Create",
                    pairs("NDA", "1"), "def a = 1", null, null))).path("planId").asText();
            BehaviourFixture.corruptPreparedName = true;
            JsonNode opCreate = f.applyScriptViaOperation(createPlan);
            BehaviourFixture.corruptPreparedName = false;
            JsonNode resCreate = resultOf(opCreate);
            assertEquals("FAILED", resCreate.path("status").asText());
            assertEquals("WRITE_REJECTED", resCreate.path("errorCode").asText());
            assertFalse("Create WRITE_REJECTED must omit behaviourId", resCreate.has("behaviourId"));
            assertEquals(0, f.sr.writeCount);

            // 2. Live cache objects are NEVER mutated during update!
            BehaviourEditState liveState = seedRichForeignBehaviour(f);
            ServerValidationField liveInit = liveState.getInit();
            ScriptConfiguration liveInitScript = liveInit.getValidatorScript();
            List<FieldState> liveFieldsList = liveState.getFields();
            FieldState liveSummaryField = liveFieldsList.get(0);
            ScriptConfiguration liveSummaryScript = liveSummaryField.getValidatorScript();
            FieldState liveFileField = liveFieldsList.get(1);

            // Keep snapshots of the exact live objects BEFORE update
            String liveInitCodeBefore = liveInitScript.getScript();
            String liveSummaryCodeBefore = liveSummaryScript.getScript();
            int liveFieldsSizeBefore = liveFieldsList.size();
            boolean liveDisabledBefore = liveState.isDisabled();

            String readSummary = f.readBehaviours("{\"id\":\"foreign-1\",\"field\":\"summary\"}")
                    .at("/behaviours/0/fields/0/script/text").asText();
            String updatePlan = f.previewScript(toJson(updateReq("foreign-1", null,
                    "def newInit = 99",
                    Map.of("summary", readSummary + "\n// edited", "priority", "def newField = 1"),
                    true))).path("planId").asText();

            JsonNode res = resultOf(f.applyScriptViaOperation(updatePlan));
            assertEquals("UPDATED", res.path("status").asText());

            // Verify live references from BEFORE setConfig were NOT mutated in place!
            assertEquals(liveInitCodeBefore, liveInitScript.getScript());
            assertEquals(liveSummaryCodeBefore, liveSummaryScript.getScript());
            assertEquals(liveFieldsSizeBefore, liveFieldsList.size());
            assertEquals(liveDisabledBefore, liveState.isDisabled());
            // Meanwhile stored copy in configurations map HAS the new values
            assertEquals("def newInit = 99", f.sr.configurations.get("foreign-1").getInit().getValidatorScript().getScript());
            assertEquals(4, f.sr.configurations.get("foreign-1").getFields().size());
            assertNotSame(liveFileField, f.sr.configurations.get("foreign-1").getFields().get(1)); // store copied on setConfig
        }
    }

    // ---- AC-7: Outcome table & PARTIAL recovery ----

    @Test
    public void ac7_allWriteFailureOutcomesAndPartialRecovery() throws Exception {
        // Row 5: Create — setConfig throws before save, new ID not readable -> FAILED/WRITE_REJECTED, NO behaviourId
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("Fail Before",
                    pairs("NDA", "1"), "def a = 1", null, null))).path("planId").asText();
            f.sr.failSetConfigBeforeSave = true;
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("FAILED", res.path("status").asText());
            assertEquals("WRITE_REJECTED", res.path("errorCode").asText());
            assertFalse(res.has("behaviourId"));
            assertEquals(1, f.sr.setConfigCalls);
            assertEquals(0, f.sr.addMappingCalls);
            assertEquals(0, f.sr.deleteConfigCalls);
        }

        // Row 6: Update — setConfig throws before save, old state still visible -> UNKNOWN/WRITE_UNKNOWN (might be stale cache)
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            seedRichForeignBehaviour(f);
            String plan = f.previewScript(toJson(updateReq("foreign-1", null, "def a = 9", null, null))).path("planId").asText();
            f.sr.failSetConfigBeforeSave = true;
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("UNKNOWN", res.path("status").asText());
            assertEquals("WRITE_UNKNOWN", res.path("errorCode").asText());
            assertEquals("foreign-1", res.path("behaviourId").asText());
            assertEquals(1, f.sr.setConfigCalls);
            assertEquals(0, f.sr.deleteConfigCalls);
        }

        // Row 2: Create — setConfig throws AFTER save, new config readable -> PARTIAL/WRITE_INCOMPLETE with behaviourId & missingMappings
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("Fail After Save",
                    List.of(new String[]{"NDA", "1"}, new String[]{"OPS", "2"}), "def a = 1", null, null))).path("planId").asText();
            f.sr.failSetConfigAfterSave = true;
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("PARTIAL", res.path("status").asText());
            assertEquals("WRITE_INCOMPLETE", res.path("errorCode").asText());
            String createdId = res.path("behaviourId").asText();
            assertFalse(createdId.isEmpty());
            assertTrue(res.path("enabled").asBoolean());
            assertEquals(2, res.path("missingMappings").size());
            assertEquals(0, f.sr.addMappingCalls);

            // Complete PARTIAL via new preview by id + mappings!
            List<String[]> missing = new ArrayList<>();
            res.path("missingMappings").forEach(m -> missing.add(new String[]{m.path("project").asText(), m.path("issueType").asText()}));
            JsonNode recoverPrev = f.previewScript(toJson(updateReq(createdId, missing, null, null, null)));
            assertEquals("WOULD_UPDATE", recoverPrev.path("status").asText());
            int setConfigBeforeRecover = f.sr.setConfigCalls;
            JsonNode recoverRes = resultOf(f.applyScriptViaOperation(recoverPrev.path("planId").asText()));
            assertEquals("UPDATED", recoverRes.path("status").asText());
            assertEquals("Mappings-only recovery must not call setConfig", setConfigBeforeRecover, f.sr.setConfigCalls);
            assertEquals(2, f.sr.addMappingCalls);
        }

        // Row 3: Config confirmed, addMapping fails BEFORE mutating on 2nd project -> PARTIAL/WRITE_INCOMPLETE with remaining missingMappings
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("Fail 2nd Mapping",
                    List.of(new String[]{"NDA", "1"}, new String[]{"OPS", "2"}), "def a = 1", null, null))).path("planId").asText();
            f.sr.failAddMappingBeforeMutateCall = 2; // 1st project (NDA) succeeds, 2nd project (OPS) fails before mutate
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("PARTIAL", res.path("status").asText());
            assertEquals("WRITE_INCOMPLETE", res.path("errorCode").asText());
            assertEquals(1, res.path("missingMappings").size());
            assertEquals("OPS", res.at("/missingMappings/0/project").asText());
            assertEquals("2", res.at("/missingMappings/0/issueType").asText());
            assertEquals(0, f.sr.deleteConfigCalls);
            assertEquals(0, f.sr.deleteMappingCalls);
        }

        // Row 4: addMapping throws AFTER mutating cache so its pair is visible -> UNKNOWN/WRITE_UNKNOWN
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("Fail Mapping Cache",
                    pairs("NDA", "1"), "def a = 1", null, null))).path("planId").asText();
            f.sr.failAfterAddMappingCall = 1;
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("UNKNOWN", res.path("status").asText());
            assertEquals("WRITE_UNKNOWN", res.path("errorCode").asText());
            assertFalse(res.path("behaviourId").asText().isEmpty());
        }

        // Row 7: Readback fails after create setConfig -> UNKNOWN/WRITE_UNKNOWN WITH behaviourId
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("Unreadable After",
                    pairs("NDA", "1"), "def a = 1", null, null))).path("planId").asText();
            f.sr.afterSetConfig = () -> f.sr.failConfigReads = true;
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("UNKNOWN", res.path("status").asText());
            assertEquals("WRITE_UNKNOWN", res.path("errorCode").asText());
            assertFalse("UNKNOWN on create must still return behaviourId", res.path("behaviourId").asText().isEmpty());
            assertFalse(res.has("enabled"));
        }
    }

    // ---- AC-8: Control-managed Behaviour interaction ----

    @Test
    public void ac8_editingOrDisablingControlManagedBehaviourBlocksTypedToolAndUndo() throws Exception {
        for (boolean disableOnly : new boolean[]{false, true}) {
            try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
                // Create via typed configure_behaviour
                JsonNode typedPrev = f.preview(ndaCreateRequest("Managed Rule"));
                assertEquals("WOULD_CREATE", typedPrev.path("status").asText());
                JsonNode typedOp = f.applyViaOperation(typedPrev.path("planId").asText());
                String opId = typedOp.path("operationId").asText();
                String behId = resultOf(typedOp).path("id").asText();
                assertFalse(behId.isEmpty());

                // Preview with configure_behaviour_script shows CONTROL_MANAGED warning
                ObjectNode editReq = disableOnly
                        ? updateReq(behId, null, null, null, false)
                        : updateReq(behId, null, "def custom = 1", null, null);
                JsonNode scriptPrev = f.previewScript(toJson(editReq));
                assertEquals("WOULD_UPDATE", scriptPrev.path("status").asText());
                assertTrue("Expected CONTROL_MANAGED warning", kinds(scriptPrev.path("warnings")).contains("CONTROL_MANAGED"));

                JsonNode scriptRes = resultOf(f.applyScriptViaOperation(scriptPrev.path("planId").asText()));
                assertEquals("UPDATED", scriptRes.path("status").asText());

                // Now configure_behaviour refuses to update it (BLOCKED / OWNERSHIP)
                String typedUpdateReq = "{"
                        + "\"dryRun\":true,"
                        + "\"existing\":{\"id\":\"" + behId + "\"},"
                        + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                        + "\"rules\":[{"
                        + "  \"form\":\"CREATE\","
                        + "  \"target\":\"" + CF_NDA_TERM + "\","
                        + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                        + "  \"then\":{\"visible\":true,\"required\":true,\"default\":\"24 months\"},"
                        + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                        + "}]"
                        + "}";
                JsonNode blockedTyped = f.preview(typedUpdateReq);
                assertEquals("BLOCKED", blockedTyped.path("status").asText());
                assertTrue(kinds(blockedTyped.path("conflicts")).contains("OWNERSHIP"));

                // And undo of the original configure_behaviour operation refuses without writing!
                String snapshotBeforeUndo = f.sr.fullStoreSnapshot();
                int writesBeforeUndo = f.sr.writeCount;
                JsonNode rollbackPreview = JSON.valueToTree(
                        f.undo.journal.rollback("admin", opId, null, null, true, null));
                assertTrue("Undo preview must detect conflict after external edit: " + rollbackPreview,
                        rollbackPreview.path("conflicts").isArray() && !rollbackPreview.path("conflicts").isEmpty());
                String rollbackPlanId = rollbackPreview.path("planId").asText();
                assertFalse(rollbackPlanId.isEmpty());
                JsonNode rollbackApply = JSON.valueToTree(
                        f.undo.journal.rollback("admin", null, null, null, false, rollbackPlanId));
                assertEquals("Undo apply must be BLOCKED: " + rollbackApply,
                        "BLOCKED", rollbackApply.path("status").asText());
                assertEquals(writesBeforeUndo, f.sr.writeCount);
                assertEquals(snapshotBeforeUndo, f.sr.fullStoreSnapshot());
            }
        }
    }

    // ---- Review round 1 regression tests (R1–R5) ----

    @Test
    public void fix1_r1_existingInlineWithNullOrEmptyValidatorUpdatesAndPreservesValidator() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            ServerValidationField init = new ServerValidationField(inlineScript("def a = 1", Map.of()), null, null);
            init.setUuid("u-r1-init");
            FieldState field = fieldHandler("summary", "Summary", "u-r1-sum", false, false, false,
                    inlineScript("def b = 1", Map.of()));
            field.setValidator("");
            BehaviourEditState b = new BehaviourEditState("r1-beh", "NullEmptyValidator", false, init,
                    new ArrayList<>(List.of(field)));
            f.sr.add(b);
            f.sr.project(10L, null, new IssueType(1L, "r1-beh"));

            JsonNode prev = f.previewScript(toJson(updateReq("r1-beh", null,
                    "def a = 2", Map.of("summary", "def b = 2"), null)));
            assertEquals("WOULD_UPDATE", prev.path("status").asText());

            JsonNode res = resultOf(f.applyScriptViaOperation(prev.path("planId").asText()));
            assertEquals("UPDATED", res.path("status").asText());
            BehaviourEditState stored = f.sr.configurations.get("r1-beh");
            assertEquals("def a = 2", stored.getInit().getValidatorScript().getScript());
            assertNull("Existing null validator must stay null", stored.getInit().getValidator());
            assertEquals("def b = 2", stored.getFields().get(0).getValidatorScript().getScript());
            assertEquals("Existing empty validator must stay empty", "", stored.getFields().get(0).getValidator());
        }
    }

    @Test
    public void fix1_r2_concurrentForeignMappingAddedOrRemovedAfterSetConfigReturnsUnknown() throws Exception {
        // Subcase A: setConfig succeeds, concurrent foreign mapping added to target -> UNKNOWN
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            seedRichForeignBehaviour(f);
            String plan = f.previewScript(toJson(updateReq("foreign-1", null, "def a = 2", null, null))).path("planId").asText();
            f.sr.afterSetConfig = () -> f.sr.project(20L, null, new IssueType(2L, "foreign-1"));
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("UNKNOWN", res.path("status").asText());
            assertEquals("WRITE_UNKNOWN", res.path("errorCode").asText());
        }

        // Subcase B: setConfig succeeds, existing mapping removed from target -> UNKNOWN
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            seedRichForeignBehaviour(f);
            String plan = f.previewScript(toJson(updateReq("foreign-1", null, "def a = 2", null, null))).path("planId").asText();
            f.sr.afterSetConfig = () -> f.sr.mappings.getProjects().clear();
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("UNKNOWN", res.path("status").asText());
            assertEquals("WRITE_UNKNOWN", res.path("errorCode").asText());
        }

        // Subcase C: setConfig throws after save AND foreign mapping added -> UNKNOWN (not PARTIAL)
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            seedRichForeignBehaviour(f);
            String plan = f.previewScript(toJson(updateReq("foreign-1", null, "def a = 2", null, null))).path("planId").asText();
            f.sr.failSetConfigAfterSave = true;
            f.sr.afterSetConfig = () -> f.sr.project(20L, null, new IssueType(2L, "foreign-1"));
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("UNKNOWN", res.path("status").asText());
            assertEquals("WRITE_UNKNOWN", res.path("errorCode").asText());
        }

        // Subcase D: setConfig throws after save AND existing mapping removed -> UNKNOWN (not PARTIAL)
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            seedRichForeignBehaviour(f);
            String plan = f.previewScript(toJson(updateReq("foreign-1", null, "def a = 2", null, null))).path("planId").asText();
            f.sr.failSetConfigAfterSave = true;
            f.sr.afterSetConfig = () -> f.sr.mappings.getProjects().clear();
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("UNKNOWN", res.path("status").asText());
            assertEquals("WRITE_UNKNOWN", res.path("errorCode").asText());
        }

        // Subcase E: create with mapping, concurrent mapping added after setConfig -> UNKNOWN, addMapping not called
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("R2 Create",
                    pairs("NDA", "1"), "def a = 1", null, null))).path("planId").asText();
            f.sr.afterSetConfig = () -> {
                String newId = f.sr.configurations.keySet().iterator().next();
                f.sr.project(20L, null, new IssueType(2L, newId));
            };
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("UNKNOWN", res.path("status").asText());
            assertEquals("WRITE_UNKNOWN", res.path("errorCode").asText());
            assertEquals(0, f.sr.addMappingCalls);
        }
    }

    @Test
    public void fix1_r3_addMappingFirstProjectMutatesCacheAndThrowsIncludesSecondProjectInMissingMappings() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("R3 Two Projects",
                    pairs("NDA", "1", "OPS", "2"), "def a = 1", null, null))).path("planId").asText();
            f.sr.failAfterAddMappingCall = 1; // NDA mutates cache and throws; OPS is never called
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("UNKNOWN", res.path("status").asText());
            assertEquals("WRITE_UNKNOWN", res.path("errorCode").asText());
            assertEquals(1, f.sr.addMappingCalls);
            assertEquals(1, res.path("missingMappings").size());
            assertEquals("OPS", res.at("/missingMappings/0/project").asText());
            assertEquals("2", res.at("/missingMappings/0/issueType").asText());
        }
    }

    @Test
    public void fix1_r4_xmlEmptyStringsOnReadbackAfterWriteStillConfirmsCreated() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            f.sr.xmlEmptyStringsOnCopy = true;
            JsonNode prev = f.previewScript(toJson(createReq("R4 XML Empty",
                    pairs("NDA", "1"), "def a = 1", Map.of("summary", "def b = 2"), true)));
            assertEquals("WOULD_CREATE", prev.path("status").asText());
            JsonNode res = resultOf(f.applyScriptViaOperation(prev.path("planId").asText()));
            assertEquals("CREATED", res.path("status").asText());
            String id = res.path("behaviourId").asText();
            BehaviourEditState stored = f.sr.configurations.get(id);
            assertEquals("", stored.getDescription());
            assertEquals("", stored.getGuideWorkflow());
            assertEquals("", stored.getFields().get(0).getName());
            assertEquals("", stored.getFields().get(0).getValidatorMethod());
        }
    }

    @Test
    public void fix1_r5_postWriteForeignModificationReturnsUnknownAndMetadataOrNameCollisionStalesPreview() throws Exception {
        // 1. setConfig succeeds, but readback state was modified by another administrator -> UNKNOWN
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            seedRichForeignBehaviour(f);
            String plan = f.previewScript(toJson(updateReq("foreign-1", null, "def a = 2", null, null))).path("planId").asText();
            f.sr.afterSetConfig = () -> f.sr.configurations.get("foreign-1").setDescription("Edited concurrently");
            JsonNode res = resultOf(f.applyScriptViaOperation(plan));
            assertEquals("UNKNOWN", res.path("status").asText());
            assertEquals("WRITE_UNKNOWN", res.path("errorCode").asText());
        }

        // 2. Project name changed between preview and apply -> PREVIEW_STALE, 0 writes
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("R5 ProjRename",
                    pairs("NDA", "1"), "def a = 1", null, null))).path("planId").asText();
            f.renameProject(10L, "NDA Renamed");
            assertStale(f.applyScriptViaOperation(plan));
            assertEquals(0, f.sr.writeCount);
        }

        // 3. Issue type name changed between preview and apply -> PREVIEW_STALE, 0 writes
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("R5 TypeRename",
                    pairs("NDA", "1"), "def a = 1", null, null))).path("planId").asText();
            f.renameIssueType("1", "Contract Renamed");
            assertStale(f.applyScriptViaOperation(plan));
            assertEquals(0, f.sr.writeCount);
        }

        // 4. SR version changed between preview and apply -> PREVIEW_STALE, 0 writes
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("R5 SrVersion",
                    pairs("NDA", "1"), "def a = 1", null, null))).path("planId").asText();
            f.sr.version = "9.46.1";
            assertStale(f.applyScriptViaOperation(plan));
            assertEquals(0, f.sr.writeCount);
        }

        // 5. Same-name Behaviour appeared between create preview and apply -> PREVIEW_STALE, 0 writes
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String plan = f.previewScript(toJson(createReq("R5 Race Name",
                    pairs("NDA", "1"), "def a = 1", null, null))).path("planId").asText();
            f.sr.add(new BehaviourEditState("foreign-race", "  r5 race name ", false, null, new ArrayList<>()));
            assertStale(f.applyScriptViaOperation(plan));
            assertEquals(0, f.sr.writeCount);
        }
    }

    private static JsonNode findByKind(JsonNode array, String kind) {
        for (JsonNode item : array) {
            if (kind.equals(item.path("kind").asText())) return item;
        }
        fail("No item with kind " + kind + " in " + array);
        return null;
    }
}
