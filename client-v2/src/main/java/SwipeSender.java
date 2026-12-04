import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.Instant;
import java.util.function.Supplier;
//SwipeSender removes events from the queue and sends them through the shared HttpTransport,
// applying application-level retries.
//发送任务 SwipeSender：从队列取事件，通过共享的 HttpClient 发给 Tomcat。
//首次发送之外，再尝试最多 5 次。
//计数也很重要：同一条事件即使尝试了多次，最终也只计为 一次成功或一次失败。
// 网络超时时，服务器可能已经收到事件；同一 SwipeEvent 的 UUID 在所有重试中保持不变。
public class SwipeSender implements Runnable {

  private final Supplier<SwipeEvent> nextEvent;
  private final HttpTransport client;
  private final String baseUrl;
  private final AtomicInteger successful;
  private final AtomicInteger failed;
  private final int maxEvents;
  private final SwipeMetrics metrics;
  // 主线程在提交任务前创建；当前任务独占写入。
  private final AttemptBuffer attemptBuffer;
  // 所有发送线程共享：收到 429 时降低并发，成功时缓慢恢复（AIMD）。
  private final BackpressureController backpressure;

  public SwipeSender(BlockingQueue<SwipeEvent> queue,
      HttpTransport client,
      String baseUrl,
      AtomicInteger successful,
      AtomicInteger failed,
      int maxEvents,
      SwipeMetrics metrics) {
    this(queue, client, baseUrl, successful, failed, maxEvents, metrics,
        new BackpressureController(1_000_000));
  }

  public SwipeSender(BlockingQueue<SwipeEvent> queue,
      HttpTransport client,
      String baseUrl,
      AtomicInteger successful,
      AtomicInteger failed,
      int maxEvents,
      SwipeMetrics metrics,
      BackpressureController backpressure) {
    this(queue::poll, client, baseUrl, successful, failed, maxEvents, metrics, backpressure);
  }

  SwipeSender(Supplier<SwipeEvent> nextEvent, HttpTransport client, String baseUrl,
      AtomicInteger successful, AtomicInteger failed, int maxEvents, SwipeMetrics metrics,
      BackpressureController backpressure) {
    this.backpressure = backpressure;
    this.nextEvent = nextEvent;
    this.client = client;
    this.baseUrl = baseUrl;
    this.successful = successful;
    this.failed = failed;
    this.maxEvents = maxEvents;
    this.metrics = metrics;
    this.attemptBuffer = metrics.getMode() == SwipeMetrics.Mode.BUFFERED
        ? metrics.createTaskBuffer() : null;
  }

  //queue.poll()：把“取出”和“移除”作为一次线程安全操作完成
  @Override
  public void run() {
    for (int sent = 0; sent < maxEvents; sent++) {
      SwipeEvent event = nextEvent.get();

      if (event == null) {
        return;
      }

      //取出后，当前线程负责这条事件的发送和重试
      try {
        if (sendWithRetries(event)) {
          successful.incrementAndGet();
        } else {
          failed.incrementAndGet();
        }
      } catch (InterruptedException e) {
        failed.incrementAndGet();
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  //每次尝试记录一行，包括重试。退避等待时间不算入单次请求延迟。 没有收到响应时，responseTimestamp 表示该尝试结束的时间
  static boolean isRetryable(int status) {
    return status == 0 || status == 408 || status == 429 || status == 500
        || status == 502 || status == 503 || status == 504;
  }

  // 429 = 服务器背压（队列超过水位）：按服务器提示等待后重试，不占用 5 次失败重试额度，
  // 但受每个事件的背压截止时间限制。其他可重试失败仍按原逻辑：最多重试 5 次（共 6 次尝试）。
  private boolean sendWithRetries(SwipeEvent event)
      throws InterruptedException {
    int failures = 0;
    boolean retry = false;
    long backpressureDeadline = 0;
    while (true) {
      if (Thread.currentThread().isInterrupted()) {
        throw new InterruptedException("Sender interrupted");
      }
      // 对照模式保持原 Instant 记录方式；off 连测量时钟调用也省略。
      boolean shared = metrics.getMode() == SwipeMetrics.Mode.SHARED;
      boolean enabled = metrics.getMode() != SwipeMetrics.Mode.OFF;

      // 0 表示没有收到 HTTP 响应，不是真实 HTTP 状态码。
      int statusCode = 0;
      long retryAfterMs = -1;
      // 并发许可的等待不计入单次请求延迟。
      if (!backpressure.acquire(event.getResortID(), backpressureDeadline == 0 ? Long.MAX_VALUE : backpressureDeadline)) {
        backpressure.recordDeadlineFailure(); return false;
      }
      Instant sentAt = shared ? Instant.now() : null;
      long sentMillis = attemptBuffer != null ? System.currentTimeMillis() : 0;
      long start = enabled ? System.nanoTime() : 0;
      try {//把事件转换成 HTTP 请求并发送
        HttpTransport.Response response = client.postForResponse(
            baseUrl + event.path(), event.body(), retry, event.getEventId());
        statusCode = response.status;
        retryAfterMs = response.retryAfterMs;
      } catch (java.io.IOException e) {
        // 记录此次网络失败，然后按原逻辑重试。
      } finally {
        backpressure.release(event.getResortID(), statusCode, retryAfterMs);
        if (enabled) {
          long latencyNanos = System.nanoTime() - start;
          if (attemptBuffer != null) {
            attemptBuffer.record(sentMillis, System.currentTimeMillis(),
                latencyNanos, statusCode, event.getResortID());
          } else {
            metrics.record(sentAt, Instant.now(), latencyNanos,
                statusCode, event.getResortID());
          }
        }
      }
      retry = true;
      // EC2 返回 201->SwipeSender 增加成功计数，并记录测量数据->SwipeMetrics
      if (statusCode == 201) {
        return true;
      }
      if (statusCode == 429) {
        long now = System.nanoTime();
        if (backpressureDeadline == 0) {
          backpressureDeadline = now + backpressure.deadlineMs() * 1_000_000L;
        }
        if (now >= backpressureDeadline) {
          backpressure.recordDeadlineFailure();
          return false;
        }
        long waitStart = System.nanoTime();
        long remainingMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(backpressureDeadline-System.nanoTime());
        long delayMs = backpressure.backoffMs(retryAfterMs);
        if (delayMs >= remainingMs) { backpressure.recordDeadlineFailure(); return false; }
        Thread.sleep(delayMs);
        backpressure.recordBackoff(System.nanoTime() - waitStart);
        continue;
      }
      if (!isRetryable(statusCode) || failures >= 5) return false;
      Thread.sleep((100L << failures) + java.util.concurrent.ThreadLocalRandom.current().nextLong(50));
      failures++;
    }
  }
}
