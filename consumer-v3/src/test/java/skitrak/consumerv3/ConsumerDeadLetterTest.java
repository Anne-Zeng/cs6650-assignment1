package skitrak.consumerv3;

import static org.junit.Assert.*;

import com.rabbitmq.client.*;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import skitrak.common.*;

/** A message that can never succeed must be dead-lettered, not stall its resort. */
public class ConsumerDeadLetterTest {
  @Rule public TemporaryFolder temporary = new TemporaryFolder();
  private final Map<String, String> saved = new HashMap<>();

  @Before public void smallFastBatches() {
    set("STORE_BATCH_SIZE", "4"); set("STORE_BATCH_WAIT_MS", "20"); set("ACK_BATCH_SIZE", "1"); set("RETRY_ATTEMPTS", "2");
  }

  @After public void restore() {
    saved.forEach((key, value) -> { if (value == null) System.clearProperty(key); else System.setProperty(key, value); });
  }

  @Test public void invalidAndConflictingMessagesAreDeadLetteredWhileTheResortKeepsFlowing() throws Exception {
    FakeBroker broker = new FakeBroker();
    Path directory = temporary.newFolder().toPath();
    try (ConsumerRuntime runtime = new ConsumerRuntime(new ConsumerConfig(directory), (factory, name) -> broker.connection())) {
      runtime.start();
      awaitHealthy(runtime);
      SwipeMessage first = event("7", 100);
      SwipeMessage conflict = Json.decode(Json.encode(first), SwipeMessage.class);
      conflict.vertical = 300; // Same eventId, different payload: can never be applied.
      broker.deliver("resort.1", 1, Json.encode(first));
      broker.deliver("resort.1", 2, "{not json");
      broker.deliver("resort.1", 3, Json.encode(conflict));
      broker.deliver("resort.1", 4, Json.encode(event("8", 200)));
      awaitSettled(broker, 4);

      assertEquals(Arrays.asList(2L, 3L), broker.deadLettered);
      assertEquals(Arrays.asList(1L, 4L), broker.acks);
      assertTrue("Dead-lettering must not pause or unhealthy the resort", runtime.healthy());
      assertEquals(2L, runtime.metrics().get("deadLettered"));
      assertEquals(2L, runtime.metrics().get("processed"));
      assertEquals(0L, runtime.metrics().get("inFlight"));

      // Later swipes for the same resort still flow.
      broker.deliver("resort.1", 5, Json.encode(event("7", 60)));
      awaitSettled(broker, 5);
      assertEquals(Arrays.asList(1L, 4L, 5L), broker.acks);
      LeaderboardSnapshot board = runtime.snapshot(1, "1");
      assertEquals("8", board.top.get(0).skierID);
      assertEquals("7", board.top.get(1).skierID);
      assertEquals(160, board.top.get(1).vertical);
    }
  }

  @Test public void messageForAnotherResortIsDeadLetteredNotRetriedForever() throws Exception {
    FakeBroker broker = new FakeBroker();
    try (ConsumerRuntime runtime = new ConsumerRuntime(new ConsumerConfig(temporary.newFolder().toPath()),
        (factory, name) -> broker.connection())) {
      runtime.start();
      awaitHealthy(runtime);
      SwipeMessage wrong = event("7", 100);
      wrong.resortID = "2";
      broker.deliver("resort.1", 1, Json.encode(wrong));
      awaitSettled(broker, 1);
      assertEquals(Collections.singletonList(1L), broker.deadLettered);
      assertTrue(runtime.healthy());
    }
  }

  @Test public void fullJournalResumesWithoutReconnectOrDeadLetter() throws Exception {
    set("JOURNAL_MAX_PENDING_PER_RESORT", "1");
    FakeBroker broker = new FakeBroker();
    Path directory = temporary.newFolder().toPath();
    try (ConsumerRuntime runtime = new ConsumerRuntime(new ConsumerConfig(directory), (f,n) -> broker.connection())) {
      runtime.start();
      awaitHealthy(runtime);
      broker.deliver("resort.1", 1, Json.encode(event("7",100)));
      awaitSettled(broker, 1);
      broker.deliver("resort.1", 2, Json.encode(event("8",100)));
      Thread.sleep(500); // exceeds the configured transient retry window
      assertEquals(Collections.singletonList(1L), broker.acks);
      try (java.sql.Connection db = java.sql.DriverManager.getConnection("jdbc:sqlite:"+directory.resolve("resort-1.db"));
           java.sql.Statement sql = db.createStatement()) {
        assertEquals(1, sql.executeUpdate("DELETE FROM pending_writes"));
      }
      awaitSettled(broker, 2);
      assertTrue(broker.deadLettered.isEmpty());
      assertEquals(0L, runtime.metrics().get("reconnects"));
    }
  }

