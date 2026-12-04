package skitrak.server;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Logger;
import skitrak.common.Env;
import skitrak.common.RabbitConfig;
import skitrak.common.Topology;

/** Sampled, fail-closed admission control. Local estimates reduce bursts, not a distributed quota.
 * Broker-side reject-publish policies provide the shared hard Ready bound across ingest nodes.
 */
public final class QueueDepthGate implements AutoCloseable {
  private static final Logger LOG = Logger.getLogger(QueueDepthGate.class.getName());

  /** Ready counts for resort.1 .. resort.N, index 0 = resort 1. */
  public interface DepthSource extends AutoCloseable {
    long[] sample() throws Exception;
    @Override default void close() { }
  }

  public static final class Settings {
    final boolean enabled;
    final long high, low, pollMs, maxWaitMs, staleMs, retryAfterMs, totalHigh, totalLow;
    public Settings(boolean enabled, long high, long low, long pollMs, long maxWaitMs, long staleMs, long retryAfterMs) {
      this(enabled, high, low, pollMs, maxWaitMs, staleMs, retryAfterMs, 400, 200);
    }
    public Settings(boolean enabled, long high, long low, long pollMs, long maxWaitMs, long staleMs, long retryAfterMs,
        long totalHigh, long totalLow) {
      if (totalHigh < 1 || totalLow < 0 || totalLow >= totalHigh) throw new IllegalArgumentException("Require 0 <= totalLow < totalHigh");
      this.totalHigh = totalHigh; this.totalLow = totalLow;
      if (high < 1 || low < 0 || low >= high) throw new IllegalArgumentException("Require 0 <= low < high");
      this.enabled = enabled; this.high = high; this.low = low; this.pollMs = pollMs;
      this.maxWaitMs = maxWaitMs; this.staleMs = staleMs; this.retryAfterMs = retryAfterMs;
    }
    public static Settings fromEnv() {
      long high = Env.longValue("BACKPRESSURE_HIGH_WATERMARK", 32, 1, 1_000_000);
      return new Settings(Env.bool("BACKPRESSURE_ENABLED", true), high,
          Env.longValue("BACKPRESSURE_LOW_WATERMARK", high / 2, 0, high - 1),
          Env.longValue("BACKPRESSURE_POLL_MS", 100, 10, 10_000),
          Env.longValue("BACKPRESSURE_MAX_WAIT_MS", 0, 0, 30_000),
          Env.longValue("BACKPRESSURE_STALE_MS", 2000, 100, 60_000),
          Env.longValue("BACKPRESSURE_RETRY_AFTER_MS", 250, 1, 30_000),
          Env.longValue("BACKPRESSURE_TOTAL_HIGH", 400, 1, 100_000),
          Env.longValue("BACKPRESSURE_TOTAL_LOW", 200, 0, 99_999));
    }
  }

  private final Settings settings;
  private final DepthSource source;
  private final ScheduledExecutorService poller;
  private final boolean[] closed = new boolean[Topology.RESORT_COUNT];
  private final long[] depth = new long[Topology.RESORT_COUNT];
  private long lastSampleNanos;
  private boolean everSampled, totalClosed;
  private final AtomicLong sampleFailures = new AtomicLong();
  public final LongAdder admittedImmediately = new LongAdder(), admittedAfterWait = new LongAdder(),
      rejected = new LongAdder(), waitNanos = new LongAdder();

  public QueueDepthGate(Settings settings, DepthSource source) {
    this.settings = settings;
    this.source = source;
    poller = Executors.newSingleThreadScheduledExecutor(task -> {
      Thread thread = new Thread(task, "queue-depth-gate");
      thread.setDaemon(true);
      return thread;
    });
  }

  public void start() {
    if (settings.enabled) poller.scheduleWithFixedDelay(this::poll, 0, settings.pollMs, TimeUnit.MILLISECONDS);
  }

  /** Visible for tests: one sampling round. */
  void poll() {
    long[] sample;
    try {
      sample = source.sample();
      if (sample == null || sample.length != Topology.RESORT_COUNT) throw new IllegalArgumentException("Incomplete depth sample");
      for (long value : sample) if (value < 0) throw new IllegalArgumentException("Negative depth");
    } catch (Exception failure) {
      synchronized (this) { everSampled = false; notifyAll(); }
      long count = sampleFailures.incrementAndGet();
      if (count <= 3 || (count & (count - 1)) == 0)
        LOG.warning("queue_depth_sample_failure exception=" + failure.getClass().getSimpleName() + " count=" + count);
      return;
    }
    synchronized (this) {
      long total = 0;
      for (int index = 0; index < closed.length && index < sample.length; index++) {
        depth[index] = sample[index];
        if (!closed[index] && sample[index] >= settings.high) closed[index] = true;
        else if (closed[index] && sample[index] <= settings.low) closed[index] = false;
        total += sample[index];
      }
      lastSampleNanos = System.nanoTime();
      everSampled = true;
      if (total >= settings.totalHigh) totalClosed = true;
      else if (total <= settings.totalLow) totalClosed = false;
      notifyAll();
    }
  }

