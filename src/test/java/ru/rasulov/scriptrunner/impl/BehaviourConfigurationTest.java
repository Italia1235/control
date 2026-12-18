package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.Assert.*;
import static ru.rasulov.scriptrunner.impl.BehaviourConfigurationFixture.*;
import static ru.rasulov.scriptrunner.impl.BehaviourFixture.*;

/**
 * Planning, diff/scope accuracy, conflict detection, ownership enforcement, 100+ catalog scaling,
 * and PREVIEW_STALE drift tests for configure_behaviour (AC-10, AC-12).
 */
public class BehaviourConfigurationTest {

    @Test
    public void ac10_previewShowsExactDiffAndScopeForCreateAndUpdateWithoutWriting() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            JsonNode createPreview = f.preview(ndaCreateRequest("NDA Rules"));
            assertEquals("WOULD_CREATE", createPreview.path("status").asText());
            assertTrue(createPreview.path("before").isNull() || createPreview.path("before").isMissingNode());
            assertEquals("NDA Rules", createPreview.at("/after/name").asText());
            assertTrue("diff must be present", createPreview.path("diff").isObject());
            assertTrue("scope must be present", createPreview.path("scope").isObject());
            assertEquals(0, f.sr.writeCount);

            // Apply creation, then preview an update adding OPS:2, keeping NDA:2, removing NDA:1
            JsonNode created = f.applyViaOperation(createPreview.path("planId").asText());
            assertEquals("CREATED", created.path("result").path("status").asText());
            String id = created.path("result").path("id").asText();
            int writesBeforeUpdatePreview = f.sr.writeCount;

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
            JsonNode updatePreview = f.preview(updateReq);
            assertEquals("WOULD_UPDATE", updatePreview.path("status").asText());
            assertEquals("Preview must not write", writesBeforeUpdatePreview, f.sr.writeCount);
            assertEquals(id, updatePreview.at("/before/id").asText());
            assertEquals("NDA Rules", updatePreview.at("/before/name").asText());
            assertTrue("diff must reflect added OPS:2 mapping: " + updatePreview.path("diff"),
                    updatePreview.path("diff").toString().contains("OPS"));
            assertTrue("diff must reflect removed NDA:1 mapping: " + updatePreview.path("diff"),
                    updatePreview.path("diff").toString().contains("NDA"));
            assertTrue("scope must list affected projects NDA and OPS: " + updatePreview.path("scope"),
                    updatePreview.path("scope").toString().contains("NDA")
                            && updatePreview.path("scope").toString().contains("OPS"));
            assertTrue("scope must include target and trigger fields: " + updatePreview.path("scope"),
                    updatePreview.path("scope").toString().contains(CF_NDA_TERM)
                            && updatePreview.path("scope").toString().contains(CF_CONTRACT_TYPE));
        }
    }

    @Test
    public void ac10_blocksFieldConfigurationAndBehaviourConflictsAndForeignOrTamperedBehaviours() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            // 1. Field Configuration: hidden target blocks
            f.setFieldLayoutFlag(10L, "1", CF_NDA_TERM, true, false);
            JsonNode hiddenTarget = f.preview(ndaCreateRequest("Hidden Target"));
            assertEquals("BLOCKED", hiddenTarget.path("status").asText());
            assertTrue(hiddenTarget.path("planId").isMissingNode() || hiddenTarget.path("planId").isNull());
            assertTrue("Conflict must identify field & hidden reason: " + hiddenTarget,
                    hiddenTarget.path("conflicts").isArray() && !hiddenTarget.path("conflicts").isEmpty()
                            && hiddenTarget.path("conflicts").toString().contains(CF_NDA_TERM));
            f.clearFieldLayoutFlag(10L, "1", CF_NDA_TERM);

            // 2. Field Configuration: hidden controlling field blocks
            f.setFieldLayoutFlag(10L, "1", CF_CONTRACT_TYPE, true, false);
            JsonNode hiddenControl = f.preview(ndaCreateRequest("Hidden Control"));
            assertEquals("BLOCKED", hiddenControl.path("status").asText());
            assertTrue(hiddenControl.path("planId").isMissingNode() || hiddenControl.path("planId").isNull());
            f.clearFieldLayoutFlag(10L, "1", CF_CONTRACT_TYPE);

            // 3. Field Configuration: required target cannot be hidden / made optional
            f.setFieldLayoutFlag(10L, "1", CF_NDA_TERM, false, true);
            JsonNode reqConflict = f.preview(ndaCreateRequest("Required Conflict"));
            assertEquals("BLOCKED", reqConflict.path("status").asText());
            assertTrue(reqConflict.path("planId").isMissingNode() || reqConflict.path("planId").isNull());
            f.clearFieldLayoutFlag(10L, "1", CF_NDA_TERM);

            // 4. Disabled neighbour on same target does NOT block
            f.sr.add(new BehaviourEditState("disabled-nb", "Disabled Neighbour", true, null, List.of(field(CF_NDA_TERM))))
                    .project(10L, null, new IssueType(1L, "disabled-nb"));
            JsonNode withDisabled = f.preview(ndaCreateRequest("With Disabled Neighbour"));
            assertEquals("WOULD_CREATE", withDisabled.path("status").asText());
            assertFalse(withDisabled.path("planId").asText().isEmpty());

            // 5. >10 active neighbours (12th targets CF_NDA_TERM via wildcard) STILL blocks (no cap at 10!)
            for (int i = 1; i <= 11; i++) {
                String id = String.format("nb-%02d", i);
                f.sr.add(behaviour(id, field("summary"))).project(10L, null, new IssueType(1L, id));
            }
            f.sr.add(behaviour("zz-12th-wild", field(CF_NDA_TERM)))
                    .project(10L, "zz-12th-wild");
            JsonNode manyNeighbours = f.preview(ndaCreateRequest("Many Neighbours"));
            assertEquals("BLOCKED", manyNeighbours.path("status").asText());
            assertTrue(manyNeighbours.path("planId").isMissingNode() || manyNeighbours.path("planId").isNull());
            assertTrue("12th wildcard neighbour must appear in conflicts: " + manyNeighbours,
                    manyNeighbours.path("conflicts").toString().contains("zz-12th-wild"));

            // Remove the blocking 12th neighbour, add an active neighbour with opaque script on another field -> warning only
            f.sr.configurations.remove("zz-12th-wild");
            f.sr.mappings.getProjects().removeIf(p -> "zz-12th-wild".equals(p.getConfiguration()));
            f.sr.add(new BehaviourEditState("opaque-nb", "Opaque Script", false,
                    new ServerValidationField(new ScriptConfiguration("getFieldById('summary').setReadOnly(true)", null, false)),
                    List.of(field("summary"))))
                    .project(10L, null, new IssueType(1L, "opaque-nb"));
            JsonNode withOpaque = f.preview(ndaCreateRequest("With Opaque Warning"));
            assertEquals("WOULD_CREATE", withOpaque.path("status").asText());
            assertTrue("Expected warning for opaque overlapping script: " + withOpaque,
                    withOpaque.path("warnings").toString().contains("opaque-nb"));

            // 6. Foreign behaviour with fake marker comment, FILE script, UNKNOWN/secure script -> BLOCKED even on mapping-only change
            f.sr.add(new BehaviourEditState("fake-marker", "Fake", false,
                    new ServerValidationField(new ScriptConfiguration(
                            "// CONTROL-MANAGED v1\nprintln 'foreign secret " + PRIVATE_MARKER + "'", null, false)),
                    List.of(field(CF_NDA_TERM))))
                    .project(10L, null, new IssueType(1L, "fake-marker"));
            f.sr.add(new BehaviourEditState("file-beh", "File Based", false,
                    new ServerValidationField(new ScriptConfiguration(null, "scripts/contract.groovy", false)),
                    List.of(field(CF_NDA_TERM))))
                    .project(10L, null, new IssueType(1L, "file-beh"));
            f.sr.add(new BehaviourEditState("secure-beh", "Secure Based", false,
                    new ServerValidationField(new ScriptConfiguration("secret " + PRIVATE_MARKER, null, true)),
                    List.of(field(CF_NDA_TERM))))
                    .project(10L, null, new IssueType(1L, "secure-beh"));

            for (String foreignId : List.of("fake-marker", "file-beh", "secure-beh")) {
                String updateForeign = "{"
                        + "\"dryRun\":true,"
                        + "\"existing\":{\"id\":\"" + foreignId + "\"},"
                        + "\"mappings\":[{\"project\":\"OPS\",\"issueType\":\"2\"}],"
                        + "\"rules\":[{"
                        + "  \"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                        + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                        + "  \"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}"
                        + "}]"
                        + "}";
                JsonNode blocked = f.preview(updateForeign);
                assertEquals("Foreign behaviour " + foreignId + " must be BLOCKED",
                        "BLOCKED", blocked.path("status").asText());
                assertTrue(blocked.path("planId").isMissingNode() || blocked.path("planId").isNull());
                assertFalse("Blocked response must not leak foreign secret", blocked.toString().contains(PRIVATE_MARKER));
            }

            // 7. Create with same name (case-insensitive) as foreign behaviour -> BLOCKED, no duplicate
            JsonNode nameCollision = f.preview(ndaCreateRequest("opaque script"));
            assertEquals("BLOCKED", nameCollision.path("status").asText());
            assertTrue(nameCollision.path("planId").isMissingNode() || nameCollision.path("planId").isNull());

            // 8. Tampered managed behaviour (1 char modified in installed script) -> BLOCKED
            f.sr.configurations.clear();
            f.sr.mappings.getProjects().clear();
            JsonNode created = f.applyViaOperation(f.preview(ndaCreateRequest("Tamper Test")).path("planId").asText());
            assertEquals("CREATED", created.path("result").path("status").asText());
            String managedId = created.path("result").path("id").asText();
            BehaviourEditState stored = f.sr.configurations.get(managedId);
            assertNotNull(stored.getInit());
            assertNotNull(stored.getInit().getValidatorScript());
            stored.getInit().getValidatorScript().setScript(stored.getInit().getValidatorScript().getScript() + "\n// edited");

            String updateTampered = "{"
                    + "\"dryRun\":true,"
                    + "\"existing\":{\"id\":\"" + managedId + "\"},"
                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                    + "\"rules\":[{"
                    + "  \"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                    + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                    + "  \"then\":{\"visible\":true,\"required\":true,\"default\":\"18 months\"},"
                    + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                    + "}]"
                    + "}";
            JsonNode tampered = f.preview(updateTampered);
            assertEquals("Tampered managed behaviour must be BLOCKED", "BLOCKED", tampered.path("status").asText());
            assertTrue(tampered.path("planId").isMissingNode() || tampered.path("planId").isNull());
        }
    }

    @Test
    public void ac10_catalogScaleUsesOneBulkReadPairPerPreviewAndPerApplyRePreparation() throws Exception {
        int[] counts1 = measureReadsWithCatalogSize(1);
        int[] counts105 = measureReadsWithCatalogSize(105);

        // [0]=previewConfigReads, [1]=previewMappingReads, [2]=previewPointReads,
        // [3]=applyConfigReads,   [4]=applyMappingReads,   [5]=applyPointReads
        assertEquals("Preview must do 1 getAllConfigs at size 1", 1, counts1[0]);
        assertEquals("Preview must do 1 getMappings at size 1", 1, counts1[1]);
        assertEquals("Preview must do 0 point reads at size 1", 0, counts1[2]);

        assertEquals("Preview must do 1 getAllConfigs at size 105", 1, counts105[0]);
        assertEquals("Preview must do 1 getMappings at size 105", 1, counts105[1]);
        assertEquals("Preview must do 0 point reads at size 105", 0, counts105[2]);

        assertEquals("Apply config read count must be constant from 1 to 105 behaviours", counts1[3], counts105[3]);
        assertEquals("Apply mapping read count must be constant from 1 to 105 behaviours", counts1[4], counts105[4]);
        assertEquals("Apply must do 0 point reads at size 1", 0, counts1[5]);
        assertEquals("Apply must do 0 point reads at size 105", 0, counts105[5]);
        assertTrue("Apply must do at most 2 bulk config reads (re-prepare + post-write verify)", counts105[3] <= 2);
        assertTrue("Apply must do at most 2 bulk mapping reads (re-prepare + post-write verify)", counts105[4] <= 2);
    }

    private int[] measureReadsWithCatalogSize(int count) throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            for (int i = 0; i < count; i++) {
                String id = String.format("other-%03d", i);
                f.sr.add(behaviour(id, field("summary"))).project(30L, null, new IssueType(2L, id));
            }
            f.resetReadCounters();
            JsonNode preview = f.preview(ndaCreateRequest("Scale Rule " + count));
            assertEquals("WOULD_CREATE", preview.path("status").asText());
            int pCfg = f.sr.configReads;
            int pMap = f.sr.mappingReads;
            int pPt = f.sr.pointReads;

            f.resetReadCounters();
            JsonNode applied = f.applyViaOperation(preview.path("planId").asText());
            assertEquals("CREATED", applied.path("result").path("status").asText());
            return new int[]{pCfg, pMap, pPt, f.sr.configReads, f.sr.mappingReads, f.sr.pointReads};
        }
    }

    @Test
    public void ac12_meaningfulDriftTriggersPreviewStaleWithZeroWritesWhileIrrelevantEditStillApplies() throws Exception {
        // 1. Mapping changed on target behaviour after preview -> PREVIEW_STALE
        assertDriftTriggersStale(f -> {
            String targetId = createBaselineManagedBehaviour(f);
            String planId = previewUpdate(f, targetId);
            // Add an extra mapping on target behaviour (even in another pair)
            f.sr.project(30L, null, new IssueType(2L, targetId));
            return planId;
        });

        // 2. Script changed on target behaviour after preview -> PREVIEW_STALE
        assertDriftTriggersStale(f -> {
            String targetId = createBaselineManagedBehaviour(f);
            String planId = previewUpdate(f, targetId);
            f.sr.configurations.get(targetId).getInit().getValidatorScript().setScript("// mutated externally");
            return planId;
        });

        // 3. Effective Jira Field Configuration flag changed after preview -> PREVIEW_STALE
        assertDriftTriggersStale(f -> {
            String planId = f.preview(ndaCreateRequest("FC Drift")).path("planId").asText();
            f.setFieldLayoutFlag(10L, "1", CF_NDA_TERM, false, true);
            return planId;
        });

        // 4. Overlapping neighbour Behaviour added after preview -> PREVIEW_STALE
        assertDriftTriggersStale(f -> {
            String planId = f.preview(ndaCreateRequest("Neighbour Drift")).path("planId").asText();
            f.sr.add(behaviour("late-neighbour", field(CF_NDA_TERM))).project(10L, null, new IssueType(1L, "late-neighbour"));
            return planId;
        });

        // 5. ScriptRunner version changed after preview -> PREVIEW_STALE
        assertDriftTriggersStale(f -> {
            String planId = f.preview(ndaCreateRequest("Version Drift")).path("planId").asText();
            f.sr.version = "9.47.0";
            return planId;
        });

        // Control: Irrelevant change in OTHER project does NOT cause PREVIEW_STALE
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String planId = f.preview(ndaCreateRequest("Irrelevant Edit Control")).path("planId").asText();
            assertFalse(planId.isEmpty());
            f.sr.add(behaviour("unrelated-other", field("summary"))).project(30L, null, new IssueType(2L, "unrelated-other"));
            JsonNode op = f.applyViaOperation(planId);
            assertEquals("Irrelevant project edit must not trigger PREVIEW_STALE: " + op,
                    "CREATED", op.path("result").path("status").asText());
        }
    }

    @Test
    public void r4_externalDescriptionGuideWorkflowOrParametersBlocksBeforePreviewAndStalesBetweenPreviewAndApply()
            throws Exception {
        List<Map.Entry<String, Consumer<BehaviourEditState>>> mutations = List.of(
                Map.entry("description", cfg -> cfg.setDescription("External description " + PRIVATE_MARKER)),
                Map.entry("guideWorkflow", cfg -> cfg.setGuideWorkflow("Custom Workflow")),
                Map.entry("initParameters", cfg -> cfg.getInit().getValidatorScript()
                        .setParameters(Map.of("token", PRIVATE_MARKER))),
                Map.entry("fieldParameters", cfg -> cfg.getFields().get(0).getValidatorScript()
                        .setParameters(Map.of("secret", PRIVATE_MARKER)))
        );

        for (Map.Entry<String, Consumer<BehaviourEditState>> entry : mutations) {
            String label = entry.getKey();
            Consumer<BehaviourEditState> mutate = entry.getValue();

            // 1. External edit BEFORE preview -> BLOCKED, no planId, zero writes, store unchanged, no secret leak
            try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
                String targetId = createBaselineManagedBehaviour(f);
                BehaviourEditState raw = f.sr.configurations.get(targetId);
                assertNotNull(raw);
                mutate.accept(raw);
                int writesBefore = f.sr.writeCount;
                String storeBefore = f.sr.storeSnapshot();

                JsonNode blocked = f.preview(updateRequestJson(targetId));
                assertEquals("Expected BLOCKED before preview for " + label + ": " + blocked,
                        "BLOCKED", blocked.path("status").asText());
                assertTrue("Blocked preview must not issue planId for " + label,
                        blocked.path("planId").isMissingNode() || blocked.path("planId").isNull());
                assertTrue("Expected OWNERSHIP conflict for " + label + ": " + blocked,
                        blocked.path("conflicts").toString().contains("OWNERSHIP"));
                assertFalse("Must not leak PRIVATE_MARKER for " + label, blocked.toString().contains(PRIVATE_MARKER));
                assertEquals("Blocked preview must perform zero writes for " + label, writesBefore, f.sr.writeCount);
                assertEquals("Blocked preview must not alter SR store for " + label, storeBefore, f.sr.storeSnapshot());
            }

            // 2. External edit BETWEEN preview and apply -> PREVIEW_STALE, zero writes, external edit preserved
            assertDriftTriggersStale(f -> {
                String targetId = createBaselineManagedBehaviour(f);
                String planId = previewUpdate(f, targetId);
                BehaviourEditState raw = f.sr.configurations.get(targetId);
                assertNotNull(raw);
                mutate.accept(raw);
                return planId;
            });
        }
    }

    @Test
    public void r7_fingerprintDetectsNeighbourSecureScriptAndNonRoleConditionDriftWithoutLeakingDataAndRefusesUnverifiableState()
            throws Exception {
        final String secretV1 = "SECURE_BODY_V1_" + PRIVATE_MARKER;
        final String secretV2 = "SECURE_BODY_V2_" + PRIVATE_MARKER;
        final String groupSecretV1 = "GROUP_SECRET_V1_" + PRIVATE_MARKER;
        final String groupSecretV2 = "GROUP_SECRET_V2_" + PRIVATE_MARKER;

        // 1. Overlapping neighbour's secure=true script changes body while remaining UNKNOWN -> PREVIEW_STALE, no leak
        assertDriftTriggersStale(f -> {
            ScriptConfiguration secureScript = new ScriptConfiguration(secretV1, null, true);
            f.sr.add(new BehaviourEditState("sec-nb", "Secure Neighbour", false,
                    new ServerValidationField(secureScript), List.of(field("summary"))))
                    .project(10L, null, new IssueType(1L, "sec-nb"));
            JsonNode preview = f.preview(ndaCreateRequest("Secure Drift Test"));
            assertEquals("WOULD_CREATE", preview.path("status").asText());
            assertFalse("Preview must not leak secure script content", preview.toString().contains(secretV1));
            assertFalse("Preview must not leak PRIVATE_MARKER", preview.toString().contains(PRIVATE_MARKER));
            // Confirm get_behaviours with includeDetails=true also does not leak
            JsonNode read = f.readBehaviours("{\"includeDetails\":true}");
            assertFalse("get_behaviours must not leak secure script", read.toString().contains(secretV1));
            assertFalse("get_behaviours must not leak PRIVATE_MARKER", read.toString().contains(PRIVATE_MARKER));

            // Mutate only the secure script text (still secure=true, same parameters, same UNKNOWN classification)
            f.sr.configurations.get("sec-nb").getInit().getValidatorScript().setScript(secretV2);
            return preview.path("planId").asText();
        });

        // 2. Overlapping neighbour's legacy validator changes while remaining UNKNOWN -> PREVIEW_STALE
        assertDriftTriggersStale(f -> {
            f.sr.add(new BehaviourEditState("legacy-nb", "Legacy Neighbour", false,
                    new ServerValidationField(null, "legacy-validator-v1", null), List.of(field("summary"))))
                    .project(10L, null, new IssueType(1L, "legacy-nb"));
            JsonNode preview = f.preview(ndaCreateRequest("Legacy Drift Test"));
            assertEquals("WOULD_CREATE", preview.path("status").asText());
            f.sr.configurations.get("legacy-nb").getInit().setValidator("legacy-validator-v2");
            return preview.path("planId").asText();
        });

        // 3. Overlapping neighbour's non-role when condition value changes -> PREVIEW_STALE, no leak
        assertDriftTriggersStale(f -> {
            FieldState nbField = new FieldState("summary", false, false, false,
                    new ArrayList<>(List.of(new OtherCondition("group", groupSecretV1))),
                    new ArrayList<>(), null, null, null);
            f.sr.add(new BehaviourEditState("cond-when-nb", "When Cond Neighbour", false, null, List.of(nbField)))
                    .project(10L, null, new IssueType(1L, "cond-when-nb"));
            JsonNode preview = f.preview(ndaCreateRequest("When Condition Drift Test"));
            assertEquals("WOULD_CREATE", preview.path("status").asText());
            assertFalse("Preview must not leak condition value", preview.toString().contains(groupSecretV1));
            JsonNode read = f.readBehaviours("{\"includeDetails\":true}");
            assertFalse("get_behaviours must not leak non-role condition value", read.toString().contains(groupSecretV1));

            f.sr.configurations.get("cond-when-nb").getFields().get(0)
                    .setWhen(List.of(new OtherCondition("group", groupSecretV2)));
            return preview.path("planId").asText();
        });

        // 4. Overlapping neighbour's non-role except condition value changes -> PREVIEW_STALE
        assertDriftTriggersStale(f -> {
            FieldState nbField = new FieldState("summary", false, false, false,
                    new ArrayList<>(),
                    new ArrayList<>(List.of(new OtherCondition("workflow", "wf-v1"))), null, null, null);
            f.sr.add(new BehaviourEditState("cond-except-nb", "Except Cond Neighbour", false, null, List.of(nbField)))
                    .project(10L, null, new IssueType(1L, "cond-except-nb"));
            JsonNode preview = f.preview(ndaCreateRequest("Except Condition Drift Test"));
            assertEquals("WOULD_CREATE", preview.path("status").asText());
            f.sr.configurations.get("cond-except-nb").getFields().get(0)
                    .setExcept(List.of(new OtherCondition("workflow", "wf-v2")));
            return preview.path("planId").asText();
        });

        // 5. Unverifiable opaque condition value (Object without custom toString) on overlapping neighbour -> BLOCKED
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            Object opaqueValue = new Object();
            FieldState nbField = new FieldState("summary", false, false, false,
                    List.of(new OtherCondition("custom-opaque", opaqueValue)), List.of(), null, null, null);
            f.sr.add(new BehaviourEditState("unverif-cond", "Unverifiable Cond", false, null, List.of(nbField)))
                    .project(10L, null, new IssueType(1L, "unverif-cond"));
            JsonNode blocked = f.preview(ndaCreateRequest("Unverifiable Cond Test"));
            assertEquals("Expected BLOCKED for unverifiable condition value: " + blocked,
                    "BLOCKED", blocked.path("status").asText());
            assertTrue(blocked.path("planId").isMissingNode() || blocked.path("planId").isNull());
            assertTrue("Expected UNVERIFIABLE_STATE conflict: " + blocked,
                    blocked.path("conflicts").toString().contains("UNVERIFIABLE_STATE"));
            assertEquals(0, f.sr.writeCount);
        }

        // 5b. Two values with different significant state but the same overridden toString() are opaque: BLOCKED,
        // never treated as an equal (or verifiable) fingerprint.
        for (int state : new int[] {1, 2}) {
            try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
                FieldState nbField = new FieldState("summary", false, false, false,
                        List.of(new OtherCondition("custom-same-text", new SameTextValue(state))), List.of(),
                        null, null, null);
                f.sr.add(new BehaviourEditState("same-text", "Same Text Cond", false, null, List.of(nbField)))
                        .project(10L, null, new IssueType(1L, "same-text"));
                JsonNode blocked = f.preview(ndaCreateRequest("Same Text " + state));
                assertEquals("Opaque value with custom toString must block (state " + state + "): " + blocked,
                        "BLOCKED", blocked.path("status").asText());
                assertTrue(blocked.path("planId").isMissingNode() || blocked.path("planId").isNull());
                assertTrue(blocked.path("conflicts").toString().contains("UNVERIFIABLE_STATE"));
                assertEquals(0, f.sr.writeCount);
            }
        }

        // 5c. A BigDecimal/BigInteger subclass is not an exact numeric type: equal toString() with different
        // numeric state must be opaque (BLOCKED), never a verifiable fingerprint.
        for (Object subclassed : new Object[] {
                new java.math.BigDecimal("1.5") { @Override public String toString() { return "same"; } },
                new java.math.BigDecimal("2.5") { @Override public String toString() { return "same"; } },
                new java.math.BigInteger("1") { @Override public String toString() { return "same"; } },
                new java.math.BigInteger("2") { @Override public String toString() { return "same"; } }}) {
            try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
                FieldState nbField = new FieldState("summary", false, false, false,
                        List.of(new OtherCondition("custom-big", subclassed)), List.of(), null, null, null);
                f.sr.add(new BehaviourEditState("big-sub", "Big Subclass", false, null, List.of(nbField)))
                        .project(10L, null, new IssueType(1L, "big-sub"));
                JsonNode blocked = f.preview(ndaCreateRequest("Big Subclass"));
                assertEquals("Numeric subclass must block: " + blocked, "BLOCKED", blocked.path("status").asText());
                assertTrue(blocked.path("conflicts").toString().contains("UNVERIFIABLE_STATE"));
                assertEquals(0, f.sr.writeCount);
            }
        }

        // 5d. Control: exact BigDecimal stays verifiable
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            FieldState nbField = new FieldState("summary", false, false, false,
                    List.of(new OtherCondition("custom-big", new java.math.BigDecimal("1.5"))), List.of(),
                    null, null, null);
            f.sr.add(new BehaviourEditState("big-exact", "Big Exact", false, null, List.of(nbField)))
                    .project(10L, null, new IssueType(1L, "big-exact"));
            JsonNode exact = f.preview(ndaCreateRequest("Big Exact"));
            assertFalse(exact.toString(), exact.path("conflicts").toString().contains("UNVERIFIABLE_STATE"));
        }

        // 6. Unverifiable unknown ScriptConfiguration subclass on overlapping neighbour -> BLOCKED
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            ScriptConfiguration customSub = new ScriptConfiguration("hidden " + PRIVATE_MARKER, null, false) { };
            f.sr.add(new BehaviourEditState("unverif-script", "Unverifiable Script Subclass", false,
                    new ServerValidationField(customSub), List.of(field("summary"))))
                    .project(10L, null, new IssueType(1L, "unverif-script"));
            JsonNode blocked = f.preview(ndaCreateRequest("Unverifiable Script Test"));
            assertEquals("Expected BLOCKED for unverifiable script subclass: " + blocked,
                    "BLOCKED", blocked.path("status").asText());
            assertTrue(blocked.path("planId").isMissingNode() || blocked.path("planId").isNull());
            assertTrue("Expected UNVERIFIABLE_STATE conflict: " + blocked,
                    blocked.path("conflicts").toString().contains("UNVERIFIABLE_STATE"));
            assertFalse("Blocked response must not leak PRIVATE_MARKER", blocked.toString().contains(PRIVATE_MARKER));
            assertEquals(0, f.sr.writeCount);
        }

        // 7. Control: secure script / unverifiable condition on UNRELATED project (OTHER:2) does not block or stale
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            ScriptConfiguration unrelatedSecure = new ScriptConfiguration(secretV1, null, true);
            FieldState unrelatedField = new FieldState("summary", false, false, false,
                    List.of(new OtherCondition("custom-opaque", new Object())), List.of(), null, null, null);
            f.sr.add(new BehaviourEditState("unrelated-sec", "Unrelated Secure", false,
                    new ServerValidationField(unrelatedSecure), List.of(unrelatedField)))
                    .project(30L, null, new IssueType(2L, "unrelated-sec"));
            JsonNode preview = f.preview(ndaCreateRequest("Unrelated Secure Control"));
            assertEquals("WOULD_CREATE", preview.path("status").asText());
            unrelatedSecure.setScript(secretV2);
            JsonNode applied = f.applyViaOperation(preview.path("planId").asText());
            assertEquals("CREATED", applied.path("result").path("status").asText());
        }
    }

    /** Significant state is invisible in toString(): equal text for different values. */
    private static final class SameTextValue {
        @SuppressWarnings("unused")
        private final int state;

        SameTextValue(int state) { this.state = state; }

        @Override
        public String toString() { return "same-text"; }
    }

    @Test
    public void r10_denseMultiPairAndWildcardNeighbourOverlapsProduceExactFindingsWithoutQuadraticRescan()
            throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            // 1. 12 active warning neighbours with dense unrelated + overlapping mappings (tests >10 neighbours & dense overlaps)
            for (int i = 1; i <= 12; i++) {
                String id = String.format("dense-warn-%02d", i);
                f.sr.add(behaviour(id, field("summary")));
                // 30 unrelated pairs + overlapping NDA:1 and OPS:2
                for (int p = 100; p < 130; p++) {
                    f.sr.project(p, null, new IssueType(1L, id));
                }
                f.sr.project(10L, null, new IssueType(1L, id));
                f.sr.project(20L, null, new IssueType(2L, id));
            }
            // 2. Project wildcard + redundant exact pair on NDA (should report NDA:1 and NDA:2 without duplicates)
            f.sr.add(behaviour("nb-nda-wild", field("summary")))
                    .project(10L, "nb-nda-wild", new IssueType(1L, "nb-nda-wild"));
            // 3. Type wildcard (*, 2) targeting CF_NDA_TERM -> blocking conflict on NDA:2 and OPS:2
            f.sr.add(behaviour("nb-type2-conflict", field(CF_NDA_TERM)))
                    .project(-1L, null, new IssueType(2L, "nb-type2-conflict"));
            // 4. Global wildcard (*, *) warning neighbour -> overlaps all 4 requested pairs
            f.sr.add(behaviour("nb-global-warn", field("summary")))
                    .project(-1L, "nb-global-warn");
            // 5. Disabled and portal-only neighbours must not appear
            f.sr.add(new BehaviourEditState("nb-disabled", "Disabled", true, null, List.of(field(CF_NDA_TERM))))
                    .project(-1L, "nb-disabled");
            f.sr.add(behaviour("nb-portal", field(CF_NDA_TERM)))
                    .portal(10L, "nb-portal");

            String multiPairRequest = "{"
                    + "\"dryRun\":true,"
                    + "\"create\":{\"name\":\"Dense Overlap Multi-Pair\"},"
                    + "\"mappings\":["
                    + "  {\"project\":\"NDA\",\"issueType\":\"1\"},"
                    + "  {\"project\":\"NDA\",\"issueType\":\"2\"},"
                    + "  {\"project\":\"OPS\",\"issueType\":\"2\"},"
                    + "  {\"project\":\"OTHER\",\"issueType\":\"1\"}"
                    + "],"
                    + "\"rules\":[{"
                    + "  \"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                    + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                    + "  \"then\":{\"visible\":true,\"required\":true,\"default\":\"12 months\"},"
                    + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                    + "}]"
                    + "}";

            f.resetReadCounters();
            JsonNode preview = f.preview(multiPairRequest);
            assertEquals("BLOCKED", preview.path("status").asText());
            assertEquals(1, f.sr.configReads);
            assertEquals(1, f.sr.mappingReads);
            assertEquals(0, f.sr.pointReads);

            // Verify exact conflict overlappingMappings for nb-type2-conflict
            List<JsonNode> conflicts = preview.path("conflicts").valueStream().toList();
            assertEquals("Expected single blocking neighbour conflict: " + conflicts, 1, conflicts.size());
            assertEquals("nb-type2-conflict", conflicts.get(0).path("behaviourId").asText());
            assertEquals(List.of("NDA:2", "OPS:2"),
                    conflicts.get(0).path("overlappingMappings").valueStream().map(JsonNode::asText).toList());

            // Verify all 14 active non-conflicting overlapping neighbours appear in warnings with exact deduplicated pairs
            List<JsonNode> warnings = preview.path("warnings").valueStream().toList();
            assertEquals("Expected 14 overlapping neighbour warnings (12 dense + nda-wild + global): " + warnings,
                    14, warnings.size());
            Map<String, List<String>> pairsByWarningId = new java.util.LinkedHashMap<>();
            for (JsonNode w : warnings) {
                pairsByWarningId.put(w.path("behaviourId").asText(),
                        w.path("overlappingMappings").valueStream().map(JsonNode::asText).toList());
            }
            assertEquals(List.of("NDA:1", "OPS:2"), pairsByWarningId.get("dense-warn-01"));
            assertEquals(List.of("NDA:1", "OPS:2"), pairsByWarningId.get("dense-warn-12"));
            assertEquals(List.of("NDA:1", "NDA:2"), pairsByWarningId.get("nb-nda-wild"));
            assertEquals(List.of("NDA:1", "NDA:2", "OPS:2", "OTHER:1"), pairsByWarningId.get("nb-global-warn"));
            assertFalse(pairsByWarningId.containsKey("nb-disabled"));
            assertFalse(pairsByWarningId.containsKey("nb-portal"));
        }
    }

    private static String updateRequestJson(String id) {
        return "{"
                + "\"dryRun\":true,"
                + "\"existing\":{\"id\":\"" + id + "\"},"
                + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                + "\"rules\":[{"
                + "  \"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                + "  \"then\":{\"visible\":true,\"required\":true,\"default\":\"18 months\"},"
                + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                + "}]"
                + "}";
    }

    @FunctionalInterface
    private interface DriftScenario {
        String prepareAndDrift(BehaviourConfigurationFixture f) throws Exception;
    }

    private static void assertDriftTriggersStale(DriftScenario scenario) throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String planId = scenario.prepareAndDrift(f);
            assertFalse("Scenario must produce a planId before drift", planId.isEmpty());
            int writesBefore = f.sr.writeCount;
            String storeBefore = f.sr.storeSnapshot();

            JsonNode op = f.applyViaOperation(planId);
            assertEquals("Expected PREVIEW_STALE on drift: " + op,
                    "PREVIEW_STALE", op.path("result").path("errorCode").asText());
            assertEquals("Stale apply must perform zero writes", writesBefore, f.sr.writeCount);
            assertEquals("Stale apply must not change SR store", storeBefore, f.sr.storeSnapshot());
        }
    }

    private static String createBaselineManagedBehaviour(BehaviourConfigurationFixture f) throws Exception {
        JsonNode created = f.applyViaOperation(f.preview(ndaCreateRequest("Baseline Managed")).path("planId").asText());
        assertEquals("CREATED", created.path("result").path("status").asText());
        return created.path("result").path("id").asText();
    }

    private static String previewUpdate(BehaviourConfigurationFixture f, String id) throws Exception {
        String updateReq = "{"
                + "\"dryRun\":true,"
                + "\"existing\":{\"id\":\"" + id + "\"},"
                + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                + "\"rules\":[{"
                + "  \"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                + "  \"then\":{\"visible\":true,\"required\":true,\"default\":\"18 months\"},"
                + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                + "}]"
                + "}";
        JsonNode preview = f.preview(updateReq);
        assertEquals("WOULD_UPDATE", preview.path("status").asText());
        return preview.path("planId").asText();
    }
}
