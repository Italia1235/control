package ru.rasulov.common.impl.tools;

import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/** Keeps {@code TOOLS.md} in step with the published tools of {@code llm/*-tools.json}. */
public class ToolsDocumentationTest {

    private static final Pattern TOOL_HEADING = Pattern.compile("(?m)^#{3,4} `([a-z0-9_]+)`");

    private ToolCatalog catalog;
    private String toolsMd;

    @Before
    public void setUp() throws IOException {
        catalog = new ToolCatalog(mock(PluginAccessor.class));
        toolsMd = new String(Files.readAllBytes(Paths.get("TOOLS.md")), StandardCharsets.UTF_8);
    }

    @Test
    public void everyPublishedToolIsDescribedInToolsMd() {
        List<String> missing = new ArrayList<String>();
        for (JsonNode tool : catalog.mcpTools()) {
            String name = tool.get("name").textValue();
            if (!toolsMd.contains("`" + name + "`")) missing.add(name);
        }
        assertTrue("published tools missing from TOOLS.md: " + missing, missing.isEmpty());
    }

    @Test
    public void everyToolHeadingInToolsMdNamesAPublishedTool() {
        List<String> unknown = new ArrayList<String>();
        Matcher heading = TOOL_HEADING.matcher(toolsMd);
        while (heading.find()) {
            if (!catalog.isPublished(heading.group(1))) unknown.add(heading.group(1));
        }
        assertTrue("TOOLS.md headings that are not published tools: " + unknown, unknown.isEmpty());
    }

    @Test
    public void toolsMdDocumentsWorkflowStepProperties() {
        for (String token : new String[]{"jira.issue.editable", "jira.permission.", "STEP_STATUS_MISMATCH",
                "PROTECTED_PROPERTY"}) {
            assertTrue(token + " missing from TOOLS.md", toolsMd.contains(token));
        }
    }
}
