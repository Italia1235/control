package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.workflow.WorkflowUtil;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;

import static ru.rasulov.workflow.impl.edit.EditFixtures.DTD;
import static ru.rasulov.workflow.impl.edit.EditFixtures.HISTORY;
import static ru.rasulov.workflow.impl.edit.EditFixtures.REINDEX;
import static ru.rasulov.workflow.impl.edit.EditFixtures.STATUS;

/**
 * Workflows whose transitions carry conditions in the exact forms that were exported from the stand (ScriptRunner
 * 9.46.0 on Jira 10.3.24): the Jira "User in group" and "Resolve Issues" permission conditions as in the CFLTB sample,
 * and the ScriptRunner "Project role(s) condition" with one role, two roles joined by {@code |||} and with invert on
 * (the value {@code on}), as exported from a Jira 10.3.24 stand with ScriptRunner 9.46.0.
 */
final class ConditionFixtures {

    static final String ID_1 = "9dc3f41a-fa69-4658-b20f-e3626c975743";
    static final String ID_2 = "77f1f6e0-ab42-4586-9baf-774d640f5e50";
    static final String ID_3 = "d5c2f9b2-2d1b-4ad3-9f45-4d8ad5140b1b";
    static final String ID_4 = "ec4f48fb-cc72-4e2b-8968-5327ecae2d2e";

    private ConditionFixtures() { }

    /** Jira "Resolve Issues" permission condition (an OTHER node). */
    static final String PERMISSION = "<condition type=\"class\"><arg name=\"permission\">RESOLVE_ISSUES</arg>"
            + "<arg name=\"class.name\">com.atlassian.jira.workflow.condition.PermissionCondition</arg></condition>";

    /** The Jira condition "Only users in group can execute", as in the CFLTB sample. */
    static String group(String name) {
        return "<condition type=\"class\"><arg name=\"class.name\">" + ConditionDescriptors.GROUP_CLASS
                + "</arg><arg name=\"group\">" + name + "</arg></condition>";
    }

    /** The ScriptRunner sample: {@code ids} as stored ({@code 10002} or {@code 10002|||10101}); invert "" or "on". */
    static String role(String functionId, String ids, String invert) {
        return "<condition type=\"class\"><arg name=\"FIELD_PROJECT_ROLE_IDS\">" + ids + "</arg>"
                + "<arg name=\"FIELD_FUNCTION_ID\">" + functionId + "</arg>"
                + "<arg name=\"FIELD_INVERT_CONDITION\">" + invert + "</arg>"
                + "<arg name=\"canned-script\">" + ConditionDescriptors.ROLE_CANNED + "</arg>"
                + "<arg name=\"class.name\">" + ConditionDescriptors.ROLE_CLASS + "</arg></condition>";
    }

    /**
     * The inverted sample exactly as ScriptRunner 9.46.0 exported it from the stand: the arguments in another order
     * (ids, invert, function id) than the other samples; the order is not part of the form.
     */
    static final String ROLE_INVERT_EXPORTED_ORDER = "<condition type=\"class\">"
            + "<arg name=\"FIELD_PROJECT_ROLE_IDS\">10100</arg><arg name=\"FIELD_INVERT_CONDITION\">on</arg>"
            + "<arg name=\"FIELD_FUNCTION_ID\">" + ID_4 + "</arg>"
            + "<arg name=\"canned-script\">" + ConditionDescriptors.ROLE_CANNED + "</arg>"
            + "<arg name=\"class.name\">" + ConditionDescriptors.ROLE_CLASS + "</arg></condition>";

    /** The group condition with an argument that Jira does not write for it: not the captured form. */
    static final String GROUP_WITH_EXTRA_ARG = "<condition type=\"class\"><arg name=\"class.name\">"
            + ConditionDescriptors.GROUP_CLASS + "</arg><arg name=\"group\">Odd</arg><arg name=\"note\">TOP-SECRET-ARG</arg>"
            + "</condition>";

    /** The role condition without its function id: not the captured form. */
    static final String ROLE_WITHOUT_ID = "<condition type=\"class\"><arg name=\"FIELD_PROJECT_ROLE_IDS\">10002</arg>"
            + "<arg name=\"FIELD_INVERT_CONDITION\"></arg><arg name=\"canned-script\">" + ConditionDescriptors.ROLE_CANNED
            + "</arg><arg name=\"class.name\">" + ConditionDescriptors.ROLE_CLASS + "</arg></condition>";

