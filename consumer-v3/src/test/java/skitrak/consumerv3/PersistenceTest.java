package skitrak.consumerv3;
import static org.junit.Assert.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.*;
import skitrak.common.SwipeMessage;

public class PersistenceTest {
 @Rule public TemporaryFolder dir=new TemporaryFolder();
 static SwipeMessage event(int skier){SwipeMessage e=new SwipeMessage();e.eventId=UUID.randomUUID().toString();e.resortID="1";e.dayID="1";e.skierID=""+skier;e.liftID="1";e.vertical=167;e.time=1;e.timestamp=Instant.now().toString();e.serverId="test";return e;}
 @Test public void journalIsAtomicDurableAndIdempotent()throws Exception {
   java.nio.file.Path path=dir.newFolder().toPath();SwipeMessage e=event(1);
   try(ConsumerStore s=new ConsumerStore(path,"1",20)){s.apply(e);assertEquals(1,s.pendingWrites());assertTrue(s.apply(e).duplicate);assertEquals(1,s.pendingWrites());}
   try(ConsumerStore s=new ConsumerStore(path,"1",20)){assertEquals(e.eventId,s.pendingWrites(1).get(0).event().eventId);s.completeWrites(s.pendingWrites(1));assertEquals(0,s.pendingWrites());assertTrue(s.apply(e).duplicate);assertEquals(0,s.pendingWrites());}
 }
 @Test public void failedTransactionCannotLeavePartialJournal()throws Exception {
   try(ConsumerStore s=new ConsumerStore(dir.newFolder().toPath(),"1",20)){SwipeMessage e=event(1),conflict=event(2);conflict.eventId=e.eventId;assertThrows(ConsumerStore.ConflictingEventException.class,()->s.applyBatch(Arrays.asList(e,conflict)));assertEquals(0,s.pendingWrites());assertEquals(0,s.processed());assertEquals(0,s.pendingOutbox());}
 }
 @Test public void journalCapacityAppliesBackpressureWithoutPoisoning()throws Exception {
   System.setProperty("JOURNAL_MAX_PENDING_PER_RESORT","1");
   try(ConsumerStore s=new ConsumerStore(dir.newFolder().toPath(),"1",20)){s.apply(event(1));assertEquals("53000",assertThrows(SQLException.class,()->s.apply(event(2))).getSQLState());assertEquals(1,s.processed());s.completeWrites(s.pendingWrites(1));s.apply(event(2));assertEquals(2,s.processed());}finally{System.clearProperty("JOURNAL_MAX_PENDING_PER_RESORT");}
 }
 @Test public void journalPreflightCountsOnlyNewIdentities() throws Exception {
   System.setProperty("JOURNAL_MAX_PENDING_PER_RESORT","2");
   try (ConsumerStore store = new ConsumerStore(dir.newFolder().toPath(),"1",20)) {
     SwipeMessage first=event(1), second=event(2);
     store.apply(first);
     assertThrows(ConsumerStore.JournalFullException.class,
         () -> store.applyBatch(Arrays.asList(second,event(3))));
     assertEquals(1,store.processed());
     store.applyBatch(Arrays.asList(first,second,second));
     assertEquals(2,store.pendingWrites());
     assertTrue(store.apply(first).duplicate);
     assertEquals(2,store.processed());
   } finally { System.clearProperty("JOURNAL_MAX_PENDING_PER_RESORT"); }
 }
 @Test public void breakerAllowsOnlyOneHalfOpenProbe() {
   CircuitBreaker b=new CircuitBreaker(2,100);assertTrue(b.allow(0));b.failure(0);assertTrue(b.allow(1));b.failure(1);assertFalse(b.allow(50));assertTrue(b.allow(101));assertFalse(b.allow(101));b.success();assertTrue(b.allow(102));
 }
 @Test public void earlierInflightSuccessCannotCloseANewerOpenCircuit()throws Exception {
   CircuitBreaker b=new CircuitBreaker(1,100);java.util.concurrent.CountDownLatch admitted=new java.util.concurrent.CountDownLatch(1),release=new java.util.concurrent.CountDownLatch(1);
   Thread old=new Thread(()->{assertTrue(b.allow(0));admitted.countDown();try{release.await();}catch(InterruptedException e){throw new RuntimeException(e);}b.success();});
   old.start();admitted.await();assertTrue(b.allow(1));b.failure(1);release.countDown();old.join();assertFalse(b.allow(50));assertEquals("OPEN",b.state(50));
 }
 @Test public void transientSqlFailuresAreNeverPoison() {assertFalse(WriteBehind.permanent(new SQLException("down","08006")));assertFalse(WriteBehind.permanent(new SQLException("disk","53100")));assertFalse(WriteBehind.permanent(new SQLException("deadlock","40P01")));assertTrue(WriteBehind.permanent(new SQLException("check","23514")));}
 @Test public void writerRetriesTransientFailureAndClearsJournal()throws Exception {
   AtomicInteger attempts=new AtomicInteger();try(ConsumerStore s=new ConsumerStore(dir.newFolder().toPath(),"1",20)) {
     s.apply(event(1));try(WriteBehind w=new WriteBehind(new ConsumerStore[]{s},batch->{if(attempts.getAndIncrement()==0)throw new SQLException("offline","08006");},new PersistenceConfig())){w.start();await(()->s.pendingWrites()==0);assertTrue(attempts.get()>=2);assertEquals(0,s.failedWrites());}
   }
 }
 @Test public void writerIsolatesPoisonAndRetainsDurableDeadLetterOutbox()throws Exception {
   try(ConsumerStore s=new ConsumerStore(dir.newFolder().toPath(),"1",20)) {
     s.applyBatch(Arrays.asList(event(1),event(2),event(3)));AtomicInteger accepted=new AtomicInteger();
     try(WriteBehind w=new WriteBehind(new ConsumerStore[]{s},batch->{if(batch.stream().anyMatch(x->x.event().skierID.equals("2")))throw new SQLException("bad","23514");accepted.addAndGet(batch.size());},new PersistenceConfig())){w.start();await(()->s.pendingWrites()==0);assertEquals(2,accepted.get());assertEquals(1,s.failedWrites());assertEquals(1,s.pendingFailedWrites());ConsumerStore.FailedWrite failed=s.failedWriteOutbox(1).get(0);s.markFailurePublished(failed.id);assertEquals(0,s.pendingFailedWrites());}
   }
 }
 @Test public void onePoisonInLargeBatchKeepsHealthyRangesBatched() throws Exception {
   try (ConsumerStore store = new ConsumerStore(dir.newFolder().toPath(), "1", 20)) {
     List<SwipeMessage> events = new ArrayList<>();
     for (int skier = 1; skier <= 64; skier++) events.add(event(skier));
     store.applyBatch(events);
     AtomicInteger calls = new AtomicInteger(), persisted = new AtomicInteger();
     WriteBehind.Sink sink = batch -> {
       calls.incrementAndGet();
       if (batch.stream().anyMatch(row -> row.event().skierID.equals("32")))
         throw new SQLException("invalid event", "23514");
       persisted.addAndGet(batch.size());
     };
     try (WriteBehind writer = new WriteBehind(new ConsumerStore[]{store}, sink, new PersistenceConfig())) {
       writer.start();
       await(() -> store.pendingWrites() == 0);
       assertEquals(63, persisted.get());
       assertEquals(1, store.pendingFailedWrites());
       assertEquals(13, calls.get()); // initial range and two halves at each of six levels
     }
   }
 }
 @Test public void smallBatchFlushesWithoutFillingMaximum()throws Exception {
   try(ConsumerStore s=new ConsumerStore(dir.newFolder().toPath(),"1",20)){s.apply(event(1));AtomicInteger written=new AtomicInteger();try(WriteBehind w=new WriteBehind(new ConsumerStore[]{s},b->written.addAndGet(b.size()),new PersistenceConfig())){w.start();await(()->s.pendingWrites()==0);assertEquals(1,written.get());}}
 }
 @Test public void queryConcurrencyReservesHttpCapacityForHotLeaderboardAndHealth()throws Exception {
   try(ConsumerRuntime r=new ConsumerRuntime(new ConsumerConfig(dir.newFolder().toPath()))){assertTrue(r.allowQuery());assertTrue(r.allowQuery());assertFalse(r.allowQuery());r.releaseQuery();assertTrue(r.allowQuery());r.releaseQuery();r.releaseQuery();}
 }
 @Test public void rateLimiterAndQueryArgumentsBoundWork(){QueryLimiter l=new QueryLimiter(1);assertTrue(l.allow());assertFalse(l.allow());assertThrows(IllegalArgumentException.class,()->StatsQueries.number(Map.of("n","101"),"n",20,1,100));}
 interface Check{boolean get()throws Exception;}
 static void await(Check c)throws Exception{long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(8);while(!c.get()&&System.nanoTime()<until)Thread.sleep(10);assertTrue(c.get());}
}
