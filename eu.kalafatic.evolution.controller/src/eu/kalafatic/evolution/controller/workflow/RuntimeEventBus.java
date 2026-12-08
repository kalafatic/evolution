package eu.kalafatic.evolution.controller.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import eu.kalafatic.evolution.controller.execution.BackpressureController;
import eu.kalafatic.evolution.controller.execution.ExecutionBudget;
import eu.kalafatic.evolution.controller.orchestration.SessionContainer;
import eu.kalafatic.evolution.controller.orchestration.SessionManager;

/**
 * Bounded, loss-aware event delivery bus for a single session.
 *
 * <p>The previous implementation buffered every event into an unbounded
 * {@code LinkedBlockingQueue}; a slow or disconnected UI consumer therefore let the queue
 * (and the referenced events/payloads) grow without limit — a direct heap-retention vector
 * during long-running training. This bus classifies each event into one of three retention
 * classes and bounds them independently:</p>
 *
 * <ul>
 *   <li><b>CRITICAL</b> (lossless) — lifecycle, recovery, terminal and artifact events. These
 *       are queued in a bounded queue; if the queue is full, coalescible/transient events are
 *       evicted first to make room, so a critical event is never silently dropped.</li>
 *   <li><b>COALESCE</b> (newest-wins) — progress, metrics, telemetry and repeated status
 *       updates. Only the newest event per {@code (type, source)} is retained; intermediate
 *       updates are discarded because only the final state has lasting value.</li>
 *   <li><b>TRANSIENT</b> (droppable) — high-volume log/reasoning lines. Bounded queue with
 *       drop-oldest on overflow.</li>
 * </ul>
 *
 * <p>Critical kernel-side trajectory propagation ({@link #propagateToRegistry}) remains
 * synchronous and is applied to every event regardless of its UI delivery class, so
 * bounding UI delivery never compromises the authoritative trajectory record.</p>
 */
public class RuntimeEventBus {
    private final List<RuntimeEventListener> listeners = new CopyOnWriteArrayList<>();
    private ExecutionBudget budget = ExecutionBudget.defaultProfile();
    private final String sessionId;

    private static final int THROTTLE_MS = 100;

    /** Bounded capacity for lossless critical events. */
    private static final int CRITICAL_CAPACITY = 8192;
    /** Bounded capacity for droppable transient (log/reasoning) events. */
    private static final int TRANSIENT_CAPACITY = 8192;
    /** Bounded number of distinct coalesced (type,source) keys. */
    private static final int COALESCE_CAPACITY = 2048;
    /** Bounded wait (ms) used only as a last resort when the critical queue is truly full. */
    private static final long CRITICAL_BACKPRESSURE_WAIT_MS = 50;

    private final ArrayBlockingQueue<RuntimeEvent> criticalQueue = new ArrayBlockingQueue<>(CRITICAL_CAPACITY);
    private final ArrayBlockingQueue<RuntimeEvent> transientQueue = new ArrayBlockingQueue<>(TRANSIENT_CAPACITY);

