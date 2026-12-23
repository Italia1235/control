package ru.rasulov.scriptrunner.impl;

import ru.rasulov.scriptrunner.impl.BehaviourSource.Configuration;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Field;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Inventory;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Mapping;
import ru.rasulov.scriptrunner.impl.BehaviourSource.MappingKind;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ProjectPair;
import ru.rasulov.scriptrunner.impl.BehaviourTools.Query;

import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Selection and potential overlaps within a single inventory, independent of pagination. */
final class BehaviourSnapshot {
    private static final String ANY = "*";
    private static final int MAX_OVERLAP_IDS = 10;

    record Overlap(int count, List<String> ids) {
        private static final Overlap NONE = new Overlap(0, List.of());
    }

    static final class WorkCounts {
        long indexedEntries;
        long visitedScopePostings;
        long copiedScopeIds;
    }

    private final Query query;
    private final List<Configuration> selected;
    private final WorkCounts work;
    private OverlapIndex overlapIndex;

    BehaviourSnapshot(Inventory inventory, Query query) {
        this(inventory, query, null);
    }

    BehaviourSnapshot(Inventory inventory, Query query, WorkCounts work) {
        this.query = query;
        this.work = work;
        selected = inventory.configurations().stream()
                .filter(this::matches)
                .sorted(Comparator.comparing(Configuration::id))
                .toList();
    }

    List<Configuration> selected() {
        return selected;
    }

    private boolean matches(Configuration config) {
        if (query.field() != null && config.fields().stream().noneMatch(field -> query.field().equals(field.id()))) {
            return false;
        }
        return (query.projectId() == null && query.issueType() == null)
                || config.mappings().stream().anyMatch(mapping -> matchesProjectMapping(mapping, query));
    }

    static boolean matchesProjectMapping(Mapping mapping, Query query) {
        return mapping.kind() == MappingKind.PROJECT
                && covers(mapping.scopeId(), query.projectId()) && covers(mapping.typeId(), query.issueType());
    }

    private static boolean covers(String scope, String filter) {
        return filter == null || scope.equals(filter) || ANY.equals(scope);
    }

    Overlap overlaps(Configuration config) {
        if (config.disabled() || config.fields().isEmpty()) return Overlap.NONE;
        ScopeMatches matches = null;
        for (Mapping mapping : config.mappings()) {
            if (!matchesProjectMapping(mapping, query)) continue;
            if (matches == null) {
                if (overlapIndex == null) overlapIndex = new OverlapIndex();
                matches = new ScopeMatches();
            }
            if (ANY.equals(mapping.scopeId()) && ANY.equals(mapping.typeId())) {
                // All eligible project mappings intersect; no other mapping can add a match.
                overlapIndex.byProject.values().forEach(matches::addPosting);
                break;
            }
            matches.add(mapping);
        }
        if (matches == null) return Overlap.NONE;
        Set<String> ids = matches.ids;
        ids.remove(config.id());
        if (query.field() == null && !ids.isEmpty()) ids = matchingFields(config.fields(), ids);
        return ids.isEmpty() ? Overlap.NONE : new Overlap(ids.size(), ids.stream().sorted().limit(MAX_OVERLAP_IDS).toList());
    }

    private Set<String> matchingFields(List<Field> fields, Set<String> scopeIds) {
        Set<String> matches = new HashSet<>();
        for (Field field : fields) {
            Set<String> fieldIds = overlapIndex.byField.get(field.id());
            if (fieldIds.size() <= scopeIds.size()) {
                for (String id : fieldIds) if (scopeIds.contains(id)) matches.add(id);
            } else {
                for (String id : scopeIds) if (fieldIds.contains(id)) matches.add(id);
            }
            if (matches.size() == scopeIds.size()) break;
        }
        return matches;
    }

    private final class OverlapIndex {
        private final Map<String, Set<String>> byField = new HashMap<>();
        private final Map<String, Map<String, Set<String>>> byPair = new HashMap<>();
        private final Map<String, Set<String>> byProject = new HashMap<>();
        private final Map<String, Set<String>> byType = new HashMap<>();

        private OverlapIndex() {
            // Fields and scopes join by Behaviour ID; never index their Cartesian product.
            // Both sides must cover the query in each constrained coordinate.
            for (Configuration config : selected) {
                if (config.disabled() || config.fields().isEmpty()) continue;
                boolean mapped = false;
                for (Mapping mapping : config.mappings()) {
                    if (!matchesProjectMapping(mapping, query)) continue;
                    String project = mapping.scopeId();
                    String type = mapping.typeId();
                    index(byPair.computeIfAbsent(project, ignored -> new HashMap<>()), type, config.id());
                    index(byProject, project, config.id());
                    index(byType, type, config.id());
                    mapped = true;
                }
                // With a field filter, selection already guarantees a common field.
                if (mapped && query.field() == null) {
                    for (Field field : config.fields()) index(byField, field.id(), config.id());
                }
            }
        }