    /** The role condition with an invert value that ScriptRunner does not write ("yes"): not the captured form. */
    static final String ROLE_ODD_INVERT = role(ID_3, "10002", "yes");

    /** The group condition negated by the descriptor: it means the opposite, so it is not the captured form. */
    static final String GROUP_NEGATED = "<condition type=\"class\" negate=\"true\"><arg name=\"class.name\">"
            + ConditionDescriptors.GROUP_CLASS + "</arg><arg name=\"group\">Negated</arg></condition>";

    static String and(String... conditions) {
        return "<restrict-to><conditions type=\"AND\">" + String.join("", conditions) + "</conditions></restrict-to>";
    }

    /** A root that has no {@code type}: what Jira's UI writes for the first condition. */
    static String untyped(String... conditions) {
        return "<restrict-to><conditions>" + String.join("", conditions) + "</conditions></restrict-to>";
    }

    static String or(String... conditions) {
        return "<restrict-to><conditions type=\"OR\">" + String.join("", conditions) + "</conditions></restrict-to>";
    }

    static String nested(String operator, String... conditions) {
        return "<conditions type=\"" + operator + "\">" + String.join("", conditions) + "</conditions>";
    }

    /** A ScriptRunner custom-script condition: its note holds a secret that must be redacted, its script must never be shown. */
    static final String SR_CONDITION = "<condition type=\"class\">"
            + "<arg name=\"FIELD_NOTES\">Budget check; password=hunter2</arg>"
            + "<arg name=\"FIELD_SCRIPT_FILE_OR_SCRIPT\">{\"script\":\"throw new Exception('TOP-SECRET-SCRIPT')\"}</arg>"
            + "<arg name=\"FIELD_FUNCTION_ID\">" + ID_2 + "</arg>"
            + "<arg name=\"canned-script\">com.onresolve.scriptrunner.canned.jira.workflow.conditions.CustomScriptCondition</arg>"
            + "<arg name=\"class.name\">" + ConditionDescriptors.ROLE_CLASS + "</arg></condition>";

    /** A Jira condition without arguments: {@code only_reporter}, {@code only_assignee} or {@code hide_transition}. */
    static String nativeCondition(ConditionDescriptors.NativeCondition condition) {
        return "<condition type=\"class\"><arg name=\"class.name\">" + condition.className + "</arg></condition>";
    }

    /** The ScriptRunner user conditions in the captured form; {@code ids} as stored, invert "" or "on". */
    static String userList(ConditionDescriptors.UserTemplate template, String functionId, String ids, String invert) {
        return "<condition type=\"class\"><arg name=\"" + template.listArg + "\">" + ids + "</arg>"
                + "<arg name=\"FIELD_FUNCTION_ID\">" + functionId + "</arg>"
                + "<arg name=\"" + template.invertArg + "\">" + invert + "</arg>"
                + "<arg name=\"canned-script\">" + template.cannedClass + "</arg>"
                + "<arg name=\"class.name\">" + ConditionDescriptors.ROLE_CLASS + "</arg></condition>";
    }

    private static final String VALIDATOR = "<validators><validator name=\"\" type=\"class\"><arg name=\"permission\">"
            + "Resolve Issue</arg><arg name=\"class.name\">com.atlassian.jira.workflow.validator.PermissionValidator"
            + "</arg></validator></validators>";

    private static String action(int id, String name, int target, String restrict) {
        return "<action id=\"" + id + "\" name=\"" + name + "\" view=\"fieldscreen\"><meta name=\"jira.description\">keep "
                + id + "</meta><meta name=\"jira.fieldscreen.id\">9</meta>" + restrict + VALIDATOR
                + "<results><unconditional-result old-status=\"Not Done\" status=\"Done\" step=\"" + target
                + "\"><post-functions>" + STATUS + HISTORY + REINDEX + "</post-functions></unconditional-result>"
                + "</results></action>";
    }

