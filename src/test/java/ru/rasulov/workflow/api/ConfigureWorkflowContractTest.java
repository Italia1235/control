package ru.rasulov.workflow.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.*;

/** Public contract of the single workflow configuration operation. */
public class ConfigureWorkflowContractTest {
    @Test
    public void oneClosedPreviewContractReplacesThreeMutationTools() throws Exception {
        Set<String> names = new HashSet<>();
        JsonNode configure = null;
        try (InputStream input = getClass().getResourceAsStream("/llm/workflow-tools.json")) {
            assertNotNull(input);
            for (JsonNode tool : new ObjectMapper().readTree(input)) {
                String name = tool.path("name").asText();
                names.add(name);
                if ("configure_workflow".equals(name)) configure = tool;
            }
        }
        assertNotNull("one configure_workflow preview must support the complete domain change", configure);
        assertFalse(names.contains("create_workflow"));
        assertFalse(names.contains("configure_workflow_validators"));
        assertFalse(names.contains("configure_workflow_conditions"));
        assertFalse(names.contains("edit_workflow"));
        JsonNode schema = configure.path("input_schema");
        assertFalse(schema.path("additionalProperties").asBoolean(true));
        assertEquals(true, schema.path("properties").path("dryRun").path("enum").get(0).asBoolean());
        assertEquals(1, schema.path("properties").path("dryRun").path("enum").size());
        assertTrue(schema.path("properties").has("create"));
        assertTrue(schema.path("properties").has("existing"));
        assertFalse(schema.path("properties").has("planId"));
        assertEquals("object", schema.path("type").asText());
        assertEquals(strings("dryRun"), strings(schema.path("required")));
        assertEquals(strings("dryRun", "create", "existing", "newScreens", "transitionRules"), names(schema.path("properties")));
        assertTrue("the target choice is stated in words, not by a combinator",
                schema.path("properties").path("create").path("description").asText().contains("existing"));
        assertTrue(schema.path("properties").path("existing").path("description").asText().contains("create"));
    }

    /** The whole input schema is flat for the client: no references and no combinators. */
    @Test
    public void inputSchemaHasNoReferencesCombinatorsOrPatterns() throws Exception {
        List<String> violations = new ArrayList<>();
        collectForbidden(schema(), "$", violations);
        assertTrue("forbidden schema keywords: " + violations, violations.isEmpty());
    }

    /** Every object in the schema, at any depth, rejects unknown keys. */
    @Test
    public void everyObjectInTheInputSchemaIsClosed() throws Exception {
        List<String> open = new ArrayList<>();
        collectOpenObjects(schema(), "$", open);
        assertTrue("objects without additionalProperties:false: " + open, open.isEmpty());
    }

    /** Flattening keeps the simple limits and the required lists of the former objects. */
    @Test
    public void simpleLimitsAndRequiredListsAreKept() throws Exception {
        JsonNode properties = schema().path("properties");
        JsonNode create = properties.path("create");
        assertEquals(strings("name", "statuses", "initialStatus", "transitions"), strings(create.path("required")));
        assertEquals(255, create.path("properties").path("name").path("maxLength").asInt());
        assertEquals(1, create.path("properties").path("name").path("minLength").asInt());
        JsonNode statuses = create.path("properties").path("statuses");
        assertEquals(2, statuses.path("minItems").asInt());
        assertEquals(30, statuses.path("maxItems").asInt());
        assertEquals(strings("name"), strings(statuses.path("items").path("required")));
        assertEquals(strings("TO_DO", "IN_PROGRESS", "DONE"),
                strings(statuses.path("items").path("properties").path("category").path("enum")));
        JsonNode transitions = create.path("properties").path("transitions");
        assertEquals(1, transitions.path("minItems").asInt());
        assertEquals(100, transitions.path("maxItems").asInt());
        assertEquals(strings("name", "to", "key"), strings(transitions.path("items").path("required")));
        JsonNode existing = properties.path("existing");
        assertEquals(strings("workflow", "version", "expectedRevision"), strings(existing.path("required")));
        assertEquals(strings("ACTIVE", "DRAFT"), strings(existing.path("properties").path("version").path("enum")));
        assertEquals(strings("workflow", "version", "expectedRevision", "changes"), names(existing.path("properties")));
        JsonNode changes = existing.path("properties").path("changes");
        assertEquals(1, changes.path("minItems").asInt());
        assertEquals(100, changes.path("maxItems").asInt());
        assertEquals(strings("op"), strings(changes.path("items").path("required")));
        JsonNode change = changes.path("items").path("properties");
        assertEquals(strings("ADD_STATUS", "REPLACE_STATUS", "UPDATE_TRANSITION", "ADD_TRANSITION",
                "REMOVE_TRANSITION", "SET_INITIAL_STATUS", "UPDATE_METADATA",
                "ADD_STEP_PROPERTY", "UPDATE_STEP_PROPERTY", "REMOVE_STEP_PROPERTY", "REMOVE_STATUS"),
                strings(change.path("op").path("enum")));
        assertEquals(1, change.path("transitionKey").path("minLength").asInt());
        assertEquals(255, change.path("transitionKey").path("maxLength").asInt());
        assertTrue(change.path("transitionKey").path("description").asText().contains("ADD_TRANSITION"));
        assertEquals(strings("SET", "CLEAR", "PRESERVE"),
                strings(change.path("resolution").path("properties").path("action").path("enum")));
        assertFalse(create.path("properties").has("changes"));
        JsonNode newScreens = properties.path("newScreens");
        assertEquals(10, newScreens.path("maxItems").asInt());
        assertEquals(strings("key", "name", "fieldIds"), strings(newScreens.path("items").path("required")));
        JsonNode fieldIds = newScreens.path("items").path("properties").path("fieldIds");
        assertEquals(50, fieldIds.path("maxItems").asInt());
        assertTrue(fieldIds.path("uniqueItems").asBoolean());
        assertEquals(100, properties.path("transitionRules").path("maxItems").asInt());
    }