    /** Insertion-ordered, bounded coalescing store (newest event per key wins). */
    private final LinkedHashMap<String, RuntimeEvent> coalesceMap = new LinkedHashMap<>(256, 0.75f, false) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, RuntimeEvent> eldest) {
            return size() > COALESCE_CAPACITY;
        }
    };
    private final Object coalesceLock = new Object();

    private final ScheduledExecutorService scheduler;
    private volatile boolean disposed = false;

    // Diagnostics (bounded, monotonic counters).
    private final AtomicInteger highWaterMark = new AtomicInteger(0);
    private final AtomicLong deliveredEvents = new AtomicLong(0);
    private final AtomicLong coalescedEvents = new AtomicLong(0);
    private final AtomicLong droppedTransientEvents = new AtomicLong(0);
    private final AtomicLong criticalDroppedEvents = new AtomicLong(0);
    private final AtomicLong backpressureOccurrences = new AtomicLong(0);

    /**
     * Event types retained as "newest state only". These are repeated updates whose
     * intermediate values have no lasting value; only the newest per (type, source) matters.
     */
    private static final Set<RuntimeEventType> COALESCE_TYPES = Set.of(
            RuntimeEventType.EVOLUTION_PROGRESS,
            RuntimeEventType.FORGE_TELEMETRY_UPDATED,
            RuntimeEventType.VIEW_UPDATED,
            RuntimeEventType.UI_STATE_UPDATED,
            RuntimeEventType.FORGE_MODEL_CHANGED,
            RuntimeEventType.FITNESS_UPDATED,
            RuntimeEventType.TREE_UPDATED,
            RuntimeEventType.DECISION_UPDATED,
            RuntimeEventType.STABILITY_SIGNAL,
            RuntimeEventType.NODE_RENDERED,
            RuntimeEventType.COGNITIVE_STATE_CHANGED,
            RuntimeEventType.SUPERVISOR_STATUS_CHANGED,
            RuntimeEventType.DEPLOYMENT_STATUS_CHANGED,
            RuntimeEventType.RESOURCE_LIMIT_APPROACHING,
            RuntimeEventType.TASK_WAITING_FOR_RESOURCES,
            RuntimeEventType.TASK_WAITING_FOR_DEPENDENCIES,
            RuntimeEventType.STEP_CREATED,
            RuntimeEventType.STEP_WAITING,
            RuntimeEventType.STEP_RESUMED,
            RuntimeEventType.STEP_COMPLETED,
            RuntimeEventType.HYPOTHESIS_GENERATED,
            RuntimeEventType.PLAN_SELECTED,
            RuntimeEventType.MUTATING,
            RuntimeEventType.MUTATION_REVIEW,
            RuntimeEventType.BRANCH_CREATED,
            RuntimeEventType.SIBLING_GENERATED,
            RuntimeEventType.SIBLING_REJECTED,
            RuntimeEventType.MEMORY_STORED,
            RuntimeEventType.MEMORY_UPDATED,
            RuntimeEventType.MEMORY_RETRACTED,
            RuntimeEventType.MEMORY_CONSOLIDATED,
            RuntimeEventType.KNOWLEDGE_EXTRACTED,
            RuntimeEventType.CONTEXT_RETRIEVED,
            RuntimeEventType.CONTEXT_RECONSTRUCTED,
            RuntimeEventType.CONTEXT_OVERLOAD_DETECTED,
            RuntimeEventType.PREFERENCE_UPDATED,
            RuntimeEventType.ARTIFACT_PROMOTED,
            RuntimeEventType.TRAJECTORY_STRENGTHENED,
            RuntimeEventType.MEMORY_DECAY_APPLIED,
            RuntimeEventType.CONFIGURATION_UPDATED,
            RuntimeEventType.MODE_CHANGED);

    /**
     * Event types that are high-volume, ordered messages with no meaningful "newest state"
     * (each line is distinct). Bounded with drop-oldest on overflow.
     */
    private static final Set<RuntimeEventType> TRANSIENT_TYPES = Set.of(
            RuntimeEventType.LOG_MESSAGE,
            RuntimeEventType.REASONING_STEP,
            RuntimeEventType.REASONING_TRACE,
            RuntimeEventType.INTENT_GROUNDED,
            RuntimeEventType.TOOL_EXECUTION_STARTED,
            RuntimeEventType.FLOW_ROUTED);

    public RuntimeEventBus(String sessionId) {
        this.sessionId = sessionId;
        if (sessionId == null || sessionId.isEmpty()) {
            throw new IllegalArgumentException("RuntimeEventBus: sessionId cannot be null or empty.");
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "EventBus-Throttler-" + sessionId);
            t.setDaemon(true);
            return t;
        });

        this.scheduler.scheduleAtFixedRate(this::flush, THROTTLE_MS, THROTTLE_MS, TimeUnit.MILLISECONDS);
    }

    public void setBudget(ExecutionBudget budget) {
        this.budget = budget;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void subscribe(RuntimeEventListener listener) {
        listeners.add(listener);
    }

    public void unsubscribe(RuntimeEventListener listener) {
        listeners.remove(listener);
    }

    public boolean isDisposed() {
        return disposed;
    }

    public void publish(RuntimeEvent event) {
        if (disposed) {
            // Disposed bus rejects further event emission to eliminate post-disposal leaks
            return;
        }

        if (event == null) {
            throw new IllegalArgumentException("RuntimeEventBus [" + sessionId + "]: Cannot publish null event.");
        }

        // Enforce session isolation and invariant checks
        eu.kalafatic.evolution.controller.kernel.RuntimeInvariant.checkSession(event.getSessionId(), "RuntimeEventBus.publish");

        if (!sessionId.equals(event.getSessionId())) {
            throw new IllegalArgumentException("RuntimeEventBus [" + sessionId + "]: Session mismatch. Event sessionId is " + event.getSessionId());
        }

        // Handle immediate system signals (Backpressure)
        if (event.getType() == RuntimeEventType.EVALUATION_SIGNAL_CREATED) {
            SessionContainer session = SessionManager.getInstance().getSession(sessionId);
            if (session != null) {
                BackpressureController bpc = session.getBackpressureController();
                bpc.recordSignal();
                if (bpc.shouldThrottleSignals(budget)) {
                    System.err.println("[BUS] [" + sessionId + "] Throttling evaluation signal: " + event.getSource());
                    return;
                }
            } else {
                // Violation: Falling back to global singleton is no longer allowed
                eu.kalafatic.evolution.controller.kernel.RuntimeInvariant.checkNoGlobalAccess("RuntimeEventBus.publish.backpressure");

                BackpressureController.getInstance().recordSignal();
                if (BackpressureController.getInstance().shouldThrottleSignals(budget)) {
                    System.err.println("[BUS] [" + sessionId + "] Throttling evaluation signal: " + event.getSource());
                    return;
                }
            }
        }

        // Buffer event for throttled delivery to UI/Listeners, classified by retention class.
        enqueueForDelivery(event);

        // Critical kernel-side propagation should stay synchronous to ensure trajectory integrity
        propagateToRegistry(event);

        recordDepth();
    }

    private void enqueueForDelivery(RuntimeEvent event) {
        RuntimeEventType type = event.getType();
        if (COALESCE_TYPES.contains(type)) {
            String key = coalesceKey(type, event.getSource());
            synchronized (coalesceLock) {
                RuntimeEvent previous = coalesceMap.put(key, event);
                if (previous != null) {
                    coalescedEvents.incrementAndGet();
                }
            }
            return;
        }

        if (TRANSIENT_TYPES.contains(type)) {
            // Drop-oldest on overflow so a stalled consumer never retains unbounded history.
            if (!transientQueue.offer(event)) {
                transientQueue.poll();
                if (!transientQueue.offer(event)) {
                    droppedTransientEvents.incrementAndGet();
                }
            }
            return;
        }

        // CRITICAL (default): lossless. Evict coalescible/transient first, then briefly wait.
        if (!criticalQueue.offer(event)) {
            transientQueue.clear();
            if (criticalQueue.offer(event)) {
                backpressureOccurrences.incrementAndGet();
                return;
            }
            try {
                if (criticalQueue.offer(event, CRITICAL_BACKPRESSURE_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    backpressureOccurrences.incrementAndGet();
                    return;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            // Absolute last resort: the critical queue is full of already-critical events.
            criticalDroppedEvents.incrementAndGet();
            System.err.println("[BUS] [" + sessionId + "] CRITICAL event dropped (queue saturated): " + type
                    + " source=" + event.getSource());
        }
    }

    private void recordDepth() {
        int depth = criticalQueue.size() + transientQueue.size() + coalesceMap.size();
        highWaterMark.accumulateAndGet(depth, Math::max);
    }

    public void flush() {
        int capacity = criticalQueue.size() + transientQueue.size() + coalesceMap.size();
        if (capacity == 0) {
            return;
        }
        List<RuntimeEvent> batch = new ArrayList<>(capacity);
        criticalQueue.drainTo(batch);
        transientQueue.drainTo(batch);
        synchronized (coalesceLock) {
            batch.addAll(coalesceMap.values());
            coalesceMap.clear();
        }

        for (RuntimeEvent event : batch) {
            for (RuntimeEventListener listener : listeners) {
                try {
                    listener.onEvent(event);
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        }
        deliveredEvents.addAndGet(batch.size());
    }

    public void shutdown() {
        disposed = true;
        scheduler.shutdownNow();
        criticalQueue.clear();
        transientQueue.clear();
        synchronized (coalesceLock) {
            coalesceMap.clear();
        }
        listeners.clear();
    }

    // --- Diagnostics -----------------------------------------------------------

    /** Current queued depth (critical + transient + coalesced). */
    public int getQueueDepth() {
        return criticalQueue.size() + transientQueue.size() + coalesceMap.size();
    }

    /** Highest queued depth observed since construction. */
    public int getQueueHighWaterMark() {
        return highWaterMark.get();
    }

    /** Number of coalescible events that replaced a newer same-key event. */
    public long getCoalescedEventCount() {
        return coalescedEvents.get();
    }

    /** Number of transient (log/reasoning) events dropped because the queue was full. */
    public long getDroppedTransientCount() {
        return droppedTransientEvents.get();
    }

    /** Number of CRITICAL events dropped (should be ~0; indicates a saturated consumer). */
    public long getCriticalDroppedCount() {
        return criticalDroppedEvents.get();
    }

    /** Total events delivered to listeners since construction. */
    public long getDeliveredEventCount() {
        return deliveredEvents.get();
    }

    /** Number of times backpressure was applied to keep a critical event lossless. */
    public long getBackpressureOccurrences() {
        return backpressureOccurrences.get();
    }

    /** Number of distinct coalesced (type,source) keys currently retained. */
    public int getCoalesceStoreSize() {
        return coalesceMap.size();
    }

    private static String coalesceKey(RuntimeEventType type, String source) {
        return type.name() + "|" + (source != null ? source : "");
    }

    private void propagateToRegistry(RuntimeEvent event) {
        try {
            // Enforce session integrity
            eu.kalafatic.evolution.controller.kernel.RuntimeInvariant.checkSession(sessionId, "RuntimeEventBus.propagateToRegistry");

            SessionContainer session = SessionManager.getInstance().getSession(sessionId);
            if (session != null) {
                eu.kalafatic.evolution.controller.trajectory.EvolutionRegistry registry = session.getEvolutionRegistry();
                if (registry != null) {
                    registry.processEvent(event, "default-trajectory");
                }
            } else {
                System.err.println("[BUS] [" + sessionId + "] Warning: Session not found in SessionManager. Cannot propagate event to registry.");
            }
        } catch (NoClassDefFoundError | ExceptionInInitializerError e) {
            System.err.println("[BUS] [" + sessionId + "] Skipping signal propagation - Registry not yet available: " + e.getMessage());
        }
    }
}
