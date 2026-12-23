package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.Test;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Configuration;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Field;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Inventory;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Mapping;
import ru.rasulov.scriptrunner.impl.BehaviourSource.MappingKind;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ProjectPair;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Script;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ScriptKind;
import ru.rasulov.scriptrunner.impl.BehaviourTools.Query;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.Assert.*;
import static org.mockito.Mockito.verify;
import static ru.rasulov.scriptrunner.impl.BehaviourFixture.*;

public class BehaviourSnapshotTest {
    @Test
    public void ac2_filtersRequireTheSameProjectMappingAndKeepTheFullScope() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        f.add(behaviour("a-cross", field("summary")))
                .add(behaviour("b-child", field("customfield_42")))
                .add(behaviour("c-top", field("summary")))
                .add(behaviour("d-type-global", field("summary")))
                .add(behaviour("e-global", field("customfield_42")))
                .add(behaviour("f-portal", field("summary")))
                .add(behaviour("g-in-text", new FieldState("summary", false, false, false, List.of(), List.of(),
                        new ScriptConfiguration("getFieldById('customfield_42')", null, false), null, null)))
                .project(10, "c-top", new IssueType(1L, "a-cross"), new IssueType(2L, "b-child"))
                .project(20, null, new IssueType(2L, "a-cross"))
                .project(-1, null, new IssueType(2L, "d-type-global"), new IssueType(-1L, "e-global"))
                .portal(10, null, new RequestType(2L, "f-portal"));
        record Filter(String query, List<String> expected) { }
        List<Filter> cases = List.of(
                new Filter("{\"project\":\" nDa \"}", List.of("a-cross", "b-child", "c-top", "d-type-global", "e-global")),
                new Filter("{\"issueType\":\" 2 \"}", List.of("a-cross", "b-child", "c-top", "d-type-global", "e-global")),
                new Filter("{\"project\":\"NDA\",\"issueType\":\"2\"}", List.of("b-child", "c-top", "d-type-global", "e-global")),
                new Filter("{\"field\":\" customfield_42 \"}", List.of("b-child", "e-global")),
                new Filter("{\"project\":\"NDA\",\"issueType\":\"2\",\"field\":\"summary\"}", List.of("c-top", "d-type-global")),
                new Filter("{\"project\":\"OPS\",\"issueType\":\"1\"}", List.of("e-global")),
                new Filter("{\"issueType\":\"999\"}", List.of("c-top", "e-global")),
                new Filter("{\"field\":\"customfield_999\"}", List.of()));
        for (Filter test : cases) {
            JsonNode page = f.page(test.query());
            assertEquals(test.query(), test.expected(), ids(page));
            assertEquals(test.query(), test.expected().size(), page.path("total").intValue());
        }
        verify(f.projects).getProjectObjByKeyIgnoreCase("nDa");

