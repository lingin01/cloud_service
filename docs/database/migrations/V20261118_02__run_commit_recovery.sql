-- MySQL 8. Apply once after the runtime sample origin migration.
ALTER TABLE run_record
  ADD COLUMN runtime_pending_owner VARCHAR(255) NULL COMMENT 'Instance owning the unconfirmed final transaction',
  ADD INDEX ix_runtime_run_pending (runtime_pending_owner,id);

CREATE TABLE run_number_reservation (
  system_id BIGINT NOT NULL,
  run_date DATE NOT NULL,
  last_sequence INT NOT NULL,
  PRIMARY KEY (system_id,run_date)
) ENGINE=InnoDB;