  @Test public void storageFailureNeverQuarantinesValidSwipes() throws Exception {
    FakeBroker broker = new FakeBroker();
    Path directory = temporary.newFolder().toPath();
    try (ConsumerRuntime runtime = new ConsumerRuntime(new ConsumerConfig(directory), (factory,name)->broker.connection())) {
      try (java.sql.Connection db=java.sql.DriverManager.getConnection("jdbc:sqlite:"+directory.resolve("resort-1.db"));
           java.sql.Statement sql=db.createStatement()) {
        sql.execute("CREATE TRIGGER fail_totals BEFORE INSERT ON totals BEGIN SELECT RAISE(ABORT,'injected storage error'); END");
      }
      runtime.start(); awaitHealthy(runtime);
      broker.deliver("resort.1",1,Json.encode(event("7",100)));
      long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
      while (((Number)runtime.metrics().get("failedAttempts")).longValue()<4 && System.nanoTime()<deadline) Thread.sleep(5);
      assertTrue(((Number)runtime.metrics().get("failedAttempts")).longValue()>=4);
      assertTrue(broker.deadLettered.isEmpty()); assertTrue(broker.acks.isEmpty());
      assertEquals(0L,runtime.metrics().get("processed"));
    }
  }

  @Test public void originalIsNotAckedBeforeQuarantineConfirm() throws Exception {
    FakeBroker broker=new FakeBroker(); broker.releaseParking=new CountDownLatch(1);
    try (ConsumerRuntime runtime=new ConsumerRuntime(new ConsumerConfig(temporary.newFolder().toPath()),(f,n)->broker.connection())) {
      runtime.start(); awaitHealthy(runtime); broker.deliver("resort.1",1,"bad json");
      assertTrue(broker.parkingEntered.await(5,TimeUnit.SECONDS));
      assertTrue(broker.allAcks.isEmpty()); assertEquals(0L,runtime.metrics().get("deadLettered"));
      broker.releaseParking.countDown(); awaitSettled(broker,1);
      assertEquals(Collections.singletonList(1L),broker.allAcks);
    } finally { broker.releaseParking.countDown(); }
  }

  @Test public void mixedQuarantineAndBatchedAcksSettleEachDeliveryExactlyOnce() throws Exception {
    set("ACK_BATCH_SIZE","2");
    FakeBroker broker=new FakeBroker();
    try (ConsumerRuntime runtime=new ConsumerRuntime(new ConsumerConfig(temporary.newFolder().toPath()),(f,n)->broker.connection())) {
      runtime.start(); awaitHealthy(runtime);
      broker.deliver("resort.1",1,Json.encode(event("7",100)));
      broker.deliver("resort.1",2,"bad json");
      broker.deliver("resort.1",3,Json.encode(event("8",100)));
      broker.deliver("resort.1",4,Json.encode(event("9",100)));
      awaitSettled(broker,4);
      assertEquals(4,new HashSet<>(broker.allAcks).size());
      assertEquals(Collections.singletonList(2L),broker.deadLettered);
      assertEquals(3L,runtime.metrics().get("processed")); assertEquals(0L,runtime.metrics().get("inFlight"));
    }
  }

  private void set(String key, String value) {
    saved.put(key, System.getProperty(key));
    System.setProperty(key, value);
  }

