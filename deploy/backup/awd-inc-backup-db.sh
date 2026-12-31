#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Database export for awd-inc-backup.py ("db_export" in its config); the target folder is the last argument.
# Writes role definitions, one checked custom-format dump per database, the row count of every table in that
# dump (the baseline for a restore drill), and the website's latest SQLite snapshot, also checked.
#   PG_DATABASES         the databases to export, separated by spaces; required. Never "all": a server can also
#                        hold databases of other projects, which must not end up in this bucket
#   SQLITE_SNAPSHOT_DIR  folder with awd-*.db snapshots; empty = this server has none
#   PG_RUN               how to become the database superuser; default "runuser -u postgres --"
set -Eeuo pipefail
umask 077
out=${1:?target folder}
here=$(cd "$(dirname "$0")" && pwd)
read -r -a as_pg <<<"${PG_RUN-runuser -u postgres --}"
pg() { (cd / && ${as_pg[@]+"${as_pg[@]}"} "$@"); }

read -r -a dbs <<<"${PG_DATABASES:-}"
[ "${#dbs[@]}" -gt 0 ] || { echo "PG_DATABASES is not set" >&2; exit 1; }
pg pg_dumpall --globals-only | gzip -n >"$out/pg-globals.sql.gz"
total=$(pg psql -d postgres -AtXc "select count(*) from pg_database where not datistemplate and datname <> 'postgres'")
echo "exporting ${#dbs[@]} of $total databases on this server"
for db in "${dbs[@]}"; do
  pg pg_dump -Fc -d "$db" >"$out/pg-$db.dump"
  pg_restore -l "$out/pg-$db.dump" >/dev/null
  pg_restore --data-only -f - "$out/pg-$db.dump" | python3 -I "$here/awd-inc-backup.py" rows >"$out/pg-$db.rows"
done

if [ -n "${SQLITE_SNAPSHOT_DIR:-}" ]; then
  # Never the live database: the nightly snapshot made by the website's own backup, at most 26 hours old. The copy is
  # what gets checked and packed, so a snapshot still being written cannot slip through.
  python3 -I - "$SQLITE_SNAPSHOT_DIR" "$out/website-awd.db" <<'PY'
import glob, os, shutil, sqlite3, sys, time
found = [p for p in glob.glob(os.path.join(sys.argv[1], "awd-*.db")) if time.time() - os.path.getmtime(p) < 26 * 3600]
if not found:
    sys.exit("no SQLite snapshot newer than 26 hours")
snap, copy = max(found, key=os.path.getmtime), sys.argv[2]
if any(os.path.exists(snap + s) and os.path.getsize(snap + s) for s in ("-wal", "-journal")):
    sys.exit("the SQLite snapshot is not finished")
shutil.copyfile(snap, copy)
try:
    db = sqlite3.connect("file:%s?immutable=1" % copy, uri=True)  # immutable: leaves no -wal or -shm beside it
    ok = db.execute("pragma integrity_check").fetchall() == [("ok",)]
    tables = db.execute("select count(*) from sqlite_master where type='table'").fetchone()[0]
    db.close()
except sqlite3.DatabaseError:
    ok = False
if not ok or not tables:  # an empty file passes integrity_check
    sys.exit("the SQLite snapshot is damaged or empty")
PY
  gzip -n "$out/website-awd.db"
fi
