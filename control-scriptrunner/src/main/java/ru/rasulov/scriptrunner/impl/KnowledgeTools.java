package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.util.BuildUtilsInfo;
import com.atlassian.plugin.Plugin;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.drafts.DraftArchive;
import ru.rasulov.common.impl.tools.ToolArguments;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.common.impl.tools.ToolProvider;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Named
public final class KnowledgeTools implements ToolProvider {
    private static final String PLUGIN_KEY = "com.onresolve.jira.groovy.groovyrunner";
    private static final Set<String> DEFAULT_TYPES = Set.of("recipe", "pitfall", "example", "checklist", "reference");
    private static final List<String> DRAFT_KINDS = KnowledgeCorpus.KINDS.stream().filter(k -> !k.equals("select")).toList();
    private static final Set<String> DRAFT_KIND_SET = Set.copyOf(DRAFT_KINDS);
    private static final Set<String> DRAFT_TOP_KEYS = Set.of("kind", "target", "kbVersion", "source", "config",
            "draftId", "taskSummary");
    private static final Set<String> TARGET_KEYS = Set.of("jira", "scriptRunner");
    private static final Set<String> POSITIONS = Set.of("before_save", "after_save");
    private static final Set<String> BEHAVIOUR_HOOKS = Set.of("initialiser", "field_change");
    private static final Map<String, Set<String>> CONFIG_KEYS_BY_KIND = Map.of(
            "listener", Set.of("events", "projects", "excludeCreate"),
            "post_function", Set.of("position"),
            "behaviour", Set.of("hooks", "controlledFields"),
            "script_field", Set.of("viewerDependent", "searcher"),
            "scheduled_job", Set.of("actor", "limit")
    );
    private static final int MAX_SOURCE_UTF16 = 50_000;
    private static final int MAX_CONFIG_TEXT_UTF16 = 256;
    private static final int MAX_CONFIG_ARRAY_ITEMS = 100;

    public record ScriptRunner(@JsonProperty("installed") boolean installed, @JsonProperty("enabled") boolean enabled,
                               @JsonProperty("version") String version) { }
    public record Instance(@JsonProperty("jira") String jira, @JsonProperty("scriptRunner") ScriptRunner scriptRunner) {
        KnowledgeCorpus.Target target() { return new KnowledgeCorpus.Target(jira, scriptRunner.version()); }
    }
    public record Context(@JsonProperty("kind") String kind, @JsonProperty("target") KnowledgeCorpus.Target target,
                          @JsonProperty("assurance") String assurance, @JsonProperty("kbVersion") String kbVersion,
                          @JsonProperty("instance") Instance instance, @JsonProperty("instanceMatch") String instanceMatch) { }
    public record Search(@JsonProperty("context") Context context, @JsonProperty("contract") KnowledgeCorpus.Text contract,
                         @JsonProperty("mandatory") List<KnowledgeCorpus.Text> mandatory,
                         @JsonProperty("catalog") List<KnowledgeCorpus.Summary> catalog) { }
    public record ContractRef(@JsonProperty("id") String id, @JsonProperty("revision") int revision) { }
    public record Get(@JsonProperty("context") Context context, @JsonProperty("contract") ContractRef contract,
                      @JsonProperty("cards") List<KnowledgeCorpus.Text> cards) { }
    public record CheckDraft(@JsonProperty("context") Context context,
                             @JsonProperty("status") String status,
                             @JsonProperty("errors") List<DraftVerifier.Finding> errors,
                             @JsonProperty("warnings") List<DraftVerifier.Finding> warnings,
                             @JsonProperty("questions") List<DraftVerifier.Finding> questions,
                             @JsonProperty("notCheckable") List<DraftVerifier.Finding> notCheckable) { }
    private record ResolvedContext(Context context, KnowledgeCorpus.Card contract) { }

    private final Supplier<Instance> instance;
    private final KnowledgeCorpus corpus;
    private final DraftArchive archive;

    @Inject
    public KnowledgeTools(@ComponentImport PluginAccessor plugins, @ComponentImport BuildUtilsInfo build,
                          DraftArchive archive) {
        this(() -> instance(plugins, build.getVersion()), KnowledgeCorpus.load(), archive);
    }