        JsonNode cross = f.page("{\"project\":\"NDA\",\"issueType\":\"1\"}").at("/behaviours/0");
        assertEquals("a-cross", cross.path("id").textValue());
        assertEquals(JSON.getNodeFactory().booleanNode(true), cross.path("shared"));
        assertEquals(Set.of("PROJECT:10:1", "PROJECT:20:2"), scopes(cross));
        JsonNode global = f.page("{\"project\":\"OPS\",\"issueType\":\"1\"}").at("/behaviours/0");
        assertEquals(JSON.getNodeFactory().booleanNode(true), global.path("shared"));
        assertEquals(Set.of("PROJECT:*:*"), scopes(global));
    }

    @Test
    public void ac3_overlapsUseTheWholeSnapshotAndTheRequestedContext() throws Exception {
        BehaviourFixture f = new BehaviourFixture();
        f.add(behaviour("a-target", field("summary"), field("description")))
                .add(behaviour("b-wild", field("summary")))
                .add(behaviour("c-other-context", field("summary")))
                .add(behaviour("d-other-field", field("description")))
                .add(behaviour("portal-only", field("summary")))
                .add(behaviour("different-type-and-project", field("summary")))
                .add(behaviour("different-field", field("environment")))
                .add(behaviour("unbound", field("summary")))
                .add(new BehaviourEditState("disabled", "Disabled", true, null, List.of(field("summary"))))
                .project(10, "b-wild", new IssueType(1L, "a-target"), new IssueType(1L, "disabled"),
                        new IssueType(1L, "d-other-field"), new IssueType(1L, "different-field"))
                .project(10, null, new IssueType(-1L, "b-wild"))
                .project(20, null, new IssueType(2L, "a-target"), new IssueType(2L, "c-other-context"),
                        new IssueType(1L, "different-type-and-project"))
                .portal(10, null, new RequestType(1L, "portal-only"));
        for (int i = 11; i >= 0; i--) {
            String id = String.format(Locale.ROOT, "n%02d", i);
            f.add(behaviour(id, field("summary"))).project(-1, null, new IssueType(1L, id));
        }

        JsonNode page = f.page("{\"limit\":1}");
        assertEquals(List.of("a-target"), ids(page));
        assertEquals(1, page.path("nextOffset").intValue());
        assertOverlap(page.at("/behaviours/0"), 15, "b-wild", "c-other-context", "d-other-field",
                "n00", "n01", "n02", "n03", "n04", "n05", "n06");
        JsonNode filtered = f.page("{\"project\":\"NDA\",\"issueType\":\"1\",\"field\":\"summary\",\"limit\":1}");
        assertEquals(List.of("a-target"), ids(filtered));
        assertOverlap(filtered.at("/behaviours/0"), 13, "b-wild", "n00", "n01", "n02", "n03", "n04", "n05", "n06", "n07", "n08");
        for (JsonNode record : f.page("{\"limit\":50}").path("behaviours")) {
            if (Set.of("disabled", "unbound", "portal-only").contains(record.path("id").textValue())) {
                assertOverlap(record, 0);
            }
            if ("b-wild".equals(record.path("id").textValue())) {
                assertEquals("top level and child spell the same mapping", Set.of("PROJECT:10:*"), scopes(record));
            }
        }
    }

    @Test
    public void ac3_indexesFieldsAndMappingsWithoutMultiplyingThem() {
        List<Field> fields = new ArrayList<>();
        fields.add(snapshotField("summary"));
        for (int i = 1; i < 96; i++) fields.add(snapshotField("customfield_" + i));
        List<Mapping> mappings = new ArrayList<>();
        for (int project = 192; project >= 1; project--) mappings.add(projectMapping(Integer.toString(project), "1"));

        Field summary = fields.get(0);
        Mapping common = projectMapping("1", "1");
        List<Configuration> rules = new ArrayList<>();
        rules.add(config("a-target", List.of(common), List.of(summary)));
        rules.add(config(neighbourId(0), mappings, fields));
        for (int i = 1; i < 12; i++) rules.add(config(neighbourId(i), List.of(common), List.of(summary)));

        var work = new BehaviourSnapshot.WorkCounts();
        assertFirstOverlap(rules, work, 12);
        // Each mapping can contribute to the exact, by-project and by-type postings.
        long maxEntries = fields.size() + 12L + 3L * (mappings.size() + 12L);
        assertTrue("Indexed " + work.indexedEntries + " entries for " + maxEntries + " available postings",
                work.indexedEntries <= maxEntries);
    }

    @Test
    public void ac3_copiesSharedWildcardPostingIdsLinearly() {
        long small = wildcardCopiedIds(52);
        long large = wildcardCopiedIds(104);
        assertTrue("Expected positive copied-ID counts, got " + small + " and " + large,
                small > 0 && large > 0);
        assertTrue("Doubling the input changed copied IDs from " + small + " to " + large,
                large < 3 * small);
    }

    private static long wildcardCopiedIds(int size) {
        Field summary = snapshotField("summary");
        List<Mapping> targetMappings = new ArrayList<>();
        List<Configuration> rules = new ArrayList<>();
        for (int i = size - 1; i >= 0; i--) {
            String id = Integer.toString(i + 1);
            targetMappings.add(projectMapping(id, "*"));
            rules.add(config(neighbourId(i), List.of(projectMapping("*", id)), List.of(summary)));
        }
        rules.add(config("a-target", targetMappings, List.of(summary)));

        var work = new BehaviourSnapshot.WorkCounts();
        assertFirstOverlap(rules, work, size);
        return work.copiedScopeIds;
    }

    private static void assertFirstOverlap(List<Configuration> rules, BehaviourSnapshot.WorkCounts work, int count) {
        var query = new Query(null, null, null, 0, 1, false);
        var snapshot = new BehaviourSnapshot(new Inventory("9.46.0", true, rules), query, work);
        Configuration target = snapshot.selected().get(query.offset());
        assertEquals("a-target", target.id());
        assertEquals(new BehaviourSnapshot.Overlap(count,
                List.of("b000", "b001", "b002", "b003", "b004", "b005", "b006", "b007", "b008", "b009")),
                snapshot.overlaps(target));
    }

    private static Configuration config(String id, List<Mapping> mappings, List<Field> fields) {
        return new Configuration(id, id, false, mappings, fields, new Script(ScriptKind.NONE, null));
    }

    private static Field snapshotField(String id) {
        return new Field(id, false, false, false, List.of(), List.of(), new Script(ScriptKind.NONE, null));
    }

    private static Mapping projectMapping(String project, String type) {
        return new Mapping(MappingKind.PROJECT, project, type);
    }

    private static String neighbourId(int index) {
        return String.format(Locale.ROOT, "b%03d", index);
    }

    @Test
    public void ac5_walks105RulesWithExactlyTwoBulkReadsPerRequest() throws Exception {
        BehaviourFixture f = new BehaviourFixture().add(behaviour("b104", field("summary")));
        assertEquals(List.of("b104"), ids(bulkPage(f, 0, 1, 1)));
        for (int i = 103; i >= 0; i--) {
            f.add(behaviour(String.format(Locale.ROOT, "b%03d", i), field("summary")));
        }
        assertEquals(List.of("b000"), ids(bulkPage(f, 0, 1, 105)));
        List<String> read = new ArrayList<>();
        int offset = 0;
        for (int pageNumber = 0; pageNumber < 3; pageNumber++) {
            JsonNode page = bulkPage(f, offset, 50, 105);
            List<String> batch = ids(page);
            assertEquals(pageNumber == 2 ? 5 : 50, batch.size());
            read.addAll(batch);
            offset += batch.size();
            assertEquals(pageNumber == 2 ? JSON.getNodeFactory().nullNode() : JSON.getNodeFactory().numberNode(offset),
                    page.path("nextOffset"));
        }
        List<String> expected = f.configurations.keySet().stream().sorted().toList();
        assertEquals(expected, read);
        assertEquals(List.of(), ids(bulkPage(f, Integer.MAX_VALUE, 50, 105)));
    }

    private static JsonNode bulkPage(BehaviourFixture f, int offset, int limit, int total) throws Exception {
        int configs = f.configReads;
        int mappings = f.mappingReads;
        JsonNode page = f.page("{\"offset\":" + offset + ",\"limit\":" + limit + "}");
        assertEquals(total, page.path("total").intValue());
        assertEquals(JSON.getNodeFactory().numberNode(offset), page.path("offset"));
        assertEquals(JSON.getNodeFactory().numberNode(limit), page.path("limit"));
        assertEquals(configs + 1, f.configReads);
        assertEquals(mappings + 1, f.mappingReads);
        assertEquals(0, f.pointReads);
        return page;
    }

    @Test
    public void r10_activeOverlappingProjectMatchesIndexesPairsWithoutRescanningDenseNeighbours() {
        Field summary = snapshotField("summary");
        List<ProjectPair> requested = new ArrayList<>();
        for (int p = 10; p <= 19; p++) {
            for (int t = 1; t <= 5; t++) {
                requested.add(new ProjectPair(Integer.toString(p), Integer.toString(t)));
            }
        }
        // Dense neighbour with 200 unrelated mappings + exact (10,1) + project wildcard (10,*) -> overlaps all 5 pairs of project 10, deduped
        List<Mapping> denseMappings = new ArrayList<>();
        for (int i = 100; i < 300; i++) {
            denseMappings.add(projectMapping(Integer.toString(i), "1"));
        }
        denseMappings.add(projectMapping("10", "1"));
        denseMappings.add(projectMapping("10", "*"));

        Configuration dense = config("n-dense", denseMappings, List.of(summary));
        Configuration typeWild = config("n-type-wild", List.of(projectMapping("*", "2")), List.of(summary));
        Configuration global = config("n-global", List.of(projectMapping("*", "*")), List.of(summary));
        Configuration portalOnly = config("n-portal",
                List.of(new Mapping(MappingKind.SERVICE_DESK, "10", "1")), List.of(summary));
        Configuration disabled = new Configuration("n-disabled", "n-disabled", true,
                List.of(projectMapping("10", "1")), List.of(summary), new Script(ScriptKind.NONE, null));
        Configuration excluded = config("self-id", List.of(projectMapping("*", "*")), List.of(summary));

        Inventory inv = new Inventory("9.46.0", true,
                List.of(dense, typeWild, global, portalOnly, disabled, excluded));
        var work = new BehaviourSnapshot.WorkCounts();
        List<BehaviourSnapshot.ProjectOverlap> matches =
                BehaviourSnapshot.activeOverlappingProjectMatches(inv, requested, "self-id", work);

        assertEquals(List.of("n-dense", "n-global", "n-type-wild"),
                matches.stream().map(o -> o.configuration().id()).toList());

        // n-dense: all 5 pairs of project 10, deduplicated (even though (10,1) matched both (10,1) and (10,*))
        List<ProjectPair> expectedDense = List.of(
                new ProjectPair("10", "1"), new ProjectPair("10", "2"), new ProjectPair("10", "3"),
                new ProjectPair("10", "4"), new ProjectPair("10", "5"));
        assertEquals(expectedDense, matches.get(0).overlappingPairs());

        // n-global: all 50 requested pairs in exact requested order
        assertEquals(requested, matches.get(1).overlappingPairs());

        // n-type-wild: the 10 requested pairs with issueType=2
        List<ProjectPair> expectedType2 = requested.stream().filter(p -> "2".equals(p.issueTypeId())).toList();
        assertEquals(expectedType2, matches.get(2).overlappingPairs());

        // Work check: indexing visits 202 + 1 + 1 = 204 project mappings once;
        // lookup visits only the matching bucket hits: 6 (n-dense: 1 exact + 5 wildcard) + 50 (n-global) + 10 (n-type-wild) = 66,
        // completely independent of n-dense's 200 non-matching mappings (never 50 * 202 = 10,100!).
        assertEquals(204L, work.indexedEntries);
        assertEquals(66L, work.visitedScopePostings);
    }

    private static void assertOverlap(JsonNode entry, int expectedCount, String... ids) {
        assertEquals(entry.toString(), JSON.getNodeFactory().numberNode(expectedCount), entry.path("overlapCount"));
        assertEquals(JSON.valueToTree(List.of(ids)), entry.path("overlapIds"));
    }

    static Set<String> scopes(JsonNode entry) {
        JsonNode mappings = entry.path("mappings");
        assertTrue("Expected mappings: " + entry, mappings.isArray());
        Set<String> keys = new HashSet<>();
        for (JsonNode m : mappings) {
            String kind = m.path("kind").textValue();
            assertTrue(m.toString(), "PROJECT".equals(kind) || "SERVICE_DESK".equals(kind));
            boolean project = "PROJECT".equals(kind);
            JsonNode first = m.path(project ? "projectId" : "serviceDeskId");
            JsonNode second = m.path(project ? "issueTypeId" : "requestTypeId");
            assertTrue(m.toString(), first.isTextual() && second.isTextual());
            assertTrue("Duplicate " + m, keys.add(kind + ":" + first.textValue() + ":" + second.textValue()));
        }
        return keys;
    }
}
