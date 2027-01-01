#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Database export for awd-inc-backup.py ("db_export" in its config); the target folder is the last argument.
# Writes the roles those databases use, one checked custom-format dump per database, the row count of every table in that
# dump (the baseline for a restore drill), and the latest snapshot of each SQLite database, also checked.
#   PG_DATABASES         the databases to export, separated by spaces; required. Never "all": a server can also
#                        hold databases of other projects, which must not end up in this bucket
#   PG_ROLES             the roles our services log in with, separated by spaces; required. PostgreSQL has no record of
#                        a role that only uses what is open to everyone, so these are written even if nothing shows them
#   SQLITE_SNAPSHOT_DIR  folder with awd-*.db snapshots; empty = this server has none
#   SQLITE_MORE_SNAPSHOTS  other SQLite databases, NAME=/FOLDER with NAME-*.db snapshots in it, separated by spaces
#   PG_RUN               how to become the database superuser; default "runuser -u postgres --"
set -Eeuo pipefail
umask 077
out=${1:?target folder}
here=$(cd "$(dirname "$0")" && pwd)
read -r -a as_pg <<<"${PG_RUN-runuser -u postgres --}"
pg() { (cd / && ${as_pg[@]+"${as_pg[@]}"} "$@"); }

# Letters, digits, "_" and "-" only: a line break would hide the names after it, "=" makes pg_dump read the name as a
# connection string, "/" would leave the target folder.
names() {
  local LC_ALL=C
  case ${2// /} in
    "") echo "$1 is not set" >&2; return 1 ;;
    *[!A-Za-z0-9_-]*) echo "$1: only letters, digits, _ and - in names, spaces between them" >&2; return 1 ;;
  esac
}
names PG_DATABASES "${PG_DATABASES:-}"
names PG_ROLES "${PG_ROLES:-}"
read -r -a dbs <<<"$PG_DATABASES"
read -r -a roles <<<"$PG_ROLES"
# Only the roles these databases use, and no passwords: pg_dumpall would add every other project's roles and hashes.
# Used = in PG_ROLES, owns something, is granted something or has a setting in these databases, or is a member of such a
# role (a login role often gets all its rights that way). Built-in roles (oid below 16384) exist everywhere and are not
# followed: other projects' roles can be members of them too. A used role that is itself in a role not on the list stops
# the export: leaving that out would lose rights without a word, adding it could bring in another project.
pg psql -d postgres -qAtX -v ON_ERROR_STOP=1 -v VERBOSITY=terse -v dbs="${dbs[*]}" -v roles="${roles[*]}" >"$out/pg-roles.sql" <<'SQL'
create function pg_temp.stop(why text) returns void language plpgsql as $$ begin raise exception '%', why; end $$;
select pg_temp.stop(format('PG_DATABASES has %s names, but this server has %s of them', named, found))
  from (select cardinality(string_to_array(:'dbs', ' ')) named, count(*) found from pg_database
    where datname = any (string_to_array(:'dbs', ' '))) x where named <> found;
create temp view used as
with recursive mine as (select oid from pg_database where datname = any (string_to_array(:'dbs', ' '))),
direct as (
  select refobjid as oid from pg_shdepend where refclassid = 'pg_authid'::regclass and (dbid in (select oid from mine)
    or (dbid = 0 and classid = 'pg_database'::regclass and objid in (select oid from mine)))
  union select setrole from pg_db_role_setting where setdatabase in (select oid from mine)
  union select oid from pg_roles where rolname = any (string_to_array(:'roles', ' '))),
r as (select oid from direct where oid >= 16384
  union select m.member from pg_auth_members m join r on m.roleid = r.oid where m.member >= 16384)
select p.* from pg_roles p join r on p.oid = r.oid;
select pg_temp.stop('PG_ROLES: no such role on this server: ' || string_agg(n, ', '))
  from unnest(string_to_array(:'roles', ' ')) n where n not in (select rolname from pg_roles) having count(*) > 0;
select pg_temp.stop('control character in a role name or in the name of its setting: ' || string_agg(to_json(rolname)::text, ', '))
  from used where rolname ~ '[[:cntrl:]]' or exists (select 1 from unnest(rolconfig) c where split_part(c, '=', 1) ~ '[[:cntrl:]]')
  having count(*) > 0;
select pg_temp.stop('member of a role that is not on the list (if it is ours, add it to PG_ROLES; never postgres): '
    || string_agg(format('%I is in %I', u.rolname, g.rolname), ', '))
  from pg_auth_members m join used u on u.oid = m.member join pg_roles g on g.oid = m.roleid
  where g.oid not in (select oid from used) and (g.oid >= 16384 or g.oid = 10) having count(*) > 0;
