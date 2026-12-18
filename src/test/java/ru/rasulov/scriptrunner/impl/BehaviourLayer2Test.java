package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.api.exception.ServiceException;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.BehaviourEditState;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.IssueType;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.ScriptConfiguration;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.ServerValidationField;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static ru.rasulov.scriptrunner.impl.BehaviourConfigurationFixture.*;
import static ru.rasulov.scriptrunner.impl.BehaviourFixture.*;

/**
 * Direct Layer 2 verification of BehaviourConfigurationPlanner and BehaviourConfigurationService
 * (without Layer 3 MCP tool publication). Covers validation, diff/scope, conflicts, ownership,
 * 1 vs 105 read-scaling, PREVIEW_STALE drift, mid-write recovery, and ChangeJournal/undo integration.
 */
public class BehaviourLayer2Test {

    private static BehaviourConfigurationService newService(BehaviourConfigurationFixture f) {
        return new BehaviourConfigurationService(
                f.undo.guard, f.sr.plugins, f.projects, f.constants, f.issueTypeSchemes,
                f.fields, f.customFields, f.fieldLayouts, f.options, f.roles,
                f.undo.locks, f.executor, f.codec, f.undo.journal);
    }

    private static JsonNode call(BehaviourConfigurationService service, String json) throws Exception {
        Map<String, Object> result = service.configure(BehaviourFixture.JSON.readTree(json));
        return BehaviourFixture.JSON.valueToTree(result);
    }

    private static JsonNode apply(BehaviourConfigurationService service, String planId) throws Exception {
        return call(service, "{\"dryRun\":false,\"planId\":\"" + planId + "\"}");
    }

    @Test
    public void layer2_guardValidationWriteShapeVersionsAndSafeErrors() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            BehaviourConfigurationService service = newService(f);

            // Non-admin rejected before any SR read
            f.denyAdministrator();
            try {
                call(service, ndaCreateRequest("Blocked NonAdmin"));
                fail("Expected AccessException");
            } catch (AccessException expected) {
                assertFalse(expected.getMessage().isBlank());
            }
            assertEquals(0, f.sr.configReads);
            assertEquals(0, f.sr.mappingReads);
            f.allowAdministrator();

