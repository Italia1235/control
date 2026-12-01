package ru.rasulov.customfields.impl.screen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.customfields.api.dto.screen.Recommendation;
import ru.rasulov.customfields.api.dto.screen.ScreenCandidate;
import ru.rasulov.customfields.api.dto.screen.ScreenExclusion;
import ru.rasulov.customfields.api.dto.screen.ScreenPlan;
import ru.rasulov.customfields.api.dto.screen.ScreenPlanRequest;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

/**
 * Read-only continuation bound to the complete observed selection, not a mutable list offset.
 * <p>
 * A plan without an anchor and without a project filter keeps the original format {@code 1}: version, field,
 * recommendation, fingerprint, last screen. A plan with either carries the hash of that part of the request as well
 * (format {@code 2}), so a cursor never moves to another anchor or filter and stays short at any filter size.
 */
final class ScreenPlanCursor {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ActionPlanCodec CODEC = new ActionPlanCodec();
    private static final String HASH = "[0-9a-f]{64}";

    private ScreenPlanCursor() { }

    static String fingerprint(ScreenPlan plan, Object membership) {
        com.fasterxml.jackson.databind.node.ObjectNode tree = MAPPER.createObjectNode();
        tree.put("plan", MAPPER.valueToTree(plan));
        tree.put("membership", MAPPER.valueToTree(membership));
        normalize(tree, "");
        return CODEC.fingerprint(tree);
    }

    /** Empty for a plan without anchor and filter; else the hash of the anchor and the filter as they were asked. */
    static String scope(ScreenPlanRequest request) {
        if (!request.isAnchored() && !request.isFiltered()) return "";
        ObjectNode tree = MAPPER.createObjectNode();
        tree.put("anchor", request.getAnchorFieldId());
        if (request.getProjects() != null) {
            List<String> projects = new ArrayList<String>(request.getProjects());
            Collections.sort(projects);
            ArrayNode array = tree.putArray("projects");
            for (String project : projects) array.add(project);
        }
        if (request.getExclude() != null) {
            List<JsonNode> exclusions = new ArrayList<JsonNode>();
            for (ScreenExclusion exclusion : request.getExclude()) {
                ObjectNode one = MAPPER.createObjectNode();
                one.put("project", exclusion.getProject());
                List<String> types = new ArrayList<String>(exclusion.getIssueTypes());
                Collections.sort(types);
                ArrayNode array = one.putArray("issueTypes");
                for (String type : types) array.add(type);
                exclusions.add(one);
            }
            exclusions.sort(Comparator.comparing(JsonNode::toString));
            ArrayNode array = tree.putArray("exclude");
            for (JsonNode one : exclusions) array.add(one);
        }
        return CODEC.fingerprint(tree);
    }

    static String next(String fieldId, Recommendation filter, String scope, String fingerprint, long lastId) {
        String payload = scope.isEmpty()
                ? "1\n" + fieldId + "\n" + filterName(filter) + "\n" + fingerprint + "\n" + lastId
                : "2\n" + fieldId + "\n" + filterName(filter) + "\n" + scope + "\n" + fingerprint + "\n" + lastId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    static int start(String cursor, String fieldId, Recommendation filter, String scope, String fingerprint,
                     List<ScreenCandidate> selected) {
        String[] parts;
        long lastId;
        String cursorScope;
        try {
            if (cursor.length() > 512) throw new IllegalArgumentException();
            parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\n", -1);
            boolean scoped = parts.length == 6 && "2".equals(parts[0]);
            if (!scoped && !(parts.length == 5 && "1".equals(parts[0]))) throw new IllegalArgumentException();
            if (!parts[parts.length - 2].matches(HASH) || (scoped && !parts[3].matches(HASH))) {
                throw new IllegalArgumentException();
            }
            cursorScope = scoped ? parts[3] : "";
            lastId = Long.parseLong(parts[parts.length - 1]);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("Invalid screen cursor. Restart plan_field_screens without cursor.");
        }
        if (!fieldId.equals(parts[1]) || !filterName(filter).equals(parts[2]) || !scope.equals(cursorScope)) {
            throw new InvalidRequestException("Screen cursor belongs to another field, recommendation filter, anchor or "
                    + "project filter. Restart without cursor.");
        }
        if (!fingerprint.equals(parts[parts.length - 2])) {
            throw new InvalidRequestException("Screen selection changed. Discard previous pages and restart plan_field_screens without cursor.");
        }
        for (int i = 0; i < selected.size(); i++) {
            if (selected.get(i).getScreenId() == lastId && i + 1 < selected.size()) return i + 1;
        }
        throw new InvalidRequestException("Invalid screen cursor position. Restart plan_field_screens without cursor.");
    }


    private static String filterName(Recommendation filter) {
        return filter == null ? "" : filter.name();
    }

    /** Preserve tab order (first-tab writes depend on it); other DTO arrays are unordered sets. */
    private static void normalize(JsonNode node, String property) {
        if (node.isObject()) {
            for (Iterator<String> names = node.fieldNames(); names.hasNext();) {
                String name = names.next();
                normalize(node.get(name), name);
            }
        } else if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            List<JsonNode> values = new ArrayList<JsonNode>(array.size());
            for (JsonNode value : array) {
                normalize(value, property);
                values.add(value);
            }
            if (!"tabs".equals(property) && !"screens".equals(property)) {
                values.sort(Comparator.comparing(JsonNode::toString));
                array.removeAll();
                for (JsonNode value : values) array.add(value);
            }
        }
    }
}
