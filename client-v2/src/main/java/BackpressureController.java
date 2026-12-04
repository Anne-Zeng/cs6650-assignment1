import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Client half of backpressure: an AIMD limit on in-flight swipe POSTs shared by all sender threads.
 *
 * <p>The server answers 429 when RabbitMQ queues are above their watermark. Each 429 cuts the
 * allowed concurrency multiplicatively (at most once per {@code decreaseIntervalMs}); every
 * {@code limit} successes raise it by one. The client therefore converges on the rate the
 * consumer can actually complete instead of piling work into the broker.
 */
public final class BackpressureController {
  private final int maxLimit;
  private final int minLimit;
  private final long decreaseIntervalNanos;
  private final long maxRetryAfterMs;
  private final long deadlineMs;
  private final long pacingNanos;
  private long nextAttempt;
  private final long[] resortNotBefore = new long[11];
  private int limit;
  private int inFlight;
  private int successesSinceIncrease;
  private long lastDecreaseNanos;
  private int lowestLimit;
  private final LongAdder backpressureResponses = new LongAdder();
  private final LongAdder backpressureWaitNanos = new LongAdder();
  private final LongAdder permitWaitNanos = new LongAdder();
  private final AtomicLong deadlineFailures = new AtomicLong();

  public BackpressureController(int maxLimit) {
    this(maxLimit, Math.max(1, Math.min(8, maxLimit)), 100,
        Long.getLong("skitrak.maxRetryAfterMs", 2_000L), Long.getLong("skitrak.backpressureDeadlineMs", 120_000L));
  }

  public BackpressureController(int maxLimit, int minLimit, long decreaseIntervalMs, long maxRetryAfterMs, long deadlineMs) {
    if (maxLimit < 1 || minLimit < 1 || minLimit > maxLimit) throw new IllegalArgumentException("Require 1 <= min <= max");
    double rps=Double.parseDouble(System.getProperty("skitrak.targetRps",System.getenv().getOrDefault("CLIENT_TARGET_RPS","0")));
    if(!Double.isFinite(rps)||rps<0)throw new IllegalArgumentException("Target RPS must be finite and nonnegative");
    pacingNanos=rps==0?0:Math.max(1,(long)Math.ceil(1e9/rps));
    this.maxLimit = maxLimit;
    this.minLimit = minLimit;
    this.decreaseIntervalNanos = TimeUnit.MILLISECONDS.toNanos(decreaseIntervalMs);
    this.maxRetryAfterMs = maxRetryAfterMs;
    this.deadlineMs = deadlineMs;
    this.limit = maxLimit;
    this.lowestLimit = maxLimit;
    this.lastDecreaseNanos = System.nanoTime() - decreaseIntervalNanos;
  }

  /** Blocks until fewer than {@code limit} requests are in flight. */
  public void acquire() throws InterruptedException { acquire(Long.MAX_VALUE); }

  public boolean acquire(long deadlineNanos) throws InterruptedException {
    return acquire(0, deadlineNanos);
  }

  boolean acquire(int resort, long deadlineNanos) throws InterruptedException {
    long start = System.nanoTime();
    try {
      long slot;
      synchronized (this) {
        while (true) {
          long now = System.nanoTime();
          long cooldown = resortNotBefore[resort] - now;
          if (cooldown <= 0 && inFlight < limit) break;
          if (cooldown > 0 && deadlineNanos == Long.MAX_VALUE)
            deadlineNanos = now + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
          long remaining = deadlineNanos == Long.MAX_VALUE ? Long.MAX_VALUE : deadlineNanos-now;
          if (remaining <= 0) return false;
          if (cooldown > 0) remaining = Math.min(remaining, cooldown);
          if (remaining == Long.MAX_VALUE) wait();
          else TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        long now = System.nanoTime();
        slot = pacingNanos == 0 ? now : Math.max(now, nextAttempt);
        if (slot >= deadlineNanos) return false;
        if (pacingNanos > 0) nextAttempt = slot + pacingNanos;
        inFlight++;
      }
      // Each paced sender reserves its own start time. A late timer wakeup does
      // not move every subsequent request or wake all 128 senders for one slot.
      boolean acquired = false;
      try {
        if (pacingNanos > 0) TimeUnit.NANOSECONDS.sleep(slot - System.nanoTime());
        acquired = deadlineNanos == Long.MAX_VALUE || System.nanoTime() < deadlineNanos;
        return acquired;
      } finally {
        if (!acquired) release(false, false);
      }
    } finally {
      permitWaitNanos.add(System.nanoTime() - start);
    }
  }

  /** Releases a permit and adapts the limit from the outcome of that attempt. */
  public synchronized void release(boolean backpressure, boolean success) {
    inFlight--;
    long now = System.nanoTime();
    if (backpressure) {
      backpressureResponses.increment();
      if (now - lastDecreaseNanos >= decreaseIntervalNanos) {
        limit = Math.max(minLimit, (int) (limit * 0.75));
        lowestLimit = Math.min(lowestLimit, limit);
        lastDecreaseNanos = now;
        successesSinceIncrease = 0;
      }
    } else if (success && limit < maxLimit && ++successesSinceIncrease >= limit) {
      limit++;
      successesSinceIncrease = 0;
    }
    notifyAll();
  }

  synchronized void release(int resort, int status, long retryAfterMs) {
    if (status == 429) {
      // Share the hint with new events for this resort, including those still
      // waiting for permits. Other resorts can continue using the global pool.
      long delay = retryAfterMs > 0 ? retryAfterMs : 250;
      long nanos = Math.min(Long.MAX_VALUE / 2, TimeUnit.MILLISECONDS.toNanos(delay));
      resortNotBefore[resort] = Math.max(resortNotBefore[resort], System.nanoTime() + nanos);
    }
    release(status == 429, status == 201);
  }

  /** Server hint (X-Retry-After-Ms / Retry-After), capped, with up to 50% jitter. */
  public long backoffMs(long retryAfterMs) {
    long base = retryAfterMs > 0 ? retryAfterMs : Math.max(10, Math.min(maxRetryAfterMs, 250));
    long jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(base / 2 + 1);
    return base + Math.min(jitter, Long.MAX_VALUE - base);
  }

  public void recordBackoff(long nanos) { backpressureWaitNanos.add(nanos); }
  public void recordDeadlineFailure() { deadlineFailures.incrementAndGet(); }
  public long deadlineMs() { return deadlineMs; }
  public synchronized int limit() { return limit; }
  public synchronized int lowestLimit() { return lowestLimit; }
  public long backpressureResponses() { return backpressureResponses.sum(); }

  public synchronized void printSummary() {
    System.out.println("\n--- Client backpressure (server 429 = queue above watermark) ---");
    System.out.println("Backpressure responses (429): " + backpressureResponses.sum());
    System.out.printf("Backoff time across threads: %.3f s; permit wait across threads: %.3f s%n",
        backpressureWaitNanos.sum() / 1e9, permitWaitNanos.sum() / 1e9);
    System.out.println("Concurrency limit: max=" + maxLimit + ", lowest=" + lowestLimit + ", final=" + limit);
    System.out.println("Events failed after backpressure deadline (" + deadlineMs + " ms): " + deadlineFailures.get());
  }
}
