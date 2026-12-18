package ru.rasulov.workflow.impl.edit;

import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;

/**
 * Evaluates a condition tree exactly as it was read, for the three facts A (the user is the assignee), B (the user has
 * role {@code roleB}) and C (the user has role {@code roleC}). It knows only the node kinds, never the code that wrote the
 * tree or the expression string, so a test can check what was saved against it.
 */
final class ConditionTruthTable {

    private ConditionTruthTable() { }

    /** The results for A, B, C in the order 000, 001, 010, 011, 100, 101, 110, 111 as one string of 0 and 1. */
    static String of(ConditionNode root, long roleB, long roleC) {
        StringBuilder table = new StringBuilder();
        for (int bits = 0; bits < 8; bits++) {
            boolean a = (bits & 4) != 0, b = (bits & 2) != 0, c = (bits & 1) != 0;
            table.append(evaluate(root, a, b, c, roleB, roleC) ? '1' : '0');
        }
        return table.toString();
    }

    private static boolean evaluate(ConditionNode node, boolean a, boolean b, boolean c, long roleB, long roleC) {
        switch (node.getKind()) {
            case "COMPOUND": {
                boolean and = "AND".equals(node.getOperator());
                if (!and && !"OR".equals(node.getOperator())) throw new AssertionError("operator " + node.getOperator());
                boolean result = and;
                for (ConditionNode child : node.getChildren()) {
                    boolean value = evaluate(child, a, b, c, roleB, roleC);
                    result = and ? result && value : result || value;
                }
                return result;
            }
            case "ONLY_ASSIGNEE":
                return a;
            case "PROJECT_ROLE": {
                if (node.getRoleIds().size() != 1) throw new AssertionError("one role expected: " + node.getRoleIds());
                long id = node.getRoleIds().get(0);
                boolean member = id == roleB ? b : id == roleC ? c : fail("role " + id);
                return Boolean.TRUE.equals(node.getInverted()) != member;
            }
            default:
                throw new AssertionError("kind " + node.getKind());
        }
    }

    private static boolean fail(String message) {
        throw new AssertionError(message);
    }
}
