-- Historic details and older messages have no attributable route version.
ALTER TABLE lf_click_log ADD COLUMN link_version BIGINT NULL;
