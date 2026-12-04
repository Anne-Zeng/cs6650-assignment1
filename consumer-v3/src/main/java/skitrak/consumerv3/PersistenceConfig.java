package skitrak.consumerv3;

import skitrak.common.Env;

final class PersistenceConfig {
  final String url=Env.get("DB_URL","jdbc:postgresql://localhost:5432/skitrak");
  final String user=Env.get("DB_USER","skitrak");
  final String password=Env.get("DB_PASSWORD","");
  final int season=Env.integer("SEASON_ID",2026,2000,9999);
  final int batchSize=Env.integer("DB_BATCH_SIZE",500,1,5000);
  final int flushMs=Env.integer("DB_FLUSH_MS",100,10,10000);
  final int writers=Env.integer("DB_WRITERS",2,1,10);
  final int poolSize=Env.integer("DB_POOL_SIZE",4,2,32);
  final int timeoutMs=Env.integer("DB_TIMEOUT_MS",2000,250,30000);
  final int breakerThreshold=Env.integer("DB_BREAKER_FAILURES",3,1,100);
  final int breakerOpenMs=Env.integer("DB_BREAKER_OPEN_MS",3000,100,60000);
  final int journalLimit=Env.integer("JOURNAL_MAX_PENDING_PER_RESORT",2000,1,1000000);
  final int apiPerSecond=Env.integer("QUERY_RATE_LIMIT",50,1,10000);
  final int reportRefreshSeconds=Env.integer("RESORT_REPORT_REFRESH_SECONDS",300,1,86400);
}
