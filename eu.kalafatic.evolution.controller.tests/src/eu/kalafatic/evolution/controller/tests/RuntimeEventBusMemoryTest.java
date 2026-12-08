package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.workflow.RuntimeEvent;
import eu.kalafatic.evolution.controller.workflow.RuntimeEventBus;
import eu.kalafatic.evolution.controller.workflow.RuntimeEventType;

import org.junit.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the bounded, loss-aware event delivery of {@link RuntimeEventBus}: transient
 * (log/reasoning) events are bounded with drop-oldest, coalescible state events are
 * coalesced to a bounded store, critical lifecycle events are never dropped, and a
 * disconnected/slow consumer can never exhaust the queue.
 */
public class RuntimeEventBusMemoryTest {

    private static final int CRITICAL_CAP = 8192;
    private static final int TRANSIENT_CAP = 8192;
    private static final int COALESCE_CAP = 2048;
    private static final int ABSOLUTE_MAX_DEPTH = CRITICAL_CAP + TRANSIENT_CAP + COALESCE_CAP;

    @Test
    public void testTransientQueueDepthStaysBounded() {
        RuntimeEventBus bus = new RuntimeEventBus("mem-bounded");
        try {
            for (int i = 0; i < 100_000; i++) {
                bus.publish(new RuntimeEvent(RuntimeEventType.LOG_MESSAGE, "mem-bounded", "src", "log-" + i));
            }
            int depth = bus.getQueueDepth();
            assertTrue("queue depth must stay bounded (was " + depth + ")", depth <= ABSOLUTE_MAX_DEPTH);
            assertTrue("high-water mark must be tracked", bus.getQueueHighWaterMark() > 0);
        } finally {
            bus.shutdown();
        }
    }

    @Test
    public void testDisconnectedConsumerCannotExhaustQueue() {
        RuntimeEventBus bus = new RuntimeEventBus("mem-disconnected");
        try {
            // No listener is ever subscribed: the internal queues must still be bounded.
            for (int i = 0; i < 200_000; i++) {
                bus.publish(new RuntimeEvent(RuntimeEventType.LOG_MESSAGE, "mem-disconnected", "src", "log-" + i));
            }
            assertTrue("queue must stay bounded with no consumer",
                    bus.getQueueDepth() <= ABSOLUTE_MAX_DEPTH);
        } finally {
            bus.shutdown();
        }
    }

    @Test
    public void testCoalesceStoreStaysBounded() {
        RuntimeEventBus bus = new RuntimeEventBus("mem-coalesce");
        try {
            // Many distinct (type, source) coalescible keys: the store must evict oldest.
            for (int i = 0; i < 100_000; i++) {
                bus.publish(new RuntimeEvent(RuntimeEventType.EVOLUTION_PROGRESS,
                        "mem-coalesce", "src-" + (i % 10_000), "p-" + i));
            }
            assertTrue("coalesce store must stay bounded (was " + bus.getCoalesceStoreSize() + ")",
                    bus.getCoalesceStoreSize() <= COALESCE_CAP);
        } finally {
            bus.shutdown();
        }
    }

    @Test
    public void testCriticalEventsAreNotDropped() {
        RuntimeEventBus bus = new RuntimeEventBus("mem-critical");
        try {
            List<RuntimeEvent> received = new CopyOnWriteArrayList<>();
            bus.subscribe(received::add);
            for (int i = 0; i < 100; i++) {
                bus.publish(new RuntimeEvent(RuntimeEventType.TASK_FAILED, "mem-critical", "src", "fail-" + i));
            }
            // Drain until all critical events are delivered (cooperates with the background
            // throttler thread, which may deliver a subset first).
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                bus.flush();
                if (received.size() >= 100) {
                    break;
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            assertEquals("no critical event may be dropped", 0, bus.getCriticalDroppedCount());
            long delivered = received.stream().filter(e -> e.getType() == RuntimeEventType.TASK_FAILED).count();
            assertEquals("all critical events must be delivered", 100, delivered);
        } finally {
            bus.shutdown();
        }
    }

    @Test
    public void testCoalescingRetainsOnlyNewestState() {
        RuntimeEventBus bus = new RuntimeEventBus("mem-newest");
        try {
            // A single coalescible key: regardless of how many intermediate updates arrive,
            // at most one is retained at any time (newest-wins), so the store stays O(1).
            for (int i = 0; i < 10_000; i++) {
                bus.publish(new RuntimeEvent(RuntimeEventType.FORGE_TELEMETRY_UPDATED,
                        "mem-newest", "telemetry", "v-" + i));
            }
            assertTrue("a single coalescible key must retain at most one event",
                    bus.getCoalesceStoreSize() <= 1);
        } finally {
            bus.shutdown();
        }
    }
}