  /**
   * Blocks while the resort's queue is above its limit, up to {@code maxWaitMs}.
   * @return true to publish now, false to reject the request with 429.
   */
  public boolean admit(int resortID) throws InterruptedException {
    if (!settings.enabled) return true;
    int index = resortID - 1;
    synchronized (this) {
      if (!blocked(index)) { reserve(index); admittedImmediately.increment(); return true; }
      long start = System.nanoTime();
      long deadline = start + TimeUnit.MILLISECONDS.toNanos(settings.maxWaitMs);
      while (blocked(index)) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) { waitNanos.add(System.nanoTime() - start); rejected.increment(); return false; }
        TimeUnit.NANOSECONDS.timedWait(this, remaining);
      }
      waitNanos.add(System.nanoTime() - start);
      reserve(index);
      admittedAfterWait.increment();
      return true;
    }
  }

  private boolean blocked(int index) {
    boolean fresh = everSampled && System.nanoTime() - lastSampleNanos <= TimeUnit.MILLISECONDS.toNanos(settings.staleMs);
    return !fresh || totalClosed || closed[index];
  }

  private void reserve(int index) {
    // Account locally for admitted work until the next sample. Other nodes still race; the broker
    // hard limit, not this estimate, enforces the shared bound.
    depth[index]++;
    if (depth[index] >= settings.high) closed[index] = true;
    long total = 0; for (long value : depth) total += value;
    if (total >= settings.totalHigh) totalClosed = true;
  }

  public long retryAfterMs() { return settings.retryAfterMs; }

  public synchronized java.util.Map<String, Object> metrics() {
    java.util.Map<String, Object> values = new java.util.LinkedHashMap<>();
    values.put("enabled", settings.enabled);
    values.put("highWatermark", settings.high);
    values.put("lowWatermark", settings.low);
    long total = 0; int closedCount = 0;
    for (int index = 0; index < depth.length; index++) { total += depth[index]; if (closed[index]) closedCount++; }
    values.put("estimatedReadyTotal", total);
    values.put("totalHighWatermark", settings.totalHigh);
    values.put("totalLowWatermark", settings.totalLow);
    values.put("totalClosed", totalClosed);
    values.put("freshSample", everSampled && System.nanoTime()-lastSampleNanos <= TimeUnit.MILLISECONDS.toNanos(settings.staleMs));
    values.put("closedResorts", closedCount);
    values.put("sampleAgeMs", everSampled ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastSampleNanos) : -1);
    values.put("sampleFailures", sampleFailures.get());
    values.put("admittedImmediately", admittedImmediately.sum());
    values.put("admittedAfterWait", admittedAfterWait.sum());
    values.put("rejected", rejected.sum());
    values.put("totalWaitMs", TimeUnit.NANOSECONDS.toMillis(waitNanos.sum()));
    return values;
  }

  @Override public void close() {
    poller.shutdownNow();
    synchronized (this) { everSampled = false; notifyAll(); }
    try { source.close(); } catch (Exception ignored) { }
  }

  /** Dedicated broker connection; passive declares read Ready counts without changing topology. */
  public static final class RabbitDepthSource implements DepthSource {
    private final String name;
    private Connection connection;
    private Channel channel;
    public RabbitDepthSource(String name) { this.name = name; }
    @Override public synchronized long[] sample() throws Exception {
      try {
        if (channel == null || !channel.isOpen()) {
          close();
          com.rabbitmq.client.ConnectionFactory factory = RabbitConfig.fromEnv().newFactory();
          factory.setChannelRpcTimeout(2000);
          connection = factory.newConnection(name);
          channel = connection.createChannel();
        }
        long[] ready = new long[Topology.RESORT_COUNT];
        for (int resort = 1; resort <= ready.length; resort++)
          ready[resort - 1] = channel.queueDeclarePassive("resort." + resort).getMessageCount();
        return ready;
      } catch (Exception failure) {
        close();
        throw failure;
      }
    }
    @Override public synchronized void close() {
      if (connection != null) { try { connection.abort(); } catch (RuntimeException ignored) { } }
      connection = null; channel = null;
    }
  }
}
