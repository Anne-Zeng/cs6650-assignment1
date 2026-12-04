package skitrak.consumerv3;
import java.util.*;
import java.util.concurrent.atomic.*;
/** Fixed memory, reported percentiles are bucket upper bounds, never exact samples. */
final class TimingHistogram {
  private final long[] upper={1,2,5,10,20,50,100,200,500,1000,2000,5000,10000,30000,60000,Long.MAX_VALUE};
  private final AtomicLongArray counts=new AtomicLongArray(upper.length);
  private final AtomicLong samples=new AtomicLong(),total=new AtomicLong();
  void record(long nanos){total.addAndGet(nanos);for(int i=0;i<upper.length;i++)if(nanos/1e6<=upper[i]){counts.incrementAndGet(i);break;}samples.incrementAndGet();}
  Map<String,Object> metrics(){Map<String,Object> m=new LinkedHashMap<>();long n=samples.get();m.put("samples",n);m.put("avgMs",n==0?0:total.get()/(n*1e6));m.put("p50Ms",percentile(n,.5));m.put("p95Ms",percentile(n,.95));m.put("p99Ms",percentile(n,.99));m.put("percentilesAreBucketUpperBounds",true);
    // Two drained snapshots can be subtracted to recover one run's distribution.
    Map<String,Long> buckets = new LinkedHashMap<>();
    for (int i=0; i<upper.length; i++)
      buckets.put(upper[i] == Long.MAX_VALUE ? ">60000" : Long.toString(upper[i]), counts.get(i));
    m.put("bucketCountsMs", buckets);
    return m;
  }
  private Object percentile(long n,double p){if(n==0)return null;long sum=0;for(int i=0;i<upper.length;i++){sum+=counts.get(i);if(sum>=Math.ceil(n*p))return upper[i]==Long.MAX_VALUE?">60000":upper[i];}return null;}
}
