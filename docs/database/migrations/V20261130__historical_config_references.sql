-- Imported runs can reference a foreign configuration snapshot without publishing a PLC configuration or creating a draft.
ALTER TABLE system_config_version DROP CHECK ck_config_publish,
 ADD CONSTRAINT ck_config_publish CHECK (
   (status IN ('DRAFT','HISTORY') AND published_by IS NULL AND published_at IS NULL)
   OR (status='PUBLISHED' AND published_by IS NOT NULL AND published_at IS NOT NULL));
