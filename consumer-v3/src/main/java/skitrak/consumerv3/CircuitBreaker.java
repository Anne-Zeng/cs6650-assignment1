package skitrak.consumerv3;

/** One shared breaker. Exactly one half-open writer probes the database after cooldown. */
//数据库连续失败达到阈值后暂停写入尝试。冷却结束只放行一个试探请求，成功后恢复，避免数据库故障时所有线程持续重试。
final class CircuitBreaker {
  private final int threshold; private final long cooldown;
  //probing同一个熔断器共用，冷却期结束后，是否已经有一个线程在试写
  private int failures; private long openUntil,epoch; private boolean probing;
  //ThreadLocal 保存每个线程获准写入时的轮次
  private final ThreadLocal<Long> permitEpoch=new ThreadLocal<>();
  CircuitBreaker(int threshold,long cooldown) { this.threshold=threshold;this.cooldown=cooldown; }
  synchronized boolean allow(long now) {
    //初始 openUntil == 0，表示 CLOSED，正常放行
    if(openUntil==0){permitEpoch.set(epoch);return true;}
    //刚触发熔断时，还没有任何线程获得试写许可，所以 probing 是 false
    if(now<openUntil || probing) return false;
    //记下这次许可属于哪一轮熔断状态
    probing=true;permitEpoch.set(epoch);return true;
  }
  synchronized void success() { if(!java.util.Objects.equals(permitEpoch.get(),epoch))return;failures=0;if(openUntil!=0)epoch++;openUntil=0;probing=false; }
  //failures 和 openUntil同一个 consumer 进程里的所有写库线程共用，数据库写入连续失败几次，以及所有新的写入尝试要等到什么时候。A、B 的失败可以合计达到阈值
  //第三次失败时，执行 openUntil=now+cooldown，所以3秒从触发熔断的 t=100 开始计算。后续调度来到第13行，只要now<openUntil就返回 false。
  //这种被挡回的检查没有执行写库，也不会再增加失败数或延长冷却期。已经放行、正在执行的写入则可以继续返回结果
  synchronized void failure(long now) { if(!java.util.Objects.equals(permitEpoch.get(),epoch))return;probing=false;if(++failures>=threshold){openUntil=now+cooldown;epoch++;} }
  synchronized String state(long now) { return openUntil==0?"CLOSED":now<openUntil?"OPEN":"HALF_OPEN"; }
}
