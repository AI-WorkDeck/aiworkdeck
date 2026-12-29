#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Database export for awd-inc-backup.py ("db_export" in its config); the target folder is the last argument.
# Writes role definitions, one checked custom-format dump per database, the row count of every table in that
# dump (the baseline for a restore drill), and the website's latest SQLite snapshot.
#   SQLITE_SNAPSHOT_DIR  folder with awd-*.db snapshots; empty = this server has none
#   PG_RUN               how to become the database superuser; default "runuser -u postgres --"
set -Eeuo pipefail
umask 077
out=${1:?target folder}
here=$(cd "$(dirname "$0")" && pwd)
read -r -a as_pg <<<"${PG_RUN-runuser -u postgres --}"
pg() { (cd / && ${as_pg[@]+"${as_pg[@]}"} "$@"); }

pg pg_dumpall --globals-only | gzip -n >"$out/pg-globals.sql.gz"
dbs=$(pg psql -d postgres -AtXc "select datname from pg_database where not datistemplate and datname <> 'postgres' order by 1")
[ -n "$dbs" ] || { echo "no databases found" >&2; exit 1; }
while IFS= read -r db; do
  pg pg_dump -Fc -d "$db" >"$out/pg-$db.dump"
  pg_restore -l "$out/pg-$db.dump" >/dev/null
  pg_restore --data-only -f - "$out/pg-$db.dump" | python3 -I "$here/awd-inc-backup.py" rows >"$out/pg-$db.rows"
done <<<"$dbs"

if [ -n "${SQLITE_SNAPSHOT_DIR:-}" ]; then
  # Never the live database: the nightly snapshot made by the website's own backup, at most 26 hours old.
  snap=$(python3 -I - "$SQLITE_SNAPSHOT_DIR" <<'PY'
import glob, os, sys, time
found = [p for p in glob.glob(os.path.join(sys.argv[1], "awd-*.db")) if time.time() - os.path.getmtime(p) < 26 * 3600]
print(max(found, key=os.path.getmtime) if found else "")
PY
)
  [ -n "$snap" ] || { echo "no SQLite snapshot newer than 26 hours" >&2; exit 1; }
  gzip -nc "$snap" >"$out/website-awd.db.gz"
fi
