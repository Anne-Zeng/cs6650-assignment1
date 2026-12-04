import static org.junit.Assert.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class BackpressureTest {
  @Test public void retryAfterHintIsNeverShortenedByFallbackCap() {
    BackpressureController controller=new BackpressureController(8,1,100,2000,120000);
    assertTrue(controller.backoffMs(10000)>=10000);
  }

  @Test public void waitingForPermitRespectsEventDeadline() throws Exception {
    BackpressureController controller=new BackpressureController(1);
    controller.acquire();
    try { assertFalse(controller.acquire(System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(30))); }
    finally { controller.release(false,true); }
  }

  @Test public void freshEventsShareOnlyTheirOwnResortsRetryHint() throws Exception {
    BackpressureController controller = new BackpressureController(8);
    assertTrue(controller.acquire(1, Long.MAX_VALUE));
    controller.release(1,429,500);
    assertTrue(controller.acquire(2, System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(100)));
    controller.release(2,201,0);
    assertFalse(controller.acquire(1, System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(30)));
  }

  @Test public void limitDecreasesMultiplicativelyOnBackpressureAndRecoversAdditively() throws Exception {
    BackpressureController controller = new BackpressureController(100, 4, 0, 2000, 60_000);
    controller.acquire();
    controller.release(true, false);
    assertEquals(75, controller.limit());
    for (int i = 0; i < 20; i++) { controller.acquire(); controller.release(true, false); }
    assertEquals(4, controller.limit());
    assertEquals(4, controller.lowestLimit());
    for (int i = 0; i < 4; i++) { controller.acquire(); controller.release(false, true); }
    assertEquals(5, controller.limit());
  }

  @Test public void permitsBlockAtTheLimit() throws Exception {
    BackpressureController controller = new BackpressureController(2, 1, 0, 2000, 60_000);
    controller.acquire();
    controller.acquire();
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> third = executor.submit(() -> { controller.acquire(); return null; });
      Thread.sleep(100);
      assertFalse(third.isDone());
      controller.release(false, true);
      third.get(2, TimeUnit.SECONDS);
    } finally { executor.shutdownNow(); }
  }

  @Test public void throttledEventIsRetriedWithoutUsingTheFailureBudget() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    AtomicInteger received = new AtomicInteger();
    server.createContext("/", exchange -> {
      exchange.getRequestBody().readAllBytes();
      int status = received.incrementAndGet() <= 8 ? 429 : 201; // More 429s than the 5-retry budget.
      if (status == 429) exchange.getResponseHeaders().set("X-Retry-After-Ms", "10");
      exchange.sendResponseHeaders(status, -1);
      exchange.close();
    });
    server.start();
    try (HttpTransport transport = new HttpTransport(1)) {
      BackpressureController controller = new BackpressureController(4, 1, 0, 50, 10_000);
      AtomicInteger success = new AtomicInteger(), failed = new AtomicInteger();
      BlockingQueue<SwipeEvent> queue = new ArrayBlockingQueue<>(1);
      queue.add(new SwipeEvent(1, 2026, 1, 123, 217, 21));
      new SwipeSender(queue, transport, "http://127.0.0.1:" + server.getAddress().getPort(),
          success, failed, 1, new SwipeMetrics(), controller).run();
      assertEquals(1, success.get());
      assertEquals(0, failed.get());
      assertEquals(9, received.get());
      assertEquals(8, controller.backpressureResponses());
      assertEquals(1, controller.lowestLimit());
    } finally { server.stop(0); }
  }

  @Test public void persistentBackpressureFailsAfterTheDeadline() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      exchange.getRequestBody().readAllBytes();
      exchange.getResponseHeaders().set("X-Retry-After-Ms", "20");
      exchange.sendResponseHeaders(429, -1);
      exchange.close();
    });
    server.start();
    try (HttpTransport transport = new HttpTransport(1)) {
      BackpressureController controller = new BackpressureController(4, 1, 0, 50, 200);
      AtomicInteger success = new AtomicInteger(), failed = new AtomicInteger();
      BlockingQueue<SwipeEvent> queue = new ArrayBlockingQueue<>(1);
      queue.add(new SwipeEvent(1, 2026, 1, 123, 217, 21));
      long start = System.nanoTime();
      new SwipeSender(queue, transport, "http://127.0.0.1:" + server.getAddress().getPort(),
          success, failed, 1, new SwipeMetrics(), controller).run();
      assertEquals(1, failed.get());
      assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2_000);
    } finally { server.stop(0); }
  }
}