        private void index(Map<String, Set<String>> postings, String key, String id) {
            if (work != null) work.indexedEntries++;
            postings.computeIfAbsent(key, ignored -> new HashSet<>()).add(id);
        }
    }

    private final class ScopeMatches {
        private final Set<String> ids = new HashSet<>();
        // Many mappings can request the same wildcard posting. Visit each by identity, not contents.
        private final Set<Set<String>> visited = Collections.newSetFromMap(new IdentityHashMap<>());

        private void add(Mapping mapping) {
            String project = mapping.scopeId();
            String type = mapping.typeId();
            if (ANY.equals(project)) {
                addPosting(overlapIndex.byType.get(type));
                addPosting(overlapIndex.byType.get(ANY));
            } else if (ANY.equals(type)) {
                addPosting(overlapIndex.byProject.get(project));
                addPosting(overlapIndex.byProject.get(ANY));
            } else {
                addPairs(overlapIndex.byPair.get(project), type);
                addPairs(overlapIndex.byPair.get(ANY), type);
            }
        }

        private void addPairs(Map<String, Set<String>> pairs, String type) {
            if (pairs == null) return;
            addPosting(pairs.get(type));
            addPosting(pairs.get(ANY));
        }

        private void addPosting(Set<String> posting) {
            if (posting == null || !visited.add(posting)) return;
            if (work != null) {
                work.visitedScopePostings++;
                work.copiedScopeIds += posting.size();
            }
            ids.addAll(posting);
        }
    }

    record ProjectOverlap(Configuration configuration, List<ProjectPair> overlappingPairs) { }

    /**
     * Finds all active configurations whose project mappings (including wildcards) overlap any requested
     * concrete (projectId, issueTypeId) pair, recording the exact matching requested pairs during indexed
     * lookup without capping the number of returned neighbours or rescanning neighbour mappings.
     */
    static List<ProjectOverlap> activeOverlappingProjectMatches(
            Inventory inventory, Collection<ProjectPair> pairs, String excludeId) {
        return activeOverlappingProjectMatches(inventory, pairs, excludeId, null);
    }

    static List<ProjectOverlap> activeOverlappingProjectMatches(
            Inventory inventory, Collection<ProjectPair> pairs, String excludeId, WorkCounts work) {
        if (inventory == null || pairs == null || pairs.isEmpty()) return List.of();
        Map<String, Configuration> byId = new HashMap<>();
        Map<String, Map<String, Set<String>>> byPair = new HashMap<>();
        for (Configuration config : inventory.configurations()) {
            if (config.disabled() || config.id().equals(excludeId)) continue;
            boolean mapped = false;
            for (Mapping mapping : config.mappings()) {
                if (mapping.kind() != MappingKind.PROJECT) continue;
                if (work != null) work.indexedEntries++;
                byPair.computeIfAbsent(mapping.scopeId(), ignored -> new HashMap<>())
                        .computeIfAbsent(mapping.typeId(), ignored -> new HashSet<>())
                        .add(config.id());
                mapped = true;
            }
            if (mapped) byId.put(config.id(), config);
        }
        if (byId.isEmpty()) return List.of();
        Map<String, LinkedHashSet<ProjectPair>> matchedPairsById = new HashMap<>();
        Map<String, Set<String>> anyProject = byPair.get(ANY);
        for (ProjectPair pair : pairs) {
            recordPairMatches(byPair.get(pair.projectId()), pair, matchedPairsById, work);
            recordPairMatches(anyProject, pair, matchedPairsById, work);
        }
        return matchedPairsById.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> new ProjectOverlap(byId.get(entry.getKey()), List.copyOf(entry.getValue())))
                .toList();
    }

    private static void recordPairMatches(
            Map<String, Set<String>> byType,
            ProjectPair pair,
            Map<String, LinkedHashSet<ProjectPair>> matchedPairsById,
            WorkCounts work) {
        if (byType == null) return;
        recordPosting(byType.get(pair.issueTypeId()), pair, matchedPairsById, work);
        recordPosting(byType.get(ANY), pair, matchedPairsById, work);
    }

    private static void recordPosting(
            Set<String> posting,
            ProjectPair pair,
            Map<String, LinkedHashSet<ProjectPair>> matchedPairsById,
            WorkCounts work) {
        if (posting == null) return;
        for (String id : posting) {
            if (work != null) work.visitedScopePostings++;
            matchedPairsById.computeIfAbsent(id, ignored -> new LinkedHashSet<>()).add(pair);
        }
    }
}
