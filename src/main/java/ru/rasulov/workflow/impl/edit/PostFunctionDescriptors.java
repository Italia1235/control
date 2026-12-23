package ru.rasulov.workflow.impl.edit;

import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.DescriptorFactory;
import com.opensymphony.workflow.loader.FunctionDescriptor;
import com.opensymphony.workflow.loader.ResultDescriptor;
import ru.rasulov.common.impl.ScriptRedaction;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The supported post-functions as they stand in the unconditional result of a workflow descriptor: Jira's Update Issue
 * Field, Assign to Reporter and Assign to Current User. Recognition, read-out, idempotence and insertion. Knows only the
 * descriptor. A function in another form than the captured one is never interpreted and never rewritten.
 */
final class PostFunctionDescriptors {

    static final String UPDATE_CLASS = DescriptorFacts.UPDATE_FIELD_FUNCTION;
    static final String REPORTER_CLASS = "com.atlassian.jira.workflow.function.issue.AssignToReporterFunction";
    static final String CURRENT_USER_CLASS = "com.atlassian.jira.workflow.function.issue.AssignToCurrentUserFunction";
    static final String FIRE_EVENT_CLASS = "com.atlassian.jira.workflow.function.event.FireIssueEventFunction";
    /** The module keys Jira's UI writes next to {@code class.name} of the two assign functions (captured on the stand). */
    static final String REPORTER_MODULE = "com.atlassian.jira.plugin.system.workflowassigntoreporter-function";
    static final String CURRENT_USER_MODULE = "com.atlassian.jira.plugin.system.workflowassigntocurrentuser-function";
    /** The module key of Update Issue Field: accepted next to its arguments when present, never written (the stand's 381 functions have none). */
    static final String UPDATE_MODULE = "com.atlassian.jira.plugin.system.workflowupdate-issue-field-function";

    private static final String TYPE_CLASS = "class";
    private static final String ARG_CLASS = "class.name";
    private static final String ARG_CANNED = "canned-script";
    private static final String ARG_MODULE = "full.module.key";
    private static final String ARG_FUNCTION_ID = "FIELD_FUNCTION_ID";
    private static final String ARG_FIELD = "field.name";
    private static final String ARG_VALUE = "field.value";
    private static final String ARG_EVENT_TYPE_ID = "eventTypeId";
    private static final Set<String> UPDATE_ARGS = Set.of(ARG_CLASS, ARG_FIELD, ARG_VALUE);
    private static final Set<String> ASSIGN_ARGS = Set.of(ARG_CLASS);
    private static final Set<String> STANDARD = Set.of(
            "com.atlassian.jira.workflow.function.issue.IssueCreateFunction",
            "com.atlassian.jira.workflow.function.issue.UpdateIssueStatusFunction",
            "com.atlassian.jira.workflow.function.misc.CreateCommentFunction",
            "com.atlassian.jira.workflow.function.issue.GenerateChangeHistoryFunction",
            "com.atlassian.jira.workflow.function.issue.IssueReindexFunction",
            "com.atlassian.jira.workflow.function.event.FireIssueEventFunction");
    private static final int SHOWN_VALUE = 60;
    private static final int SHOWN_KEY = 100;

    enum Kind { UPDATE_ISSUE_FIELD, ASSIGN_TO_REPORTER, ASSIGN_TO_CURRENT_USER, STANDARD, OTHER }

    enum Outcome { ADD, UNCHANGED, CONFLICT, UNSUPPORTED }

    /** Why a function is not removed by {@code removePostFunctions}; NONE when it may be removed. */
    enum Refusal { NONE, STANDARD, RESOLUTION_WRITER }

    /** One post-function of the unconditional result; {@code fieldId} and {@code value} only for UPDATE_ISSUE_FIELD. */
    record Entry(int position, Kind kind, String className, String cannedScript, String fieldId, String value,
                 FunctionDescriptor function) { }

