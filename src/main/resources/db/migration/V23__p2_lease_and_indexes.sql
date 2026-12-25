-- V23: Lease columns and composite indexes for multi-instance SKIP LOCKED relays,
-- webhook endpoint lookups, and covering click-log stats queries.

-- Outbox relay lease claiming: rows transition PENDING -> PROCESSING (with locked_until) -> SENT/FAILED.
ALTER TABLE lf_outbox
    ADD COLUMN locked_until DATETIME NULL AFTER next_attempt_at;
CREATE INDEX idx_outbox_status_lock ON lf_outbox (status, locked_until, id);

-- Webhook delivery relay lease claiming + newest-delivery-by-endpoint lookup.
ALTER TABLE lf_webhook_delivery
    ADD COLUMN locked_until DATETIME NULL AFTER next_attempt_at;
CREATE INDEX idx_webhook_del_status_lock ON lf_webhook_delivery (status, locked_until, id);
CREATE INDEX idx_webhook_del_endpoint_id ON lf_webhook_delivery (endpoint_id, id);

-- Covering index for ClickStatsService.stats() (countDistinctIps, selectDailyClicks, selectDailyUv)
-- so windowed PV/UV queries are satisfied index-only without table lookups.
CREATE INDEX idx_click_log_link_time_ip ON lf_click_log (link_id, clicked_at, ip);
