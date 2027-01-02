#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""
Historical residual device_token soft-revocation backfill (dev-board#3274).

Reconciles active (revoked_at IS NULL) rows in cloud/case PostgreSQL `device_token`
against the website SQLite DB (`api_keys`, `users`, `sign_in_change`) to close
pre-PR-#431 / pre-SignInChangeService residual tokens WITHOUT deleting any rows
and WITHOUT touching `last_used_at`.

Safety guarantees:
  - Website SQLite DB is opened strictly read-only (URI mode=ro).
  - Default mode is --dry-run (no database writes).
  - --apply requires --backup-verified <non-empty pg_dump path>.
  - Emits only idempotent `UPDATE device_token SET revoked_at = ... WHERE id = ... AND revoked_at IS NULL;`.
  - Never prints or logs plaintext tokens, token_hash, or account_key_hash.
"""

from __future__ import annotations

import argparse
import dataclasses
import datetime as dt
import json
import os
import pathlib
import sqlite3
import subprocess
import sys
from typing import Any
from zoneinfo import ZoneInfo

# Matches SignInChangeService.ISSUE_SKEW and SignInChangeService.ISSUE_WINDOW exactly.
ISSUE_SKEW = dt.timedelta(seconds=5)
ISSUE_WINDOW = dt.timedelta(minutes=1)


@dataclasses.dataclass(frozen=True)
class WebsiteKey:
    key_id: int
    user_id: str
    key_hash: str
    created_at: dt.datetime  # naive local datetime in server_tz
    revoked_at: dt.datetime | None  # naive local datetime in server_tz


@dataclasses.dataclass(frozen=True)
class WebsiteSnapshot:
    keys_by_hash: dict[str, WebsiteKey]
    keys_by_user: dict[str, list[WebsiteKey]]
    deleted_users: set[str]
    known_users: set[str]
    last_full_signout_by_user: dict[str, dt.datetime]  # naive local datetime in server_tz


@dataclasses.dataclass(frozen=True)
class DeviceTokenRow:
    token_id: int
    user_id: int
    external_account_id: str | None
    created_at: dt.datetime  # naive local datetime in server_tz
    last_used_at: dt.datetime | None
    account_key_hash: str | None
    revoked_at: dt.datetime | None


@dataclasses.dataclass(frozen=True)
class Decision:
    token_id: int
    user_id: int
    external_account_id: str | None
    has_fingerprint: bool
    action: str  # "soft_revoke" | "candidate_no_active_keys" | "review_orphan_hash" | "skip"
    reason: str
    token_created_at: str
    revoked_at_to_set: str | None


def parse_iso_to_local_naive(value: str | None, server_tz: dt.tzinfo) -> dt.datetime | None:
    if not value:
        return None
    text = value.strip()
    if not text:
        return None
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    parsed = dt.datetime.fromisoformat(text)
    if parsed.tzinfo is None:
        return parsed.replace(tzinfo=None)
    return parsed.astimezone(server_tz).replace(tzinfo=None)


def parse_pg_local_naive(value: str | None) -> dt.datetime | None:
    if not value:
        return None
    text = value.strip()
    if not text:
        return None
    if text.endswith("Z"):
        text = text[:-1]
    parsed = dt.datetime.fromisoformat(text)
    return parsed.replace(tzinfo=None)


def format_pg_timestamp(value: dt.datetime) -> str:
    return value.strftime("%Y-%m-%d %H:%M:%S.%f")


def load_website_from_sqlite(db_path: pathlib.Path, server_tz: dt.tzinfo) -> WebsiteSnapshot:
    if not db_path.is_file():
        raise FileNotFoundError(f"Website SQLite DB not found: {db_path}")
    uri = f"file:{db_path.resolve()}?mode=ro"
    conn = sqlite3.connect(uri, uri=True)
    conn.row_factory = sqlite3.Row
    try:
        keys_by_hash: dict[str, WebsiteKey] = {}
        keys_by_user: dict[str, list[WebsiteKey]] = {}
        for row in conn.execute("SELECT id, userId, keyHash, createdAt, revokedAt FROM api_keys"):
            created = parse_iso_to_local_naive(row["createdAt"], server_tz)
            if created is None:
                continue
            revoked = parse_iso_to_local_naive(row["revokedAt"], server_tz)
            wk = WebsiteKey(
                key_id=int(row["id"]),
                user_id=str(row["userId"]),
                key_hash=str(row["keyHash"]),
                created_at=created,
                revoked_at=revoked,
            )
            keys_by_hash[wk.key_hash] = wk
            keys_by_user.setdefault(wk.user_id, []).append(wk)

        known_users: set[str] = set()
        deleted_users: set[str] = set()
        user_cols = {r["name"] for r in conn.execute("PRAGMA table_info(users)")}
        if "deletedAt" in user_cols:
            for row in conn.execute("SELECT id, deletedAt FROM users"):
                uid = str(row["id"])
                known_users.add(uid)
                if row["deletedAt"]:
                    deleted_users.add(uid)
        else:
            for row in conn.execute("SELECT id FROM users"):
                known_users.add(str(row["id"]))

        last_full_signout_by_user: dict[str, dt.datetime] = {}
        tables = {r["name"] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        if "sign_in_change" in tables:
            sc_cols = {r["name"] for r in conn.execute("PRAGMA table_info(sign_in_change)")}
            has_deleted = "deleted" in sc_cols
            sql = (
                "SELECT userId, keyId, at, deleted FROM sign_in_change"
                if has_deleted
                else "SELECT userId, keyId, at, 0 AS deleted FROM sign_in_change"
            )
            for row in conn.execute(sql):
                uid = str(row["userId"])
                if int(row["deleted"] or 0) == 1:
                    deleted_users.add(uid)
                    continue
                if row["keyId"] is None:
                    at = parse_iso_to_local_naive(row["at"], server_tz)
                    if at is not None:
                        prev = last_full_signout_by_user.get(uid)
                        if prev is None or at > prev:
                            last_full_signout_by_user[uid] = at

        return WebsiteSnapshot(
            keys_by_hash=keys_by_hash,
            keys_by_user=keys_by_user,
            deleted_users=deleted_users,
            known_users=known_users,
            last_full_signout_by_user=last_full_signout_by_user,
        )
    finally:
        conn.close()


def load_website_from_json(json_path: pathlib.Path, server_tz: dt.tzinfo) -> WebsiteSnapshot:
    data = json.loads(json_path.read_text(encoding="utf-8"))
    keys_by_hash: dict[str, WebsiteKey] = {}
    keys_by_user: dict[str, list[WebsiteKey]] = {}
    for row in data.get("api_keys", []):
        created = parse_iso_to_local_naive(row.get("createdAt"), server_tz)
        if created is None:
            continue
        wk = WebsiteKey(
            key_id=int(row["id"]),
            user_id=str(row["userId"]),
            key_hash=str(row["keyHash"]),
            created_at=created,
            revoked_at=parse_iso_to_local_naive(row.get("revokedAt"), server_tz),
        )
        keys_by_hash[wk.key_hash] = wk
        keys_by_user.setdefault(wk.user_id, []).append(wk)
    known_users = {str(u["id"]) for u in data.get("users", [])}
    deleted_users = {str(u["id"]) for u in data.get("users", []) if u.get("deletedAt")}
    last_full: dict[str, dt.datetime] = {}
    for row in data.get("sign_in_change", []):
        uid = str(row["userId"])
        if row.get("deleted"):
            deleted_users.add(uid)
        elif row.get("keyId") is None:
            at = parse_iso_to_local_naive(row.get("at"), server_tz)
            if at is not None and (uid not in last_full or at > last_full[uid]):
                last_full[uid] = at
    return WebsiteSnapshot(
        keys_by_hash=keys_by_hash,
        keys_by_user=keys_by_user,
        deleted_users=deleted_users,
        known_users=known_users,
        last_full_signout_by_user=last_full,
    )


def load_tokens_from_json(json_path: pathlib.Path) -> list[DeviceTokenRow]:
    data = json.loads(json_path.read_text(encoding="utf-8"))
    rows: list[DeviceTokenRow] = []
    for row in data:
        created = parse_pg_local_naive(row.get("created_at"))
        if created is None:
            continue
        rows.append(
            DeviceTokenRow(
                token_id=int(row["id"]),
                user_id=int(row["user_id"]),
                external_account_id=row.get("external_account_id"),
                created_at=created,
                last_used_at=parse_pg_local_naive(row.get("last_used_at")),
                account_key_hash=row.get("account_key_hash"),
                revoked_at=parse_pg_local_naive(row.get("revoked_at")),
            )
        )
    return rows


def load_tokens_from_pg(psql_cmd: list[str]) -> list[DeviceTokenRow]:
    query = """
    SELECT COALESCE(json_agg(row_to_json(t)), '[]'::json)
    FROM (
      SELECT
        dt.id,
        dt.user_id,
        ab.external_account_id,
        to_char(dt.created_at, 'YYYY-MM-DD"T"HH24:MI:SS.US') AS created_at,
        CASE WHEN dt.last_used_at IS NULL THEN NULL
             ELSE to_char(dt.last_used_at, 'YYYY-MM-DD"T"HH24:MI:SS.US') END AS last_used_at,
        dt.account_key_hash,
        CASE WHEN dt.revoked_at IS NULL THEN NULL
             ELSE to_char(dt.revoked_at, 'YYYY-MM-DD"T"HH24:MI:SS.US') END AS revoked_at
      FROM device_token dt
      LEFT JOIN account_binding ab ON ab.user_id = dt.user_id
      ORDER BY dt.id ASC
    ) t;
    """
    proc = subprocess.run(
        [*psql_cmd, "-t", "-A", "-v", "ON_ERROR_STOP=1", "-c", query],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"psql query failed (exit {proc.returncode}): {proc.stderr.strip()}")
    payload = proc.stdout.strip() or "[]"
    raw = json.loads(payload)
    rows: list[DeviceTokenRow] = []
    for row in raw:
        created = parse_pg_local_naive(row.get("created_at"))
        if created is None:
            continue
        rows.append(
            DeviceTokenRow(
                token_id=int(row["id"]),
                user_id=int(row["user_id"]),
                external_account_id=row.get("external_account_id"),
                created_at=created,
                last_used_at=parse_pg_local_naive(row.get("last_used_at")),
                account_key_hash=row.get("account_key_hash"),
                revoked_at=parse_pg_local_naive(row.get("revoked_at")),
            )
        )
    return rows


def matches_key_window(token_created: dt.datetime, key_created: dt.datetime) -> bool:
    return (key_created - ISSUE_SKEW) <= token_created <= (key_created + ISSUE_WINDOW)


def evaluate_tokens(
    tokens: list[DeviceTokenRow],
    website: WebsiteSnapshot,
    *,
    now_local: dt.datetime,
    include_no_active_keys: bool = False,
    account_ids: set[str] | None = None,
) -> list[Decision]:
    decisions: list[Decision] = []
    for t in tokens:
        if account_ids and (t.external_account_id not in account_ids):
            continue
        has_fp = t.account_key_hash is not None and len(t.account_key_hash.strip()) > 0
        created_str = format_pg_timestamp(t.created_at)

        if t.revoked_at is not None:
            decisions.append(
                Decision(t.token_id, t.user_id, t.external_account_id, has_fp, "skip", "already_revoked", created_str, None)
            )
            continue

        if not t.external_account_id:
            decisions.append(
                Decision(t.token_id, t.user_id, None, has_fp, "skip", "unbound_local_user", created_str, None)
            )
            continue

        ext_id = t.external_account_id
        user_deleted = (ext_id in website.deleted_users) or (ext_id not in website.known_users and ext_id not in website.keys_by_user)

        if user_deleted:
            decisions.append(
                Decision(
                    t.token_id,
                    t.user_id,
                    ext_id,
                    has_fp,
                    "soft_revoke",
                    "account_deleted",
                    created_str,
                    format_pg_timestamp(now_local),
                )
            )
            continue

        if has_fp:
            wk = website.keys_by_hash.get(t.account_key_hash or "")
            if wk is None:
                decisions.append(
                    Decision(t.token_id, t.user_id, ext_id, True, "review_orphan_hash", "orphan_hash_not_in_website", created_str, None)
                )
            elif wk.revoked_at is not None:
                decisions.append(
                    Decision(
                        t.token_id,
                        t.user_id,
                        ext_id,
                        True,
                        "soft_revoke",
                        "hash_revoked",
                        created_str,
                        format_pg_timestamp(wk.revoked_at),
                    )
                )
            else:
                decisions.append(
                    Decision(t.token_id, t.user_id, ext_id, True, "skip", "active_key", created_str, None)
                )
            continue

        # Legacy fingerprintless token (account_key_hash IS NULL)
        last_all = website.last_full_signout_by_user.get(ext_id)
        if last_all is not None and t.created_at <= last_all:
            decisions.append(
                Decision(
                    t.token_id,
                    t.user_id,
                    ext_id,
                    False,
                    "soft_revoke",
                    "legacy_all_signout",
                    created_str,
                    format_pg_timestamp(last_all),
                )
            )
            continue

        user_keys = website.keys_by_user.get(ext_id, [])
        active_keys = [k for k in user_keys if k.revoked_at is None]
        revoked_keys = [k for k in user_keys if k.revoked_at is not None]

        active_window_hit = any(matches_key_window(t.created_at, k.created_at) for k in active_keys)
        revoked_window_hits = [k for k in revoked_keys if matches_key_window(t.created_at, k.created_at)]

        if revoked_window_hits and not active_window_hit:
            chosen = max(revoked_window_hits, key=lambda k: k.revoked_at or now_local)
            decisions.append(
                Decision(
                    t.token_id,
                    t.user_id,
                    ext_id,
                    False,
                    "soft_revoke",
                    "legacy_time_window",
                    created_str,
                    format_pg_timestamp(chosen.revoked_at or now_local),
                )
            )
            continue

        if revoked_window_hits and active_window_hit:
            decisions.append(
                Decision(
                    t.token_id,
                    t.user_id,
                    ext_id,
                    False,
                    "skip",
                    "skipped_ambiguous_active_window",
                    created_str,
                    None,
                )
            )
            continue

        if not active_keys and revoked_keys:
            latest_revoked = max(k.revoked_at for k in revoked_keys if k.revoked_at is not None)
            if t.created_at <= latest_revoked:
                action = "soft_revoke" if include_no_active_keys else "candidate_no_active_keys"
                decisions.append(
                    Decision(
                        t.token_id,
                        t.user_id,
                        ext_id,
                        False,
                        action,
                        "legacy_no_active_keys",
                        created_str,
                        format_pg_timestamp(latest_revoked),
                    )
                )
                continue

        decisions.append(
            Decision(t.token_id, t.user_id, ext_id, False, "skip", "legacy_unmatched_keep_active", created_str, None)
        )
    return decisions


def build_sql(decisions: list[Decision]) -> str:
    to_revoke = [d for d in decisions if d.action == "soft_revoke" and d.revoked_at_to_set is not None]
    lines = [
        "-- Idempotent historical soft-revocation backfill (dev-board#3274)",
        "-- Preservation-first: UPDATE revoked_at ONLY; zero DELETE; never touches last_used_at.",
        "BEGIN;",
    ]
    for d in to_revoke:
        # Strict integer token_id and ISO timestamp formatting (no user-supplied SQL strings).
        lines.append(
            f"UPDATE device_token SET revoked_at = TIMESTAMP '{d.revoked_at_to_set}' "
            f"WHERE id = {int(d.token_id)} AND revoked_at IS NULL; -- reason={d.reason} fp={str(d.has_fingerprint).lower()}"
        )
    lines.append("COMMIT;")
    lines.append("")
    return "\n".join(lines)


def build_audit_report(decisions: list[Decision], *, mode: str, server_tz: str, applied: bool) -> dict[str, Any]:
    counts: dict[str, int] = {}
    for d in decisions:
        key = f"{d.action}:{d.reason}"
        counts[key] = counts.get(key, 0) + 1
    return {
        "schemaVersion": 1,
        "generatedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
        "mode": mode,
        "applied": applied,
        "serverTz": server_tz,
        "totalEvaluated": len(decisions),
        "softRevokeCount": sum(1 for d in decisions if d.action == "soft_revoke"),
        "candidateNoActiveKeysCount": sum(1 for d in decisions if d.action == "candidate_no_active_keys"),
        "reviewOrphanHashCount": sum(1 for d in decisions if d.action == "review_orphan_hash"),
        "countsByActionReason": dict(sorted(counts.items())),
        "items": [
            {
                "tokenId": d.token_id,
                "userId": d.user_id,
                "externalAccountId": d.external_account_id,
                "hasFingerprint": d.has_fingerprint,
                "action": d.action,
                "reason": d.reason,
                "tokenCreatedAt": d.token_created_at,
                "revokedAtToSet": d.revoked_at_to_set,
            }
            for d in decisions
            if d.action != "skip"
        ],
    }


def apply_sql_to_pg(psql_cmd: list[str], sql: str) -> str:
    proc = subprocess.run(
        [*psql_cmd, "-v", "ON_ERROR_STOP=1"],
        input=sql,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"psql apply failed (exit {proc.returncode}): {proc.stderr.strip()}")
    return proc.stdout


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Auditable, idempotent soft-revocation backfill for historical residual device_token rows."
    )
    src = parser.add_mutually_exclusive_group(required=True)
    src.add_argument("--website-db", type=pathlib.Path, help="Path to website SQLite DB (opened strictly read-only)")
    src.add_argument("--website-json", type=pathlib.Path, help="Pre-exported website snapshot JSON (offline/cross-host)")

    tgt = parser.add_mutually_exclusive_group(required=True)
    tgt.add_argument("--pg-dsn", help="PostgreSQL connection URI/DSN passed to psql (e.g. postgresql://user@localhost:5432/aiworkdeck_cloud)")
    tgt.add_argument("--pg-db", help="PostgreSQL database name passed to psql -d <db>")
    tgt.add_argument("--tokens-json", type=pathlib.Path, help="Pre-exported device_token+account_binding JSON (offline/test)")

    parser.add_argument("--server-tz", default="Asia/Shanghai", help="IANA timezone of the cloud/case server (default: Asia/Shanghai)")
    parser.add_argument("--account-id", action="append", default=[], help="Optional website accountId filter (repeatable for canary runs)")
    parser.add_argument(
        "--include-no-active-keys",
        action="store_true",
        help="Also soft-revoke legacy fingerprintless tokens for users with 0 active website keys and >=1 revoked key (default: report as candidate only)",
    )
    parser.add_argument("--output-sql", type=pathlib.Path, help="Write idempotent transactional SQL to this path")
    parser.add_argument("--audit-out", type=pathlib.Path, help="Write sanitized audit report JSON to this path")
    parser.add_argument("--apply", action="store_true", help="Execute transactional UPDATE against PostgreSQL (requires --backup-verified)")
    parser.add_argument(
        "--backup-verified",
        type=pathlib.Path,
        help="Path to verified non-empty pg_dump backup file (mandatory when --apply is set)",
    )
    args = parser.parse_args(argv)

    if args.apply:
        if args.tokens_json is not None:
            parser.error("--apply cannot be used with --tokens-json; provide --pg-dsn or --pg-db")
        if args.backup_verified is None or not args.backup_verified.is_file() or args.backup_verified.stat().st_size == 0:
            parser.error("--apply requires --backup-verified pointing to an existing non-empty pg_dump backup file")

    tz = ZoneInfo(args.server_tz)
    website = (
        load_website_from_sqlite(args.website_db, tz)
        if args.website_db is not None
        else load_website_from_json(args.website_json, tz)
    )

    psql_cmd: list[str] = []
    if args.pg_dsn:
        psql_cmd = ["psql", args.pg_dsn]
    elif args.pg_db:
        psql_cmd = ["psql", "-d", args.pg_db]

    tokens = load_tokens_from_json(args.tokens_json) if args.tokens_json is not None else load_tokens_from_pg(psql_cmd)
    now_local = dt.datetime.now(tz).replace(tzinfo=None)
    account_filter = set(args.account_id) if args.account_id else None

    decisions = evaluate_tokens(
        tokens,
        website,
        now_local=now_local,
        include_no_active_keys=args.include_no_active_keys,
        account_ids=account_filter,
    )
    sql = build_sql(decisions)
    if args.output_sql is not None:
        args.output_sql.parent.mkdir(parents=True, exist_ok=True)
        args.output_sql.write_text(sql, encoding="utf-8")

    applied = False
    if args.apply:
        to_revoke = [d for d in decisions if d.action == "soft_revoke"]
        if to_revoke:
            apply_sql_to_pg(psql_cmd, sql)
        applied = True

    report = build_audit_report(decisions, mode="apply" if args.apply else "dry-run", server_tz=args.server_tz, applied=applied)
    report_json = json.dumps(report, ensure_ascii=False, indent=2)
    if args.audit_out is not None:
        args.audit_out.parent.mkdir(parents=True, exist_ok=True)
        args.audit_out.write_text(report_json + "\n", encoding="utf-8")
    else:
        print(report_json)

    return 0


if __name__ == "__main__":
    sys.exit(main())
