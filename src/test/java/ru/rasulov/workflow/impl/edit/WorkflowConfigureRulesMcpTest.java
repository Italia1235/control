package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.util.thread.JiraThreadLocalUtil;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.jira.workflow.WorkflowUtil;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import ru.rasulov.common.impl.applies.ApplyJournal;
import ru.rasulov.common.impl.tools.*;
import ru.rasulov.workflow.api.*;
import ru.rasulov.workflow.impl.WorkflowTools;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Real MCP dispatch, planner, native descriptor store and operation journal for create/rules/structural configuration. */
public class WorkflowConfigureRulesMcpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CREATE = "\"create\":{\"name\":\"L010-rules\",\"statuses\":[{\"name\":\"Open\"},{\"name\":\"Done\"}],\"initialStatus\":\"Open\","
            + "\"transitions\":[{\"key\":\"finish\",\"name\":\"Finish\",\"from\":\"Open\",\"to\":\"Done\",\"resolution\":{\"action\":\"SET\",\"value\":\"1\"}}]}";

    private static String request(String rules) { return "{\"dryRun\":true," + CREATE + ",\"transitionRules\":" + rules + "}"; }

    private static ObjectNode envelope(String tool, String arguments) throws Exception {
        ObjectNode request = JSON.createObjectNode(); request.put("jsonrpc", "2.0"); request.put("id", 1); request.put("method", "tools/call");
        ObjectNode params = request.putObject("params"); params.put("name", tool); params.set("arguments", JSON.readTree(arguments));
        return request;
    }

    private interface Check { void run(McpServer server, WorkflowConfigurationFixture world) throws Exception; }

    private static void withServer(Check check) throws Exception {
        try (WorkflowConfigurationFixture world = new WorkflowConfigurationFixture()) {
            ToolRegistry[] registry = new ToolRegistry[1];
            ToolCatalog catalog = new ToolCatalog(mock(PluginAccessor.class));
            Semaphore finished = new Semaphore(0);
            JiraThreadLocalUtil locals = mock(JiraThreadLocalUtil.class);
            doAnswer(c -> { finished.release(); return null; }).when(locals).postCall(any(org.slf4j.Logger.class));
            ApplyJournal applies = mock(ApplyJournal.class);
            OperationRunner runner = new OperationRunner(world.journalFixture.journal, world.journalFixture.guard, () -> registry[0], catalog,
                    mock(JiraAuthenticationContext.class), locals, world.journalFixture.plans, applies);
            try {
                registry[0] = new ToolRegistry(List.of(new WorkflowTools(world.configurer, mock(WorkflowStatusReader.class),
                        mock(WorkflowAssigner.class), mock(WorkflowCloner.class), mock(WorkflowDraftPublisher.class),
                        mock(WorkflowReader.class), mock(WorkflowRenamer.class),
                        mock(StatusUpdater.class), mock(WorkflowCopier.class), mock(WorkflowValidatorReader.class),
                        mock(WorkflowConditionReader.class), mock(WorkflowPostFunctionReader.class), mock(ru.rasulov.workflow.api.WorkflowStatusMigrator.class)),
                        new ChangeTools(world.journalFixture.journal, world.journalFixture.guard, runner, world.journalFixture.plans, applies)));
                check.run(new McpServer(world.journalFixture.guard, catalog, registry[0]), world);
            } finally {
                runner.destroy();
                int submitted = world.journalFixture.entityManager.find(ru.rasulov.common.impl.undo.JournalOperation.class).length;
                assertTrue("operation workers must finish before closing AO", finished.tryAcquire(submitted, 20, TimeUnit.SECONDS));
            }
        }
    }

    private static JsonNode result(McpServer server, String arguments) throws Exception {
        JsonNode rpc = JSON.readTree(server.handle(envelope("configure_workflow", arguments).toString()));
        assertFalse(rpc.toString(), rpc.has("error"));
        return rpc.path("result");
    }

    private static JsonNode call(McpServer server, String tool, JsonNode arguments) throws Exception {
        JsonNode rpc = JSON.readTree(server.handle(envelope(tool, arguments.toString()).toString()));
        assertFalse(rpc.toString(), rpc.has("error"));
        JsonNode response = rpc.path("result");
        assertFalse(response.toString(), response.path("isError").asBoolean());
        return JSON.readTree(response.path("content").get(0).path("text").asText());
    }

    private static ObjectNode existing(WorkflowConfigurationFixture world, String name, String changes) throws Exception {
        ObjectNode request = JSON.createObjectNode(); request.put("dryRun", true);
        ObjectNode target = request.putObject("existing");
        target.put("workflow", name).put("version", "ACTIVE").put("expectedRevision", world.revision(name));
        if (changes != null) target.set("changes", JSON.readTree(changes));
        return request;
    }

    private static JsonNode preview(McpServer server, WorkflowConfigurationFixture world, ObjectNode request) throws Exception {
        String name = request.path("existing").path("workflow").asText();
        String before = DescriptorFacts.definition(world.main.get(name));
        JsonNode preview = call(server, "configure_workflow", request);
        assertEquals(preview.toString(), "WOULD_CHANGE", preview.path("status").asText());
        assertFalse(preview.toString(), preview.path("planId").asText().isEmpty());
        assertEquals(before, DescriptorFacts.definition(world.main.get(name)));
        assertTrue(world.nativeCalls.isEmpty());
        assertEquals(0, world.journalFixture.entityManager.find(ru.rasulov.common.impl.undo.JournalOperation.class).length);
        return preview;
    }

    private static JsonNode apply(McpServer server, JsonNode preview) throws Exception {
        ObjectNode start = JSON.createObjectNode(); start.put("toolName", "configure_workflow");
        start.putObject("arguments").put("dryRun", false).put("planId", preview.path("planId").asText());
        JsonNode started = call(server, "start_operation", start);
        assertFalse(started.toString(), started.path("operationId").asText().isEmpty());
        ObjectNode query = JSON.createObjectNode();
        query.put("operationId", started.path("operationId").asText()).put("waitSeconds", 20);
        JsonNode terminal = call(server, "get_operation", query);
        assertEquals(terminal.toString(), "COMPLETED", terminal.path("status").asText());
        JsonNode saved = terminal.path("result");
        assertEquals(saved.toString(), "UPDATED_INACTIVE", saved.path("status").asText());
        assertTrue(terminal.toString(), terminal.path("execution").path("steps").size() > 0);
        for (JsonNode step : terminal.path("execution").path("steps")) {
            assertEquals(step.toString(), "APPLIED", step.path("writeStatus").asText());
            assertEquals(step.toString(), "MATCH", step.path("verification").asText());
        }
        return saved;
    }

    @Test public void actualScreenPreviewsRemainCompatibleWithTheLiveConsumer() throws Exception {
        var cases = JSON.createArrayNode();
        for (String mode : List.of("no-screen", "same-id", "other-view")) {
            withServer((server, world) -> {
                String name = "L012-screen-consumer";
                WorkflowConfigurationNativeTest.existingGraph(world, name, false);
                world.screen(7, "Form one", List.of("comment"));
                world.screen(9, "Form two", List.of("comment"));
                var initial = DescriptorFacts.locate(world.main.get(name)).get(1).action();
                DescriptorFacts.meta(initial).put(DescriptorFacts.SCREEN_META, "7");
                initial.setView("fieldscreen");
                var target = DescriptorFacts.locate(world.main.get(name)).get(11).action();
                if (!mode.equals("no-screen")) DescriptorFacts.meta(target).put(DescriptorFacts.SCREEN_META, "7");
                target.setView(mode.equals("other-view") ? "other-view" : null);
                ObjectNode evidence = cases.addObject();
                evidence.put("mode", mode).put("workflow", name).put("before", DescriptorFacts.xml(world.main.get(name)));
                var trace = evidence.putArray("trace");
                for (int plan = 0; plan < 2; plan++) {
                    ObjectNode request = existing(world, name, null);
                    ObjectNode rule = request.putArray("transitionRules").addObject().put("actionId", 11);
                    rule.putObject("screen").put("action", "SET").put("screenId", plan == 0 ? "7" : "9");
                    if (plan == 0) rule.putArray("addValidators").addObject().put("template", "comment_required");
                    int writes = world.nativeCalls.size();
                    JsonNode preview = call(server, "configure_workflow", request);
                    assertEquals(preview.toString(), "WOULD_CHANGE", preview.path("status").asText());
                    assertEquals(writes, world.nativeCalls.size());
                    ObjectNode previewEvent = trace.addObject().put("seq", trace.size() + 1).put("tool", "configure_workflow");
                    previewEvent.set("arguments", request);
                    previewEvent.set("result", preview);
                    ObjectNode start = JSON.createObjectNode().put("toolName", "configure_workflow");
                    start.putObject("arguments").put("dryRun", false).put("planId", preview.path("planId").asText());
                    JsonNode started = call(server, "start_operation", start);
                    ObjectNode startEvent = trace.addObject().put("seq", trace.size() + 1).put("tool", "start_operation");
                    startEvent.set("arguments", start);
                    startEvent.set("result", started);
                    ObjectNode query = JSON.createObjectNode().put("operationId", started.path("operationId").asText()).put("waitSeconds", 20);
                    JsonNode terminal = call(server, "get_operation", query);
                    assertEquals(terminal.toString(), "COMPLETED", terminal.path("status").asText());
                    assertEquals(terminal.toString(), "UPDATED_INACTIVE", terminal.path("result").path("status").asText());
                    ObjectNode terminalEvent = trace.addObject().put("seq", trace.size() + 1).put("tool", "get_operation");
                    terminalEvent.set("arguments", query);
                    terminalEvent.set("result", terminal);
                }
                evidence.put("after", DescriptorFacts.xml(world.main.get(name)));
                evidence.set("validators", JSON.valueToTree(new WorkflowValidatorReaderImpl(world.journalFixture.guard,
                        world.inspector, world.fields, world.screens, world.gate).read(name, "ACTIVE")));
                evidence.set("state", JSON.valueToTree(java.util.Map.of("active", false, "hasDraft", false,
                        "consumers", java.util.Map.of("projectCount", 0))));
            });
        }
        Path payload = Files.createTempFile("screen-preview-consumer-", ".json");
        Path output = Files.createTempFile("screen-preview-consumer-", ".log");
        try {
            JSON.writeValue(payload.toFile(), cases);
            Process consumer = new ProcessBuilder("node", "evals/offline/screen-preview-consumer.mjs", payload.toString())
                    .redirectErrorStream(true).redirectOutput(output.toFile()).start();
            boolean finished = consumer.waitFor(30, TimeUnit.SECONDS);
            if (!finished) consumer.destroyForcibly();
            assertTrue("screen consumer timed out", finished);
            assertEquals(Files.readString(output), 0, consumer.exitValue());
        } finally {
            Files.deleteIfExists(payload);
            Files.deleteIfExists(output);
        }
    }

    @Test public void allEightStructuralOperationsPreviewAndApplyThroughMcp() throws Exception {
        withServer((server, world) -> {
            String name = "L012-eight";
            WorkflowDescriptor original = WorkflowUtil.convertXMLtoWorkflowDescriptor(EditFixtures.DTD
                    + "<workflow><meta name=\"acme.owner\">team-a</meta><initial-actions>"
                    + EditFixtures.action(1, "Create", 1, "", EditFixtures.REINDEX) + "</initial-actions><steps>"
                    + "<step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                    + EditFixtures.action(11, "Start", 2, "", EditFixtures.STATUS + EditFixtures.HISTORY)
                    + EditFixtures.action(12, "Stay open", 1, "", EditFixtures.STATUS + EditFixtures.HISTORY)
                    + "</actions></step><step id=\"2\" name=\"In Progress\"><meta name=\"jira.status.id\">2</meta><actions>"
                    + EditFixtures.action(21, "Return", 1, "", EditFixtures.STATUS + EditFixtures.HISTORY)
                    + "</actions></step><step id=\"3\" name=\"Done\"><meta name=\"jira.status.id\">3</meta></step></steps></workflow>");
            world.putWorkflow(name, original, false);
            world.status("4", "Reviewed", "IN_PROGRESS"); world.status("5", "Ready", "IN_PROGRESS");
            world.screen(7, "Existing form", List.of("description"));
            // The same text is deliberately a step key, transition key and new-screen key.
            ObjectNode request = existing(world, name, "["
                    + "{\"op\":\"REMOVE_STATUS\",\"stepId\":3},"
                    + "{\"op\":\"UPDATE_METADATA\",\"description\":\"Revised through MCP\"},"
                    + "{\"op\":\"SET_INITIAL_STATUS\",\"clientKey\":\"local\"},"
                    + "{\"op\":\"REMOVE_TRANSITION\",\"actionId\":21},"
                    + "{\"op\":\"ADD_TRANSITION\",\"transitionKey\":\"local\",\"name\":\"Back\",\"source\":{\"clientKey\":\"local\"},\"targetStepId\":1,\"resolution\":{\"action\":\"CLEAR\"}},"
                    + "{\"op\":\"UPDATE_TRANSITION\",\"actionId\":11,\"name\":\"Begin\",\"source\":{\"stepId\":2},\"targetClientKey\":\"local\",\"screen\":{\"action\":\"SET\",\"screenId\":\"7\"},\"resolution\":{\"action\":\"CLEAR\"}},"
                    + "{\"op\":\"REPLACE_STATUS\",\"stepId\":2,\"statusId\":\"4\"},"
                    + "{\"op\":\"ADD_STATUS\",\"statusId\":\"5\",\"clientKey\":\"local\"}]");
            request.set("newScreens", JSON.readTree("[{\"key\":\"local\",\"name\":\"L012 return form\",\"fieldIds\":[\"description\"]}]"));
            request.set("transitionRules", JSON.readTree("[{\"transitionKey\":\"local\",\"screen\":{\"action\":\"SET\",\"screenKey\":\"local\"},"
                    + "\"addValidators\":[{\"template\":\"required_fields\",\"parameters\":{\"fieldIds\":[\"description\"]}}],"
                    + "\"addConditions\":{\"operator\":\"AND\",\"rules\":[{\"template\":\"group\",\"parameters\":{\"group\":\"admins\"}}]}}]"));
            JsonNode preview = preview(server, world, request);
            for (String op : List.of("ADD_STATUS", "REPLACE_STATUS", "UPDATE_TRANSITION", "ADD_TRANSITION",
                    "REMOVE_TRANSITION", "SET_INITIAL_STATUS", "UPDATE_METADATA", "REMOVE_STATUS"))
                assertTrue(op + ": " + preview, preview.path("diff").toString().contains(op));
            JsonNode saved = apply(server, preview);
            WorkflowDescriptor stored = world.main.get(name);
            assertEquals("Revised through MCP", DescriptorFacts.meta(stored).get("jira.description"));
            assertEquals("team-a", DescriptorFacts.meta(stored).get("acme.owner"));
            assertNull(DescriptorFacts.step(stored, 3));
            assertEquals("4", DescriptorFacts.statusId(DescriptorFacts.step(stored, 2)));
            assertEquals("5", DescriptorFacts.statusId(DescriptorFacts.step(stored, 4)));
            assertTrue("removing a workflow step must not delete its global status", world.statusStore.containsKey("3"));
            assertEquals(4, DescriptorFacts.locate(stored).get(1).action().getUnconditionalResult().getStep());
            assertEquals("keep me 1", DescriptorFacts.meta(DescriptorFacts.locate(stored).get(1).action()).get("jira.description"));
            ActionDescriptor updated = DescriptorFacts.locate(stored).get(11).action();
            assertEquals("Begin", updated.getName());
            assertEquals(List.of(2), DescriptorFacts.locate(stored).get(11).sources());
            assertEquals(4, updated.getUnconditionalResult().getStep());
            assertEquals("7", DescriptorFacts.meta(updated).get(DescriptorFacts.SCREEN_META));
            assertEquals("CLEAR", DescriptorFacts.rule(updated).action());
            assertEquals("keep me 11", DescriptorFacts.meta(updated).get("jira.description"));
            assertFalse(DescriptorFacts.locate(stored).containsKey(21));
            JsonNode mapped = null;
            for (JsonNode transition : saved.path("transitions")) if ("local".equals(transition.path("transitionKey").asText())) mapped = transition;
            assertNotNull(saved.toString(), mapped);
            int actionId = mapped.path("actionId").asInt();
            ActionDescriptor added = DescriptorFacts.locate(stored).get(actionId).action();
            assertEquals("Back", added.getName()); assertEquals(1, added.getUnconditionalResult().getStep());
            assertEquals(List.of(4), DescriptorFacts.locate(stored).get(actionId).sources());
            assertEquals(List.of("description"), RequiredFieldsDescriptor.scan(added).get(0).fieldIds());
            assertEquals(1, added.getRestriction().getConditionsDescriptor().getConditions().size());
            assertEquals("fieldscreen", added.getView());
            assertEquals(mapped.path("screenId").asText(), DescriptorFacts.meta(added).get(DescriptorFacts.SCREEN_META));
            assertNotNull(world.screenStore.get(Long.valueOf(mapped.path("screenId").asText())));
            boolean stepMapped = false, screenMapped = false;
            for (JsonNode object : saved.path("objects")) {
                if ("STEP".equals(object.path("kind").asText()) && "local".equals(object.path("clientKey").asText())) {
                    assertEquals(4, object.path("stepId").asInt()); stepMapped = true;
                }
                if ("SCREEN".equals(object.path("kind").asText()) && "local".equals(object.path("key").asText())) {
                    assertEquals(mapped.path("screenId").asText(), object.path("screenId").asText()); screenMapped = true;
                }
            }
            assertTrue(saved.toString(), stepMapped); assertTrue(saved.toString(), screenMapped);
            assertEquals(List.of("screen", "tab", "field", "workflow-save"), world.nativeCalls);
        });
    }

    @Test public void structuralScreenClearAndRuleKeepApplyWithoutAConflict() throws Exception {
        withServer((server, world) -> {
            String name = "L012-clear";
            WorkflowConfigurationNativeTest.existingGraph(world, name, false);
            world.screen(7, "Original form", List.of("description"));
            ActionDescriptor original = DescriptorFacts.locate(world.main.get(name)).get(11).action();
            DescriptorFacts.meta(original).put(DescriptorFacts.SCREEN_META, "7"); original.setView("fieldscreen");
            ObjectNode request = existing(world, name, "[{\"op\":\"UPDATE_TRANSITION\",\"actionId\":11,\"screen\":{\"action\":\"CLEAR\"},\"resolution\":{\"action\":\"CLEAR\"}}]");
            request.set("transitionRules", JSON.readTree("[{\"actionId\":11,\"screen\":\"KEEP\",\"addValidators\":[{\"template\":\"required_fields\",\"parameters\":{\"fieldIds\":[\"description\"]}}]}]"));
            apply(server, preview(server, world, request));
            ActionDescriptor stored = DescriptorFacts.locate(world.main.get(name)).get(11).action();
            assertFalse(DescriptorFacts.meta(stored).containsKey(DescriptorFacts.SCREEN_META));
            assertFalse("fieldscreen".equals(stored.getView()));
            assertEquals("CLEAR", DescriptorFacts.rule(stored).action());
            assertEquals(List.of("description"), RequiredFieldsDescriptor.scan(stored).get(0).fieldIds());
            assertEquals(List.of("workflow-save"), world.nativeCalls);
        });
    }

    @Test public void existingRulesOnlyWithoutChangesStillPreviewAndApplyThroughMcp() throws Exception {
        withServer((server, world) -> {
            WorkflowConfigurationNativeTest.existingGraph(world, "L012-rules-only", false);
            ObjectNode request = existing(world, "L012-rules-only", null);
            request.set("transitionRules", JSON.readTree("[{\"actionId\":11,\"addValidators\":[{\"template\":\"required_fields\",\"parameters\":{\"fieldIds\":[\"description\"]}}]}]"));
            apply(server, preview(server, world, request));
            ActionDescriptor stored = DescriptorFacts.locate(world.main.get("L012-rules-only")).get(11).action();
            assertEquals("Start", stored.getName());
            assertEquals(List.of("description"), RequiredFieldsDescriptor.scan(stored).get(0).fieldIds());
            assertEquals(List.of("workflow-save"), world.nativeCalls);
        });
    }

    @Test public void optionalCaseSensitiveAndMaximumLengthTransitionKeysApplyThroughMcp() throws Exception {
        withServer((server, world) -> {
            String name = "L012-keys", longest = "k".repeat(255);
            WorkflowConfigurationNativeTest.existingGraph(world, name, false);
            ObjectNode request = existing(world, name, "["
                    + "{\"op\":\"ADD_TRANSITION\",\"transitionKey\":\"return\",\"name\":\"Lower\",\"source\":{\"stepId\":2},\"targetStepId\":1,\"resolution\":{\"action\":\"PRESERVE\"}},"
                    + "{\"op\":\"ADD_TRANSITION\",\"transitionKey\":\"Return\",\"name\":\"Upper\",\"source\":{\"stepId\":2},\"targetStepId\":1},"
                    + "{\"op\":\"ADD_TRANSITION\",\"transitionKey\":\"" + longest + "\",\"name\":\"Longest\",\"source\":{\"stepId\":2},\"targetStepId\":1},"
                    + "{\"op\":\"ADD_TRANSITION\",\"name\":\"Unkeyed\",\"source\":{\"fromAny\":true},\"targetStepId\":1,\"resolution\":{\"action\":\"CLEAR\"}}]");
            request.set("transitionRules", JSON.readTree("[{\"transitionKey\":\"return\",\"addValidators\":[{\"template\":\"required_fields\",\"parameters\":{\"fieldIds\":[\"description\"]}}]},"
                    + "{\"transitionKey\":\"Return\",\"addConditions\":{\"operator\":\"AND\",\"rules\":[{\"template\":\"group\",\"parameters\":{\"group\":\"admins\"}}]}},"
                    + "{\"transitionKey\":\"" + longest + "\",\"addValidators\":[{\"template\":\"required_fields\",\"parameters\":{\"fieldIds\":[\"assignee\"]}}]}]"));
            JsonNode saved = apply(server, preview(server, world, request));
            int keyed = 0;
            for (JsonNode transition : saved.path("transitions")) {
                String key = transition.path("transitionKey").asText();
                if (key.isEmpty()) continue;
                ActionDescriptor action = DescriptorFacts.locate(world.main.get(name)).get(transition.path("actionId").asInt()).action();
                if ("return".equals(key)) {
                    assertEquals("Lower", action.getName());
                    assertEquals(List.of("description"), RequiredFieldsDescriptor.scan(action).get(0).fieldIds());
                } else if ("Return".equals(key)) {
                    assertEquals("Upper", action.getName());
                    assertEquals(1, action.getRestriction().getConditionsDescriptor().getConditions().size());
                } else {
                    assertEquals(longest, key); assertEquals("Longest", action.getName());
                    assertEquals(List.of("assignee"), RequiredFieldsDescriptor.scan(action).get(0).fieldIds());
                }
                keyed++;
            }
            assertEquals(3, keyed);
            assertTrue(DescriptorFacts.locate(world.main.get(name)).values().stream()
                    .anyMatch(l -> l.kind() == DescriptorFacts.Kind.GLOBAL && "Unkeyed".equals(l.action().getName())));
            assertEquals(List.of("workflow-save"), world.nativeCalls);
        });
    }

    private static void refused(String rules, String token) throws Exception {
        withServer((server, world) -> {
            JsonNode result = result(server, request(rules));
            String text = result.path("content").get(0).path("text").asText();
            assertTrue(result.toString(), result.path("isError").asBoolean());
            assertTrue(text, text.contains(token));
            assertFalse(text, text.contains("planId"));
            assertTrue(world.nativeCalls.isEmpty());
            assertEquals(0, world.journalFixture.entityManager.find(ru.rasulov.common.impl.undo.JournalOperation.class).length);
        });
    }

    @Test public void existingStructuralChangesReachTheRealMcpPreviewWithoutWrites() throws Exception {
        withServer((server, world) -> {
            world.putWorkflow("L012-existing", EditFixtures.workflow(), false);
            String arguments = "{\"dryRun\":true,\"existing\":{\"workflow\":\"L012-existing\",\"version\":\"ACTIVE\","
                    + "\"expectedRevision\":\"" + world.revision("L012-existing") + "\","
                    + "\"changes\":[{\"op\":\"UPDATE_METADATA\",\"description\":\"LOCAL-012 revised\"}]}}";
            JsonNode response = result(server, arguments);
            assertFalse(response.toString(), response.path("isError").asBoolean());
            JsonNode preview = JSON.readTree(response.path("content").get(0).path("text").asText());
            assertEquals(preview.toString(), "WOULD_CHANGE", preview.path("status").asText());
            assertFalse(preview.toString(), preview.path("planId").asText().isEmpty());
            assertTrue(world.nativeCalls.isEmpty());
            assertEquals(0, world.journalFixture.entityManager.find(ru.rasulov.common.impl.undo.JournalOperation.class).length);
        });
    }

    @Test public void typeInsteadOfTemplateIsRefusedByName() throws Exception {
        refused("[{\"transitionKey\":\"finish\",\"addValidators\":[{\"type\":\"required_fields\",\"parameters\":{\"fieldIds\":[\"description\"]}}]}]", "\"type\"");
    }

    @Test public void extraKeyInAConditionIsRefusedByName() throws Exception {
        refused("[{\"transitionKey\":\"finish\",\"addConditions\":{\"operator\":\"AND\",\"rules\":[{\"template\":\"group\",\"extraKey\":\"x\",\"parameters\":{\"group\":\"admins\"}}]}}]", "\"extraKey\"");
    }

    @Test public void extraKeyInParametersIsRefusedByName() throws Exception {
        refused("[{\"transitionKey\":\"finish\",\"addValidators\":[{\"template\":\"required_fields\",\"parameters\":{\"fieldIds\":[\"description\"],\"bogusKey\":1}}]}]", "\"bogusKey\"");
    }

    @Test public void conditionsGivenAsAnArrayAreRefused() throws Exception {
        refused("[{\"transitionKey\":\"finish\",\"addConditions\":[{\"template\":\"group\",\"parameters\":{\"group\":\"admins\"}}]}]", "'addConditions'");
    }

    @Test public void validRulesAndResolutionOnATransitionIntoDoneReachTheCreatePreviewDiff() throws Exception {
        withServer((server, world) -> {
            JsonNode result = result(server, request("[{\"transitionKey\":\"finish\",\"addValidators\":[{\"template\":\"required_fields\",\"parameters\":{\"fieldIds\":[\"description\"]}}],"
                    + "\"addConditions\":{\"operator\":\"AND\",\"rules\":[{\"template\":\"project_role\",\"parameters\":{\"roles\":[\"10000\"]}}]}}]"));
            assertFalse(result.toString(), result.path("isError").asBoolean());
            JsonNode preview = JSON.readTree(result.path("content").get(0).path("text").asText());
            assertEquals(preview.toString(), "WOULD_CREATE", preview.path("status").asText());
            assertFalse(preview.path("planId").asText().isEmpty());
            StringBuilder diff = new StringBuilder();
            for (JsonNode line : preview.path("diff")) diff.append(line.asText()).append('\n');
            assertTrue(diff.toString(), diff.toString().toLowerCase().contains("validator"));
            assertTrue(diff.toString(), diff.toString().toLowerCase().contains("condition"));
            assertTrue(world.nativeCalls.isEmpty());
        });
    }

    @Test public void validConditionTemplatesAndXmlWhitespaceDescriptionReachPreview() throws Exception {
        for (String condition : new String[] {
                "{\"template\":\"group\",\"parameters\":{\"group\":\"admins\"}}",
                "{\"template\":\"project_role\",\"parameters\":{\"roles\":[10000]}}",
                "{\"template\":\"project_role\",\"parameters\":{\"roles\":[10000],\"invert\":false}}",
                "{\"template\":\"only_reporter\",\"parameters\":{}}",
                "{\"template\":\"only_assignee\",\"parameters\":{}}"}) {
            withServer((server, world) -> {
                ObjectNode arguments = (ObjectNode) JSON.readTree(request("[{\"transitionKey\":\"finish\",\"addConditions\":{\"operator\":\"AND\",\"rules\":["
                        + condition + "]}}]"));
                ((ObjectNode) arguments.get("create")).put("description", "First\tline\nSecond\rline");
                JsonNode result = result(server, arguments.toString());
                assertFalse(result.toString(), result.path("isError").asBoolean());
                JsonNode preview = JSON.readTree(result.path("content").get(0).path("text").asText());
                assertEquals(preview.toString(), "WOULD_CREATE", preview.path("status").asText());
                assertFalse(preview.toString(), preview.path("planId").asText().isEmpty());
                assertTrue(world.nativeCalls.isEmpty());
                assertEquals(0, world.journalFixture.entityManager.find(ru.rasulov.common.impl.undo.JournalOperation.class).length);
            });
        }
    }

    @Test public void validatorRemovalPreviewsAndAppliesThroughMcp() throws Exception {
        withServer((server, world) -> {
            String name = WorkflowConfigurationFixture.RM;
            world.screen(9, "Form", List.of());
            world.putWorkflow(name, ValidatorFixtures.removalWorkflow(), false);
            String fingerprint = world.validator(name, "ACTIVE", 21, 1).getFingerprint();
            ObjectNode request = existing(world, name, null);
            request.set("transitionRules", JSON.readTree("[{\"actionId\":21,\"removeValidators\":[{\"position\":1,\"expectedFingerprint\":\"" + fingerprint
                    + "\"}]},{\"actionId\":22,\"removeRequiredFields\":[\"customfield_SP\"]}]"));
            JsonNode preview = preview(server, world, request);
            List<String> diff = new java.util.ArrayList<>();
            preview.path("diff").forEach(line -> diff.add(line.asText()));
            assertTrue(diff.toString(), diff.stream().anyMatch(line -> line.startsWith("REMOVE_VALIDATOR: 21 position 1 REQUIRED_FIELDS fingerprint " + fingerprint)));
            assertTrue(diff.toString(), diff.stream().anyMatch(line -> line.startsWith("UPDATE_VALIDATOR_FIELDS: 22 position 1")));
            assertTrue(preview.path("warnings").toString(), preview.path("warnings").toString().contains("weakens"));
            apply(server, preview);
            assertEquals(2, RequiredFieldsDescriptor.scan(DescriptorFacts.locate(world.main.get(name)).get(21).action()).size());
            assertEquals(List.of("customfield_X"), RequiredFieldsDescriptor.scan(DescriptorFacts.locate(world.main.get(name)).get(22).action()).get(0).fieldIds());
            assertEquals(List.of("workflow-save"), world.nativeCalls);
        });
    }

    @Test public void malformedRemovalBlocksAreRefusedByNameBeforeAnyPreview() throws Exception {
        String good = "{\"position\":1,\"expectedFingerprint\":\"" + "a".repeat(64) + "\"}";
        refused("[{\"transitionKey\":\"finish\",\"removeValidators\":[{\"position\":1,\"expectedFingerprint\":\"" + "a".repeat(64) + "\",\"extraKey\":true}]}]", "\"extraKey\"");
        refused("[{\"transitionKey\":\"finish\",\"removeValidators\":null}]", "'removeValidators'");
        refused("[{\"transitionKey\":\"finish\",\"removeRequiredFields\":null}]", "'removeRequiredFields'");
        refused("[{\"transitionKey\":\"finish\",\"removeValidators\":" + good + "}]", "'removeValidators'");
        refused("[{\"transitionKey\":\"finish\",\"removeRequiredFields\":\"customfield_SP\"}]", "'removeRequiredFields'");
        refused("[{\"transitionKey\":\"finish\",\"removeValidators\":[{\"position\":\"1\",\"expectedFingerprint\":\"" + "a".repeat(64) + "\"}]}]", "position");
        refused("[{\"transitionKey\":\"finish\",\"removeValidators\":[{\"position\":1.5,\"expectedFingerprint\":\"" + "a".repeat(64) + "\"}]}]", "position");
        refused("[{\"transitionKey\":\"finish\",\"removeValidators\":[{\"position\":1,\"expectedFingerprint\":5}]}]", "expectedFingerprint");
        refused("[{\"transitionKey\":\"finish\",\"removeRequiredFields\":[5]}]", "removeRequiredFields");
        refused("[{\"transitionKey\":\"finish\",\"removeRequiredFields\":[null]}]", "removeRequiredFields");
    }

    @Test public void conditionRemovalPreviewsAndAppliesThroughMcp() throws Exception {
        withServer((server, world) -> {
            String name = WorkflowConfigurationFixture.CW;
            world.screen(9, "Form", List.of());
            world.putWorkflow(name, ConditionFixtures.removalWorkflow(), false);
            String group = world.conditionNode(name, "ACTIVE", 21, 1).getFingerprint();
            String inner = world.conditionNode(name, "ACTIVE", 14, 2, 1).getFingerprint();
            ObjectNode request = existing(world, name, null);
            request.set("transitionRules", JSON.readTree("[{\"actionId\":21,\"removeConditions\":[{\"path\":[1],\"expectedFingerprint\":\"" + group
                    + "\"}]},{\"actionId\":14,\"removeConditions\":[{\"path\":[2,1],\"expectedFingerprint\":\"" + inner + "\"}]}]"));
            JsonNode preview = preview(server, world, request);
            List<String> diff = new java.util.ArrayList<>();
            preview.path("diff").forEach(line -> diff.add(line.asText()));
            assertTrue(diff.toString(), diff.contains("REMOVE_CONDITION: 21 path [1] GROUP fingerprint " + group + " effect WIDENS group Team-A"));
            assertTrue(diff.toString(), diff.contains("REMOVE_CONDITION: 14 path [2, 1] GROUP fingerprint " + inner + " effect NARROWS group Inner"));
            assertTrue(diff.toString(), diff.contains("NORMALIZE_CONDITION_GROUP: 14 path [2] OR -> AND"));
            String warnings = preview.path("warnings").toString();
            assertTrue(warnings, warnings.contains("widens") && warnings.contains("narrows"));
            apply(server, preview);
            assertEquals(1, DescriptorFacts.locate(world.main.get(name)).get(21).action().getRestriction().getConditionsDescriptor().getConditions().size());
            assertEquals(2, DescriptorFacts.locate(world.main.get(name)).get(14).action().getRestriction().getConditionsDescriptor().getConditions().size());
            assertEquals(List.of("workflow-save"), world.nativeCalls);
            assertEquals("PROJECT_ROLE", world.conditionNode(name, "ACTIVE", 21, 1).getKind());
        });
    }

    private static String previousStatusRule(String parameters) {
        return "[{\"transitionKey\":\"finish\",\"addConditions\":{\"operator\":\"AND\",\"rules\":[{\"template\":\"previous_status\",\"parameters\":" + parameters + "}]}}]";
    }

    @Test public void aPreviousStatusConditionPreviewsAndAppliesThroughMcpAndIsReadBack() throws Exception {
        withServer((server, world) -> {
            String name = ConditionFixtures.PREVIOUS;
            world.screen(9, "Form", List.of());
            world.putWorkflow(name, ConditionFixtures.previousStatusWorkflow(), false);
            ObjectNode request = existing(world, name, null);
            request.set("transitionRules", JSON.readTree("[{\"actionId\":21,\"addConditions\":{\"operator\":\"AND\",\"rules\":["
                    + "{\"template\":\"previous_status\",\"parameters\":{\"statusId\":\"1\",\"mode\":\"ANY_PREVIOUS\"}}]}}]"));
            JsonNode preview = preview(server, world, request);
            List<String> diff = new java.util.ArrayList<>();
            preview.path("diff").forEach(line -> diff.add(line.asText()));
            assertTrue(diff.toString(), diff.contains("ADD_CONDITION: 21 previous_status statusId 1 'Open' mode ANY_PREVIOUS"));
            String warnings = preview.path("warnings").toString();
            assertTrue(warnings, warnings.contains("available only when the issue has ever been in status 'Open' (1), the current stay included")
                    && !warnings.contains("Control plugin"));
            apply(server, preview);
            assertEquals(3, DescriptorFacts.locate(world.main.get(name)).get(21).action().getRestriction().getConditionsDescriptor().getConditions().size());
            assertEquals(List.of("workflow-save"), world.nativeCalls);
            var node = world.conditionNode(name, "ACTIVE", 21, 3);
            assertEquals(java.util.Arrays.asList("PREVIOUS_STATUS", "1", "Open", "ANY_PREVIOUS", null),
                    java.util.Arrays.asList(node.getKind(), node.getStatusId(), node.getStatusName(), node.getMode(), node.getInverted()));
            assertEquals("com.onresolve.scriptrunner.canned.jira.workflow.conditions.PreviousStatusCondition",
                    ConditionDescriptors.leaves(DescriptorFacts.locate(world.main.get(name)).get(21).action()).get(2).getArgs().get("canned-script"));
        });
    }

    @Test public void aPreviousStatusConditionWithInvertIsRefusedBecauseScriptRunnerCannotInvertIt() throws Exception {
        withServer((server, world) -> {
            String name = ConditionFixtures.PREVIOUS;
            world.screen(9, "Form", List.of());
            world.putWorkflow(name, ConditionFixtures.previousStatusWorkflow(), false);
            ObjectNode request = existing(world, name, null);
            request.set("transitionRules", JSON.readTree("[{\"actionId\":21,\"addConditions\":{\"operator\":\"AND\",\"rules\":["
                    + "{\"template\":\"previous_status\",\"parameters\":{\"statusId\":\"1\",\"mode\":\"ANY_PREVIOUS\",\"invert\":true}}]}}]"));
            JsonNode rpc = JSON.readTree(server.handle(envelope("configure_workflow", request.toString()).toString())).path("result");
            assertTrue(rpc.toString(), rpc.path("isError").asBoolean());
            JsonNode result = JSON.readTree(rpc.path("content").get(0).path("text").asText());
            assertEquals(result.toString(), "VALIDATION_ERROR", result.path("errorCode").asText());
            assertTrue(result.toString(), result.toString().contains("previous_status has no invert"));
            assertTrue(world.nativeCalls.isEmpty());
        });
    }

    @Test public void aPreviousStatusConditionWithAnExtraKeyOrAWronglyTypedParameterIsRefusedByNameBeforeAnyPreview() throws Exception {
        refused(previousStatusRule("{\"statusId\":\"1\",\"mode\":\"ANY_PREVIOUS\",\"extraKey\":\"x\"}"), "extraKey");
        refused(previousStatusRule("{\"statusId\":\"1\",\"mode\":\"ANY_PREVIOUS\",\"group\":\"admins\"}"), "group");
        refused(previousStatusRule("{\"statusId\":1,\"mode\":\"ANY_PREVIOUS\"}"), "statusId");
        refused(previousStatusRule("{\"statusId\":\"1\",\"mode\":5}"), "mode");
        refused(previousStatusRule("{\"statusId\":\"1\",\"mode\":\"ANY_PREVIOUS\",\"invert\":\"true\"}"), "invert");
        refused(previousStatusRule("{\"statusId\":\"1\",\"mode\":\"ANY_PREVIOUS\",\"invert\":null}"), "invert");
        refused(previousStatusRule("[\"1\"]"), "parameters");
    }

    @Test public void malformedConditionRemovalBlocksAreRefusedByNameBeforeAnyPreview() throws Exception {
        String fingerprint = "a".repeat(64);
        refused("[{\"transitionKey\":\"finish\",\"removeConditions\":[{\"path\":[1],\"expectedFingerprint\":\"" + fingerprint + "\",\"extraKey\":true}]}]", "\"extraKey\"");
        refused("[{\"transitionKey\":\"finish\",\"removeConditions\":null}]", "'removeConditions'");
        refused("[{\"transitionKey\":\"finish\",\"removeConditions\":{\"path\":[1],\"expectedFingerprint\":\"" + fingerprint + "\"}}]", "'removeConditions'");
        refused("[{\"transitionKey\":\"finish\",\"removeConditions\":[5]}]", "removeConditions");
        refused("[{\"transitionKey\":\"finish\",\"removeConditions\":[null]}]", "removeConditions");
        refused("[{\"transitionKey\":\"finish\",\"removeConditions\":[{\"path\":\"1\",\"expectedFingerprint\":\"" + fingerprint + "\"}]}]", "path");
        refused("[{\"transitionKey\":\"finish\",\"removeConditions\":[{\"path\":[\"1\"],\"expectedFingerprint\":\"" + fingerprint + "\"}]}]", "path");
        refused("[{\"transitionKey\":\"finish\",\"removeConditions\":[{\"path\":[1.5],\"expectedFingerprint\":\"" + fingerprint + "\"}]}]", "path");
        refused("[{\"transitionKey\":\"finish\",\"removeConditions\":[{\"path\":[1],\"expectedFingerprint\":5}]}]", "expectedFingerprint");
    }

    @Test public void postFunctionRemovalPreviewsAndAppliesThroughMcp() throws Exception {
        withServer((server, world) -> {
            String name = "W";
            world.putWorkflow(name, PostFunctionFixtures.workflow(), false);
            String reporter = world.postFunction(name, "ACTIVE", 12, 2).getFingerprint();
            String priority = world.postFunction(name, "ACTIVE", 12, 3).getFingerprint();
            ObjectNode request = existing(world, name, null);
            request.set("transitionRules", JSON.readTree("[{\"actionId\":12,\"removePostFunctions\":[{\"position\":2,\"expectedFingerprint\":\"" + reporter
                    + "\"},{\"position\":3,\"expectedFingerprint\":\"" + priority + "\"}],\"addPostFunctions\":[{\"template\":\"assign_to_current_user\"}]}]"));
            JsonNode preview = preview(server, world, request);
            List<String> diff = new java.util.ArrayList<>();
            preview.path("diff").forEach(line -> diff.add(line.asText()));
            assertTrue(diff.toString(), diff.contains("REMOVE_POST_FUNCTION: 12 position 2 ASSIGN_TO_REPORTER fingerprint " + reporter));
            assertTrue(diff.toString(), diff.contains("REMOVE_POST_FUNCTION: 12 position 3 UPDATE_ISSUE_FIELD fingerprint " + priority + " fieldId priority value '3'"));
            assertTrue(preview.path("warnings").toString(), preview.path("warnings").toString().contains("Removing post-functions changes what transition(s) [12]"));
            JsonNode shown = null;
            for (JsonNode t : preview.path("transitions")) if (t.path("actionId").asInt() == 12) shown = t.path("postFunctions");
            assertNotNull(preview.toString(), shown);
            assertEquals(preview.toString(), "ASSIGN_TO_CURRENT_USER", shown.get(2).path("kind").asText());
            apply(server, preview);
            assertEquals(List.of(PostFunctionFixtures.STATUS_CLASS, PostFunctionFixtures.SCRIPTRUNNER_CLASS, PostFunctionDescriptors.CURRENT_USER_CLASS,
                    PostFunctionFixtures.HISTORY_CLASS, PostFunctionFixtures.REINDEX_CLASS, PostFunctionFixtures.EVENT_CLASS),
                    PostFunctionFixtures.classes(DescriptorFacts.locate(world.main.get(name)).get(12).action()));
            assertEquals(List.of("workflow-save"), world.nativeCalls);
        });
    }

    // ---- GH-52: the condition tree --------------------------------------------------------------------------------

    private static final String TREE_EXAMPLE = "{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"AND\"},"
            + "{\"parent\":1,\"kind\":\"GROUP\",\"operator\":\"OR\"},"
            + "{\"parent\":2,\"kind\":\"LEAF\",\"template\":\"only_assignee\",\"parameters\":{}},"
            + "{\"parent\":2,\"kind\":\"LEAF\",\"template\":\"project_role\",\"parameters\":{\"roles\":[\"Developers\"]}},"
            + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"project_role\",\"parameters\":{\"roles\":[\"Interns\"],\"invert\":true}}";
    private static final String TREE_EXPRESSION = "((only_assignee OR project_role [10000]) AND NOT project_role [10100])";

    private static void interns(WorkflowConfigurationFixture world) {
        com.atlassian.jira.security.roles.ProjectRole developers = world.roles.getProjectRole(10000L);
        com.atlassian.jira.security.roles.ProjectRole interns = mock(com.atlassian.jira.security.roles.ProjectRole.class);
        when(interns.getId()).thenReturn(10100L);
        when(interns.getName()).thenReturn("Interns");
        when(world.roles.getProjectRole(10100L)).thenReturn(interns);
        when(world.roles.getProjectRoles()).thenReturn(List.of(developers, interns));
    }

    private static JsonNode applied(McpServer server, JsonNode preview, String status) throws Exception {
        ObjectNode start = JSON.createObjectNode(); start.put("toolName", "configure_workflow");
        start.putObject("arguments").put("dryRun", false).put("planId", preview.path("planId").asText());
        JsonNode started = call(server, "start_operation", start);
        ObjectNode query = JSON.createObjectNode();
        query.put("operationId", started.path("operationId").asText()).put("waitSeconds", 20);
        JsonNode terminal = call(server, "get_operation", query);
        assertEquals(terminal.toString(), "COMPLETED", terminal.path("status").asText());
        assertEquals(terminal.toString(), status, terminal.path("result").path("status").asText());
        for (JsonNode step : terminal.path("execution").path("steps")) {
            assertEquals(step.toString(), "APPLIED", step.path("writeStatus").asText());
            assertEquals(step.toString(), "MATCH", step.path("verification").asText());
        }
        return terminal.path("result");
    }

    private static List<String> diffOf(JsonNode preview) {
        List<String> diff = new java.util.ArrayList<>();
        preview.path("diff").forEach(line -> diff.add(line.asText()));
        return diff;
    }

    private static com.fasterxml.jackson.databind.JsonNode failed(McpServer server, String arguments, String code, String... mentions) throws Exception {
        JsonNode result = result(server, arguments);
        JsonNode body = JSON.readTree(result.path("content").get(0).path("text").asText());
        String text = result.path("content").get(0).path("text").asText();
        assertEquals(text, code, body.path("errorCode").asText());
        assertTrue(text, body.path("planId").isMissingNode() || body.path("planId").isNull());
        for (String mention : mentions) assertTrue(text, text.contains(mention));
        return body;
    }

    private static com.atlassian.jira.user.ApplicationUser alice(WorkflowConfigurationFixture world) {
        com.atlassian.jira.user.ApplicationUser alice = mock(com.atlassian.jira.user.ApplicationUser.class);
        when(alice.getKey()).thenReturn("alice");
        when(world.users.getUserByKey("alice")).thenReturn(alice);
        return alice;
    }

    private static String treeRules(String nodes) {
        return "[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + nodes + "]}}]";
    }

    @Test public void aConditionTreeIsCreatedWithATransitionKeyThroughMcpAndTheSavedWorkflowReadsBackWithTheRightMeaning() throws Exception {
        withServer((server, world) -> {
            interns(world);
            String name = "L010-rules";
            JsonNode result = result(server, request(treeRules(TREE_EXAMPLE)));
            assertFalse(result.toString(), result.path("isError").asBoolean());
            JsonNode preview = JSON.readTree(result.path("content").get(0).path("text").asText());
            assertEquals(preview.toString(), "WOULD_CREATE", preview.path("status").asText());
            assertFalse(preview.path("planId").asText().isEmpty());
            assertTrue(world.nativeCalls.isEmpty());
            List<String> diff = diffOf(preview);
            assertTrue(diff.toString(), diff.contains("ADD_CONDITION_GROUP: 11 path [] operator AND"));
            assertTrue(diff.toString(), diff.contains("ADD_CONDITION: 11 path [1, 1] only_assignee"));
            assertTrue(diff.toString(), diff.contains("CONDITION_EXPRESSION_AFTER: 11 " + TREE_EXPRESSION));
            assertTrue(diff.toString(), diff.contains("CONDITION_EXPRESSION_BEFORE: 11 no conditions"));

            applied(server, preview, "CREATED");

            var tree = world.conditions(name, "ACTIVE").getTransitions().stream().filter(t -> t.getActionId() == 11).findFirst().orElseThrow();
            assertEquals(TREE_EXPRESSION, tree.getExpression());
            assertEquals("COMPOUND", tree.getRoot().getKind());
            assertEquals("AND", tree.getRoot().getOperator());
            assertEquals("OR", tree.getRoot().getChildren().get(0).getOperator());
            assertEquals(Boolean.TRUE, tree.getRoot().getChildren().get(1).getInverted());
            assertEquals("Interns", tree.getRoot().getChildren().get(1).getRoles().get(0).getName());
            assertEquals("00101010", ConditionTruthTable.of(tree.getRoot(), 10000L, 10100L));
            assertEquals("the other transitions of the new workflow have no conditions", 0L,
                    world.conditions(name, "ACTIVE").getTransitions().stream().filter(t -> t.getActionId() != 11 && t.getRoot() != null).count());
        });
    }

    @Test public void aConditionTreeOnAnExistingTransitionIsAppliedThroughTheOperationProtocolInEveryVersionMode() throws Exception {
        for (String mode : List.of("inactive", "activeToDraft", "draft")) {
            withServer((server, world) -> {
                interns(world);
                String name = "L052-" + mode;
                WorkflowConfigurationNativeTest.existingGraph(world, name, !mode.equals("inactive"));
                if (mode.equals("draft")) world.drafts.put(name, WorkflowConfigurationFixture.copy(world.main.get(name)));
                String before = DescriptorFacts.definition(world.main.get(name));
                ObjectNode request = existing(world, name, null);
                if (mode.equals("draft")) ((ObjectNode) request.get("existing")).put("version", "DRAFT");
                request.set("transitionRules", JSON.readTree("[{\"actionId\":11,\"conditionTree\":{\"nodes\":[" + TREE_EXAMPLE + "]}}]"));
                JsonNode preview = call(server, "configure_workflow", request);
                assertEquals(mode + preview, "WOULD_CHANGE", preview.path("status").asText());
                assertEquals(mode.equals("inactive") ? "ACTIVE" : "DRAFT", preview.path("targetVersion").asText());
                assertTrue(world.nativeCalls.isEmpty());
                assertEquals(0, world.journalFixture.entityManager.find(ru.rasulov.common.impl.undo.JournalOperation.class).length);

                JsonNode saved = applied(server, preview, mode.equals("inactive") ? "UPDATED_INACTIVE" : "DRAFT_SAVED");

                assertEquals(mode.equals("activeToDraft") ? List.of("draft", "workflow-save") : List.of("workflow-save"), world.nativeCalls);
                String version = mode.equals("inactive") ? "ACTIVE" : "DRAFT";
                assertEquals(mode, TREE_EXPRESSION, world.conditions(name, version).getTransitions().stream()
                        .filter(t -> t.getActionId() == 11).findFirst().orElseThrow().getExpression());
                if (!mode.equals("inactive")) assertEquals("the active version is not touched", before, DescriptorFacts.definition(world.main.get(name)));
                verify(world.manager, never()).overwriteActiveWorkflow(any(com.atlassian.jira.user.ApplicationUser.class), anyString());
                assertEquals(saved.toString(), name, saved.path("workflow").asText());
            });
        }
    }

    @Test public void everyTemplateTakesItsPlaceInATreeOnlyTheInvertibleOnesAreInvertedAndInitialAndScriptRunnerLimitsHold() throws Exception {
        withServer((server, world) -> {
            interns(world);
            alice(world);
            String name = "L052-all";
            WorkflowConfigurationNativeTest.existingGraph(world, name, false);
            String all = "{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"OR\"},"
                    + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"group\",\"parameters\":{\"group\":\"admins\"}},"
                    + "{\"parent\":1,\"kind\":\"GROUP\",\"operator\":\"AND\"},"
                    + "{\"parent\":3,\"kind\":\"LEAF\",\"template\":\"only_reporter\",\"parameters\":{}},"
                    + "{\"parent\":3,\"kind\":\"LEAF\",\"template\":\"only_assignee\",\"parameters\":{}},"
                    + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"project_role\",\"parameters\":{\"roles\":[\"Developers\"],\"invert\":true}},"
                    + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"users\",\"parameters\":{\"userKeys\":[\"alice\"]}},"
                    + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"user_in_fields\",\"parameters\":{\"fieldIds\":[\"assignee\"],\"invert\":true}},"
                    + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"previous_status\",\"parameters\":{\"statusId\":\"1\",\"mode\":\"ANY_PREVIOUS\"}},"
                    + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"hide_transition\",\"parameters\":{}}";
            ObjectNode request = existing(world, name, null);
            request.set("transitionRules", JSON.readTree("[{\"actionId\":11,\"conditionTree\":{\"nodes\":[" + all + "]}}]"));
            JsonNode preview = preview(server, world, request);
            applied(server, preview, "UPDATED_INACTIVE");
            var root = world.conditionNode(name, "ACTIVE", 11);
            assertEquals("OR", root.getOperator());
            List<String> kinds = new java.util.ArrayList<>();
            List<Object> inverted = new java.util.ArrayList<>();
            for (var child : root.getChildren()) { kinds.add(child.getKind()); inverted.add(child.getInverted()); }
            assertEquals(List.of("GROUP", "COMPOUND", "PROJECT_ROLE", "USERS", "USER_IN_FIELDS", "PREVIOUS_STATUS", "HIDE_TRANSITION"), kinds);
            assertEquals(java.util.Arrays.asList(null, null, true, false, true, null, null), inverted);
            assertEquals(List.of("ONLY_REPORTER", "ONLY_ASSIGNEE"), root.getChildren().get(1).getChildren().stream().map(c -> c.getKind()).toList());

            String andRoot = "{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"AND\"},";
            assertTrue(refusal(server, world, name, 11, andRoot + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"group\",\"parameters\":{\"group\":\"admins\",\"invert\":true}}")
                    .contains("group"));
            refusal(server, world, name, 11, andRoot + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"project_role\",\"parameters\":{\"roles\":[\"Developers\"],\"userKeys\":[\"alice\"]}}");
            refusal(server, world, name, 11, andRoot + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"previous_status\",\"parameters\":{\"statusId\":\"1\",\"mode\":\"NEVER\"}}");
            assertTrue(refusal(server, world, name, 11, andRoot + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"previous_status\",\"parameters\":{\"statusId\":\"1\",\"mode\":\"ANY_PREVIOUS\",\"invert\":true}}")
                    .contains("previous_status has no invert"));
            refusal(server, world, name, 11, andRoot + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"script\",\"parameters\":{}}");
            for (String template : List.of("only_assignee", "only_reporter", "hide_transition")) {
                String text = refusal(server, world, name, 11, andRoot + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"" + template + "\",\"parameters\":{\"invert\":true}}");
                assertTrue(text, text.contains(template));
            }

            for (String leaf : List.of("hide_transition\",\"parameters\":{}", "users\",\"parameters\":{\"userKeys\":[\"alice\"]}",
                    "user_in_fields\",\"parameters\":{\"fieldIds\":[\"assignee\"]}", "previous_status\",\"parameters\":{\"statusId\":\"1\",\"mode\":\"ANY_PREVIOUS\"}")) {
                String text = refusal(server, world, name, 1, andRoot + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"" + leaf + "}");
                assertTrue(text, text.contains("UNSUPPORTED_DESCRIPTOR"));
            }
            ObjectNode okInitial = existing(world, name, null);
            okInitial.set("transitionRules", JSON.readTree("[{\"actionId\":1,\"conditionTree\":{\"nodes\":[{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"OR\"},"
                    + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"group\",\"parameters\":{\"group\":\"admins\"}},{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"only_assignee\",\"parameters\":{}}]}}]"));
            assertEquals("WOULD_CHANGE", call(server, "configure_workflow", okInitial).path("status").asText());

            when(world.gate.conditionStatus()).thenReturn(new ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus(true, false, "9.46.0", true, "disabled"));
            String roleTree = refusal(server, world, name, 1, andRoot + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"project_role\",\"parameters\":{\"roles\":[\"Developers\"]}}");
            assertTrue(roleTree, roleTree.contains("SCRIPTRUNNER_UNAVAILABLE"));
            ObjectNode keepRequest = existing(world, name, null);
            keepRequest.set("transitionRules", JSON.readTree("[{\"actionId\":11,\"conditionTree\":{\"nodes\":[{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"AND\"},"
                    + "{\"parent\":1,\"kind\":\"KEEP\",\"source\":{\"path\":[],\"expectedFingerprint\":\"" + world.conditionNode(name, "ACTIVE", 11).getFingerprint()
                    + "\"}},{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"group\",\"parameters\":{\"group\":\"admins\"}}]}}]"));
            assertEquals("the saved tree stays keepable without ScriptRunner", "WOULD_CHANGE", call(server, "configure_workflow", keepRequest).path("status").asText());
        });
    }

    /** The refusal text of a tree on this transition, which carries no plan; the descriptor is untouched. */
    private static String refusal(McpServer server, WorkflowConfigurationFixture world, String name, int actionId, String nodes) throws Exception {
        String before = DescriptorFacts.definition(world.main.get(name));
        JsonNode result = result(server, "{\"dryRun\":true,\"existing\":{\"workflow\":\"" + name + "\",\"version\":\"ACTIVE\",\"expectedRevision\":\"" + world.revision(name)
                + "\"},\"transitionRules\":[{\"actionId\":" + actionId + ",\"conditionTree\":{\"nodes\":[" + nodes + "]}}]}");
        String text = result.path("content").get(0).path("text").asText();
        assertFalse(text, text.contains("\"planId\""));
        assertTrue(text, result.path("isError").asBoolean() || text.contains("\"errorCode\""));
        assertEquals(before, DescriptorFacts.definition(world.main.get(name)));
        return text;
    }

    @Test public void malformedConditionTreeBlocksAreRefusedByNameBeforeAnyPreview() throws Exception {
        String fingerprint = "a".repeat(64);
        String root = "{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"AND\"}";
        String leaf = "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"only_assignee\",\"parameters\":{}}";
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":null}]", "'conditionTree'");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":[" + root + "]}]", "conditionTree");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":null}}]", "'nodes'");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":" + root + "}}]", "'nodes'");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + ",null]}}]", "null");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[5]}}]", "conditionTree.nodes[0]");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"extraKey\":1,\"nodes\":[" + root + "," + leaf + "]}}]", "\"extraKey\"");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root.replace("}", ",\"extraKey\":1}") + "," + leaf + "]}}]", "\"extraKey\"");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + leaf.replace("\"parent\":1", "\"parent\":\"1\"") + "]}}]", "parent");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + leaf.replace("\"parent\":1", "\"parent\":1.5") + "]}}]", "parent");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + leaf.replace("\"parent\":1", "\"parent\":null") + "]}}]", "parent");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root.replace("\"kind\":\"GROUP\"", "\"kind\":5") + "," + leaf + "]}}]", "kind");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root.replace("\"operator\":\"AND\"", "\"operator\":5") + "," + leaf + "]}}]", "operator");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + leaf.replace("\"template\":\"only_assignee\"", "\"template\":5") + "]}}]", "template");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + leaf.replace("\"parameters\":{}", "\"parameters\":null") + "]}}]", "parameters");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + leaf.replace("\"parameters\":{}", "\"parameters\":[]") + "]}}]", "parameters");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + leaf.replace("\"parameters\":{}", "\"parameters\":{\"invert\":true}") + "]}}]", "only_assignee");
        String keep = "{\"parent\":1,\"kind\":\"KEEP\",\"source\":{\"path\":[1],\"expectedFingerprint\":\"" + fingerprint + "\"}}";
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + keep.replace("\"source\":{", "\"source\":null,\"x\":{") + "]}}]", "'source'");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + keep.replace("\"expectedFingerprint\"", "\"extraKey\":1,\"expectedFingerprint\"") + "]}}]", "\"extraKey\"");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + keep.replace("\"path\":[1]", "\"path\":[\"1\"]") + "]}}]", "path");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + keep.replace("\"path\":[1]", "\"path\":1") + "]}}]", "path");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + keep.replace("\"path\":[1]", "\"path\":[1.5]") + "]}}]", "path");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + keep.replace("\"path\":[1]", "\"path\":null") + "]}}]", "path");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + keep.replace("\"" + fingerprint + "\"", "5") + "]}}]", "expectedFingerprint");
        refused("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":[" + root + "," + keep.replace("\"source\":{\"path\":[1],\"expectedFingerprint\":\"" + fingerprint + "\"}", "\"source\":\"x\"") + "]}}]", "source");
    }

    @Test public void groupAndProjectRoleParametersOfBothInputFormsAreTypeCheckedBeforeAnyConversionAndRoleIdsStayAccepted() throws Exception {
        String root = "{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"AND\"}";
        String[][] bad = {
                {"project_role", "{\"roles\":[\"Developers\"],\"invert\":\"true\"}", "invert"},
                {"project_role", "{\"roles\":[\"Developers\"],\"invert\":1}", "invert"},
                {"project_role", "{\"roles\":[\"Developers\"],\"invert\":null}", "invert"},
                {"project_role", "{\"roles\":\"Developers\"}", "roles"},
                {"project_role", "{\"roles\":[true]}", "roles"},
                {"project_role", "{\"roles\":[null]}", "roles"},
                {"project_role", "{\"roles\":[1.5]}", "roles"},
                {"project_role", "{\"roles\":[[\"Developers\"]]}", "roles"},
                {"project_role", "{\"roles\":null}", "roles"},
                {"group", "{\"group\":true}", "group"},
                {"group", "{\"group\":5}", "group"},
                {"group", "{\"group\":null}", "group"},
                {"group", "{\"group\":[\"admins\"]}", "group"},
        };
        for (String[] c : bad) {
            refused(treeRules(root + ",{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"" + c[0] + "\",\"parameters\":" + c[1] + "}"), c[2]);
            refused("[{\"transitionKey\":\"finish\",\"addConditions\":{\"operator\":\"AND\",\"rules\":[{\"template\":\"" + c[0] + "\",\"parameters\":" + c[1] + "}]}}]", c[2]);
        }
        withServer((server, world) -> {
            JsonNode ok = result(server, request(treeRules(root + ",{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"project_role\",\"parameters\":{\"roles\":[10000],\"invert\":true}}")));
            assertFalse(ok.toString(), ok.path("isError").asBoolean());
            JsonNode body = JSON.readTree(ok.path("content").get(0).path("text").asText());
            assertEquals(body.toString(), "WOULD_CREATE", body.path("status").asText());
        });
    }

    @Test public void semanticallyBrokenTreesFailWithoutAPlanAndWithoutWritesAndNameTheTransitionAndTheRow() throws Exception {
        String root = "{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"AND\"}";
        String leaf = "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"group\",\"parameters\":{\"group\":\"admins\"}}";
        String[][] cases = {
                {"[" + root + "," + root.replace("\"parent\":0", "\"parent\":2") + "," + leaf + "]", "row 2"},
                {"[" + root + "," + leaf.replace("\"parent\":1", "\"parent\":3") + "]", "row 2"},
                {"[" + root.replace("AND", "OR") + "," + leaf + "]", "OR"},
                {"[" + root.replace("AND", "XOR") + "," + leaf + "]", "XOR"},
                {"[" + root + "," + leaf + "," + root + "]", "row 3"},
                {"[" + leaf.replace("\"parent\":1", "\"parent\":0") + "]", "row 1"},
                {"[" + root + "," + "{\"parent\":1,\"kind\":\"KEEP\",\"source\":{\"path\":[1],\"expectedFingerprint\":\"" + "a".repeat(64) + "\"}}]", "path [1]"},
        };
        for (String[] c : cases) {
            withServer((server, world) -> {
                JsonNode body = failed(server, request("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":" + c[0] + "}}]"), "VALIDATION_ERROR", c[1]);
                assertTrue(body.toString(), body.path("message").asText().contains("finish") || body.path("message").asText().contains("Transition 11"));
                assertTrue(world.nativeCalls.isEmpty());
                assertEquals(0, world.journalFixture.entityManager.find(ru.rasulov.common.impl.undo.JournalOperation.class).length);
            });
        }
        StringBuilder chain = new StringBuilder("[");
        for (int i = 0; i < 21; i++) chain.append("{\"parent\":").append(i).append(",\"kind\":\"GROUP\",\"operator\":\"AND\"},");
        chain.append("{\"parent\":21,\"kind\":\"LEAF\",\"template\":\"only_assignee\",\"parameters\":{}}]");
        StringBuilder wide = new StringBuilder("[" + root);
        for (int i = 0; i < 11; i++) wide.append(",{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"group\",\"parameters\":{\"group\":\"admins").append(i).append("\"}}");
        wide.append("]");
        StringBuilder many = new StringBuilder("[" + root);
        for (int i = 0; i < 100; i++) many.append(",{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"only_assignee\",\"parameters\":{}}");
        many.append("]");
        for (String[] c : new String[][] {{chain.toString(), "20"}, {wide.toString(), "10"}, {many.toString(), "100"}}) {
            withServer((server, world) -> {
                failed(server, request("[{\"transitionKey\":\"finish\",\"conditionTree\":{\"nodes\":" + c[0] + "}}]"), "VALIDATION_ERROR", c[1]);
                assertTrue(world.nativeCalls.isEmpty());
            });
        }
    }

    @Test public void aConditionTreeOnATransitionAddedInTheSameRequestUsesItsTransitionKeyAndNeverASource() throws Exception {
        withServer((server, world) -> {
            interns(world);
            String name = "L052-added";
            WorkflowConfigurationNativeTest.existingGraph(world, name, false);
            ObjectNode request = existing(world, name, "[{\"op\":\"ADD_TRANSITION\",\"transitionKey\":\"back\",\"name\":\"Back\",\"source\":{\"stepId\":2},\"targetStepId\":1,"
                    + "\"resolution\":{\"action\":\"CLEAR\"}}]");
            request.set("transitionRules", JSON.readTree("[{\"transitionKey\":\"back\",\"conditionTree\":{\"nodes\":[" + TREE_EXAMPLE + "]}}]"));
            JsonNode preview = preview(server, world, request);
            JsonNode saved = applied(server, preview, "UPDATED_INACTIVE");
            int actionId = -1;
            for (JsonNode transition : saved.path("transitions")) if ("back".equals(transition.path("transitionKey").asText())) actionId = transition.path("actionId").asInt();
            assertTrue(saved.toString(), actionId > 0);
            final int added = actionId;
            var tree = world.conditions(name, "ACTIVE").getTransitions().stream().filter(t -> t.getActionId() == added).findFirst().orElseThrow();
            assertEquals(TREE_EXPRESSION, tree.getExpression());
            assertEquals("00101010", ConditionTruthTable.of(tree.getRoot(), 10000L, 10100L));

            ObjectNode withSource = existing(world, name, "[{\"op\":\"ADD_TRANSITION\",\"transitionKey\":\"again\",\"name\":\"Again\",\"source\":{\"stepId\":2},\"targetStepId\":1,"
                    + "\"resolution\":{\"action\":\"CLEAR\"}}]");
            withSource.set("transitionRules", JSON.readTree("[{\"transitionKey\":\"again\",\"conditionTree\":{\"nodes\":[{\"parent\":0,\"kind\":\"KEEP\",\"source\":{\"path\":[],\"expectedFingerprint\":\""
                    + tree.getRoot().getFingerprint() + "\"}}]}}]"));
            JsonNode refused = JSON.readTree(result(server, withSource.toString()).path("content").get(0).path("text").asText());
            assertEquals(refused.toString(), "VALIDATION_ERROR", refused.path("errorCode").asText());
            assertTrue(refused.toString(), refused.path("planId").isMissingNode() || refused.path("planId").isNull());
        });
    }

    @Test public void theExampleOfToolsMdPreviewsAppliesAndReadsBackThroughMcpWithItsRoles() throws Exception {
        String tools = Files.readString(Path.of("TOOLS.md"));
        java.util.regex.Matcher blocks = java.util.regex.Pattern.compile("(?s)```json\\s*(.*?)```").matcher(tools);
        String example = null;
        while (blocks.find()) if (blocks.group(1).contains("\"conditionTree\"")) { example = blocks.group(1); break; }
        assertNotNull(example);
        String request = example;
        withServer((server, world) -> {
            com.atlassian.jira.security.roles.ProjectRole lead = mock(com.atlassian.jira.security.roles.ProjectRole.class);
            when(lead.getId()).thenReturn(10200L);
            when(lead.getName()).thenReturn("Руководитель проекта");
            com.atlassian.jira.security.roles.ProjectRole trainee = mock(com.atlassian.jira.security.roles.ProjectRole.class);
            when(trainee.getId()).thenReturn(10201L);
            when(trainee.getName()).thenReturn("Стажёр");
            when(world.roles.getProjectRole(10200L)).thenReturn(lead);
            when(world.roles.getProjectRole(10201L)).thenReturn(trainee);
            when(world.roles.getProjectRoles()).thenReturn(List.of(lead, trainee));

            JsonNode result = result(server, request);
            JsonNode preview = JSON.readTree(result.path("content").get(0).path("text").asText());
            assertEquals(preview.toString(), "WOULD_CREATE", preview.path("status").asText());
            assertTrue(diffOf(preview).toString(), diffOf(preview).contains("CONDITION_EXPRESSION_AFTER: 11 ((only_assignee OR project_role [10200]) AND NOT project_role [10201])"));
            applied(server, preview, "CREATED");

            var saved = world.conditions("Support flow", "ACTIVE").getTransitions().stream().filter(t -> t.getActionId() == 11).findFirst().orElseThrow();
            assertEquals("((only_assignee OR project_role [10200]) AND NOT project_role [10201])", saved.getExpression());
            assertEquals("00101010", ConditionTruthTable.of(saved.getRoot(), 10200L, 10201L));
            assertEquals(Boolean.TRUE, saved.getRoot().getChildren().get(1).getInverted());
        });
    }

    @Test public void aCommonOrDuplicatedTransitionTakesNoConditionTreeAndNothingIsWritten() throws Exception {
        for (boolean duplicate : List.of(false, true)) {
            withServer((server, world) -> {
                world.putWorkflow("Existing", ConditionFixtures.workflow(), false);
                if (duplicate) world.mutateWorkflowSource("Existing", d -> DescriptorFacts.locate(d).get(13).action().setId(31));
                ObjectNode request = existing(world, "Existing", null);
                request.set("transitionRules", JSON.readTree("[{\"actionId\":" + (duplicate ? 31 : 41) + ",\"conditionTree\":{\"nodes\":["
                        + "{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"AND\"},{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"only_assignee\",\"parameters\":{}}]}}]"));
                JsonNode body = JSON.readTree(result(server, request.toString()).path("content").get(0).path("text").asText());
                assertEquals(body.toString(), "UNSUPPORTED_DESCRIPTOR", body.path("errorCode").asText());
                assertTrue(body.path("planId").isMissingNode() || body.path("planId").isNull());
                assertTrue(world.nativeCalls.isEmpty());
            });
        }
    }

    @Test public void theDiffNamesAnOtherConditionOnlyByItsPathAndFingerprintAndTheExpressionsAreTheSameAsTheTwoReadings() throws Exception {
        withServer((server, world) -> {
            interns(world);
            String name = WorkflowConfigurationFixture.CW;
            world.screen(9, "Form", List.of());
            world.putWorkflow(name, ConditionFixtures.removalWorkflow(), false);
            var before = world.conditions(name, "ACTIVE").getTransitions().stream().filter(t -> t.getActionId() == 22).findFirst().orElseThrow();
            var root = before.getRoot();
            ObjectNode request = existing(world, name, null);
            request.set("transitionRules", JSON.readTree("[{\"actionId\":22,\"conditionTree\":{\"nodes\":["
                    + "{\"parent\":0,\"kind\":\"GROUP\",\"operator\":\"AND\"},"
                    + "{\"parent\":1,\"kind\":\"KEEP\",\"source\":{\"path\":[],\"expectedFingerprint\":\"" + root.getFingerprint() + "\"}},"
                    + "{\"parent\":1,\"kind\":\"LEAF\",\"template\":\"only_assignee\",\"parameters\":{}}]}}]"));
            JsonNode preview = preview(server, world, request);
            List<String> diff = diffOf(preview);
            String everything = String.join("\n", diff) + preview.path("warnings") + preview.path("message");
            assertFalse(everything, everything.contains("TOP-SECRET") || everything.contains("hunter2") || everything.contains("FIELD_SCRIPT"));
            assertTrue(diff.toString(), diff.contains("CONDITION_EXPRESSION_BEFORE: 22 " + before.getExpression()));
            applied(server, preview, "UPDATED_INACTIVE");
            var after = world.conditions(name, "ACTIVE").getTransitions().stream().filter(t -> t.getActionId() == 22).findFirst().orElseThrow();
            assertTrue(diff.toString(), diff.contains("CONDITION_EXPRESSION_AFTER: 22 " + after.getExpression()));
            assertTrue(after.getExpression(), after.getExpression().startsWith("((") && after.getExpression().endsWith(" AND only_assignee)")
                    && after.getExpression().contains("OTHER@1.1"));
            assertEquals(root.getChildren().get(0).getFingerprint(), after.getRoot().getChildren().get(0).getChildren().get(0).getFingerprint());
            assertEquals(root.getChildren().get(0).getDetails().getNote(), after.getRoot().getChildren().get(0).getChildren().get(0).getDetails().getNote());
        });
    }

    @Test public void malformedPostFunctionRemovalBlocksAreRefusedByNameBeforeAnyPreview() throws Exception {
        String fingerprint = "a".repeat(64);
        refused("[{\"transitionKey\":\"finish\",\"removePostFunctions\":[{\"position\":1,\"expectedFingerprint\":\"" + fingerprint + "\",\"extraKey\":true}]}]", "\"extraKey\"");
        refused("[{\"transitionKey\":\"finish\",\"removePostFunctions\":null}]", "'removePostFunctions'");
        refused("[{\"transitionKey\":\"finish\",\"removePostFunctions\":{\"position\":1,\"expectedFingerprint\":\"" + fingerprint + "\"}}]", "'removePostFunctions'");
        refused("[{\"transitionKey\":\"finish\",\"removePostFunctions\":[5]}]", "removePostFunctions");
        refused("[{\"transitionKey\":\"finish\",\"removePostFunctions\":[null]}]", "removePostFunctions");
        refused("[{\"transitionKey\":\"finish\",\"removePostFunctions\":[{\"position\":\"1\",\"expectedFingerprint\":\"" + fingerprint + "\"}]}]", "position");
        refused("[{\"transitionKey\":\"finish\",\"removePostFunctions\":[{\"position\":1.5,\"expectedFingerprint\":\"" + fingerprint + "\"}]}]", "position");
        refused("[{\"transitionKey\":\"finish\",\"removePostFunctions\":[{\"position\":1,\"expectedFingerprint\":5}]}]", "expectedFingerprint");
    }
}
