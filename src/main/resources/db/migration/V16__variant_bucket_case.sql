-- Keep V15 equivalence for device/referer_host/os/browser. Variant buckets
-- additionally include their exact bytes, as variant keys are case-sensitive.
ALTER TABLE lf_click_dim_daily
    ADD COLUMN variant_key_bytes VARBINARY(512)
        GENERATED ALWAYS AS (CASE WHEN dim_type = 'variant' THEN CAST(dim_value AS BINARY) ELSE '' END) STORED,
    DROP INDEX uk_dim_link_date_value,
    ADD UNIQUE KEY uk_dim_link_date_value (link_id, stat_date, dim_type, dim_value, variant_key_bytes);

-- Old rows keep their counts. Use ops/sql/rebuild-variant-buckets.sql to rebuild
-- existing windows that are fully supported by retained consumed detail.
