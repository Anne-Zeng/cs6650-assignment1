-- Optional v1 historical acceleration. Run after drain. The raw table lock
-- keeps the replacement counts consistent with concurrent trigger maintenance.
BEGIN;
LOCK TABLE swipe_events IN SHARE MODE;
INSERT INTO skier_minute_masks
SELECT date_trunc('minute',ingested_at,'UTC'),resort_id,(skier_id/1024)::integer,
       bit_or(set_bit(B'0'::bit(1024),(skier_id%1024)::integer,1)),count(*)
FROM swipe_events WHERE ingested_at < (SELECT complete_from FROM mask_coverage)
GROUP BY 1,2,3 ORDER BY 1,2,3
ON CONFLICT(bucket,resort_id,block_id) DO UPDATE SET members=excluded.members, swipes=excluded.swipes;
UPDATE mask_coverage SET complete_from='-infinity' WHERE complete_from>'-infinity';
COMMIT;
ANALYZE skier_minute_masks;
