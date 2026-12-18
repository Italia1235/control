package ru.rasulov.workflow.api.dto.edit;

import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;

import java.util.List;

/** The condition tree of a transition as one deterministic string; see {@link #of}. */
public final class ConditionExpressions {

    private ConditionExpressions() { }

    /**
     * Every group in parentheses with its children joined by its operator, a leaf as its kind and values, NOT before an inverted
     * leaf only. The string is for a person to compare two trees, not an input of any tool.
     */
    public static String of(ConditionNode node) {
        StringBuilder expression = new StringBuilder();
        write(node, expression);
        return expression.toString();
    }

    private static void write(ConditionNode node, StringBuilder out) {
        if (WorkflowConditionsView.COMPOUND.equals(node.getKind())) {
            out.append('(');
            String joiner = " " + node.getOperator() + " ";
            boolean first = true;
            for (ConditionNode child : node.getChildren()) {
                if (!first) out.append(joiner);
                write(child, out);
                first = false;
            }
            out.append(')');
            return;
        }
        if (Boolean.TRUE.equals(node.getInverted())) out.append("NOT ");
        switch (node.getKind()) {
            case WorkflowConditionsView.GROUP -> out.append("group ").append(quoted(node.getGroup()));
            case WorkflowConditionsView.PROJECT_ROLE -> {
                out.append("project_role [");
                for (int i = 0; i < node.getRoleIds().size(); i++) out.append(i == 0 ? "" : ", ").append(node.getRoleIds().get(i));
                out.append(']');
            }
            case WorkflowConditionsView.ONLY_REPORTER -> out.append("only_reporter");
            case WorkflowConditionsView.ONLY_ASSIGNEE -> out.append("only_assignee");
            case WorkflowConditionsView.HIDE_TRANSITION -> out.append("hide_transition");
            case WorkflowConditionsView.USERS -> out.append("users ").append(quotedList(node.getUserKeys()));
            case WorkflowConditionsView.USER_IN_FIELDS -> out.append("user_in_fields ").append(quotedList(node.getFieldIds()));
            case WorkflowConditionsView.PREVIOUS_STATUS -> out.append("previous_status ").append(node.getStatusId()).append(' ').append(node.getMode());
            default -> {
                out.append("OTHER");
                for (int i = 0; i < node.getPath().size(); i++) out.append(i == 0 ? '@' : '.').append(node.getPath().get(i));
            }
        }
    }

    private static String quotedList(List<String> values) {
        StringBuilder list = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) list.append(i == 0 ? "" : ", ").append(quoted(values.get(i)));
        return list.append(']').toString();
    }

    /** A value in double quotes with backslash, quote and control characters escaped, so a name never reads as syntax. */
    public static String quoted(String value) {
        StringBuilder text = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> text.append("\\\"");
                case '\\' -> text.append("\\\\");
                case '\n' -> text.append("\\n");
                case '\r' -> text.append("\\r");
                case '\t' -> text.append("\\t");
                default -> {
                    if (c < 0x20) text.append(String.format("\\u%04x", (int) c)); else text.append(c);
                }
            }
        }
        return text.append('"').toString();
    }
}
