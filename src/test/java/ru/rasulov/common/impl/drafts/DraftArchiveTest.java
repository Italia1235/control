package ru.rasulov.common.impl.drafts;

import com.atlassian.activeobjects.external.ActiveObjects;
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.util.BuildUtilsInfo;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.sal.api.pluginsettings.PluginSettings;
import com.atlassian.sal.api.transaction.TransactionCallback;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.java.ao.EntityManager;
import net.java.ao.atlassian.AtlassianTableNameConverter;
import net.java.ao.builder.EntityManagerBuilder;
import net.java.ao.schema.Case;
import net.java.ao.schema.UnderscoreFieldNameConverter;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.scriptrunner.impl.KnowledgeTools;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.zip.ZipInputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

public class DraftArchiveTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant START = Instant.parse("2026-03-01T00:00:00Z");
    private static final Instant END = START.plusSeconds(86400);
    private final Clock clock = mock(Clock.class);
    private final ApplicationUser user = mock(ApplicationUser.class);
    private final JiraAuthenticationContext auth = mock(JiraAuthenticationContext.class);
    private EntityManager db;
    private ActiveObjects ao;
    private DraftArchive archive;
    private ToolCall check;
    private ObjectNode args;

    @Before
    public void setup() throws Exception {
        db = EntityManagerBuilder.url("jdbc:hsqldb:mem:drafts_" + UUID.randomUUID().toString().replace("-", ""))
                .username("SA").password("").none().fieldNameConverter(new UnderscoreFieldNameConverter(Case.UPPER))
                .tableNameConverter(new AtlassianTableNameConverter(name -> "AO_3E3015_" + name)).build();
        db.migrate(DraftRecord.class);
        ao = mock(ActiveObjects.class, delegatesTo(db));
        doAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction()).when(ao).executeInTransaction(any());
        var settings = mock(PluginSettings.class);
        var values = new HashMap<String, Object>();
        when(settings.get(anyString())).thenAnswer(i -> values.get(i.getArgument(0)));
        when(settings.put(anyString(), any())).thenAnswer(i -> values.put(i.getArgument(0), i.getArgument(1)));
        when(settings.remove(anyString())).thenAnswer(i -> values.remove(i.getArgument(0)));
        when(auth.getLoggedInUser()).thenReturn(user);
        when(user.getKey()).thenReturn("private-user-key");
        var locks = mock(NamedLock.class);
        when(locks.run(anyString(), anyString(), any())).thenAnswer(i -> i.<Supplier<?>>getArgument(2).get());
        at(START);
        archive = new DraftArchive(ao, settings, auth, locks, clock);
        var tools = new KnowledgeTools(mock(PluginAccessor.class), mock(BuildUtilsInfo.class), archive).tools();
        check = tools.get("check_scriptrunner_draft");
        args = JSON.createObjectNode().put("kind", "console");
        args.putObject("target").put("jira", "10.3.24").put("scriptRunner", "9.47.0");
        JsonNode search = JSON.valueToTree(tools.get("search_scriptrunner_knowledge").call(args));
        args.put("kbVersion", search.at("/context/kbVersion").asText()).put("source", "return 1");
    }

    @After public void close() { db.getProvider().dispose(); }

    private void at(Instant instant) {
        when(clock.instant()).thenReturn(instant);
        when(clock.millis()).thenReturn(instant.toEpochMilli());
    }

    private List<JsonNode> export() throws Exception {
        var bytes = new ByteArrayOutputStream();
        archive.export(START, END, bytes);
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()), UTF_8)) {
            assertEquals("drafts.jsonl", zip.getNextEntry().getName());
            String text = new String(zip.readAllBytes(), UTF_8);
            assertFalse(text.contains("private-user-key"));
            assertFalse(text.contains("testSecret123"));
            List<JsonNode> rows = new ArrayList<>();
            for (String line : text.lines().toList()) rows.add(JSON.readTree(line));
            assertNull(zip.getNextEntry());
            return rows;
        }
    }

    @Test public void capturesEveryCompletedCheckWithUserScopedAttemptsAndNoGuessedLinks() throws Exception {
        check.call(args);
        assertEquals(0, db.count(DraftRecord.class));
        archive.setEnabled(true);
        check.call(args);
        args.put("draftId", "a").put("taskSummary", "Проверить пароль");
        check.call(args.put("source", "def x = '"));
        check.call(args.put("source", "// comment\nreturn 1"));
        String source = "def x = \"Привет\"\nreturn x";
        check.call(args.put("source", source));
        check.call(args);
        check.call(args.put("draftId", "b"));
        when(user.getKey()).thenReturn("another-user");
        check.call(args.put("draftId", "a"));
        assertFalse(archive.failed());
        var rows = export();
        assertEquals(7, rows.size());
        assertTrue(rows.get(0).get("attempt").isNull());
        assertTrue(rows.get(0).get("draftId").isNull());
        assertEquals("UNPARSEABLE", rows.get(1).get("status").asText());
        assertTrue(rows.get(2).get("errors").size() > 0);
        assertTrue(rows.get(3).get("errors").isEmpty());
        assertEquals(source, rows.get(3).get("source").asText());
        assertEquals("Проверить пароль", rows.get(3).get("taskSummary").asText());
        assertEquals(List.of(1, 2, 3, 4, 1, 1), rows.stream().skip(1).map(r -> r.get("attempt").asInt()).toList());
        assertEquals(7, rows.stream().map(r -> r.get("id")).distinct().count());
        assertEquals(rows.get(1).get("author"), rows.get(5).get("author"));
        assertFalse(rows.get(1).get("author").equals(rows.get(6).get("author")));
        assertEquals(rows, export());
    }

    @Test public void redactsBeforeStorageAndHashesExportedSource() throws Exception {
        archive.setEnabled(true);
        args.put("kind", "scheduled_job").put("taskSummary", "token=testSecret123").put("source", "def password = 'testSecret123'\nreturn password");
        args.putObject("config").put("actor", "Bearer testSecret123");
        check.call(args);
        assertFalse(db.find(DraftRecord.class)[0].getPayload().contains("testSecret123"));
        var row = export().get(0);
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(row.get("source").asText().getBytes(UTF_8))),
                row.get("sourceHash").asText());
        assertEquals("def password = 'testSecret123'\nreturn password", args.get("source").asText());
    }

    @Test public void utcBoundariesPagingExpiryAndClearEvenWhenDisabled() throws Exception {
        archive.setEnabled(true);
        assertTrue(export().isEmpty());
        at(START.minusMillis(1));
        check.call(args);
        at(START);
        check.call(args);
        at(END.minusMillis(1));
        for (int i = 0; i < 32; i++) check.call(args);
        at(END);
        check.call(args);
        archive.setEnabled(false);
        check.call(args);
        assertEquals(35, archive.count());
        var rows = export();
        assertEquals(33, rows.size());
        assertEquals(START.toString(), rows.get(0).get("timestamp").asText());
        assertEquals(END.minusMillis(1).toString(), rows.get(32).get("timestamp").asText());
        at(END.plusSeconds(30 * 86400L));
        assertTrue(export().isEmpty());
        assertEquals(1, archive.count());
        archive.expire();
        assertEquals(1, db.count(DraftRecord.class));
        archive.clear();
        assertEquals(0, db.count(DraftRecord.class));
    }

    @Test public void anonymousChecksDoNotCreateRecordsOrRaiseAnAlarm() throws Exception {
        archive.setEnabled(true);
        when(auth.getLoggedInUser()).thenReturn(null);
        check.call(args);
        assertEquals(0, db.count(DraftRecord.class));
        assertFalse(archive.failed());
    }

    @Test public void clearingInBatchesKeepsNewChecksUnderANewPseudonym() throws Exception {
        archive.setEnabled(true);
        args.put("draftId", "block");
        check.call(args);
        JsonNode previous = export().get(0);
        for (int i = 0; i < 100; i++) check.call(args);
        doAnswer(i -> {
            Object result = i.<TransactionCallback<?>>getArgument(0).doInTransaction();
            assertTrue(db.count(DraftRecord.class) > 0);
            check.call(args);
            return result;
        }).doAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction()).when(ao).executeInTransaction(any());
        archive.clear();
        var rows = export();
        assertEquals(1, rows.size());
        assertFalse(previous.get("author").equals(rows.get(0).get("author")));
        assertEquals(1, rows.get(0).get("attempt").asInt());
    }

    @Test public void databaseFailurePreservesVerifierResponseAndLeavesWarning() {
        Object expected = check.call(args);
        archive.setEnabled(true);
        doThrow(new IllegalStateException("testSecret123")).when(ao).executeInTransaction(any());
        assertEquals(expected, check.call(args));
        assertTrue(archive.failed());
    }
}
