-- V22: Composite query indexes for tenant-scoped link listing and bounded click reconciliation.

-- Supports ShortLinkService.pageOwn():
--   WHERE tenant_id = ? AND created_by = ? AND deleted = 0 ORDER BY id DESC
CREATE INDEX idx_link_tenant_creator_del_id ON lf_short_link (tenant_id, created_by, deleted, id);

-- Supports ClickLogReconciler.selectUnconsumed():
--   WHERE event_id IS NULL AND clicked_at >= ? ORDER BY clicked_at ASC, id ASC
CREATE INDEX idx_click_log_event_clicked_id ON lf_click_log (event_id, clicked_at, id);
