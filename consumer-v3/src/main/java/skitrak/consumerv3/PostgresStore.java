package skitrak.consumerv3;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import skitrak.common.SwipeMessage;

/** PostgreSQL owns historical truth. Raw insert and all derived increments commit atomically. */
final class PostgresStore implements AutoCloseable, WriteBehind.Sink {
  final HikariDataSource pool;
  final PersistenceConfig config;
  private volatile boolean initialized;
  PostgresStore(PersistenceConfig config) {
    this.config=config;
    //HikariCP 创建与借用PostgreSQL连接 线程数和连接池配置deployment/compose.a3.yaml:62
    HikariConfig h=new HikariConfig();h.setJdbcUrl(config.url);h.setUsername(config.user);h.setPassword(config.password);
    h.setMaximumPoolSize(config.poolSize);h.setMinimumIdle(0);h.setConnectionTimeout(config.timeoutMs);
    h.setValidationTimeout(Math.min(config.timeoutMs,1000));h.setInitializationFailTimeout(-1);
    h.setPoolName("a3-postgres");h.addDataSourceProperty("reWriteBatchedInserts","true");
    h.addDataSourceProperty("connectTimeout","2");h.addDataSourceProperty("socketTimeout","10");
    h.addDataSourceProperty("tcpKeepAlive","true");h.addDataSourceProperty("ApplicationName","skitrak-a3");
    h.setConnectionInitSql("SET statement_timeout='10s'");pool=new HikariDataSource(h);
  }
  Connection connection() throws SQLException {
    Connection c=pool.getConnection();
    try { initialize(c); return c; } catch(SQLException e) {c.close();throw e;}
  }
  private synchronized void initialize(Connection c) throws SQLException {
    if(initialized)return;
    try(InputStream in=PostgresStore.class.getResourceAsStream("/schema.sql")) {
      if(in==null)throw new SQLException("Missing schema resource");
      String sql=new String(in.readAllBytes(),StandardCharsets.UTF_8);
      try(Statement s=c.createStatement()){s.execute(sql);}
      initialized=true;
    } catch(java.io.IOException e){throw new SQLException("Cannot read schema",e);}
  }
  //Prepared statements（预编译参数化语句）：刷卡后写入。 Consumer 从 RabbitMQ 收到刷卡消息，记入本地SQLite待写日志。后台 writer 从日志取出一批事件，
  // 调用 PostgresStore.write(batch)，批量写入 PostgreSQL，并更新 skier 的累计次数和垂直高度。
  @Override public void write(List<ConsumerStore.PendingWrite> batch) throws SQLException {
    if(batch.isEmpty())return;
    try(Connection c=connection()) {//从连接池借出一个连接
      c.setAutoCommit(false);//后面的 SQL共用一个事务，直到最后调用 commit()
      try(Statement s=c.createStatement()) {//准备两张临时表格：a3_stage暂存本批刷卡记录的完整字段。a3_new_ids 只保存本次真正新增到正式事件表的 event_id，供后面的统计使用。
        //临时表属于当前数据库连接。ON COMMIT DELETE ROWS 会在提交后清空表中的行，连接下次被复用时可以继续使用空表。
        s.execute("CREATE TEMP TABLE IF NOT EXISTS a3_stage(event_id uuid PRIMARY KEY,fingerprint text,season integer,resort_id integer,day_id integer,skier_id bigint,lift_id integer,vertical integer,run_minute integer,ingested_at timestamptz) ON COMMIT DELETE ROWS");
        s.execute("CREATE TEMP TABLE IF NOT EXISTS a3_new_ids(event_id uuid PRIMARY KEY) ON COMMIT DELETE ROWS");
        //用同一个 PreparedStatement负责绑定参数和复用 SQL 模板: 创建一条带 10 个 ? 的 INSERT 模板，把整批记录写入 a3_stage
        try(PreparedStatement p=c.prepareStatement("INSERT INTO a3_stage VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(event_id) DO NOTHING")) {
          //for 循环遍历的是传入的 batch，每轮循环先用 w.event() 取得一条刷卡事件，再用 e.validate() 校验字段。然后按列顺序绑定以下 10 个值
          for(ConsumerStore.PendingWrite w:batch) {
            SwipeMessage e=w.event();e.validate();
            p.setObject(1,UUID.fromString(e.eventId));p.setString(2,e.semanticFingerprint());p.setInt(3,config.season);
            p.setInt(4,Integer.parseInt(e.resortID));p.setInt(5,Integer.parseInt(e.dayID));p.setLong(6,Long.parseLong(e.skierID));
            //p.addBatch把当前这条事件的整组参数加入 JDBC 批次
            p.setInt(7,Integer.parseInt(e.liftID));p.setInt(8,e.vertical);p.setInt(9,e.time);p.setTimestamp(10,ingestedAt(e));p.addBatch();
            //循环结束后，p.executeBatch() 才执行整批 INSERT，将记录写入 a3_stage临时表
          }p.executeBatch();
        }
        // 将暂存记录写入正式事件表，并记住哪些事件确实是新插入的Capture exactly the inserted rows; retries contribute zero new aggregate increments.
        //正式表中已有相同 event_id 时跳过该行。RETURNING event_id 只返回成功新插入的 ID，外层 INSERT 再把这些 ID 保存到 a3_new_ids。
        //Data Integrity按 eventId 幂等写入，检查同一个 ID 是否代表同一件事：只有本次真正新增的事件才会增加次数和垂直高度，原始事件和汇总在同一事务提交。
        // *    按 event_id 对照 a3_stage 中保留的记录和 swipe_events 中的正式记录。
        // *    如果事件内容指纹或赛季不同，就抛出 SQLException，触发整批回滚。
        s.executeUpdate("WITH added AS (INSERT INTO swipe_events(event_id,fingerprint,season,resort_id,day_id,skier_id,lift_id,vertical,run_minute,ingested_at) SELECT * FROM a3_stage ORDER BY event_id ON CONFLICT(event_id) DO NOTHING RETURNING event_id) INSERT INTO a3_new_ids SELECT event_id FROM added");
        try(ResultSet r=s.executeQuery("SELECT 1 FROM a3_stage a JOIN swipe_events e USING(event_id) WHERE a.fingerprint<>e.fingerprint OR a.season<>e.season LIMIT 1")) {
          if(r.next())throw new SQLException("Conflicting event identity","23000");
        }
        //只用新事件更新四张统计表：JOIN 后留下本次新增事件的完整字段，因此重放旧事件不会重复增加统计。
        String fresh=" FROM a3_stage a JOIN a3_new_ids n USING(event_id) ";
        //Materialized views for analytics（预先保存计算结果）当前采用事务内增量维护的汇总表。例如 skier_day_stats 提前保存每人每天的总次数和垂直高度；database/schemal.sql line37`skier_minute_masks` 保存每分钟出现过哪些滑雪者，用于精确去重。
        s.executeUpdate("INSERT INTO skier_day_stats SELECT season,resort_id,day_id,skier_id,COUNT(*),SUM(vertical),MAX(ingested_at)"+fresh+
          "GROUP BY season,resort_id,day_id,skier_id ORDER BY season,resort_id,day_id,skier_id ON CONFLICT(season,resort_id,day_id,skier_id) DO UPDATE SET runs=skier_day_stats.runs+excluded.runs,vertical=skier_day_stats.vertical+excluded.vertical,last_activity=GREATEST(skier_day_stats.last_activity,excluded.last_activity)");
        s.executeUpdate("INSERT INTO skier_lift_stats SELECT season,resort_id,day_id,skier_id,lift_id,COUNT(*)"+fresh+
          "GROUP BY season,resort_id,day_id,skier_id,lift_id ORDER BY season,resort_id,day_id,skier_id,lift_id ON CONFLICT(season,resort_id,day_id,skier_id,lift_id) DO UPDATE SET runs=skier_lift_stats.runs+excluded.runs");
        s.executeUpdate("INSERT INTO skier_resort_activity SELECT skier_id,resort_id,MAX(ingested_at)"+fresh+
          "GROUP BY skier_id,resort_id ORDER BY skier_id,resort_id ON CONFLICT(skier_id,resort_id) DO UPDATE SET last_activity=GREATEST(skier_resort_activity.last_activity,excluded.last_activity)");
        s.executeUpdate("INSERT INTO resort_minute_stats SELECT date_trunc('minute',ingested_at),resort_id,COUNT(*),SUM(vertical)"+fresh+
          "GROUP BY date_trunc('minute',ingested_at),resort_id ORDER BY date_trunc('minute',ingested_at),resort_id ON CONFLICT(bucket,resort_id) DO UPDATE SET swipes=resort_minute_stats.swipes+excluded.swipes,vertical=resort_minute_stats.vertical+excluded.vertical");
        c.commit();//全部成功才调用 c.commit()，让正式事件和统计更新一起生效。
      } catch(SQLException|RuntimeException failure){c.rollback();throw failure;}
    }
  }
  void scheduleDailyReportRefresh(ScheduledExecutorService scheduler) {
    scheduler.scheduleWithFixedDelay(() -> {
      try {
        refreshDailyReportIfDue();
      } catch (SQLException failure) {
        System.err.println("Daily resort report refresh failed: " + failure.getSQLState());
      }
    }, 0, config.reportRefreshSeconds, TimeUnit.SECONDS);
  }

