package ru.rasulov.common.impl.tools;

import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.util.thread.JiraThreadLocalUtil;
import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import ru.rasulov.common.impl.applies.ApplyJournal;
import ru.rasulov.common.impl.undo.JournalOperation;
import ru.rasulov.common.impl.undo.UndoTestFixture;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;

/** start_operation waits (bounded, real time) for its operation and answers with the terminal state when it is quick. */
public class OperationRunnerStartWaitTest {
    private static final long WAIT = 600;

    private static JsonNode arguments(String id) throws Exception {
        return new ObjectMapper().readTree("{\"dryRun\":false,\"planId\":\"" + id + "\"}");
    }

    private static OperationRunner runner(UndoTestFixture db, ToolCall call) {
        ToolProvider provider = () -> {
            Map<String, ToolCall> tools = new HashMap<>();
            tools.put("create_screen", call);
            return tools;
        };
        ToolRegistry registry = new ToolRegistry(Collections.singletonList(provider));
        return new OperationRunner(db.journal, db.guard, () -> registry, new ToolCatalog(mock(PluginAccessor.class)),
                mock(JiraAuthenticationContext.class), mock(JiraThreadLocalUtil.class), db.plans,
                mock(ApplyJournal.class), WAIT);
    }

    private static ToolCall blocked(UndoTestFixture db, AtomicInteger writes, CountDownLatch entered, CountDownLatch release) {
        return args -> {
            writes.incrementAndGet();
            db.plans.remove(ToolArguments.text(args, "planId"));
            entered.countDown();
            try {
                if (!release.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("Worker not released");
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            return Collections.singletonMap("status", "CREATED");
        };
    }

    @Test public void aQuickOperationIsTerminalInTheStartResponse() throws Exception {
        try (UndoTestFixture db = UndoTestFixture.create("admin")) {
            OperationRunner runner = runner(db, args -> {
                db.plans.remove(ToolArguments.text(args, "planId"));
                return Collections.singletonMap("status", "CREATED");
            });
            try {
                String plan = db.plans.issue("create_screen", "admin", "{}", "fp").getId();
                Map<String, Object> started = runner.start("create_screen", arguments(plan), null, null);
                assertEquals("COMPLETED", started.get("status"));
                assertEquals(Collections.singletonMap("status", "CREATED"), started.get("result"));
                assertFalse(started.containsKey("alreadyStarted"));
                Map<String, Object> read = db.journal.getOperation((String) started.get("operationId"), "admin");
                assertEquals(started.get("status"), read.get("status"));
                assertEquals(started.get("result"), read.get("result"));
                assertEquals(started.get("undoExpiresAt"), read.get("undoExpiresAt"));
            } finally { runner.destroy(); }
        }
    }

    @Test public void aFailingQuickOperationIsTerminalFailedInTheStartResponse() throws Exception {
        try (UndoTestFixture db = UndoTestFixture.create("admin")) {
            OperationRunner runner = runner(db, args -> { throw new IllegalStateException("boom"); });
            try {
                String plan = db.plans.issue("create_screen", "admin", "{}", "fp").getId();
                Map<String, Object> started = runner.start("create_screen", arguments(plan), null, null);
                // ChangeJournal.runOperation records a failing tool as ROLLED_BACK; the point is: terminal, with the error.
                assertEquals("ROLLED_BACK", started.get("status"));
                assertNotNull(started.get("error"));
                assertFalse(String.valueOf(started.get("error")).isEmpty());
                Map<String, Object> read = db.journal.getOperation((String) started.get("operationId"), "admin");
                assertEquals("ROLLED_BACK", read.get("status"));
                assertEquals(started.get("error"), read.get("error"));
            } finally { runner.destroy(); }
        }
    }

    @Test public void aLongOperationAnswersAfterTheWaitWithItsIdAndReplayDoesNotWait() throws Exception {
        try (UndoTestFixture db = UndoTestFixture.create("admin")) {
            AtomicInteger writes = new AtomicInteger();
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            OperationRunner runner = runner(db, blocked(db, writes, entered, release));
            try {
                String plan = db.plans.issue("create_screen", "admin", "{}", "fp").getId();
                long begin = System.nanoTime();
                Map<String, Object> started = runner.start("create_screen", arguments(plan), null, null);
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertTrue("waited " + elapsed, elapsed >= WAIT - 50 && elapsed <= WAIT + 2000);
                assertNotNull(started.get("operationId"));
                assertTrue(String.valueOf(started.get("status")), java.util.Arrays.asList("QUEUED", "RUNNING").contains(started.get("status")));
                assertTrue(entered.await(10, TimeUnit.SECONDS));

                begin = System.nanoTime();
                Map<String, Object> replay = runner.start("create_screen", arguments(plan), null, null);
                elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertTrue("replay waited " + elapsed, elapsed < WAIT - 100);
                assertEquals(started.get("operationId"), replay.get("operationId"));
                assertEquals(true, replay.get("alreadyStarted"));

                release.countDown();
                String id = (String) started.get("operationId");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!"COMPLETED".equals(db.journal.getOperation(id, "admin").get("status"))) {
                    assertTrue("operation did not complete", System.nanoTime() < deadline);
                    Thread.sleep(20);
                }
                Map<String, Object> done = runner.start("create_screen", arguments(plan), null, null);
                assertEquals(id, done.get("operationId"));
                assertEquals(true, done.get("alreadyStarted"));
                assertEquals(1, writes.get());
                assertEquals(1, db.entityManager.count(JournalOperation.class));
            } finally { release.countDown(); runner.destroy(); }
        }
    }

    @Test public void aWaitingStartDoesNotBlockAStartOfAnotherPlan() throws Exception {
        try (UndoTestFixture db = UndoTestFixture.create("admin")) {
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger writes = new AtomicInteger();
            CountDownLatch entered = new CountDownLatch(1);
            ToolCall slow = blocked(db, writes, entered, release);
            String[] slowPlan = new String[1];
            ToolCall tool = args -> args.path("planId").asText().equals(slowPlan[0]) ? slow.call(args) : quick(db, args);
            OperationRunner runner = new OperationRunner(db.journal, db.guard,
                    () -> new ToolRegistry(Collections.singletonList((ToolProvider) () -> Collections.singletonMap("create_screen", tool))),
                    new ToolCatalog(mock(PluginAccessor.class)), mock(JiraAuthenticationContext.class),
                    mock(JiraThreadLocalUtil.class), db.plans, mock(ApplyJournal.class), 5000);
            ExecutorService clients = Executors.newSingleThreadExecutor();
            try {
                String first = db.plans.issue("create_screen", "admin", "{}", "fp").getId();
                String second = db.plans.issue("create_screen", "admin", "{}", "fp2").getId();
                slowPlan[0] = first;
                JsonNode slowArgs = arguments(first);
                Future<Map<String, Object>> waiting = clients.submit(() -> runner.start("create_screen", slowArgs, null, null));
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                long begin = System.nanoTime();
                Map<String, Object> other = runner.start("create_screen", arguments(second), null, null);
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertTrue("second start waited " + elapsed, elapsed < 3000);
                assertEquals("COMPLETED", other.get("status"));
                assertFalse(waiting.isDone());
                release.countDown();
                assertEquals("COMPLETED", waiting.get(10, TimeUnit.SECONDS).get("status"));
            } finally { release.countDown(); runner.destroy(); clients.shutdownNow(); }
        }
    }

    private static Object quick(UndoTestFixture db, JsonNode args) {
        db.plans.remove(ToolArguments.text(args, "planId"));
        return Collections.singletonMap("status", "CREATED");
    }
}
