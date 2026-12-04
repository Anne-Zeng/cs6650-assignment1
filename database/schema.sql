-- Version 1. Run against a dedicated PostgreSQL 17 database; never reset course data.
CREATE TABLE IF NOT EXISTS schema_version(version integer PRIMARY KEY);
CREATE TABLE IF NOT EXISTS swipe_events (
 event_id uuid PRIMARY KEY, fingerprint text NOT NULL, season integer NOT NULL,
 resort_id integer NOT NULL CHECK(resort_id BETWEEN 1 AND 10),
 day_id integer NOT NULL CHECK(day_id BETWEEN 1 AND 366), skier_id bigint NOT NULL CHECK(skier_id>0),
 lift_id integer NOT NULL CHECK(lift_id BETWEEN 1 AND 40), vertical integer NOT NULL CHECK(vertical BETWEEN 60 AND 400),
 run_minute integer NOT NULL CHECK(run_minute BETWEEN 1 AND 360),
 ingested_at timestamptz NOT NULL, persisted_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX IF NOT EXISTS events_time_skier ON swipe_events(ingested_at,skier_id);
CREATE INDEX IF NOT EXISTS events_persisted_time ON swipe_events(persisted_at DESC);
CREATE TABLE IF NOT EXISTS skier_day_stats (
 season integer NOT NULL,resort_id integer NOT NULL,day_id integer NOT NULL,skier_id bigint NOT NULL,
 runs bigint NOT NULL,vertical bigint NOT NULL,last_activity timestamptz NOT NULL,
 PRIMARY KEY(season,resort_id,day_id,skier_id)
);
-- selectivity：一个条件能把候选行缩小多少。例如查一个 skierID 通常只匹配很小一部分记录，所以个人查询的索引把 skier_id 放在首列
-- 写入代价：新增或更新记录时，PostgreSQL 还要维护相关索引，产生额外的写入和 WAL 日志
CREATE INDEX IF NOT EXISTS stats_skier ON skier_day_stats(skier_id,season,resort_id,day_id);
-- Indexing 回答“数据已经在数据库里，要找某雪场当天的前 100 名，怎样才能快速找到？” 前三列定位赛季、雪场和日期，后两列恰好按排行榜需要的顺序排列
CREATE INDEX IF NOT EXISTS stats_leaderboard ON skier_day_stats(season,resort_id,day_id,vertical DESC,skier_id);
CREATE TABLE IF NOT EXISTS skier_lift_stats (
 season integer NOT NULL,resort_id integer NOT NULL,day_id integer NOT NULL,skier_id bigint NOT NULL,
 lift_id integer NOT NULL,runs bigint NOT NULL,PRIMARY KEY(season,resort_id,day_id,skier_id,lift_id)
);
CREATE INDEX IF NOT EXISTS lifts_skier ON skier_lift_stats(skier_id,season,resort_id,day_id);
CREATE TABLE IF NOT EXISTS skier_resort_activity (
 skier_id bigint NOT NULL,resort_id integer NOT NULL,last_activity timestamptz NOT NULL,
 PRIMARY KEY(skier_id,resort_id)
);
CREATE TABLE IF NOT EXISTS resort_minute_stats (
 bucket timestamptz NOT NULL,resort_id integer NOT NULL,swipes bigint NOT NULL,vertical bigint NOT NULL,
 PRIMARY KEY(bucket,resort_id)
);
INSERT INTO schema_version VALUES(1) ON CONFLICT DO NOTHING;

-- Incremental exact membership sets. Separate resort rows keep distinct writers
-- off the same hot row. One set represents a block of 1,024 possible skier IDs.
CREATE TABLE IF NOT EXISTS skier_minute_masks (
 bucket timestamptz NOT NULL, resort_id integer NOT NULL, block_id integer NOT NULL,
 members bit(1024) NOT NULL, swipes bigint NOT NULL,
 PRIMARY KEY(bucket,resort_id,block_id)
) WITH (fillfactor=75);
CREATE TABLE IF NOT EXISTS mask_coverage (
 singleton boolean PRIMARY KEY CHECK(singleton), complete_from timestamptz NOT NULL
);
CREATE OR REPLACE FUNCTION collect_skier_masks() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 INSERT INTO skier_minute_masks
 SELECT date_trunc('minute',ingested_at,'UTC'), resort_id, (skier_id/1024)::integer,
        bit_or(set_bit(B'0'::bit(1024),(skier_id%1024)::integer,1)), count(*)
 FROM inserted_events GROUP BY 1,2,3 ORDER BY 1,2,3
 ON CONFLICT(bucket,resort_id,block_id) DO UPDATE
 SET members=skier_minute_masks.members | excluded.members,
     swipes=skier_minute_masks.swipes + excluded.swipes;
 RETURN NULL;
END $$;

-- Install the trigger and capture historical coverage atomically. A database
-- upgraded from v1 is immediately correct, including queries before the cutoff.
DO $$
BEGIN
 IF NOT EXISTS (SELECT 1 FROM mask_coverage) THEN
  LOCK TABLE swipe_events IN SHARE ROW EXCLUSIVE MODE;
  IF NOT EXISTS (SELECT 1 FROM mask_coverage) THEN
   CREATE TRIGGER collect_inserted_skier_masks AFTER INSERT ON swipe_events
    REFERENCING NEW TABLE AS inserted_events FOR EACH STATEMENT EXECUTE FUNCTION collect_skier_masks();
   INSERT INTO mask_coverage VALUES (true,COALESCE(
    date_trunc('minute',(SELECT max(ingested_at) FROM swipe_events),'UTC') + interval '1 minute',
    '-infinity'::timestamptz));
  END IF;
 END IF;
END $$;

CREATE OR REPLACE FUNCTION window_skier_masks(start_at timestamptz, end_at timestamptz)
RETURNS TABLE(bucket timestamptz, block_id integer, members bit(1024), swipes bigint)
LANGUAGE sql STABLE AS $$
 WITH limits AS (
  SELECT least(end_at,greatest(complete_from,
    CASE WHEN start_at=date_trunc('minute',start_at,'UTC') THEN start_at
         ELSE date_trunc('minute',start_at,'UTC') + interval '1 minute' END)) AS lo,
    date_trunc('minute',end_at,'UTC') AS hi FROM mask_coverage WHERE singleton LIMIT 1
 ), edges AS (
  SELECT e.ingested_at,e.skier_id FROM swipe_events e,limits
  WHERE e.ingested_at>=start_at AND e.ingested_at<lo
  UNION ALL
  SELECT e.ingested_at,e.skier_id FROM swipe_events e,limits
  WHERE e.ingested_at>=greatest(lo,hi) AND e.ingested_at<end_at
 )
 SELECT m.bucket,m.block_id,m.members,m.swipes FROM skier_minute_masks m,limits
 WHERE m.bucket>=lo AND m.bucket<hi
 UNION ALL
 SELECT date_trunc('minute',ingested_at,'UTC'),(skier_id/1024)::integer,
        bit_or(set_bit(B'0'::bit(1024),(skier_id%1024)::integer,1)),count(*)
 FROM edges GROUP BY 1,2
$$;
INSERT INTO schema_version VALUES(2) ON CONFLICT DO NOTHING;

-- Bootstrap the first snapshot and its freshness marker in one transaction.
CREATE TABLE IF NOT EXISTS resort_daily_refresh (
 singleton boolean PRIMARY KEY CHECK (singleton), last_updated_at timestamptz NOT NULL
);
DO $$
BEGIN
 CREATE MATERIALIZED VIEW IF NOT EXISTS resort_daily_lift_totals AS
 SELECT (bucket AT TIME ZONE 'UTC')::date AS scan_date, resort_id,
        sum(swipes)::bigint AS lift_scans, sum(vertical)::bigint AS cumulative_vertical
 FROM resort_minute_stats
 GROUP BY 1,2;
 CREATE UNIQUE INDEX IF NOT EXISTS resort_daily_lift_totals_key
   ON resort_daily_lift_totals(scan_date,resort_id);
 INSERT INTO resort_daily_refresh VALUES (true, statement_timestamp()) ON CONFLICT DO NOTHING;
END $$;
INSERT INTO schema_version VALUES(3) ON CONFLICT DO NOTHING;
