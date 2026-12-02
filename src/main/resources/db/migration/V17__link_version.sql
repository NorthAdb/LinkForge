-- Existing links start at version 1 with the configuration present at migration.
ALTER TABLE lf_short_link ADD COLUMN link_version BIGINT NOT NULL DEFAULT 1;
