package ru.rasulov.workflow.impl.edit;

import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;
import ru.rasulov.common.impl.tools.RequestBodies;
import ru.rasulov.workflow.api.*;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowResponse;
import ru.rasulov.workflow.impl.WorkflowTools;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** AC-10: the published catalog, the closed request shape and the routing of the post-function additions. */
public class PostFunctionToolsContractTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectMapper GETTER_BLIND = new ObjectMapper()
            .configure(MapperFeature.AUTO_DETECT_GETTERS, false)
            .configure(MapperFeature.AUTO_DETECT_IS_GETTERS, false);
    private static final String REQUEST = "{\"dryRun\":true,\"existing\":{\"workflow\":\"W\",\"version\":\"ACTIVE\",\"expectedRevision\":\"r\"},\"transitionRules\":[{\"actionId\":21,\"addPostFunctions\":["
            + "{\"template\":\"update_issue_field\",\"parameters\":{\"fieldId\":\"priority\",\"value\":\"3\"}},"
            + "{\"template\":\"assign_to_reporter\"},{\"template\":\"assign_to_current_user\",\"parameters\":{}}]}]}";
    private static final String COPY_REQUEST = "{\"dryRun\":true,\"existing\":{\"workflow\":\"W\",\"version\":\"ACTIVE\",\"expectedRevision\":\"r\"},\"transitionRules\":[{\"actionId\":32,\"addPostFunctions\":["
            + "{\"template\":\"copy_existing\",\"parameters\":{\"fromActionId\":31,\"position\":2,\"expectedFingerprint\":\"" + "a".repeat(64) + "\",\"argOverrides\":[{\"key\":\"field\",\"value\":\"customfield_10220\"}]}}]}]}";
    /** SHA-256 of the get_workflow description at the baseline: must remain untouched. */
    private static final Map<String, String> BASELINE = Map.of(
            "get_workflow", "43462f4b5a4fb8ac5c033bee175b66deaeaffc3ec62fb273b3e829fb989f6ff8");

    @Test public void theReaderIsPublishedReadOnlyAndClosedAndTheOtherDescriptionsAreUntouched() throws Exception {
        JsonNode read = tool("get_workflow_postfunctions");
        assertTrue(read.path("annotations").path("readOnlyHint").booleanValue());
        JsonNode schema = read.path("input_schema");
        assertEquals("[\"workflow\",\"version\"]", schema.path("required").toString());
        assertEquals("[\"ACTIVE\",\"DRAFT\"]", schema.path("properties").path("version").path("enum").toString());
        assertFalse(schema.path("additionalProperties").booleanValue());
        assertEquals(tool("get_workflow_conditions").path("input_schema"), schema);
        String text = read.path("description").textValue();
        for (String word : new String[]{"UPDATE_ISSUE_FIELD", "ASSIGN_TO_REPORTER", "ASSIGN_TO_CURRENT_USER", "STANDARD", "OTHER",
                "revision", "unconditional", "hasConditionalResults", "cannedScript", "fingerprint", "removable",
                "functionId", "details", "otherDetailsTruncated"}) {
            assertTrue(word + " is described", text.contains(word));
        }
        assertTrue("forbids blind removal of OTHER and removable=false post-functions",
                (text.toLowerCase().contains("never recommend removing") || text.toLowerCase().contains("do not recommend removing"))
                        && text.contains("removable"));
        assertTrue("names the resolution writer among removable=false and the removal by address",
                text.contains("removePostFunctions") && text.contains("resolution writer") && text.contains("UPDATE_TRANSITION"));
        ToolCatalog catalog = new ToolCatalog(mock(PluginAccessor.class));
        assertTrue(catalog.isPublished("get_workflow_postfunctions"));
        assertFalse(catalog.isDomainMutation("get_workflow_postfunctions"));
        assertTrue("the reader describes the copy source", text.contains("copy_existing"));
        try (InputStream in = PostFunctionToolsContractTest.class.getResourceAsStream("/llm/rules.md")) {
            assertNotNull(in);
            assertTrue("rules.md offers copy_existing", new String(in.readAllBytes(), StandardCharsets.UTF_8).contains("copy_existing"));
        }
        for (Map.Entry<String, String> entry : BASELINE.entrySet()) {
            assertEquals(entry.getKey() + " description is unchanged", entry.getValue(),
                    sha256(tool(entry.getKey()).path("description").textValue()));
        }
    }

    @Test public void theDescriptionsNameTheOnlyReplaceableArgumentAndAskToShowTheOverride() throws Exception {
        JsonNode configure = tool("configure_workflow");
        JsonNode functions = configure.path("input_schema").path("properties").path("transitionRules").path("items")
                .path("properties").path("addPostFunctions");
        String description = configure.path("description").textValue();
        String list = functions.path("description").textValue();
        String overrides = functions.path("items").path("properties").path("parameters").path("properties").path("argOverrides")
                .path("description").textValue();
        for (String text : new String[]{description, list, overrides}) {
            assertTrue(text, text.contains("CustomScriptFunction") && text.contains("field"));
        }
        for (String text : new String[]{description, overrides}) assertTrue(text, text.contains("any other function"));
        assertTrue(description, description.contains("verbatim and in full"));
        String reader = tool("get_workflow_postfunctions").path("description").textValue();
        assertFalse(reader, reader.contains("lists the arguments that its argOverrides may replace"));
        assertTrue(reader, reader.contains("CustomScriptFunction"));
    }

    @Test public void addPostFunctionsIsAClosedTemplateSpecificArrayOfAtMostTen() throws Exception {
        JsonNode transition = tool("configure_workflow").path("input_schema").path("properties").path("transitionRules").path("items");
        assertFalse(transition.get("additionalProperties").booleanValue());
        JsonNode functions = transition.path("properties").path("addPostFunctions");
        assertEquals("array", functions.path("type").textValue());
        assertEquals(10, functions.path("maxItems").intValue());
        JsonNode item = functions.path("items");
        assertFalse(item.get("additionalProperties").booleanValue());
        assertEquals(Set.of("template"), strings(item.get("required")));
        assertEquals("[\"update_issue_field\",\"assign_to_reporter\",\"assign_to_current_user\",\"copy_existing\"]",
                item.path("properties").path("template").path("enum").toString());
        JsonNode parameters = item.path("properties").path("parameters");
        assertFalse(parameters.get("additionalProperties").booleanValue());
        assertEquals(Set.of("fieldId", "value", "fromActionId", "position", "expectedFingerprint", "argOverrides"), names(parameters.get("properties")));
        JsonNode copy = parameters.path("properties");
        assertEquals("integer", copy.path("fromActionId").path("type").textValue());
        assertEquals(1, copy.path("fromActionId").path("minimum").intValue());
        assertEquals(1, copy.path("position").path("minimum").intValue());
        assertEquals(64, copy.path("expectedFingerprint").path("minLength").intValue());
        assertEquals(64, copy.path("expectedFingerprint").path("maxLength").intValue());
        assertFalse(copy.path("expectedFingerprint").has("pattern"));
        JsonNode overrides = copy.path("argOverrides");
        assertEquals("array", overrides.path("type").textValue());
        assertEquals(12, overrides.path("maxItems").intValue());
        JsonNode entry = overrides.path("items");
        assertFalse(entry.get("additionalProperties").booleanValue());
        assertEquals(Set.of("key", "value"), names(entry.get("properties")));
        assertEquals(Set.of("key", "value"), strings(entry.get("required")));
        assertEquals(1, entry.path("properties").path("key").path("minLength").intValue());
        assertEquals(1000, entry.path("properties").path("value").path("maxLength").intValue());
        assertEquals("[\"priority\",\"summary\",\"description\",\"environment\"]",
                parameters.path("properties").path("fieldId").path("enum").toString());
        assertEquals("string", parameters.path("properties").path("value").path("type").textValue());
        String text = tool("configure_workflow").path("description").textValue();
        for (String word : new String[]{"addPostFunctions", "get_workflow_postfunctions", "GenerateChangeHistoryFunction",
                "overwritten", "resolution", "UNSUPPORTED_DESCRIPTOR", "copy_existing", "argOverrides", "expectedFingerprint"}) {
            assertTrue(word + " is described", text.contains(word));
        }
        assertEquals("[true]", tool("configure_workflow").path("input_schema").path("properties").path("dryRun").path("enum").toString());
    }

    @Test public void providerRoutesTheReaderAndParsesTheClosedRequest() throws Exception {
        WorkflowPostFunctionReader reader = mock(WorkflowPostFunctionReader.class);
        WorkflowConfigurer configurer = mock(WorkflowConfigurer.class);
        when(configurer.configure(any())).thenReturn(ConfigureWorkflowResponse.stale());
        ToolRegistry registry = new ToolRegistry(Collections.singletonList(new WorkflowTools(configurer,
                mock(WorkflowStatusReader.class), mock(WorkflowAssigner.class), mock(WorkflowCloner.class),
                mock(WorkflowDraftPublisher.class), mock(WorkflowReader.class), mock(WorkflowRenamer.class),
                mock(StatusUpdater.class), mock(WorkflowCopier.class), mock(WorkflowValidatorReader.class),
                mock(WorkflowConditionReader.class), reader, mock(ru.rasulov.workflow.api.WorkflowStatusMigrator.class))));
        registry.find("get_workflow_postfunctions").call(MAPPER.readTree("{\"workflow\":\"W\",\"version\":\"DRAFT\"}"));
        verify(reader).read("W", "DRAFT");
        for (String bad : Arrays.asList("{\"workflow\":\"W\",\"version\":\"ACTIVE\",\"extra\":1}", "{\"workflow\":\"W\"}", "{\"version\":\"ACTIVE\"}")) {
            try { registry.find("get_workflow_postfunctions").call(MAPPER.readTree(bad)); fail(bad); }
            catch (InvalidRequestException expected) { assertNotNull(expected.getMessage()); }
        }
        registry.find("configure_workflow").call(MAPPER.readTree(REQUEST));
        org.mockito.ArgumentCaptor<ConfigureWorkflowRequest> sent = org.mockito.ArgumentCaptor.forClass(ConfigureWorkflowRequest.class);
        verify(configurer).configure(sent.capture());
        List<ConfigureWorkflowRequest.PostFunction> functions = sent.getValue().transitionRules().get(0).addPostFunctions();
        assertEquals(3, functions.size());
        assertEquals("update_issue_field", functions.get(0).template());
        assertEquals("priority", functions.get(0).parameters().fieldId());
        assertEquals("3", functions.get(0).parameters().value());
        assertEquals("assign_to_reporter", functions.get(1).template());
        assertNull(functions.get(1).parameters());
        assertNotNull(functions.get(2).parameters());
    }

    @Test public void storedPreviewRoundTripsAndDoesNotInventKeys() throws Exception {
        ConfigureWorkflowRequest request = RequestBodies.parse(REQUEST, ConfigureWorkflowRequest.class);
        ActionPlanCodec codec = new ActionPlanCodec();
        ConfigureWorkflowRequest again = codec.mode(codec.request(request), true, ConfigureWorkflowRequest.class);
        assertEquals(codec.request(request), codec.request(again));
        JsonNode written = MAPPER.readTree(GETTER_BLIND.writeValueAsString(request));
        JsonNode functions = written.get("transitionRules").get(0).get("addPostFunctions");
        assertEquals(Set.of("template", "parameters"), names(functions.get(0)));
        assertEquals(Set.of("fieldId", "value"), names(functions.get(0).get("parameters")));
        assertEquals(Set.of("template"), names(functions.get(1)));
        ConfigureWorkflowRequest copying = RequestBodies.parse(COPY_REQUEST, ConfigureWorkflowRequest.class);
        JsonNode copied = MAPPER.readTree(GETTER_BLIND.writeValueAsString(copying)).get("transitionRules").get(0).get("addPostFunctions").get(0).get("parameters");
        assertEquals(Set.of("fromActionId", "position", "expectedFingerprint", "argOverrides"), names(copied));
        assertEquals(Set.of("key", "value"), names(copied.get("argOverrides").get(0)));
        assertEquals(codec.request(copying), codec.request(codec.mode(codec.request(copying), true, ConfigureWorkflowRequest.class)));
        assertEquals(Set.of("actionId", "addPostFunctions"), names(written.get("transitionRules").get(0)));
    }

    @Test public void theNestedShapeRejectsUnknownKeysWrongTypesAndNullBlocks() {
        List<String> bad = new ArrayList<String>();
        bad.add(REQUEST.replace("\"assign_to_reporter\"}", "\"assign_to_reporter\",\"script\":\"x\"}"));
        bad.add(REQUEST.replace("\"priority\",\"value\":\"3\"}", "\"priority\",\"value\":\"3\",\"extra\":\"x\"}"));
        bad.add(REQUEST.replace("\"value\":\"3\"", "\"value\":3"));
        bad.add(REQUEST.replace("\"fieldId\":\"priority\"", "\"fieldId\":1"));
        bad.add(REQUEST.replace("\"value\":\"3\"", "\"value\":null"));
        bad.add(REQUEST.replace("\"addPostFunctions\":[", "\"addPostFunctions\":{\"template\":\"x\"},\"unused\":["));
        bad.add(REQUEST.replace("\"addPostFunctions\":[", "\"addPostFunctions\":\"assign_to_reporter\",\"unused\":["));
        bad.add(REQUEST.replace("\"addPostFunctions\":[", "\"addPostFunctions\":null,\"unused\":["));
        bad.add(REQUEST.replace("{\"template\":\"assign_to_reporter\"},", "null,"));
        bad.add(REQUEST.replace("{\"template\":\"assign_to_reporter\"},", "\"assign_to_reporter\","));
        bad.add(REQUEST.replace("\"parameters\":{}", "\"parameters\":null"));
        bad.add(REQUEST.replace("\"parameters\":{}", "\"parameters\":[]"));
        bad.add(REQUEST.replace("\"template\":\"assign_to_reporter\"", "\"template\":7"));
        for (String key : new String[]{"\"fromActionId\":31", "\"position\":2"}) {
            bad.add(COPY_REQUEST.replace(key, key.replace(":31", ":\"31\"").replace(":2", ":\"2\"")));
            bad.add(COPY_REQUEST.replace(key, key.replace(":31", ":3.5").replace(":2", ":2.5")));
        }
        bad.add(COPY_REQUEST.replace("\"value\":\"customfield_10220\"", "\"value\":10220"));
        bad.add(COPY_REQUEST.replace("\"value\":\"customfield_10220\"", "\"value\":null"));
        bad.add(COPY_REQUEST.replace("\"key\":\"field\"", "\"key\":7"));
        bad.add(COPY_REQUEST.replace("\"key\":\"field\",", ""));
        bad.add(COPY_REQUEST.replace("\"key\":\"field\"", "\"key\":\"field\",\"extra\":\"x\""));
        bad.add(COPY_REQUEST.replace("[{\"key\":\"field\",\"value\":\"customfield_10220\"}]", "{\"field\":\"customfield_10220\"}"));
        bad.add(COPY_REQUEST.replace("[{\"key\":\"field\",\"value\":\"customfield_10220\"}]", "[\"field\"]"));
        bad.add(COPY_REQUEST.replace("\"expectedFingerprint\":\"" + "a".repeat(64) + "\"", "\"expectedFingerprint\":7"));
        bad.add(COPY_REQUEST.replace("\"argOverrides\":[", "\"extra\":1,\"argOverrides\":["));
        for (String request : bad) {
            try { RequestBodies.parse(request, ConfigureWorkflowRequest.class); fail(request); }
            catch (InvalidRequestException expected) { assertNotNull(expected.getMessage()); }
        }
    }

    private static String sha256(String text) throws Exception {
        StringBuilder hex = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))) hex.append(String.format("%02x", b));
        return hex.toString();
    }
    private static JsonNode tool(String name) throws Exception {
        try (InputStream in = PostFunctionToolsContractTest.class.getResourceAsStream("/llm/workflow-tools.json")) {
            assertNotNull(in);
            for (JsonNode tool : MAPPER.readTree(in)) if (name.equals(tool.get("name").textValue())) return tool;
        }
        throw new AssertionError("tool not described: " + name);
    }
    private static Set<String> names(JsonNode object) {
        Set<String> values = new TreeSet<>(); object.fieldNames().forEachRemaining(values::add); return values;
    }
    private static Set<String> strings(JsonNode array) {
        Set<String> values = new TreeSet<>(); for (JsonNode value : array) values.add(value.textValue()); return values;
    }
}
