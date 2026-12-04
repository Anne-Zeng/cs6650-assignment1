package skitrak.consumerv3;
import static org.junit.Assert.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.sql.*;
import java.util.*;
import java.time.Instant;
import skitrak.common.SwipeMessage;

/** Opt in with A3_TEST_DB_URL/USER/PASSWORD. Each test owns a new schema, never truncates data. */
public class PostgresIntegrationTest {
 @Rule public TemporaryFolder dir=new TemporaryFolder();
 private String url,user,password,schema;private PostgresStore db;
 @Before public void setup()throws Exception {
   url=System.getenv("A3_TEST_DB_URL");Assume.assumeTrue("Set A3_TEST_DB_URL to run real PostgreSQL integration",url!=null);
   user=System.getenv().getOrDefault("A3_TEST_DB_USER","skitrak");password=System.getenv("A3_TEST_DB_PASSWORD");
   schema="a3test_"+UUID.randomUUID().toString().replace("-","");
   try(Connection c=DriverManager.getConnection(url,user,password);Statement s=c.createStatement()){s.execute("CREATE SCHEMA "+schema);}
   System.setProperty("DB_URL",url+(url.contains("?")?"&":"?")+"currentSchema="+schema+",public");System.setProperty("DB_USER",user);System.setProperty("DB_PASSWORD",password);
   db=new PostgresStore(new PersistenceConfig());
 }
 @After public void cleanup()throws Exception {
   if(db!=null)db.close();
   if(schema!=null)try(Connection c=DriverManager.getConnection(url,user,password);Statement s=c.createStatement()){s.execute("DROP SCHEMA "+schema+" CASCADE");}
   for(String key:Arrays.asList("DB_URL","DB_USER","DB_PASSWORD"))System.clearProperty(key);
 }
 @Test public void duplicateReplayAfterRemoteCommitIsExactlyOnce()throws Exception {
   try(ConsumerStore s=new ConsumerStore(dir.newFolder().toPath(),"1",20)) {
     SwipeMessage a=PersistenceTest.event(1),b=PersistenceTest.event(1);b.liftID="2";
     s.applyBatch(Arrays.asList(a,b));List<ConsumerStore.PendingWrite> pending=s.pendingWrites(10);
     db.write(pending);db.write(pending); // crash before local journal deletion
     Map<String,Object> stats=new StatsQueries(db).stats(1,Map.of());
     Map<?,?> totals=(Map<?,?>)stats.get("totals");assertEquals(2,((Number)totals.get("runs")).intValue());assertEquals(334,((Number)totals.get("vertical")).intValue());
     assertEquals(1,((Number)((Map<?,?>)((List<?>)stats.get("favoriteLift")).get(0)).get("lift_id")).intValue());
     assertEquals(2,s.pendingWrites());s.completeWrites(pending);assertEquals(0,s.pendingWrites());
     Map<String,Object> analytics=new StatsQueries(db).metrics(Map.of("startTime","1999-12-31T16:00:00-08:00","endTime","2000-01-02T00:00:00+00:00"));assertTrue(analytics.containsKey("queryLatencyMs"));
     assertEquals("2000-01-01T00:00:00Z", ((Map<?,?>)analytics.get("window")).get("startInclusive"));
     assertEquals(stats.get("totals"), analytics.get("skierTotals"));
     assertEquals(stats.get("favoriteLift"), analytics.get("favoriteLift"));
     assertEquals(stats.get("days"), analytics.get("skierStats"));
   }
 }
 @Test public void leaderboardCacheTracksTheDatabaseSnapshotAndQueryScope() throws Exception {
   StatsQueries queries = new StatsQueries(db);
   try (ConsumerStore store = new ConsumerStore(dir.newFolder().toPath(),"1",20)) {
     store.apply(PersistenceTest.event(1));
     db.write(store.pendingWrites(10));
     Map<String,String> window = Map.of("startTime","2000-01-01T00:00:00Z","endTime","2000-01-02T00:00:00Z");
     Object board = queries.metrics(window).get("leaderboard");
     assertEquals(board, queries.metrics(window).get("leaderboard"));
     store.apply(PersistenceTest.event(2));
     db.write(store.pendingWrites(10));
     assertEquals(2, ((List<?>)queries.metrics(window).get("leaderboard")).size());
     Map<String,String> scoped = new HashMap<>(window);
     scoped.put("n","1");
     assertEquals(1, ((List<?>)queries.metrics(scoped).get("leaderboard")).size());
     scoped.put("dayID","2");
     assertTrue(((List<?>)queries.metrics(scoped).get("leaderboard")).isEmpty());
   }
 }
 @Test public void conflictingIdentityRollsBackRawAndEveryAggregate()throws Exception {
   try(ConsumerStore s=new ConsumerStore(dir.newFolder().toPath(),"1",20);ConsumerStore second=new ConsumerStore(dir.newFolder().toPath(),"1",20)) {
     SwipeMessage original=PersistenceTest.event(1);s.apply(original);db.write(s.pendingWrites(10));
     SwipeMessage conflicting=PersistenceTest.event(2);conflicting.eventId=original.eventId;
     second.applyBatch(Arrays.asList(PersistenceTest.event(3),conflicting));
     assertEquals("23000",assertThrows(SQLException.class,()->db.write(second.pendingWrites(10))).getSQLState());
     try(Connection c=db.connection()){assertEquals(1,((Number)StatsQueries.rows(c,"SELECT COUNT(*) AS n FROM swipe_events").get(0).get("n")).intValue());assertEquals(1,((Number)StatsQueries.rows(c,"SELECT SUM(runs) AS n FROM skier_day_stats").get(0).get("n")).intValue());}
   }
 }
 @Test public void scheduledYesterdayReportPublishesOneDatedSnapshot() throws Exception {
   java.time.LocalDate day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(1);
   Instant from = day.atStartOfDay().toInstant(java.time.ZoneOffset.UTC);
   Instant to = from.plusSeconds(86400);
   Map<String,String> window = Map.of("startTime",from.toString(),"endTime",to.toString(),"n","1");
   StatsQueries queries = new StatsQueries(db);
   Map<?,?> initial = (Map<?,?>)queries.metrics(window).get("yesterdayByResort");
   Instant initialStamp = Instant.parse((String)initial.get("lastUpdatedAt"));
   assertEquals(day.toString(),initial.get("date"));
   assertEquals(List.of(),initial.get("resorts"));

   List<ConsumerStore.PendingWrite> batch = new ArrayList<>();
   Instant[] times = {from.minusSeconds(1), from, from.plusSeconds(60), to.minusSeconds(1), to};
   for (int i = 0; i < times.length; i++) {
     SwipeMessage event = PersistenceTest.event(i+1);
     event.resortID = i == 3 ? "2" : "1";
     event.timestamp = times[i].toString();
     batch.add(new ConsumerStore.PendingWrite(i+1, skitrak.common.Json.encode(event), 0));
   }
   db.write(batch);
   db.write(batch);
   Map<String,Object> stale = queries.metrics(window);
   assertEquals(initial,stale.get("yesterdayByResort"));
   assertEquals(List.of(),stale.get("mostActiveResorts"));
   assertFalse(((List<?>)queries.metrics(Map.of("startTime",from.toString(),
       "endTime",to.minusSeconds(1).toString())).get("mostActiveResorts")).isEmpty());

   java.util.concurrent.ScheduledExecutorService clock = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
   System.setProperty("RESORT_REPORT_REFRESH_SECONDS","1");
   try (PostgresStore refresher = new PostgresStore(new PersistenceConfig())) {
     try {
       refresher.scheduleDailyReportRefresh(clock);
       PersistenceTest.await(() -> !((List<?>)queries.metrics(window).get("mostActiveResorts")).isEmpty());
       Map<String,Object> report = queries.metrics(window);
       Map<?,?> refreshed = (Map<?,?>)report.get("yesterdayByResort");
       assertTrue(Instant.parse((String)refreshed.get("lastUpdatedAt")).isAfter(initialStamp));
       try (Connection c = db.connection()) {
         List<Map<String,Object>> raw = StatsQueries.rows(c,
             "SELECT resort_id,count(*) AS swipes,sum(vertical) AS vertical FROM swipe_events" +
             " WHERE ingested_at>=? AND ingested_at<? GROUP BY resort_id ORDER BY swipes DESC,resort_id",
             Timestamp.from(from),Timestamp.from(to));
         assertEquals(2,raw.size());
         assertEquals(raw,refreshed.get("resorts"));
         assertEquals(raw.subList(0,1),report.get("mostActiveResorts"));
       }
     } finally {
       clock.shutdownNow();
       clock.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS);
     }
   } finally { System.clearProperty("RESORT_REPORT_REFRESH_SECONDS"); }
 }
 @Test public void failedReportRefreshRetainsTimestampAndCanRetry() throws Exception {
   try (Connection c = db.connection(); Statement sql = c.createStatement()) {
     sql.executeUpdate("UPDATE resort_daily_refresh SET last_updated_at='2000-01-01T00:00:00Z'");
     String stamp = "SELECT last_updated_at FROM resort_daily_refresh WHERE singleton";
     List<Map<String,Object>> before = StatsQueries.rows(c,stamp);
     sql.execute("DROP INDEX resort_daily_lift_totals_key");
     assertThrows(SQLException.class, db::refreshDailyReportIfDue);
     assertEquals(before, StatsQueries.rows(c,stamp));
     sql.execute("CREATE UNIQUE INDEX resort_daily_lift_totals_key ON resort_daily_lift_totals(scan_date,resort_id)");
     db.refreshDailyReportIfDue();
     assertNotEquals(before, StatsQueries.rows(c,stamp));
   }
 }
 @Test public void activeWindowIsHalfOpenAndDeduplicatesAcrossMinutes()throws Exception {
   try(ConsumerStore s=new ConsumerStore(dir.newFolder().toPath(),"1",20)) {
     List<SwipeMessage> list=new ArrayList<>();String[] times={"2026-11-26T10:00:00Z","2026-11-26T10:01:00Z","2026-11-26T10:02:00Z"};
     for(int i=0;i<3;i++){SwipeMessage e=PersistenceTest.event(i==2?2:1);e.timestamp=times[i];list.add(e);}s.applyBatch(list);db.write(s.pendingWrites(10));
     Map<String,Object> m=new StatsQueries(db).metrics(Map.of("startTime",times[0],"endTime",times[2]));
     assertEquals(1,((Number)((Map<?,?>)((List<?>)m.get("activeSkiers")).get(0)).get("unique_skiers")).intValue());assertEquals(2,((List<?>)m.get("swipesPerMinute")).size());
     assertThrows(IllegalArgumentException.class,()->new StatsQueries(db).metrics(Map.of("startTime",times[2],"endTime",times[0])));
   }
 }
 @Test public void masksAndRawEdgesMatchExactWindowCountsAcrossResortsAndReplay() throws Exception {
   Instant origin = Instant.parse("2026-11-26T10:00:00Z");
   int[] offsets = {0, 10, 59, 60, 60, 85, 120, 122, 180};
   int[] skiers = {1, 1, 1023, 1, 1024, Integer.MAX_VALUE, 1024, 2, 3};
   List<ConsumerStore.PendingWrite> batch = new ArrayList<>();
   for (int i = 0; i < skiers.length; i++) {
     SwipeMessage event = PersistenceTest.event(skiers[i]);
     event.resortID = Integer.toString(1+i%2);
     event.timestamp = origin.plusSeconds(offsets[i]).toString();
     batch.add(new ConsumerStore.PendingWrite(i+1, skitrak.common.Json.encode(event), 0));
   }
   db.write(batch);
   db.write(batch);
   try (Connection c = db.connection()) {
     for (int cutoff : new int[]{0, 60, 240}) {
       try (PreparedStatement update=c.prepareStatement("UPDATE mask_coverage SET complete_from=?")) {
         update.setTimestamp(1, Timestamp.from(origin.plusSeconds(cutoff)));
         update.executeUpdate();
       }
       for (int[] window : new int[][]{{0,180}, {10,122}, {59,60}, {60,61}, {61,85}, {0,240}}) {
         Timestamp from = Timestamp.from(origin.plusSeconds(window[0])), to = Timestamp.from(origin.plusSeconds(window[1]));
         String raw = "SELECT COUNT(DISTINCT skier_id) AS n,COUNT(*) AS swipes FROM swipe_events WHERE ingested_at>=? AND ingested_at<?";
         String masks = "SELECT COALESCE(SUM(bit_count(bits)),0)::bigint AS n, COALESCE(SUM(swipes),0)::bigint AS swipes " +
             "FROM (SELECT bit_or(members) AS bits,SUM(swipes) AS swipes FROM window_skier_masks(?,?) GROUP BY block_id) blocks";
         assertEquals(StatsQueries.rows(c,raw,from,to), StatsQueries.rows(c,masks,from,to));
       }
     }
   }
 }
 @Test public void realSqlConstraintIsIsolatedWhileNeighborsPersist()throws Exception {
   try(Connection c=db.connection();Statement q=c.createStatement()) {
     q.execute("CREATE FUNCTION reject_test_skier() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.skier_id=2 THEN RAISE EXCEPTION 'test poison' USING ERRCODE='23514'; END IF; RETURN NEW; END $$");
     q.execute("CREATE TRIGGER a3_poison BEFORE INSERT ON swipe_events FOR EACH ROW EXECUTE FUNCTION reject_test_skier()");
   }
   try(ConsumerStore s=new ConsumerStore(dir.newFolder().toPath(),"1",20)) {
     s.applyBatch(Arrays.asList(PersistenceTest.event(1),PersistenceTest.event(2),PersistenceTest.event(3)));
     try(WriteBehind writer=new WriteBehind(new ConsumerStore[]{s},db,new PersistenceConfig())){writer.start();PersistenceTest.await(()->s.pendingWrites()==0);assertEquals(1,s.failedWrites());}
     try(Connection c=db.connection()){assertEquals(2,((Number)StatsQueries.rows(c,"SELECT COUNT(*) AS n FROM swipe_events").get(0).get("n")).intValue());}
   }
 }
 @Test public void outOfRangeSwipeTimeDoesNotBlockNextDatabaseWrite() throws Exception {
   try (ConsumerStore store = new ConsumerStore(dir.newFolder().toPath(),"1",20)) {
     SwipeMessage bad = PersistenceTest.event(2);
     bad.timestamp = "+999999999-01-01T00:00:00Z";
     store.applyBatch(Arrays.asList(PersistenceTest.event(1),bad,PersistenceTest.event(3)));
     try (WriteBehind writer = new WriteBehind(new ConsumerStore[]{store},db,new PersistenceConfig())) {
       writer.start();
       PersistenceTest.await(() -> store.pendingWrites()==0);
       assertEquals(1, store.pendingFailedWrites());
       assertFalse(new StatsQueries(db).persisted(bad.eventId));
       try (Connection c = db.connection()) {
         assertEquals(2L,StatsQueries.rows(c,"SELECT count(*) AS n FROM swipe_events").get(0).get("n"));
       }
     }
   }
 }
 @Test public void schemaAndPoolMetricsUseRealPostgres()throws Exception {
   Map<String,Object> m=new StatsQueries(db).databaseMetrics();assertTrue(m.containsKey("statements"));assertEquals(4,db.poolMetrics().get("maximum"));
 }
}
