package skitrak.server;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class QueueDepthGateTest {
  private final AtomicReference<long[]> depths = new AtomicReference<>(new long[10]);

  private QueueDepthGate gate(long maxWaitMs, long staleMs) {
    return new QueueDepthGate(new QueueDepthGate.Settings(true, 100, 50, 10, maxWaitMs, staleMs, 250),
        () -> depths.get().clone());
  }

  private void setDepth(int resort, long ready) {
    long[] next = depths.get().clone(); next[resort - 1] = ready; depths.set(next);
  }

  @Test void closesAtHighWatermarkAndReopensOnlyAtLowWatermarkPerResort() throws Exception {
    try (QueueDepthGate gate = gate(0, 60_000)) {
      gate.poll();
      assertTrue(gate.admit(1));
      setDepth(1, 100); gate.poll();
      assertFalse(gate.admit(1), "resort 1 is at the high watermark");
      assertTrue(gate.admit(2), "other resorts are unaffected");
      setDepth(1, 70); gate.poll();
      assertFalse(gate.admit(1), "hysteresis: still closed above the low watermark");
      setDepth(1, 50); gate.poll();
      assertTrue(gate.admit(1));
      assertEquals(2L, gate.rejected.sum());
    }
  }

  @Test void waitingRequestIsAdmittedWhenTheQueueDrains() throws Exception {
    try (QueueDepthGate gate = gate(5_000, 60_000)) {
      setDepth(3, 500); gate.poll();
      ExecutorService executor = Executors.newSingleThreadExecutor();
      try {
        Future<Boolean> waiting = executor.submit(() -> gate.admit(3));
        Thread.sleep(100);
        assertFalse(waiting.isDone(), "request is held, not answered");
        setDepth(3, 10); gate.poll();
        assertTrue(waiting.get(2, TimeUnit.SECONDS));
        assertEquals(1L, gate.admittedAfterWait.sum());
      } finally { executor.shutdownNow(); }
    }
  }

  @Test void boundedWaitThenRejects() throws Exception {
    try (QueueDepthGate gate = gate(50, 60_000)) {
      setDepth(1, 1_000); gate.poll();
      long start = System.nanoTime();
      assertFalse(gate.admit(1));
      assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 45);
    }
  }

  @Test void failsClosedWithoutAFreshSample() throws Exception {
    try (QueueDepthGate gate = gate(0, 100)) {
      assertFalse(gate.admit(1), "never sampled");
      setDepth(1, 1_000); gate.poll();
      Thread.sleep(150); // No further samples arrive (as if the broker were unreachable).
      long start = System.nanoTime();
      assertFalse(gate.admit(1), "stale sampling must not disable admission control");
      assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500);
    }
  }

  @Test void localReservationsBoundBurstBetweenSamples() throws Exception {
    try (QueueDepthGate gate=gate(0,60_000)) {
      gate.poll();
      for(int i=0;i<100;i++) assertTrue(gate.admit(1));
      assertFalse(gate.admit(1));
    }
  }

  @Test void aggregateDepthStopsAllResortsBelowTheirIndividualHighWatermark() throws Exception {
    try (QueueDepthGate gate=gate(0,60_000)) {
      depths.set(new long[]{49,49,49,49,49,49,49,49,49,49}); gate.poll();
      assertFalse(gate.admit(1));
      depths.set(new long[10]); gate.poll();
      assertTrue(gate.admit(1));
    }
  }

  @Test void samplingFailureClosesGateEvenWhilePublishConnectionCouldBeHealthy() throws Exception {
    try (QueueDepthGate gate=new QueueDepthGate(new QueueDepthGate.Settings(true,100,50,10,0,60000,250),
        ()->{throw new java.io.IOException("monitor connection only");})) {
      gate.poll(); assertFalse(gate.admit(1));
    }
  }

  @Test void disabledGateAlwaysAdmits() throws Exception {
    QueueDepthGate gate = new QueueDepthGate(new QueueDepthGate.Settings(false, 100, 50, 10, 0, 1000, 250),
        () -> new long[] {1_000_000, 0, 0, 0, 0, 0, 0, 0, 0, 0});
    gate.poll();
    assertTrue(gate.admit(1));
    gate.close();
  }
}