select '-- Roles without passwords. Set each login role''s password by hand after restoring.';
select format('CREATE ROLE %I WITH %s %s %s %s %s %s %s CONNECTION LIMIT %s%s;', rolname,
  case when rolsuper then 'SUPERUSER' else 'NOSUPERUSER' end, case when rolinherit then 'INHERIT' else 'NOINHERIT' end,
  case when rolcreaterole then 'CREATEROLE' else 'NOCREATEROLE' end, case when rolcreatedb then 'CREATEDB' else 'NOCREATEDB' end,
  case when rolcanlogin then 'LOGIN' else 'NOLOGIN' end, case when rolreplication then 'REPLICATION' else 'NOREPLICATION' end,
  case when rolbypassrls then 'BYPASSRLS' else 'NOBYPASSRLS' end, rolconnlimit, ' VALID UNTIL ' || quote_literal(rolvaliduntil))
  from used order by rolname;
select distinct format('GRANT %I TO %I%s;', g.rolname, u.rolname, case when m.admin_option then ' WITH ADMIN OPTION' end)
  from pg_auth_members m join used u on u.oid = m.member join pg_roles g on g.oid = m.roleid
  where m.roleid in (select oid from used) or m.roleid between 11 and 16383 order by 1;
select format('-- %I also has its own settings, values not saved: %s', rolname,
  (select string_agg(split_part(c, '=', 1), ', ') from unnest(rolconfig) c)) from used where rolconfig is not null order by rolname;
SQL
echo "roles used by them: $(grep -c '^CREATE ROLE' "$out/pg-roles.sql" || true)"
total=$(pg psql -d postgres -AtXc "select count(*) from pg_database where not datistemplate and datname <> 'postgres'")
echo "exporting ${#dbs[@]} of $total databases on this server"
for db in "${dbs[@]}"; do
  pg pg_dump -Fc -d "$db" >"$out/pg-$db.dump"
  pg_restore -l "$out/pg-$db.dump" >/dev/null
  pg_restore --data-only -f - "$out/pg-$db.dump" | python3 -I "$here/awd-inc-backup.py" rows >"$out/pg-$db.rows"
done

# Never the live database: the newest finished snapshot, at most 26 hours old. The copy is what gets checked and packed,
# so a snapshot still being written cannot slip through.
sqlite_snapshot() {  # folder, start of the file names, name in the backup
  [ ! -e "$out/$3.db.gz" ] || { echo "two databases called $3" >&2; return 1; }
  python3 -I - "$1" "$2" "$out/$3.db" <<'PY'
import glob, os, shutil, sqlite3, sys, time
folder, start, copy = sys.argv[1:]
found = [p for p in glob.glob(os.path.join(glob.escape(folder), start + "-*.db")) if time.time() - os.path.getmtime(p) < 26 * 3600]
if not found:
    sys.exit("no SQLite snapshot %s-*.db newer than 26 hours" % start)
snap = max(found, key=os.path.getmtime)
if any(os.path.exists(snap + s) and os.path.getsize(snap + s) for s in ("-wal", "-journal")):
    sys.exit("the SQLite snapshot %s is not finished" % start)
shutil.copyfile(snap, copy)
try:
    db = sqlite3.connect("file:%s?immutable=1" % copy, uri=True)  # immutable: leaves no -wal or -shm beside it
    ok = db.execute("pragma integrity_check").fetchall() == [("ok",)]
    tables = db.execute("select count(*) from sqlite_master where type='table'").fetchone()[0]
    db.close()
except sqlite3.DatabaseError:
    ok = False
if not ok or not tables:  # an empty file passes integrity_check
    sys.exit("the SQLite snapshot %s is damaged or empty" % start)
PY
  gzip -n "$out/$3.db"
}
if [ -n "${SQLITE_SNAPSHOT_DIR:-}" ]; then sqlite_snapshot "$SQLITE_SNAPSHOT_DIR" awd website-awd; fi
# read stops at the first line break: the databases after it would be missing without a word.
case ${SQLITE_MORE_SNAPSHOTS:-} in *$'\n'*) echo "SQLITE_MORE_SNAPSHOTS: one line only, spaces between entries" >&2; exit 1 ;; esac
read -r -a more <<<"${SQLITE_MORE_SNAPSHOTS:-}"
for m in ${more[@]+"${more[@]}"}; do
  names SQLITE_MORE_SNAPSHOTS "${m%%=*}"
  case $m in ?*=/*) ;; *) echo "SQLITE_MORE_SNAPSHOTS: NAME=/FOLDER, spaces between them" >&2; exit 1 ;; esac
  sqlite_snapshot "${m#*=}" "${m%%=*}" "${m%%=*}"
done
