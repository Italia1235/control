package ru.rasulov.workflow.impl.edit;

import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.DescriptorFactory;
import com.opensymphony.workflow.loader.FunctionDescriptor;
import com.opensymphony.workflow.loader.ResultDescriptor;

import java.util.ArrayList;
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
    /** The module keys Jira's UI writes next to {@code class.name} of the two assign functions (captured on the stand). */
    static final String REPORTER_MODULE = "com.atlassian.jira.plugin.system.workflowassigntoreporter-function";
    static final String CURRENT_USER_MODULE = "com.atlassian.jira.plugin.system.workflowassigntocurrentuser-function";
    /** The module key of Update Issue Field: accepted next to its arguments when present, never written (the stand's 381 functions have none). */
    static final String UPDATE_MODULE = "com.atlassian.jira.plugin.system.workflowupdate-issue-field-function";

    private static final String TYPE_CLASS = "class";
    private static final String ARG_CLASS = "class.name";
    private static final String ARG_MODULE = "full.module.key";
    private static final String ARG_FIELD = "field.name";
    private static final String ARG_VALUE = "field.value";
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

    enum Kind { UPDATE_ISSUE_FIELD, ASSIGN_TO_REPORTER, ASSIGN_TO_CURRENT_USER, STANDARD, OTHER }

    enum Outcome { ADD, UNCHANGED, CONFLICT, UNSUPPORTED }

    /** One post-function of the unconditional result; {@code fieldId} and {@code value} only for UPDATE_ISSUE_FIELD. */
    record Entry(int position, Kind kind, String className, String fieldId, String value) { }

    /** What a request asks for; {@code kind} is one of the three supported kinds. */
    record Candidate(Kind kind, String fieldId, String value) {
        static Candidate update(String fieldId, String value) { return new Candidate(Kind.UPDATE_ISSUE_FIELD, fieldId, value); }
        static Candidate reporter() { return new Candidate(Kind.ASSIGN_TO_REPORTER, null, null); }
        static Candidate currentUser() { return new Candidate(Kind.ASSIGN_TO_CURRENT_USER, null, null); }

        /** The template name with its parameters, for previews and refusals. */
        String label() {
            return switch (kind) {
                case UPDATE_ISSUE_FIELD -> "update_issue_field " + fieldId + "='" + shown(value) + "'";
                case ASSIGN_TO_REPORTER -> "assign_to_reporter";
                case ASSIGN_TO_CURRENT_USER -> "assign_to_current_user";
                default -> throw new IllegalStateException(kind.name());
            };
        }
    }

    record Check(Outcome outcome, String reason) { }

    /** Where an added function went: 1-based {@code position} and the simple class name it now precedes (null at the end). */
    record Placement(int position, String before) { }

    private PostFunctionDescriptors() { }

    // ---- reading ------------------------------------------------------------------------------------------------

    /** The post-functions of the unconditional result in descriptor order; empty when there is no such result. */
    static List<Entry> read(ActionDescriptor action) {
        List<Entry> entries = new ArrayList<Entry>();
        int position = 0;
        for (FunctionDescriptor function : functions(action)) {
            Kind kind = kind(function);
            position++;
            boolean update = kind == Kind.UPDATE_ISSUE_FIELD;
            entries.add(new Entry(position, kind, className(function), update ? text(function, ARG_FIELD) : null,
                    update ? text(function, ARG_VALUE) : null));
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
                    + "Removing or replacing post-functions is not supported.");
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
                    + "; changing or replacing a post-function is not supported.");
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
        switch (candidate.kind()) {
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

    private static String simple(String className) {
        if (className == null) return null;
        return className.substring(className.lastIndexOf('.') + 1);
    }

    private static String shown(String value) {
        return value.length() <= SHOWN_VALUE ? value : value.substring(0, SHOWN_VALUE) + "...";
    }
}