  private static void awaitHealthy(ConsumerRuntime runtime) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!runtime.healthy() && System.nanoTime() < deadline) Thread.sleep(5);
    assertTrue(runtime.healthy());
  }

  private static void awaitSettled(FakeBroker broker, int count) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (broker.allAcks.size() < count && System.nanoTime() < deadline) Thread.sleep(5);
    assertEquals(count, broker.allAcks.size());
  }

  private static SwipeMessage event(String skier, int vertical) {
    SwipeMessage event = new SwipeMessage();
    event.eventId = UUID.randomUUID().toString();
    event.resortID = "1"; event.dayID = "1"; event.skierID = skier; event.liftID = "1";
    event.vertical = vertical; event.time = 10; event.timestamp = Instant.now().toString(); event.serverId = "test";
    return event;
  }

  /** Immediate confirms; records acks and requeue=false rejections (the dead-letter path). */
  static final class FakeBroker {
    final Map<String, DeliverCallback> callbacks = new ConcurrentHashMap<>();
    final List<Long> acks = new CopyOnWriteArrayList<>();
    final List<Long> deadLettered = new CopyOnWriteArrayList<>();
    final List<Long> allAcks = new CopyOnWriteArrayList<>();
    final Set<Long> outstanding = new java.util.concurrent.ConcurrentSkipListSet<>();
    final CountDownLatch parkingEntered = new CountDownLatch(1);
    volatile CountDownLatch releaseParking = new CountDownLatch(0);
    final List<Long> requeued = new CopyOnWriteArrayList<>();

    void deliver(String queue, long tag, String body) throws java.io.IOException {
      outstanding.add(tag);
      callbacks.get(queue).handle("tag", new Delivery(new Envelope(tag, false, Topology.SWIPE_EXCHANGE, queue),
          new AMQP.BasicProperties.Builder().messageId("m" + tag).build(), body.getBytes(StandardCharsets.UTF_8)));
    }

    Connection connection() {
      AtomicBoolean open = new AtomicBoolean(true);
      return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
          (proxy, method, args) -> {
            switch (method.getName()) {
              case "isOpen": return open.get();
              case "abort": case "close": open.set(false); return null;
              case "createChannel": return channel(open);
              default: return empty(method.getReturnType());
            }
          });
    }

    private Channel channel(AtomicBoolean open) {
      AtomicBoolean parking = new AtomicBoolean();
      return (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(), new Class<?>[] {Channel.class},
          (proxy, method, args) -> {
            switch (method.getName()) {
              case "isOpen": return open.get();
              case "basicConsume": callbacks.put((String) args[0], (DeliverCallback) args[2]); return "tag";
              case "basicAck":
                long tag = (Long) args[0];
                List<Long> settled=new ArrayList<>();
                for(long pending:outstanding) if(pending==tag || ((Boolean)args[1] && pending<=tag)) settled.add(pending);
                if(settled.isEmpty()) throw new AssertionError("Unknown/duplicate ACK tag " + tag);
                for(long pending:settled) { outstanding.remove(pending); if(!deadLettered.contains(pending)) acks.add(pending); allAcks.add(pending); }
                return null;
              case "basicPublish":
                parking.set(Topology.DEAD_EXCHANGE.equals(args[0]));
                if (parking.get()) {
                  assertTrue((Boolean)args[2]);
                  AMQP.BasicProperties props=(AMQP.BasicProperties)args[3];
                  assertEquals(Integer.valueOf(2),props.getDeliveryMode());
                  deadLettered.add(Long.parseLong(props.getMessageId().substring(1)));
                }
                return null;
              case "waitForConfirmsOrDie":
                if(parking.get()) { parkingEntered.countDown(); if(!releaseParking.await(5,TimeUnit.SECONDS)) throw new java.io.IOException("confirm deadline"); }
                return null;
              case "basicNack":
                if ((Boolean) args[2]) requeued.add((Long) args[0]); else deadLettered.add((Long) args[0]);
                return null;
              case "queueDeclarePassive":
                return Proxy.newProxyInstance(AMQP.Queue.DeclareOk.class.getClassLoader(), new Class<?>[] {AMQP.Queue.DeclareOk.class},
                    (p, m, a) -> m.getName().equals("getQueue") ? args[0] : empty(m.getReturnType()));
              default: return empty(method.getReturnType());
            }
          });
    }

    static Object empty(Class<?> type) {
      if (type == boolean.class) return false;
      if (type == int.class) return 0;
      if (type == long.class) return 0L;
      return null;
    }
  }
}
