-- Read-only, same persisted snapshot for every comparison.
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
WITH raw AS (SELECT count(*) AS runs,sum(vertical) AS vertical FROM swipe_events),
     skier AS (SELECT sum(runs) AS runs,sum(vertical) AS vertical FROM skier_day_stats),
     lift AS (SELECT sum(runs) AS runs FROM skier_lift_stats),
     minute AS (SELECT sum(swipes) AS runs,sum(vertical) AS vertical FROM resort_minute_stats)
SELECT raw.runs AS raw_rows,raw.vertical AS raw_vertical,skier.runs AS skier_runs,lift.runs AS lift_runs,
       minute.runs AS minute_runs,raw.runs=skier.runs AND raw.runs=lift.runs AND raw.runs=minute.runs
       AND raw.vertical=skier.vertical AND raw.vertical=minute.vertical AS totals_match
FROM raw,skier,lift,minute;

WITH anchor AS (SELECT max(ingested_at) AS t FROM swipe_events),
     boundary AS (
      SELECT m.bucket FROM resort_minute_stats m
      WHERE EXISTS (SELECT 1 FROM swipe_events WHERE ingested_at>=m.bucket-interval '1 second' AND ingested_at<m.bucket)
        AND EXISTS (SELECT 1 FROM swipe_events WHERE ingested_at>=m.bucket AND ingested_at<m.bucket+interval '1 second')
      ORDER BY m.bucket DESC LIMIT 1
     ),
     windows(label,lo,hi) AS (
      SELECT 'latest hour',t-interval '1 hour',t+interval '1 microsecond' FROM anchor UNION ALL
      SELECT 'historical hour',t-interval '2 hours',t-interval '1 hour' FROM anchor UNION ALL
      SELECT 'minute boundary',bucket-interval '1 second',bucket+interval '1 second' FROM boundary
     )
SELECT label,raw.n AS raw_distinct,summary.n AS summary_distinct,raw.swipes,summary.swipes AS summary_swipes,
       raw.n=summary.n AND raw.swipes=summary.swipes AS exact_match
FROM windows CROSS JOIN LATERAL (
 SELECT count(DISTINCT skier_id) AS n,count(*) AS swipes FROM swipe_events WHERE ingested_at>=lo AND ingested_at<hi
) raw CROSS JOIN LATERAL (
 SELECT coalesce(sum(bit_count(bits)),0) AS n,coalesce(sum(swipes),0) AS swipes
 FROM (SELECT block_id,bit_or(members) AS bits,sum(swipes) AS swipes
       FROM window_skier_masks(lo,hi) GROUP BY block_id) blocks
) summary;
COMMIT;
