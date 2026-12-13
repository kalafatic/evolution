package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import eu.kalafatic.evolution.supervisor.selfdev.SelfDevCommand.Type;

/**
 * Disposable SELF-DEV session harness: a real Git source fixture, real persistent
 * workspace/Git operations, and injected TEIP/build behaviour.
 */
final class SessionTestHarness implements AutoCloseable {

    final File base;
    final File source;
    final MutableDelivery delivery = new MutableDelivery();
    final MutableBuild build = new MutableBuild();
    final SelfDevSessionManager manager;

    SessionTestHarness(File base, File source) {
        this.base = base;
        this.source = source;
        this.manager = new SelfDevSessionManager(base, source, build, delivery);
        this.manager.recoverOnStartup();
    }

    SelfDevSessionEngine engine(String sessionId) {
        return manager.engine(sessionId);
    }

    Map<String, Object> command(String sessionId, Type type, Map<String, Object> payload,
                                String idempotencyKey) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("type", type.name());
        if (sessionId != null) {
            request.put("sessionId", sessionId);
        }
        request.put("payload", payload == null ? new LinkedHashMap<>() : payload);
        if (idempotencyKey != null) {
            request.put("idempotencyKey", idempotencyKey);
        }
        return manager.handleCommand(request);
    }

    Map<String, Object> commandWithId(String sessionId, Type type, Map<String, Object> payload,
                                      String commandId) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("type", type.name());
        request.put("sessionId", sessionId);
        request.put("payload", payload == null ? new LinkedHashMap<>() : payload);
        request.put("commandId", commandId);
        return manager.handleCommand(request);
    }

    String startSession() {
        Map<String, Object> response = command(null, Type.START, new LinkedHashMap<>(), null);
        Object sessionId = response.get("sessionId");
        if (sessionId == null) {
            fail("START did not return a sessionId: " + response);
        }
        return String.valueOf(sessionId);
    }

    Map<String, Object> submit(String sessionId, String objective) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("objective", objective);
        return command(sessionId, Type.SUBMIT_TASK, payload, null);
    }

    void awaitState(String sessionId, SessionState expected, long timeoutMs) {
        await(sessionId, status -> expected.name().equals(status.get("state")), timeoutMs);
    }

    void awaitAccepted(String sessionId, int count, long timeoutMs) {
        await(sessionId, status -> {
            Object value = status.get("acceptedIterations");
            return value instanceof Number number && number.intValue() >= count;
        }, timeoutMs);
    }

    void awaitRejected(String sessionId, int count, long timeoutMs) {
        await(sessionId, status -> {
            Object value = status.get("rejectedIterations");
            return value instanceof Number number && number.intValue() >= count;
        }, timeoutMs);
    }

    void await(String sessionId, Predicate<Map<String, Object>> condition, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Map<String, Object> last = null;
        while (System.currentTimeMillis() < deadline) {
            SelfDevSessionEngine engine = engine(sessionId);
            if (engine == null) {
                fail("Unknown session " + sessionId);
            }
            last = engine.status();
            if (condition.test(last)) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("Condition not met for session " + sessionId + "; last status=" + last);
    }

    void awaitNoAcceptedFor(String sessionId, long quietMs) {
        try {
            Thread.sleep(quietMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Object accepted = engine(sessionId).status().get("acceptedIterations");
        assertTrue("No iteration should have been accepted; accepted=" + accepted,
                accepted instanceof Number && ((Number) accepted).intValue() == 0);
    }

    @Override
    public void close() {
        manager.stopAll();
    }

    // ------------------------------------------------------------------
    // Fakes
    // ------------------------------------------------------------------

    static final class MutableBuild implements SelfDevSessionEngine.BuildRunner {
        private final Deque<BuildTestEvidence> queue = new ArrayDeque<>();
        private volatile BuildTestEvidence last;

        void enqueue(BuildTestEvidence evidence) {
            queue.addLast(evidence);
        }

        void reset(BuildTestEvidence baseline) {
            queue.clear();
            last = baseline;
            queue.addLast(baseline);
        }

        @Override
        public synchronized BuildTestEvidence run(File workspace, String taskId, long timeoutSeconds) {
            if (!queue.isEmpty()) {
                last = queue.removeFirst();
            }
            return last;
        }
    }

    static final class MutableDelivery implements TeipDelivery {
        private final AtomicInteger submissions = new AtomicInteger();
        private volatile BiConsumer<Integer, File> onSubmit = (iteration, workspace) -> {
        };
        private volatile boolean runningForever;
        private volatile boolean cancelled;
        private volatile String failureStatus;

        void onSubmit(BiConsumer<Integer, File> action) {
            this.onSubmit = action;
        }

        void runningForever(boolean value) {
            this.runningForever = value;
        }

        void failWith(String status) {
            this.failureStatus = status;
        }

        int submissions() {
            return submissions.get();
        }

        boolean cancelled() {
            return cancelled;
        }

        @Override
        public Submission submit(File workspace, File sourceRepository, String instruction,
                                 String correlationId) {
            int iteration = submissions.incrementAndGet();
            onSubmit.accept(iteration, workspace);
            return new Submission("exec-" + iteration, correlationId);
        }

        @Override
        public State poll(String executionId) {
            if (failureStatus != null) {
                return new State(failureStatus, "fixture failure", 0);
            }
            if (runningForever && !cancelled) {
                return new State("RUNNING", "working", 50);
            }
            if (cancelled) {
                return new State("CANCELLED", "cancelled", 100);
            }
            return new State("COMPLETED", "done", 100);
        }

        @Override
        public String result(String executionId) {
            return "fixture result";
        }

        @Override
        public void cancel(String executionId, String reason) {
            cancelled = true;
        }
    }

    // ------------------------------------------------------------------
    // Evidence helpers
    // ------------------------------------------------------------------

    static BuildTestEvidence evidence(File dir, int tests, List<String> failing) throws Exception {
        Files.createDirectories(dir.toPath());
        TestGit.surefire(dir, tests, failing);
        return TestGit.evidence(dir);
    }

    static void write(File root, String relative, String content) {
        try {
            File target = new File(root, relative);
            File parent = target.getParentFile();
            if (parent != null) {
                Files.createDirectories(parent.toPath());
            }
            Files.writeString(target.toPath(), content, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
