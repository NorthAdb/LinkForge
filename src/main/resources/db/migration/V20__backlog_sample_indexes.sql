-- Covers the backlog sample's status count and oldest pending creation time.
ALTER TABLE lf_outbox
    ADD INDEX idx_outbox_status_created (status, created_at);

ALTER TABLE lf_webhook_delivery
    ADD INDEX idx_webhook_status_created (status, created_at);
