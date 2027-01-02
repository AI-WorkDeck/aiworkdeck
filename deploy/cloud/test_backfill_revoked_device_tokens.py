#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Unit tests for deploy/cloud/backfill-revoked-device-tokens.py (dev-board#3274)."""

from __future__ import annotations

import hashlib
import importlib.util
import json
import os
import pathlib
import sqlite3
import tempfile
import unittest

SCRIPT_PATH = pathlib.Path(__file__).resolve().parent / "backfill-revoked-device-tokens.py"
SPEC = importlib.util.spec_from_file_location("backfill_revoked_device_tokens", SCRIPT_PATH)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
import sys
sys.modules[SPEC.name] = MOD
SPEC.loader.exec_module(MOD)


def sha256(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def scratch_base() -> str | None:
    return "/Volumes/AgentScratch" if os.path.isdir("/Volumes/AgentScratch") else None


class BackfillRevokedDeviceTokensTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(dir=scratch_base(), prefix="awd_backfill_test_")
        self.root = pathlib.Path(self._tmp.name)
        self.db_path = self.root / "website.db"
        self._init_website_db()

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _init_website_db(self) -> None:
        conn = sqlite3.connect(self.db_path)
        conn.executescript(
            """
            CREATE TABLE users (id TEXT PRIMARY KEY, deletedAt TEXT);
            CREATE TABLE api_keys (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              userId TEXT NOT NULL,
              keyHash TEXT NOT NULL UNIQUE,
              prefix TEXT NOT NULL,
              createdAt TEXT NOT NULL,
              revokedAt TEXT
            );
            CREATE TABLE sign_in_change (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              userId TEXT NOT NULL,
              keyId INTEGER,
              at TEXT NOT NULL,
              deleted INTEGER NOT NULL DEFAULT 0
            );
            """
        )
        # Users: CN-ACCT-2 (canary), acc-active, acc-legacy, acc-pw, acc-deleted
        conn.executemany(
            "INSERT INTO users (id, deletedAt) VALUES (?, ?)",
            [
                ("CN-ACCT-2", None),
                ("acc-active", None),
                ("acc-legacy", None),
                ("acc-pw", None),
                ("acc-deleted", "2026-12-20T01:00:00.000Z"),
            ],
        )
        # Note: Asia/Shanghai is UTC+8.
        conn.executemany(
            "INSERT INTO api_keys (userId, keyHash, prefix, createdAt, revokedAt) VALUES (?, ?, ?, ?, ?)",
            [
                # CN-ACCT-2: 1 revoked fingerprinted key, 1 active fingerprinted key
                ("CN-ACCT-2", sha256("awdk_cn2_revoked"), "awdk_cn2_rev", "2026-12-18T02:00:00.000Z", "2026-12-25T04:00:00.000Z"),
                ("CN-ACCT-2", sha256("awdk_cn2_active"), "awdk_cn2_act", "2026-12-26T02:00:00.000Z", None),
                # acc-legacy: 1 revoked key at 2026-12-01T02:00:00Z (= 10:00:00+08), 1 active key at 2026-12-01T02:30:00Z (= 10:30:00+08)
                ("acc-legacy", sha256("awdk_leg_rev"), "awdk_leg_rev", "2026-12-01T02:00:00.000Z", "2026-12-10T03:00:00.000Z"),
                ("acc-legacy", sha256("awdk_leg_act"), "awdk_leg_act", "2026-12-01T02:30:00.000Z", None),
                # Ambiguous pair within 10s of each other (one revoked, one active)
                ("acc-legacy", sha256("awdk_amb_rev"), "awdk_amb_rev", "2026-12-05T02:00:00.000Z", "2026-12-06T02:00:00.000Z"),
                ("acc-legacy", sha256("awdk_amb_act"), "awdk_amb_act", "2026-12-05T02:00:10.000Z", None),
                # acc-active: 0 active keys, 1 revoked key (for --include-no-active-keys test)
                ("acc-active", sha256("awdk_only_rev"), "awdk_only_re", "2026-11-20T00:00:00.000Z", "2026-12-15T00:00:00.000Z"),
            ],
        )
        conn.execute(
            "INSERT INTO sign_in_change (userId, keyId, at, deleted) VALUES (?, NULL, ?, 0)",
            ("acc-pw", "2026-12-12T00:00:00.000Z"),  # = 2026-12-12 08:00:00+08
        )
        conn.commit()
        conn.close()

    def _sample_tokens(self) -> list[dict]:
        return [
            # 1: CN-ACCT-2 fingerprinted revoked -> soft_revoke (hash_revoked)
            {
                "id": 1,
                "user_id": 101,
                "external_account_id": "CN-ACCT-2",
                "created_at": "2026-12-18T10:00:02.000000",
                "last_used_at": "2026-12-28T09:00:00.000000",
                "account_key_hash": sha256("awdk_cn2_revoked"),
                "revoked_at": None,
            },
            # 2: CN-ACCT-2 fingerprinted active -> skip (active_key)
            {
                "id": 2,
                "user_id": 101,
                "external_account_id": "CN-ACCT-2",
                "created_at": "2026-12-26T10:00:02.000000",
                "last_used_at": "2027-01-01T09:00:00.000000",
                "account_key_hash": sha256("awdk_cn2_active"),
                "revoked_at": None,
            },
            # 3: CN-ACCT-2 already soft-revoked -> skip (already_revoked, idempotent)
            {
                "id": 3,
                "user_id": 101,
                "external_account_id": "CN-ACCT-2",
                "created_at": "2026-12-18T10:00:05.000000",
                "last_used_at": "2026-12-19T09:00:00.000000",
                "account_key_hash": sha256("awdk_cn2_revoked"),
                "revoked_at": "2026-12-25T12:00:00.000000",
            },
            # 4: Legacy fingerprintless matching revoked key window (+5s) -> soft_revoke (legacy_time_window)
            {
                "id": 4,
                "user_id": 102,
                "external_account_id": "acc-legacy",
                "created_at": "2026-12-01T10:00:05.000000",
                "last_used_at": "2026-12-20T09:00:00.000000",
                "account_key_hash": None,
                "revoked_at": None,
            },
            # 5: Legacy fingerprintless matching active key window -> skip (not kicked!)
            {
                "id": 5,
                "user_id": 102,
                "external_account_id": "acc-legacy",
                "created_at": "2026-12-01T10:30:05.000000",
                "last_used_at": "2027-01-01T09:00:00.000000",
                "account_key_hash": None,
                "revoked_at": None,
            },
            # 6: Legacy fingerprintless overlapping both revoked and active key windows -> skip (ambiguous)
            {
                "id": 6,
                "user_id": 102,
                "external_account_id": "acc-legacy",
                "created_at": "2026-12-05T10:00:12.000000",
                "last_used_at": "2027-01-01T09:00:00.000000",
                "account_key_hash": None,
                "revoked_at": None,
            },
            # 7: Legacy fingerprintless before password change -> soft_revoke (legacy_all_signout)
            {
                "id": 7,
                "user_id": 103,
                "external_account_id": "acc-pw",
                "created_at": "2026-12-11T10:00:00.000000",
                "last_used_at": "2026-12-11T11:00:00.000000",
                "account_key_hash": None,
                "revoked_at": None,
            },
            # 8: Legacy fingerprintless after password change -> skip
            {
                "id": 8,
                "user_id": 103,
                "external_account_id": "acc-pw",
                "created_at": "2026-12-12T08:05:00.000000",
                "last_used_at": "2027-01-01T11:00:00.000000",
                "account_key_hash": None,
                "revoked_at": None,
            },
            # 9: Deleted website user -> soft_revoke (account_deleted)
            {
                "id": 9,
                "user_id": 104,
                "external_account_id": "acc-deleted",
                "created_at": "2026-11-01T10:00:00.000000",
                "last_used_at": "2026-12-01T10:00:00.000000",
                "account_key_hash": None,
                "revoked_at": None,
            },
            # 10: Legacy token with 0 active keys on website, outside 60s window -> candidate_no_active_keys by default
            {
                "id": 10,
                "user_id": 105,
                "external_account_id": "acc-active",
                "created_at": "2026-11-25T10:00:00.000000",
                "last_used_at": "2026-12-01T10:00:00.000000",
                "account_key_hash": None,
                "revoked_at": None,
            },
            # 11: Unbound local user -> skip
            {
                "id": 11,
                "user_id": 106,
                "external_account_id": None,
                "created_at": "2026-11-25T10:00:00.000000",
                "last_used_at": None,
                "account_key_hash": None,
                "revoked_at": None,
            },
        ]

    def test_dry_run_classification_sql_and_sanitization(self) -> None:
        tokens_file = self.root / "tokens.json"
        tokens_file.write_text(json.dumps(self._sample_tokens()), encoding="utf-8")
        sql_out = self.root / "out.sql"
        audit_out = self.root / "audit.json"

        rc = MOD.main(
            [
                "--website-db",
                str(self.db_path),
                "--tokens-json",
                str(tokens_file),
                "--server-tz",
                "Asia/Shanghai",
                "--output-sql",
                str(sql_out),
                "--audit-out",
                str(audit_out),
            ]
        )
        self.assertEqual(rc, 0)

        audit_text = audit_out.read_text(encoding="utf-8")
        sql_text = sql_out.read_text(encoding="utf-8")
        report = json.loads(audit_text)

        # Exactly tokens 1, 4, 7, 9 are soft_revoke; token 10 is candidate_no_active_keys; active/ambiguous/unbound skipped.
        self.assertEqual(report["softRevokeCount"], 4)
        self.assertEqual(report["candidateNoActiveKeysCount"], 1)
        revoked_ids = {item["tokenId"] for item in report["items"] if item["action"] == "soft_revoke"}
        self.assertEqual(revoked_ids, {1, 4, 7, 9})

        # SQL safety: idempotent UPDATE revoked_at only, zero DELETE, never touches last_used_at.
        exec_sql = "\n".join(line.split("--", 1)[0] for line in sql_text.splitlines())
        self.assertNotIn("DELETE", exec_sql.upper())
        self.assertNotIn("last_used_at", exec_sql.lower())
        self.assertIn("WHERE id = 1 AND revoked_at IS NULL;", sql_text)
        self.assertIn("WHERE id = 4 AND revoked_at IS NULL;", sql_text)
        self.assertIn("WHERE id = 7 AND revoked_at IS NULL;", sql_text)
        self.assertIn("WHERE id = 9 AND revoked_at IS NULL;", sql_text)
        self.assertNotIn("WHERE id = 2 ", sql_text)
        self.assertNotIn("WHERE id = 5 ", sql_text)
        self.assertNotIn("WHERE id = 6 ", sql_text)
        self.assertNotIn("WHERE id = 8 ", sql_text)
        self.assertNotIn("WHERE id = 10 ", sql_text)

        # Sanitization: no hashes or plaintext keys in audit report or SQL.
        for secret in (sha256("awdk_cn2_revoked"), sha256("awdk_cn2_active"), "awdk_", "awdt_"):
            self.assertNotIn(secret, audit_text)
            self.assertNotIn(secret, sql_text)

    def test_include_no_active_keys_and_canary_account_filter(self) -> None:
        tokens_file = self.root / "tokens.json"
        tokens_file.write_text(json.dumps(self._sample_tokens()), encoding="utf-8")
        audit_all = self.root / "audit_all.json"
        audit_canary = self.root / "audit_canary.json"

        MOD.main(
            [
                "--website-db",
                str(self.db_path),
                "--tokens-json",
                str(tokens_file),
                "--include-no-active-keys",
                "--audit-out",
                str(audit_all),
            ]
        )
        rep_all = json.loads(audit_all.read_text(encoding="utf-8"))
        self.assertEqual(rep_all["softRevokeCount"], 5)
        self.assertEqual({i["tokenId"] for i in rep_all["items"] if i["action"] == "soft_revoke"}, {1, 4, 7, 9, 10})

        MOD.main(
            [
                "--website-db",
                str(self.db_path),
                "--tokens-json",
                str(tokens_file),
                "--account-id",
                "CN-ACCT-2",
                "--audit-out",
                str(audit_canary),
            ]
        )
        rep_canary = json.loads(audit_canary.read_text(encoding="utf-8"))
        self.assertEqual(rep_canary["totalEvaluated"], 3)
        self.assertEqual(rep_canary["softRevokeCount"], 1)
        self.assertEqual(rep_canary["items"][0]["tokenId"], 1)

    def test_apply_requires_verified_non_empty_backup(self) -> None:
        with self.assertRaises(SystemExit) as cm:
            MOD.main(
                [
                    "--website-db",
                    str(self.db_path),
                    "--pg-db",
                    "aiworkdeck_cloud",
                    "--apply",
                ]
            )
        self.assertNotEqual(cm.exception.code, 0)

    def test_repro1_snapshot_skew_does_not_kick_newly_registered_user(self) -> None:
        """P1 #5 regression: user registered after website snapshot must be skipped, never soft-revoked."""
        tokens = [
            {
                "id": 201,
                "user_id": 201,
                "external_account_id": "acc-brand-new-after-snapshot",
                # Snapshot captured at 2027-01-02T04:00:00Z (= 12:00:00+08); token created 10s later
                "created_at": "2027-01-02T12:00:10.000000",
                "last_used_at": "2027-01-02T12:00:15.000000",
                "account_key_hash": sha256("awdk_brand_new"),
                "revoked_at": None,
            }
        ]
        tokens_file = self.root / "tokens_skew.json"
        tokens_file.write_text(json.dumps(tokens), encoding="utf-8")
        audit_out = self.root / "audit_skew.json"

        rc = MOD.main(
            [
                "--website-db",
                str(self.db_path),
                "--tokens-json",
                str(tokens_file),
                "--server-tz",
                "Asia/Shanghai",
                "--snapshot-at",
                "2027-01-02T04:00:00Z",
                "--audit-out",
                str(audit_out),
            ]
        )
        self.assertEqual(rc, 0)
        report = json.loads(audit_out.read_text(encoding="utf-8"))
        self.assertEqual(report["softRevokeCount"], 0)
        self.assertEqual(report["countsByActionReason"].get("skip:created_after_website_snapshot"), 1)

    def test_repro2_multi_binding_user_active_fingerprinted_token_is_not_kicked(self) -> None:
        """P1 #5 regression: multi-binding user (1 deleted old account + 1 active account) keeps active FP token."""
        # Same device_token.id=301 joined to two account_binding rows for user_id=301:
        # acc-deleted (deleted on website) and CN-ACCT-2 (active on website, active key awdk_cn2_active).
        tokens = [
            {
                "id": 301,
                "user_id": 301,
                "external_account_id": "acc-deleted",
                "created_at": "2026-12-26T10:00:02.000000",
                "last_used_at": "2027-01-01T09:00:00.000000",
                "account_key_hash": sha256("awdk_cn2_active"),
                "revoked_at": None,
            },
            {
                "id": 301,
                "user_id": 301,
                "external_account_id": "CN-ACCT-2",
                "created_at": "2026-12-26T10:00:02.000000",
                "last_used_at": "2027-01-01T09:00:00.000000",
                "account_key_hash": sha256("awdk_cn2_active"),
                "revoked_at": None,
            },
        ]
        tokens_file = self.root / "tokens_multi.json"
        tokens_file.write_text(json.dumps(tokens), encoding="utf-8")
        audit_out = self.root / "audit_multi.json"

        rc = MOD.main(
            [
                "--website-db",
                str(self.db_path),
                "--tokens-json",
                str(tokens_file),
                "--server-tz",
                "Asia/Shanghai",
                "--snapshot-at",
                "2027-01-02T04:00:00Z",
                "--audit-out",
                str(audit_out),
            ]
        )
        self.assertEqual(rc, 0)
        report = json.loads(audit_out.read_text(encoding="utf-8"))
        self.assertEqual(report["totalEvaluated"], 1, "Multi-binding rows must be aggregated to 1 decision per token_id")
        self.assertEqual(report["softRevokeCount"], 0, "Active fingerprinted token must NOT be kicked by another deleted binding")
        self.assertEqual(report["countsByActionReason"].get("skip:active_key"), 1)


if __name__ == "__main__":
    unittest.main()
