package ru.rasulov.workflow.impl.migrate;

import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;
import ru.rasulov.workflow.api.dto.migrate.MigrateProjectCount;
import ru.rasulov.workflow.api.dto.migrate.MigrateStatus;
import ru.rasulov.workflow.api.dto.migrate.MigrateStatusErrorCode;
import ru.rasulov.workflow.api.dto.migrate.MigrateStepView;
import ru.rasulov.workflow.api.dto.migrate.MigrateWorkflowStatusRequest;
import ru.rasulov.workflow.api.dto.migrate.MigrateWorkflowStatusResponse;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/** Keeps {@code migrate_workflow_status} in {@code llm/workflow-tools.json}, TOOLS.md, MCP and its DTOs in step. */
public class MigrateStatusToolContractTest {
    private static final String TOOL = "migrate_workflow_status";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** Jira's REST mapper does not auto-detect getters: every documented key needs {@code @JsonProperty}. */
    private static final ObjectMapper GETTER_BLIND_MAPPER = new ObjectMapper()
            .configure(MapperFeature.AUTO_DETECT_GETTERS, false)
            .configure(MapperFeature.AUTO_DETECT_IS_GETTERS, false);

    private final ToolCatalog catalog = new ToolCatalog(mock(PluginAccessor.class));

    @Test
    public void theToolIsPublishedAsAPreviewOnlyDestructiveDomainMutation() throws Exception {
        assertTrue(catalog.isPublished(TOOL));
        assertTrue(catalog.isDomainMutation(TOOL));
        JsonNode tool = tool();
        JsonNode schema = tool.get("input_schema");

        assertEquals(new TreeSet<String>(Arrays.asList("dryRun", "workflow", "fromStepId", "toStepId")),
                names(schema.get("properties")));
        assertEquals("[\"dryRun\",\"workflow\",\"fromStepId\",\"toStepId\"]", schema.get("required").toString());
        assertEquals("[true]", schema.get("properties").get("dryRun").get("enum").toString());
        assertEquals("boolean", schema.get("properties").get("dryRun").get("type").textValue());
        assertEquals("string", schema.get("properties").get("workflow").get("type").textValue());
        for (String step : new String[] {"fromStepId", "toStepId"}) {
            assertEquals("integer", schema.get("properties").get(step).get("type").textValue());
            assertEquals(1, schema.get("properties").get(step).get("minimum").intValue());
        }
        assertFalse(schema.get("additionalProperties").booleanValue());
        JsonNode annotations = tool.get("annotations");
        assertFalse(annotations.get("readOnlyHint").booleanValue());
        assertTrue(annotations.get("destructiveHint").booleanValue());
        assertFalse(annotations.get("idempotentHint").booleanValue());
        assertFalse(annotations.get("openWorldHint").booleanValue());
        assertTrue(annotations.get("title").textValue().matches(".*[а-яА-Я].*"));
    }

    @Test
    public void theModelIsToldEveryOutcomeTheDialogueAndWhatTheMoveDoesNotDo() throws Exception {
        String description = tool().get("description").textValue();
        for (MigrateStatusErrorCode code : MigrateStatusErrorCode.values()) {
            if (code != MigrateStatusErrorCode.VALIDATION_ERROR) {
                assertTrue(code + " is not in the description", description.contains(code.name()));
            }
        }
        for (MigrateStatus status : MigrateStatus.values()) {
            assertTrue(status + " is not in the description", description.contains(status.name()));
        }
        assertTrue(description.contains("start_operation"));
        assertTrue(description.contains("publish_workflow_draft"));
        assertTrue(description.contains("Undo"));
    }

    @Test
    public void aDirectApplyThroughMcpIsRefusedWithAPointerToStartOperationAndTheToolIsNotCalled() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ToolCall counting = arguments -> {
            calls.incrementAndGet();
            return Collections.singletonMap("status", "MIGRATED");
        };
        McpServer server = new McpServer(mock(AdministratorGuard.class), catalog,
                new ToolRegistry(Collections.singletonList(() -> Collections.singletonMap(TOOL, counting))));

