package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.junit.Assert.*;
import static ru.rasulov.scriptrunner.impl.BehaviourConfigurationFixture.*;
import static ru.rasulov.scriptrunner.impl.BehaviourFixture.*;

/**
 * End-to-end JSON-RPC tests for configure_behaviour schema, guard, validation, preview -> start_operation ->
 * get_operation lifecycle, replay protection, SR disable atomicity, and undo conflict (AC-7, AC-11, AC-12).
 */
public class BehaviourConfigurationMcpTest {

    @Test
    public void ac7_administratorSeesStrictPreviewSchemaAndDocumentationDistinguishesTools() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            JsonNode tools = f.rpc("tools/list", "{}").at("/result/tools");
            List<JsonNode> published = tools.valueStream()
                    .filter(t -> CONFIG_TOOL.equals(t.path("name").textValue()))
                    .toList();
            assertEquals("Expected exactly one advertised " + CONFIG_TOOL, 1, published.size());

            JsonNode tool = published.get(0);
            assertEquals(JSON.getNodeFactory().booleanNode(false), tool.at("/annotations/readOnlyHint"));
            JsonNode schema = tool.path("inputSchema");
            assertEquals("object", schema.path("type").textValue());
            assertEquals(JSON.getNodeFactory().booleanNode(false), schema.path("additionalProperties"));
            assertEquals(List.of(true), schema.at("/properties/dryRun/enum").valueStream()
                    .map(JsonNode::booleanValue).toList());
            assertTrue("Expected mappings schema", schema.at("/properties/mappings").isObject());
            assertTrue("Expected rules schema", schema.at("/properties/rules").isObject());
            assertTrue("Expected create schema", schema.at("/properties/create").isObject());
            assertTrue("Expected existing schema", schema.at("/properties/existing").isObject());

            String toolsMd = Files.readString(Path.of("TOOLS.md"));
            assertTrue("TOOLS.md must document get_behaviours", toolsMd.contains("get_behaviours"));
            assertTrue("TOOLS.md must document configure_behaviour", toolsMd.contains("configure_behaviour"));
            assertTrue("TOOLS.md must mention start_operation for applying configure_behaviour",
                    toolsMd.contains("start_operation"));