    /** Transition source and resolution are properties whose descriptions carry the old oneOf rules. */
    @Test
    public void transitionSourceAndResolutionAreDescribedByProperties() throws Exception {
        JsonNode transition = schema().path("properties").path("create").path("properties").path("transitions")
                .path("items").path("properties");
        assertEquals("string", transition.path("from").path("type").asText());
        assertEquals("boolean", transition.path("fromAny").path("type").asText());
        assertTrue(transition.path("from").path("description").asText().contains("fromAny"));
        assertTrue(transition.path("fromAny").path("description").asText().contains("from"));
        JsonNode resolution = transition.path("resolution");
        assertEquals(strings("object", "null"), strings(resolution.path("type")));
        assertEquals(strings("action", "value"), names(resolution.path("properties")));
        assertEquals(strings("action"), strings(resolution.path("required")));
        assertEquals(strings("SET", "CLEAR"), strings(resolution.path("properties").path("action").path("enum")));
        String value = resolution.path("properties").path("value").path("description").asText();
        assertTrue(value, value.contains("SET") && value.contains("CLEAR"));
    }

    /** One rule addresses one transition; the key kind depends on the target branch. */
    @Test
    public void transitionRuleAddressingAndScreenAreDescribedByProperties() throws Exception {
        JsonNode rule = schema().path("properties").path("transitionRules").path("items");
        assertEquals(strings("transitionKey", "actionId", "screen", "removeValidators", "removeRequiredFields", "removeConditions", "removePostFunctions", "addValidators", "addConditions", "addPostFunctions", "conditionTree"),
                names(rule.path("properties")));
        String key = rule.path("properties").path("transitionKey").path("description").asText();
        assertTrue(key, key.contains("create") && key.contains("actionId") && key.contains("ADD_TRANSITION"));
        String action = rule.path("properties").path("actionId").path("description").asText();
        assertTrue(action, action.contains("existing") && action.contains("transitionKey"));
        assertEquals(1, rule.path("properties").path("actionId").path("minimum").asInt());
        JsonNode screen = rule.path("properties").path("screen");
        assertEquals(strings("string", "object"), strings(screen.path("type")));
        assertEquals(strings("action", "screenId", "screenName", "screenKey"), names(screen.path("properties")));
        assertEquals(strings("SET", "CLEAR"), strings(screen.path("properties").path("action").path("enum")));
        assertEquals(strings("action"), strings(screen.path("required")));
        String screenText = screen.path("description").asText();
        for (String word : new String[]{"KEEP", "SET", "screenId", "screenName", "screenKey"}) {
            assertTrue(word + " in " + screenText, screenText.contains(word));
        }
        assertTrue(screenText, screenText.contains("exactly one"));
    }

    /** The target tree is flat rows: no references, no combinators, closed objects, closed enums and the limits of the contract. */
    @Test
    public void conditionTreeBlockIsFlatClosedTypedAndDescribedByProperties() throws Exception {
        JsonNode properties = schema().path("properties").path("transitionRules").path("items").path("properties");
        JsonNode tree = properties.path("conditionTree");
        assertEquals("object", tree.path("type").asText());
        assertFalse(tree.path("additionalProperties").asBoolean(true));
        assertEquals(strings("nodes"), names(tree.path("properties")));
        assertEquals(strings("nodes"), strings(tree.path("required")));
        JsonNode nodes = tree.path("properties").path("nodes");
        assertEquals("array", nodes.path("type").asText());
        assertEquals(1, nodes.path("minItems").asInt());
        assertEquals(100, nodes.path("maxItems").asInt());
        JsonNode item = nodes.path("items");
        assertEquals("object", item.path("type").asText());
        assertFalse(item.path("additionalProperties").asBoolean(true));
        assertEquals(strings("parent", "kind", "operator", "source", "template", "parameters"), names(item.path("properties")));
        assertEquals(strings("parent", "kind"), strings(item.path("required")));
        JsonNode parent = item.path("properties").path("parent");
        assertEquals("integer", parent.path("type").asText());
        assertEquals(0, parent.path("minimum").asInt());
        assertEquals(strings("GROUP", "KEEP", "LEAF"), strings(item.path("properties").path("kind").path("enum")));
        assertEquals(strings("AND", "OR"), strings(item.path("properties").path("operator").path("enum")));
        JsonNode source = item.path("properties").path("source");
        assertEquals("object", source.path("type").asText());
        assertFalse(source.path("additionalProperties").asBoolean(true));
        assertEquals(strings("path", "expectedFingerprint"), names(source.path("properties")));
        assertEquals(strings("path", "expectedFingerprint"), strings(source.path("required")));
        JsonNode path = source.path("properties").path("path");
        assertEquals("array", path.path("type").asText());
        assertEquals(20, path.path("maxItems").asInt());
        assertEquals("the root is the empty path", 0, path.path("minItems").asInt());
        assertEquals("integer", path.path("items").path("type").asText());
        assertEquals(1, path.path("items").path("minimum").asInt());
        JsonNode fingerprint = source.path("properties").path("expectedFingerprint");
        assertEquals(64, fingerprint.path("minLength").asInt());
        assertEquals(64, fingerprint.path("maxLength").asInt());
        JsonNode flat = properties.path("addConditions").path("properties").path("rules").path("items").path("properties");
        assertEquals(strings(flat.path("template").path("enum")), strings(item.path("properties").path("template").path("enum")));
        assertEquals("a leaf takes the same parameters as an addConditions rule",
                names(flat.path("parameters").path("properties")), names(item.path("properties").path("parameters").path("properties")));
        assertFalse(item.path("properties").path("parameters").path("additionalProperties").asBoolean(true));
        String text = tree.path("description").asText() + " " + nodes.path("description").asText() + " " + item.path("description").asText() + " "
                + parent.path("description").asText() + " " + item.path("properties").path("kind").path("description").asText() + " "
                + source.path("description").asText() + " " + path.path("description").asText();
        for (String word : new String[]{"depth-first", "parent", "KEEP", "GROUP", "LEAF", "get_workflow_conditions", "path", "fingerprint", "OR",
                "removeConditions", "addConditions", "100", "20", "10", "transitionKey", "once"}) {
            assertTrue(word + " in " + text, text.contains(word));
        }
        String flatText = properties.path("addConditions").path("description").asText();
        assertTrue(flatText, flatText.contains("conditionTree"));
    }

