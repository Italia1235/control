package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import ru.rasulov.common.api.exception.InvalidRequestException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class KnowledgeCorpus {
    private static final String ROOT = "/llm/scriptrunner/kb/";
    static final List<String> KINDS = List.of("select", "listener", "post_function", "validator", "condition",
            "behaviour", "scheduled_job", "script_field", "jql_function", "mail_handler", "rest_endpoint", "fragment", "console");
    private static final Set<String> KIND_SET = Set.copyOf(KINDS);
    private static final Set<String> GROOVY = Set.of("recipe", "example");
    private static final Set<String> DEPENDENCIES = Set.of("recipe", "pitfall");
    private static final Set<String> DOCUMENTED_TYPES = Set.of("reference", "contract", "pitfall");
    private static final Set<String> STATUSES = Set.of("draft", "verified", "deprecated", "documented");
    static final Set<String> TYPES = Set.of("recipe", "pitfall", "contract", "example", "checklist", "reference");
    private static final Pattern DOCUMENTATION = Pattern.compile(
            "https://github\\.com/Adaptavist/scriptrunner-skills/blob/[0-9a-f]{40}/skills/"
                    + "scriptrunner-documentation/references/docs/data-center/(?:[a-z0-9-]+/)*[a-z0-9-]+\\.md");
    private static final Pattern JIRA_JAVADOC = Pattern.compile(
            "https://docs\\.atlassian\\.com/software/jira/docs/api/\\d+(?:\\.\\d+)+/com/atlassian/jira/"
                    + "(?:[a-z0-9_]+/)*[A-Za-z0-9_]+\\.html");
    private static final Pattern HTTP_URL = Pattern.compile("(?is).*https?://.*");

    public record Target(@JsonProperty("jira") String jira, @JsonProperty("scriptRunner") String scriptRunner) { }
    record Scope(String kind, Target target) { }
    public record Summary(@JsonProperty("id") String id, @JsonProperty("type") String type,
                          @JsonProperty("title") String title, @JsonProperty("summary") String summary) { }
    public record Text(@JsonProperty("id") String id, @JsonProperty("type") String type,
                       @JsonProperty("title") String title, @JsonProperty("summary") String summary,
                       @JsonProperty("revision") int revision, @JsonProperty("body") String body) {
        Summary summaryView() { return new Summary(id, type, title, summary); }
    }
    record Card(Text text, boolean critical, boolean verified, boolean documented, Set<String> kinds,
                Set<Scope> verifiedScopes, List<String> requires, List<String> supersedes, List<String> grounding) {
        boolean available(Scope scope) {
            return kinds.contains(scope.kind()) && (documented || (verified && verifiedScopes.contains(scope)));
        }
    }

    private final String version;
    private final Map<String, Card> cards;
    private final List<Target> targets;
    private final Map<String, List<Target>> kindTargets;
    private final Set<String> verifiedKinds;
    private final Map<Scope, List<Card>> available;

    static KnowledgeCorpus load() {
        Map<String, String> files = new TreeMap<>();
        for (String line : resource("index.txt").lines().toList()) {
            if (!line.matches("(?:contract|recipe|pitfall|example|checklist|reference)/[a-z][a-z0-9.-]+\\.md")) {
                throw invalid(line, "invalid index entry");
            }
            if (files.put(line, resource(line)) != null) throw invalid(line, "duplicate index entry");
        }
        if (files.isEmpty()) throw invalid("index.txt", "no cards");
        return new KnowledgeCorpus(files);
    }

    KnowledgeCorpus(Map<String, String> files) {
        Map<String, Card> loaded = new TreeMap<>();
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        Yaml yaml = new Yaml(new SafeConstructor(options));
        for (var entry : new TreeMap<>(files).entrySet()) {
            String path = entry.getKey();
            String source = entry.getValue().replace("\r\n", "\n");
            hash.update(path.getBytes(StandardCharsets.UTF_8));
            hash.update((byte) 0);
            hash.update(source.getBytes(StandardCharsets.UTF_8));
            hash.update((byte) 0);
            Card card = parse(yaml, path, source);
            if (loaded.put(card.text().id(), card) != null) throw invalid(path, "duplicate id");
        }
        version = HexFormat.of().formatHex(hash.digest());
        cards = Collections.unmodifiableMap(loaded);
        var all = new LinkedHashSet<Target>();
        var byKind = new LinkedHashMap<String, Set<Target>>();
        var verifiedContractKinds = new HashSet<String>();
        var documentedContractKinds = new HashSet<String>();
        for (String kind : KINDS) byKind.put(kind, new LinkedHashSet<>());
        var complete = new HashSet<String>();
        for (Card card : cards.values()) {
            validateLinks(card, new HashSet<>(), complete);
            if (card.verified()) {
                for (Scope scope : card.verifiedScopes()) {
                    all.add(scope.target());
                    byKind.get(scope.kind()).add(scope.target());
                    if (card.text().type().equals("contract")) verifiedContractKinds.add(scope.kind());
                }
            }
            if (card.documented() && card.text().type().equals("contract")) {
                documentedContractKinds.addAll(card.kinds());
            }
        }
        Comparator<Target> order = Comparator.comparing(Target::jira).thenComparing(Target::scriptRunner);
        targets = all.stream().sorted(order).toList();
        var allowedByKind = new LinkedHashMap<String, List<Target>>();
        var results = new LinkedHashMap<Scope, List<Card>>();
        var verifiedKinds = new HashSet<String>();
        for (String kind : KINDS) {
            Set<Target> specific = byKind.get(kind);
            if (verifiedContractKinds.contains(kind) && !documentedContractKinds.contains(kind)) {
                verifiedKinds.add(kind);
            }
            List<Target> allowed = !specific.isEmpty() && !documentedContractKinds.contains(kind)
                    ? specific.stream().sorted(order).toList()
                    : targets;
            allowedByKind.put(kind, allowed);
            if (allowed.isEmpty()) {
                checkBudget(new Scope(kind, new Target("", "")));
            }
            for (Target target : allowed) {
                Scope scope = new Scope(kind, target);
                results.put(scope, checkBudget(scope));
            }
        }
        kindTargets = Map.copyOf(allowedByKind);
        this.verifiedKinds = Set.copyOf(verifiedKinds);
        available = Map.copyOf(results);
    }

    private List<Card> checkBudget(Scope scope) {
        List<Card> matching = cards.values().stream().filter(card -> card.available(scope)).toList();
        int summaries = matching.stream().filter(card -> !card.critical() && !card.text().type().equals("contract"))
                .mapToInt(card -> card.text().summary().length()).sum();
        if (summaries > 8000) {
            throw invalid(scope.kind() + "@" + scope.target(), "catalog exceeds 8000 summary characters");
        }
        return matching;
    }

    private static String resource(String name) {
        try (InputStream stream = KnowledgeCorpus.class.getResourceAsStream(ROOT + name)) {
            if (stream == null) throw invalid(name, "missing corpus resource");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read ScriptRunner corpus resource " + name, e);
        }
    }

    private static Card parse(Yaml yaml, String path, String source) {
        if (source.length() > 6000 || !source.startsWith("---\n")) throw invalid(path, "invalid front matter or card length");
        int end = source.indexOf("\n---\n", 4);
        if (end < 0) throw invalid(path, "missing closing front matter delimiter");
        try {
            if (!(yaml.load(source.substring(4, end)) instanceof Map<?, ?> fields)) {
                throw invalid(path, "front matter must be a mapping");
            }
            String id = string(fields, "id");
            String type = string(fields, "type");
            String title = string(fields, "title");
            String summary = string(fields, "summary");
            String status = string(fields, "status");
            List<String> kindList = strings(fields, "kinds");
            Set<String> kinds = new LinkedHashSet<>(kindList);
            if (!TYPES.contains(type) || !path.equals(type + "/" + id + ".md") || !id.startsWith(type + ".")
                    || !STATUSES.contains(status) || kinds.isEmpty() || kinds.size() != kindList.size()
                    || !KIND_SET.containsAll(kinds)
                    || summary.length() > 300 || !(fields.get("revision") instanceof Integer revision) || revision <= 0) {
                throw invalid(path, "invalid id, type, status, kind, summary or revision");
            }
            boolean documented = status.equals("documented");
            if (type.equals("reference") && !documented) {
                throw invalid(path, "reference requires documented status exclusively");
            }
            if (documented && !DOCUMENTED_TYPES.contains(type)) {
                throw invalid(path, "documented status is allowed only for contract, reference and pitfall");
            }
            String body = source.substring(end + 5).strip();
            if (documented) {
                var sources = strings(fields, "sources");
                if (fields.containsKey("verifiedOn") || fields.containsKey("requires")
                        || sources.isEmpty() || !sources.stream().allMatch(
                                s -> DOCUMENTATION.matcher(s).matches() || JIRA_JAVADOC.matcher(s).matches())) {
                    throw invalid(path, "documented cards require pinned documentation, no verifiedOn and no dependencies");
                }
                if (HTTP_URL.matcher(body).matches()) {
                    throw invalid(path, "documented card body must not contain http(s) URLs");
                }
            }
            Object flag = fields.containsKey("critical") ? fields.get("critical") : Boolean.FALSE;
            if (!(flag instanceof Boolean critical) || (fields.containsKey("critical") && !type.equals("pitfall"))) {
                throw invalid(path, "invalid critical flag");
            }
            if (body.isEmpty() || (GROOVY.contains(type) && !body.contains("```groovy\n"))
                    || source.matches("(?s).*\\bcustomfield_\\d+\\b.*")) {
                throw invalid(path, "missing body/Groovy block or literal Jira field id");
            }
            Set<Scope> verifiedScopes = new LinkedHashSet<>();
            Object entries = fields.get("verifiedOn");
            if (entries instanceof List<?> list) {
                for (Object entry : list) {
                    if (!(entry instanceof Map<?, ?> check)) {
                        throw invalid(path, "invalid verifiedOn entry");
                    }
                    String verifiedKind = string(check, "kind");
                    if (!kinds.contains(verifiedKind)) {
                        throw invalid(path, "invalid verifiedOn entry");
                    }
                    LocalDate.parse(string(check, "date"));
                    string(check, "evidence");
                    Scope scope = new Scope(verifiedKind, new Target(string(check, "jira"), string(check, "scriptRunner")));
                    if (!verifiedScopes.add(scope)) {
                        throw invalid(path, "duplicate verifiedOn pair");
                    }
                }
            } else if (fields.containsKey("verifiedOn")) {
                throw invalid(path, "verifiedOn must be a list");
            }
            boolean verified = status.equals("verified");
            if (verified && (verifiedScopes.isEmpty() || strings(fields, "sources").isEmpty())) {
                throw invalid(path, "verified cards need evidence and sources");
            }
            return new Card(new Text(id, type, title, summary, revision, body), critical, verified, documented,
                    Set.copyOf(kinds), Set.copyOf(verifiedScopes),
                    strings(fields, "requires"), strings(fields, "supersedes"), strings(fields, "grounding"));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Invalid ScriptRunner knowledge card " + path + ": " + e.getMessage(), e);
        }
    }

    private static String string(Map<?, ?> fields, String name) {
        if (fields.get(name) instanceof String value && !value.isBlank()) return value;
        throw new IllegalArgumentException(name + " must be nonblank text");
    }

    private static List<String> strings(Map<?, ?> fields, String name) {
        if (!fields.containsKey(name)) return List.of();
        if (!(fields.get(name) instanceof List<?> items)) throw new IllegalArgumentException(name + " must be a list");
        List<String> result = new ArrayList<>(items.size());
        for (Object item : items) {
            if (!(item instanceof String value) || value.isBlank()) throw new IllegalArgumentException(name + " must contain nonblank text");
            result.add(value);
        }
        return List.copyOf(result);
    }

    private void validateLinks(Card card, Set<String> active, Set<String> complete) {
        String id = card.text().id();
        if (complete.contains(id)) return;
        if (!active.add(id)) throw invalid(id, "cycle in requires/supersedes");
        for (String dependency : card.requires()) {
            Card needed = cards.get(dependency);
            if (needed == null || !DEPENDENCIES.contains(needed.text().type())
                    || !needed.kinds().containsAll(card.kinds())
                    || (card.verified() && (!needed.verified() || !needed.verifiedScopes().containsAll(card.verifiedScopes())))) {
                throw invalid(id, "invalid dependency " + dependency);
            }
            validateLinks(needed, active, complete);
        }
        for (String predecessor : card.supersedes()) {
            Card previous = cards.get(predecessor);
            if (previous == null) throw invalid(id, "missing superseded card " + predecessor);
            validateLinks(previous, active, complete);
        }
        active.remove(id);
        complete.add(id);
    }

    private static IllegalStateException invalid(String id, String reason) {
        return new IllegalStateException(id + ": " + reason);
    }

    String version() { return version; }
    List<Target> targets() { return targets; }
    List<Target> targets(String kind) { return kindTargets.getOrDefault(kind, List.of()); }
    boolean hasVerifiedContract(String kind) { return verifiedKinds.contains(kind); }
    List<Card> available(String kind, Target target) { return available.getOrDefault(new Scope(kind, target), List.of()); }
    Iterable<Card> cards() { return cards.values(); }

    Card contract(String kind, Target target) {
        Scope scope = new Scope(kind, target);
        Card contract = null;
        for (Card card : available.getOrDefault(scope, List.of())) {
            if (!card.text().type().equals("contract")) continue;
            if (contract != null) throw contractUnavailable(scope);
            contract = card;
        }
        if (contract == null) throw contractUnavailable(scope);
        return contract;
    }

    private static InvalidRequestException contractUnavailable(Scope scope) {
        return new InvalidRequestException("CONTRACT_UNAVAILABLE: expected one contract for " + scope.kind() + " on " + scope.target());
    }

    List<Card> resolve(String kind, Target target, List<String> ids) {
        Scope scope = new Scope(kind, target);
        Map<String, String> refused = new LinkedHashMap<>();
        Set<Card> resolved = new LinkedHashSet<>();
        for (String id : ids) collect(scope, id, resolved, refused);
        if (!refused.isEmpty()) throw new InvalidRequestException("CARD_NOT_IN_CONTEXT: " + refused);
        return List.copyOf(resolved);
    }

    private void collect(Scope scope, String id, Set<Card> resolved, Map<String, String> refused) {
        Card card = cards.get(id);
        if (card == null) refused.put(id, "unknown id");
        else if (!available.containsKey(scope) || !card.available(scope)) {
            refused.put(id, "not available for " + scope.kind() + " on " + scope.target());
        } else if (resolved.add(card)) {
            for (String dependency : card.requires()) collect(scope, dependency, resolved, refused);
        }
    }
}
