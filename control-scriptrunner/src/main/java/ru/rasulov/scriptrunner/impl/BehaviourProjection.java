package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.ScriptRedaction;
import ru.rasulov.scriptrunner.impl.BehaviourSnapshot.Overlap;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Condition;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Configuration;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Field;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Inventory;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Mapping;
import ru.rasulov.scriptrunner.impl.BehaviourSource.MappingKind;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Script;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ScriptKind;
import ru.rasulov.scriptrunner.impl.BehaviourTools.Query;

import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Projects only the requested page, within the compact JSON budget of MCP content[0].text. */
final class BehaviourProjection {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final int PAGE_CHARS = 48_000;
    private static final int SCRIPT_CHARS = 2_000;
    private static final int OVERSIZE_NAME_CHARS = 500;

    private BehaviourProjection() { }

    static ObjectNode render(Inventory inventory, Query query) {
        var snapshot = new BehaviourSnapshot(inventory, query);
        var selected = snapshot.selected();
        int total = selected.size();
        int index = Math.min(query.offset(), total);
        int end = index + Math.min(query.limit(), total - index);
        ObjectNode result = JSON.objectNode().put("scriptRunnerVersion", inventory.version())
                .put("verifiedFormat", inventory.verifiedFormat()).put("total", total)
                .put("offset", query.offset()).put("limit", query.limit()).putNull("nextOffset");
        var rows = result.putArray("behaviours");
        int remaining = PAGE_CHARS - result.toString().length();
        while (index < end) {
            int comma = rows.isEmpty() ? 0 : 1;
            // Replace the four characters of null only if there are more rows after this one.
            int cursor = index + 1 == total ? 0 : Integer.toString(index + 1).length() - 4;
            var budget = new Budget(remaining - comma - cursor);
            Configuration config = selected.get(index);
            Overlap overlap = snapshot.overlaps(config);
            boolean unsupported = config.initialiser().unsupported()
                    || config.fields().stream().anyMatch(field -> field.script().unsupported());
            ObjectNode row = row(config, overlap, unsupported, query, budget, false);
            if (row == null) {
                if (!rows.isEmpty()) break;
                budget.remaining = remaining - cursor;
                row = row(config, overlap, unsupported, query, budget, true);
            }
            rows.add(row);
            remaining = budget.remaining + cursor;
            index++;
        }
        if (index < total) result.put("nextOffset", index);
        return result;
    }

    private static ObjectNode row(Configuration config, Overlap overlap, boolean unsupported, Query query,
                                  Budget budget, boolean truncated) {
        ObjectNode row = JSON.objectNode().put("id", config.id())
                .put("name", truncated ? prefix(config.name(), OVERSIZE_NAME_CHARS) : config.name())
                .put("disabled", config.disabled()).put("shared", config.shared())
                .put("hasUnsupportedScripts", unsupported).put("overlapCount", overlap.count())
                .put("truncated", truncated);
        var scopes = row.putArray("mappings");
        var fields = row.putArray("fields");
        var overlapIds = row.putArray("overlapIds");
        if (truncated) row.put("mappingCount", config.mappings().size()).put("fieldCount", config.fields().size());
        row.set("initialiser", script(config.initialiser(), query.includeDetails()));
        if (!budget.take(row.toString().length())) {
            if (!truncated) return null;
            row.put("name", "");
            row.set("initialiser", script(config.initialiser(), false));
            if (!budget.take(row.toString().length())) {
                throw new InvalidRequestException("A Behaviour identifier exceeds the JSON page budget.");
            }
        }
        for (String id : overlap.ids()) {
            if (!budget.append(overlapIds, JSON.textNode(id))) {
                if (!truncated) return null;
                break;
            }
        }
        if (truncated) {
            appendPrefixes(config, query, budget, scopes, fields);
        } else {
            for (Mapping mapping : config.mappings()) {
                if (!budget.append(scopes, mapping(mapping))) return null;
            }
            for (Field field : config.fields()) {
                if (!appendField(fields, field, query.includeDetails(), budget)) return null;
            }
        }
        return row;
    }

