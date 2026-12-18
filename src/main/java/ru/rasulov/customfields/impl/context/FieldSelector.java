package ru.rasulov.customfields.impl.context;

import com.atlassian.jira.issue.CustomFieldManager;
import com.atlassian.jira.issue.fields.CustomField;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import ru.rasulov.common.api.LookupLimits;
import ru.rasulov.common.api.dto.Immutables;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Exact id or name lookup, including names displayed in the current user's Jira locale. */
@Named
public class FieldSelector {
    public enum ErrorCode { VALIDATION_ERROR, UNKNOWN_FIELD, AMBIGUOUS_FIELD }
    private final CustomFieldManager fields;

    @Inject
    public FieldSelector(@ComponentImport CustomFieldManager fields) {
        this.fields = fields;
    }

    public CustomField resolve(String nameOrId) {
        fields.refresh();
        String text = nameOrId == null ? "" : nameOrId.trim();
        if (text.isEmpty()) throw new Failure(ErrorCode.VALIDATION_ERROR,
                "A custom field must be given by its exact name or id, not blank.", null, null);
        if (digits(text) || text.startsWith("customfield_")) {
            String id = digits(text) ? "customfield_" + text : text;
            CustomField field = fields.getCustomFieldObject(id);
            if (field == null) throw new Failure(ErrorCode.UNKNOWN_FIELD,
                    "No custom field has the id '" + text + "'. Check the id with the user; do not guess.", null, null);
            return field;
        }
        Collection<CustomField> originals = fields.getCustomFieldObjectsByNameIgnoreCase(text);
        if (originals != null && !originals.isEmpty()) {
            if (originals.size() == 1) return originals.iterator().next();
            throw ambiguous(text, new ArrayList<>(originals));
        }

        List<CustomField> matches = new ArrayList<>();
        List<String> suggestions = new ArrayList<>();
        String needle = text.toLowerCase(Locale.ROOT);
        for (CustomField field : fields.getCustomFieldObjects()) {
            String displayedName = field.getName(); // Jira resolves this in the current user's locale.
            if (text.equalsIgnoreCase(displayedName)) {
                matches.add(field);
            } else {
                String name = field.getUntranslatedName();
                if (contains(name, needle) || contains(displayedName, needle)) {
                    String label = field.getId() + ": " + name;
                    suggestions.add(Objects.equals(name, displayedName) ? label : label + " (" + displayedName + ")");
                }
            }
        }
        if (matches.size() == 1) return matches.get(0);
        if (matches.size() > 1) throw ambiguous(text, matches);
        Collections.sort(suggestions);
        throw new Failure(ErrorCode.UNKNOWN_FIELD, "No custom field has the exact name '" + text
                + "'. Ask the user for the name or id, or to choose a suggested id. Do not guess a translation.", null,
                suggestions.isEmpty() ? null : suggestions.subList(0, Math.min(LookupLimits.MAX_SUGGESTIONS, suggestions.size())));
    }

    private static Failure ambiguous(String text, List<CustomField> matches) {
        matches.sort(Comparator.comparing(CustomField::getId));
        return new Failure(ErrorCode.AMBIGUOUS_FIELD,
                "Several custom fields match '" + text + "'. Show every candidate and ask the user to choose its id.",
                matches, null);
    }

    private static boolean contains(String name, String needle) {
        return name != null && name.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static boolean digits(String text) {
        if (text.isEmpty()) return false;
        for (int i = 0; i < text.length(); i++) if (!Character.isDigit(text.charAt(i))) return false;
        return true;
    }

    public static final class Failure extends RuntimeException {
        private final ErrorCode code;
        private final List<CustomField> candidates;
        private final List<String> suggestions;
        private Failure(ErrorCode code, String message, List<CustomField> candidates, List<String> suggestions) {
            super(message, null, false, false);
            this.code = code;
            this.candidates = Immutables.listOf(candidates);
            this.suggestions = suggestions == null ? null : Immutables.listOf(suggestions);
        }
        public ErrorCode getCode() { return code; }
        public List<CustomField> getCandidates() { return candidates; }
        public List<String> getSuggestions() { return suggestions; }
    }
}
