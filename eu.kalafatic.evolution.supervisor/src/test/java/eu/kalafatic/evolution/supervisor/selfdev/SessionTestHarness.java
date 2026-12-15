package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;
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
    final MutablePlanner planner = new MutablePlanner();
    final DeploymentLifecycle deployment;
    final SelfDevSessionManager manager;

    SessionTestHarness(File base, File source) {
        this(base, source, null);
    }

    SessionTestHarness(File base, File source, DeploymentLifecycle deploymentLifecycle) {
        this.base = base;
        this.source = source;
        this.deployment = deploymentLifecycle;
        this.manager = new SelfDevSessionManager(base, source, build, delivery, planner,
                deploymentLifecycle);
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
        return startSession(new LinkedHashMap<>());
    }

    String startSession(Map<String, Object> payload) {
        Map<String, Object> response = command(null, Type.START,
                payload == null ? new LinkedHashMap<>() : payload, null);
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

    static final class MutablePlanner implements EvoPlanner {
        private final Deque<DevelopmentProposal> queue = new ArrayDeque<>();
        private final AtomicInteger calls = new AtomicInteger();
        private volatile String failure;
        private volatile DevelopmentTask lastTask;
        private volatile boolean manualOnly;
        private volatile int failAfterCalls = -1;
        private final java.util.List<String> plannedTaskIds =
                java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        void enqueue(DevelopmentProposal proposal) {
            queue.addLast(proposal);
        }

        void failWith(String message) {
            this.failure = message;
        }

        void manualOnly(boolean value) {
            this.manualOnly = value;
        }

        /** Fail every planning call after the first {@code calls} successful calls. */
        void failAfter(int calls) {
            this.failAfterCalls = calls;
        }

        java.util.List<String> plannedTaskIds() {
            synchronized (plannedTaskIds) {
                return new java.util.ArrayList<>(plannedTaskIds);
            }
        }

        int calls() {
            return calls.get();
        }

        DevelopmentTask lastTask() {
            return lastTask;
        }

        @Override
        public DevelopmentProposal propose(File workspace, File sourceRepository,
                                           DevelopmentTask task, EvidenceReport evidence,
                                           String correlationId, long timeoutSeconds) throws Exception {
            int callNumber = calls.incrementAndGet();
            lastTask = task;
            plannedTaskIds.add(task.getId());
            if (failure != null) {
                throw new IllegalStateException(failure);
            }
            if (failAfterCalls >= 0 && callNumber > failAfterCalls) {
                throw new IllegalStateException("planning disabled after " + failAfterCalls + " calls");
            }
            synchronized (queue) {
                if (!queue.isEmpty()) {
                    return queue.removeFirst();
                }
            }
            DevelopmentProposal proposal = defaultProposal(task);
            if (manualOnly) {
                proposal.setMachineAcceptance(new LinkedHashMap<>());
            }
            return proposal;
        }

        static DevelopmentProposal defaultProposal(DevelopmentTask task) {
            DevelopmentProposal proposal = new DevelopmentProposal();
            proposal.setTaskId(task.getId());
            proposal.setFingerprint(task.getFingerprint());
            proposal.setSolution("Apply a minimal, reversible change for: "
                    + task.effectiveDescription());
            List<String> components = task.getComponents().isEmpty()
                    ? List.of("src") : new ArrayList<>(task.getComponents());
            proposal.setComponents(components);
            proposal.setRisks(List.of("Behaviour may change in paths not covered by tests"));
            proposal.setDependencies(new ArrayList<>(task.getDependencies()));
            proposal.setImplementationSteps(List.of(
                    "Inspect the evidence and the affected component",
                    "Apply the minimal change",
                    "Verify the evidence is resolved"));
            proposal.setAcceptanceCriteria(new ArrayList<>(List.of(
                    "The observed evidence is resolved",
                    "Build and tests pass with no new failures")));
            Map<String, Object> machine = new LinkedHashMap<>();
            machine.put("requiredText", List.of("AUTONOMY_APPLIED"));
            proposal.setMachineAcceptance(machine);
            proposal.setExpectedImprovement("Removes the observed project problem");
            proposal.setVerificationStrategy("Build + tests + evidence resolution");
            proposal.setRegressionTestPlan("Add or extend a regression test where practical");
            proposal.setMeasurementPlan("Record before/after measurements for the same workload");
            proposal.setBehaviourPreservationPlan(
                    "Existing tests must stay green and observable behaviour is preserved");
            proposal.setRaw("{\"approved\":true}");
            return proposal;
        }
    }

    static final class MutableDeployment implements DeploymentLifecycle {
        final List<String> calls = new ArrayList<>();
        volatile BuildTestEvidence iterationEvidence;
        volatile BuildTestEvidence restoreEvidence;
        volatile EvoProcessHint stoppedHint;
        volatile boolean failBuild;
        volatile boolean failStart;
        volatile boolean failRestore;
        volatile int failStartAt = -1;
        volatile int starts;
        volatile String lastAcceptedCommit;

        @Override
        public boolean isEnabled() {
            return true;
        }

        @Override
        public void stopEvo(EvoProcessHint hint) {
            stoppedHint = hint;
            calls.add("stop");
        }

        @Override
        public Deployment deployExisting(File workspace, String deploymentId, String commit,
                                         BuildTestEvidence evidence) {
            calls.add("deploy");
            return new Deployment(deploymentId,
                    new File(workspace.getParentFile(), "deployments/" + deploymentId),
                    1234, commit, evidence);
        }

        @Override
        public Deployment buildAndDeploy(File workspace, String deploymentId,
                                         long timeoutSeconds) throws Exception {
            calls.add("build");
            if (failBuild) {
                throw new IllegalStateException("fixture build failure");
            }
            return deployWith(workspace, deploymentId, iterationEvidence);
        }

        private Deployment deployWith(File workspace, String deploymentId,
                                      BuildTestEvidence evidence) {
            if (evidence == null) {
                throw new IllegalStateException("fixture deployment evidence is missing");
            }
            return deployExisting(workspace, deploymentId, "head", evidence);
        }

        @Override
        public Deployment startAndVerify(Deployment deployment, long timeoutSeconds)
                throws Exception {
            calls.add("start");
            starts++;
            if (failStart || starts == failStartAt) {
                throw new IllegalStateException("fixture start failure");
            }
            calls.add("verify");
            return deployment.withPort(1234);
        }

        @Override
        public void recordAccepted(Deployment deployment, String commit) {
            calls.add("commit");
            lastAcceptedCommit = commit;
        }

        @Override
        public void restoreAndStart(File workspace, String lastAcceptedCommit,
                                    String deploymentId, long timeoutSeconds) throws Exception {
            calls.add("restore");
            if (failRestore) {
                throw new IllegalStateException("fixture restore failure");
            }
            calls.add("build");
            Deployment restored = deployWith(workspace, deploymentId,
                    restoreEvidence != null ? restoreEvidence : iterationEvidence);
            startAndVerify(restored, timeoutSeconds);
        }

        @Override
        public void close() {
            calls.add("close");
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
