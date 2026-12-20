-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
-- SPDX-License-Identifier: AGPL-3.0-or-later
-- Additive PostgreSQL migration for managed deployments. Desktop uses Hibernate schema update.
-- Existing truncated events cannot be reconstructed; retain their original values unchanged.
ALTER TABLE IF EXISTS tabular_audit_event ADD COLUMN IF NOT EXISTS source_version VARCHAR(128);
ALTER TABLE IF EXISTS tabular_audit_event ADD COLUMN IF NOT EXISTS batch_id VARCHAR(64);
ALTER TABLE IF EXISTS tabular_audit_event ADD COLUMN IF NOT EXISTS archived_at TIMESTAMP;
ALTER TABLE IF EXISTS tabular_audit_event ADD COLUMN IF NOT EXISTS archived_by BIGINT;
CREATE INDEX IF NOT EXISTS idx_tabular_audit_cursor ON tabular_audit_event(plugin_id, project_id, table_ref, id);
ALTER TABLE IF EXISTS extraction_run ADD COLUMN IF NOT EXISTS model_retries INTEGER;
ALTER TABLE IF EXISTS extraction_run ADD COLUMN IF NOT EXISTS rate_limit_errors INTEGER;
