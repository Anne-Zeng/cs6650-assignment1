import static org.junit.Assert.*;
import org.junit.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class Assignment3ClientTest {
 @Test public void onDemandEventsMatchTheSeededPreparedWorkload() {
   java.util.concurrent.BlockingQueue<SwipeEvent> prepared = new java.util.concurrent.ArrayBlockingQueue<>(64);
   new SwipeGenerator(prepared, 64, 10, 2026, 1, 6650).run();
   SwipeGenerator.Sequence lazy = new SwipeGenerator.Sequence(64, 10, 2026, 1, 6650);
   for (int i = 64; i > 0; i--) {
     assertEquals(i, lazy.remaining());
     SwipeEvent expected = prepared.remove(), actual = lazy.next();
     assertEquals(expected.path(), actual.path());
     assertEquals(expected.body(), actual.body());
   }
   assertNull(lazy.next());
   assertEquals(0, lazy.remaining());
 }
 @Test public void metricsAreLoggedAndPersistedDeltaIsChecked()throws Exception {
   AtomicLong count=new AtomicLong(5);HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
   String daily = "\"yesterdayByResort\":{\"date\":\"2026-11-26\",\"lastUpdatedAt\":\"2026-11-27T01:00:00Z\"," +
       "\"resorts\":[{\"resort_id\":2,\"swipes\":3,\"vertical\":501}]}";
   server.createContext("/analytics/metrics",e->{byte[] body=("{"+daily+",\"persistedEvents\":{\"count\":"+count.get()+"}}").getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(200,body.length);e.getResponseBody().write(body);e.close();});server.start();Path dir=Files.createTempDirectory("a3-metrics-");
   try{PersistedMetricsReporter p=new PersistedMetricsReporter("http://127.0.0.1:"+server.getAddress().getPort(),dir);p.begin();count.set(8);p.finish(3);assertTrue(Files.exists(dir.resolve("analytics-results.json")));try{p.finish(4);fail("mismatched persisted count accepted");}catch(IllegalStateException expected){assertTrue(expected.getMessage().contains("delta"));}}
   finally{server.stop(0);Files.deleteIfExists(dir.resolve("database-before.json"));Files.deleteIfExists(dir.resolve("analytics-results.json"));Files.deleteIfExists(dir);}
 }
 @Test public void drainIncludesDatabaseJournalAndDeadLetterNotifications() {
   com.google.gson.JsonObject m=com.google.gson.JsonParser.parseString("{\"healthy\":true,\"processed\":1,\"queueReady\":0,\"pendingOutbox\":0,\"inFlight\":0,\"queueMetricsUpdatedAt\":1,\"queueMetricsAgeMs\":0,\"persistenceEnabled\":true,\"pendingDatabaseWrites\":1,\"pendingFailedWriteNotifications\":0}").getAsJsonObject();
   assertFalse(DrainVerifier.idle(m));m.addProperty("pendingDatabaseWrites",0);assertTrue(DrainVerifier.idle(m));m.addProperty("pendingFailedWriteNotifications",1);assertFalse(DrainVerifier.idle(m));m.remove("pendingDatabaseWrites");try{DrainVerifier.idle(m);fail("Missing A3 fields accepted");}catch(IllegalStateException expected){}
 }
 @Test public void pacingWaitHonorsThePermitDeadline()throws Exception {
   System.setProperty("skitrak.targetRps","2");
   try{BackpressureController b=new BackpressureController(2);assertTrue(b.acquire(Long.MAX_VALUE));b.release(false,true);long start=System.nanoTime();assertFalse(b.acquire(start+TimeUnit.MILLISECONDS.toNanos(25)));assertTrue(System.nanoTime()-start<TimeUnit.MILLISECONDS.toNanos(300));}
   finally{System.clearProperty("skitrak.targetRps");}
 }
}
