package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.workflow.WorkflowUtil;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.FunctionDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static ru.rasulov.workflow.impl.edit.EditFixtures.DTD;
import static ru.rasulov.workflow.impl.edit.EditFixtures.EVENT;
import static ru.rasulov.workflow.impl.edit.EditFixtures.HISTORY;
import static ru.rasulov.workflow.impl.edit.EditFixtures.REINDEX;
import static ru.rasulov.workflow.impl.edit.EditFixtures.STATUS;
import static ru.rasulov.workflow.impl.edit.EditFixtures.fn;

/**
 * Transitions with the post-functions in the forms that the stand exports (Jira 10.3.24): the assign functions carry
 * {@code full.module.key} next to {@code class.name}; {@code UpdateIssueFieldFunction} carries
 * {@code field.name}, {@code field.value}, {@code class.name}.
 */
final class PostFunctionFixtures {

    static final String CREATE_CLASS = "com.atlassian.jira.workflow.function.issue.IssueCreateFunction";
    static final String COMMENT = fn("com.atlassian.jira.workflow.function.misc.CreateCommentFunction");
    static final String REPORTER = fn(PostFunctionDescriptors.REPORTER_CLASS,
            "full.module.key", PostFunctionDescriptors.REPORTER_MODULE);
    static final String CURRENT_USER = fn(PostFunctionDescriptors.CURRENT_USER_CLASS,
            "full.module.key", PostFunctionDescriptors.CURRENT_USER_MODULE);
    /** The module key absent: the type and class are right, nothing else is added. */
    static final String CURRENT_USER_BARE = fn(PostFunctionDescriptors.CURRENT_USER_CLASS);
    static final String REPORTER_EXTRA = fn(PostFunctionDescriptors.REPORTER_CLASS,
            "full.module.key", PostFunctionDescriptors.REPORTER_MODULE, "note", "TOP-SECRET-ARG");
    static final String SCRIPTRUNNER = fn("com.onresolve.jira.groovy.GroovyFunction",
            "FIELD_FUNCTION_ID", "7f1d2c9e", "canned-script", "TOP-SECRET-SCRIPT");

    /** The bare form: only {@code class.name}; recognized like the keyed form. */
    static final String REPORTER_BARE = fn(PostFunctionDescriptors.REPORTER_CLASS);
    /** Another function's module key next to a right {@code class.name}: not the form of the template. */
    static final String REPORTER_WRONG_KEY = fn(PostFunctionDescriptors.REPORTER_CLASS,
            "full.module.key", PostFunctionDescriptors.CURRENT_USER_MODULE);
    static final String CURRENT_USER_WRONG_KEY = fn(PostFunctionDescriptors.CURRENT_USER_CLASS,
            "full.module.key", PostFunctionDescriptors.REPORTER_MODULE);
    static final String UPDATE_WRONG_KEY = fn(PostFunctionDescriptors.UPDATE_CLASS,
            "full.module.key", "com.atlassian.jira.plugin.system.workflowassigntoreporter-function",
            "field.name", "priority", "field.value", "3");
    static final String UPDATE_KEYED_EXTRA = fn(PostFunctionDescriptors.UPDATE_CLASS,
            "full.module.key", PostFunctionDescriptors.UPDATE_MODULE,
            "field.name", "priority", "field.value", "3", "note", "TOP-SECRET-ARG");
    static final String UPDATE_NO_VALUE = fn(PostFunctionDescriptors.UPDATE_CLASS, "field.name", "priority");

    /** Update Issue Field with its own module key next to the three arguments. */
    static String updateKeyed(String field, String value) {
        return fn(PostFunctionDescriptors.UPDATE_CLASS, "full.module.key", PostFunctionDescriptors.UPDATE_MODULE,
                "field.name", field, "field.value", value);
    }