    KnowledgeTools(Supplier<Instance> instance, KnowledgeCorpus corpus, DraftArchive archive) {
        this.archive = archive;
        this.instance = instance;
        this.corpus = corpus;
    }

    private static Instance instance(PluginAccessor plugins, String jira) {
        Plugin plugin = plugins.getPlugin(PLUGIN_KEY);
        if (plugin == null) return new Instance(jira, new ScriptRunner(false, false, null));
        var information = plugin.getPluginInformation();
        return new Instance(jira, new ScriptRunner(true, plugins.isPluginEnabled(PLUGIN_KEY),
                information == null ? null : information.getVersion()));
    }

    @Override
    public Map<String, ToolCall> tools() {
        return Map.of(
                "search_scriptrunner_knowledge", this::search,
                "get_scriptrunner_knowledge", this::get,
                "check_scriptrunner_draft", this::checkDraft
        );
    }

    private Search search(JsonNode arguments) {
        ToolArguments.allowOnly(arguments, "kind", "target", "types");
        String kind = requireKind(arguments);
        ResolvedContext resolved = context(kind, arguments.get("target"));
        Set<String> types = arguments.has("types")
                ? new LinkedHashSet<>(strings(arguments.get("types"), "types", KnowledgeCorpus.TYPES.size()))
                : DEFAULT_TYPES;
        if (!KnowledgeCorpus.TYPES.containsAll(types)) {
            throw new InvalidRequestException("'types' takes only " + KnowledgeCorpus.TYPES + ".");
        }
        List<KnowledgeCorpus.Card> available = corpus.available(kind, resolved.context().target());
        List<KnowledgeCorpus.Text> mandatory = available.stream()
                .filter(KnowledgeCorpus.Card::critical).map(KnowledgeCorpus.Card::text).toList();
        List<KnowledgeCorpus.Summary> catalog = available.stream()
                .filter(card -> card != resolved.contract() && !card.critical() && types.contains(card.text().type()))
                .map(card -> card.text().summaryView()).toList();
        return new Search(resolved.context(), resolved.contract().text(), mandatory, catalog);
    }

    private Get get(JsonNode arguments) {
        ToolArguments.allowOnly(arguments, "kind", "target", "kbVersion", "ids");
        String kind = requireKind(arguments);
        JsonNode target = arguments.get("target");
        if (target == null || target.isNull()) throw new InvalidRequestException("'target' is required; copy it from search.");
        if (!corpus.version().equals(ToolArguments.text(arguments, "kbVersion"))) {
            throw new InvalidRequestException("KB_VERSION_CHANGED: repeat search before requesting full texts.");
        }
        ResolvedContext resolved = context(kind, target);
        KnowledgeCorpus.Text contract = resolved.contract().text();
        List<KnowledgeCorpus.Text> cards = corpus.resolve(kind, resolved.context().target(), strings(arguments.get("ids"), "ids", 5))
                .stream().map(KnowledgeCorpus.Card::text).toList();
        return new Get(resolved.context(), new ContractRef(contract.id(), contract.revision()), cards);
    }

    private CheckDraft checkDraft(JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) {
            throw new InvalidRequestException("INVALID_ARGUMENT: arguments must be a JSON object.");
        }
        for (Iterator<String> names = arguments.fieldNames(); names.hasNext(); ) {
            if (!DRAFT_TOP_KEYS.contains(names.next())) {
                throw new InvalidRequestException("INVALID_ARGUMENT: unknown property in arguments.");
            }
        }
        String kind = requireDraftKind(arguments);
        KnowledgeCorpus.Target requestedTarget = requireDraftTarget(arguments.get("target"));
        String kbVersion = requireNonBlankText(arguments.get("kbVersion"), "kbVersion");
        String source = requireDraftSource(arguments.get("source"));
        DraftVerifier.DraftConfig config = parseDraftConfig(kind, arguments.get("config"));
        if (arguments.has("draftId") && !requireNonBlankText(arguments.get("draftId"), "draftId")
                .matches("[A-Za-z0-9_-]{1,128}")) {
            throw new InvalidRequestException("INVALID_ARGUMENT: invalid draftId.");
        }
        if (arguments.has("taskSummary") && requireNonBlankText(arguments.get("taskSummary"), "taskSummary")
                .length() > 512) {
            throw new InvalidRequestException("INVALID_ARGUMENT: taskSummary exceeds 512 UTF-16 units.");
        }

