package ru.rasulov.customfields.impl.screen;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import ru.rasulov.common.api.dto.screen.FieldPlace;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.customfields.api.dto.screen.AddToScreensRequest;
import ru.rasulov.customfields.api.dto.screen.AddToScreensResponse;
import ru.rasulov.customfields.api.dto.screen.ScreenTarget;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.FIELD;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.ANCHOR;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.ids;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.targets;

/**
 * AC-1 (LOCAL-021): a call without {@code ensurePlacement} and {@code placement} answers byte for byte as before.
 * Two golden records, both taken from the code of baseline 9bce92bf0493b41cd2fb3305d6180ffa14a7f977 by running
 * {@link #record()} there (a {@code git archive} copy outside the project; see {@code PROVENANCE.txt} next to the
 * wire files), never regenerated from the code under test:
 * <ul>
 * <li>{@code /golden/LOCAL-021-baseline/*.json}: the previews and applies exactly as the MCP server writes them
 * (its mapper settings, property order included), compared as strings after masking the plan id and the expiry;</li>
 * <li>{@code /golden/add-field-to-screens-baseline.json}: requests, layouts, fingerprints and error texts as a tree.</li>
 * </ul>
 * This class uses only the API that existed at the baseline.
 */
public class AddFieldToScreensGoldenTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** The settings of {@code McpServer.MAPPER}: what an answer looks like on the wire. */
    private static final ObjectMapper WIRE = new ObjectMapper()
            .configure(MapperFeature.AUTO_DETECT_GETTERS, false)
            .configure(MapperFeature.AUTO_DETECT_IS_GETTERS, false)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private static final String WIRE_DIRECTORY = "/golden/LOCAL-021-baseline/";
    static final List<String> WIRE_NAMES = Arrays.asList("plain-preview", "plain-applied", "positioned-preview", "positioned-applied");
    /** The only two values that differ from run to run; nothing else is masked. */
    private static final Pattern PLAN_ID = Pattern.compile("\"planId\":\"[^\"]*\"");
    private static final Pattern EXPIRES_AT = Pattern.compile("\"expiresAt\":\\d+");

    /** What one run of the scenario produced: the tree record and the answers as wire strings. */
    static final class Recording {
        final ObjectNode json = JSON.createObjectNode();
        final Map<String, String> wire = new LinkedHashMap<>();
    }

    @Test
    public void callsWithoutThePlacementModeAnswerAsTheBaselineDid() throws Exception {
        JsonNode golden;
        try (InputStream in = AddFieldToScreensGoldenTest.class.getResourceAsStream("/golden/add-field-to-screens-baseline.json")) {
            assertNotNull("golden file is missing", in);
            golden = JSON.readTree(in);
        }
        Recording recording = record();
        // the text round trip gives the same numeric node types (int, not long) as the recorded file
        ObjectNode actual = (ObjectNode) JSON.readTree(recording.json.toString());
        for (java.util.Iterator<String> names = actual.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            assertEquals(name, golden.get(name), actual.get(name));
        }
        assertEquals("the golden has no key the scenario no longer produces", actual.size(), golden.size() - 1);
        assertEquals("the scenario produces the answers the wire golden records", WIRE_NAMES, new ArrayList<>(recording.wire.keySet()));
    }

    /** AC-1 byte for byte: the answer as the MCP server writes it, property order included. */
    @Test
    public void theAnswersOnTheWireAreTheBaselineStringsAfterMaskingThePlanIdAndTheExpiry() throws Exception {
        Recording recording = record();
        for (String name : WIRE_NAMES) {
            assertEquals(name, masked(golden(name)), masked(recording.wire.get(name)));
        }
    }

    /** The wire golden is a string comparison: a tree comparison would have accepted a reordered answer. */
    @Test
    public void aDifferentPropertyOrderIsNotTheBaselineAnswerAlthoughItIsTheSameTree() throws Exception {
        for (String file : WIRE_NAMES) {
            String golden = golden(file);
            for (boolean inResult : new boolean[] {true, false}) {
                ObjectNode tree = (ObjectNode) JSON.readTree(golden);
                ObjectNode owner = inResult ? (ObjectNode) tree.get("fields").get(0).get("results").get(0) : tree;
                String name = owner.fieldNames().next();
                JsonNode value = owner.remove(name);
                owner.set(name, value);
                String reordered = WIRE.writeValueAsString(tree);
                String what = file + (inResult ? ": first property of the first result" : ": first property of the answer");
                assertEquals(what + " (same tree: a JsonNode comparison would pass)", JSON.readTree(golden), JSON.readTree(reordered));
                assertDiffers(what + " (different bytes: the string comparison must fail)", masked(golden), masked(reordered));
            }
        }
    }

    /** Only the two dynamic values are masked: any other change of the answer stays visible. */
    @Test
    public void theMaskHidesNothingButThePlanIdAndTheExpiry() throws Exception {
        String golden = golden("plain-preview");
        assertEquals(golden.replaceAll("\"planId\":\"[^\"]*\"", "\"planId\":\"<plan>\"").replaceAll("\"expiresAt\":\\d+", "\"expiresAt\":\"<expiry>\""),
                masked(golden));
        assertDiffers("changed", masked(golden), masked(golden.replace("WOULD_ADD", "WOULD_MOVE")));
        assertDiffers("changed", masked(golden), masked(golden.replace("\"name\":\"Plain\"", "\"name\":\"Other\"")));
        assertDiffers("changed", masked(golden), masked(golden.replace("\"dryRun\":true", "\"dryRun\":false")));
        assertEquals(masked(golden), masked(golden.replaceAll("\"planId\":\"[^\"]*\"", "\"planId\":\"another\"")));
    }

    private static void assertDiffers(String message, String left, String right) {
        assertFalse(message, left.equals(right));
    }

    private static String golden(String name) throws IOException {
        try (InputStream in = AddFieldToScreensGoldenTest.class.getResourceAsStream(WIRE_DIRECTORY + name + ".json")) {
            assertNotNull("wire golden is missing: " + name, in);
            return new String(readAll(in), StandardCharsets.UTF_8);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int read; (read = in.read(buffer)) >= 0; ) out.write(buffer, 0, read);
        return out.toByteArray();
    }

    static String masked(String wire) {
        Matcher plan = PLAN_ID.matcher(wire);
        String withoutPlan = plan.replaceAll("\"planId\":\"<plan>\"");
        return EXPIRES_AT.matcher(withoutPlan).replaceAll("\"expiresAt\":\"<expiry>\"");
    }

    /** The whole recorded scenario: requests, previews, applies, layouts, plan fingerprints and error texts. */
    static Recording record() throws Exception {
        ScreenWorld world = new ScreenWorld();
        try {
            Recording recording = new Recording();
            ObjectNode out = recording.json;
            // 90 plain add; 91 present; 92 present on a second tab; 95 missing screen; 94 no tabs
            world.screen(90, "Plain", world.tab(901, "Field Tab", "summary", ANCHOR));
            world.screen(91, "Present", world.tab(911, "Field Tab", "summary", FIELD));
            world.screen(92, "Second tab", world.tab(921, "Main", "summary"), world.tab(922, "Details", "labels", FIELD));
            world.screen(94, "No tabs");
            AddToScreensRequest plain = new AddToScreensRequest(ids(FIELD), true, targets(90, 91, 92, 95, 94));
            out.set("plainRequest", JSON.valueToTree(plain));
            AddToScreensResponse plainPreview = world.service.addToScreens(plain);
            out.set("plainPreview", masked(plainPreview));
            recording.wire.put("plain-preview", WIRE.writeValueAsString(plainPreview));
            out.put("plainFingerprint", world.plans.find("add_field_to_screens", "admin", plainPreview.getPlanId()).getFingerprint());
            AddToScreensResponse plainApplied = world.apply(plainPreview);
            out.set("plainApplied", masked(plainApplied));
            recording.wire.put("plain-applied", WIRE.writeValueAsString(plainApplied));
            out.set("plainLayouts", layouts(world, 90, 91, 92));

            // positioned: AFTER the anchor, an anchor that is not there, FIRST, a named tab, a missing tab
            world.screen(93, "After anchor", world.tab(931, "Main", "summary", ANCHOR, "description"));
            world.screen(96, "Bad anchor", world.tab(961, "Main", "summary"));
            world.screen(97, "First", world.tab(971, "Main", "summary", "description"));
            world.screen(98, "Named tab", world.tab(981, "Main", "summary"), world.tab(982, "Details", "description"));
            List<ScreenTarget> positioned = new ArrayList<>();
            positioned.add(new ScreenTarget(93L, null, FieldPlace.AFTER, ANCHOR));
            positioned.add(new ScreenTarget(96L, null, FieldPlace.BEFORE, "customfield_77777"));
            positioned.add(new ScreenTarget(97L, null, FieldPlace.FIRST, null));
            positioned.add(new ScreenTarget(98L, "details", FieldPlace.LAST, null));
            positioned.add(new ScreenTarget(98L, null, null, null));
            positioned.add(new ScreenTarget(97L, "Nope", null, null));
            AddToScreensRequest positionedRequest = new AddToScreensRequest(ids("10500"), true, positioned);
            out.set("positionedRequest", JSON.valueToTree(positionedRequest));
            AddToScreensResponse positionedPreview = world.service.addToScreens(positionedRequest);
            out.set("positionedPreview", masked(positionedPreview));
            recording.wire.put("positioned-preview", WIRE.writeValueAsString(positionedPreview));
            out.put("positionedFingerprint",
                    world.plans.find("add_field_to_screens", "admin", positionedPreview.getPlanId()).getFingerprint());
            AddToScreensResponse positionedApplied = world.apply(positionedPreview);
            out.set("positionedApplied", masked(positionedApplied));
            recording.wire.put("positioned-applied", WIRE.writeValueAsString(positionedApplied));
            out.set("positionedLayouts", layouts(world, 93, 96, 97, 98));

            out.set("stale", JSON.valueToTree(world.service.addToScreens(new AddToScreensRequest(null, false, null, "unknown"))));
            out.set("errors", errors(world));
            return recording;
        } finally {
            world.close();
        }
    }

    private static ObjectNode errors(ScreenWorld world) {
        ObjectNode errors = JSON.createObjectNode();
        errors.put("noFields", message(world, new AddToScreensRequest(ids(), true, targets(1))));
        errors.put("noScreens", message(world, new AddToScreensRequest(ids(FIELD), true, targets())));
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 51; i++) many.add("customfield_" + (20000 + i));
        errors.put("tooManyFields", message(world, new AddToScreensRequest(many, true, targets(1))));
        long[] screens101 = new long[101];
        for (int i = 0; i < screens101.length; i++) screens101[i] = 1000 + i;
        errors.put("tooManyScreens", message(world, new AddToScreensRequest(ids(FIELD), true, targets(screens101))));
        long[] screens200 = new long[200];
        for (int i = 0; i < screens200.length; i++) screens200[i] = 2000 + i;
        errors.put("twoHundredScreensWithoutTheMode", message(world, new AddToScreensRequest(ids(FIELD), true, targets(screens200))));
        List<String> eleven = new ArrayList<>();
        for (int i = 0; i < 11; i++) eleven.add("customfield_" + (30000 + i));
        long[] screens46 = new long[46];
        for (int i = 0; i < screens46.length; i++) screens46[i] = 3000 + i;
        errors.put("tooManyAdditions", message(world, new AddToScreensRequest(eleven, true, targets(screens46))));
        errors.put("unknownField", message(world, new AddToScreensRequest(ids("customfield_99999"), true, targets(90))));
        errors.put("repeatedField", message(world, new AddToScreensRequest(ids(FIELD, "10500"), true, targets(90))));
        errors.put("emptyField", message(world, new AddToScreensRequest(ids(" "), true, targets(90))));
        errors.put("noDryRun", message(world, new AddToScreensRequest(ids(FIELD), (Boolean) null, targets(90), null)));
        errors.put("previewWithPlanId", message(world, new AddToScreensRequest(ids(FIELD), true, targets(90), "p")));
        errors.put("applyWithFields", message(world, new AddToScreensRequest(ids(FIELD), false, targets(90), "p")));
        errors.put("applyWithoutPlanId", message(world, new AddToScreensRequest(null, false, null, " ")));
        return errors;
    }

    private static String message(ScreenWorld world, AddToScreensRequest request) {
        try {
            world.service.addToScreens(request);
            return "NO ERROR";
        } catch (InvalidRequestException e) {
            return e.getMessage();
        }
    }

    private static ObjectNode layouts(ScreenWorld world, long... screenIds) {
        ObjectNode layouts = JSON.createObjectNode();
        for (long id : screenIds) layouts.set(String.valueOf(id), JSON.valueToTree(world.layout(id)));
        return layouts;
    }

    /** The response as a tree with the two values that differ from run to run replaced by a marker. */
    private static JsonNode masked(AddToScreensResponse response) {
        ObjectNode node = JSON.valueToTree(response);
        if (!node.get("planId").isNull()) node.put("planId", "<plan>");
        if (!node.get("expiresAt").isNull()) node.put("expiresAt", "<expiry>");
        return node;
    }
}