    /**
     * Step 1 Open(status 1), 2 In Progress(3), 3 Done(5). Transitions:
     * 11 Done 2-&gt;3 the CFLTB sample: AND root with permission, role {@code 10002}, group {@code jira-administrators};
     * 12 Untyped 2-&gt;3 a root without type with one permission condition; 13 Plain 2-&gt;3 no restrict-to;
     * 14 Nested 2-&gt;3 AND root with permission and a nested OR of group {@code Inner} and role {@code 10100};
     * 15 OrRoot 2-&gt;3 OR root with group {@code Team-A} and permission; 16 Grouped 2-&gt;3 AND root with
     * group {@code Team-A}; 17 Roled 2-&gt;3 AND root with roles {@code 10002|||10101} and an inverted {@code 10100};
     * 18 Odd 2-&gt;3 forms that were not captured (extra argument, no function id, odd invert, negated);
     * 19 InNested 2-&gt;3 AND root whose only group {@code Team-A} and role {@code 10002} sit in a nested AND;
     * 20 Exported 2-&gt;3 the inverted role sample in the argument order of the stand's export;
     * 31 global Reopen -&gt;1 without conditions, 41 common Close 3-&gt;1 with a condition, initial 1 Create.
     */
    static WorkflowDescriptor workflow() {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + DTD + "\n<workflow>"
                + "<meta name=\"jira.description\">Support</meta>"
                + "<initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" "
                + "status=\"open\" step=\"1\"><post-functions>"
                + EditFixtures.fn("com.atlassian.jira.workflow.function.issue.IssueCreateFunction") + REINDEX
                + "</post-functions></unconditional-result></results></action></initial-actions>"
                + "<global-actions>" + action(31, "Reopen", 1, "") + "</global-actions>"
                + "<common-actions>" + action(41, "Close", 1, and(PERMISSION)) + "</common-actions>"
                + "<steps>"
                + "<step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + action(10, "Start", 2, "") + "</actions></step>"
                + "<step id=\"2\" name=\"In Progress\"><meta name=\"jira.status.id\">3</meta><actions>"
                + "<common-action id=\"41\"/>"
                + action(11, "Done", 3, and(PERMISSION, role(ID_1, "10002", ""), group("jira-administrators")))
                + action(12, "Untyped", 3, untyped(PERMISSION))
                + action(13, "Plain", 3, "")
                + action(14, "Nested", 3, "<restrict-to><conditions type=\"AND\">" + PERMISSION
                        + nested("OR", group("Inner"), role(ID_4, "10100", "on")) + "</conditions></restrict-to>")
                + action(15, "OrRoot", 3, or(group("Team-A"), PERMISSION))
                + action(16, "Grouped", 3, and(group("Team-A")))
                + action(17, "Roled", 3, and(role(ID_3, "10002|||10101", ""), role(ID_4, "10100", "on")))
                + action(18, "Odd", 3, and(GROUP_WITH_EXTRA_ARG, ROLE_WITHOUT_ID, ROLE_ODD_INVERT, GROUP_NEGATED))
                + action(20, "Exported", 3, and(ROLE_INVERT_EXPORTED_ORDER))
                + action(19, "InNested", 3, "<restrict-to><conditions type=\"AND\">" + nested("AND", group("Team-A"),
                        role(ID_2, "10002", "")) + "</conditions></restrict-to>")
                + "</actions></step>"
                + "<step id=\"3\" name=\"Done\"><meta name=\"jira.status.id\">5</meta></step>"
                + "</steps></workflow>";
        try {
            return WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The name under which the planner and native tests store {@link #removalWorkflow()}. */
    static final String REMOVAL = "Conditions";

    /**
     * GH-4 removal fixture. Steps 1 Open(1), 2 In Progress(3), 3 Done(5). Transitions:
     * 1 initial Create AND [group Init-A, role 10002]; 32 global GlobalCond AND [group Glob-A, permission];
     * 41 common Close AND [permission]; 21 Flat AND [group Team-A, role 10002]; 22 Script AND [custom script condition,
     * group Team-A]; 15 OrRoot OR [group Team-A, permission]; 24 OrThree OR [group Team-A, group Team-B, permission];
     * 14 Nested AND [permission, OR [group Inner, role 10100 inverted]]; 19 InNested AND [AND [group Team-A, role 10002]];
     * 27 Plain without conditions; 28 Odd AND [group with an extra argument, group Team-A];
     * 30 Kinds AND [only_reporter, only_assignee, hide_transition, users, inverted user_in_fields, inverted role];
     * 33 OrNested OR [group Team-A, AND [permission, group Team-B]]. The DTD allows only AND and OR as a group type, so a
     * group without a type or with another one exists only in memory (a test sets it).
     */
    static WorkflowDescriptor removalWorkflow() {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + DTD + "\n<workflow>"
                + "<meta name=\"jira.description\">Conditions</meta>"
                + "<initial-actions><action id=\"1\" name=\"Create\">" + and(group("Init-A"), role(ID_1, "10002", ""))
                + "<results><unconditional-result old-status=\"null\" status=\"open\" step=\"1\"><post-functions>"
                + EditFixtures.fn("com.atlassian.jira.workflow.function.issue.IssueCreateFunction") + REINDEX
                + "</post-functions></unconditional-result></results></action></initial-actions>"
                + "<global-actions>" + action(32, "GlobalCond", 1, and(group("Glob-A"), PERMISSION)) + "</global-actions>"
                + "<common-actions>" + action(41, "Close", 1, and(PERMISSION)) + "</common-actions>"
                + "<steps>"
                + "<step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + action(10, "Start", 2, "") + "</actions></step>"
                + "<step id=\"2\" name=\"In Progress\"><meta name=\"jira.status.id\">3</meta><actions>"
                + "<common-action id=\"41\"/>"
                + action(21, "Flat", 3, and(group("Team-A"), role(ID_1, "10002", "")))
                + action(22, "Script", 3, and(SR_CONDITION, group("Team-A")))
                + action(15, "OrRoot", 3, or(group("Team-A"), PERMISSION))
                + action(24, "OrThree", 3, or(group("Team-A"), group("Team-B"), PERMISSION))
                + action(14, "Nested", 3, "<restrict-to><conditions type=\"AND\">" + PERMISSION
                        + nested("OR", group("Inner"), role(ID_4, "10100", "on")) + "</conditions></restrict-to>")
                + action(19, "InNested", 3, "<restrict-to><conditions type=\"AND\">"
                        + nested("AND", group("Team-A"), role(ID_2, "10002", "")) + "</conditions></restrict-to>")
                + action(27, "Plain", 3, "")
                + action(28, "Odd", 3, and(GROUP_WITH_EXTRA_ARG, group("Team-A")))
                + action(30, "Kinds", 3, and(nativeCondition(ConditionDescriptors.NativeCondition.REPORTER),
                        nativeCondition(ConditionDescriptors.NativeCondition.ASSIGNEE),
                        nativeCondition(ConditionDescriptors.NativeCondition.HIDE),
                        userList(ConditionDescriptors.UserTemplate.USERS, ID_1, "alice|||bob", ""),
                        userList(ConditionDescriptors.UserTemplate.FIELDS, ID_2, "assignee|||customfield_10200", "on"),
                        role(ID_4, "10100", "on")))
                + action(33, "OrNested", 3, "<restrict-to><conditions type=\"OR\">" + group("Team-A")
                        + nested("AND", PERMISSION, group("Team-B")) + "</conditions></restrict-to>")
                + "</actions></step>"
                + "<step id=\"3\" name=\"Done\"><meta name=\"jira.status.id\">5</meta></step>"
                + "</steps></workflow>";
        try {
            return WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * ScriptRunner's {@code PreviousStatusCondition} in the exact form configure_workflow writes; {@code immediately} is
     * {@code on} (IMMEDIATELY_PREVIOUS) or empty (ANY_PREVIOUS).
     */
    static String previousStatus(String statusId, String immediately) {
        return "<condition type=\"class\"><arg name=\"FIELD_STATUS_ID\">" + statusId + "</arg>"
                + "<arg name=\"FIELD_IMMEDIATELY_PREVIOUS\">" + immediately + "</arg>"
                + "<arg name=\"FIELD_FUNCTION_ID\">ps-" + statusId + "-" + immediately + "</arg>"
                + "<arg name=\"canned-script\">" + ConditionDescriptors.PREVIOUS_STATUS_CANNED + "</arg>"
                + "<arg name=\"class.name\">" + ConditionDescriptors.ROLE_CLASS + "</arg></condition>";
    }

    /** Control 1.4.0's own previous_status condition, which Control no longer ships: read as OTHER. */
    static final String LEGACY_PREVIOUS_STATUS = "<condition type=\"class\"><arg name=\"statusId\">1</arg><arg name=\"mode\">ANY_PREVIOUS</arg>"
            + "<arg name=\"invert\">false</arg><arg name=\"class.name\">ru.rasulov.workflow.impl." + "condition.PreviousStatusCondition</arg></condition>";

    /** The name under which the planner and native tests store {@link #previousStatusWorkflow()}. */
    static final String PREVIOUS = "PreviousStatus";

    /**
     * GH-58 fixture. Steps 1 Open(status 1), 2 In Progress(3), 3 Done(5). Transitions: 1 initial Create without conditions;
     * 10 Start without conditions; 21 Flat AND [group Team-A, role 10000]; 22 Plain without conditions; 23 Back AND [group
     * Team-A, previous_status 1 IMMEDIATELY_PREVIOUS, role 10000]; 24 OrRoot OR [group Team-A, permission]; 25 Odd AND
     * [previous_status with an extra argument, group Team-A]; 26 Held AND [previous_status 1 ANY_PREVIOUS];
     * 27 Unknown AND [previous_status with an unknown FIELD_IMMEDIATELY_PREVIOUS, previous_status of status 999 that Jira
     * does not have]; 28 Unnamed AND [a negated previous_status, Control 1.4.0's own condition]; 32 global Reopen
     * without conditions.
     */
    static WorkflowDescriptor previousStatusWorkflow() {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + DTD + "\n<workflow>"
                + "<meta name=\"jira.description\">Previous</meta>"
                + "<initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" "
                + "status=\"open\" step=\"1\"><post-functions>"
                + EditFixtures.fn("com.atlassian.jira.workflow.function.issue.IssueCreateFunction") + REINDEX
                + "</post-functions></unconditional-result></results></action></initial-actions>"
                + "<global-actions>" + action(32, "Reopen", 1, "") + "</global-actions>"
                + "<steps>"
                + "<step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + action(10, "Start", 2, "") + "</actions></step>"
                + "<step id=\"2\" name=\"In Progress\"><meta name=\"jira.status.id\">3</meta><actions>"
                + action(21, "Flat", 3, and(group("Team-A"), role(ID_1, "10000", "")))
                + action(22, "Plain", 3, "")
                + action(23, "Back", 3, and(group("Team-A"), previousStatus("1", "on"), role(ID_2, "10000", "")))
                + action(24, "OrRoot", 3, or(group("Team-A"), PERMISSION))
                + action(25, "Odd", 3, and(previousStatus("1", "").replace("<arg name=\"class.name\">",
                        "<arg name=\"note\">extra</arg><arg name=\"class.name\">"), group("Team-A")))
                + action(26, "Held", 3, and(previousStatus("1", "")))
                + action(27, "Unknown", 3, and(previousStatus("1", "maybe"), previousStatus("999", "")))
                + action(28, "Unnamed", 3, and(previousStatus("1", "").replace("<condition type=\"class\">", "<condition type=\"class\" negate=\"true\">"),
                        LEGACY_PREVIOUS_STATUS))
                + "</actions></step>"
                + "<step id=\"3\" name=\"Done\"><meta name=\"jira.status.id\">5</meta></step>"
                + "</steps></workflow>";
        try {
            return WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A workflow whose only transition, 5 "Edit" from step 1 to step 2, has the given {@code restrict-to} ("" for none). */
    static WorkflowDescriptor single(String restrict) {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + DTD + "\n<workflow>"
                + "<meta name=\"jira.description\">Single</meta>"
                + "<initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" "
                + "status=\"open\" step=\"1\"><post-functions>"
                + EditFixtures.fn("com.atlassian.jira.workflow.function.issue.IssueCreateFunction") + REINDEX
                + "</post-functions></unconditional-result></results></action></initial-actions>"
                + "<steps><step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + action(5, "Edit", 2, restrict) + "</actions></step>"
                + "<step id=\"2\" name=\"Done\"><meta name=\"jira.status.id\">5</meta></step></steps></workflow>";
        try {
            return WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static ActionDescriptor action(WorkflowDescriptor d, int id) {
        return DescriptorFacts.locate(d).get(id).action();
    }

    /** The definition after Jira's own save and reload. */
    static WorkflowDescriptor reloaded(WorkflowDescriptor d) {
        try {
            return WorkflowUtil.convertXMLtoWorkflowDescriptor(WorkflowUtil.convertDescriptorToXML(d));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