            String rulesMd = Files.readString(Path.of("src/main/resources/llm/rules.md"));
            assertTrue("rules.md must mention configure_behaviour", rulesMd.contains("configure_behaviour"));
            assertTrue("rules.md must mention get_behaviours", rulesMd.contains("get_behaviours"));
        }
    }

    @Test
    public void ac7_rejectsNonAdminGroovyMixedModesIncompleteBranchesAndInvalidReferences() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            // Non-admin must fail via AccessException before touching SR
            f.denyAdministrator();
            try {
                f.callRaw(CONFIG_TOOL, ndaCreateRequest("Blocked non-admin"));
                fail("Expected AccessException for non-administrator");
            } catch (AccessException denied) {
                assertFalse(denied.isAnonymous());
            }
            assertEquals(0, f.sr.configReads);
            assertEquals(0, f.sr.mappingReads);
            assertEquals(0, f.sr.writeCount);
            f.allowAdministrator();

            List<String> invalidPayloads = List.of(
                    // Extra unknown top-level key / Groovy injection
                    "{\"dryRun\":true,\"create\":{\"name\":\"G\"},\"script\":\"println 1\","
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    // Mixed create and existing
                    "{\"dryRun\":true,\"create\":{\"name\":\"A\"},\"existing\":{\"id\":\"b1\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    // Extra nested key in mapping
                    "{\"dryRun\":true,\"create\":{\"name\":\"Nested\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\",\"extra\":true}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    // Wildcard mapping forbidden
                    "{\"dryRun\":true,\"create\":{\"name\":\"Wild\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"*\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    // Mismatched keys between then and otherwise
                    "{\"dryRun\":true,\"create\":{\"name\":\"Mismatch\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true,\"required\":true},\"otherwise\":{\"visible\":false}}]}",
                    // Contradictory hidden + required
                    "{\"dryRun\":true,\"create\":{\"name\":\"Contra\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":false,\"required\":true},\"otherwise\":{\"visible\":true,\"required\":false}}]}",
                    // STATUS condition on CREATE form
                    "{\"dryRun\":true,\"create\":{\"name\":\"StatusOnCreate\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"STATUS\",\"id\":\"" + STATUS_APPROVED + "\"}],"
                            + "\"then\":{\"readOnly\":true},\"otherwise\":{\"readOnly\":false}}]}",
                    // Unsupported field type (multi-select) for default
                    "{\"dryRun\":true,\"create\":{\"name\":\"UnsupportedDefault\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_MULTI + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"default\":\"x\"},\"otherwise\":{\"default\":null}}]}",
                    // Cascade: setting default on controlling field
                    "{\"dryRun\":true,\"create\":{\"name\":\"Cascade\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_CONTRACT_TYPE + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"default\":\"2002\"},\"otherwise\":{\"default\":null}}]}",
                    // Field not applicable to mapping pair (CF_NDA_ONLY only applies to NDA:1, not OPS:2)
                    "{\"dryRun\":true,\"create\":{\"name\":\"NotApplicable\"},"
                            + "\"mappings\":[{\"project\":\"OPS\",\"issueType\":\"2\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_ONLY + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    // Invalid option ID for single-select
                    "{\"dryRun\":true,\"create\":{\"name\":\"BadOption\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"99999\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}",
                    // Two rules writing same property on same (form, target)
                    "{\"dryRun\":true,\"create\":{\"name\":\"TwoWriters\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":["
                            + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}},"
                            + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_TRIGGER_2 + "\",\"equals\":\"YES\"}],"
                            + "\"then\":{\"visible\":false},\"otherwise\":{\"visible\":true}}"
                            + "]}"
            );

            for (String payload : invalidPayloads) {
                JsonNode response = f.callRaw(CONFIG_TOOL, payload);
                String text = errorText(response);
                assertFalse("Invalid request must not issue a planId: " + text, text.contains("\"planId\""));
            }
            assertEquals(0, f.sr.writeCount);
        }
    }

    @Test
    public void unsupportedRuleExplainsHowToRecoverWithoutIssuingAPlan() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String error = errorText(f.callRaw(CONFIG_TOOL, """
                    {"dryRun":true,"create":{"name":"Unsupported"},
                     "mappings":[{"project":"NDA","issueType":"1"}],
                     "rules":[{"form":"CREATE","target":"summary","when":[{"kind":"EXPRESSION"}],
                               "then":{"required":true},"otherwise":{"required":false}}]}
                    """));
            assertTrue(error, error.contains("rules[0].when[0].kind"));
            assertTrue(error, error.contains("search_scriptrunner_knowledge"));
            assertTrue(error, error.contains("ANY") && error.contains("IS_NOT_EMPTY"));
            String badForm = errorText(f.callRaw(CONFIG_TOOL, """
                    {"dryRun":true,"create":{"name":"Bad form"},
                     "mappings":[{"project":"NDA","issueType":"1"}],
                     "rules":[{"form":"VIEW","target":"summary","when":[],
                               "then":{"required":true},"otherwise":{"required":false}}]}
                    """));
            assertTrue(badForm, badForm.contains("CREATE or EDIT"));
            assertFalse(badForm, badForm.contains("search_scriptrunner_knowledge"));
            assertFalse(error, error.contains("planId"));
            assertEquals(0, f.sr.writeCount);
        }
    }

    @Test
    public void ac7_checksWriteShapeEvenWhenCatalogEmptyAndHandlesVersionsDisabledAndSafeErrors() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            // Missing write method even on empty catalog
            f.sr.missingWriteMethod = true;
            String missingWrite = errorText(f.callRaw(CONFIG_TOOL, ndaCreateRequest("Missing write")));
            assertFalse("No planId when write shape fails: " + missingWrite, missingWrite.contains("\"planId\""));
            f.sr.missingWriteMethod = false;

            // Compatible non-9.46.x version -> verifiedFormat=false + warning
            f.sr.version = "9.47.0";
            JsonNode otherVersion = f.preview(ndaCreateRequest("Version 9.47"));
            assertEquals("WOULD_CREATE", otherVersion.path("status").asText());
            assertEquals("9.47.0", otherVersion.path("scriptRunnerVersion").asText());
            assertFalse(otherVersion.path("verifiedFormat").asBoolean());
            assertTrue("Expected non-verified version warning: " + otherVersion,
                    otherVersion.path("warnings").isArray() && !otherVersion.path("warnings").isEmpty());
            f.sr.version = "9.46.0";

            // Disabled SR -> safe error without leaking internals
            f.sr.enabled = false;
            String disabled = errorText(f.callRaw(CONFIG_TOOL, ndaCreateRequest("Disabled SR")));
            assertFalse(disabled.contains(PRIVATE_MARKER));
            f.sr.enabled = true;

            // Exception with secret marker in SR read -> safe error without leaking marker
            f.sr.failMappings = true;
            String failed = errorText(f.callRaw(CONFIG_TOOL, ndaCreateRequest("Secret leak check")));
            assertFalse("Must not leak SR private marker: " + failed, failed.contains(PRIVATE_MARKER));
            f.sr.failMappings = false;
            assertEquals(0, f.sr.writeCount);
        }
    }

    @Test
    public void ac11_confirmedPlanCreatesThenUpdatesOneBehaviourViaStartOperationAndRejectsDirectApply() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            // 1. Preview create
            JsonNode createPreview = f.preview(ndaCreateRequest("NDA Contract Rules"));
            assertEquals("WOULD_CREATE", createPreview.path("status").asText());
            assertTrue(createPreview.path("dryRun").asBoolean());
            assertEquals("9.46.0", createPreview.path("scriptRunnerVersion").asText());
            assertTrue(createPreview.path("verifiedFormat").asBoolean());
            assertTrue("Create preview must not invent an ID", createPreview.path("id").isMissingNode() || createPreview.path("id").isNull());
            String createPlanId = createPreview.path("planId").asText();
            assertFalse("Create preview must issue planId", createPlanId.isEmpty());
            assertTrue("Create preview must include planExpiresAt", createPreview.path("planExpiresAt").asLong() > 0L);
            assertEquals(0, f.sr.writeCount);

            // 2. Direct apply via domain tool is forbidden
            JsonNode directApply = f.callRaw(CONFIG_TOOL, "{\"dryRun\":false,\"planId\":\"" + createPlanId + "\"}");
            errorText(directApply);
            assertEquals("Direct apply must not write", 0, f.sr.writeCount);

            // 3. Apply via start_operation
            JsonNode createOp = f.applyViaOperation(createPlanId);
            assertEquals("COMPLETED", createOp.path("status").asText());
            JsonNode createResult = createOp.path("result");
            assertEquals("CREATED", createResult.path("status").asText());
            String createdId = createResult.path("id").asText();
            assertFalse("Created result must include confirmed ID", createdId.isEmpty());
            assertEquals(1, f.sr.configurations.size());
            assertTrue(f.sr.configurations.containsKey(createdId));

            // 4. Independent read via get_behaviours confirms exact persisted state
            JsonNode inventory = f.readBehaviours("{\"project\":\"NDA\",\"issueType\":\"1\"}");
            assertEquals(1, inventory.path("total").asInt());
            assertEquals(createdId, inventory.at("/behaviours/0/id").asText());
            assertEquals("NDA Contract Rules", inventory.at("/behaviours/0/name").asText());

            // 5. Replay identical start_operation -> alreadyStarted=true, zero additional writes
            int writesAfterCreate = f.sr.writeCount;
            JsonNode replay = f.startOperation(createPlanId);
            assertTrue("Replay must report alreadyStarted=true: " + replay, replay.path("alreadyStarted").asBoolean());
            assertEquals(createOp.path("operationId").asText(), replay.path("operationId").asText());
            assertEquals("Replay must not write again", writesAfterCreate, f.sr.writeCount);

            // 6. Repeating identical create request -> UNCHANGED, no planId, no duplicate
            JsonNode unchanged = f.preview(ndaCreateRequest("NDA Contract Rules"));
            assertEquals("UNCHANGED", unchanged.path("status").asText());
            assertTrue("UNCHANGED must not issue planId", unchanged.path("planId").isMissingNode() || unchanged.path("planId").isNull());
            assertEquals(1, f.sr.configurations.size());

            // 7. Preview update on the created behaviour
            String updateRequest = "{"
                    + "\"dryRun\":true,"
                    + "\"existing\":{\"id\":\"" + createdId + "\"},"
                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"},{\"project\":\"NDA\",\"issueType\":\"2\"}],"
                    + "\"rules\":[{"
                    + "  \"form\":\"CREATE\","
                    + "  \"target\":\"" + CF_NDA_TERM + "\","
                    + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                    + "  \"then\":{\"visible\":true,\"required\":true,\"default\":\"24 months\"},"
                    + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                    + "}]"
                    + "}";
            JsonNode updatePreview = f.preview(updateRequest);
            assertEquals("WOULD_UPDATE", updatePreview.path("status").asText());
            String updatePlanId = updatePreview.path("planId").asText();
            assertFalse(updatePlanId.isEmpty());

            // 8. Different administrator cannot apply the plan
            f.asActor("other-admin");
            JsonNode wrongActor = f.startOperationRaw(updatePlanId);
            String wrongActorText = wrongActor.at("/result/content/0/text").asText();
            assertTrue("Foreign actor must be rejected with PREVIEW_STALE or error: " + wrongActor,
                    wrongActor.at("/result/isError").asBoolean() || wrongActorText.contains("PREVIEW_STALE"));
            assertEquals("Foreign actor must not write", writesAfterCreate, f.sr.writeCount);

            // 9. Original administrator applies update -> UPDATED, still exactly 1 Behaviour
            f.asActor("admin");
            JsonNode updateOp = f.applyViaOperation(updatePlanId);
            assertEquals("COMPLETED", updateOp.path("status").asText());
            assertEquals("UPDATED", updateOp.path("result").path("status").asText());
            assertEquals(createdId, updateOp.path("result").path("id").asText());
            assertEquals(1, f.sr.configurations.size());

            JsonNode updatedInventory = f.readBehaviours("{\"project\":\"NDA\",\"issueType\":\"2\"}");
            assertEquals(1, updatedInventory.path("total").asInt());
            assertEquals(createdId, updatedInventory.at("/behaviours/0/id").asText());
        }
    }

    @Test
    public void ac12_disablingSrBeforeOrMidWriteLeavesNoPartialConfigurationAndUndoRejectsExternalEdit() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            // Case 1: Disable SR before apply -> zero writes, store unchanged
            String emptyStore = f.sr.storeSnapshot();
            String planBeforeDisable = f.preview(ndaCreateRequest("Before Disable")).path("planId").asText();
            assertFalse(planBeforeDisable.isEmpty());
            f.sr.enabled = false;
            JsonNode disabledOp = f.applyViaOperation(planBeforeDisable);
            assertFalse("Disabled SR before apply must not report CREATED",
                    "CREATED".equals(disabledOp.path("result").path("status").asText()));
            assertEquals("Disabled SR before apply must not write", 0, f.sr.writeCount);
            assertEquals(emptyStore, f.sr.storeSnapshot());
            f.sr.enabled = true;

            // Case 2: Disable SR mid-write on CREATE (after config written, before mapping added) -> FAILED + snapshot restored
            String planMidCreate = f.preview(ndaCreateRequest("Mid Create Disable")).path("planId").asText();
            assertFalse(planMidCreate.isEmpty());
            f.sr.disableAfterConfigWrite = true;
            JsonNode midCreateOp = f.applyViaOperation(planMidCreate);
            assertEquals("Mid-write SR disable on create must report FAILED: " + midCreateOp,
                    "FAILED", midCreateOp.path("result").path("status").asText());
            assertFalse("Must not leak SR private marker: " + midCreateOp, midCreateOp.toString().contains(PRIVATE_MARKER));
            assertEquals("No partial behaviour or mapping may remain after failed create",
                    emptyStore, f.sr.storeSnapshot());
            f.sr.enabled = true;

            // Case 3: Disable SR mid-write on UPDATE -> FAILED + pre-update state restored + foreign behaviour preserved
            f.sr.add(behaviour("foreign-1", field("summary"))).project(20L, null, new IssueType(3L, "foreign-1"));
            JsonNode created = f.applyViaOperation(f.preview(ndaCreateRequest("Managed Rule")).path("planId").asText());
            assertEquals("CREATED", created.path("result").path("status").asText());
            String managedId = created.path("result").path("id").asText();
            String beforeUpdateStore = f.sr.storeSnapshot();

            String updateReq = "{"
                    + "\"dryRun\":true,"
                    + "\"existing\":{\"id\":\"" + managedId + "\"},"
                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"},{\"project\":\"NDA\",\"issueType\":\"2\"}],"
                    + "\"rules\":[{"
                    + "  \"form\":\"CREATE\","
                    + "  \"target\":\"" + CF_NDA_TERM + "\","
                    + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                    + "  \"then\":{\"visible\":true,\"required\":true,\"default\":\"36 months\"},"
                    + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                    + "}]"
                    + "}";
            String updatePlanId = f.preview(updateReq).path("planId").asText();
            assertFalse(updatePlanId.isEmpty());
            f.sr.disableAfterConfigWrite = true;
            JsonNode midUpdateOp = f.applyViaOperation(updatePlanId);
            assertEquals("Mid-write SR disable on update must report FAILED: " + midUpdateOp,
                    "FAILED", midUpdateOp.path("result").path("status").asText());
            assertEquals("Failed update must restore exact pre-update state and keep foreign-1 untouched",
                    beforeUpdateStore, f.sr.storeSnapshot());
            f.sr.enabled = true;

            // Case 4: Undo rejects rollback after external modification of the persisted Behaviour
            // rollback_changes is intentionally unpublished on McpServer (frozen journal tool in ToolCatalog);
            // invoke it via the registered ChangeTools handler backed by ChangeJournal and BehaviourUndoHandler.
            BehaviourEditState managed = f.sr.configurations.get(managedId);
            assertNotNull(managed);
            managed.setName("Externally Edited Name");
            JsonNode rollbackPreview = JSON.valueToTree(f.registry[0].find("rollback_changes").call(
                    JSON.readTree("{\"operationId\":\"" + created.path("operationId").asText() + "\",\"dryRun\":true}")));
            assertTrue("Undo preview must detect conflict after external edit: " + rollbackPreview,
                    rollbackPreview.path("conflicts").isArray() && !rollbackPreview.path("conflicts").isEmpty());
            String rollbackPlanId = rollbackPreview.path("planId").asText();
            assertFalse("Undo preview should issue planId for blocked apply check", rollbackPlanId.isEmpty());
            JsonNode rollbackApply = JSON.valueToTree(f.registry[0].find("rollback_changes").call(
                    JSON.readTree("{\"dryRun\":false,\"planId\":\"" + rollbackPlanId + "\"}")));
            assertEquals("Undo apply must be BLOCKED after external edit: " + rollbackApply,
                    "BLOCKED", rollbackApply.path("status").asText());
            assertEquals("Externally Edited Name", f.sr.configurations.get(managedId).getName());
        }
    }

    @Test
    public void r4_undoRejectsExternalDescriptionGuideWorkflowAndScriptParameters() throws Exception {
        List<Map.Entry<String, Consumer<BehaviourEditState>>> mutations = List.of(
                Map.entry("description", cfg -> cfg.setDescription("External note")),
                Map.entry("guideWorkflow", cfg -> cfg.setGuideWorkflow("Custom Workflow")),
                Map.entry("initParameters", cfg -> cfg.getInit().getValidatorScript()
                        .setParameters(Map.of("token", PRIVATE_MARKER))),
                Map.entry("fieldParameters", cfg -> cfg.getFields().get(0).getValidatorScript()
                        .setParameters(Map.of("secret", PRIVATE_MARKER)))
        );

        for (Map.Entry<String, Consumer<BehaviourEditState>> entry : mutations) {
            String label = entry.getKey();
            try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
                JsonNode created = f.applyViaOperation(
                        f.preview(ndaCreateRequest("Undo R4 " + label)).path("planId").asText());
                assertEquals("CREATED", created.path("result").path("status").asText());
                String managedId = created.path("result").path("id").asText();
                String operationId = created.path("operationId").asText();

                BehaviourEditState managed = f.sr.configurations.get(managedId);
                assertNotNull(managed);
                entry.getValue().accept(managed);
                int writesBefore = f.sr.writeCount;
                String storeBefore = f.sr.storeSnapshot();

                JsonNode rollbackPreview = JSON.valueToTree(f.registry[0].find("rollback_changes").call(
                        JSON.readTree("{\"operationId\":\"" + operationId + "\",\"dryRun\":true}")));
                assertTrue("Undo preview must detect conflict for " + label + ": " + rollbackPreview,
                        rollbackPreview.path("conflicts").isArray() && !rollbackPreview.path("conflicts").isEmpty());
                assertFalse("Undo preview must not leak PRIVATE_MARKER for " + label,
                        rollbackPreview.toString().contains(PRIVATE_MARKER));

                String rollbackPlanId = rollbackPreview.path("planId").asText();
                assertFalse(rollbackPlanId.isEmpty());
                JsonNode rollbackApply = JSON.valueToTree(f.registry[0].find("rollback_changes").call(
                        JSON.readTree("{\"dryRun\":false,\"planId\":\"" + rollbackPlanId + "\"}")));
                assertEquals("Undo apply must be BLOCKED for " + label + ": " + rollbackApply,
                        "BLOCKED", rollbackApply.path("status").asText());
                assertEquals("Blocked undo must perform zero writes for " + label, writesBefore, f.sr.writeCount);
                assertEquals("Blocked undo must preserve external edit for " + label,
                        storeBefore, f.sr.storeSnapshot());
            }
        }
    }

    @Test
    public void r5_midBatchMappingExceptionAfterMutationRollsBackViaMcpOperation() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            f.sr.add(behaviour("foreign-1", field("summary"))).project(20L, null, new IssueType(3L, "foreign-1"));
            String createTwoPairs = "{"
                    + "\"dryRun\":true,"
                    + "\"create\":{\"name\":\"Batch Managed\"},"
                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"},{\"project\":\"NDA\",\"issueType\":\"2\"}],"
                    + "\"rules\":[{"
                    + "  \"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                    + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                    + "  \"then\":{\"visible\":true,\"required\":true,\"default\":\"12 months\"},"
                    + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                    + "}]"
                    + "}";
            JsonNode created = f.applyViaOperation(f.preview(createTwoPairs).path("planId").asText());
            assertEquals("CREATED", created.path("result").path("status").asText());
            String managedId = created.path("result").path("id").asText();
            String beforeUpdateStore = f.sr.storeSnapshot();

            // Swap (NDA:1, NDA:2) -> (OPS:2, OTHER:1): 2 adds + 2 removes
            String swapTwoPairs = "{"
                    + "\"dryRun\":true,"
                    + "\"existing\":{\"id\":\"" + managedId + "\"},"
                    + "\"mappings\":[{\"project\":\"OPS\",\"issueType\":\"2\"},{\"project\":\"OTHER\",\"issueType\":\"1\"}],"
                    + "\"rules\":[{"
                    + "  \"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                    + "  \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                    + "  \"then\":{\"visible\":true,\"required\":true,\"default\":\"48 months\"},"
                    + "  \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                    + "}]"
                    + "}";

            // 1. 2nd addMapping in batch mutates SR then throws -> FAILED + exact store restored
            String planAdd2 = f.preview(swapTwoPairs).path("planId").asText();
            f.sr.failAfterAddMappingCall = 2;
            JsonNode opAdd2 = f.applyViaOperation(planAdd2);
            assertEquals("FAILED", opAdd2.path("result").path("status").asText());
            assertFalse(opAdd2.toString().contains(PRIVATE_MARKER));
            assertEquals("Store must match pre-update after 2nd addMapping failure",
                    beforeUpdateStore, f.sr.storeSnapshot());

            // 2. 2nd deleteProjectMapping in batch mutates SR then throws -> FAILED + exact store restored
            String planDel2 = f.preview(swapTwoPairs).path("planId").asText();
            f.sr.failAfterDeleteMappingCall = 2;
            JsonNode opDel2 = f.applyViaOperation(planDel2);
            assertEquals("FAILED", opDel2.path("result").path("status").asText());
            assertFalse(opDel2.toString().contains(PRIVATE_MARKER));
            assertEquals("Store must match pre-update after 2nd deleteProjectMapping failure",
                    beforeUpdateStore, f.sr.storeSnapshot());
        }
    }

    @Test
    public void r6_crossRuleHiddenAndRequiredContradictionsNeverIssuePlan() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            List<String> contradictoryPayloads = List.of(
                    // Identical condition: rule 1 hides in then, rule 2 requires in then
                    "{\"dryRun\":true,\"create\":{\"name\":\"SameCondContra\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":["
                            + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":false},\"otherwise\":{\"visible\":true}},"
                            + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"required\":true},\"otherwise\":{\"required\":false}}"
                            + "]}",
                    // Compatible different conditions (two distinct fields)
                    "{\"dryRun\":true,\"create\":{\"name\":\"CompatCondContra\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":["
                            + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":false},\"otherwise\":{\"visible\":true}},"
                            + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_TRIGGER_2 + "\",\"equals\":\"YES\"}],"
                            + "\"then\":{\"required\":true},\"otherwise\":{\"required\":false}}"
                            + "]}",
                    // Intersection of otherwise (visible=false) with then (required=true)
                    "{\"dryRun\":true,\"create\":{\"name\":\"ThenOtherwiseContra\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":["
                            + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}},"
                            + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                            + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2002\"}],"
                            + "\"then\":{\"required\":true},\"otherwise\":{\"required\":false}}"
                            + "]}",
                    // Intersection of otherwise (visible=false) with otherwise (required=true) on EDIT with STATUS+ROLE
                    "{\"dryRun\":true,\"create\":{\"name\":\"OtherwiseOtherwiseContra\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":["
                            + "{\"form\":\"EDIT\",\"target\":\"" + CF_AMOUNT + "\","
                            + "\"when\":[{\"kind\":\"STATUS\",\"id\":\"" + STATUS_APPROVED + "\"}],"
                            + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}},"
                            + "{\"form\":\"EDIT\",\"target\":\"" + CF_AMOUNT + "\","
                            + "\"when\":[{\"kind\":\"ROLE\",\"id\":\"" + ROLE_LEGAL + "\"}],"
                            + "\"then\":{\"required\":false},\"otherwise\":{\"required\":true}}"
                            + "]}"
            );

            for (String payload : contradictoryPayloads) {
                JsonNode response = f.callRaw(CONFIG_TOOL, payload);
                String text = errorText(response);
                assertFalse("Contradictory rules must not issue a planId: " + text, text.contains("\"planId\""));
            }
            assertEquals("Contradictory requests must fail before reading SR", 0, f.sr.configReads);
            assertEquals("Contradictory requests must not write SR", 0, f.sr.writeCount);

            // Control: non-contradictory split rules (required implies visible) MUST preview cleanly
            String safeSplit = "{\"dryRun\":true,\"create\":{\"name\":\"SafeSplit\"},"
                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                    + "\"rules\":["
                    + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                    + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                    + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}},"
                    + "{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                    + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"},"
                    + "{\"kind\":\"ROLE\",\"id\":\"" + ROLE_LEGAL + "\"}],"
                    + "\"then\":{\"required\":true},\"otherwise\":{\"required\":false}}"
                    + "]}";
            JsonNode safePreview = f.preview(safeSplit);
            assertEquals("Safe split rules must produce WOULD_CREATE: " + safePreview,
                    "WOULD_CREATE", safePreview.path("status").asText());
            assertFalse(safePreview.path("planId").asText().isEmpty());
        }
    }

    @Test
    public void r9_publishedSchemaValidatesModesAndDiscriminatedConditions() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            JsonNode tools = f.rpc("tools/list", "{}").at("/result/tools");
            JsonNode schema = tools.valueStream()
                    .filter(t -> CONFIG_TOOL.equals(t.path("name").textValue()))
                    .findFirst().orElseThrow()
                    .path("inputSchema");

            assertTrue("Top-level schema must declare oneOf for create/existing",
                    schema.path("oneOf").isArray() && schema.path("oneOf").size() == 2);
            JsonNode whenItems = schema.at("/properties/rules/items/properties/when/items");
            assertTrue("when.items schema must declare discriminated oneOf variants",
                    whenItems.path("oneOf").isArray() && whenItems.path("oneOf").size() == 4);
            String grouped = """
                    {"dryRun":true,"create":{"name":"Grouped"},"mappings":[{"project":"NDA","issueType":"1"}],
                     "rules":[{"form":"CREATE","target":"summary","when":[{"kind":"ANY","conditions":[
                       {"kind":"ALL","conditions":[{"kind":"FIELD","field":"description","operator":"IS_EMPTY"}]}]}],
                       "then":{"required":true},"otherwise":{"required":false}}]}
                    """;
            assertTrue(matchesJsonSchema(schema, JSON.readTree(grouped)));
            for (String invalid : List.of(
                    grouped.replace("IS_EMPTY", "IS_UNKNOWN"),
                    grouped.replace("\"operator\"", "\"equals\":\"x\",\"operator\""),
                    grouped.replace("\"kind\":\"ALL\"", "\"kind\":\"ALL\",\"id\":\"1\""),
                    grouped.replace("[{\"kind\":\"FIELD\",\"field\":\"description\",\"operator\":\"IS_EMPTY\"}]", "[]"))) {
                assertFalse(invalid, matchesJsonSchema(schema, JSON.readTree(invalid)));
                errorText(f.callRaw(CONFIG_TOOL, invalid));
            }
            errorText(f.callRaw(CONFIG_TOOL, grouped.replace(
                    "\"kind\":\"FIELD\",\"field\":\"description\",\"operator\":\"IS_EMPTY\"",
                    "\"kind\":\"STATUS\",\"id\":\"1\"")));
            String leaf = "{\"kind\":\"FIELD\",\"field\":\"description\",\"operator\":\"IS_EMPTY\"}";
            assertTrue(f.preview(grouped).hasNonNull("planId"));
            String tooDeep = grouped.replace(leaf, "{\"kind\":\"ANY\",\"conditions\":[" + leaf + "]}");
            assertFalse(matchesJsonSchema(schema, JSON.readTree(tooDeep)));
            assertTrue(errorText(f.callRaw(CONFIG_TOOL, tooDeep)).contains("depth"));

            // Valid payloads (must match the published schema)
            List<String> validPayloads = List.of(
                    // create + FIELD condition
                    ndaCreateRequest("Valid Create"),
                    // existing + STATUS & ROLE conditions + default null / string
                    "{\"dryRun\":true,\"existing\":{\"id\":\"b-1\"},"
                            + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                            + "\"rules\":[{\"form\":\"EDIT\",\"target\":\"" + CF_AMOUNT + "\","
                            + "\"when\":[{\"kind\":\"STATUS\",\"id\":\"" + STATUS_APPROVED + "\"},"
                            + "{\"kind\":\"ROLE\",\"id\":\"" + ROLE_LEGAL + "\"}],"
                            + "\"then\":{\"readOnly\":true,\"default\":\"100\"},"
                            + "\"otherwise\":{\"readOnly\":false,\"default\":null}}]}"
            );
            for (String valid : validPayloads) {
                assertTrue("Published schema must accept valid payload: " + valid,
                        matchesJsonSchema(schema, JSON.readTree(valid)));
            }

            // Invalid payloads (must be rejected by the published schema itself)
            Map<String, String> invalidPayloads = Map.ofEntries(
                    Map.entry("neither create nor existing",
                            "{\"dryRun\":true,\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                                    + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                                    + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}"),
                    Map.entry("both create and existing",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},\"existing\":{\"id\":\"b-1\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                                    + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                                    + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}"),
                    Map.entry("dryRun false",
                            "{\"dryRun\":false,\"create\":{\"name\":\"A\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                                    + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                                    + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}"),
                    Map.entry("FIELD condition missing equals",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                                    + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\"}],"
                                    + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}"),
                    Map.entry("FIELD condition missing field",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                                    + "\"when\":[{\"kind\":\"FIELD\",\"equals\":\"2001\"}],"
                                    + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}"),
                    Map.entry("FIELD condition with forbidden id",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                                    + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\",\"id\":\"1\"}],"
                                    + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}"),
                    Map.entry("STATUS condition missing id",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"EDIT\",\"target\":\"" + CF_AMOUNT + "\","
                                    + "\"when\":[{\"kind\":\"STATUS\"}],"
                                    + "\"then\":{\"readOnly\":true},\"otherwise\":{\"readOnly\":false}}]}"),
                    Map.entry("STATUS condition with forbidden field",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"EDIT\",\"target\":\"" + CF_AMOUNT + "\","
                                    + "\"when\":[{\"kind\":\"STATUS\",\"id\":\"200\",\"field\":\"" + CF_CONTRACT_TYPE + "\"}],"
                                    + "\"then\":{\"readOnly\":true},\"otherwise\":{\"readOnly\":false}}]}"),
                    Map.entry("ROLE condition missing id",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"EDIT\",\"target\":\"" + CF_AMOUNT + "\","
                                    + "\"when\":[{\"kind\":\"ROLE\"}],"
                                    + "\"then\":{\"readOnly\":true},\"otherwise\":{\"readOnly\":false}}]}"),
                    Map.entry("ROLE condition with forbidden equals",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"EDIT\",\"target\":\"" + CF_AMOUNT + "\","
                                    + "\"when\":[{\"kind\":\"ROLE\",\"id\":\"10001\",\"equals\":\"x\"}],"
                                    + "\"then\":{\"readOnly\":true},\"otherwise\":{\"readOnly\":false}}]}"),
                    Map.entry("STATUS condition non-positive id",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"EDIT\",\"target\":\"" + CF_AMOUNT + "\","
                                    + "\"when\":[{\"kind\":\"STATUS\",\"id\":\"0\"}],"
                                    + "\"then\":{\"readOnly\":true},\"otherwise\":{\"readOnly\":false}}]}"),
                    Map.entry("unknown top-level property",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},\"script\":\"println 1\","
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                                    + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                                    + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                                    + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}"),
                    Map.entry("wildcard issueType",
                            "{\"dryRun\":true,\"create\":{\"name\":\"A\"},"
                                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"*\"}],"
                                    + "\"rules\":[{\"form\":\"CREATE\",\"target\":\"" + CF_NDA_TERM + "\","
                                    + "\"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                                    + "\"then\":{\"visible\":true},\"otherwise\":{\"visible\":false}}]}")
            );

            for (Map.Entry<String, String> entry : invalidPayloads.entrySet()) {
                assertFalse("Published schema must reject [" + entry.getKey() + "]: " + entry.getValue(),
                        matchesJsonSchema(schema, JSON.readTree(entry.getValue())));
            }
        }
    }

    private static final Set<String> SUPPORTED_SCHEMA_KEYWORDS = Set.of(
            "type", "const", "enum", "minLength", "maxLength", "pattern",
            "minItems", "items", "minProperties", "properties", "required",
            "additionalProperties", "oneOf", "anyOf", "allOf", "not",
            "description", "title", "default");

    private static boolean matchesJsonSchema(JsonNode schema, JsonNode instance) {
        Iterator<String> keywords = schema.fieldNames();
        while (keywords.hasNext()) {
            String kw = keywords.next();
            assertTrue("Unsupported JSON Schema keyword in test evaluator: " + kw,
                    SUPPORTED_SCHEMA_KEYWORDS.contains(kw));
        }
        if (schema.has("type") && !matchesSchemaType(schema.get("type"), instance)) return false;
        if (schema.has("const") && !schema.get("const").equals(instance)) return false;
        if (schema.has("enum")) {
            boolean matched = false;
            for (JsonNode allowed : schema.get("enum")) {
                if (allowed.equals(instance)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) return false;
        }
        if (instance.isTextual()) {
            String text = instance.textValue();
            if (schema.has("minLength") && text.length() < schema.get("minLength").asInt()) return false;
            if (schema.has("maxLength") && text.length() > schema.get("maxLength").asInt()) return false;
            if (schema.has("pattern") && !Pattern.compile(schema.get("pattern").asText()).matcher(text).find()) {
                return false;
            }
        }
        if (instance.isArray()) {
            if (schema.has("minItems") && instance.size() < schema.get("minItems").asInt()) return false;
            if (schema.has("items")) {
                JsonNode itemSchema = schema.get("items");
                for (JsonNode elem : instance) {
                    if (!matchesJsonSchema(itemSchema, elem)) return false;
                }
            }
        }
        if (instance.isObject()) {
            if (schema.has("minProperties") && instance.size() < schema.get("minProperties").asInt()) return false;
            if (schema.has("required")) {
                for (JsonNode req : schema.get("required")) {
                    if (!instance.has(req.asText())) return false;
                }
            }
            JsonNode props = schema.path("properties");
            boolean allowAdditional = !schema.has("additionalProperties")
                    || schema.get("additionalProperties").asBoolean(true);
            Iterator<Map.Entry<String, JsonNode>> fields = instance.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (props.isObject() && props.has(field.getKey())) {
                    if (!matchesJsonSchema(props.get(field.getKey()), field.getValue())) return false;
                } else if (!allowAdditional) {
                    return false;
                }
            }
        }
        if (schema.has("oneOf")) {
            int matches = 0;
            for (JsonNode sub : schema.get("oneOf")) {
                if (matchesJsonSchema(sub, instance)) matches++;
            }
            if (matches != 1) return false;
        }
        if (schema.has("anyOf")) {
            boolean matched = false;
            for (JsonNode sub : schema.get("anyOf")) {
                if (matchesJsonSchema(sub, instance)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) return false;
        }
        if (schema.has("allOf")) {
            for (JsonNode sub : schema.get("allOf")) {
                if (!matchesJsonSchema(sub, instance)) return false;
            }
        }
        if (schema.has("not") && matchesJsonSchema(schema.get("not"), instance)) return false;
        return true;
    }

    private static boolean matchesSchemaType(JsonNode typeNode, JsonNode instance) {
        if (typeNode.isArray()) {
            for (JsonNode t : typeNode) {
                if (matchesSingleType(t.asText(), instance)) return true;
            }
            return false;
        }
        return matchesSingleType(typeNode.asText(), instance);
    }

    private static boolean matchesSingleType(String type, JsonNode instance) {
        return switch (type) {
            case "object" -> instance.isObject();
            case "array" -> instance.isArray();
            case "string" -> instance.isTextual();
            case "boolean" -> instance.isBoolean();
            case "integer" -> instance.isIntegralNumber();
            case "number" -> instance.isNumber();
            case "null" -> instance.isNull();
            default -> throw new AssertionError("Unknown JSON Schema type: " + type);
        };
    }
}