        JsonNode reply = MAPPER.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + TOOL + "\",\"arguments\":{\"dryRun\":false,\"planId\":\"x\"}}}"));

        JsonNode result = reply.path("result");
        assertTrue(reply.toString(), result.path("isError").asBoolean());
        assertTrue(reply.toString(), result.path("content").get(0).path("text").asText().contains("start_operation"));
        assertEquals(0, calls.get());
    }

    @Test
    public void toolsMdDescribesTheTool() throws Exception {
        String toolsMd = new String(Files.readAllBytes(Paths.get("TOOLS.md")), StandardCharsets.UTF_8);
        assertTrue(toolsMd.contains("### `" + TOOL + "`"));
    }

    @Test
    public void requestDeserializesPreviewAndTokenOnlyApply() throws Exception {
        MigrateWorkflowStatusRequest preview = MAPPER.readValue(
                "{\"dryRun\":true,\"workflow\":\"Flow\",\"fromStepId\":1,\"toStepId\":4}",
                MigrateWorkflowStatusRequest.class);
        assertTrue(preview.isDryRun());
        assertEquals("Flow", preview.getWorkflow());
        assertEquals(Integer.valueOf(1), preview.getFromStepId());
        assertEquals(Integer.valueOf(4), preview.getToStepId());
        assertNull(preview.getPlanId());

        MigrateWorkflowStatusRequest apply = MAPPER.readValue("{\"dryRun\":false,\"planId\":\"token\"}",
                MigrateWorkflowStatusRequest.class);
        assertFalse(apply.isDryRun());
        assertNull(apply.getWorkflow());
        assertNull(apply.getFromStepId());
        assertEquals("token", apply.getPlanId());
    }

    @Test
    public void responseSerializesWithAllDocumentedKeysIncludingNulls() throws Exception {
        MigrateWorkflowStatusResponse would = MigrateWorkflowStatusResponse.wouldMigrate("Flow",
                new MigrateStepView(1, "1", "Open", "new"), new MigrateStepView(4, "4", "Review", "indeterminate"), 3,
                Collections.singletonList(new MigrateProjectCount("ABC", 3)), 1, Arrays.asList("ABC-1", "ABC-2"),
                Collections.singletonList("warning"), "message").withPlan("token", 123L);
        MigrateWorkflowStatusResponse failed = MigrateWorkflowStatusResponse.failed(true, "Flow", null, null,
                MigrateStatusErrorCode.UNKNOWN_STEP, "msg");

        JsonNode ok = MAPPER.readTree(GETTER_BLIND_MAPPER.writeValueAsString(would));
        JsonNode bad = MAPPER.readTree(GETTER_BLIND_MAPPER.writeValueAsString(failed));

        Set<String> keys = new TreeSet<String>(Arrays.asList("dryRun", "undoWarning", "status", "workflow", "from",
                "to", "issueCount", "projects", "projectsTotal", "projectsTruncated", "issueKeys", "migrated",
                "remaining", "warnings", "message", "errorCode", "planId", "expiresAt"));
        assertEquals(keys, names(ok));
        assertEquals(keys, names(bad));
        assertEquals(new TreeSet<String>(Arrays.asList("stepId", "statusId", "statusName", "category")),
                names(ok.get("from")));
        assertEquals(new TreeSet<String>(Arrays.asList("key", "issueCount")), names(ok.get("projects").get(0)));
        assertEquals("WOULD_MIGRATE", ok.get("status").textValue());
        assertEquals("token", ok.get("planId").textValue());
        assertEquals(3, ok.get("issueCount").intValue());
        assertTrue(ok.get("errorCode").isNull());
        assertEquals("FAILED", bad.get("status").textValue());
        assertEquals("UNKNOWN_STEP", bad.get("errorCode").textValue());
        assertTrue(bad.get("issueCount").isNull());
        assertTrue(bad.get("planId").isNull());
    }

    /** The tool as written in {@code llm/workflow-tools.json}. */
    private static JsonNode tool() throws Exception {
        try (InputStream in = MigrateStatusToolContractTest.class.getResourceAsStream("/llm/workflow-tools.json")) {
            assertNotNull("llm/workflow-tools.json is missing from resources", in);
            for (JsonNode tool : MAPPER.readTree(in)) {
                if (TOOL.equals(tool.get("name").textValue())) return tool;
            }
        }
        throw new AssertionError("tool not described: " + TOOL);
    }

    private static Set<String> names(JsonNode object) {
        Set<String> names = new TreeSet<String>();
        for (Iterator<String> it = object.fieldNames(); it.hasNext(); ) names.add(it.next());
        return names;
    }
}
