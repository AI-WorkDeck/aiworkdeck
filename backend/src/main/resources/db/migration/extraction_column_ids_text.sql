-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
-- SPDX-License-Identifier: AGPL-3.0-or-later
-- dev-board#2908: databases first created by 0.96.0 have these two columns as varchar(2048); fresh installs have TEXT.
-- The backend applies the same change at startup (ExtractionColumnTypeRepair), so running this by hand is optional.
-- PostgreSQL: varchar -> text does not rewrite the table, and on a column that is already text it changes nothing.
SET lock_timeout = '10s';
ALTER TABLE IF EXISTS extraction_run ALTER COLUMN columns_json TYPE TEXT;
ALTER TABLE IF EXISTS extraction_file ALTER COLUMN column_ids TYPE TEXT;