  void refreshDailyReportIfDue() throws SQLException {
    try (Connection c = connection()) {
      c.setAutoCommit(false);
      // This row also serializes refreshers across consumer instances. Readers
      // see the new timestamp only when the refreshed rows commit with it.
      String claim = "UPDATE resort_daily_refresh SET last_updated_at=statement_timestamp()" +
          " WHERE singleton AND last_updated_at <= statement_timestamp() - (? * interval '1 second')";
      try (PreparedStatement due = c.prepareStatement(claim); Statement refresh = c.createStatement()) {
        due.setInt(1, config.reportRefreshSeconds);
        if (due.executeUpdate() == 1) {
          refresh.execute("REFRESH MATERIALIZED VIEW CONCURRENTLY resort_daily_lift_totals");
        }
        c.commit();
      } catch (SQLException failure) {
        c.rollback();
        throw failure;
      }
    }
  }

  private static Timestamp ingestedAt(SwipeMessage event) throws SQLException {
    Instant instant = Instant.parse(event.timestamp);
    try {
      instant.toEpochMilli(); // JDBC Timestamp needs a representable millisecond value.
      return Timestamp.from(instant);
    } catch (ArithmeticException | IllegalArgumentException outOfRange) {
      throw new SQLException("Swipe timestamp outside JDBC range", "22008", outOfRange);
    }
  }
  Map<String,Object> poolMetrics() {
    Map<String,Object> m=new LinkedHashMap<>();
    m.put("active",pool.getHikariPoolMXBean().getActiveConnections());m.put("idle",pool.getHikariPoolMXBean().getIdleConnections());
    m.put("waiting",pool.getHikariPoolMXBean().getThreadsAwaitingConnection());m.put("total",pool.getHikariPoolMXBean().getTotalConnections());m.put("maximum",config.poolSize);return m;
  }
  @Override public void close(){pool.close();}
}
