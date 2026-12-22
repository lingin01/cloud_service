-- MySQL 8. A historical height correction requests both value bases for the affected period version.
-- Committed version, height snapshots and other aggregation keys remain visible until the rebuild commits.
ALTER TABLE period_run_summary
  ADD COLUMN actual_height_rebuild_pending TINYINT NOT NULL DEFAULT 0
    COMMENT 'Rebuild measured and display height summaries for the pending historical correction',
  ADD CONSTRAINT ck_period_actual_height_rebuild CHECK (actual_height_rebuild_pending IN (0,1));