    /** One local transition 10 Start (Open -&gt; In Progress) with status, the given functions, history, reindex and event. */
    static WorkflowDescriptor single(String functions) {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + DTD + "\n<workflow>"
                + "<meta name=\"jira.description\">Support</meta>"
                + "<initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" "
                + "status=\"open\" step=\"1\"><post-functions>" + fn(CREATE_CLASS) + REINDEX
                + "</post-functions></unconditional-result></results></action></initial-actions>"
                + "<steps><step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + action(10, "Start", 2, STATUS + functions + HISTORY + REINDEX + EVENT) + "</actions></step>"
                + "<step id=\"2\" name=\"In Progress\"><meta name=\"jira.status.id\">3</meta></step>"
                + "</steps></workflow>";
        try {
            return WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A function the change is expected to have inserted: its 0-based index in the list after the change and its exact arguments. */
    record Added(int index, Map<String, String> args) { }

    static Added reporterAt(int index) {
        return new Added(index, Map.of("class.name", PostFunctionDescriptors.REPORTER_CLASS,
                "full.module.key", PostFunctionDescriptors.REPORTER_MODULE));
    }

    static Added currentUserAt(int index) {
        return new Added(index, Map.of("class.name", PostFunctionDescriptors.CURRENT_USER_CLASS,
                "full.module.key", PostFunctionDescriptors.CURRENT_USER_MODULE));
    }

    static Added updateAt(int index, String field, String value) {
        return new Added(index, Map.of("class.name", PostFunctionDescriptors.UPDATE_CLASS, "field.name", field, "field.value", value));
    }

    /**
     * The XML of the whole transition (meta, conditions, validators, pre- and post-functions, results) after deleting from
     * the unconditional result exactly the expected insertions: what must be equal to the XML of the transition before the
     * change. The number of post-functions, the index and the arguments of every expected insertion are asserted first, and
     * the remaining post-functions must be {@code before} (their XML, in order): a function nobody asked for is a failure.
     */
    static String xmlWithoutAdded(ActionDescriptor action, List<String> before, Added... added) {
        List<FunctionDescriptor> list = DescriptorFacts.postFunctions(action.getUnconditionalResult());
        List<FunctionDescriptor> original = new ArrayList<FunctionDescriptor>(list);
        try {
            assertEquals("post-functions: before + the expected insertions", before.size() + added.length, list.size());
            List<Added> byIndexDescending = new ArrayList<Added>(List.of(added));
            byIndexDescending.sort((a, b) -> Integer.compare(b.index(), a.index()));
            for (Added expected : byIndexDescending) {
                assertTrue("index " + expected.index() + " of " + list.size(), expected.index() >= 0 && expected.index() < list.size());
                FunctionDescriptor function = list.get(expected.index());
                assertEquals("type of the function at " + expected.index(), "class", function.getType());
                assertEquals("arguments of the function at " + expected.index(), expected.args(), new HashMap<Object, Object>(function.getArgs()));
                list.remove(expected.index());
            }
            List<String> rest = new ArrayList<String>();
            for (FunctionDescriptor function : list) rest.add(DescriptorFacts.xml(function));
            assertEquals("what remains is exactly what stood before", before, rest);
            return DescriptorFacts.xml(action);
        } finally {
            list.clear();
            list.addAll(original);
        }
    }

    // ---- GH-37: copy_existing ------------------------------------------------------------------------------------

    static final String SR_CLASS = "com.onresolve.jira.groovy.GroovyFunctionPlugin";
    static final String SR_CANNED = "com.onresolve.scriptrunner.canned.jira.workflow.postfunctions.CustomScriptFunction";
    static final String SR_ID = "11111111-1111-1111-1111-111111111111";
    /** A ScriptRunner function with an inline script and the arguments the stand's Reopen has: {@code field} is replaceable. */
    static final String SR_INLINE = fn(SR_CLASS, "FIELD_FUNCTION_ID", SR_ID, "FIELD_NOTES", "Assign from field",
            "FIELD_SCRIPT_FILE_OR_SCRIPT", "TOP-SECRET-BODY", "canned-script", SR_CANNED, "field", "customfield_11900");
    /** The same with a script file: its path (and only its path) may be shown. */
    static final String SR_FILE = fn(SR_CLASS, "FIELD_FUNCTION_ID", "22222222-2222-2222-2222-222222222222",
            "FIELD_SCRIPT_FILE_OR_SCRIPT", "{\"scriptPath\":\"ru/m1440/global/postfunctions/assigne_from_field.groovy\"}",
            "canned-script", SR_CANNED, "field", "customfield_11900");

    /** A ScriptRunner function with an argument whose key name is sensitive. */
    static final String SR_SECRET = fn(SR_CLASS, "FIELD_FUNCTION_ID", "33333333-3333-3333-3333-333333333333",
            "FIELD_SCRIPT_FILE_OR_SCRIPT", "TOP-SECRET-BODY", "canned-script", SR_CANNED, "field", "customfield_11900", "apiToken", "old-token-1",
            "FIELD_ADDITIONAL_SCRIPT", "TOP-SECRET-ADDITIONAL", "myScriptBody", "TOP-SECRET-MYBODY");

    /**
     * Global 31 Reopen -&gt; Open with {@link #SR_INLINE} at position 2; globals 32, 33, 34 (targets, status and the system functions
     * only); local 10 Start (reporter, priority), 11 Resolve (resolution writer), 14 Branch (conditional result), 20 File
     * (script file at position 2); common 41 Close; initial 1 Create.
     */
    static WorkflowDescriptor copyWorkflow() {
        return copyWorkflow(SR_INLINE);
    }

    /** {@link #copyWorkflow()} with another source function at position 2 of 31 Reopen. */
    static WorkflowDescriptor copyWorkflow(String reopenFunction) {
        String system = HISTORY + REINDEX + EVENT;
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + DTD + "\n<workflow>"
                + "<meta name=\"jira.description\">Support</meta>"
                + "<initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" "
                + "status=\"open\" step=\"1\"><post-functions>" + fn(CREATE_CLASS) + REINDEX
                + "</post-functions></unconditional-result></results></action></initial-actions>"
                + "<global-actions>" + action(31, "Reopen", 1, STATUS + reopenFunction + system)
                + action(32, "Tester", 1, STATUS + system) + action(33, "Developer", 1, STATUS + system)
                + action(34, "Reviewer", 1, STATUS + system) + "</global-actions>"
                + "<common-actions>" + action(41, "Close", 1, STATUS + system) + "</common-actions>"
                + "<steps><step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + "<common-action id=\"41\"/>"
                + action(10, "Start", 2, STATUS + REPORTER + update("priority", "3") + system)
                + action(11, "Resolve", 2, STATUS + EditFixtures.writer("1") + system)
                + action(20, "File", 2, STATUS + SR_FILE + system)
                + action(21, "Secret", 2, STATUS + SR_SECRET + system)
                + "<action id=\"14\" name=\"Branch\"><results><result old-status=\"Not Done\" status=\"Done\" step=\"1\">"
                + "<conditions type=\"AND\"><condition type=\"class\"><arg name=\"class.name\">com.acme.jira.PickCondition"
                + "</arg></condition></conditions><post-functions>" + STATUS + SR_INLINE + HISTORY + "</post-functions></result>"
                + "<unconditional-result old-status=\"Not Done\" status=\"Done\" step=\"2\"><post-functions>" + STATUS
                + HISTORY + "</post-functions></unconditional-result></results></action>"
                + "</actions></step>"
                + "<step id=\"2\" name=\"In Progress\"><meta name=\"jira.status.id\">3</meta></step>"
                + "</steps></workflow>";
        try {
            return WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private PostFunctionFixtures() { }

    static String update(String field, String value) {
        return fn(PostFunctionDescriptors.UPDATE_CLASS, "field.name", field, "field.value", value);
    }

    static final String UPDATE_EXTRA = fn(PostFunctionDescriptors.UPDATE_CLASS,
            "field.name", "priority", "field.value", "3", "note", "TOP-SECRET-ARG");

    private static String action(int id, String name, int target, String functions) {
        return EditFixtures.action(id, name, target, "", functions);
    }

    /**
     * Step 1 Open(1), 2 In Progress(3), 3 Done(5). Transitions:
     * 10 Start 1-&gt;2 comment and history; 11 Resolve 2-&gt;3 resolution writer; 12 Mixed 2-&gt;3 reporter, priority 3 and a
     * ScriptRunner function; 13 Bare 2-&gt;3 status only (no history); 14 Branch 2-&gt;3 with a conditional result;
     * 15 Current 2-&gt;3 current user without the module key; 16 Odd 2-&gt;3 reporter and priority with an extra argument;
     * 17 Medium 2-&gt;3 priority 2; 31 global Reopen -&gt;1; 41 common Close 3-&gt;1; initial 1 Create.
     */
    static WorkflowDescriptor workflow() {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + DTD + "\n<workflow>"
                + "<meta name=\"jira.description\">Support</meta>"
                + "<initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" "
                + "status=\"open\" step=\"1\"><post-functions>" + fn(CREATE_CLASS) + REINDEX
                + "</post-functions></unconditional-result></results></action></initial-actions>"
                + "<global-actions>" + action(31, "Reopen", 1, STATUS + HISTORY + REINDEX + EVENT) + "</global-actions>"
                + "<common-actions>" + action(41, "Close", 1, STATUS + HISTORY + REINDEX + EVENT) + "</common-actions>"
                + "<steps>"
                + "<step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + action(10, "Start", 2, STATUS + COMMENT + HISTORY + REINDEX + EVENT) + "</actions></step>"
                + "<step id=\"2\" name=\"In Progress\"><meta name=\"jira.status.id\">3</meta><actions>"
                + "<common-action id=\"41\"/>"
                + action(11, "Resolve", 3, STATUS + EditFixtures.writer("1") + HISTORY + REINDEX + EVENT)
                + action(12, "Mixed", 3, STATUS + REPORTER + update("priority", "3") + SCRIPTRUNNER + HISTORY + REINDEX + EVENT)
                + action(13, "Bare", 3, STATUS)
                + "<action id=\"14\" name=\"Branch\"><results><result old-status=\"Not Done\" status=\"Done\" step=\"1\">"
                + "<conditions type=\"AND\"><condition type=\"class\"><arg name=\"class.name\">com.acme.jira.PickCondition"
                + "</arg></condition></conditions><post-functions>" + STATUS + HISTORY + "</post-functions></result>"
                + "<unconditional-result old-status=\"Not Done\" status=\"Done\" step=\"3\"><post-functions>" + STATUS
                + HISTORY + "</post-functions></unconditional-result></results></action>"
                + action(15, "Current", 3, STATUS + CURRENT_USER_BARE + HISTORY + REINDEX + EVENT)
                + action(16, "Odd", 3, STATUS + REPORTER_EXTRA + UPDATE_EXTRA + HISTORY + REINDEX + EVENT)
                + action(17, "Medium", 3, STATUS + update("priority", "2") + HISTORY + REINDEX + EVENT)
                + "</actions></step>"
                + "<step id=\"3\" name=\"Done\"><meta name=\"jira.status.id\">5</meta></step>"
                + "</steps></workflow>";
        try {
            return WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static ActionDescriptor action(WorkflowDescriptor d, int id) {
        return DescriptorFacts.locate(d).get(id).action();
    }

    /** The class names of the unconditional result's post-functions, in order. */
    static List<String> classes(ActionDescriptor action) {
        List<String> classes = new ArrayList<String>();
        for (FunctionDescriptor f : DescriptorFacts.postFunctions(action.getUnconditionalResult())) {
            classes.add(DescriptorFacts.cls(f));
        }
        return classes;
    }

    /** Every post-function of the unconditional result as XML, in order. */
    static List<String> xml(ActionDescriptor action) {
        List<String> xml = new ArrayList<String>();
        for (FunctionDescriptor f : DescriptorFacts.postFunctions(action.getUnconditionalResult())) {
            xml.add(DescriptorFacts.xml(f));
        }
        return xml;
    }

    static final String STATUS_CLASS = "com.atlassian.jira.workflow.function.issue.UpdateIssueStatusFunction";
    static final String COMMENT_CLASS = "com.atlassian.jira.workflow.function.misc.CreateCommentFunction";
    static final String HISTORY_CLASS = "com.atlassian.jira.workflow.function.issue.GenerateChangeHistoryFunction";
    static final String REINDEX_CLASS = "com.atlassian.jira.workflow.function.issue.IssueReindexFunction";
    static final String EVENT_CLASS = "com.atlassian.jira.workflow.function.event.FireIssueEventFunction";
    static final String SCRIPTRUNNER_CLASS = "com.onresolve.jira.groovy.GroovyFunction";

}