        if (!corpus.version().equals(kbVersion)) {
            throw new InvalidRequestException("KB_VERSION_CHANGED: repeat search_scriptrunner_knowledge before checking draft.");
        }
        ResolvedContext resolved = resolveExplicitDraftContext(kind, requestedTarget);
        Set<String> availableIds = corpus.available(kind, resolved.context().target()).stream()
                .map(card -> card.text().id()).collect(Collectors.toSet());
        DraftVerifier.Result result = DraftVerifier.verify(kind, source, config, availableIds::contains);
        CheckDraft checked = new CheckDraft(resolved.context(), result.status(),
                result.errors(), result.warnings(), result.questions(), result.notCheckable());
        archive.record(arguments, checked);
        return checked;
    }

    private ResolvedContext resolveExplicitDraftContext(String kind, KnowledgeCorpus.Target requested) {
        Instance now = instance.get();
        List<KnowledgeCorpus.Target> targets = corpus.targets(kind);
        boolean verifiedKind = corpus.hasVerifiedContract(kind);
        KnowledgeCorpus.Target canonical = null;
        for (KnowledgeCorpus.Target allowed : targets) {
            if (allowed.equals(requested)) {
                canonical = allowed;
                break;
            }
        }
        if (canonical == null) {
            // Do not echo the rejected target input into the error message or logs.
            throw unavailable("VERSION_NOT_VERIFIED", kind, verifiedKind, targets, now, null);
        }
        KnowledgeCorpus.Card contract = corpus.contract(kind, canonical);
        String assurance = contract.verified() ? "VERIFIED_ON_PAIR" : "DOCUMENTED_ONLY";
        String match = !now.scriptRunner().installed() ? "NO_SCRIPTRUNNER" :
                now.target().equals(canonical) ? "MATCH" : "MISMATCH";
        return new ResolvedContext(new Context(kind, canonical, assurance, corpus.version(), now, match), contract);
    }

    private static String requireDraftKind(JsonNode arguments) {
        JsonNode node = arguments.get("kind");
        if (node == null || node.isNull() || !node.isTextual() || node.textValue().isBlank()) {
            throw new InvalidRequestException("INVALID_ARGUMENT: 'kind' must be a nonblank string.");
        }
        String kind = node.textValue();
        if (!DRAFT_KIND_SET.contains(kind)) {
            throw new InvalidRequestException("KIND_NOT_SUPPORTED: supportedKinds=" + DRAFT_KINDS + ".");
        }
        return kind;
    }

    private static KnowledgeCorpus.Target requireDraftTarget(JsonNode target) {
        if (target == null || target.isNull() || !target.isObject()) {
            throw new InvalidRequestException("INVALID_ARGUMENT: 'target' must be an object with jira and scriptRunner.");
        }
        for (Iterator<String> names = target.fieldNames(); names.hasNext(); ) {
            if (!TARGET_KEYS.contains(names.next())) {
                throw new InvalidRequestException("INVALID_ARGUMENT: unknown property in target.");
            }
        }
        String jira = requireNonBlankText(target.get("jira"), "target.jira");
        String sr = requireNonBlankText(target.get("scriptRunner"), "target.scriptRunner");
        return new KnowledgeCorpus.Target(jira, sr);
    }

    private static String requireDraftSource(JsonNode sourceNode) {
        if (sourceNode == null || sourceNode.isNull() || !sourceNode.isTextual()) {
            throw new InvalidRequestException("INVALID_ARGUMENT: 'source' must be a nonblank string.");
        }
        String source = sourceNode.textValue();
        if (source.isBlank() || source.length() > MAX_SOURCE_UTF16) {
            throw new InvalidRequestException("INVALID_ARGUMENT: 'source' length must be between 1 and "
                    + MAX_SOURCE_UTF16 + " UTF-16 code units and not blank.");
        }
        return source;
    }

    private static DraftVerifier.DraftConfig parseDraftConfig(String kind, JsonNode configNode) {
        if (configNode == null) {
            return DraftVerifier.DraftConfig.EMPTY;
        }
        if (configNode.isNull() || !configNode.isObject()) {
            throw new InvalidRequestException("INVALID_ARGUMENT: 'config' must be a JSON object when provided.");
        }
        Set<String> allowedKeys = CONFIG_KEYS_BY_KIND.getOrDefault(kind, Set.of());
        for (Iterator<String> names = configNode.fieldNames(); names.hasNext(); ) {
            if (!allowedKeys.contains(names.next())) {
                throw new InvalidRequestException("INVALID_ARGUMENT: unsupported property in 'config' for kind.");
            }
        }
        List<String> events = optionalUniqueStrings(configNode.get("events"), "config.events", null);
        List<String> projects = optionalUniqueStrings(configNode.get("projects"), "config.projects", null);
        Boolean excludeCreate = optionalStrictBoolean(configNode.get("excludeCreate"), "config.excludeCreate");
        String position = optionalConfigString(configNode.get("position"), "config.position", POSITIONS);
        List<String> hooks = optionalUniqueStrings(configNode.get("hooks"), "config.hooks", BEHAVIOUR_HOOKS);
        List<String> controlledFields = optionalUniqueStrings(configNode.get("controlledFields"), "config.controlledFields", null);
        Boolean viewerDependent = optionalStrictBoolean(configNode.get("viewerDependent"), "config.viewerDependent");
        String searcher = optionalConfigString(configNode.get("searcher"), "config.searcher", null);
        String actor = optionalConfigString(configNode.get("actor"), "config.actor", null);
        Integer limit = optionalStrictPositiveInt(configNode.get("limit"), "config.limit");
        return new DraftVerifier.DraftConfig(events, projects, excludeCreate, position, hooks, controlledFields,
                viewerDependent, searcher, actor, limit);
    }

    private static String requireNonBlankText(JsonNode node, String field) {
        if (node == null || node.isNull() || !node.isTextual() || node.textValue().isBlank()) {
            throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' must be a nonblank string.");
        }
        return node.textValue();
    }

    private static String optionalConfigString(JsonNode node, String field, Set<String> allowedEnum) {
        if (node == null) return null;
        if (node.isNull() || !node.isTextual()) {
            throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' must be a nonblank string.");
        }
        String value = node.textValue();
        if (value.isBlank() || value.length() > MAX_CONFIG_TEXT_UTF16) {
            throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' must be 1.."
                    + MAX_CONFIG_TEXT_UTF16 + " UTF-16 code units and not blank.");
        }
        if (allowedEnum != null && !allowedEnum.contains(value)) {
            throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' has an unsupported enum value.");
        }
        return value;
    }

    private static List<String> optionalUniqueStrings(JsonNode node, String field, Set<String> allowedEnum) {
        if (node == null) return null;
        if (node.isNull() || !node.isArray() || node.size() > MAX_CONFIG_ARRAY_ITEMS) {
            throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' must be an array of at most "
                    + MAX_CONFIG_ARRAY_ITEMS + " unique strings.");
        }
        List<String> result = new ArrayList<>(node.size());
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (item == null || item.isNull() || !item.isTextual()) {
                throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' elements must be nonblank strings.");
            }
            String value = item.textValue();
            if (value.isBlank() || value.length() > MAX_CONFIG_TEXT_UTF16) {
                throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' element length must be 1.."
                        + MAX_CONFIG_TEXT_UTF16 + " UTF-16 code units and not blank.");
            }
            if (allowedEnum != null && !allowedEnum.contains(value)) {
                throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' contains an unsupported enum value.");
            }
            if (!seen.add(value)) {
                throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' must contain unique values.");
            }
            result.add(value);
        }
        return List.copyOf(result);
    }

    private static Boolean optionalStrictBoolean(JsonNode node, String field) {
        if (node == null) return null;
        if (node.isNull() || !node.isBoolean()) {
            throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' must be a boolean.");
        }
        return node.booleanValue();
    }

    private static Integer optionalStrictPositiveInt(JsonNode node, String field) {
        if (node == null) return null;
        if (node.isNull() || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' must be an integer in 1..2147483647.");
        }
        int val = node.intValue();
        if (val < 1) {
            throw new InvalidRequestException("INVALID_ARGUMENT: '" + field + "' must be an integer in 1..2147483647.");
        }
        return val;
    }

    private ResolvedContext context(String kind, JsonNode target) {
        Instance now = instance.get();
        List<KnowledgeCorpus.Target> targets = corpus.targets(kind);
        boolean verifiedKind = corpus.hasVerifiedContract(kind);
        KnowledgeCorpus.Target requested;
        if (target == null) {
            if (!now.scriptRunner().installed()) throw unavailable("SCRIPTRUNNER_ABSENT", kind, verifiedKind, targets, now, null);
            requested = now.target();
            if (!targets.contains(requested) && !targets.isEmpty()) {
                requested = targets.stream().filter(pair -> pair.jira().equals(now.jira()))
                        .findFirst().orElse(targets.get(0));
            }
        } else {
            if (!target.isObject()) throw new InvalidRequestException("'target' must be an object with jira and scriptRunner.");
            ToolArguments.allowOnly(target, "jira", "scriptRunner");
            requested = new KnowledgeCorpus.Target(ToolArguments.text(target, "jira"), ToolArguments.text(target, "scriptRunner"));
        }
        if (!targets.contains(requested)) {
            throw unavailable("VERSION_NOT_VERIFIED", kind, verifiedKind, targets, now, target == null ? null : requested);
        }
        KnowledgeCorpus.Card contract = corpus.contract(kind, requested);
        String assurance = contract.verified() ? "VERIFIED_ON_PAIR" : "DOCUMENTED_ONLY";
        String match = !now.scriptRunner().installed() ? "NO_SCRIPTRUNNER" :
                now.target().equals(requested) ? "MATCH" : "MISMATCH";
        return new ResolvedContext(new Context(kind, requested, assurance, corpus.version(), now, match), contract);
    }

    private static InvalidRequestException unavailable(String code, String kind, boolean verifiedKind,
                                                       List<KnowledgeCorpus.Target> targets,
                                                       Instance now, KnowledgeCorpus.Target requested) {
        String installed = !now.scriptRunner().installed() ? "not installed"
                : now.scriptRunner().version() == null ? "unknown version" : now.scriptRunner().version();
        String pairs = targets.stream().map(KnowledgeTools::pair).collect(Collectors.joining(", "));
        String prefix = code + ": instance: Jira " + now.jira() + " / ScriptRunner " + installed;
        if (verifiedKind) {
            return new InvalidRequestException(prefix
                    + (requested == null ? "" : "; unverified target: " + pair(requested))
                    + "; verified targets for " + kind + ": " + pairs
                    + ". For a draft for another pair, pass that verified target explicitly; do not assume local compatibility.");
        }
        return new InvalidRequestException(prefix
                + (requested == null ? "" : "; unavailable target: " + pair(requested))
                + "; baseline targets for " + kind + " (DOCUMENTED_ONLY, not runtime-verified): " + pairs
                + ". For a draft, pass an available baseline target explicitly; documentation is not runtime verification and does not prove local compatibility.");
    }

    private static String pair(KnowledgeCorpus.Target target) {
        return "Jira " + target.jira() + " / ScriptRunner " + target.scriptRunner();
    }

    private static String requireKind(JsonNode arguments) {
        String kind = ToolArguments.text(arguments, "kind");
        if (kind.isBlank()) {
            throw new InvalidRequestException("'kind' must be a nonblank string.");
        }
        if (!KnowledgeCorpus.KINDS.contains(kind)) {
            throw new InvalidRequestException("KIND_NOT_SUPPORTED: supportedKinds=" + KnowledgeCorpus.KINDS + ".");
        }
        return kind;
    }

    private static List<String> strings(JsonNode value, String name, int maximum) {
        if (value == null || !value.isArray() || value.isEmpty() || value.size() > maximum) {
            throw new InvalidRequestException("'" + name + "' must contain 1 to " + maximum + " text values.");
        }
        List<String> result = new ArrayList<>(value.size());
        for (JsonNode item : value) {
            if (!item.isTextual() || item.textValue().isBlank()) {
                throw new InvalidRequestException("'" + name + "' must contain nonblank text values.");
            }
            result.add(item.textValue());
        }
        return result;
    }
}
