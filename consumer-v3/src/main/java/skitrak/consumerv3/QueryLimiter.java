package skitrak.consumerv3;
/** Local token bucket protects the shared DB connection pool from query bursts. */
final class QueryLimiter {
  private final int rate;private double tokens;private long last=System.nanoTime();
  QueryLimiter(int rate){this.rate=rate;tokens=rate;}
  synchronized boolean allow(){long now=System.nanoTime();tokens=Math.min(rate,tokens+(now-last)/1e9*rate);last=now;if(tokens<1)return false;tokens--;return true;}
}
