-- Perfetto v59.1. Run on the separate TV diagnostic capture.
INCLUDE PERFETTO MODULE android.memory.lmk;
SELECT (SELECT coalesce(sum(value),0) FROM stats WHERE severity IN ('data_loss','error')) AS data_loss,
       (SELECT count(*) FROM android_lmk_events) AS lmk_kills;
WITH windows AS (
  SELECT row_number() OVER (ORDER BY ts) AS trial, ts, dur, ts+dur AS finish
  FROM slice WHERE name='A7 request to motion' AND dur>0
)
SELECT w.trial, cast(c.value AS INT) AS picture,
       round((c.ts-w.ts)/1e6,3) AS before_choice_ms,
       round((w.finish-c.ts)/1e6,3) AS after_choice_ms,
       round(w.dur/1e6,3) AS total_ms
FROM windows w
LEFT JOIN (SELECT c.ts,c.value FROM counter c JOIN track t ON t.id=c.track_id
           WHERE t.name='A7 selected entry') c ON c.ts BETWEEN w.ts AND w.finish
ORDER BY 1;
