-- Run after V16 with click writers, relays and consumers paused, in a single session.
-- Existing windows are tenant + link + day. Only consumed detail can explain
-- the historic rollup: sync detail joins by log-{id}, async detail by event_id.
-- Variant keys admitted by the API are ASCII, so LOWER matches the old A/a fold.
START TRANSACTION WITH CONSISTENT SNAPSHOT;

CREATE TEMPORARY TABLE variant_repair_details AS
SELECT l.tenant_id, l.link_id, DATE(l.clicked_at) AS stat_date,
       l.variant COLLATE utf8mb4_0900_bin AS variant_key, COUNT(*) AS clicks
FROM lf_click_log l
JOIN lf_consumed_event c ON c.event_id = COALESCE(l.event_id, CONCAT('log-', l.id))
WHERE l.variant IS NOT NULL
GROUP BY tenant_id, link_id, stat_date, variant_key;

CREATE TEMPORARY TABLE variant_repair_legacy AS
SELECT tenant_id, link_id, stat_date,
       LOWER(dim_value) COLLATE utf8mb4_0900_bin AS folded_key, SUM(clicks) AS clicks
FROM lf_click_dim_daily
WHERE dim_type = 'variant'
GROUP BY tenant_id, link_id, stat_date, folded_key;

CREATE TEMPORARY TABLE variant_repair_folded AS
SELECT tenant_id, link_id, stat_date,
       LOWER(variant_key) COLLATE utf8mb4_0900_bin AS folded_key, SUM(clicks) AS clicks
FROM variant_repair_details
GROUP BY tenant_id, link_id, stat_date, folded_key;

CREATE TEMPORARY TABLE variant_repair_windows AS
SELECT old.tenant_id, old.link_id, old.stat_date, SUM(old.clicks) AS aggregate_clicks,
       SUM(COALESCE(detail.clicks, 0)) AS detail_clicks,
       SUM(old.clicks <> COALESCE(detail.clicks, 0)) AS mismatched_buckets
FROM variant_repair_legacy old
LEFT JOIN variant_repair_folded detail USING (tenant_id, link_id, stat_date, folded_key)
GROUP BY old.tenant_id, old.link_id, old.stat_date;

-- Retained consumed detail for a folded key outside the existing rollup is
-- also an inconsistency. Keep the whole existing day intact in either direction.
UPDATE variant_repair_windows w
JOIN (
    SELECT d.tenant_id, d.link_id, d.stat_date, SUM(d.clicks) AS extra_clicks, COUNT(*) AS extra_buckets
    FROM variant_repair_folded d
    LEFT JOIN variant_repair_legacy old USING (tenant_id, link_id, stat_date, folded_key)
    WHERE old.folded_key IS NULL
    GROUP BY d.tenant_id, d.link_id, d.stat_date
) extra USING (tenant_id, link_id, stat_date)
SET w.detail_clicks = w.detail_clicks + extra.extra_clicks,
    w.mismatched_buckets = w.mismatched_buckets + extra.extra_buckets;

DELETE buckets FROM lf_click_dim_daily buckets
JOIN variant_repair_windows w USING (tenant_id, link_id, stat_date)
LEFT JOIN variant_repair_details d
  ON d.tenant_id = buckets.tenant_id AND d.link_id = buckets.link_id AND d.stat_date = buckets.stat_date
 AND d.variant_key = buckets.dim_value COLLATE utf8mb4_0900_bin
WHERE buckets.dim_type = 'variant' AND w.mismatched_buckets = 0 AND d.variant_key IS NULL;

INSERT INTO lf_click_dim_daily (tenant_id, link_id, stat_date, dim_type, dim_value, clicks)
SELECT d.tenant_id, d.link_id, d.stat_date, 'variant', d.variant_key, d.clicks
FROM variant_repair_details d
JOIN variant_repair_windows w USING (tenant_id, link_id, stat_date)
WHERE w.mismatched_buckets = 0
ON DUPLICATE KEY UPDATE clicks = d.clicks;

COMMIT;

SELECT tenant_id, link_id, stat_date, aggregate_clicks, detail_clicks,
       CASE WHEN mismatched_buckets = 0 THEN 'REBUILT' ELSE 'UNRECOVERABLE' END AS repair_status
FROM variant_repair_windows
ORDER BY tenant_id, link_id, stat_date;

DROP TEMPORARY TABLE variant_repair_windows, variant_repair_folded, variant_repair_legacy, variant_repair_details;
