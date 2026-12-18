package ru.rasulov.workflow.impl.edit;

import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.workflow.api.ScriptSourceReader;
import ru.rasulov.workflow.api.dto.edit.ScriptSourceView;
import ru.rasulov.workflow.impl.ScriptSourceTools;

import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** AC-6: the catalog entry, the routing of both call modes, and the instructions that send a model to the tool. */
public class ScriptSourceToolsContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FINGERPRINT = "ab".repeat(32);

    private final ScriptSourceReader reader = mock(ScriptSourceReader.class);
    private final ScriptSourceView view = new ScriptSourceView("FILE", "x.groovy", "/r", "text", 4, false, false,
            null, null, null, null, null);
    private ToolCatalog catalog;
    private ToolCall tool;

    @Before
    public void setUp() {
        catalog = new ToolCatalog(mock(PluginAccessor.class));
        tool = new ScriptSourceTools(reader).tools().get("get_script_source");
    }

    @Test
    public void theToolIsPublishedReadOnlyAndNotADomainMutation() {
        JsonNode entry = entry();

        assertTrue(catalog.isPublished("get_script_source"));
        assertFalse(catalog.isDomainMutation("get_script_source"));
        assertTrue(entry.path("annotations").path("readOnlyHint").booleanValue());
        assertTrue(entry.path("annotations").has("openWorldHint"));
        assertFalse(entry.path("annotations").path("openWorldHint").booleanValue());
        String title = entry.path("annotations").path("title").textValue();
        assertTrue(title, title != null && !title.isBlank() && !title.equals("get_script_source"));
        assertEquals(title, catalog.title("get_script_source"));
    }

    @Test
    public void theSchemaIsClosedAndHasNoRequiredArgumentBecauseTheServerChecksTheModes() {
        JsonNode schema = entry().get("inputSchema");
        JsonNode properties = schema.get("properties");

        assertEquals("object", schema.path("type").textValue());
        assertFalse(schema.path("additionalProperties").booleanValue());
        assertTrue(schema.has("additionalProperties"));
        assertEquals(0, schema.path("required").size());
        assertEquals(Set.of("scriptPath", "workflow", "version", "actionId", "ruleType", "fingerprint"), names(properties));
        assertEquals("string", properties.path("scriptPath").path("type").textValue());
        assertEquals(1, properties.path("scriptPath").path("minLength").intValue());
        assertEquals(1000, properties.path("scriptPath").path("maxLength").intValue());
        assertEquals(1, properties.path("workflow").path("minLength").intValue());
        assertEquals(255, properties.path("workflow").path("maxLength").intValue());
        assertEquals("[\"ACTIVE\",\"DRAFT\"]", properties.path("version").path("enum").toString());
        assertEquals("integer", properties.path("actionId").path("type").textValue());
        assertEquals("[\"VALIDATOR\",\"CONDITION\",\"POST_FUNCTION\"]", properties.path("ruleType").path("enum").toString());
        assertEquals("^[0-9a-f]{64}$", properties.path("fingerprint").path("pattern").textValue());
    }

    @Test
    public void theDescriptionExplainsBothModesTheLimitsAndWhatIsNotFollowed() {
        String description = entry().path("description").textValue();

        for (String needed : new String[]{"scriptPath", "workflow", "version", "actionId", "ruleType", "fingerprint",
                "plugin.script.roots", ".groovy", ".java", "INLINE", "FILE", "truncated", "length", "redacted",
                "100,000", "SCRIPT_PATH_OUTSIDE_ROOTS", "RULE_HAS_NO_SCRIPT", "import"}) {
            assertTrue("the description does not mention " + needed, description.contains(needed));
        }
    }

    @Test
    public void aScriptPathGoesToTheFileReader() throws Exception {
        when(reader.readFile("com/acme/Helper.groovy")).thenReturn(view);

        Object result = tool.call(args("{\"scriptPath\":\"com/acme/Helper.groovy\"}"));

        assertSame(view, result);
        verify(reader).readFile("com/acme/Helper.groovy");
        verifyNoMoreInteractions(reader);
    }

    @Test
    public void aRuleAddressGoesToTheRuleReaderWithEveryPart() throws Exception {
        when(reader.readRule("Support", "DRAFT", 31, "POST_FUNCTION", FINGERPRINT)).thenReturn(view);

        Object result = tool.call(args("{\"workflow\":\"Support\",\"version\":\"DRAFT\",\"actionId\":31,"
                + "\"ruleType\":\"POST_FUNCTION\",\"fingerprint\":\"" + FINGERPRINT + "\"}"));

        assertSame(view, result);
        verify(reader).readRule("Support", "DRAFT", 31, "POST_FUNCTION", FINGERPRINT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    public void mixedIncompleteEmptyAndWronglyTypedCallsAreRefusedWithTheHintAndNothingIsRead() throws Exception {
        String hint = "Pass either scriptPath, or workflow+version+actionId+ruleType+fingerprint";
        String address = "\"workflow\":\"Support\",\"version\":\"ACTIVE\",\"actionId\":11,\"ruleType\":\"VALIDATOR\","
                + "\"fingerprint\":\"" + FINGERPRINT + "\"";
        for (String call : new String[]{
                "{}",
                "{\"scriptPath\":\"a.groovy\"," + address + "}",
                "{\"scriptPath\":\"a.groovy\",\"workflow\":\"Support\"}",
                "{\"scriptPath\":\"a.groovy\",\"actionId\":11}",
                "{\"workflow\":\"Support\",\"version\":\"ACTIVE\",\"actionId\":11,\"ruleType\":\"VALIDATOR\"}",
                "{\"workflow\":\"Support\"}",
                "{\"version\":\"ACTIVE\"}",
                "{\"actionId\":11}",
                "{\"scriptPath\":null}"}) {
            try {
                tool.call(args(call));
                fail("accepted " + call);
            } catch (InvalidRequestException expected) {
                assertTrue(call + ": " + expected.getMessage(), expected.getMessage().contains(hint));
            }
        }
        for (String call : new String[]{
                "{\"scriptPath\":7}",
                "{\"workflow\":\"Support\",\"version\":\"ACTIVE\",\"actionId\":\"11\",\"ruleType\":\"VALIDATOR\",\"fingerprint\":\"" + FINGERPRINT + "\"}"}) {
            try {
                tool.call(args(call));
                fail("accepted " + call);
            } catch (InvalidRequestException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("must be"));
            }
        }
        verifyNoInteractions(reader);
    }

    @Test
    public void unknownArgumentsAreRefused() throws Exception {
        for (String call : new String[]{"{\"scriptPath\":\"a.groovy\",\"encoding\":\"UTF-8\"}",
                "{\"scriptPath\":\"a.groovy\",\"maxChars\":10}"}) {
            try {
                tool.call(args(call));
                fail("accepted " + call);
            } catch (InvalidRequestException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().startsWith("Unknown argument"));
            }
        }
        verifyNoInteractions(reader);
    }

    @Test
    public void theInstructionsSendAModelToTheToolAfterTheMandatoryRulesAndTheIndexListsIt() {
        String instructions = catalog.instructions();
        int rule = instructions.indexOf("get_script_source");
        String line = instructions.substring(instructions.lastIndexOf('\n', rule) + 1,
                instructions.indexOf('\n', rule) < 0 ? instructions.length() : instructions.indexOf('\n', rule));

        assertTrue("the rule is beyond the first 4000 characters that clients keep", rule > 4000);
        assertTrue("the rule follows the WORKFLOW rule about post-functions",
                rule > instructions.indexOf("get_workflow_postfunctions"));
        assertTrue(line, line.contains("get_workflow_validators") || line.contains("get_workflow_*"));
        assertTrue(line, line.contains("[REDACTED]") && line.contains("truncated"));
        assertTrue(instructions, instructions.contains("\nget_script_source(scriptPath?, workflow?, version?, actionId?, "
                + "ruleType?, fingerprint?)\n"));
    }

    private JsonNode entry() {
        for (JsonNode candidate : catalog.mcpTools()) {
            if ("get_script_source".equals(candidate.path("name").textValue())) return candidate;
        }
        throw new AssertionError("get_script_source is not in the catalog");
    }

    private static JsonNode args(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    private static Set<String> names(JsonNode object) {
        Set<String> values = new TreeSet<String>();
        object.fieldNames().forEachRemaining(values::add);
        return values;
    }
}
