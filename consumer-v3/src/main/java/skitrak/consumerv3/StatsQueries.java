package skitrak.consumerv3;

import java.sql.*;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Persisted-only reads. A repeatable-read transaction gives each response one DB snapshot. */
final class StatsQueries {
  private final PostgresStore db;
  private final AtomicReferenceArray<LeaderboardPage> cachedBoards = new AtomicReferenceArray<>(11);

  private static final class LeaderboardPage {
    final String snapshot;
    final int season, day, limit;
    final List<Map<String,Object>> standings;
    LeaderboardPage(String snapshot, int season, int day, int limit, List<Map<String,Object>> standings) {
      this.snapshot = snapshot;
      this.season = season;
      this.day = day;
      this.limit = limit;
      this.standings = standings;
    }
  }
  StatsQueries(PostgresStore db){this.db=db;}
  Map<String,Object> stats(long skier,Map<String,String> q)throws SQLException {
    int season=number(q,"season",db.config.season,2000,9999);
    int resort=number(q,"resortID",0,0,10),day=number(q,"dayID",0,0,366);
    try(Connection c=db.connection()) {
      begin(c);Map<String,Object> result=base(c);
      result.put("skierID",skier);result.put("season",season);
      result.putAll(personalStats(c, skier, season, resort, day));
      result.put("resorts",visited(c,skier));c.commit();return result;
    }
  }
  Map<String,Object> metrics(Map<String,String> q)throws SQLException {
    int season=number(q,"season",db.config.season,2000,9999),resort=number(q,"resortID",1,1,10),day=number(q,"dayID",1,1,366),n=number(q,"n",100,1,100);
    long skier=number(q,"skierID",1,1,Integer.MAX_VALUE);
    Instant end=OffsetDateTime.parse(q.getOrDefault("endTime",Instant.now().toString())).toInstant();
    Instant start=OffsetDateTime.parse(q.getOrDefault("startTime",end.minusSeconds(3600).toString())).toInstant();
    if(!start.isBefore(end)||end.getEpochSecond()-start.getEpochSecond()>31L*86400)throw new IllegalArgumentException("Time window must be positive and at most 31 days");
    Timestamp from=Timestamp.from(start),to=Timestamp.from(end);
    try(Connection c=db.connection()) {
      begin(c);
      // These short analytics reads spent more time compiling than executing
      // their bitmap plan. The setting ends with this pooled read transaction.
      try (Statement settings = c.createStatement()) {
        settings.execute("SET LOCAL jit = off");
      }
      Map<String,Object> result=base(c);Map<String,Object> timing=new LinkedHashMap<>();
      result.put("window",Map.of("startInclusive",start.toString(),"endExclusive",end.toString(),"timeBasis","ingest reception timestamp; not synthetic run_minute"));
      result.put("scope",Map.of("season",season,"resortID",resort,"dayID",day,"skierID",skier,"topN",n));
      long personalStart = System.nanoTime();
      Map<String,Object> personal = personalStats(c, skier, season, 0, 0);
      result.put("skierStats", personal.get("days"));
      result.put("skierTotals", personal.get("totals"));
      result.put("favoriteLift", personal.get("favoriteLift"));
      timing.put("skierStats", (System.nanoTime() - personalStart) / 1e6);
      timed(result,timing,"leaderboard",()->leaderboard(c, season, resort, day, n));
      timed(result,timing,"visitedResorts",()->visited(c,skier));
      //时间窗内的活跃滑雪者人数，databse/schema.sql line 73
      timed(result,timing,"activeSkiers",()->rows(c,"SELECT COALESCE(SUM(bit_count(members)),0)::bigint AS unique_skiers FROM " +
          "(SELECT bit_or(members) AS members FROM window_skier_masks(?,?) GROUP BY block_id) active",from,to));
      //swipesPerSecond、swipesPerMinute: 对 ingested_at 用 date_trunc('second', …) 或 date_trunc('minute', …) 分组，再用 COUNT(*) 数刷卡事件。每组时间序列最多返回 1,000 个时间桶，超出会返回截断标记。
      timed(result,timing,"swipesPerSecond",()->rows(c,"SELECT date_trunc('second',ingested_at) AS bucket,COUNT(*) AS swipes FROM swipe_events WHERE ingested_at>=? AND ingested_at<? GROUP BY bucket ORDER BY bucket LIMIT 1001",from,to));
      timed(result,timing,"swipesPerMinute",()->rows(c,"SELECT date_trunc('minute',ingested_at) AS bucket,COUNT(*) AS swipes FROM swipe_events WHERE ingested_at>=? AND ingested_at<? GROUP BY bucket ORDER BY bucket LIMIT 1001",from,to));
      //active skiers: GROUP BY skier_id，按 SUM(vertical) 从高到低取前 N 人。结果也返回刷卡次数，排名依据是累计垂直高度。
      timed(result,timing,"mostActiveSkiers",()->rows(c,"SELECT skier_id,SUM(vertical) AS vertical,COUNT(*) AS runs FROM swipe_events WHERE ingested_at>=? AND ingested_at<? GROUP BY skier_id ORDER BY vertical DESC,skier_id LIMIT ?",from,to,n));
      //active resorts: GROUP BY resort_id，按 COUNT(*) AS swipes 从高到低排名。这是本项目对「最活跃雪场」采用的定义。
      LocalDate yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1);
      long dailyStart = System.nanoTime();
      List<Map<String,Object>> dailyResorts = rows(c,
          "SELECT resort_id, lift_scans AS swipes, cumulative_vertical AS vertical" +
          " FROM resort_daily_lift_totals WHERE scan_date=? ORDER BY lift_scans DESC,resort_id", yesterday);
      Object lastUpdated = rows(c, "SELECT last_updated_at FROM resort_daily_refresh WHERE singleton")
          .get(0).get("last_updated_at");
      result.put("yesterdayByResort", Map.of("date", yesterday.toString(), "timeZone", "UTC",
          "lastUpdatedAt", lastUpdated, "resorts", dailyResorts));
      double dailyMs = (System.nanoTime() - dailyStart) / 1e6;
      timing.put("yesterdayByResort", dailyMs);
      boolean wholeYesterday = start.equals(yesterday.atStartOfDay().toInstant(ZoneOffset.UTC))
          && end.equals(yesterday.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC));
      if (wholeYesterday) {
        result.put("mostActiveResorts", dailyResorts.subList(0, Math.min(n, dailyResorts.size())));
        timing.put("mostActiveResorts", dailyMs);
      } else {
        timed(result,timing,"mostActiveResorts",()->rows(c,"SELECT resort_id,COUNT(*) AS swipes,SUM(vertical) AS vertical FROM swipe_events WHERE ingested_at>=? AND ingested_at<? GROUP BY resort_id ORDER BY swipes DESC,resort_id LIMIT ?",from,to,n));
      }
      //滑雪者参与模式	participation:	按 UTC 的「星期几、几点」分组，每组同时返回 unique_skiers 和 swipes，可以看出哪些时段来的人多、刷卡频率高。
      timed(result,timing,"participation",()->rows(c,
          "SELECT weekday,hour,SUM(bit_count(members))::bigint AS unique_skiers,SUM(swipes)::bigint AS swipes FROM (" +
          "SELECT EXTRACT(ISODOW FROM bucket AT TIME ZONE 'UTC')::int AS weekday," +
          "EXTRACT(HOUR FROM bucket AT TIME ZONE 'UTC')::int AS hour,block_id,bit_or(members) AS members,SUM(swipes) AS swipes " +
          "FROM window_skier_masks(?,?) GROUP BY weekday,hour,block_id" +
          ") blocks GROUP BY weekday,hour ORDER BY weekday,hour",from,to));
      for(String key:Arrays.asList("swipesPerSecond","swipesPerMinute")) {
        @SuppressWarnings("unchecked") List<Map<String,Object>> values=(List<Map<String,Object>>)result.get(key);
        result.put(key+"Truncated",values.size()>1000);if(values.size()>1000)values.remove(values.size()-1);
      }
      result.put("persistedEvents",rows(c,"SELECT COUNT(*) AS count FROM swipe_events").get(0));
      result.put("queryLatencyMs",timing);c.commit();return result;
    }
  }
  Map<String,Object> databaseMetrics()throws SQLException {
    try(Connection c=db.connection()) {
      Map<String,Object> m=new LinkedHashMap<>();m.put("pool",db.poolMetrics());
      m.put("database",rows(c,"SELECT numbackends,xact_commit,xact_rollback,blks_read,blks_hit,tup_inserted,tup_updated,deadlocks,blk_read_time,blk_write_time,pg_database_size(datname) AS database_bytes FROM pg_stat_database WHERE datname=current_database()"));
      m.put("locks",rows(c,"SELECT COUNT(*) FILTER(WHERE wait_event_type='Lock') AS waiting_connections,COUNT(*) FILTER(WHERE state='active') AS active_connections,(SELECT COALESCE(MAX(EXTRACT(EPOCH FROM (clock_timestamp()-waitstart))*1000),0) FROM pg_locks WHERE NOT granted AND database=(SELECT oid FROM pg_database WHERE datname=current_database())) AS current_max_lock_wait_ms FROM pg_stat_activity WHERE datname=current_database()"));
      m.put("statements",rows(c,"SELECT SUM(calls) AS calls,SUM(total_exec_time) AS total_exec_ms,SUM(rows) AS rows FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())"));
      m.put("notes","Counters are cumulative; compute QPS and buffer-hit ratios from interval deltas. PostgreSQL buffer hits exclude OS cache. Lock waiting connections are instantaneous; wait duration requires repeated sampling. pg_stat_statements requires shared_preload_libraries.");return m;
    }
  }
  boolean persisted(String id)throws SQLException {
    UUID uuid=UUID.fromString(id);try(Connection c=db.connection()){return !rows(c,"SELECT event_id FROM swipe_events WHERE event_id=?",uuid).isEmpty();}
  }
  private static void begin(Connection c)throws SQLException {c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);c.setReadOnly(true);c.setAutoCommit(false);}
  private Map<String,Object> base(Connection c)throws SQLException {
    Map<String,Object> r=new LinkedHashMap<>();r.put("consistency","eventual; persisted data only; no default read-your-own-writes guarantee");
    r.put("snapshot",rows(c,"SELECT CURRENT_TIMESTAMP AS queried_at,(SELECT persisted_at FROM swipe_events ORDER BY persisted_at DESC LIMIT 1) AS latest_persist_record_time").get(0));return r;
  }
  private List<Map<String,Object>> leaderboard(Connection c, int season, int resort, int day, int limit)
      throws SQLException {
    // Repeatable-read gives the entire response a single visibility snapshot.
    // Any changed transaction visibility invalidates the cached standings.
    //Result caching（结果缓存）：每个雪场最多保存一份算好的 Top-N 排名。下一次查询的数据库可见快照、赛季、日期和 N 都相同，才复用这份排名；条件变化就重新查库
    String snapshot;
    try (Statement q = c.createStatement(); ResultSet r = q.executeQuery("SELECT pg_current_snapshot()::text")) {
      r.next();
      snapshot = r.getString(1);
    }
    LeaderboardPage page = cachedBoards.get(resort);
    if (page != null && page.season == season && page.day == day && page.limit == limit
        && page.snapshot.equals(snapshot)) return page.standings;
    //某雪场某天的 Top 100
    List<Map<String,Object>> standings = rows(c,
        "SELECT skier_id,vertical,runs FROM skier_day_stats WHERE season=? AND resort_id=? AND day_id=?" +
        " ORDER BY vertical DESC,skier_id LIMIT ?", season, resort, day, limit);
    cachedBoards.set(resort, new LeaderboardPage(snapshot, season, day, limit, standings));
    return standings;
  }
  //个人统计 skierID → stats. SUM(runs)、`SUM(vertical)` 总次数和总垂直高度，按 lift_id 汇总次数，取第一名favoriteLift
  // `days` 返回每个雪场、每天的次数、高度和最常乘缆车。
  private static Map<String,Object> personalStats(Connection c, long skier, int season, int resort, int day)
      throws SQLException {
    Object[] args = {skier, season, resort, resort, day, day};
    String filter = " WHERE skier_id=? AND season=? AND (?=0 OR resort_id=?) AND (?=0 OR day_id=?)";
    Map<String,Object> result = new LinkedHashMap<>();
    result.put("totals", rows(c, "SELECT COALESCE(SUM(runs),0) AS runs, COALESCE(SUM(vertical),0) AS vertical" +
        " FROM skier_day_stats" + filter, args).get(0));
    result.put("favoriteLift", rows(c, "SELECT lift_id,SUM(runs) AS runs FROM skier_lift_stats" + filter +
        " GROUP BY lift_id ORDER BY runs DESC,lift_id LIMIT 1", args));
    result.put("days", rows(c, "SELECT s.resort_id,s.day_id,s.runs,s.vertical,s.last_activity," +
        "(SELECT l.lift_id FROM skier_lift_stats l WHERE (l.season,l.resort_id,l.day_id,l.skier_id)=" +
        "(s.season,s.resort_id,s.day_id,s.skier_id) ORDER BY l.runs DESC,l.lift_id LIMIT 1) AS favorite_lift" +
        " FROM skier_day_stats s" + filter + " ORDER BY resort_id,day_id LIMIT 3661", args));
    return result;
  }
  //这个人去过哪些雪场, consumer-v3/postgresstore line 65
  private static List<Map<String,Object>> visited(Connection c,long skier)throws SQLException {return rows(c,"SELECT resort_id,last_activity FROM skier_resort_activity WHERE skier_id=? ORDER BY last_activity DESC,resort_id",skier);}
  static int number(Map<String,String> q,String key,int fallback,int min,int max) {
    try{int n=Integer.parseInt(q.getOrDefault(key,Integer.toString(fallback)));if(n<min||n>max)throw new IllegalArgumentException(key+" outside range");return n;}catch(NumberFormatException e){throw new IllegalArgumentException(key+" must be an integer");}
  }
  //Prepared statements（预编译参数化语句），响应用户查询： 有人查 /stats 时，rows方法会读取已提交的汇总数据，再按请求算出总次数、总高度等结果。
  // 查询参数绑定：rows()接收一条查询 SQL（SQL用 ? 占位，再绑定滑雪者 ID、时间等实际值），通过 setObject(i + 1, args[i]) 依次填入参数，然后用 executeQuery() 执行一次查询读取结果
  // 写入时复用同一个 PreparedStatement，对多条事件调用 addBatch()，最后 executeBatch()。PostgresStore line50 批量写入
  // rows() 每循环一次，填一个 ?；`write()` 每循环一次，准备一整条刷卡记录
  static List<Map<String,Object>> rows(Connection c,String sql,Object... args)throws SQLException {
    List<Map<String,Object>> list=new ArrayList<>();try(PreparedStatement p=c.prepareStatement(sql)) {
      for(int i=0;i<args.length;i++)p.setObject(i+1,args[i]);
      try(ResultSet r=p.executeQuery()){ResultSetMetaData meta=r.getMetaData();while(r.next()){Map<String,Object> row=new LinkedHashMap<>();for(int i=1;i<=meta.getColumnCount();i++){Object v=r.getObject(i);if(v instanceof Timestamp)v=((Timestamp)v).toInstant().toString();else if(v instanceof UUID)v=v.toString();row.put(meta.getColumnLabel(i),v);}list.add(row);}}
    }return list;
  }
  interface Query {Object get()throws SQLException;}
  private static void timed(Map<String,Object> results,Map<String,Object> timing,String key,Query query)throws SQLException {long start=System.nanoTime();results.put(key,query.get());timing.put(key,(System.nanoTime()-start)/1e6);}
}