    private static void appendPrefixes(Configuration config, Query query, Budget budget,
                                       ArrayNode scopes, ArrayNode fields) {
        var mappings = query.projectId() == null && query.issueType() == null ? config.mappings().iterator()
                : prioritise(config.mappings(), mapping -> BehaviourSnapshot.matchesProjectMapping(mapping, query));
        var rules = query.field() == null ? config.fields().iterator()
                : prioritise(config.fields(), field -> query.field().equals(field.id()));
        boolean moreMappings = mappings.hasNext();
        boolean moreFields = rules.hasNext();
        // Leave both prefixes a chance to fit, rather than spending the entire budget on one list.
        while (moreMappings || moreFields) {
            if (moreMappings) moreMappings = budget.append(scopes, mapping(mappings.next())) && mappings.hasNext();
            if (moreFields) {
                Field field = rules.next();
                boolean added = appendField(fields, field, query.includeDetails(), budget)
                        || (query.includeDetails() && appendField(fields, field, false, budget));
                moreFields = added && rules.hasNext();
            }
        }
    }

    private static <T> Iterator<T> prioritise(List<T> values, Predicate<T> preferred) {
        return Stream.concat(values.stream().filter(preferred), values.stream().filter(preferred.negate())).iterator();
    }

    private static ObjectNode mapping(Mapping mapping) {
        var scope = JSON.objectNode().put("kind", mapping.kind().name());
        return mapping.kind() == MappingKind.PROJECT
                ? scope.put("projectId", mapping.scopeId()).put("issueTypeId", mapping.typeId())
                : scope.put("serviceDeskId", mapping.scopeId()).put("requestTypeId", mapping.typeId());
    }

    private static boolean appendField(ArrayNode fields, Field field, boolean details, Budget budget) {
        var rule = JSON.objectNode().put("id", field.id()).put("hidden", field.hidden())
                .put("required", field.required()).put("readOnly", field.readOnly())
                .put("whenCount", field.when().size()).put("exceptCount", field.except().size());
        rule.set("script", script(field.script(), details));
        var when = details ? rule.putArray("when") : null;
        var except = details ? rule.putArray("except") : null;
        int before = budget.remaining;
        if (!budget.take(rule.toString().length() + (fields.isEmpty() ? 0 : 1))) return false;
        if (details && !(appendConditions(when, field.when(), budget) && appendConditions(except, field.except(), budget))) {
            budget.remaining = before;
            return false;
        }
        fields.add(rule);
        return true;
    }

    private static boolean appendConditions(ArrayNode array, List<Condition> conditions, Budget budget) {
        for (Condition condition : conditions) {
            var node = JSON.objectNode().put("kind", condition.kind());
            if (condition.roleId() != null) node.put("value", condition.roleId());
            else node.put("unsupported", true);
            if (!budget.append(array, node)) return false;
        }
        return true;
    }

    private static ObjectNode script(Script script, boolean details) {
        var node = JSON.objectNode().put("kind", script.kind().name()).put("unsupported", script.unsupported());
        if (details && script.value() != null) {
            var safe = ScriptRedaction.redactValue(script.value());
            String text = prefix(safe.text(), SCRIPT_CHARS);
            node.put(script.kind() == ScriptKind.INLINE ? "text" : "scriptPath", text)
                    .put("redacted", safe.redacted()).put("truncated", text.length() != safe.text().length());
        }
        return node;
    }

    private static String prefix(String text, int limit) {
        if (text.length() <= limit) return text;
        if (Character.isSurrogatePair(text.charAt(limit - 1), text.charAt(limit))) limit--;
        return text.substring(0, limit);
    }

    private static final class Budget {
        private int remaining;

        private Budget(int remaining) { this.remaining = remaining; }

        private boolean take(int size) {
            if (size > remaining) return false;
            remaining -= size;
            return true;
        }

        private boolean append(ArrayNode array, JsonNode element) {
            // Jackson's compact tree JSON uses the same escaping as McpServer for these nodes.
            if (!take(element.toString().length() + (array.isEmpty() ? 0 : 1))) return false;
            array.add(element);
            return true;
        }
    }
}
