package skitrak.consumerv3;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Bounded scheduling: at most one task owns a resort journal, at most ten queued tasks. */
final class WriteBehind implements AutoCloseable {
  interface Sink { void write(List<ConsumerStore.PendingWrite> batch) throws SQLException; }
  private final ConsumerStore[] stores;private final Sink sink;private final PersistenceConfig config;
  private final CircuitBreaker breaker;
  private final ScheduledExecutorService clock=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"db-batch-clock"));
  private final ThreadPoolExecutor writers;
  private final AtomicBoolean[] busy; private final long[] retryAt;private final int[] failures;
  private final AtomicLong commits=new AtomicLong(),committed=new AtomicLong(),attempts=new AtomicLong(),errors=new AtomicLong();
  private final TimingHistogram transaction=new TimingHistogram(),persistenceLag=new TimingHistogram();
  private volatile boolean closing;private final AtomicInteger cursor=new AtomicInteger();
  //对象初始化
  WriteBehind(ConsumerStore[] stores,Sink sink,PersistenceConfig config) {
    this.stores=stores;this.sink=sink;this.config=config;breaker=new CircuitBreaker(config.breakerThreshold,config.breakerOpenMs);
    //按 stores.length 为各雪场创建 failures[] 和 retryAt[]
    busy=new AtomicBoolean[stores.length];retryAt=new long[stores.length];failures=new int[stores.length];
    for(int i=0;i<stores.length;i++)busy[i]=new AtomicBoolean();
    //创建写库线程池，池里的线程使用同一个 breaker。deployment/compose.a3.yaml(64):当前配置默认 2 个 writer、连续失败 3 次熔断、冷却 3,000 ms
    writers=new ThreadPoolExecutor(config.writers,config.writers,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(stores.length),r->new Thread(r,"db-writer"));
  }
  void start(){clock.scheduleWithFixedDelay(this::schedule,0,10,TimeUnit.MILLISECONDS);}
  private void schedule() {
    if(closing)return;
    int start=Math.floorMod(cursor.getAndIncrement(),stores.length);
    //调度器周期性检查各雪场,把这个雪场的 run(i) 交给一个 writer，保证同一时刻只有一个任务处理该雪场
    for(int n=0;n<stores.length;n++) {
      int i=(start+n)%stores.length;
      if(busy[i].compareAndSet(false,true)) {
        try{writers.execute(()->run(i));}catch(RejectedExecutionException e){busy[i].set(false);}
      }
    }
  }
  private void run(int i) {
    try {
      //	如果这个雪场还没到下次重试时间，就结束本轮。后台线程可以去做别的工作。
      if(closing||System.currentTimeMillis()<retryAt[i])return;
      //从该雪场的 SQLite 待写表按 seq 顺序取一批记录。这里是 SELECT，记录仍留在表里
      List<ConsumerStore.PendingWrite> batch=stores[i].pendingWrites(config.batchSize);
      //	空批直接返回。满批或达到 flush 时间才继续：如果还没攒够一批，而且最老的记录也没等满 flush 时间，就继续等
      if(batch.isEmpty() || batch.size()<config.batchSize && System.currentTimeMillis()-batch.get(0).createdMs<config.flushMs)return;
      //调用 breaker.allow(now)。检查共享数据库熔断器是否现在允许写 PostgreSQL。即使本雪场的重试时间已到，熔断器仍可能要求继续等待。
      if(!breaker.allow(System.currentTimeMillis()))return;
      //真正尝试写入。执行流程跳到 61 行
      writeAndComplete(stores[i],batch);
      //如果writeAndComplete正常返回，清零该雪场的连续失败数，并通知熔断器。永久坏消息已成功隔离，也属于这一批已经处理完。
      failures[i]=0;
      breaker.success();
      //如果writeAndComplete异常一路向外抛，程序跳过48-49行，进入这里, errors加一。记录错误，并通知熔断器有一次失败。
    } catch(Exception failure) {
      errors.incrementAndGet();breaker.failure(System.currentTimeMillis());
      //指数退避：计算该雪场最早可以再次尝试写入的时间，下次调度时由第 43 行检查时间，第 49 行再检查熔断器，因此实际重试可能更晚
      //把等待上限设为 10 秒，第一次失败时旧值为 0，`100 << 0` 等于 100 ms；第二次是 100 << 1，即 200 ms；第三次是 400 ms
      retryAt[i]=System.currentTimeMillis()+Math.min(10000,100L << Math.min(7,failures[i]++));
      // Do not log JDBC URLs, credentials, SQL parameters or raw payloads.记录哪个雪场保留了这批工作以及异常类型
      System.err.println("DB writer retained resort "+(i+1)+" batch: "+failure.getClass().getSimpleName());
    } finally {busy[i].set(false);}//释放该雪场的“有 writer 正在处理”标志，让调度器以后可以再次安排这个雪场
  }
  //区分临时故障和坏消息：接收一个雪场的 SQLite 存储对象，以及当前要尝试的一批记录。递归拆出来的小批次也调用这个方法
  private void writeAndComplete(ConsumerStore store,List<ConsumerStore.PendingWrite> batch)throws SQLException {
    if (closing) return;//计数、记开始时间	检查服务是否正在关闭，并记录本次尝试，用于性能统计
    attempts.incrementAndGet();
    long start = System.nanoTime();
    try {//调用 PostgresStore.write()line83。同一批的原始刷卡和统计更新在一个 PostgreSQL 事务中执行。成功则提交，失败则回滚并把异常抛回来
      sink.write(batch);
      //检查 SQL 错误类型。断连08006等未被认定为永久数据错误的异常会继续向外抛，回到line51 run(i),这批事件留在待写表，供恢复后重试
    } catch (SQLException failure) {
      if (!permanent(failure)) throw failure;
      //确认是永久错误，且这次只写了一条，所以能确定坏的是哪条。交给 SQLite 隔离，并保存 SQL 错误码。ConsumerStore line277具体隔离
      if (batch.size() == 1) {
        store.quarantineWrite(batch.get(0), "SQLSTATE " + failure.getSQLState());
      } else {
        // A rolled-back permanent error only implicates this range. Healthy
        // halves can still commit together, even in a 5,000-event batch.
        //如果有多条，只能确定“这批里有坏数据”。取中点，准备缩小范围
        int middle = batch.size() / 2;
        //把左半批交给同一个方法，实际尝试写入。健康的半批可以当场提交
        writeAndComplete(store, batch.subList(0, middle));
        //再尝试右半批。如果仍有永久错误，继续拆，直到定位到单条
        writeAndComplete(store, batch.subList(middle, batch.size()));
      }
      return;
    }//第 66 行写入成功时才到这里。记录耗时，从 SQLite pending_writes 删除已提交的这批记录，并更新统计
    transaction.record(System.nanoTime()-start);
    // Crash here replays safely: PostgreSQL dedupes, then local completion is retried.
    store.completeWrites(batch);commits.incrementAndGet();committed.addAndGet(batch.size());
    long now=System.currentTimeMillis();for(ConsumerStore.PendingWrite w:batch)persistenceLag.record(TimeUnit.MILLISECONDS.toNanos(Math.max(0,now-w.createdMs)));
  }//	沿 SQL 异常链检查错误码。当前代码将 23000、`23514`、`22003`、`22008` 归入永久错误。真实故障测试使用的是 23514
  static boolean permanent(SQLException e) {
    for(SQLException x=e;x!=null;x=x.getNextException())if(Arrays.asList("23000","23514","22003","22008").contains(x.getSQLState()))return true;
    return false; // connection, deadlock, permissions, schema and disk failures never discard events.
  }
  Map<String,Object> metrics() {
    Map<String,Object> m=new LinkedHashMap<>();m.put("batchSize",config.batchSize);m.put("flushMs",config.flushMs);
    m.put("writers",config.writers);m.put("activeWriters",writers.getActiveCount());m.put("queuedTasks",writers.getQueue().size());
    m.put("attempts",attempts.get());m.put("commits",commits.get());m.put("completedJournalRows",committed.get());m.put("failures",errors.get());
    m.put("circuit",breaker.state(System.currentTimeMillis()));m.put("transactionLatency",transaction.metrics());m.put("persistenceLag",persistenceLag.metrics());return m;
  }
  @Override public void close(){closing=true;clock.shutdownNow();writers.shutdown();try{if(!writers.awaitTermination(15,TimeUnit.SECONDS)){writers.shutdownNow();writers.awaitTermination(12,TimeUnit.SECONDS);}}catch(InterruptedException e){writers.shutdownNow();Thread.currentThread().interrupt();}}
}