    /** The agent is told about both ways to write conditions, the danger of OR, the addresses and the protocol; nothing promises a narrowing. */
    @Test
    public void toolDescriptionsRulesAndToolsDocumentTheConditionTree() throws Exception {
        String description = null, conditionsDescription = null;
        try (InputStream input = getClass().getResourceAsStream("/llm/workflow-tools.json")) {
            for (JsonNode tool : new ObjectMapper().readTree(input)) {
                if ("configure_workflow".equals(tool.path("name").asText())) description = tool.path("description").asText();
                if ("get_workflow_conditions".equals(tool.path("name").asText())) conditionsDescription = tool.path("description").asText();
            }
        }
        assertNotNull(description);
        assertNotNull(conditionsDescription);
        for (String word : new String[]{"conditionTree", "GROUP", "KEEP", "LEAF", "OR", "WIDEN", "OTHER", "expression", "VALIDATION_ERROR",
                "UNSUPPORTED_DESCRIPTOR", "publish_workflow_draft", "start_operation", "PREVIEW_STALE", "addConditions", "removeConditions",
                "targetVersion", "DRAFT_EXISTS", "get_workflow_conditions", "consumers", "UNCHANGED", "CONDITION_EXPRESSION_BEFORE"}) {
            assertTrue(word + " in the configure_workflow description", description.contains(word));
        }
        assertFalse("conditions are no longer described as only narrowing", description.contains("ADDS only conditions that NARROW access"));
        assertFalse("a tree plan promises no narrowing", description.contains("Conditions narrow access for ALL consumers"));
        for (String word : new String[]{"expression", "COMPOUND", "OR", "parentheses", "OTHER", "conditionTree", "KEEP"}) {
            assertTrue(word + " in the get_workflow_conditions description", conditionsDescription.contains(word));
        }
        String rules, tools;
        try (InputStream input = getClass().getResourceAsStream("/llm/rules.md")) {
            rules = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        tools = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("TOOLS.md")), java.nio.charset.StandardCharsets.UTF_8);
        for (String word : new String[]{"conditionTree", "KEEP", "get_workflow_conditions", "expression", "OR", "WIDEN", "OTHER", "publish_workflow_draft"}) {
            assertTrue(word + " in rules.md", rules.contains(word));
        }
        assertFalse("rules.md no longer promises that every access change narrows", rules.contains("Access is narrowed for ALL consuming projects"));
        for (String word : new String[]{"conditionTree", "KEEP", "GROUP", "LEAF", "expression", "OR", "OTHER", "CONDITION_EXPRESSION_AFTER", "UPDATE_CONDITION_GROUP", "ADD_CONDITION_GROUP"}) {
            assertTrue(word + " in TOOLS.md", tools.contains(word));
        }
    }

    /** The example of TOOLS.md is a complete request that the server parses as written. */
    @Test
    public void theExampleOfToolsMdParsesAsWrittenIntoTheDocumentedTree() throws Exception {
        String tools = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("TOOLS.md")), java.nio.charset.StandardCharsets.UTF_8);
        String example = null;
        java.util.regex.Matcher blocks = java.util.regex.Pattern.compile("(?s)```json\\s*(.*?)```").matcher(tools);
        while (blocks.find()) if (blocks.group(1).contains("\"conditionTree\"")) { example = blocks.group(1); break; }
        assertNotNull("TOOLS.md has a json example with conditionTree", example);

        ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest request = ru.rasulov.common.impl.tools.RequestBodies.parse(example,
                ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.class);

        ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.ConditionTree tree = request.transitionRules().get(0).conditionTree();
        assertEquals(5, tree.nodes().size());
        assertEquals(Arrays.asList("GROUP", "GROUP", "LEAF", "LEAF", "LEAF"), Arrays.asList(tree.nodes().get(0).kind(), tree.nodes().get(1).kind(),
                tree.nodes().get(2).kind(), tree.nodes().get(3).kind(), tree.nodes().get(4).kind()));
        assertEquals(Arrays.asList(0, 1, 2, 2, 1), Arrays.asList(tree.nodes().get(0).parent(), tree.nodes().get(1).parent(), tree.nodes().get(2).parent(),
                tree.nodes().get(3).parent(), tree.nodes().get(4).parent()));
        assertEquals("OR", tree.nodes().get(1).operator());
        assertEquals(Boolean.TRUE, tree.nodes().get(4).parameters().invert());
    }

    @Test
    public void aConditionTreeIsParsedIntoRowsAndEveryWrongShapeIsRefusedWithItsRequestPath() throws Exception {
        String request = "{\"dryRun\":true,\"existing\":{\"workflow\":\"W\",\"version\":\"ACTIVE\",\"expectedRevision\":\"r\"},\"transitionRules\":[{\"actionId\":21,"
                + "\"conditionTree\":{\"nodes\":[{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"OR\"},"
                + "{\"parent\":1,\"kind\":\"KEEP\",\"source\":{\"path\":[1,2],\"expectedFingerprint\":\"" + "a".repeat(64) + "\"}},"
                + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"group\",\"parameters\":{\"group\":\"g\"}}]}}]}";
        ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest parsed = ru.rasulov.common.impl.tools.RequestBodies.parse(request,
                ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.class);
        List<ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.TreeNode> nodes = parsed.transitionRules().get(0).conditionTree().nodes();
        assertEquals(3, nodes.size());
        assertEquals(Arrays.asList(1, 2), nodes.get(1).source().path());
        assertEquals("g", nodes.get(2).parameters().group());
        assertNull(nodes.get(0).source());

        String at = "transitionRules[0].conditionTree.nodes[1]";
        String[][] bad = {
                {request.replace("\"parent\":1,\"kind\":\"KEEP\"", "\"parent\":\"1\",\"kind\":\"KEEP\""), at + ".parent"},
                {request.replace("\"parent\":1,\"kind\":\"KEEP\"", "\"parent\":1.0,\"kind\":\"KEEP\""), at + ".parent"},
                {request.replace("\"parent\":1,\"kind\":\"KEEP\"", "\"parent\":null,\"kind\":\"KEEP\""), at + ".parent"},
                {request.replace("\"kind\":\"KEEP\"", "\"kind\":3"), at + ".kind"},
                {request.replace("\"path\":[1,2]", "\"path\":[1,\"2\"]"), at + ".source.path"},
                {request.replace("\"path\":[1,2]", "\"path\":[1.5]"), at + ".source.path"},
                {request.replace("\"path\":[1,2]", "\"path\":\"1\""), at + ".source.path"},
                {request.replace("\"expectedFingerprint\":\"" + "a".repeat(64) + "\"", "\"expectedFingerprint\":7"), at + ".source.expectedFingerprint"},
                {request.replace("\"source\":{", "\"source\":{\"extra\":1,"), "\"extra\""},
                {request.replace("\"kind\":\"KEEP\",", "\"kind\":\"KEEP\",\"extra\":1,"), "\"extra\""},
                {request.replace("\"conditionTree\":{", "\"conditionTree\":{\"extra\":1,"), "\"extra\""},
                {request.replace("\"conditionTree\":{\"nodes\":[", "\"conditionTree\":{\"nodes\":[null,"), "transitionRules[0].conditionTree.nodes[0]"},
                {request.replace("\"conditionTree\":{\"nodes\":[", "\"conditionTree\":{\"nodes\":[5,"), "transitionRules[0].conditionTree.nodes[0]"},
                {request.replace("\"conditionTree\":{\"nodes\":[", "\"conditionTree\":{\"nodes\":{\"a\":1},\"unused\":["), "transitionRules[0].conditionTree.nodes"},
                {request.replace("\"conditionTree\":{\"nodes\":[", "\"conditionTree\":[").replace("]}}]}", "]}]}"), "conditionTree"},
                {request.replace("\"conditionTree\":{", "\"conditionTree\":null,\"x\":{"), "conditionTree"},
        };
        for (String[] c : bad) {
            try {
                ru.rasulov.common.impl.tools.RequestBodies.parse(c[0], ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.class);
                fail("accepted " + c[0]);
            } catch (ru.rasulov.common.api.exception.InvalidRequestException expected) {
                assertTrue(c[1] + " in " + expected.getMessage(), expected.getMessage().contains(c[1]));
            }
        }
    }

    /** A validator is removed by the position and fingerprint that get_workflow_validators returned; the blocks are closed and typed. */
    @Test
    public void validatorRemovalBlocksAreClosedTypedAndDescribedByProperties() throws Exception {
        JsonNode properties = schema().path("properties").path("transitionRules").path("items").path("properties");
        JsonNode removeValidators = properties.path("removeValidators");
        assertEquals("array", removeValidators.path("type").asText());
        assertEquals(20, removeValidators.path("maxItems").asInt());
        JsonNode item = removeValidators.path("items");
        assertEquals("object", item.path("type").asText());
        assertFalse(item.path("additionalProperties").asBoolean(true));
        assertEquals(strings("position", "expectedFingerprint"), names(item.path("properties")));
        assertEquals(strings("position", "expectedFingerprint"), strings(item.path("required")));
        assertEquals("integer", item.path("properties").path("position").path("type").asText());
        assertEquals(1, item.path("properties").path("position").path("minimum").asInt());
        JsonNode fingerprint = item.path("properties").path("expectedFingerprint");
        assertEquals("string", fingerprint.path("type").asText());
        assertEquals("a SHA-256 hex digest is exactly 64 characters", 64, fingerprint.path("minLength").asInt());
        assertEquals(64, fingerprint.path("maxLength").asInt());
        JsonNode removeFields = properties.path("removeRequiredFields");
        assertEquals("array", removeFields.path("type").asText());
        assertEquals(50, removeFields.path("maxItems").asInt());
        assertTrue(removeFields.path("uniqueItems").asBoolean());
        assertEquals("string", removeFields.path("items").path("type").asText());
        assertEquals(1, removeFields.path("items").path("minLength").asInt());
        String text = removeValidators.path("description").asText() + " " + item.path("description").asText();
        for (String word : new String[]{"get_workflow_validators", "position", "fingerprint", "existing", "actionId", "before", "OTHER"}) {
            assertTrue(word + " in " + text, text.contains(word));
        }
        String fieldsText = removeFields.path("description").asText();
        for (String word : new String[]{"get_workflow_validators", "conditional", "removeValidators", "existing", "actionId"}) {
            assertTrue(word + " in " + fieldsText, fieldsText.contains(word));
        }
        String adding = properties.path("addValidators").path("description").asText();
        assertTrue(adding, adding.contains("after the removals"));
    }

    /** The tool description names the removal, its refusals and the weakening of checks; post-functions stay additive. */
    @Test
    public void toolDescriptionAndRulesDescribeValidatorRemoval() throws Exception {
        JsonNode configure = null;
        try (InputStream input = getClass().getResourceAsStream("/llm/workflow-tools.json")) {
            for (JsonNode tool : new ObjectMapper().readTree(input)) if ("configure_workflow".equals(tool.path("name").asText())) configure = tool;
        }
        assertNotNull(configure);
        String description = configure.path("description").asText();
        for (String word : new String[]{"removeValidators", "removeRequiredFields", "VALIDATION_ERROR", "UNSUPPORTED_DESCRIPTOR",
                "PREVIEW_STALE", "weakens", "publish_workflow_draft", "OTHER", "get_workflow_validators"}) {
            assertTrue(word + " in the tool description", description.contains(word));
        }
        JsonNode properties = schema().path("properties").path("transitionRules").path("items").path("properties");
        assertFalse("post-functions are removable by an explicit address now", properties.path("addPostFunctions").path("description").asText().contains("Nothing is removed"));
        String transitionRules = schema().path("properties").path("transitionRules").path("description").asText()
                + " " + schema().path("properties").path("transitionRules").path("items").path("description").asText();
        assertTrue(transitionRules, transitionRules.contains("removeValidators") && transitionRules.contains("removeRequiredFields"));
        String rules;
        try (InputStream input = getClass().getResourceAsStream("/llm/rules.md")) {
            rules = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertFalse("remove is no longer forbidden outright", rules.contains("Rules remain additive: never translate replace/remove/only into additions."));
        for (String word : new String[]{"removeValidators", "removeRequiredFields", "get_workflow_validators", "never translate replace/remove/only into additions", "publish_workflow_draft"}) {
            assertTrue(word + " in rules.md", rules.contains(word));
        }
    }

    /** A condition node is removed by the path and fingerprint that get_workflow_conditions returned; the block is closed and typed. */
    @Test
    public void conditionRemovalBlockIsClosedTypedAndDescribedByProperties() throws Exception {
        JsonNode properties = schema().path("properties").path("transitionRules").path("items").path("properties");
        JsonNode removeConditions = properties.path("removeConditions");
        assertEquals("array", removeConditions.path("type").asText());
        assertEquals(20, removeConditions.path("maxItems").asInt());
        JsonNode item = removeConditions.path("items");
        assertEquals("object", item.path("type").asText());
        assertFalse(item.path("additionalProperties").asBoolean(true));
        assertEquals(strings("path", "expectedFingerprint"), names(item.path("properties")));
        assertEquals(strings("path", "expectedFingerprint"), strings(item.path("required")));
        JsonNode path = item.path("properties").path("path");
        assertEquals("array", path.path("type").asText());
        assertEquals(1, path.path("minItems").asInt());
        assertEquals(20, path.path("maxItems").asInt());
        assertEquals("integer", path.path("items").path("type").asText());
        assertEquals(1, path.path("items").path("minimum").asInt());
        JsonNode fingerprint = item.path("properties").path("expectedFingerprint");
        assertEquals("string", fingerprint.path("type").asText());
        assertEquals(64, fingerprint.path("minLength").asInt());
        assertEquals(64, fingerprint.path("maxLength").asInt());
        String text = removeConditions.path("description").asText() + " " + item.path("description").asText() + " " + path.path("description").asText();
        for (String word : new String[]{"get_workflow_conditions", "path", "fingerprint", "existing", "actionId", "before", "root", "OTHER", "group"}) {
            assertTrue(word + " in " + text, text.contains(word));
        }
        assertTrue(properties.path("addConditions").path("description").asText(), properties.path("addConditions").path("description").asText().contains("after the removals"));
    }

    /** The tool description and the rules say how conditions are removed and no longer call them add-only. */
    @Test
    public void toolDescriptionAndRulesDescribeConditionRemoval() throws Exception {
        JsonNode configure = null;
        try (InputStream input = getClass().getResourceAsStream("/llm/workflow-tools.json")) {
            for (JsonNode tool : new ObjectMapper().readTree(input)) if ("configure_workflow".equals(tool.path("name").asText())) configure = tool;
        }
        assertNotNull(configure);
        String description = configure.path("description").asText();
        for (String word : new String[]{"removeConditions", "get_workflow_conditions", "WIDENS", "NARROWS", "REMOVES_ALL", "REMOVE_CONDITION",
                "CLEAR_CONDITIONS", "NORMALIZE_CONDITION_GROUP", "REMOVE_EMPTY_CONDITION_GROUP", "VALIDATION_ERROR", "UNSUPPORTED_DESCRIPTOR",
                "PREVIEW_STALE", "restrict-to", "publish_workflow_draft"}) {
            assertTrue(word + " in the tool description", description.contains(word));
        }
        assertFalse("conditions are removable now", description.contains("conditions and post-functions only ADD"));
        JsonNode properties = schema().path("properties").path("transitionRules").path("items").path("properties");
        assertFalse("post-functions are removable by an explicit address now", properties.path("addPostFunctions").path("description").asText().contains("Nothing is removed"));
        String transitionRules = schema().path("properties").path("transitionRules").path("description").asText()
                + " " + schema().path("properties").path("transitionRules").path("items").path("description").asText();
        assertTrue(transitionRules, transitionRules.contains("removeConditions"));
        String rules;
        try (InputStream input = getClass().getResourceAsStream("/llm/rules.md")) {
            rules = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertFalse(rules.contains("Conditions and post-functions stay add-only."));
        assertFalse(rules.contains("Removing, replacing, reordering or \"leave only\" rules is unsupported"));
        for (String word : new String[]{"removeConditions", "get_workflow_conditions", "never translate replace/remove/only into additions", "WIDENS", "NARROWS", "REMOVES_ALL"}) {
            assertTrue(word + " in rules.md", rules.contains(word));
        }
    }

    /** A post-function is removed by the position and fingerprint that get_workflow_postfunctions returned; the block is closed and typed. */
    @Test
    public void postFunctionRemovalBlockIsClosedTypedAndDescribedByProperties() throws Exception {
        JsonNode properties = schema().path("properties").path("transitionRules").path("items").path("properties");
        JsonNode removePostFunctions = properties.path("removePostFunctions");
        assertEquals("array", removePostFunctions.path("type").asText());
        assertEquals(20, removePostFunctions.path("maxItems").asInt());
        JsonNode item = removePostFunctions.path("items");
        assertEquals("object", item.path("type").asText());
        assertFalse(item.path("additionalProperties").asBoolean(true));
        assertEquals(strings("position", "expectedFingerprint"), names(item.path("properties")));
        assertEquals(strings("position", "expectedFingerprint"), strings(item.path("required")));
        assertEquals("integer", item.path("properties").path("position").path("type").asText());
        assertEquals(1, item.path("properties").path("position").path("minimum").asInt());
        JsonNode fingerprint = item.path("properties").path("expectedFingerprint");
        assertEquals("string", fingerprint.path("type").asText());
        assertEquals(64, fingerprint.path("minLength").asInt());
        assertEquals(64, fingerprint.path("maxLength").asInt());
        assertFalse("the format is checked by the server, like removeValidators", fingerprint.has("pattern"));
        String text = removePostFunctions.path("description").asText() + " " + item.path("description").asText();
        for (String word : new String[]{"get_workflow_postfunctions", "position", "fingerprint", "existing", "actionId", "before", "STANDARD",
                "UNSUPPORTED_DESCRIPTOR", "UPDATE_TRANSITION", "resolution", "addPostFunctions", "removable", "OTHER"}) {
            assertTrue(word + " in " + text, text.contains(word));
        }
        String adding = properties.path("addPostFunctions").path("description").asText();
        assertTrue(adding, adding.contains("removePostFunctions") && adding.contains("after"));
    }

    /** The tool description and the rules say how post-functions are removed and no longer call them add-only. */
    @Test
    public void toolDescriptionAndRulesDescribePostFunctionRemoval() throws Exception {
        JsonNode configure = null;
        try (InputStream input = getClass().getResourceAsStream("/llm/workflow-tools.json")) {
            for (JsonNode tool : new ObjectMapper().readTree(input)) if ("configure_workflow".equals(tool.path("name").asText())) configure = tool;
        }
        assertNotNull(configure);
        String description = configure.path("description").asText();
        for (String word : new String[]{"removePostFunctions", "get_workflow_postfunctions", "REMOVE_POST_FUNCTION", "postFunctions", "STANDARD",
                "UPDATE_TRANSITION", "VALIDATION_ERROR", "UNSUPPORTED_DESCRIPTOR", "PREVIEW_STALE", "publish_workflow_draft"}) {
            assertTrue(word + " in the tool description", description.contains(word));
        }
        assertFalse(description.contains("post-functions only ADD"));
        assertFalse(description.contains("Nothing is removed, replaced or reordered"));
        String transitionRules = schema().path("properties").path("transitionRules").path("description").asText()
                + " " + schema().path("properties").path("transitionRules").path("items").path("description").asText();
        assertTrue(transitionRules, transitionRules.contains("removePostFunctions"));
        String rules;
        try (InputStream input = getClass().getResourceAsStream("/llm/rules.md")) {
            rules = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertFalse(rules.contains("Post-functions stay add-only."));
        for (String word : new String[]{"removePostFunctions", "get_workflow_postfunctions", "never translate replace/remove/only into additions", "STANDARD",
                "UPDATE_TRANSITION"}) {
            assertTrue(word + " in rules.md", rules.contains(word));
        }
    }

    /** Step properties ops and addressing rules are documented in schema and rules.md (GH-59 AC-5). */
    @Test
    public void stepPropertiesOpsAreDescribedInSchemaAndRules() throws Exception {
        JsonNode change = schema().path("properties").path("existing").path("properties").path("changes")
                .path("items").path("properties");
        assertEquals("string", change.path("propertyKey").path("type").asText());
        assertEquals(1, change.path("propertyKey").path("minLength").asInt());
        assertEquals(255, change.path("propertyKey").path("maxLength").asInt());
        assertEquals("string", change.path("propertyValue").path("type").asText());
        assertEquals(1000, change.path("propertyValue").path("maxLength").asInt());
        String rules;
        try (InputStream input = getClass().getResourceAsStream("/llm/rules.md")) {
            rules = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertTrue("ADD_STEP_PROPERTY in rules.md", rules.contains("ADD_STEP_PROPERTY"));
        assertTrue("statusId in rules.md", rules.contains("statusId"));
    }

    /** Validators are one object type; the template decides which parameters are allowed. */
    @Test
    public void validatorFormsAreDescribedByTemplateAndParameters() throws Exception {
        JsonNode validators = schema().path("properties").path("transitionRules").path("items").path("properties")
                .path("addValidators");
        JsonNode item = validators.path("items");
        assertEquals("object", item.path("type").asText());
        assertEquals(strings("template", "parameters"), names(item.path("properties")));
        assertEquals(strings("template"), strings(item.path("required")));
        assertEquals(strings("comment_required", "required_fields"),
                strings(item.path("properties").path("template").path("enum")));
        JsonNode parameters = item.path("properties").path("parameters");
        assertEquals(strings("fieldIds"), names(parameters.path("properties")));
        String text = parameters.path("description").asText();
        assertTrue(text, text.contains("required_fields") && text.contains("comment_required")
                && text.contains("fieldIds"));
        String template = item.path("properties").path("template").path("description").asText();
        assertTrue(template, template.contains("required_fields") && template.contains("parameters"));
    }

    /** Condition rules are one object type; the template decides which parameters are allowed. */
    @Test
    public void conditionFormsAreDescribedByOperatorTemplateAndParameters() throws Exception {
        JsonNode conditions = schema().path("properties").path("transitionRules").path("items").path("properties")
                .path("addConditions");
        assertEquals(strings("AND"), strings(conditions.path("properties").path("operator").path("enum")));
        JsonNode item = conditions.path("properties").path("rules").path("items");
        assertEquals(strings("template", "parameters"), strings(item.path("required")));
        assertEquals(strings("group", "project_role", "only_reporter", "only_assignee", "hide_transition", "users", "user_in_fields", "previous_status"),
                strings(item.path("properties").path("template").path("enum")));
        JsonNode parameters = item.path("properties").path("parameters");
        assertEquals(strings("group", "roles", "invert", "userKeys", "fieldIds", "statusId", "mode"), names(parameters.path("properties")));
        assertEquals("string", parameters.path("properties").path("statusId").path("type").asText());
        assertEquals(1, parameters.path("properties").path("statusId").path("minLength").asInt());
        assertEquals(18, parameters.path("properties").path("statusId").path("maxLength").asInt());
        assertFalse("the digits are checked by the server", parameters.path("properties").path("statusId").has("pattern"));
        assertEquals(strings("IMMEDIATELY_PREVIOUS", "ANY_PREVIOUS"), strings(parameters.path("properties").path("mode").path("enum")));
        assertFalse(parameters.path("additionalProperties").asBoolean());
        String text = parameters.path("description").asText();
        assertTrue(text, text.contains("group") && text.contains("project_role") && text.contains("roles"));
        assertEquals(strings("string", "integer"),
                strings(parameters.path("properties").path("roles").path("items").path("type")));
    }

    /** The tool description, the schema, rules.md and TOOLS.md say what previous_status is, how it reads the history and what it needs. */
    @Test
    public void toolDescriptionSchemaRulesAndToolsDocumentThePreviousStatusCondition() throws Exception {
        String description = null, conditionsDescription = null;
        try (InputStream input = getClass().getResourceAsStream("/llm/workflow-tools.json")) {
            for (JsonNode tool : new ObjectMapper().readTree(input)) {
                if ("configure_workflow".equals(tool.path("name").asText())) description = tool.path("description").asText();
                if ("get_workflow_conditions".equals(tool.path("name").asText())) conditionsDescription = tool.path("description").asText();
            }
        }
        assertNotNull(description);
        assertNotNull(conditionsDescription);
        for (String word : new String[]{"previous_status", "IMMEDIATELY_PREVIOUS", "ANY_PREVIOUS", "statusId", "invert", "INITIAL",
                "Checks the issue has been in a status previously", "ScriptRunner 9.46.0", "no invert", "the current stay included",
                "ADD_CONDITION", "becomes available", "list_statuses", "UNKNOWN_STATUS"}) {
            assertTrue(word + " in the configure_workflow description", description.contains(word));
        }
        assertFalse("previous_status is not evaluated by Control any more", description.contains("Control plugin"));
        for (String word : new String[]{"PREVIOUS_STATUS", "statusId", "statusName", "mode", "no inverted", "IMMEDIATELY_PREVIOUS", "ANY_PREVIOUS",
                "Checks the issue has been in a status previously"}) {
            assertTrue(word + " in the get_workflow_conditions description", conditionsDescription.contains(word));
        }
        JsonNode item = schema().path("properties").path("transitionRules").path("items").path("properties").path("addConditions")
                .path("properties").path("rules").path("items");
        String text = item.path("properties").path("template").path("description").asText() + " "
                + item.path("properties").path("parameters").path("description").asText() + " "
                + item.path("properties").path("parameters").path("properties").path("invert").path("description").asText();
        for (String word : new String[]{"previous_status", "statusId", "mode"}) assertTrue(word + " in " + text, text.contains(word));
        String rules, tools;
        try (InputStream input = getClass().getResourceAsStream("/llm/rules.md")) {
            rules = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        tools = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("TOOLS.md")), java.nio.charset.StandardCharsets.UTF_8);
        for (String word : new String[]{"previous_status", "IMMEDIATELY_PREVIOUS", "ANY_PREVIOUS", "statusId", "It has no invert",
                "Checks the issue has been in a status previously"}) {
            assertTrue(word + " in rules.md", rules.contains(word));
        }
        assertFalse(rules.contains("evaluated by the Control plugin"));
        for (String word : new String[]{"previous_status", "PREVIOUS_STATUS", "IMMEDIATELY_PREVIOUS", "ANY_PREVIOUS", "statusId"}) {
            assertTrue(word + " in TOOLS.md", tools.contains(word));
        }
    }

    @Test
    public void structuralChangesParserDistinguishesOmissionFromInvalidBlocks() throws Exception {
        ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest absent = parseExisting("");
        assertNull(absent.existing().changes());
        for (String changes : new String[]{"null", "[]", "{}", "\"wrong\"", "[null]",
                "[{\"op\":\"UPDATE_METADATA\"},null]"}) {
            assertInvalidExisting("\"changes\":" + changes, "existing.changes");
        }
        String oversized = "[" + String.join(",", java.util.Collections.nCopies(101,
                "{\"op\":\"UPDATE_METADATA\",\"description\":\"d\"}")) + "]";
        assertInvalidExisting("\"changes\":" + oversized, "existing.changes");
        assertInvalidExisting("\"changes\":[null]", "existing.changes[0]");
        assertInvalidExisting("\"changes\":[{\"op\":\"ADD_TRANSITION\",\"transitionKey\":42}]",
                "existing.changes[0].transitionKey");
        assertInvalidExisting("\"changes\":[{\"op\":\"UPDATE_METADATA\",\"unknown\":true}]",
                "unknown");
        assertInvalidExisting("\"unknown\":true", "unknown");
    }

    @Test
    public void structuralParserKeepsStepTransitionAndScreenKeyNamespacesSeparate() throws Exception {
        String json = "{\"dryRun\":true,\"existing\":{\"workflow\":\"Flow\",\"version\":\"ACTIVE\","
                + "\"expectedRevision\":\"rev\",\"changes\":["
                + "{\"op\":\"ADD_STATUS\",\"statusId\":\"10\",\"clientKey\":\"same\"},"
                + "{\"op\":\"ADD_TRANSITION\",\"transitionKey\":\"same\",\"name\":\"Return\","
                + "\"source\":{\"clientKey\":\"same\"},\"targetStepId\":1,\"resolution\":{\"action\":\"CLEAR\"}}]},"
                + "\"newScreens\":[{\"key\":\"same\",\"name\":\"Return form\",\"fieldIds\":[\"assignee\"]}],"
                + "\"transitionRules\":[{\"transitionKey\":\"same\",\"screen\":{\"action\":\"SET\",\"screenKey\":\"same\"},"
                + "\"addValidators\":[{\"template\":\"required_fields\",\"parameters\":{\"fieldIds\":[\"assignee\"]}}]}]}";
        ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest request =
                ru.rasulov.common.impl.tools.ToolArguments.parse(new ObjectMapper().readTree(json),
                        ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.class);
        assertEquals("same", request.existing().changes().get(0).getClientKey());
        assertEquals("same", request.existing().changes().get(1).getTransitionKey());
        assertEquals("same", request.existing().changes().get(1).getSource().getClientKey());
        assertEquals("same", request.transitionRules().get(0).transitionKey());
        assertNull(request.transitionRules().get(0).actionId());
        assertEquals("same", request.transitionRules().get(0).screen().screenKey());
        assertEquals("same", request.newScreens().get(0).key());
        assertEquals("required_fields", request.transitionRules().get(0).addValidators().get(0).template());
    }

    @Test
    public void createParserStillRejectsStructuralChangesAndScreenDeclarationsRejectScreenKey() throws Exception {
        for (String json : new String[]{
                "{\"dryRun\":true,\"create\":{\"name\":\"Flow\",\"changes\":[{\"op\":\"UPDATE_METADATA\"}]}}",
                "{\"dryRun\":true,\"newScreens\":[{\"key\":\"form\",\"screenKey\":\"form\",\"name\":\"Form\",\"fieldIds\":[]}]}"}) {
            try {
                ru.rasulov.common.impl.tools.ToolArguments.parse(new ObjectMapper().readTree(json),
                        ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.class);
                fail("unknown fields must not be silently ignored: " + json);
            } catch (ru.rasulov.common.api.exception.InvalidRequestException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains(
                        json.contains("\"create\"") ? "changes" : "screenKey"));
            }
        }
    }

    private static ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest parseExisting(String properties)
            throws Exception {
        String json = "{\"dryRun\":true,\"existing\":{\"workflow\":\"Flow\",\"version\":\"ACTIVE\","
                + "\"expectedRevision\":\"rev\"" + (properties.isEmpty() ? "" : "," + properties) + "}}";
        return ru.rasulov.common.impl.tools.ToolArguments.parse(new ObjectMapper().readTree(json),
                ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.class);
    }

    private static void assertInvalidExisting(String properties, String path) throws Exception {
        try {
            parseExisting(properties);
            fail("invalid existing properties accepted: " + properties);
        } catch (ru.rasulov.common.api.exception.InvalidRequestException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(path));
        }
    }

    @Test
    public void commentRequiredSettingsScreenRuleIsDocumentedInRulesAndWorkflowCatalog() throws Exception {
        String rules;
        try (InputStream input = getClass().getResourceAsStream("/llm/rules.md")) {
            assertNotNull(input);
            rules = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertTrue("rules.md must explain comment_required settings screen substitution",
                rules.contains("screenSource") && rules.contains("SETTINGS") && rules.contains("TRANSITION_SCREEN_MISSING"));

        JsonNode configure = null;
        try (InputStream input = getClass().getResourceAsStream("/llm/workflow-tools.json")) {
            assertNotNull(input);
            for (JsonNode tool : new ObjectMapper().readTree(input)) {
                if ("configure_workflow".equals(tool.path("name").asText())) configure = tool;
            }
        }
        assertNotNull(configure);
        String toolDesc = configure.path("description").asText();
        assertTrue("configure_workflow description must document Control settings screen substitution",
                toolDesc.contains("screenSource") && toolDesc.contains("SETTINGS") && toolDesc.contains("TRANSITION_SCREEN_MISSING"));

        String templateDesc = configure.path("input_schema").path("properties").path("transitionRules")
                .path("items").path("properties").path("addValidators").path("items").path("properties")
                .path("template").path("description").asText();
        assertTrue("comment_required template description must instruct omitting screen so Control substitutes from settings",
                templateDesc.contains("screenSource") && templateDesc.contains("SETTINGS") && templateDesc.contains("TRANSITION_SCREEN_MISSING"));
    }

    private JsonNode schema() throws Exception {
        try (InputStream input = getClass().getResourceAsStream("/llm/workflow-tools.json")) {
            assertNotNull(input);
            for (JsonNode tool : new ObjectMapper().readTree(input)) {
                if ("configure_workflow".equals(tool.path("name").asText())) return tool.path("input_schema");
            }
        }
        throw new AssertionError("configure_workflow is not described");
    }

    private static final Set<String> FORBIDDEN = new HashSet<>(Arrays.asList(
            "$defs", "$ref", "oneOf", "anyOf", "allOf", "not", "if", "then", "else", "pattern"));

    /** Walks schemas only: names under {@code properties} are property names, not keywords. */
    private static void collectForbidden(JsonNode schema, String path, List<String> violations) {
        for (Iterator<String> it = schema.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            JsonNode value = schema.get(key);
            if ("properties".equals(key)) {
                for (Iterator<String> names = value.fieldNames(); names.hasNext(); ) {
                    String name = names.next();
                    collectForbidden(value.get(name), path + ".properties." + name, violations);
                }
                continue;
            }
            if (FORBIDDEN.contains(key)) violations.add(path + "." + key);
            if (value.isObject()) collectForbidden(value, path + "." + key, violations);
            else if (value.isArray()) {
                for (int index = 0; index < value.size(); index++) {
                    if (value.get(index).isObject()) collectForbidden(value.get(index), path + "." + key + "[" + index + "]", violations);
                }
            }
        }
    }

    private static void collectOpenObjects(JsonNode schema, String path, List<String> open) {
        boolean object = schema.has("properties") || "object".equals(schema.path("type").asText())
                || strings(schema.path("type")).contains("object");
        if (object && !(schema.has("additionalProperties") && !schema.path("additionalProperties").asBoolean(true))) {
            open.add(path);
        }
        for (Iterator<String> it = schema.path("properties").fieldNames(); it.hasNext(); ) {
            String name = it.next();
            collectOpenObjects(schema.path("properties").get(name), path + ".properties." + name, open);
        }
        if (schema.path("items").isObject()) collectOpenObjects(schema.path("items"), path + ".items", open);
    }

    private static Set<String> strings(String... values) {
        return new TreeSet<>(Arrays.asList(values));
    }

    private static Set<String> strings(JsonNode array) {
        Set<String> values = new TreeSet<>();
        if (array.isTextual()) values.add(array.asText());
        else for (JsonNode value : array) values.add(value.asText());
        return values;
    }

    private static Set<String> names(JsonNode object) {
        Set<String> names = new TreeSet<>();
        for (Iterator<String> it = object.fieldNames(); it.hasNext(); ) names.add(it.next());
        return names;
    }

}
