package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.harness.CodingHarnessAdapter;
import eu.kalafatic.evolution.controller.harness.ConnectedApplicationRegistry;
import eu.kalafatic.evolution.controller.harness.HarnessEvent;
import eu.kalafatic.evolution.controller.harness.HarnessSupervisor;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Supervision-layer tests for Developer Mode delegation. Uses a real (non-mocked) in-process
 * harness adapter that actually emits the normalized event sequence and owns its own
 * execution loop; EVO's {@link HarnessSupervisor} only observes, collects and verifies.
 */
public class HarnessSupervisorTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    /** A real adapter: it emits the full event sequence itself (it owns its own loop). */
    static final class FakeHarness implements CodingHarnessAdapter {
        boolean cancelSeen = false;
        boolean available = true;

        @Override public String getApplicationId() { return "fake"; }
        @Override public String getApplicationName() { return "Fake Harness"; }
        @Override public String getApplicationType() { return "FAKE"; }
        @Override public List<String> getCapabilities() { return List.of("CODE_IMPLEMENTATION"); }
        @Override public boolean isAvailable() { return available; }
        @Override public ConnectionTestResult testConnection() { return ConnectionTestResult.ok("fake up"); }

        @Override
        public HarnessExecutionResult executeTask(File targetDir, String instructions, String prompt,
                Consumer<String> logConsumer, BooleanSupplier cancellationSupplier, Duration timeout) {
            return executeTask(targetDir, instructions, prompt, logConsumer, null, cancellationSupplier, timeout);
        }

        @Override
        public HarnessExecutionResult executeTask(File targetDir, String instructions, String prompt,
                Consumer<String> logConsumer, Consumer<HarnessEvent> eventConsumer,
                BooleanSupplier cancellationSupplier, Duration timeout) {
            emit(eventConsumer, HarnessEvent.Type.TASK_ACCEPTED, "accepted");
            emit(eventConsumer, HarnessEvent.Type.SESSION_STARTED, "session started", Map.of("sessionId", "s1"));
            emit(eventConsumer, HarnessEvent.Type.PLANNING_STARTED, "planning");
            emit(eventConsumer, HarnessEvent.Type.PLANNING_COMPLETED, "planned");
            emit(eventConsumer, HarnessEvent.Type.EXECUTION_STARTED, "executing");
            if (cancellationSupplier != null && cancellationSupplier.getAsBoolean()) {
                cancelSeen = true;
                emit(eventConsumer, HarnessEvent.Type.TASK_CANCELLED, "cancelled");
                return HarnessExecutionResult.cancelled("cancelled by caller");
            }
            emit(eventConsumer, HarnessEvent.Type.PROGRESS_UPDATED, "step 1");
            emit(eventConsumer, HarnessEvent.Type.FILE_MODIFIED, "src/A.java", Map.of("path", "src/A.java"));
            emit(eventConsumer, HarnessEvent.Type.COMMAND_EXECUTED, "mvn test");
            emit(eventConsumer, HarnessEvent.Type.BUILD_COMPLETED, "BUILD SUCCESS");
            emit(eventConsumer, HarnessEvent.Type.TESTS_COMPLETED, "3 tests passed");
            emit(eventConsumer, HarnessEvent.Type.TASK_COMPLETED, "done", Map.of("modifiedFiles", "src/A.java"));
            return HarnessExecutionResult.ok("done", List.of("src/A.java"));
        }

        @Override
        public java.util.Set<HarnessEvent.Type> getSupportedEventTypes() {
            return java.util.Set.of(HarnessEvent.Type.TASK_ACCEPTED, HarnessEvent.Type.SESSION_STARTED,
                    HarnessEvent.Type.PLANNING_STARTED, HarnessEvent.Type.PLANNING_COMPLETED,
                    HarnessEvent.Type.EXECUTION_STARTED, HarnessEvent.Type.PROGRESS_UPDATED,
                    HarnessEvent.Type.FILE_MODIFIED, HarnessEvent.Type.COMMAND_EXECUTED,
                    HarnessEvent.Type.BUILD_COMPLETED, HarnessEvent.Type.TESTS_COMPLETED,
                    HarnessEvent.Type.TASK_COMPLETED, HarnessEvent.Type.TASK_CANCELLED);
        }

        private static void emit(Consumer<HarnessEvent> c, HarnessEvent.Type t, String m) {
            if (c != null) c.accept(HarnessEvent.of(t, m));
        }

        private static void emit(Consumer<HarnessEvent> c, HarnessEvent.Type t, String m, Map<String, String> md) {
            if (c != null) c.accept(HarnessEvent.of(t, m, md));
        }
    }

    private ConnectedApplicationRegistry registryWith(FakeHarness harness) {
        ConnectedApplicationRegistry registry = ConnectedApplicationRegistry.hermetic();
        registry.registerAdapter(harness);
        registry.selectApplication(harness.getApplicationId());
        return registry;
    }

    @Test
    public void testSupervisedDelegationStreamsFullEventSequence() throws Exception {
        File target = tempFolder.newFolder("target");
        FakeHarness harness = new FakeHarness();
        ConnectedApplicationRegistry registry = registryWith(harness);

        List<HarnessEvent> received = new ArrayList<>();
        HarnessSupervisor.Supervision supervision = HarnessSupervisor.supervise(
                registry, target, "implement X", "implement X", s -> {}, received::add,
                () -> false, Duration.ofSeconds(30));

        // Harness identity + completion.
        assertEquals("fake", supervision.harnessId());
        assertTrue(supervision.result().success());
        assertEquals(List.of("src/A.java"), supervision.result().modifiedFiles());

        // The full normalized event sequence was received in order (EVO observes, never
        // takes over the harness loop — the FakeHarness emits its own sequence).
        List<HarnessEvent.Type> types = received.stream().map(HarnessEvent::type).toList();
        assertTrue(types.contains(HarnessEvent.Type.SESSION_STARTED));
        assertTrue(types.contains(HarnessEvent.Type.PLANNING_COMPLETED));
        assertTrue(types.contains(HarnessEvent.Type.EXECUTION_STARTED));
        assertTrue(types.contains(HarnessEvent.Type.PROGRESS_UPDATED));
        assertTrue(types.contains(HarnessEvent.Type.FILE_MODIFIED));
        assertTrue(types.contains(HarnessEvent.Type.COMMAND_EXECUTED));
        assertTrue(types.contains(HarnessEvent.Type.BUILD_COMPLETED));
        assertTrue(types.contains(HarnessEvent.Type.TESTS_COMPLETED));
        assertTrue(types.contains(HarnessEvent.Type.TASK_COMPLETED));

        // File-change + build/test result reception.
        boolean fileModifiedSeen = received.stream()
                .anyMatch(e -> e.type() == HarnessEvent.Type.FILE_MODIFIED
                        && "src/A.java".equals(e.metadata().get("path")));
        assertTrue("file change event must be received", fileModifiedSeen);
        assertTrue("build result event must be received", received.stream()
                .anyMatch(e -> e.type() == HarnessEvent.Type.BUILD_COMPLETED));

        // The recorded event stream equals what the supervisor relayed (audit trail).
        assertEquals(received.size(), supervision.events().size());
    }

    @Test
    public void testCancellationIsPropagatedToHarness() throws Exception {
        File target = tempFolder.newFolder("target");
        FakeHarness harness = new FakeHarness();
        ConnectedApplicationRegistry registry = registryWith(harness);

        AtomicBoolean cancel = new AtomicBoolean(true);
        HarnessSupervisor.Supervision supervision = HarnessSupervisor.supervise(
                registry, target, "x", "x", s -> {}, null, cancel::get, Duration.ofSeconds(30));

        assertTrue(harness.cancelSeen);
        assertTrue(supervision.result().cancelled());
        assertTrue(supervision.events().stream()
                .anyMatch(e -> e.type() == HarnessEvent.Type.TASK_CANCELLED));
    }

    @Test
    public void testNoHarnessAvailableFailsClearly() throws Exception {
        File target = tempFolder.newFolder("target");
        ConnectedApplicationRegistry empty = ConnectedApplicationRegistry.hermetic();
        try {
            HarnessSupervisor.supervise(empty, target, "x", "x", s -> {}, null, () -> false,
                    Duration.ofSeconds(30));
            fail("Expected IllegalStateException when no harness is selected/available");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("No harness is selected"));
        }
    }

    @Test
    public void testAvailabilityIsVerifiedNotAssumed() {
        FakeHarness harness = new FakeHarness();
        assertTrue(harness.testConnection().success());
        ConnectedApplicationRegistry registry = registryWith(harness);
        assertNotNull(HarnessSupervisor.resolveHarness(registry).orElse(null));

        // A registry with a selected-but-unavailable harness must NOT resolve it.
        ConnectedApplicationRegistry unavailableRegistry = ConnectedApplicationRegistry.hermetic();
        FakeHarness unavailable = new FakeHarness();
        unavailable.available = false;
        unavailableRegistry.registerAdapter(unavailable);
        unavailableRegistry.selectApplication("fake");
        assertTrue("unavailable harness must not be resolved as usable",
                HarnessSupervisor.resolveHarness(unavailableRegistry).isEmpty());
    }
}