    static final String SCRIPT_PLUGIN_CLASS = "com.onresolve.jira.groovy.GroovyFunctionPlugin";
    private static final String CUSTOM_SCRIPT = "com.onresolve.scriptrunner.canned.jira.workflow.postfunctions.CustomScriptFunction";
    /**
     * The only arguments {@code copy_existing.argOverrides} may replace, by the exact descriptor type, class.name and canned-script of the
     * source: Control cannot know what an argument of any other function means, so it may carry code.
     */
    private static final Map<List<String>, Set<String>> REPLACEABLE = Map.of(
            List.of(TYPE_CLASS, SCRIPT_PLUGIN_CLASS, CUSTOM_SCRIPT), Set.of("field"));

    /** The keys that may be replaced in a copy of the function, empty when none may. */
    static Set<String> replaceableArgs(String type, Map<String, String> args) {
        // Arrays.asList: any of the three may be absent, which List.of refuses.
        return REPLACEABLE.getOrDefault(java.util.Arrays.asList(type, args.get(ARG_CLASS), args.get(ARG_CANNED)), Set.of());
    }

    /** Why nothing of the function may be replaced; type, class.name and canned-script are shown, argument values never. */
    static String irreplaceableReason(String type, Map<String, String> args) {
        if (!TYPE_CLASS.equals(type)) return "the function " + (type == null || type.isEmpty() ? "has no type" : "has type '" + escaped(type) + "'")
                + ", not 'class', so its arguments are not replaced";
        String className = args.get(ARG_CLASS);
        if (className == null || className.isEmpty()) return "the function has no class.name, so its arguments are not replaced";
        if (!SCRIPT_PLUGIN_CLASS.equals(className)) return "arguments of the function " + escaped(className) + " cannot be replaced through Control";
        String canned = args.get(ARG_CANNED);
        return "arguments of GroovyFunctionPlugin are replaced only when canned-script is CustomScriptFunction, and here "
                + (canned == null || canned.isEmpty() ? "there is no canned-script" : "it is '" + escaped(canned) + "'");
    }