            // Invalid requests rejected before write
            List<String> invalid = List.of(
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},\"script\":\"println 1\","
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},\"existing\":{\"id\":\"b1\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\",\"extra\":true}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"*\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true,\"required\":true},\"otherwise\":{\"visible\":false}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":false,\"required\":true},\"otherwise\":{\"visible\":true,\"required\":false}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_AMOUNT + "\","
                            + "\"when\":[{\"kind\":\"STATUS\",\"id\":\"" + STATUS_APPROVED + "\"}],"
                            + "\"then\":{\"readOnly\":true},\"otherwise\":{\"readOnly\":false}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_MULTI + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"default\":\"x\"},\"otherwise\":{\"default\":null}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_CONTRACT_TYPE + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"default\":\"2002\"},\"otherwise\":{\"default\":null}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                            + "\"mappings\":[{\"project\":\"OPS\",\"issueType\":\"2\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_ONLY + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"99999\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":["
                            + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}},"
                            + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_TRIGGER_2 + "\",\"equals\":\"YES\"}],"
                            + "\"then\":{\"visible\":false},\"otherwise\":{\"visible\":true}}]}"
            );
            for (String bad : invalid) {
                try {
                    call(service, bad);
                    fail("Expected InvalidRequestException for: " + bad);
                } catch (InvalidRequestException expected) {
                    assertFalse(expected.getMessage().isBlank());
                }
            }

            // Missing write method fails even on empty catalog
            f.sr.missingWriteMethod = true;
            try {
                call(service, ndaCreateRequest("NoWrite"));
                fail("Expected ServiceException when write method missing");
            } catch (ServiceException expected) {
                assertFalse(expected.getMessage().contains(PRIVATE_MARKER));
            }
            f.sr.missingWriteMethod = false;

            // Compatible non-9.46.x version -> verifiedFormat=false + warning
            f.sr.version = "9.47.0";
            JsonNode otherVer = call(service, ndaCreateRequest("Version 9.47"));
            assertEquals("WOULD_CREATE", otherVer.path("status").asText());
            assertEquals("9.47.0", otherVer.path("scriptRunnerVersion").asText());
            assertFalse(otherVer.path("verifiedFormat").asBoolean());
            assertFalse(otherVer.path("warnings").isEmpty());
            f.sr.version = "9.46.0";

            // Disabled SR and failing mapping read -> safe ServiceException without secret leak
            f.sr.enabled = false;
            try {
                call(service, ndaCreateRequest("Disabled"));
                fail("Expected ServiceException when SR disabled");
            } catch (ServiceException expected) {
                assertFalse(expected.getMessage().contains(PRIVATE_MARKER));
            }
            f.sr.enabled = true;

            f.sr.failMappings = true;
            try {
                call(service, ndaCreateRequest("FailMappings"));
                fail("Expected ServiceException on SR read failure");
            } catch (ServiceException expected) {
                assertFalse(expected.getMessage().contains(PRIVATE_MARKER));
            }
            f.sr.failMappings = false;
            assertEquals(0, f.sr.writeCount);
        }
    }

    @Test
    public void layer2_createUpdateDiffScopeUnchangedAndActorIsolation() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            BehaviourConfigurationService service = newService(f);

            JsonNode createPreview = call(service, ndaCreateRequest("NDA Rules"));
            assertEquals("WOULD_CREATE", createPreview.path("status").asText());
            assertTrue(createPreview.path("dryRun").asBoolean());
            assertTrue(createPreview.path("id").isMissingNode() || createPreview.path("id").isNull());
            assertTrue(createPreview.path("before").isMissingNode() || createPreview.path("before").isNull());
            assertEquals("NDA Rules", createPreview.at("/after/name").asText());
            assertTrue(createPreview.path("planExpiresAt").asLong() > 0L);
            assertEquals(0, f.sr.writeCount);

            JsonNode created = apply(service, createPreview.path("planId").asText());
            assertEquals("CREATED", created.path("status").asText());
            String id = created.path("id").asText();
            assertFalse(id.isEmpty());
            assertEquals(1, f.sr.configurations.size());

            // Repeating identical create -> UNCHANGED, no planId
            JsonNode unchanged = call(service, ndaCreateRequest("NDA Rules"));
            assertEquals("UNCHANGED", unchanged.path("status").asText());
            assertTrue(unchanged.path("planId").isMissingNode() || unchanged.path("planId").isNull());

            // Update preview changing mapping from NDA:1 to OPS:2
            String updateReq = "{"
                    + "\"dryRun\":true,"
                    + "\"existing\":{\"id\":\"" + id + "\"},"
                    + "\"mappings\":[{\"project\":\"OPS\",\"issueType\":\"2\"}],"
                    + "\"rules\":[{"
                    + "  \"form\":\"CREATE\","
                    + "  \"target\":\"" + CF_NDA_TERM + "\","
                    + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2002\"}],"
                    + "  \"then\":{\"visible\":true,\"required\":false,\"default\":\"6 months\"},"
                    + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                    + "}]"
                    + "}";
            int writesBefore = f.sr.writeCount;
            JsonNode updatePreview = call(service, updateReq);
            assertEquals("WOULD_UPDATE", updatePreview.path("status").asText());
            assertEquals(writesBefore, f.sr.writeCount);
            assertEquals(id, updatePreview.at("/before/id").asText());
            assertEquals("NDA Rules", updatePreview.at("/before/name").asText());
            assertTrue(updatePreview.path("diff").toString().contains("OPS"));
            assertTrue(updatePreview.path("diff").toString().contains("NDA"));
            assertTrue(updatePreview.path("scope").toString().contains("NDA"));
            assertTrue(updatePreview.path("scope").toString().contains("OPS"));
            assertTrue(updatePreview.path("scope").toString().contains(CF_NDA_TERM));
            assertTrue(updatePreview.path("scope").toString().contains(CF_CONTRACT_TYPE));

            // Different actor cannot apply
            String updatePlanId = updatePreview.path("planId").asText();
            f.asActor("other-admin");
            JsonNode foreignActor = apply(service, updatePlanId);
            assertEquals("PREVIEW_STALE", foreignActor.path("errorCode").asText());
            assertEquals(writesBefore, f.sr.writeCount);

            // Original actor applies update
            f.asActor("admin");
            JsonNode updated = apply(service, updatePlanId);
            assertEquals("UPDATED", updated.path("status").asText());
            assertEquals(id, updated.path("id").asText());
            assertEquals(1, f.sr.configurations.size());
        }
    }

    @Test
    public void layer2_conflictsOwnershipAndOpaqueWarnings() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            BehaviourConfigurationService service = newService(f);

            // 1. Field config hidden target / hidden control / required weakened
            f.setFieldLayoutFlag(10L, "1", CF_NDA_TERM, true, false);
            JsonNode hiddenTarget = call(service, ndaCreateRequest("Hidden Target"));
            assertEquals("BLOCKED", hiddenTarget.path("status").asText());
            assertTrue(hiddenTarget.path("planId").isMissingNode());
            assertTrue(hiddenTarget.path("conflicts").toString().contains(CF_NDA_TERM));
            f.clearFieldLayoutFlag(10L, "1", CF_NDA_TERM);

            f.setFieldLayoutFlag(10L, "1", CF_CONTRACT_TYPE, true, false);
            assertEquals("BLOCKED", call(service, ndaCreateRequest("Hidden Control")).path("status").asText());
            f.clearFieldLayoutFlag(10L, "1", CF_CONTRACT_TYPE);

            f.setFieldLayoutFlag(10L, "1", CF_NDA_TERM, false, true);
            assertEquals("BLOCKED", call(service, ndaCreateRequest("Required Target")).path("status").asText());
            f.clearFieldLayoutFlag(10L, "1", CF_NDA_TERM);

            // 2. Disabled neighbour does NOT block
            f.sr.add(new BehaviourEditState("disabled-nb", "Disabled", true, null, List.of(field(CF_NDA_TERM))))
                    .project(10L, null, new IssueType(1L, "disabled-nb"));
            assertEquals("WOULD_CREATE", call(service, ndaCreateRequest("With Disabled")).path("status").asText());

            // 3. 12th wildcard neighbour STILL blocks (no 10-ID cap)
            for (int i = 1; i <= 11; i++) {
                String id = String.format("nb-%02d", i);
                f.sr.add(behaviour(id, field("summary"))).project(10L, null, new IssueType(1L, id));
            }
            f.sr.add(behaviour("zz-12th-wild", field(CF_NDA_TERM))).project(10L, "zz-12th-wild");
            JsonNode many = call(service, ndaCreateRequest("Many"));
            assertEquals("BLOCKED", many.path("status").asText());
            assertTrue(many.path("conflicts").toString().contains("zz-12th-wild"));

            // 4. Opaque overlapping script warns without blocking
            f.sr.configurations.remove("zz-12th-wild");
            f.sr.mappings.getProjects().removeIf(p -> "zz-12th-wild".equals(p.getConfiguration()));
            f.sr.add(new BehaviourEditState("opaque-nb", "Opaque Script", false,
                    new ServerValidationField(new ScriptConfiguration("getFieldById('summary').setReadOnly(true)", null, false)),
                    List.of(field("summary"))))
                    .project(10L, null, new IssueType(1L, "opaque-nb"));
            JsonNode withOpaque = call(service, ndaCreateRequest("With Opaque"));
            assertEquals("WOULD_CREATE", withOpaque.path("status").asText());
            assertTrue(withOpaque.path("warnings").toString().contains("opaque-nb"));

            // 5. Foreign behaviours and case-insensitive name collision blocked without secret leak
            f.sr.add(new BehaviourEditState("fake-marker", "Fake", false,
                    new ServerValidationField(new ScriptConfiguration(
                            "// CONTROL-MANAGED v1\nprintln '" + PRIVATE_MARKER + "'", null, false)),
                    List.of(field(CF_NDA_TERM))))
                    .project(10L, null, new IssueType(1L, "fake-marker"));
            f.sr.add(new BehaviourEditState("file-beh", "File", false,
                    new ServerValidationField(new ScriptConfiguration(null, "scripts/a.groovy", false)),
                    List.of(field(CF_NDA_TERM))))
                    .project(10L, null, new IssueType(1L, "file-beh"));
            f.sr.add(new BehaviourEditState("secure-beh", "Secure", false,
                    new ServerValidationField(new ScriptConfiguration("secret " + PRIVATE_MARKER, null, true)),
                    List.of(field(CF_NDA_TERM))))
                    .project(10L, null, new IssueType(1L, "secure-beh"));
            for (String fid : List.of("fake-marker", "file-beh", "secure-beh")) {
                String req = "{\"dryRun\":true,\"existing\":{\"id\":\"" + fid + "\"},"
                        + "\"mappings\":[{\"project\":\"OPS\",\"issueType\":\"2\"}],"
                        + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                        + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                        + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}";
                JsonNode blocked = call(service, req);
                assertEquals("BLOCKED", blocked.path("status").asText());
                assertTrue(blocked.path("planId").isMissingNode());
                assertFalse(blocked.toString().contains(PRIVATE_MARKER));
            }
            assertEquals("BLOCKED", call(service, ndaCreateRequest("opaque script")).path("status").asText());

            // 6. Tampered managed behaviour blocked on update
            f.sr.configurations.clear();
            f.sr.mappings.getProjects().clear();
            JsonNode created = apply(service, call(service, ndaCreateRequest("Tamper")).path("planId").asText());
            String mid = created.path("id").asText();
            f.sr.configurations.get(mid).getInit().getValidatorScript()
                    .setScript(f.sr.configurations.get(mid).getInit().getValidatorScript().getScript() + "\n// edited");
            String upd = "{\"dryRun\":true,\"existing\":{\"id\":\"" + mid + "\"},"
                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                    + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                    + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                    + "\"then\":{\"visible\":true,\"required\":true,\"default\":\"18 months\"},"
                    + "\"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}}]}";
            assertEquals("BLOCKED", call(service, upd).path("status").asText());
        }
    }

    @Test
    public void layer2_catalogScaleConstantBulkReads() throws Exception {
        int[] c1 = measureScale(1);
        int[] c105 = measureScale(105);
        assertEquals(1, c1[0]);
        assertEquals(1, c1[1]);
        assertEquals(0, c1[2]);
        assertEquals(1, c105[0]);
        assertEquals(1, c105[1]);
        assertEquals(0, c105[2]);
        assertEquals(c1[3], c105[3]);
        assertEquals(c1[4], c105[4]);
        assertEquals(0, c1[5]);
        assertEquals(0, c105[5]);
        assertTrue(c105[3] <= 2);
        assertTrue(c105[4] <= 2);
    }

    private int[] measureScale(int count) throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            BehaviourConfigurationService service = newService(f);
            for (int i = 0; i < count; i++) {
                String id = String.format("other-%03d", i);
                f.sr.add(behaviour(id, field("summary"))).project(30L, null, new IssueType(2L, id));
            }
            f.resetReadCounters();
            JsonNode preview = call(service, ndaCreateRequest("Scale " + count));
            assertEquals("WOULD_CREATE", preview.path("status").asText());
            int pCfg = f.sr.configReads;
            int pMap = f.sr.mappingReads;
            int pPt = f.sr.pointReads;

            f.resetReadCounters();
            JsonNode applied = apply(service, preview.path("planId").asText());
            assertEquals("CREATED", applied.path("status").asText());
            return new int[]{pCfg, pMap, pPt, f.sr.configReads, f.sr.mappingReads, f.sr.pointReads};
        }
    }

    @Test
    public void layer2_driftStaleIrrelevantControlAndMidWriteRollback() throws Exception {
        // 5 drift causes -> PREVIEW_STALE with zero writes
        assertDrift(f -> {
            BehaviourConfigurationService s = newService(f);
            String id = apply(s, call(s, ndaCreateRequest("Base")).path("planId").asText()).path("id").asText();
            String planId = previewUpdate(s, id);
            f.sr.project(30L, null, new IssueType(2L, id));
            return planId;
        });
        assertDrift(f -> {
            BehaviourConfigurationService s = newService(f);
            String id = apply(s, call(s, ndaCreateRequest("Base")).path("planId").asText()).path("id").asText();
            String planId = previewUpdate(s, id);
            f.sr.configurations.get(id).getInit().getValidatorScript().setScript("// mutated");
            return planId;
        });
        assertDrift(f -> {
            BehaviourConfigurationService s = newService(f);
            String planId = call(s, ndaCreateRequest("FC")).path("planId").asText();
            f.setFieldLayoutFlag(10L, "1", CF_NDA_TERM, false, true);
            return planId;
        });
        assertDrift(f -> {
            BehaviourConfigurationService s = newService(f);
            String planId = call(s, ndaCreateRequest("Nb")).path("planId").asText();
            f.sr.add(behaviour("late", field(CF_NDA_TERM))).project(10L, null, new IssueType(1L, "late"));
            return planId;
        });
        assertDrift(f -> {
            BehaviourConfigurationService s = newService(f);
            String planId = call(s, ndaCreateRequest("Ver")).path("planId").asText();
            f.sr.version = "9.47.0";
            return planId;
        });

        // Irrelevant OTHER project edit does NOT trigger PREVIEW_STALE
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            BehaviourConfigurationService s = newService(f);
            String planId = call(s, ndaCreateRequest("Control")).path("planId").asText();
            f.sr.add(behaviour("other", field("summary"))).project(30L, null, new IssueType(2L, "other"));
            assertEquals("CREATED", apply(s, planId).path("status").asText());
        }

        // Disabled SR before apply & mid-write rollback on create & update + undo conflict
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            BehaviourConfigurationService s = newService(f);
            String emptyStore = f.sr.storeSnapshot();

            // Disabled before apply -> zero writes
            String p1 = call(s, ndaCreateRequest("BeforeDisable")).path("planId").asText();
            f.sr.enabled = false;
            JsonNode r1 = apply(s, p1);
            assertEquals("FAILED", r1.path("status").asText());
            assertEquals("PREVIEW_STALE", r1.path("errorCode").asText());
            assertEquals(0, f.sr.writeCount);
            assertEquals(emptyStore, f.sr.storeSnapshot());
            f.sr.enabled = true;

            // Disabled mid-write on create -> FAILED + store restored
            String p2 = call(s, ndaCreateRequest("MidCreate")).path("planId").asText();
            f.sr.disableAfterConfigWrite = true;
            JsonNode r2 = apply(s, p2);
            assertEquals("FAILED", r2.path("status").asText());
            assertFalse(r2.toString().contains(PRIVATE_MARKER));
            assertEquals(emptyStore, f.sr.storeSnapshot());
            f.sr.enabled = true;

            // Disabled mid-write on update -> FAILED + pre-update store restored + foreign untouched
            f.sr.add(behaviour("foreign-1", field("summary"))).project(20L, null, new IssueType(3L, "foreign-1"));
            JsonNode created = apply(s, call(s, ndaCreateRequest("Managed")).path("planId").asText());
            String mid = created.path("id").asText();
            String beforeUpdate = f.sr.storeSnapshot();

            String p3 = previewUpdate(s, mid);
            f.sr.disableAfterConfigWrite = true;
            JsonNode r3 = apply(s, p3);
            assertEquals("FAILED", r3.path("status").asText());
            assertEquals(beforeUpdate, f.sr.storeSnapshot());
            f.sr.enabled = true;

            // Undo conflict after external edit
            f.sr.configurations.get(mid).setName("Externally Edited");
            List<Map<String, Object>> sessions = f.undo.journal.listSessions("admin");
            assertFalse(sessions.isEmpty());
            String sessionId = sessions.get(0).get("sessionId").toString();
            Map<String, Object> rollbackPreview = f.undo.journal.rollback("admin", null, null, sessionId, true, null);
            assertTrue("Expected conflict on undo preview: " + rollbackPreview,
                    rollbackPreview.toString().toLowerCase().contains("conflict"));
            assertEquals("Externally Edited", f.sr.configurations.get(mid).getName());
        }
    }

    @FunctionalInterface
    private interface DriftSetup {
        String run(BehaviourConfigurationFixture f) throws Exception;
    }

    private static void assertDrift(DriftSetup setup) throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            BehaviourConfigurationService s = newService(f);
            String planId = setup.run(f);
            int writesBefore = f.sr.writeCount;
            String storeBefore = f.sr.storeSnapshot();
            JsonNode res = apply(s, planId);
            assertEquals("PREVIEW_STALE", res.path("errorCode").asText());
            assertEquals(writesBefore, f.sr.writeCount);
            assertEquals(storeBefore, f.sr.storeSnapshot());
        }
    }

    private static String previewUpdate(BehaviourConfigurationService s, String id) throws Exception {
        String req = "{\"dryRun\":true,\"existing\":{\"id\":\"" + id + "\"},"
                + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                + "\"then\":{\"visible\":true,\"required\":true,\"default\":\"18 months\"},"
                + "\"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}}]}";
        JsonNode p = call(s, req);
        assertEquals("WOULD_UPDATE", p.path("status").asText());
        return p.path("planId").asText();
    }
}
