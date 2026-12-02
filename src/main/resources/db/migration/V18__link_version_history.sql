CREATE TABLE lf_link_version (
    link_id      BIGINT        NOT NULL,
    link_version BIGINT        NOT NULL,
    tenant_id    BIGINT        NOT NULL,
    actor_id     BIGINT        NULL,
    operation    VARCHAR(16)   NOT NULL,
    source_version BIGINT      NULL,
    recorded_at  DATETIME(6)   NOT NULL,
    original_url VARCHAR(2048) NOT NULL,
    variants     JSON          NOT NULL,
    PRIMARY KEY (link_id, link_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- The migration observes the current rules. Their earlier author and revision
-- history cannot be inferred from the creator or the mutable update timestamp.
INSERT INTO lf_link_version
    (link_id, link_version, tenant_id, actor_id, operation, recorded_at, original_url, variants)
SELECT l.id, l.link_version, l.tenant_id, NULL, 'MIGRATED', NOW(6), l.original_url,
       COALESCE(v.snapshot, JSON_ARRAY())
FROM lf_short_link l
LEFT JOIN (
    SELECT link_id, ROW_NUMBER() OVER (PARTITION BY link_id ORDER BY id) AS position_in_link,
           JSON_ARRAYAGG(JSON_OBJECT('key', variant_key, 'url', target_url,
                                     'weight', weight, 'matchRule', match_rule))
             OVER (PARTITION BY link_id ORDER BY id
                   ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) AS snapshot
    FROM lf_link_variant
) v ON v.link_id = l.id AND v.position_in_link = 1
WHERE l.deleted = 0;
