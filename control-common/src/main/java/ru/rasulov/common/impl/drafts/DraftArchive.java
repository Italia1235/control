package ru.rasulov.common.impl.drafts;

import com.atlassian.activeobjects.external.ActiveObjects;
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.atlassian.sal.api.pluginsettings.PluginSettings;
import com.atlassian.sal.api.pluginsettings.PluginSettingsFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.java.ao.Query;
import ru.rasulov.common.impl.NamedLock;

import javax.inject.Inject;
import javax.inject.Named;
import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;

@Named
public class DraftArchive {
    public static final int RETENTION_DAYS = 30;
    private static final String PREFIX = "ru.rasulov.control.drafts.";
    private static final int STRIPES = 16;
    private static final int DELETE_BATCH = 100;
    private static final String KEY = PREFIX + "salt";
    private static final String FAILED = PREFIX + "failed";
    private static final String ENABLED = PREFIX + "enabled";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ActiveObjects ao;
    private final PluginSettings settings;
    private final JiraAuthenticationContext auth;
    private final NamedLock locks;
    private final Clock clock;
    private volatile boolean localFailure;

    @Inject
    public DraftArchive(@ComponentImport ActiveObjects ao, @ComponentImport PluginSettingsFactory factory,
                        @ComponentImport JiraAuthenticationContext auth, NamedLock locks) {
        this(ao, factory.createGlobalSettings(), auth, locks, Clock.systemUTC());
    }

    DraftArchive(ActiveObjects ao, PluginSettings settings, JiraAuthenticationContext auth, NamedLock locks, Clock clock) {
        this.ao = ao;
        this.settings = settings;
        this.auth = auth;
        this.locks = locks;
        this.clock = clock;
    }

    public boolean enabled() { return "true".equals(settings.get(ENABLED)); }

    public void setEnabled(boolean enabled) {
        locks.run(PREFIX + "settings", "draft collection", () -> {
            if (enabled && settings.get(KEY) == null) rotateSalt();
            return settings.put(ENABLED, Boolean.toString(enabled));
        });
    }

    public boolean failed() { return localFailure || "true".equals(settings.get(FAILED)); }

    private void markFailed() {
        // Never log an exception: JDBC and serializer diagnostics can contain input values.
        try {
            settings.put(FAILED, "true");
        } catch (RuntimeException unavailable) {
            localFailure = true;
        }
    }

    private void rotateSalt() { settings.put(KEY, UUID.randomUUID().toString()); }

    /** Called only after verification. No storage or serialization failure may change its result. */
    public void record(JsonNode arguments, Object result) {
        try {
            if (!enabled()) return;
            var actor = auth.getLoggedInUser();
            if (actor == null) return;
            String user = actor.getKey();
            ObjectNode row = JSON.valueToTree(result);
            row.remove("context");
            for (String field : List.of("kind", "target", "kbVersion", "taskSummary", "source", "config", "draftId")) {
                row.set(field, arguments.get(field));
            }
            ObjectNode masked = (ObjectNode) mask(row);
            masked.put("sourceHash", digest(masked.get("source").textValue()));
            masked.put("id", UUID.randomUUID().toString());
            long at = clock.millis();
            masked.put("timestamp", Instant.ofEpochMilli(at).toString());
            // Stable stripe per author/block. Unlinked checks distribute by their unique record ID.
            String block = arguments.path("draftId").asText(masked.get("id").textValue());
            int stripe = Math.floorMod(31 * user.hashCode() + block.hashCode(), STRIPES);
            locks.run(PREFIX + "write." + stripe, "draft attempts", () -> {
                if (!enabled()) return null;
                String salt = (String) settings.get(KEY);
                if (salt == null) throw new IllegalStateException();
                String author = digest(salt + ":" + user);
                masked.put("author", author);
                String group = arguments.has("draftId") ? digest(author + ":" + arguments.get("draftId").textValue()) : "";
                return ao.executeInTransaction(() -> {
                    int attempt = 0;
                    if (!group.isEmpty()) {
                        if (!masked.get("draftId").equals(arguments.get("draftId"))) masked.put("draftId", group);
                        DraftRecord[] previous = ao.find(DraftRecord.class, Query.select("ID, ATTEMPT")
                                .where("GROUP_KEY = ? AND RECORDED_AT >= ?", group, cutoff()).order("ATTEMPT DESC").limit(1));
                        attempt = previous.length == 0 ? 1 : previous[0].getAttempt() + 1;
                        masked.put("attempt", attempt);
                    } else masked.putNull("attempt");
                    return ao.create(DraftRecord.class, Map.of("RECORDED_AT", at, "GROUP_KEY", group,
                            "ATTEMPT", attempt, "PAYLOAD", masked.toString()));
                });
            });
        } catch (RuntimeException failure) {
            markFailed();
        }
    }

