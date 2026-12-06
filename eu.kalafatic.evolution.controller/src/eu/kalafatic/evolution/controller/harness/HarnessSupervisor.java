package eu.kalafatic.evolution.controller.harness;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Developer Mode supervision layer (Phase 3).
 *
 * <p>EVO does not implement its own coding agent in Developer Mode. This supervisor owns the
 * <em>delegation and integration</em> lifecycle — harness resolution, availability
 * verification, task submission, normalized event reception, cancellation and result
 * collection — while the selected {@link CodingHarnessAdapter} owns its own agent loop,
 * tools, internal context and session state (EVO AGENTS.md §6; task §6).</p>
 *
 * <p>The supervisor never takes over the harness's execution loop; it only observes the
 * normalized {@link HarnessEvent} stream and relays it to EVO's presentation/audit layer.</p>
 */
public final class HarnessSupervisor {

    /** Result of one supervised delegation: harness identity, execution outcome and events. */
    public static final class Supervision {
        private final String harnessId;
        private final String harnessName;
        private final CodingHarnessAdapter.HarnessExecutionResult result;
        private final List<HarnessEvent> events;

        Supervision(String harnessId, String harnessName,
                CodingHarnessAdapter.HarnessExecutionResult result, List<HarnessEvent> events) {
            this.harnessId = harnessId;
            this.harnessName = harnessName;
            this.result = result;
            this.events = events;
        }

        public String harnessId() { return harnessId; }
        public String harnessName() { return harnessName; }
        public CodingHarnessAdapter.HarnessExecutionResult result() { return result; }
        public List<HarnessEvent> events() { return events; }
    }

    private HarnessSupervisor() {
    }

    /**
     * Resolves the selected-and-available harness, or {@link Optional#empty()} when none is
     * usable. Availability is verified against the real binary/endpoint, never assumed from
     * installation alone (task §4.A, §5.2).
     */
    public static Optional<CodingHarnessAdapter> resolveHarness() {
        return resolveHarness(ConnectedApplicationRegistry.getInstance());
    }

    /** Resolves from an explicit registry (test seam for hermetic in-memory registries). */
    public static Optional<CodingHarnessAdapter> resolveHarness(ConnectedApplicationRegistry registry) {
        return registry.findSelectedAdapter();
    }

    /**
     * Submits a coding task to the selected harness and supervises its execution. Streams
     * the normalized event sequence to {@code eventConsumer} (if non-null) and records every
     * event for auditing. Cancellation and timeout are delegated to the harness adapter.
     *
     * @throws IllegalStateException when no harness is selected/available
     */
    public static Supervision supervise(
            File targetDir,
            String instructions,
            String prompt,
            Consumer<String> logConsumer,
            Consumer<HarnessEvent> eventConsumer,
            BooleanSupplier cancellationSupplier,
            Duration timeout
    ) {
        return supervise(ConnectedApplicationRegistry.getInstance(), targetDir, instructions,
                prompt, logConsumer, eventConsumer, cancellationSupplier, timeout);
    }

    /** Supervises using an explicit registry (test seam for hermetic in-memory registries). */
    public static Supervision supervise(
            ConnectedApplicationRegistry registry,
            File targetDir,
            String instructions,
            String prompt,
            Consumer<String> logConsumer,
            Consumer<HarnessEvent> eventConsumer,
            BooleanSupplier cancellationSupplier,
            Duration timeout
    ) {
        CodingHarnessAdapter adapter = resolveHarness(registry).orElseThrow(() -> new IllegalStateException(
                "Developer Mode requires a connected coding harness. No harness is selected or "
                        + "available — register and select one (EVO-Code is the default)."));

        if (targetDir == null || !targetDir.isDirectory()) {
            throw new IllegalStateException("No valid development target directory for harness execution: "
                    + targetDir);
        }

        List<HarnessEvent> events = new CopyOnWriteArrayList<>();
        Consumer<HarnessEvent> sink = event -> {
            events.add(event);
            if (eventConsumer != null) {
                eventConsumer.accept(event);
            }
        };

        CodingHarnessAdapter.HarnessExecutionResult result = adapter.executeTask(
                targetDir, instructions, prompt,
                logConsumer != null ? logConsumer : s -> {},
                sink,
                cancellationSupplier != null ? cancellationSupplier : () -> false,
                timeout != null ? timeout : Duration.ofMinutes(30));

        return new Supervision(adapter.getApplicationId(), adapter.getApplicationName(),
                result, new ArrayList<>(events));
    }
}