    /**
     * One line that hides nothing: backslash, quote, line feed, carriage return and tab as two characters; every other control, format,
     * surrogate, private, unassigned or separator code point but the plain space, and the listed blank or invisible code points of other
     * categories (fillers, variation selectors, the blank braille pattern), as the codes of its UTF-16 units.
     */
    static String escaped(String value) {
        StringBuilder text = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); ) {
            int code = value.codePointAt(i), next = i + Character.charCount(code);
            switch (code) {
                case '\\' -> text.append("\\\\");
                case '\'' -> text.append("\\'");
                case '\n' -> text.append("\\n");
                case '\r' -> text.append("\\r");
                case '\t' -> text.append("\\t");
                default -> {
                    if (code != ' ' && invisible(code)) for (int unit = i; unit < next; unit++) text.append(String.format("\\u%04x", (int) value.charAt(unit)));
                    else text.appendCodePoint(code);
                }
            }
            i = next;
        }
        return text.toString();
    }

    /** A key of the request as a refusal shows it: at most 100 characters, never half a surrogate pair, then {@link #escaped}. */
    static String shownKey(String key) {
        if (key.length() <= SHOWN_KEY) return escaped(key);
        int end = Character.isHighSurrogate(key.charAt(SHOWN_KEY - 1)) ? SHOWN_KEY - 1 : SHOWN_KEY;
        return escaped(key.substring(0, end)) + "\u2026";
    }

    private static boolean invisible(int code) {
        // Drawn as nothing or blank although their category (Mn, Lo, So) says otherwise.
        if (code == 0x034F || code == 0x2800 || code == 0x3164 || code == 0xFFA0
                || code >= 0x115F && code <= 0x1160 || code >= 0x17B4 && code <= 0x17B5 || code >= 0x180B && code <= 0x180F
                || code >= 0xFE00 && code <= 0xFE0F || code >= 0xE0100 && code <= 0xE01EF) return true;
        return switch (Character.getType(code)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
                    Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR -> true;
            default -> false;
        };
    }

    /**
     * An OTHER function of the same workflow to copy: its descriptor {@code type}, {@code name} and the arguments
     * {@code args} that the copy gets: the source's in the source's order (the order of an XML round trip depends on it) with
     * {@code argOverrides} applied and {@code FIELD_FUNCTION_ID}, if the source has one, replaced by a new id.
     */
    record Copy(int fromActionId, int fromPosition, String type, String name, Map<String, String> args,
                Map<String, String> overrides, Map<String, String> sourceArgs) {
        /** The preview text of the copy without the position it is inserted at; the script text never appears, only a script file path. */
        String label() {
            StringBuilder text = new StringBuilder("copy_existing ").append(simple(args.get(ARG_CLASS)));
            String canned = args.get(ARG_CANNED);
            if (canned != null && !canned.isEmpty()) text.append(' ').append(simple(canned));
            String path = RuleDescriptorSupport.scriptOf(args).scriptPath();
            if (path != null) text.append(" script ").append(shown(ScriptRedaction.redactValue(path).text()));
            return text.append(" copied from ").append(fromActionId).append(" position ").append(fromPosition).toString();
        }

        /** {@code ; argOverrides key 'old' -> 'new', ...} in key order, both values in full and {@link #escaped}; empty without overrides. */
        String overridesText() {
            if (overrides.isEmpty()) return "";
            List<String> parts = new ArrayList<String>();
            for (Map.Entry<String, String> entry : new java.util.TreeMap<String, String>(overrides).entrySet()) {
                parts.add(entry.getKey() + " '" + escaped(RuleDescriptorSupport.shownArg(entry.getKey(), sourceArgs.get(entry.getKey()))) + "' -> '"
                        + escaped(RuleDescriptorSupport.shownArg(entry.getKey(), entry.getValue())) + "'");
            }
            return "; argOverrides " + String.join(", ", parts);
        }

        /** Whether the function is the same one: {@code type}, {@code name} and arguments, never {@code FIELD_FUNCTION_ID}. */
        boolean sameAs(FunctionDescriptor function) {
            if (!java.util.Objects.equals(type, function.getType()) || !java.util.Objects.equals(named(name), named(function.getName()))) return false;
            return comparable(args).equals(comparable(function.getArgs()));
        }

        /** Jira reads an absent name as an empty one; both are no name. */
        static String named(String name) { return name == null || name.isEmpty() ? null : name; }

        private static Map<String, String> comparable(Map<?, ?> source) {
            Map<String, String> result = new java.util.TreeMap<String, String>();
            for (Map.Entry<?, ?> entry : source.entrySet()) {
                if (!ARG_FUNCTION_ID.equals(entry.getKey())) result.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
            return result;
        }
    }

    /** What a request asks for; {@code kind} is one of the three supported kinds, or OTHER with {@code copy}. */
    record Candidate(Kind kind, String fieldId, String value, Copy copy) {
        static Candidate update(String fieldId, String value) { return new Candidate(Kind.UPDATE_ISSUE_FIELD, fieldId, value, null); }
        static Candidate reporter() { return new Candidate(Kind.ASSIGN_TO_REPORTER, null, null, null); }
        static Candidate currentUser() { return new Candidate(Kind.ASSIGN_TO_CURRENT_USER, null, null, null); }
        static Candidate copy(Copy copy) { return new Candidate(Kind.OTHER, null, null, copy); }

        /** The template name with its parameters, for previews and refusals. */
        String label() {
            return switch (kind) {
                case UPDATE_ISSUE_FIELD -> "update_issue_field " + fieldId + "='" + shown(value) + "'";
                case ASSIGN_TO_REPORTER -> "assign_to_reporter";
                case ASSIGN_TO_CURRENT_USER -> "assign_to_current_user";
                case OTHER -> copy.label();
                default -> throw new IllegalStateException(kind.name());
            };
        }
    }

    record Check(Outcome outcome, String reason) { }

    /** Where an added function went: 1-based {@code position} and the simple class name it now precedes (null at the end). */
    record Placement(int position, String before) { }

    private PostFunctionDescriptors() { }

    // ---- removal -------------------------------------------------------------------------------------------------

    /** Whether the function may be removed by address: never a system function of Jira, never a resolution writer. */
    static Refusal removalRefusal(Entry entry) {
        if (entry.kind() == Kind.STANDARD) return Refusal.STANDARD;
        if (DescriptorFacts.writesResolution(entry.function())) return Refusal.RESOLUTION_WRITER;
        return Refusal.NONE;
    }

    /**
     * Removes the functions at the given 1-based positions of the unconditional result, highest position first so that the
     * others keep theirs; returns them in ascending order. Nothing is removed unless every position exists and none is refused.
     */
    static List<Entry> remove(ActionDescriptor action, Collection<Integer> positions) {
        List<Entry> chosen = new ArrayList<Entry>();
        for (Entry entry : read(action)) {
            if (!positions.contains(entry.position())) continue;
            Refusal refusal = removalRefusal(entry);
            if (refusal != Refusal.NONE) {
                throw new IllegalStateException("The post-function at position " + entry.position() + " ("
                        + simple(entry.className()) + ") cannot be removed: " + refusal);
            }
            chosen.add(entry);
        }
        if (chosen.size() != positions.size()) throw new IllegalStateException("A position is outside the post-functions of the transition: " + positions);
        List<FunctionDescriptor> functions = functions(action);
        for (int i = chosen.size() - 1; i >= 0; i--) functions.remove(chosen.get(i).position() - 1);
        return chosen;
    }

    /** Whether the removed function is the one the candidate would add: the same assign kind, or the same field with the same value. */
    static boolean matches(Entry removed, Candidate candidate) {
        if (removed.kind() != candidate.kind()) return false;
        if (candidate.copy() != null) return candidate.copy().sameAs(removed.function());
        return removed.kind() != Kind.UPDATE_ISSUE_FIELD
                || (candidate.fieldId().equals(removed.fieldId()) && candidate.value().equals(removed.value()));
    }

    // ---- reading ------------------------------------------------------------------------------------------------

    /** The post-functions of the unconditional result in descriptor order; empty when there is no such result. */
    static List<Entry> read(ActionDescriptor action) {
        List<Entry> entries = new ArrayList<Entry>();
        int position = 0;
        for (FunctionDescriptor function : functions(action)) {
            Kind kind = kind(function);
            position++;
            boolean update = kind == Kind.UPDATE_ISSUE_FIELD;
            String canned = text(function, ARG_CANNED);
            if (canned != null && canned.isEmpty()) canned = null;
            entries.add(new Entry(position, kind, className(function), canned, update ? text(function, ARG_FIELD) : null,
                    update ? text(function, ARG_VALUE) : null, function));
        }
        return entries;
    }

    static Kind kind(FunctionDescriptor function) {
        String className = className(function);
        if (className == null) return Kind.OTHER;
        if (STANDARD.contains(className)) return Kind.STANDARD;
        if (!TYPE_CLASS.equals(function.getType())) return Kind.OTHER;
        if (UPDATE_CLASS.equals(className)) return updateForm(function) ? Kind.UPDATE_ISSUE_FIELD : Kind.OTHER;
        if (REPORTER_CLASS.equals(className)) return assignForm(function, REPORTER_MODULE) ? Kind.ASSIGN_TO_REPORTER : Kind.OTHER;
        if (CURRENT_USER_CLASS.equals(className)) {
            return assignForm(function, CURRENT_USER_MODULE) ? Kind.ASSIGN_TO_CURRENT_USER : Kind.OTHER;
        }
        return Kind.OTHER;
    }

    /**
     * Event type id fired by Jira's standard {@code FireIssueEventFunction} in the transition's unconditional result,
     * or {@code null} when the transition has conditional results, no or duplicated {@code FireIssueEventFunction} in
     * {@code unconditional-result}, or a missing/non-numeric {@code eventTypeId}. Action-level post-functions are
     * ignored.
     */
    static Long firedEventTypeId(ActionDescriptor action) {
        if (action == null || DescriptorFacts.hasConditionalResults(action) || action.getUnconditionalResult() == null) {
            return null;
        }
        Long found = null;
        for (FunctionDescriptor function : functions(action)) {
            if (function == null || function.getArgs() == null
                    || !TYPE_CLASS.equals(function.getType()) || !FIRE_EVENT_CLASS.equals(className(function))) {
                continue;
            }
            if (found != null) {
                return null;
            }
            String raw = text(function, ARG_EVENT_TYPE_ID);
            if (raw == null) {
                return null;
            }
            try {
                found = Long.valueOf(raw.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return found;
    }

    /** Why a transition cannot take post-functions (null if it can): only a plain local or global transition does. */
    static String boundary(DescriptorFacts.Located located) {
        if (located.duplicated()) return "the action id is used more than once";
        if (located.kind() == DescriptorFacts.Kind.INITIAL) return "it is the initial Create transition";
        if (located.kind() == DescriptorFacts.Kind.COMMON) return "it is a common action shared by steps " + located.sources();
        if (DescriptorFacts.hasConditionalResults(located.action())) return "it has conditional results";
        if (located.action().getUnconditionalResult() == null) return "it has no unconditional result";
        return null;
    }

    // ---- planning -----------------------------------------------------------------------------------------------

    /**
     * What adding the candidate would do. The key is {@code (class, field.name)} for Update Issue Field and the class for
     * the assign functions; the two assign functions exclude each other. A function that matches the candidate never hides
     * a conflicting one: the answer is UNCHANGED only when nothing on the transition contradicts the candidate.
     */
    static Check check(ActionDescriptor action, Candidate candidate) {
        List<FunctionDescriptor> functions = functions(action);
        if (candidate.copy() != null) {
            for (FunctionDescriptor function : functions) if (candidate.copy().sameAs(function)) return new Check(Outcome.UNCHANGED, null);
            return new Check(Outcome.ADD, null);
        }
        if (candidate.kind() == Kind.UPDATE_ISSUE_FIELD) return checkUpdate(functions, candidate);
        String own = candidate.kind() == Kind.ASSIGN_TO_REPORTER ? REPORTER_CLASS : CURRENT_USER_CLASS;
        String other = candidate.kind() == Kind.ASSIGN_TO_REPORTER ? CURRENT_USER_CLASS : REPORTER_CLASS;
        boolean present = false;
        boolean excluded = false;
        for (FunctionDescriptor function : functions) {
            String className = className(function);
            if (own.equals(className)) {
                if (kind(function) != candidate.kind()) {
                    return new Check(Outcome.UNSUPPORTED, candidate.label() + ": " + simple(own) + " already stands in a form "
                            + "that is not recognized (its arguments differ from what Jira writes); it is not changed.");
                }
                present = true;
            } else if (other.equals(className)) {
                excluded = true;
            }
        }
        if (excluded) {
            return new Check(Outcome.CONFLICT, candidate.label() + " conflicts with " + simple(other) + " that is already on the "
                    + "transition" + (present ? " next to " + simple(own) : "") + ": a transition assigns the issue to one person. "
                    + "To replace one, remove the old function with removePostFunctions in the same rule.");
        }
        return new Check(present ? Outcome.UNCHANGED : Outcome.ADD, null);
    }

    private static Check checkUpdate(List<FunctionDescriptor> functions, Candidate candidate) {
        boolean sameValue = false;
        String otherValue = null;
        for (FunctionDescriptor function : functions) {
            if (!UPDATE_CLASS.equals(className(function)) || !candidate.fieldId().equals(text(function, ARG_FIELD))) continue;
            if (kind(function) != Kind.UPDATE_ISSUE_FIELD) {
                return new Check(Outcome.UNSUPPORTED, candidate.label() + ": an Update Issue Field function for '"
                        + candidate.fieldId() + "' already stands in a form that is not recognized (its arguments differ "
                        + "from what Jira writes); it is not changed.");
            }
            if (candidate.value().equals(text(function, ARG_VALUE))) sameValue = true;
            else otherValue = text(function, ARG_VALUE);
        }
        if (otherValue != null) {
            return new Check(Outcome.CONFLICT, "Field '" + candidate.fieldId() + "' is already set to '" + shown(otherValue)
                    + "' on this transition" + (sameValue ? " next to '" + shown(candidate.value()) + "'" : "")
                    + "; to change it, remove the old function with removePostFunctions in the same rule.");
        }
        return new Check(sameValue ? Outcome.UNCHANGED : Outcome.ADD, null);
    }

    /**
     * Inserts the function of the candidate into the unconditional result right before the first history, reindex or event
     * function (at the end when there is none), in the form Jira's UI writes. The caller has checked the outcome ADD.
     */
    static Placement apply(ActionDescriptor action, Candidate candidate) {
        ResultDescriptor result = action.getUnconditionalResult();
        List<FunctionDescriptor> functions = DescriptorFacts.postFunctions(result);
        FunctionDescriptor created = DescriptorFactory.getFactory().createFunctionDescriptor();
        created.setType(TYPE_CLASS);
        created.setParent(result);
        if (candidate.copy() != null) {
            Copy copy = candidate.copy();
            created.setType(copy.type());
            if (Copy.named(copy.name()) != null) created.setName(copy.name());
            // One by one, as the parser does: putAll sizes the table differently and the XML round trip would reorder the arguments.
            for (Map.Entry<String, String> arg : copy.args().entrySet()) created.getArgs().put(arg.getKey(), arg.getValue());
        } else switch (candidate.kind()) {
            case UPDATE_ISSUE_FIELD -> {
                created.getArgs().put(ARG_FIELD, candidate.fieldId());
                created.getArgs().put(ARG_VALUE, candidate.value());
                created.getArgs().put(ARG_CLASS, UPDATE_CLASS);
            }
            case ASSIGN_TO_REPORTER -> {
                created.getArgs().put(ARG_MODULE, REPORTER_MODULE);
                created.getArgs().put(ARG_CLASS, REPORTER_CLASS);
            }
            case ASSIGN_TO_CURRENT_USER -> {
                created.getArgs().put(ARG_MODULE, CURRENT_USER_MODULE);
                created.getArgs().put(ARG_CLASS, CURRENT_USER_CLASS);
            }
            default -> throw new IllegalStateException(candidate.kind().name());
        }
        int at = WorkflowDescriptorPatcher.historyIndex(functions);
        functions.add(at, created);
        String before = at + 1 < functions.size() ? simple(className(functions.get(at + 1))) : null;
        return new Placement(at + 1, before);
    }

    // ---- forms ---------------------------------------------------------------------------------------------------

    /** Update Issue Field: the three arguments, the stand's captured form has no module key; its own key is equally accepted. */
    private static boolean updateForm(FunctionDescriptor function) {
        Map<?, ?> args = function.getArgs();
        return form(args, UPDATE_ARGS, UPDATE_MODULE) && args.get(ARG_FIELD) != null && args.get(ARG_VALUE) != null;
    }

    /** {@code class.name} alone or with the function's own module key, as the stand's 118 captured functions are. */
    private static boolean assignForm(FunctionDescriptor function, String module) {
        return form(function.getArgs(), ASSIGN_ARGS, module);
    }

    /**
     * One rule for the three templates: exactly the {@code expected} arguments, plus {@code full.module.key} that is either
     * absent or exactly the function's own {@code module}. Another key or any other argument is not the form.
     */
    private static boolean form(Map<?, ?> args, Set<String> expected, String module) {
        for (Object key : args.keySet()) {
            if (!expected.contains(key) && !ARG_MODULE.equals(key)) return false;
        }
        return args.keySet().containsAll(expected) && (!args.containsKey(ARG_MODULE) || module.equals(String.valueOf(args.get(ARG_MODULE))));
    }

    private static List<FunctionDescriptor> functions(ActionDescriptor action) {
        ResultDescriptor result = action.getUnconditionalResult();
        return result == null ? List.of() : DescriptorFacts.postFunctions(result);
    }

    private static String className(FunctionDescriptor function) {
        return text(function, ARG_CLASS);
    }

    private static String text(FunctionDescriptor function, String name) {
        Object value = function.getArgs().get(name);
        return value == null ? null : String.valueOf(value);
    }

    static String simple(String className) {
        if (className == null) return null;
        return className.substring(className.lastIndexOf('.') + 1);
    }

    static String shown(String value) {
        return value.length() <= SHOWN_VALUE ? value : value.substring(0, SHOWN_VALUE) + "...";
    }
}