    private static JsonNode mask(JsonNode node) {
        if (node.isTextual()) return JSON.getNodeFactory().textNode(DraftMask.mask(node.textValue()));
        if (node.isObject()) {
            ObjectNode copy = JSON.createObjectNode();
            node.properties().forEach(entry -> copy.set(entry.getKey(), mask(entry.getValue())));
            return copy;
        }
        if (node.isArray()) {
            var copy = JSON.createArrayNode();
            node.forEach(value -> copy.add(mask(value)));
            return copy;
        }
        return node;
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private long cutoff() { return clock.instant().minus(RETENTION_DAYS, ChronoUnit.DAYS).toEpochMilli(); }

    public int count() { return ao.count(DraftRecord.class, Query.select().where("RECORDED_AT >= ?", cutoff())); }

    public void clear() {
        locks.run(PREFIX + "cleanup", "draft cleanup", () -> {
            int max = locks.run(PREFIX + "settings", "draft collection", () -> startClear(0));
            try {
                deleteThrough(max, Long.MAX_VALUE);
            } catch (RuntimeException failure) {
                markFailed();
                throw failure;
            }
            return null;
        });
    }

    // Only the ID snapshot and salt rotation need a barrier. Release all writers before deleting.
    private int startClear(int stripe) {
        if (stripe < STRIPES) {
            return locks.run(PREFIX + "write." + stripe, "draft attempts", () -> startClear(stripe + 1));
        }
        int max = lastId();
        rotateSalt();
        settings.remove(FAILED);
        localFailure = false;
        return max;
    }

    void expire() {
        try {
            locks.run(PREFIX + "cleanup", "draft cleanup", () -> {
                deleteThrough(lastId(), cutoff());
                return null;
            });
        } catch (RuntimeException failure) {
            markFailed();
            throw new IllegalStateException("Draft archive cleanup failed");
        }
    }

    private int lastId() {
        DraftRecord[] last = ao.find(DraftRecord.class, Query.select("ID").order("ID DESC").limit(1));
        return last.length == 0 ? 0 : last[0].getID();
    }

    private void deleteThrough(int max, long until) {
        if (max == 0) return;
        int removed;
        do {
            removed = ao.executeInTransaction(() -> {
                DraftRecord[] batch = ao.find(DraftRecord.class, Query.select("ID")
                        .where("ID <= ? AND RECORDED_AT < ?", max, until).order("ID ASC").limit(DELETE_BATCH));
                if (batch.length > 0) ao.delete(batch);
                return batch.length;
            });
        } while (removed == DELETE_BATCH);
    }

    /** UTC half-open range. Bound the snapshot by ID so an active producer cannot prolong a download. */
    public void export(Instant from, Instant until, OutputStream out) throws IOException {
        long start = Math.max(cutoff(), from.toEpochMilli());
        long end = until.toEpochMilli();
        int max = lastId();
        // Never finish a valid-looking partial ZIP after a failed page read.
        try (DraftZip zip = new DraftZip(out)) {
            zip.putNextEntry(new ZipEntry("drafts.jsonl"));
            int cursor = 0;
            while (cursor < max) {
                DraftRecord[] batch = ao.find(DraftRecord.class, Query.select("ID, PAYLOAD")
                        .where("ID > ? AND ID <= ? AND RECORDED_AT >= ? AND RECORDED_AT < ?", cursor, max, start, end)
                        .order("ID ASC").limit(32));
                if (batch.length == 0) break;
                for (DraftRecord record : batch) {
                    zip.write(record.getPayload().getBytes(UTF_8));
                    zip.write('\n');
                    cursor = record.getID();
                }
            }
            zip.finish();
        }
    }

    private static final class DraftZip extends ZipOutputStream {
        DraftZip(OutputStream out) { super(out, UTF_8); }

        // The servlet owns the output stream. Only finish() above may write the central directory.
        @Override public void close() { def.end(); }
    }
}
