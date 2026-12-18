package ru.rasulov.common.impl.tools;

import com.atlassian.plugin.PluginAccessor;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * omp 18.8.0 hands a connected server's {@code instructions} to the model cut at 4,000 characters
 * ({@code slice(0, 4000)} + "[truncated]", read from the executable). The rules below must be inside that head, whatever
 * is added to the long sections later; a client that delivers more does not make them less necessary.
 */
public class InstructionsDeliveryTest {
    private static final int CLIENT_LIMIT = 4000;

    @Test
    public void theRulesThatMustNeverBeLostAreInsideTheFirst4000Characters() {
        String instructions = new ToolCatalog(mock(PluginAccessor.class)).instructions();
        int previewIndex = instructions.indexOf("PREVIEW, CONFIRM, THEN WRITE");
        assertTrue("PREVIEW, CONFIRM, THEN WRITE must start at <= 3950, was " + previewIndex,
                previewIndex >= 0 && previewIndex <= 3950);
        String head = instructions.substring(0, CLIENT_LIMIT);
        String[] mustSurvive = {
                "planId is not approval",          // a yes to the shown preview is the only approval
                "start_operation",                  // the only way to write
                "PREVIEW_STALE",                    // stale: new preview, new yes
                "QUEUED/RUNNING are not completion",
                "alreadyStarted",                   // lost response: the same planId, no second create
                "never create again",
                "UNKNOWN are not success",
                "never say nothing changed",
                "never repeat the plan",
                "publishing a draft",               // global effects named before the yes
                "never guess them",                 // mappings of occupied statuses and types
                "Never make a field required",
                "set_field_required",
                "configure_workflow",
                "dryRun=true",
                "search_scriptrunner_knowledge",
                "check_scriptrunner_draft",
                "select",
                "assurance",
                "VERIFIED_ON_PAIR",
                "DOCUMENTED_ONLY",
                "SCRIPTRUNNER GROUNDING",
                "list_priorities",
                "list_issue_link_types",
                "list_issue_events",
                "lookup_principals",
                "exactly one exact match",
                "unless the user targets another Jira",
        };
        for (String rule : mustSurvive) {
            assertTrue("missing from the first " + CLIENT_LIMIT + " characters: " + rule, head.contains(rule));
        }
        assertFalse("legacy single-kind routing workaround must be gone",
                instructions.contains("kind: listener (catalog key)"));
    }

    @Test
    public void theToolIndexListsEveryPublishedToolWithItsArguments() {
        ToolCatalog catalog = new ToolCatalog(mock(PluginAccessor.class));
        String instructions = catalog.instructions();
        int index = instructions.indexOf("\nTOOL INDEX");
        assertTrue("the instructions end with a TOOL INDEX", index > instructions.indexOf("CODE MODE CLIENTS"));
        String lines = instructions.substring(index);
        for (com.fasterxml.jackson.databind.JsonNode tool : catalog.mcpTools()) {
            assertTrue("missing from the TOOL INDEX: " + tool.get("name").asText(),
                    lines.contains("\n" + tool.get("name").asText() + "("));
        }
        assertTrue("required plain argument without a mark", lines.contains("\nget_operation(operationId"));
        assertTrue("object arguments are marked {}", lines.contains("\nconfigure_workflow(")
                && lines.substring(lines.indexOf("\nconfigure_workflow(")).split("\n")[1].contains("{}"));
    }
}
