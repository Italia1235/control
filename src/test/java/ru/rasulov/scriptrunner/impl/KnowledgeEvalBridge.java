package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ru.rasulov.common.impl.tools.McpServer;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** Offline eval transport: actual MCP handlers, only Jira version discovery is replaced. */
public final class KnowledgeEvalBridge {
    private KnowledgeEvalBridge() { }

    public static void main(String[] args) throws Exception {
        boolean measure = args.length == 3 && args[2].equals("--measure");
        boolean smoke = args.length == 3 && args[2].equals("--smoke");
        boolean benchDraft = args.length == 3 && args[2].equals("--bench-draft");
        if (args.length != 2 && !measure && !smoke && !benchDraft) {
            throw new IllegalArgumentException("Expected exact Jira and ScriptRunner versions and optional --measure|--smoke|--bench-draft");
        }
        var corpus = KnowledgeCorpus.load();
        var target = new KnowledgeCorpus.Target(args[0], args[1]);
        if (!corpus.targets().contains(target)) throw new IllegalArgumentException("VERSION_NOT_VERIFIED: " + target);
        if (benchDraft) {
            benchDraftVerifier(corpus, target);
            return;
        }
        var installed = new KnowledgeTools.ScriptRunner(true, true, args[1]);
        var tools = KnowledgeToolsTest.offlineTools(() -> new KnowledgeTools.Instance(args[0], installed), corpus);
        if (measure) {
            measureSearch(tools, corpus.version(), target);
            return;
        }
        var server = KnowledgeToolsTest.server(tools);
        if (smoke) {
            runSmoke(server, corpus, target);
            return;
        }
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        var output = new PrintWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true);
        for (String request; (request = input.readLine()) != null; ) output.println(server.handle(request));
    }

    private static void runSmoke(McpServer server, KnowledgeCorpus corpus, KnowledgeCorpus.Target target) throws Exception {
        var json = new ObjectMapper();
        var report = json.createObjectNode();
        report.put("jira", target.jira()).put("scriptRunner", target.scriptRunner()).put("kbVersion", corpus.version());

        JsonNode listed = json.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .at("/result/tools");
        JsonNode expectedKinds = json.valueToTree(KnowledgeCorpus.KINDS);
        int verifiedTools = 0;
        boolean draftToolPresent = false;
        for (JsonNode tool : listed) {
            String name = tool.path("name").asText();
            if (name.equals("search_scriptrunner_knowledge") || name.equals("get_scriptrunner_knowledge")) {
                if (!expectedKinds.equals(tool.at("/inputSchema/properties/kind/enum"))) {
                    throw new IllegalStateException("Unexpected kind enum for " + name);
                }
                verifiedTools++;
            } else if (name.equals("check_scriptrunner_draft")) {
                draftToolPresent = true;
            }
        }
        if (verifiedTools != 2 || !draftToolPresent) {
            throw new IllegalStateException("Expected 2 knowledge tools + check_scriptrunner_draft, got " + verifiedTools + " / " + draftToolPresent);
        }
        report.put("toolsListKindsCount", KnowledgeCorpus.KINDS.size());
        report.put("draftToolListed", true);

        var searchLengths = report.putObject("searchPayloadChars");
        var searchRawRpcLengths = report.putObject("searchRawRpcChars");
        var searchChecks = report.putObject("searchChecks");
        for (String kind : List.of("select", "listener", "behaviour", "post_function")) {
            String rpc = server.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                    + "{\"name\":\"search_scriptrunner_knowledge\",\"arguments\":{\"kind\":\"" + kind + "\"}}}");
            JsonNode result = json.readTree(rpc).path("result");
            if (result.path("isError").asBoolean(true)) {
                throw new IllegalStateException("search failed for " + kind + ": " + rpc);
            }
            String text = result.at("/content/0/text").asText();
            JsonNode payload = json.readTree(text);
            String expectedContract = "contract." + kind.replace('_', '-');
            String expectedAssurance = kind.equals("listener") ? "VERIFIED_ON_PAIR" : "DOCUMENTED_ONLY";
            if (!expectedContract.equals(payload.at("/contract/id").asText())
                    || !expectedAssurance.equals(payload.at("/context/assurance").asText())
                    || !"MATCH".equals(payload.at("/context/instanceMatch").asText())) {
                throw new IllegalStateException("Unexpected search metadata for " + kind + ": " + text);
            }
            if (!kind.equals("listener") && text.contains("contract.listener")) {
                throw new IllegalStateException("Listener contract leaked into " + kind);
            }
            if (kind.equals("select") && (text.length() > 2500 || rpc.length() > 2500
                    || !payload.path("mandatory").isEmpty() || !payload.path("catalog").isEmpty())) {
                throw new IllegalStateException("Invalid select payload: payloadChars=" + text.length()
                        + ", rawRpcChars=" + rpc.length());
            }
            if ((kind.equals("behaviour") || kind.equals("post_function")) && (text.length() > 7000 || rpc.length() > 7000)) {
                throw new IllegalStateException("Payload budget exceeded for " + kind + ": payloadChars=" + text.length()
                        + ", rawRpcChars=" + rpc.length());
            }
            searchLengths.put(kind, text.length());
            searchRawRpcLengths.put(kind, rpc.length());
            searchChecks.putObject(kind)
                    .put("contract", payload.at("/contract/id").asText())
                    .put("assurance", payload.at("/context/assurance").asText())
                    .put("payloadChars", text.length())
                    .put("rawRpcChars", rpc.length())
                    .put("mandatoryCount", payload.path("mandatory").size())
                    .put("catalogCount", payload.path("catalog").size());
        }

        String targetJson = "{\"jira\":\"" + target.jira() + "\",\"scriptRunner\":\"" + target.scriptRunner() + "\"}";
        JsonNode getOk = json.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"get_scriptrunner_knowledge\",\"arguments\":{\"kind\":\"behaviour\",\"target\":" + targetJson
                + ",\"kbVersion\":\"" + corpus.version() + "\",\"ids\":[\"reference.hapi.issues\"]}}}")).path("result");
        if (getOk.path("isError").asBoolean(true)) throw new IllegalStateException("Valid get failed: " + getOk);

        JsonNode crossKind = json.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"get_scriptrunner_knowledge\",\"arguments\":{\"kind\":\"behaviour\",\"target\":" + targetJson
                + ",\"kbVersion\":\"" + corpus.version() + "\",\"ids\":[\"recipe.listener.scope-check\"]}}}")).path("result");
        String crossKindMsg = crossKind.at("/content/0/text").asText();
        if (!crossKind.path("isError").asBoolean(false) || !crossKindMsg.contains("CARD_NOT_IN_CONTEXT")) {
            throw new IllegalStateException("Expected CARD_NOT_IN_CONTEXT, got: " + crossKind);
        }
        report.put("cardNotInContextRefused", true);

        JsonNode badKind = json.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"search_scriptrunner_knowledge\",\"arguments\":{\"kind\":\"escalation\"}}}")).path("result");
        String badKindMsg = badKind.at("/content/0/text").asText();
        if (!badKind.path("isError").asBoolean(false)
                || !badKindMsg.contains("KIND_NOT_SUPPORTED")
                || !badKindMsg.contains("supportedKinds=" + KnowledgeCorpus.KINDS)) {
            throw new IllegalStateException("Expected KIND_NOT_SUPPORTED, got: " + badKind);
        }
        report.put("kindNotSupportedRefused", true);

        // AC4 draft verifier smoke: CHECKED with error/warning/question and UNPARSEABLE
        String checkedSource = "import com.adaptavist.hapi.jira.users.Users\\n"
                + "import com.atlassian.jira.component.ComponentAccessor\\n"
                + "def cf = 'customfield_10100'\\n"
                + "Users.runAs('admin') { log.info(cf) }";
        String checkedArgs = "{\"kind\":\"listener\",\"target\":" + targetJson
                + ",\"kbVersion\":\"" + corpus.version() + "\",\"source\":\"" + checkedSource
                + "\",\"config\":{\"events\":[\"ISSUE_ASSIGNED\",\"ISSUE_UPDATED\"]}}";
        JsonNode draftCheckedRes = json.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"check_scriptrunner_draft\",\"arguments\":" + checkedArgs + "}}")).path("result");
        if (draftCheckedRes.path("isError").asBoolean(true)) {
            throw new IllegalStateException("Draft CHECKED smoke failed: " + draftCheckedRes);
        }
        JsonNode draftChecked = json.readTree(draftCheckedRes.at("/content/0/text").asText());
        if (!"CHECKED".equals(draftChecked.path("status").asText())
                || draftChecked.path("errors").size() != 1
                || draftChecked.path("warnings").size() != 1
                || draftChecked.path("questions").size() != 1
                || draftChecked.path("notCheckable").size() != 6) {
            throw new IllegalStateException("Unexpected draft CHECKED smoke payload: " + draftChecked);
        }

        String unpArgs = "{\"kind\":\"listener\",\"target\":" + targetJson
                + ",\"kbVersion\":\"" + corpus.version() + "\",\"source\":\"def s = 'unclosed\"}";
        JsonNode draftUnpRes = json.readTree(server.handle("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"check_scriptrunner_draft\",\"arguments\":" + unpArgs + "}}")).path("result");
        if (draftUnpRes.path("isError").asBoolean(true)) {
            throw new IllegalStateException("Draft UNPARSEABLE smoke returned isError=true: " + draftUnpRes);
        }
        JsonNode draftUnp = json.readTree(draftUnpRes.at("/content/0/text").asText());
        if (!"UNPARSEABLE".equals(draftUnp.path("status").asText())
                || !draftUnp.path("errors").isEmpty()
                || !draftUnp.path("warnings").isEmpty()
                || !draftUnp.path("questions").isEmpty()
                || draftUnp.path("notCheckable").size() != 6) {
            throw new IllegalStateException("Unexpected draft UNPARSEABLE smoke payload: " + draftUnp);
        }
        report.putObject("draftSmoke")
                .put("checkedStatus", draftChecked.path("status").asText())
                .put("checkedErrors", draftChecked.path("errors").size())
                .put("checkedWarnings", draftChecked.path("warnings").size())
                .put("checkedQuestions", draftChecked.path("questions").size())
                .put("unparseableStatus", draftUnp.path("status").asText())
                .put("unparseableNotCheckable", draftUnp.path("notCheckable").size());

        report.put("status", "PASS");
        System.out.println(json.writerWithDefaultPrettyPrinter().writeValueAsString(report));
    }

    private static void benchDraftVerifier(KnowledgeCorpus corpus, KnowledgeCorpus.Target target) throws Exception {
        var json = new ObjectMapper();
        var availableIds = corpus.available("listener", target).stream()
                .map(c -> c.text().id()).collect(java.util.stream.Collectors.toSet());
        var listenerCfg = new DraftVerifier.DraftConfig(
                List.of("ISSUE_ASSIGNED", "ISSUE_UPDATED"), List.of("ITX"), Boolean.TRUE,
                null, null, null, null, null, null, null);

        // Case 1: valid typical listener padded to exactly 50,000 UTF-16 code units (CHECKED)
        String baseListener = "import com.atlassian.jira.event.type.EventType\n"
                + "if (event.eventTypeId != EventType.ISSUE_ASSIGNED_ID) return\n"
                + "if (bundle.events.any { it.eventTypeId == EventType.ISSUE_CREATED_ID }) return\n"
                + "def msg = '";
        int pad1 = 50_000 - baseListener.length() - 1;
        String case1 = baseListener + "a".repeat(pad1) + "'";
        if (case1.length() != 50_000) throw new IllegalStateException("case1 len=" + case1.length());

        // Case 2: token-dense source with frequent matches padded to exactly 50,000 UTF-16 code units (CHECKED)
        StringBuilder sb2 = new StringBuilder();
        sb2.append("import com.adaptavist.hapi.jira.users.Users\n");
        sb2.append("import com.atlassian.jira.component.ComponentAccessor\n");
        sb2.append("get('/rest/api/2/issue/OPS-1')\n");
        sb2.append("Users.runAs('admin') { log.info('x') }\n");
        String chunk = "def f = 'customfield_10100'; def a = 1 + 2; ";
        while (sb2.length() + chunk.length() <= 50_000) sb2.append(chunk);
        while (sb2.length() < 50_000) sb2.append(' ');
        String case2 = sb2.toString();
        if (case2.length() != 50_000) throw new IllegalStateException("case2 len=" + case2.length());

        // Case 3: unclosed string at end of 50,000 limit (UNPARSEABLE) + paired closed input (CHECKED, not timed)
        String prefix3 = "import com.atlassian.jira.event.type.EventType\n"
                + "if (event.eventTypeId != EventType.ISSUE_ASSIGNED_ID) return\n"
                + "def s = '";
        String case3Unclosed = prefix3 + "b".repeat(50_000 - prefix3.length());
        String case3Paired = case3Unclosed.substring(0, 49_999) + "'";
        if (case3Unclosed.length() != 50_000 || case3Paired.length() != 50_000) {
            throw new IllegalStateException("case3 len mismatch");
        }

        List<String> expectedNc = List.of("NC_ACTOR", "NC_SCOPE", "NC_REPEAT", "NC_RECURSION", "NC_INDEX", "NC_EFFECTS");

        // Pre-warmup correctness checks (exact status + full typed findings: ruleId, nonblank message, exact fixCardId)
        var r1 = DraftVerifier.verify("listener", case1, listenerCfg, availableIds::contains);
        verifyExact("case1_typical_50k", r1, "CHECKED", List.of(), List.of(), List.of(), expectedNc);

        var r2 = DraftVerifier.verify("listener", case2, listenerCfg, availableIds::contains);
        List<ExpectedBenchFinding> expQ2 = new java.util.ArrayList<>();
        for (int i = 0; i < 100; i++) expQ2.add(new ExpectedBenchFinding("LITERAL_JIRA_ID", null));
        expQ2.add(new ExpectedBenchFinding("LITERAL_JIRA_ID_MORE", null));
        verifyExact("case2_dense_50k", r2, "CHECKED",
                List.of(new ExpectedBenchFinding("DOUBLE_FIRE_SUBSCRIPTION", null)),
                List.of(new ExpectedBenchFinding("CLOUD_REST_IN_DC", "pitfall.cloud-api-in-dc"),
                        new ExpectedBenchFinding("HARDCODED_ADMIN", null)),
                expQ2, expectedNc);

        var r3 = DraftVerifier.verify("listener", case3Unclosed, listenerCfg, availableIds::contains);
        verifyExact("case3_unclosed_50k", r3, "UNPARSEABLE", List.of(), List.of(), List.of(), expectedNc);

        var r3Paired = DraftVerifier.verify("listener", case3Paired, listenerCfg, availableIds::contains);
        verifyExact("case3_paired_50k", r3Paired, "CHECKED", List.of(), List.of(), List.of(), expectedNc);

        var report = json.createObjectNode();
        report.put("java", System.getProperty("java.runtime.version"))
                .put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"))
                .put("processors", Runtime.getRuntime().availableProcessors())
                .put("warmupRuns", 100)
                .put("measuredRuns", 200);
        var casesNode = report.putObject("cases");
        String[] names = {"typical_listener_50k", "token_dense_50k", "unclosed_string_50k"};
        String[] inputs = {case1, case2, case3Unclosed};
        boolean allPass = true;
        for (int c = 0; c < names.length; c++) {
            for (int w = 0; w < 100; w++) {
                DraftVerifier.verify("listener", inputs[c], listenerCfg, availableIds::contains);
            }
            long[] nanos = new long[200];
            for (int m = 0; m < 200; m++) {
                long t0 = System.nanoTime();
                DraftVerifier.verify("listener", inputs[c], listenerCfg, availableIds::contains);
                nanos[m] = System.nanoTime() - t0;
            }
            Arrays.sort(nanos);
            double p50Ms = nanos[99] / 1_000_000.0;
            double p95Ms = nanos[189] / 1_000_000.0;
            double maxMs = nanos[199] / 1_000_000.0;
            boolean ok = p95Ms < 5.0;
            if (!ok) allPass = false;
            casesNode.putObject(names[c])
                    .put("lengthUtf16", inputs[c].length())
                    .put("p50Ms", Math.round(p50Ms * 1000.0) / 1000.0)
                    .put("p95Ms", Math.round(p95Ms * 1000.0) / 1000.0)
                    .put("maxMs", Math.round(maxMs * 1000.0) / 1000.0)
                    .put("passUnder5ms", ok);
        }
        report.put("pairedInputVerified", true);
        report.put("status", allPass ? "PASS" : "FAIL");
        System.out.println(json.writerWithDefaultPrettyPrinter().writeValueAsString(report));
        if (!allPass) throw new IllegalStateException("AC5 benchmark exceeded 5ms p95 budget");
    }

    private record ExpectedBenchFinding(String ruleId, String fixCardId) { }

    private static void verifyExact(String label, DraftVerifier.Result actual, String status,
                                    List<ExpectedBenchFinding> errs, List<ExpectedBenchFinding> warns,
                                    List<ExpectedBenchFinding> qs, List<String> ncs) {
        if (!status.equals(actual.status())) {
            throw new IllegalStateException(label + " status mismatch: " + actual.status());
        }
        verifyFindingList(label + ".errors", actual.errors(), errs);
        verifyFindingList(label + ".warnings", actual.warnings(), warns);
        verifyFindingList(label + ".questions", actual.questions(), qs);
        List<ExpectedBenchFinding> expNc = ncs.stream().map(id -> new ExpectedBenchFinding(id, null)).toList();
        verifyFindingList(label + ".notCheckable", actual.notCheckable(), expNc);
    }

    private static void verifyFindingList(String label, List<DraftVerifier.Finding> actual,
                                          List<ExpectedBenchFinding> expected) {
        if (actual.size() != expected.size()) {
            throw new IllegalStateException(label + " size mismatch: expected " + expected.size() + ", got " + actual.size());
        }
        for (int i = 0; i < expected.size(); i++) {
            DraftVerifier.Finding a = actual.get(i);
            ExpectedBenchFinding e = expected.get(i);
            if (!e.ruleId().equals(a.ruleId())
                    || a.message() == null || a.message().isBlank()
                    || !java.util.Objects.equals(e.fixCardId(), a.fixCardId())) {
                throw new IllegalStateException(label + "[" + i + "] mismatch: expected=" + e + ", actual=" + a);
            }
        }
    }

    private static void measureSearch(KnowledgeTools tools, String version, KnowledgeCorpus.Target target) throws Exception {
        var json = new ObjectMapper();
        var request = json.createObjectNode().put("kind", "listener");
        request.putObject("target").put("jira", target.jira()).put("scriptRunner", target.scriptRunner());
        var search = tools.tools().get("search_scriptrunner_knowledge");
        for (int i = 0; i < 20; i++) search.call(request);
        long[] times = new long[100];
        for (int i = 0; i < times.length; i++) {
            long start = System.nanoTime();
            search.call(request);
            times[i] = System.nanoTime() - start;
        }
        Arrays.sort(times);
        System.out.println(json.createObjectNode().put("jira", target.jira()).put("scriptRunner", target.scriptRunner())
                .put("kbVersion", version).put("java", System.getProperty("java.runtime.version"))
                .put("os", System.getProperty("os.name")).put("p95Nanos", times[94]));
    }
}
