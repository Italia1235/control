package ru.rasulov.common.impl.tools;

import com.atlassian.plugin.PluginAccessor;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/** GH-42: response-protocol rules (mixed reply, repeated Groovy, reindex in the report, repeated KB search) per section. */
public class ResponseProtocolRulesTest {
    private static final List<String> HEADINGS = Arrays.asList("PREVIEW, CONFIRM, THEN WRITE", "OPERATIONS", "REPORTING",
            "SCRIPTRUNNER DRAFT VERIFICATION", "SCRIPTRUNNER GROUNDING", "CODE MODE CLIENTS");

    private static String section(String instructions, String heading) {
        String[] lines = instructions.split("\\r?\\n", -1);
        StringBuilder body = new StringBuilder();
        boolean inside = false;
        for (String line : lines) {
            if (line.equals(heading)) {
                inside = true;
            } else if (inside && (HEADINGS.contains(line) || line.equals("TOOL INDEX"))) {
                break;
            } else if (inside) {
                body.append(line).append('\n');
            }
        }
        assertTrue("section not found: " + heading, inside);
        return body.toString();
    }

    private static void assertOnceIn(String instructions, String heading, String... markers) {
        String body = section(instructions, heading);
        for (String marker : markers) {
            assertEquals("'" + marker + "' must occur exactly once in the whole rules", 1, count(instructions, marker));
            assertTrue("'" + marker + "' must be inside " + heading, body.contains(marker));
        }
    }

    private static int count(String text, String marker) {
        int count = 0;
        for (int at = text.indexOf(marker); at >= 0; at = text.indexOf(marker, at + marker.length())) {
            count++;
        }
        return count;
    }

    @Test
    public void everyMarkerIsInItsOwnSectionExactlyOnce() {
        String instructions = new ToolCatalog(mock(PluginAccessor.class)).instructions();
        assertOnceIn(instructions, "PREVIEW, CONFIRM, THEN WRITE", "\"ok, but change X\"",
                "A step that X changes is not approved",
                "Never send the same call with the same arguments twice in one batch");
        assertOnceIn(instructions, "REPORTING", "Never repeat an unchanged Groovy block or setup instruction",
                "reindexRecommended");
        assertOnceIn(instructions, "SCRIPTRUNNER DRAFT VERIFICATION", "Search again only after KB_VERSION_CHANGED");
    }

    @Test
    public void everySectionHeadingIsItsOwnLine() {
        String instructions = new ToolCatalog(mock(PluginAccessor.class)).instructions();
        for (String heading : HEADINGS) {
            assertTrue("heading line missing: " + heading,
                    Arrays.stream(instructions.split("\\r?\\n")).collect(Collectors.toList()).contains(heading));
        }
    }
}
