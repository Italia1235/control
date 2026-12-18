package ru.rasulov.scriptrunner.impl;

import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.drafts.DraftArchive;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolRegistry;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;

public class KnowledgeToolsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The size budget of an answer is what the model reads; the correlation ids in {@code _meta} are not part of it. */
    private static String withoutMeta(String rawRpc) {
        return rawRpc.replaceFirst(",\"_meta\":\\{[^{}]*\\}", "");
    }

    private static final String JIRA = "10.3.24";
    private static final String SR = "9.47.0";
    private static final String POST_FUNCTION_SR = "9.46.0";
    private static final String ASSIGNEE_RECIPE = "recipe.field.assign-from-user-field";
    private static final String SEARCH = "search_scriptrunner_knowledge";
    private static final String GET = "get_scriptrunner_knowledge";
    private static final String TARGET = "\"target\":{\"jira\":\"" + JIRA + "\",\"scriptRunner\":\"" + SR + "\"}";
    private static final String LISTENER = "{\"kind\":\"listener\"";
    private static final Path SPEC = Path.of("specs", "LOCAL-023-scriptrunner-listener-rag");
    private static final List<String> KINDS = List.of("select", "listener", "post_function", "validator", "condition",
            "behaviour", "scheduled_job", "script_field", "jql_function", "mail_handler", "rest_endpoint", "fragment", "console");
    private static final Set<String> MAIL_KINDS = Set.of("listener", "post_function", "scheduled_job", "mail_handler",
            "rest_endpoint", "console");
    private static final Set<String> HAPI_RECIPES = Set.of("recipe.hapi.issue-by-key", "recipe.hapi.read-custom-field",
            "recipe.hapi.update-issue", "recipe.user.run-as");
    private static final Set<String> LISTENER_ONLY_IDS = Set.of(
            "contract.listener", "checklist.listener", "example.listener.set-select-on-update",
            "reference.context.listener", "reference.matrix.events",
            "pitfall.cloud-api-in-dc", "pitfall.field.option-from-other-config",
            "pitfall.listener.recursion-own-update", "pitfall.listener.redelivery",
            "recipe.field.read-select-value", "recipe.field.set-select-option-in-context",
            "recipe.hapi.issue-by-key", "recipe.hapi.read-custom-field", "recipe.hapi.update-issue",
            "recipe.issue.compare-before-write", "recipe.issue.reindex-after-update", "recipe.issue.update-dispatch-choice",
            "recipe.listener.logging", "recipe.listener.scope-check", "recipe.user.run-as");

    private final AtomicReference<KnowledgeTools.Instance> instance = new AtomicReference<>(instance(true, true, SR));

    private static KnowledgeTools.Instance instance(boolean installed, boolean enabled, String version) {
        return new KnowledgeTools.Instance(JIRA, new KnowledgeTools.ScriptRunner(installed, enabled, version));
    }

    static KnowledgeTools offlineTools(Supplier<KnowledgeTools.Instance> instance, KnowledgeCorpus corpus) {
        return new KnowledgeTools(instance, corpus, mock(DraftArchive.class));
    }

    static McpServer server(KnowledgeTools tools) {
        return new McpServer(mock(AdministratorGuard.class), new ToolCatalog(mock(PluginAccessor.class)),
                new ToolRegistry(List.of(tools)));
    }

    private JsonNode call(McpServer server, String tool, String args) throws Exception {
        String response = server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool + "\",\"arguments\":" + args + "}}");
        JsonNode result = JSON.readTree(response).path("result");
        assertFalse(response, result.isMissingNode());
        return result;
    }

    private JsonNode ok(McpServer server, String tool, String args) throws Exception {
        JsonNode result = call(server, tool, args);
        assertFalse(result.toString(), result.path("isError").asBoolean());
        return JSON.readTree(result.at("/content/0/text").asText());
    }

    private String error(McpServer server, String tool, String args, String... fragments) throws Exception {
        JsonNode result = call(server, tool, args);
        assertTrue(result.toString(), result.path("isError").asBoolean());
        String message = result.at("/content/0/text").asText();
        for (String fragment : fragments) assertTrue(message, message.contains(fragment));
        return message;
    }

    @Test
    public void explicitVerifiedTargetSucceedsEvenWithoutAMatchingInstance() throws Exception {
        McpServer server = server(offlineTools(instance::get, fixture()));
        instance.set(instance(false, false, null));
        String alternatives = "verified targets for listener: Jira " + JIRA + " / ScriptRunner " + SR;
        error(server, SEARCH, LISTENER + "}", "SCRIPTRUNNER_ABSENT", "Jira " + JIRA, "not installed", alternatives);
        assertSearch(server, "NO_SCRIPTRUNNER");
        instance.set(instance(true, true, "9.47.1"));
        JsonNode draft = ok(server, SEARCH, LISTENER + "}");
        assertEquals("MISMATCH", draft.at("/context/instanceMatch").asText());
        assertEquals("VERIFIED_ON_PAIR", draft.at("/context/assurance").asText());
        assertEquals("9.47.1", draft.at("/context/instance/scriptRunner/version").asText());
        assertEquals(SR, draft.at("/context/target/scriptRunner").asText());
        assertEquals("recipe.child", draft.at("/catalog/0/id").asText());
        assertSearch(server, "MISMATCH");
        error(server, SEARCH, LISTENER + "," + TARGET.replace(SR, "9.47.1") + "}", "VERSION_NOT_VERIFIED");
        error(server, SEARCH, "{\"kind\":\"escalation\"}", "KIND_NOT_SUPPORTED",
                "supportedKinds=[select, listener, post_function, validator, condition, behaviour, scheduled_job, "
                        + "script_field, jql_function, mail_handler, rest_endpoint, fragment, console]");
        error(server, SEARCH, "{\"kind\":\"behaviour\"," + TARGET + "}", "CONTRACT_UNAVAILABLE");
        instance.set(instance(true, false, SR));
        JsonNode search = ok(server, SEARCH, LISTENER + "}");
        assertEquals("MATCH", search.at("/context/instanceMatch").asText());
        assertEquals("VERIFIED_ON_PAIR", search.at("/context/assurance").asText());
        assertFalse(search.at("/context/instance/scriptRunner/enabled").asBoolean(true));
    }

    private void assertSearch(McpServer server, String match) throws Exception {
        JsonNode search = ok(server, SEARCH, LISTENER + "," + TARGET + "}");
        assertEquals(match, search.at("/context/instanceMatch").asText());
        assertEquals("VERIFIED_ON_PAIR", search.at("/context/assurance").asText());
        assertEquals(JSON.readTree("{" + TARGET + "}").get("target"), search.at("/context/target"));
        assertEquals(JIRA, search.at("/context/instance/jira").asText());
        var actual = instance.get().scriptRunner();
        assertEquals(actual.installed(), search.at("/context/instance/scriptRunner/installed").asBoolean());
        assertEquals(actual.version(), search.at("/context/instance/scriptRunner/version").asText(null));
        assertEquals("contract.listener", search.at("/contract/id").asText());
        assertEquals("recipe.child", search.at("/catalog/0/id").asText());
    }

    @Test
    public void getPinsVersionAndPairWhileInstanceChangesAndDeduplicatesClosure() throws Exception {
        McpServer server = server(offlineTools(instance::get, fixture()));
        JsonNode search = ok(server, SEARCH, LISTENER + ",\"types\":[\"checklist\"]}");
        assertEquals("pitfall.listener.redelivery", search.at("/mandatory/0/id").asText());
        assertEquals(0, search.path("catalog").size());
        String version = search.at("/context/kbVersion").asText();
        instance.set(instance(true, true, "9.47.1"));
        String get = LISTENER + "," + TARGET + ",\"kbVersion\":\"" + version + "\",\"ids\":";
        JsonNode body = ok(server, GET, get + "[\"recipe.child\",\"recipe.parent\",\"recipe.child\"]}");
        assertEquals("MISMATCH", body.at("/context/instanceMatch").asText());
        assertEquals("VERIFIED_ON_PAIR", body.at("/context/assurance").asText());
        assertEquals(SR, body.at("/context/target/scriptRunner").asText());
        assertEquals("contract.listener", body.at("/contract/id").asText());
        assertFalse(body.path("contract").has("body"));
        assertEquals(2, body.path("cards").size());
        assertEquals("recipe.parent", body.at("/cards/1/id").asText());
        assertTrue(body.at("/cards/1/body").asText().contains("```groovy"));
        error(server, GET, get + "[\"recipe.child\",\"recipe.draft\"]}", "CARD_NOT_IN_CONTEXT");
        error(server, GET, get.replace(version, "stale") + "[\"recipe.child\"]}", "KB_VERSION_CHANGED");
        error(server, GET, LISTENER + "}", "target");
        error(server, GET, LISTENER + "," + TARGET + "}", "kbVersion");
    }

    @Test
    public void publishedCorpusUsesExactlyItsVerifiedPairs() throws Exception {
        var corpus = KnowledgeCorpus.load();
        var tools = offlineTools(instance::get, corpus);
        var server = server(tools);
        assertEquals(List.of(new KnowledgeCorpus.Target(JIRA, POST_FUNCTION_SR),
                new KnowledgeCorpus.Target(JIRA, SR)), corpus.targets());
        var readTools = new HashSet<String>();
        String listing = server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
        for (JsonNode tool : JSON.readTree(listing).at("/result/tools")) {
            if (tool.at("/annotations/readOnlyHint").asBoolean(false)) readTools.add(tool.path("name").asText());
        }
        for (KnowledgeCorpus.Card card : corpus.cards()) {
            for (String tool : card.grounding()) {
                assertTrue(tool, readTools.contains(tool));
            }
        }
        JsonNode search = ok(server, SEARCH, LISTENER + "}");
        assertEquals("MATCH", search.at("/context/instanceMatch").asText());
        assertEquals("VERIFIED_ON_PAIR", search.at("/context/assurance").asText());
        assertEquals("contract.listener", search.at("/contract/id").asText());
        assertEquals(3, search.path("mandatory").size());
        var catalogIds = new HashSet<String>();
        search.path("catalog").forEach(card -> catalogIds.add(card.path("id").asText()));
        assertTrue(catalogIds.toString(), catalogIds.containsAll(HAPI_RECIPES));
        var refs = List.of("reference.hapi.users", "reference.hapi.groups", "reference.hapi.issues", "reference.hapi.mail",
                "reference.hapi.fields-and-workflow", "reference.hapi.links-and-watchers", "reference.context.listener",
                "reference.jira.issue-history", "reference.matrix.events", "reference.matrix.field-types",
                "reference.matrix.hapi-boundary");
        assertTrue(catalogIds.toString(), catalogIds.containsAll(refs));
        var selected = ok(server, SEARCH, LISTENER + ",\"types\":[\"reference\"]}").path("catalog");
        var summaries = new java.util.HashMap<String, String>();
        selected.forEach(card -> summaries.put(card.path("id").asText(), card.path("summary").asText()));
        assertEquals(Set.copyOf(refs), summaries.keySet());
        assertTrue(summaries.get("reference.hapi.issues").contains("addComment("));
        assertTrue(summaries.get("reference.hapi.users").contains("Users.runAs("));
        assertTrue(summaries.get("reference.hapi.mail").contains("Mail.send"));
        assertTrue(summaries.get("reference.jira.issue-history").contains("ChangeHistoryManager"));

        String context = LISTENER + "," + TARGET + ",\"kbVersion\":\"" + search.at("/context/kbVersion").asText() + "\"";
        for (int i = 0; i < refs.size(); i += 5) {
            var ids = refs.subList(i, Math.min(i + 5, refs.size()));
            var referenceCards = ok(server, GET, context + ",\"ids\":" + JSON.writeValueAsString(ids) + "}").path("cards");
            var deliveredIds = new HashSet<String>();
            for (var card : referenceCards) {
                deliveredIds.add(card.path("id").asText());
                assertEquals("reference", card.path("type").asText());
                assertFalse(card.path("body").asText().isBlank());
                assertFalse(card.toString(), card.has("sources") || card.path("body").asText().matches("(?is).*https?://.*"));
            }
            assertEquals(Set.copyOf(ids), deliveredIds);
        }
        String get = LISTENER + "," + TARGET + ",\"kbVersion\":\"" + search.at("/context/kbVersion").asText()
                + "\",\"ids\":[\"example.listener.set-select-on-update\"]}";
        var fetchedIds = new HashSet<String>();
        for (JsonNode card : ok(server, GET, get).path("cards")) {
            String id = card.path("id").asText();
            assertTrue("Duplicate dependency: " + id, fetchedIds.add(id));
        }
        assertTrue(fetchedIds.toString(), fetchedIds.containsAll(HAPI_RECIPES));
    }

    @Test
    public void allThirteenKindsRouteToOwnContractsAndIsolatePayloads() throws Exception {
        var corpus = KnowledgeCorpus.load();
        var server = server(offlineTools(instance::get, corpus));
        JsonNode listed = JSON.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .at("/result/tools");
        JsonNode expectedEnum = JSON.valueToTree(KINDS);
        for (JsonNode tool : listed) {
            String name = tool.path("name").asText();
            if (name.equals(SEARCH) || name.equals(GET)) {
                assertEquals(name, expectedEnum, tool.at("/inputSchema/properties/kind/enum"));
            }
        }
        String supportedList = "supportedKinds=[select, listener, post_function, validator, condition, behaviour, "
                + "scheduled_job, script_field, jql_function, mail_handler, rest_endpoint, fragment, console]";
        error(server, SEARCH, "{\"kind\":\"escalation\"}", "KIND_NOT_SUPPORTED", supportedList);
        error(server, GET, "{\"kind\":\"escalation\"," + TARGET + ",\"kbVersion\":\"" + corpus.version()
                + "\",\"ids\":[\"reference.hapi.issues\"]}", "KIND_NOT_SUPPORTED", supportedList);
        String getSuffix = "," + TARGET + ",\"kbVersion\":\"" + corpus.version() + "\",\"ids\":[\"reference.hapi.issues\"]}";
        for (String badKindJson : List.of("{}", "{\"kind\":null}", "{\"kind\":123}", "{\"kind\":\"\"}", "{\"kind\":\"   \"}")) {
            String searchErr = error(server, SEARCH, badKindJson, "'kind'");
            assertFalse(searchErr, searchErr.contains("KIND_NOT_SUPPORTED"));
            String getArgs = badKindJson.equals("{}") ? "{" + getSuffix.substring(1)
                    : badKindJson.substring(0, badKindJson.length() - 1) + getSuffix;
            String getErr = error(server, GET, getArgs, "'kind'");
            assertFalse(getErr, getErr.contains("KIND_NOT_SUPPORTED"));
        }

        for (String kind : KINDS) {
            String args = "{\"kind\":\"" + kind + "\"" + (kind.equals("post_function") ? "," + TARGET : "") + "}";
            String rawRpc = server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                    + SEARCH + "\",\"arguments\":" + args + "}}");
            JsonNode rawResult = JSON.readTree(rawRpc).path("result");
            assertFalse(rawRpc, rawResult.path("isError").asBoolean());
            String rawJson = rawResult.at("/content/0/text").asText();
            JsonNode payload = JSON.readTree(rawJson);
            assertEquals(kind, payload.at("/context/kind").asText());
            assertEquals("contract." + kind.replace('_', '-'), payload.at("/contract/id").asText());
            assertEquals("contract", payload.at("/contract/type").asText());
            assertFalse(kind, payload.at("/contract/body").asText().isBlank());
            assertEquals(kind.equals("listener") ? "VERIFIED_ON_PAIR" : "DOCUMENTED_ONLY",
                    payload.at("/context/assurance").asText());
            assertEquals("MATCH", payload.at("/context/instanceMatch").asText());

            if (kind.equals("select")) {
                assertTrue("select payload was " + rawJson.length() + " chars", rawJson.length() <= 2500);
                assertTrue("select raw RPC was " + rawRpc.length() + " chars", withoutMeta(rawRpc).length() <= 2500);
                assertEquals(0, payload.path("mandatory").size());
                assertEquals(0, payload.path("catalog").size());
            } else if (!kind.equals("listener")) {
                if (kind.equals("behaviour") || kind.equals("post_function")) {
                    assertTrue(kind + " payload was " + rawJson.length() + " chars", rawJson.length() <= 7000);
                    assertTrue(kind + " raw RPC was " + rawRpc.length() + " chars", withoutMeta(rawRpc).length() <= 7000);
                }
                boolean bulk = kind.equals("console") || kind.equals("scheduled_job");
                assertEquals(kind, bulk ? 1 : 0, payload.path("mandatory").size());
                if (bulk) assertEquals("pitfall.bulk-update-validation", payload.at("/mandatory/0/id").asText());
                var ids = new HashSet<String>();
                payload.path("catalog").forEach(card -> ids.add(card.path("id").asText()));
                if (kind.equals("post_function")) {
                    assertFalse("Assignee recipe exposed for ScriptRunner " + SR, ids.contains(ASSIGNEE_RECIPE));
                }
                assertEquals(kind, MAIL_KINDS.contains(kind), ids.contains("reference.hapi.mail"));
                assertTrue(kind + ": " + ids, ids.containsAll(List.of("reference.hapi.users", "reference.hapi.groups",
                        "reference.hapi.issues", "reference.hapi.fields-and-workflow", "reference.hapi.links-and-watchers",
                        "reference.matrix.field-types", "reference.matrix.hapi-boundary")));
            }
            if (!kind.equals("listener")) {
                for (String listenerOnly : LISTENER_ONLY_IDS) {
                    assertFalse(kind + " leaked " + listenerOnly, rawJson.contains(listenerOnly));
                }
                assertFalse(kind + " contract leaked http URL",
                        payload.at("/contract/body").asText().matches("(?is).*https?://.*"));
            }
        }

        String behaviourContext = "{\"kind\":\"behaviour\"," + TARGET + ",\"kbVersion\":\"" + corpus.version() + "\",\"ids\":";
        JsonNode behaviourGet = ok(server, GET,
                behaviourContext + "[\"reference.hapi.issues\",\"reference.hapi.fields-and-workflow\"]}");
        assertEquals("behaviour", behaviourGet.at("/context/kind").asText());
        assertEquals("DOCUMENTED_ONLY", behaviourGet.at("/context/assurance").asText());
        assertEquals("contract.behaviour", behaviourGet.at("/contract/id").asText());
        assertEquals(2, behaviourGet.path("cards").size());
        error(server, GET, behaviourContext + "[\"recipe.listener.scope-check\"]}", "CARD_NOT_IN_CONTEXT");
        error(server, GET, behaviourContext + "[\"contract.listener\"]}", "CARD_NOT_IN_CONTEXT");
        error(server, GET, behaviourContext + "[\"reference.hapi.mail\"]}", "CARD_NOT_IN_CONTEXT");
        error(server, GET, behaviourContext + "[\"reference.matrix.events\"]}", "CARD_NOT_IN_CONTEXT");
    }

    @Test
    public void postFunctionCatalogIncludesAssigneeRecipeOnItsVerifiedPair() throws Exception {
        var server = server(offlineTools(instance::get, KnowledgeCorpus.load()));
        String target = TARGET.replace(SR, POST_FUNCTION_SR);
        String rawRpc = server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                + SEARCH + "\",\"arguments\":{\"kind\":\"post_function\"," + target + "}}}");
        JsonNode result = JSON.readTree(rawRpc).path("result");
        assertFalse(rawRpc, result.path("isError").asBoolean());
        String rawJson = result.at("/content/0/text").asText();
        JsonNode payload = JSON.readTree(rawJson);
        assertEquals(JIRA, payload.at("/context/target/jira").asText());
        assertEquals(POST_FUNCTION_SR, payload.at("/context/target/scriptRunner").asText());
        var ids = new HashSet<String>();
        payload.path("catalog").forEach(card -> ids.add(card.path("id").asText()));
        assertTrue("Assignee recipe missing from post-function catalog", ids.contains(ASSIGNEE_RECIPE));
        assertTrue("post_function payload was " + rawJson.length() + " chars", rawJson.length() <= 7000);
        assertTrue("post_function raw RPC was " + rawRpc.length() + " chars", withoutMeta(rawRpc).length() <= 7000);
    }

    @Test
    public void assuranceAndTargetVerificationRespectInstanceStatesAndPerKindPairs() throws Exception {
        var corpus = KnowledgeCorpus.load();
        var server = server(offlineTools(instance::get, corpus));

        for (var state : Map.of(
                "MATCH", instance(true, true, SR),
                "MISMATCH", instance(true, true, "9.47.1"),
                "NO_SCRIPTRUNNER", instance(false, false, null)).entrySet()) {
            instance.set(state.getValue());
            for (String kind : KINDS) {
                JsonNode search = ok(server, SEARCH, "{\"kind\":\"" + kind + "\"," + TARGET + "}");
                assertEquals(kind, state.getKey(), search.at("/context/instanceMatch").asText());
                assertEquals(kind, kind.equals("listener") ? "VERIFIED_ON_PAIR" : "DOCUMENTED_ONLY",
                        search.at("/context/assurance").asText());
            }
            JsonNode listenerGet = ok(server, GET, LISTENER + "," + TARGET + ",\"kbVersion\":\"" + corpus.version()
                    + "\",\"ids\":[\"recipe.hapi.issue-by-key\"]}");
            assertEquals(state.getKey(), listenerGet.at("/context/instanceMatch").asText());
            assertEquals("VERIFIED_ON_PAIR", listenerGet.at("/context/assurance").asText());
            JsonNode postFunctionGet = ok(server, GET, "{\"kind\":\"post_function\"," + TARGET + ",\"kbVersion\":\""
                    + corpus.version() + "\",\"ids\":[\"reference.hapi.issues\"]}");
            assertEquals(state.getKey(), postFunctionGet.at("/context/instanceMatch").asText());
            assertEquals("DOCUMENTED_ONLY", postFunctionGet.at("/context/assurance").asText());
        }

        instance.set(instance(false, false, null));
        String listenerPairs = "verified targets for listener: Jira " + JIRA + " / ScriptRunner " + SR;
        String listenerHint = "For a draft for another pair, pass that verified target explicitly; do not assume local compatibility.";
        String baselinePairs = ": Jira " + JIRA + " / ScriptRunner " + POST_FUNCTION_SR + ", Jira " + JIRA + " / ScriptRunner " + SR;
        String behaviourPairs = "baseline targets for behaviour (DOCUMENTED_ONLY, not runtime-verified)" + baselinePairs;
        String documentedHint = "For a draft, pass an available baseline target explicitly; documentation is not runtime verification and does not prove local compatibility.";
        error(server, SEARCH, LISTENER + "}", "SCRIPTRUNNER_ABSENT", listenerPairs, listenerHint);
        error(server, SEARCH, LISTENER + "," + TARGET.replace(SR, "9.48.0") + "}", "VERSION_NOT_VERIFIED",
                "unverified target: Jira " + JIRA + " / ScriptRunner 9.48.0", listenerPairs, listenerHint);
        String behaviourAbsent = error(server, SEARCH, "{\"kind\":\"behaviour\"}",
                "SCRIPTRUNNER_ABSENT", behaviourPairs, documentedHint);
        assertFalse(behaviourAbsent, behaviourAbsent.contains("verified target"));
        String behaviourUnverified = error(server, SEARCH, "{\"kind\":\"behaviour\"," + TARGET.replace(SR, "9.48.0") + "}",
                "VERSION_NOT_VERIFIED", "unavailable target: Jira " + JIRA + " / ScriptRunner 9.48.0", behaviourPairs, documentedHint);
        assertFalse(behaviourUnverified, behaviourUnverified.contains("verified target"));
        String selectAbsent = error(server, SEARCH, "{\"kind\":\"select\"}", "SCRIPTRUNNER_ABSENT",
                "baseline targets for select (DOCUMENTED_ONLY, not runtime-verified)" + baselinePairs,
                documentedHint);
        assertFalse(selectAbsent, selectAbsent.contains("verified target"));
        String selectUnverified = error(server, SEARCH, "{\"kind\":\"select\"," + TARGET.replace(SR, "9.48.0") + "}",
                "VERSION_NOT_VERIFIED", documentedHint);
        assertFalse(selectUnverified, selectUnverified.contains("verified target"));
        error(server, GET, "{\"kind\":\"behaviour\"," + TARGET + ",\"kbVersion\":\"stale\",\"ids\":[\"reference.hapi.issues\"]}",
                "KB_VERSION_CHANGED");

        String pinned = "https://github.com/Adaptavist/scriptrunner-skills/blob/" + "a".repeat(40)
                + "/skills/scriptrunner-documentation/references/docs/data-center/features/script-console.md";
        Map<String, String> multiPairFiles = fixtureFiles();
        multiPairFiles.put("contract/contract.behaviour.md",
                cardForKinds("contract.behaviour", "contract", "[behaviour]", "9.48.0", "behaviour", null, false));
        multiPairFiles.put("contract/contract.console.md",
                documentedCard("contract.console", "contract", "[console]", "Summary", pinned, false));
        var multiPair = new KnowledgeCorpus(multiPairFiles);
        var multiServer = server(offlineTools(instance::get, multiPair));
        instance.set(instance(true, true, "9.48.0"));
        error(multiServer, SEARCH, LISTENER + "," + TARGET.replace(SR, "9.48.0") + "}", "VERSION_NOT_VERIFIED",
                "verified targets for listener: Jira " + JIRA + " / ScriptRunner " + SR);
        JsonNode fallbackListener = ok(multiServer, SEARCH, LISTENER + "}");
        assertEquals("MISMATCH", fallbackListener.at("/context/instanceMatch").asText());
        assertEquals(SR, fallbackListener.at("/context/target/scriptRunner").asText());
        assertEquals("VERIFIED_ON_PAIR", fallbackListener.at("/context/assurance").asText());
        JsonNode verifiedBehaviour = ok(multiServer, SEARCH, "{\"kind\":\"behaviour\"}");
        assertEquals("MATCH", verifiedBehaviour.at("/context/instanceMatch").asText());
        assertEquals("9.48.0", verifiedBehaviour.at("/context/target/scriptRunner").asText());
        assertEquals("VERIFIED_ON_PAIR", verifiedBehaviour.at("/context/assurance").asText());
        JsonNode documentedConsole = ok(multiServer, SEARCH, "{\"kind\":\"console\"}");
        assertEquals("MATCH", documentedConsole.at("/context/instanceMatch").asText());
        assertEquals("9.48.0", documentedConsole.at("/context/target/scriptRunner").asText());
        assertEquals("DOCUMENTED_ONLY", documentedConsole.at("/context/assurance").asText());
    }

    @Test
    public void searchReturnsTwoShortListenerExamplesWithoutFetchingCards() throws Exception {
        var server = server(offlineTools(instance::get, KnowledgeCorpus.load()));
        String guide = ok(server, SEARCH, LISTENER + "}").at("/contract/body").asText();
        assertTrue("The whole starter guide must fit in the initial response budget", guide.length() <= 4000);
        var groovy = java.util.regex.Pattern.compile("(?ms)^```groovy\\h*\\R.+?^```\\h*$");
        assertEquals("Both runnable examples must be available from search", 2, groovy.matcher(guide).results().count());
    }

    @Test
    public void behaviourContractDistinguishesTransitionValidationFromNonTransitionEdits() throws Exception {
        var server = server(offlineTools(instance::get, KnowledgeCorpus.load()));
        String behaviourBody = ok(server, SEARCH, "{\"kind\":\"behaviour\"}").at("/contract/body").asText();
        String validatorBody = ok(server, SEARCH, "{\"kind\":\"validator\"}").at("/contract/body").asText();

        assertTrue("Transition screen scenario must route server enforcement to workflow validator",
                behaviourBody.contains("transition screen") && behaviourBody.contains("workflow `validator`")
                        && validatorBody.contains("переход"));
        assertTrue("Non-transition Edit/REST scenario must state that workflow validator/condition do not protect it",
                behaviourBody.contains("обычное редактирование задачи (`Edit`)")
                        && behaviourBody.contains("вне перехода workflow `validator`/`condition` **не** защищают")
                        && behaviourBody.contains("не обещай серверный запрет таких операций через workflow-правила"));
        assertFalse("Must not promise blanket server-side prohibition via validator/condition",
                behaviourBody.contains("если требуется жёсткий серверный запрет, дополни его серверным"));
    }

    @Test
    public void priorityContractsFollowFiveBlockEngineeringFormatAndPreserveListenerExamples() throws Exception {
        var server = server(offlineTools(instance::get, KnowledgeCorpus.load()));
        for (String kind : ScriptRunnerCorpusCompileSupport.PRIORITY_KINDS) {
            String body = ok(server, SEARCH, "{\"kind\":\"" + kind + "\"}").at("/contract/body").asText();
            assertTrue(kind + " missing UI-настройка", body.contains("## UI-настройка"));
            assertTrue(kind + " missing Bindings table", body.contains("## Bindings") && body.contains("| Переменная |"));
            assertTrue(kind + " missing canonical HAPI skeleton section",
                    body.contains("## Канонический HAPI-скелет") || body.contains("## Канонические HAPI-примеры"));
            assertTrue(kind + " missing Ловушки table", body.contains("## Ловушки") && body.contains("| Симптом"));
            assertTrue(kind + " missing Граница применимости", body.contains("## Граница применимости"));
            var blocks = ScriptRunnerCorpusCompileSupport.extractGroovyBlocks("contract." + kind.replace('_', '-'), "contract", body);
            if (kind.equals("listener")) {
                assertEquals("contract.listener must preserve exactly 2 baseline Groovy blocks", 2, blocks.size());
                String expectedBlock1 = """
                        import com.atlassian.jira.event.issue.IssueEvent
                        import com.atlassian.jira.event.type.EventType

                        if (!(event instanceof IssueEvent) || event.eventTypeId != EventType.ISSUE_UPDATED_ID) return
                        def priorityChanged = event.changeLog?.getRelated('ChildChangeItem')?.any { item ->
                            item.getString('field') == 'priority' &&
                                item.getString('oldvalue') != item.getString('newvalue')
                        }
                        if (priorityChanged) log.debug('Issue priority changed')""";
                String expectedBlock2 = """
                        import com.adaptavist.hapi.jira.issues.Issues
                        import com.adaptavist.hapi.jira.users.Users
                        import com.atlassian.jira.event.issue.IssueEvent
                        import com.atlassian.jira.event.type.EventType

                        final String projectKey = null
                        final String prefix = '[Review] '
                        if (!projectKey || !(event instanceof IssueEvent) || event.eventTypeId != EventType.ISSUE_UPDATED_ID) return
                        if (event.issue.projectObject.key != projectKey || !event.user) return

                        Users.runAs(event.user.name) {
                            def issue = Issues.getByKey(event.issue.key)
                            if (issue.projectObject.key != projectKey || issue.summary.startsWith(prefix)) return
                            final String summary = prefix + issue.summary
                            issue.update {
                                setSummary(summary)
                            }
                        }""";
                assertEquals("Listener example 1 must match baseline verbatim", expectedBlock1, blocks.get(0).code());
                assertEquals("Listener example 2 must match baseline verbatim", expectedBlock2, blocks.get(1).code());
                assertTrue("Listener contract must keep evidence applicability boundary",
                        body.contains("авторские примеры по API")
                                && body.contains("LOCAL-023-HAPI-1")
                                && body.contains("example.listener.set-select-on-update"));
                assertTrue("Listener bindings must name IssueEventBundle (not JiraIssueEventBundle)",
                        body.contains("IssueEventBundle") && !body.contains("JiraIssueEventBundle"));
            } else {
                assertTrue(kind + " must have at least one canonical Groovy block", blocks.size() >= 1);
                int lineCount = blocks.get(0).code().split("\n", -1).length;
                assertTrue(kind + " skeleton must be 10-15 lines, was " + lineCount,
                        lineCount >= 10 && lineCount <= 15);
            }
        }
        String jobBody = ok(server, SEARCH, "{\"kind\":\"scheduled_job\"}").at("/contract/body").asText();
        String jobCode = ScriptRunnerCorpusCompileSupport.extractGroovyBlocks("contract.scheduled-job", "contract", jobBody)
                .get(0).code();
        assertTrue("Scheduled Job JQL must include empty labels (labels IS EMPTY)",
                jobCode.contains("labels IS EMPTY"));
        int rereadIdx = jobCode.indexOf("Issues.getByKey");
        int updateIdx = jobCode.indexOf("current.update");
        assertTrue("Scheduled Job must re-read via Issues.getByKey before current.update",
                rereadIdx >= 0 && updateIdx > rereadIdx);
        String guardSegment = jobCode.substring(rereadIdx, updateIdx);
        assertTrue("Scheduled Job must re-check project key, resolution and dueDate between Issues.getByKey and current.update",
                guardSegment.contains("current.projectObject?.key != projectKey")
                        && guardSegment.contains("current.resolution != null")
                        && guardSegment.contains("dueDate") && guardSegment.contains("isBefore(today)"));
        assertTrue("Scheduled Job loop must bound total inspected candidates even when skipped",
                jobCode.contains("Issues.search(jql).take(50).each {") && !jobCode.contains("continue"));
    }

    @Test
    public void validatorPostFunctionAndBehaviourReflectLiveRunObservations() throws Exception {
        var server = server(offlineTools(instance::get, KnowledgeCorpus.load()));
        String validatorBody = ok(server, SEARCH, "{\"kind\":\"validator\"}").at("/contract/body").asText();
        String postFunctionBody = ok(server, SEARCH, "{\"kind\":\"post_function\"}").at("/contract/body").asText();
        String behaviourBody = ok(server, SEARCH, "{\"kind\":\"behaviour\"}").at("/contract/body").asText();

        var validatorBlocks = ScriptRunnerCorpusCompileSupport.extractGroovyBlocks("contract.validator", "contract", validatorBody);
        assertFalse("Validator must contain a Groovy skeleton", validatorBlocks.isEmpty());
        String validatorCode = validatorBlocks.get(0).code();
        assertTrue("Validator skeleton must use idiomatic HAPI issue.getCustomFieldValue",
                validatorCode.contains("issue.getCustomFieldValue("));
        assertFalse("Validator skeleton must not fall back to ComponentAccessor",
                validatorCode.contains("ComponentAccessor"));

        var postFunctionBlocks = ScriptRunnerCorpusCompileSupport.extractGroovyBlocks("contract.post-function", "contract", postFunctionBody);
        assertFalse("Post Function must contain a Groovy skeleton", postFunctionBlocks.isEmpty());
        String postFunctionCode = postFunctionBlocks.get(0).code();
        assertTrue("Post Function skeleton must use idiomatic HAPI issue.getCustomFieldValue and issue.set",
                postFunctionCode.contains("issue.getCustomFieldValue(") && postFunctionCode.contains("issue.set {"));
        assertFalse("Post Function skeleton must not fall back to ComponentAccessor",
                postFunctionCode.contains("ComponentAccessor"));
        assertTrue("Post Function must forbid issue.update / repeated issue.transition on current issue",
                postFunctionBody.contains("issue.update") && postFunctionBody.contains("issue.transition"));

        var behaviourBlocks = ScriptRunnerCorpusCompileSupport.extractGroovyBlocks("contract.behaviour", "contract", behaviourBody);
        assertFalse("Behaviour must contain a Groovy skeleton", behaviourBlocks.isEmpty());
        String behaviourCode = behaviourBlocks.get(0).code();
        assertTrue("Behaviour skeleton must read Priority safely via as Priority or getFormValue()",
                behaviourCode.contains("as Priority") || behaviourCode.contains("getFormValue()"));
        assertFalse("Behaviour skeleton must not compare priorityField.getValue()?.toString()",
                behaviourCode.contains("getValue()?.toString()"));
        assertTrue("Behaviour contract must document exact Edit vs Transition vs Create semantics of getAction/getActionName",
                behaviourBody.contains("getAction() == null")
                        && behaviourBody.contains("getActionName() == null")
                        && behaviourBody.contains("getAction() != null")
                        && behaviourBody.contains("getActionName()")
                        && behaviourBody.contains("underlyingIssue == null"));
    }

    @Test
    public void factMatricesProvideAttributedFactsAndRespectRoutingAndDocumentedRules() throws Exception {
        var corpus = KnowledgeCorpus.load();
        var server = server(offlineTools(instance::get, corpus));
        String version = corpus.version();

        String listenerGet = LISTENER + "," + TARGET + ",\"kbVersion\":\"" + version + "\",\"ids\":[\"reference.matrix.events\"]}";
        JsonNode eventsCards = ok(server, GET, listenerGet).path("cards");
        assertEquals(1, eventsCards.size());
        String eventsBody = eventsCards.at("/0/body").asText();
        assertTrue("Events matrix must cover EventType IDs and [3, 2] calculation",
                eventsBody.contains("ISSUE_CREATED_ID")
                        && eventsBody.contains("ISSUE_UPDATED_ID")
                        && eventsBody.contains("ISSUE_ASSIGNED_ID")
                        && eventsBody.contains("ISSUE_COMMENTED_ID")
                        && eventsBody.contains("ISSUE_GENERICEVENT_ID")
                        && eventsBody.contains("EventTypesForIssueChangeImpl")
                        && eventsBody.contains("[3, 2]"));
        assertTrue("Events matrix must state bundle order is not guaranteed and guard DelegatingJiraIssueEvent + instanceof IssueEvent",
                eventsBody.contains("не гарантирован")
                        && eventsBody.contains("bundle.events.any")
                        && eventsBody.contains("IssueEventBundle")
                        && eventsBody.contains("DelegatingJiraIssueEvent")
                        && eventsBody.contains("instanceof IssueEvent"));

        String behaviourGet = "{\"kind\":\"behaviour\"," + TARGET + ",\"kbVersion\":\"" + version
                + "\",\"ids\":[\"reference.matrix.field-types\",\"reference.matrix.hapi-boundary\"]}";
        JsonNode sharedCards = ok(server, GET, behaviourGet).path("cards");
        assertEquals(2, sharedCards.size());
        String fieldTypesBody = sharedCards.at("/0/body").asText();
        String hapiBoundaryBody = sharedCards.at("/1/body").asText();
        for (String fieldType : List.of("Priority", "DueDate", "Assignee", "Select", "Labels", "Status", "Assets")) {
            assertTrue("Field types matrix missing " + fieldType, fieldTypesBody.contains(fieldType));
        }
        assertTrue("Field types matrix must cover HAPI, Behaviour, Changelog and ID vs Labels comparison rules",
                fieldTypesBody.contains("getCustomFieldValue")
                        && fieldTypesBody.contains("getFormValue()")
                        && fieldTypesBody.contains("ChildChangeItem")
                        && fieldTypesBody.contains("Источник факта")
                        && fieldTypesBody.contains("oldvalue != newvalue")
                        && fieldTypesBody.contains("oldstring != newstring"));
        Map<String, List<String>> expectedFieldRowFacts = Map.of(
                "Priority", List.of("PrioritySystemField.updateValue", "getFormValue()"),
                "DueDate", List.of("DueDateSystemField.updateValue"),
                "User / Assignee", List.of("AssigneeSystemField.updateValue"),
                "Single / Multi Select", List.of("SelectCFType"),
                "Labels", List.of("LabelsSystemField.updateValue", "oldvalue=null", "oldstring", "newstring"),
                "Status", List.of("UpdateIssueStatusFunction")
        );
        for (var entry : expectedFieldRowFacts.entrySet()) {
            String row = fieldTypesBody.lines()
                    .filter(line -> line.startsWith("| **" + entry.getKey() + "** |"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Missing table row for " + entry.getKey()));
            for (String fragment : entry.getValue()) {
                assertTrue("Field row '" + entry.getKey() + "' missing '" + fragment + "': " + row,
                        row.contains(fragment));
            }
        }
        for (String op : List.of("setCustomFieldValue", "clearCustomField", "addComment", "internal()",
                "setLabels", "dueDate", "link(", "addWatcher", "createSubTask", "transition(",
                "Users.runAs", "canView(", "isMemberOfGroup(", "isMemberOfRole(", "Mail.send", "ComponentAccessor",
                "Issues.getByKey(", "setAssignee(", "IssueService")) {
            assertTrue("HAPI boundary matrix missing " + op, hapiBoundaryBody.contains(op));
        }

        String selectGet = "{\"kind\":\"select\"," + TARGET + ",\"kbVersion\":\"" + version
                + "\",\"ids\":[\"reference.matrix.field-types\"]}";
        error(server, GET, selectGet, "CARD_NOT_IN_CONTEXT");
    }

    @Test
    public void usersAndGroupsReferencesDocumentLoggedInUserRolesGroupsAndPermissions() throws Exception {
        var corpus = KnowledgeCorpus.load();
        var server = server(offlineTools(instance::get, corpus));
        String validatorSearch = "{\"kind\":\"validator\"}";
        JsonNode search = ok(server, SEARCH, validatorSearch);
        String version = search.at("/context/kbVersion").asText();

        var summaries = new java.util.HashMap<String, String>();
        search.path("catalog").forEach(card -> summaries.put(card.path("id").asText(), card.path("summary").asText()));
        String usersSummary = summaries.get("reference.hapi.users");
        assertNotNull("reference.hapi.users missing from validator catalog", usersSummary);
        for (String token : List.of("Users.loggedInUser", "Users.runAs(", "ApplicationUser",
                "isMemberOfRole", "isMemberOfGroup", "canView", "hasPermission")) {
            assertTrue("reference.hapi.users summary missing " + token + ": " + usersSummary,
                    usersSummary.contains(token));
        }
        String groupsSummary = summaries.get("reference.hapi.groups");
        assertNotNull("reference.hapi.groups missing from validator catalog", groupsSummary);
        assertTrue("reference.hapi.groups summary missing user.isMemberOfGroup(groupName): " + groupsSummary,
                groupsSummary.contains("user.isMemberOfGroup(groupName)"));

        JsonNode cards = ok(server, GET, "{\"kind\":\"validator\"," + TARGET + ",\"kbVersion\":\"" + version
                + "\",\"ids\":[\"reference.hapi.users\",\"reference.hapi.groups\"]}").path("cards");
        assertEquals(2, cards.size());
        String usersBody = cards.at("/0/body").asText();
        String groupsBody = cards.at("/1/body").asText();
        for (String expected : List.of(
                "com.atlassian.jira.user.ApplicationUser",
                "Users.loggedInUser",
                "Users.getLoggedInUser()",
                "com.adaptavist.hapi.platform.exceptions.InvalidUsernameException",
                "com.adaptavist.hapi.platform.exceptions.InvalidUserKeyException",
                "user.isMemberOfRole(String roleName, Project project)",
                "issue.projectObject",
                "user.isMemberOfGroup(String groupName)",
                "user.canView(Issue issue)",
                "user.canView(Project project)",
                "user.hasPermission(ProjectPermissionKey key, Issue issue)",
                "user.hasPermission(ProjectPermissionKey key, Project project)",
                "user.hasPermission(GlobalPermissionKey key)",
                "ProjectPermissions")) {
            assertTrue("reference.hapi.users body missing '" + expected + "'", usersBody.contains(expected));
        }
        assertFalse("reference.hapi.users must not claim getByName/getByKey return null when user is missing",
                usersBody.contains("или `null`, если пользователь не найден"));
        assertTrue("reference.hapi.groups body must cross-reference user.isMemberOfGroup(groupName)",
                groupsBody.contains("user.isMemberOfGroup(groupName)"));
        assertTrue("reference.hapi.groups body must cross-reference reference.hapi.users",
                groupsBody.contains("reference.hapi.users"));
    }

    @Test
    public void nativeControlFirstRoutingMatchesPublishedToolCatalogAndWorkflowSchemas() throws Exception {
        ToolCatalog catalog = new ToolCatalog(mock(PluginAccessor.class));
        Set<String> publishedTools = new HashSet<>();
        JsonNode configureWorkflowSchema = null;
        for (JsonNode tool : catalog.mcpTools()) {
            String name = tool.path("name").asText();
            assertTrue("Tool listed in mcpTools must be published: " + name, catalog.isPublished(name));
            publishedTools.add(name);
            if ("configure_workflow".equals(name)) {
                configureWorkflowSchema = tool.path("inputSchema");
            }
        }
        assertNotNull("configure_workflow must exist in ToolCatalog", configureWorkflowSchema);

        JsonNode transitionRuleProps = configureWorkflowSchema
                .at("/properties/transitionRules/items/properties");
        Set<String> validatorTemplates = jsonStringSet(transitionRuleProps.at("/addValidators/items/properties/template/enum"));
        Set<String> conditionTemplates = jsonStringSet(transitionRuleProps.at("/addConditions/properties/rules/items/properties/template/enum"));
        Set<String> postFunctionTemplates = jsonStringSet(transitionRuleProps.at("/addPostFunctions/items/properties/template/enum"));
        Set<String> postFunctionFieldIds = jsonStringSet(transitionRuleProps.at("/addPostFunctions/items/properties/parameters/properties/fieldId/enum"));
        assertFalse(validatorTemplates.isEmpty());
        assertFalse(conditionTemplates.isEmpty());
        assertFalse(postFunctionTemplates.isEmpty());
        assertFalse(postFunctionFieldIds.isEmpty());

        Set<String> allowedWorkflowTemplates = new HashSet<>();
        allowedWorkflowTemplates.addAll(validatorTemplates);
        allowedWorkflowTemplates.addAll(conditionTemplates);
        allowedWorkflowTemplates.addAll(postFunctionTemplates);

        var yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        Path kb = Path.of("control-scriptrunner/src/main/resources/llm/scriptrunner/kb");
        var fencedCode = java.util.regex.Pattern.compile("(?ms)```.*?```");
        var backtickSnake = java.util.regex.Pattern.compile("`([a-z][a-z0-9]*(?:_[a-z0-9]+)+)(?:\\([^`]*\\))?`");
        Set<String> referencedTools = new HashSet<>();
        Set<String> kindSet = Set.copyOf(KINDS);

        for (String path : Files.readAllLines(kb.resolve("index.txt"))) {
            String source = Files.readString(kb.resolve(path)).replace("\r\n", "\n");
            int frontEnd = source.indexOf("\n---\n", 4);
            Map<?, ?> metadata = yaml.load(source.substring(4, frontEnd));
            Object grounding = metadata.get("grounding");
            if (grounding instanceof List<?> tools) {
                for (Object item : tools) {
                    String toolName = String.valueOf(item);
                    assertTrue(path + " grounding references unknown or unpublished tool: " + toolName,
                            publishedTools.contains(toolName));
                    referencedTools.add(toolName);
                }
            }
            String bodyWithoutCode = fencedCode.matcher(source.substring(frontEnd + 5)).replaceAll("");
            var matcher = backtickSnake.matcher(bodyWithoutCode);
            while (matcher.find()) {
                String token = matcher.group(1);
                if (publishedTools.contains(token)) {
                    referencedTools.add(token);
                    continue;
                }
                assertTrue(path + " references unknown tool/template `" + token + "` not in ToolCatalog, kinds, or configure_workflow templates",
                        kindSet.contains(token) || allowedWorkflowTemplates.contains(token));
            }
        }
        assertTrue("KB must reference core native control tools, found: " + referencedTools,
                referencedTools.containsAll(List.of("configure_workflow", "set_field_required",
                        "edit_screen_layout", "add_field_to_screens", "get_workflow",
                        "get_workflow_validators", "get_workflow_conditions",
                        "get_workflow_postfunctions", "start_operation")));

        var server = server(offlineTools(instance::get, KnowledgeCorpus.load()));
        String selectBody = ok(server, SEARCH, "{\"kind\":\"select\"}").at("/contract/body").asText();
        String conditionBody = ok(server, SEARCH, "{\"kind\":\"condition\"}").at("/contract/body").asText();
        String validatorBody = ok(server, SEARCH, "{\"kind\":\"validator\"}").at("/contract/body").asText();
        String postFunctionBody = ok(server, SEARCH, "{\"kind\":\"post_function\"}").at("/contract/body").asText();
        String behaviourBody = ok(server, SEARCH, "{\"kind\":\"behaviour\"}").at("/contract/body").asText();

        for (var entry : Map.of(
                "select", selectBody,
                "condition", conditionBody,
                "validator", validatorBody,
                "post_function", postFunctionBody,
                "behaviour", behaviourBody).entrySet()) {
            assertTrue(entry.getKey() + " must describe control preview handoff (dryRun=true + start_operation)",
                    entry.getValue().contains("dryRun=true") && entry.getValue().contains("start_operation"));
            assertTrue(entry.getKey() + " must preserve explicit-Groovy fallback",
                    entry.getValue().contains("явно запрошен Groovy"));
        }
        for (String template : validatorTemplates) {
            assertTrue("select missing validator template " + template, selectBody.contains("`" + template + "`"));
            assertTrue("validator missing template " + template, validatorBody.contains("`" + template + "`"));
        }
        for (String template : conditionTemplates) {
            assertTrue("select missing condition template " + template, selectBody.contains("`" + template + "`"));
            assertTrue("condition missing template " + template, conditionBody.contains("`" + template + "`"));
        }
        for (String template : postFunctionTemplates) {
            assertTrue("select missing post-function template " + template, selectBody.contains("`" + template + "`"));
            assertTrue("post_function missing template " + template, postFunctionBody.contains("`" + template + "`"));
        }
        for (String fieldId : postFunctionFieldIds) {
            assertTrue("select missing update_issue_field fieldId " + fieldId, selectBody.contains("`" + fieldId + "`"));
            assertTrue("post_function missing update_issue_field fieldId " + fieldId, postFunctionBody.contains("`" + fieldId + "`"));
        }
    }

    private static Set<String> jsonStringSet(JsonNode arrayNode) {
        Set<String> values = new HashSet<>();
        if (arrayNode != null && arrayNode.isArray()) {
            arrayNode.forEach(item -> values.add(item.asText()));
        }
        return values;
    }

    @Test
    public void publishedCardsResolveToTheApprovedVerificationRecord() throws Exception {
        String evidence = "LOCAL-023-HAPI-1";
        String date = "2026-12-01";
        String postFunctionEvidence = "GH-36-LIVE-1";
        String postFunctionDate = "2026-12-11";
        // The verification record stays in the development repository; the public export does not contain it.
        Path record = SPEC.resolve("verification.md");
        if (Files.exists(record)) {
            var protocol = Files.readString(record);
            assertTrue("Missing HAPI evidence and target pair",
                    protocol.lines().anyMatch(line -> line.startsWith("- **" + evidence + "**, " + date + ":"))
                            && protocol.contains("Jira " + JIRA + " / ScriptRunner " + SR));
        }
        Path postFunctionRecord = Path.of("specs", "GH-36-assign-from-user-field", "verification.md");
        if (Files.exists(postFunctionRecord)) {
            var protocol = Files.readString(postFunctionRecord);
            assertTrue("Missing Assignee recipe evidence and target pair",
                    protocol.contains("**[" + postFunctionEvidence + "](#gh-36-live-1)**, " + postFunctionDate + ":")
                            && protocol.contains("Jira " + JIRA + " / ScriptRunner " + POST_FUNCTION_SR));
        }
        var approvedByKind = Map.of(
                "listener", Map.of("kind", "listener", "jira", JIRA, "scriptRunner", SR,
                        "date", date, "evidence", evidence),
                "post_function", Map.of("kind", "post_function", "jira", JIRA, "scriptRunner", POST_FUNCTION_SR,
                        "date", postFunctionDate, "evidence", postFunctionEvidence));
        var yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        Path kb = Path.of("control-scriptrunner/src/main/resources/llm/scriptrunner/kb");
        var verifiedListenerIds = new HashSet<String>();
        var verifiedPostFunctionIds = new HashSet<String>();
        int documentedContracts = 0;
        for (String path : Files.readAllLines(kb.resolve("index.txt"))) {
            String source = Files.readString(kb.resolve(path)).replace("\r\n", "\n");
            Map<?, ?> metadata = yaml.load(source.substring(4, source.indexOf("\n---\n", 4)));
            if ("documented".equals(metadata.get("status"))) {
                assertTrue(path, Set.of("reference", "contract", "pitfall").contains(metadata.get("type")));
                assertFalse(path, metadata.containsKey("verifiedOn"));
                if ("contract".equals(metadata.get("type"))) documentedContracts++;
                continue;
            }
            assertEquals(path, "verified", metadata.get("status"));
            var kinds = (List<?>) metadata.get("kinds");
            var entries = (List<?>) metadata.get("verifiedOn");
            assertFalse(path, kinds.isEmpty());
            assertEquals(path, kinds.size(), entries.size());
            for (Object kind : kinds) {
                var approved = approvedByKind.get(kind);
                assertNotNull(path + ": unapproved kind " + kind, approved);
                assertTrue(path + ": missing approved verification for " + kind, entries.contains(approved));
            }
            String id = String.valueOf(metadata.get("id"));
            var sources = ((List<?>) metadata.get("sources")).stream().map(Object::toString).map(URI::create).toList();
            if (kinds.contains("listener")) {
                verifiedListenerIds.add(id);
                assertTrue(path, sources.stream().anyMatch(uri -> "https".equals(uri.getScheme())
                        && "docs.adaptavist.com".equals(uri.getHost()) && uri.getPath().startsWith("/sr4js/")));
            }
            if (kinds.contains("post_function")) {
                verifiedPostFunctionIds.add(id);
                assertTrue(path, sources.stream().anyMatch(uri -> "https".equals(uri.getScheme())
                        && "github.com".equals(uri.getHost()) && uri.getPath().matches(
                                "/Adaptavist/scriptrunner-skills/blob/[0-9a-f]{40}/.+")));
            }
        }
        assertEquals("All 18 verified listener cards must remain intact", 18, verifiedListenerIds.size());
        assertEquals(Set.of(ASSIGNEE_RECIPE), verifiedPostFunctionIds);
        assertEquals("All 12 non-listener extension kinds must have documented contracts", 12, documentedContracts);
    }

    @Test
    public void invalidVerifiedClosureAndCyclesAreRejectedAtLoad() {
        Map<String, String> wrongPair = fixtureFiles();
        wrongPair.put("recipe/recipe.parent.md", card("recipe.parent", "recipe", "9.47.1", null, false));
        invalid(wrongPair, "invalid dependency recipe.parent");
        Map<String, String> cycle = fixtureFiles();
        cycle.put("recipe/recipe.parent.md", card("recipe.parent", "recipe", SR, "recipe.child", false));
        invalid(cycle, "cycle");
        Map<String, String> widerKinds = fixtureFiles();
        widerKinds.put("recipe/recipe.child.md", "---\nid: recipe.child\ntype: recipe\ntitle: Test\nsummary: Summary\n"
                + "revision: 1\nkinds: [listener, behaviour]\nstatus: verified\nsources: [https://example.test]\nverifiedOn:\n"
                + "  - {kind: listener, jira: '" + JIRA + "', scriptRunner: '" + SR + "', date: '2026-12-01', evidence: fixture}\n"
                + "  - {kind: behaviour, jira: '" + JIRA + "', scriptRunner: '" + SR + "', date: '2026-12-01', evidence: fixture}\n"
                + "requires: [recipe.parent]\n---\n```groovy\nreturn\n```\n");
        invalid(widerKinds, "invalid dependency recipe.parent");
    }

    @Test
    public void perKindSummaryBudgetAndDocumentedCardRulesAreEnforced() throws Exception {
        String pinned = "https://github.com/Adaptavist/scriptrunner-skills/blob/" + "a".repeat(40)
                + "/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/api-quick-reference.md";
        Map<String, String> withinPerKind = fixtureFiles();
        withinPerKind.put("contract/contract.behaviour.md",
                documentedCard("contract.behaviour", "contract", "[behaviour]", "Summary", pinned, false));
        withinPerKind.put("pitfall/pitfall.behaviour.critical.md",
                documentedCard("pitfall.behaviour.critical", "pitfall", "[behaviour]", "Summary", pinned, true));
        String s200 = "x".repeat(200);
        for (int i = 0; i < 30; i++) {
            withinPerKind.put("reference/reference.listener." + i + ".md",
                    documentedCard("reference.listener." + i, "reference", "[listener]", s200, pinned, false));
            withinPerKind.put("reference/reference.behaviour." + i + ".md",
                    documentedCard("reference.behaviour." + i, "reference", "[behaviour]", s200, pinned, false));
        }
        var corpus = new KnowledgeCorpus(withinPerKind);
        instance.set(instance(true, true, SR));
        var server = server(offlineTools(instance::get, corpus));
        JsonNode behaviourSearch = ok(server, SEARCH, "{\"kind\":\"behaviour\"}");
        assertEquals(1, behaviourSearch.path("mandatory").size());
        assertEquals("pitfall.behaviour.critical", behaviourSearch.at("/mandatory/0/id").asText());
        JsonNode listenerSearch = ok(server, SEARCH, LISTENER + "}");
        assertEquals(1, listenerSearch.path("mandatory").size());
        assertEquals("pitfall.listener.redelivery", listenerSearch.at("/mandatory/0/id").asText());

        Map<String, String> overSingleKind = new LinkedHashMap<>(withinPerKind);
        for (int i = 30; i < 42; i++) {
            overSingleKind.put("reference/reference.behaviour." + i + ".md",
                    documentedCard("reference.behaviour." + i, "reference", "[behaviour]", s200, pinned, false));
        }
        invalid(overSingleKind, "catalog exceeds 8000 summary characters");

        for (String forbiddenType : List.of("recipe", "example", "checklist")) {
            String path = forbiddenType + "/" + forbiddenType + ".bad.md";
            String body = Set.of("recipe", "example").contains(forbiddenType) ? "```groovy\nreturn\n```\n" : "Text\n";
            invalid(Map.of(path, "---\nid: " + forbiddenType + ".bad\ntype: " + forbiddenType
                    + "\ntitle: Test\nsummary: Summary\nrevision: 1\nkinds: [behaviour]\nstatus: documented\n"
                    + "sources: [" + pinned + "]\n---\n" + body), "documented");
        }
        invalid(Map.of("contract/contract.behaviour.md",
                documentedCard("contract.behaviour", "contract", "[behaviour]", "Summary", pinned, false)
                        .replace("Text\n", "See https://docs.adaptavist.com/sr4js/latest\n")), "http");
        invalid(Map.of("contract/contract.behaviour.md",
                documentedCard("contract.behaviour", "contract", "[behaviour]", "Summary", pinned, false)
                        .replace("Text\n", "getFieldById('customfield_10100')\n")), "field id");
    }

    @Test
    public void referencesCannotCreateTargetsOrCrossTheEvidenceBoundary() {
        String path = "reference/reference.sample.md";
        String pinned = "https://github.com/Adaptavist/scriptrunner-skills/blob/" + "a".repeat(40)
                + "/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-users.md";
        String reference = card("reference.sample", "reference", null, null, false)
                .replace("status: draft", "status: documented\nsources: [" + pinned + "]");
        assertTrue(new KnowledgeCorpus(Map.of(path, reference)).targets().isEmpty());
        for (String invalidSource : List.of(reference.replace("documented", "verified"),
                reference.replace("documented", "draft"), reference.replace(pinned, "https://example.test"),
                reference.replace("sources:", "verifiedOn: []\nsources:"),
                reference.replace("sources:", "requires: []\nsources:"),
                reference.replace("sources:", "requires: [recipe.draft]\nsources:"))) {
            invalid(Map.of(path, invalidSource), "reference");
        }
        var files = fixtureFiles();
        files.put(path, reference);
        files.put("recipe/recipe.child.md", card("recipe.child", "recipe", SR, "reference.sample", false));
        invalid(files, "invalid dependency reference.sample");
        invalid(Map.of("recipe/recipe.draft.md", card("recipe.draft", "recipe", null, null, false)
                .replace("status: draft", "status: documented")), "documented");
    }

    @Test
    public void missingOrAmbiguousContractRefusesOnlyTheAffectedTargetThroughMcp() throws Exception {
        String otherVersion = "9.47.1";
        String target = LISTENER + "," + TARGET.replace(SR, otherVersion);
        for (int contracts : List.of(0, 2)) {
            Map<String, String> files = fixtureFiles();
            files.put("recipe/recipe.other.md", card("recipe.other", "recipe", otherVersion, null, false));
            for (int i = 0; i < contracts; i++) {
                String id = "contract.other" + i;
                files.put("contract/" + id + ".md", card(id, "contract", otherVersion, null, false));
            }
            var corpus = new KnowledgeCorpus(files);
            var server = server(offlineTools(instance::get, corpus));
            error(server, SEARCH, target + "}", "CONTRACT_UNAVAILABLE");
            String get = ",\"kbVersion\":\"" + corpus.version() + "\",\"ids\":";
            error(server, GET, target + get + "[\"recipe.other\"]}", "CONTRACT_UNAVAILABLE");
            assertSearch(server, "MATCH");
            assertEquals("recipe.child", ok(server, GET,
                    LISTENER + "," + TARGET + get + "[\"recipe.child\"]}").at("/cards/0/id").asText());
        }
    }

    private static void invalid(Map<String, String> files, String reason) {
        try {
            new KnowledgeCorpus(files);
            fail("Expected corpus rejection: " + reason);
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(reason));
        }
    }

    private static KnowledgeCorpus fixture() { return new KnowledgeCorpus(fixtureFiles()); }

    private static Map<String, String> fixtureFiles() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("contract/contract.listener.md", card("contract.listener", "contract", SR, null, false));
        files.put("recipe/recipe.child.md", card("recipe.child", "recipe", SR, "recipe.parent", false));
        files.put("recipe/recipe.parent.md", card("recipe.parent", "recipe", SR, null, false));
        files.put("recipe/recipe.draft.md", card("recipe.draft", "recipe", null, null, false));
        files.put("pitfall/pitfall.listener.redelivery.md", card("pitfall.listener.redelivery", "pitfall", SR, null, true));
        return files;
    }

    private static String card(String id, String type, String version, String requires, boolean critical) {
        return cardForKinds(id, type, "[listener]", version, "listener", requires, critical);
    }

    private static String cardForKinds(String id, String type, String kinds, String version, String verifiedKind,
                                       String requires, boolean critical) {
        return "---\nid: " + id + "\ntype: " + type + "\ntitle: Test\nsummary: Summary\nrevision: 1\nkinds: " + kinds + "\n"
                + (version == null ? "status: draft\n" : "status: verified\nsources: [https://example.test]\nverifiedOn:\n"
                + "  - {kind: " + verifiedKind + ", jira: '" + JIRA + "', scriptRunner: '" + version + "', date: '2026-12-01', evidence: fixture}\n")
                + (requires == null ? "" : "requires: [" + requires + "]\n")
                + (critical ? "critical: true\n" : "")
                + "---\n" + (type.equals("recipe") ? "```groovy\nreturn\n```\n" : "Text\n");
    }

    private static String documentedCard(String id, String type, String kinds, String summary, String source, boolean critical) {
        return "---\nid: " + id + "\ntype: " + type + "\ntitle: Test\nsummary: " + summary + "\nrevision: 1\nkinds: " + kinds
                + "\nstatus: documented\nsources: [" + source + "]\n"
                + (critical ? "critical: true\n" : "")
                + "---\nText\n";
    }
}
