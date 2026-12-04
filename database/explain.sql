-- Run after representative load, not as a claim that indexes are optimal on empty tables.
ANALYZE;
EXPLAIN (ANALYZE,BUFFERS) SELECT resort_id,day_id,runs,vertical FROM skier_day_stats WHERE skier_id=1 AND season=2026;
EXPLAIN (ANALYZE,BUFFERS) SELECT skier_id,vertical,runs FROM skier_day_stats WHERE season=2026 AND resort_id=1 AND day_id=1 ORDER BY vertical DESC,skier_id LIMIT 100;
EXPLAIN (ANALYZE,BUFFERS) SELECT resort_id,last_activity FROM skier_resort_activity WHERE skier_id=1;
BEGIN READ ONLY;
SET LOCAL jit=off;
EXPLAIN (ANALYZE,BUFFERS) SELECT COALESCE(SUM(bit_count(members)),0)::bigint FROM (SELECT bit_or(members) AS members FROM window_skier_masks(NOW()-INTERVAL '1 hour',NOW()) GROUP BY block_id) active;
COMMIT;
