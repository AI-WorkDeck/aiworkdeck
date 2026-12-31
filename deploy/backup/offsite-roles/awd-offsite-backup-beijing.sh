#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# AI WorkDeck 生产异地备份：PostgreSQL 各库 + 文件存储 + 官网 SQLite 快照 → OSS（只写凭据）。
# 配置与凭据：/etc/aiworkdeck/offsite-backup.env（0600）。日志：/var/log/awd-offsite-backup.log。
# 任何一步失败即非零退出（systemd OnFailure 触发告警）。恢复步骤见 readiness/ops/BACKUP.md。
set -Eeuo pipefail
umask 077

LOG=/var/log/awd-offsite-backup.log
exec >>"$LOG" 2>&1
log() { echo "$(date '+%F %T') $*"; }
trap 'log "FAILED exit=$? line=$LINENO"' ERR

set -a; . "${AWD_BACKUP_ENV:-/etc/aiworkdeck/offsite-backup.env}"; set +a
: "${OSS_BUCKET:?}" "${OSS_ENDPOINT:?}" "${OSS_PREFIX:?}" "${OSS_ACCESS_KEY_ID:?}" "${OSS_ACCESS_KEY_SECRET:?}"

DAY=$(date +%F)
START=$(date +%s)
WORK=$(mktemp -d /var/tmp/awd-offsite-backup.XXXXXX)
trap 'rm -rf "$WORK"' EXIT
log "START host=$(hostname) dest=oss://$OSS_BUCKET/$OSS_PREFIX/$DAY/"

pg() { (cd / && runuser -u postgres -- "$@"); }

# 1. PostgreSQL：角色等全局对象 + 每个非模板库一份自定义格式转储
dbs=$(pg psql -AtXc "select datname from pg_database where not datistemplate and datname <> 'postgres' order by 1")
[ -n "$dbs" ] || { log "no databases found"; false; }
# 角色：只导上面这些库用到的，不带口令。不能改回 pg_dumpall --globals-only，它会带上同机其他项目的角色名和口令哈希。
# 下面的 SQL 与 awd-inc-backup-db.sh 里的相同，有测试核对。我们的角色属于别的角色组时会报错停下。
pg psql -d postgres -qAtX -v ON_ERROR_STOP=1 -v VERBOSITY=terse -v dbs="${dbs//$'\n'/ }" -v roles='aiworkdeck_cloud aiworkdeck_case' <<'SQL' |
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
  gzip >"$WORK/pg-globals.sql.gz"
# 角色到此为止
for db in $dbs; do
  pg pg_dump -Fc "$db" >"$WORK/pg-$db.dump"
  pg_restore -l "$WORK/pg-$db.dump" >/dev/null
  log "pg_dump $db $(stat -c %s "$WORK/pg-$db.dump") bytes"
done

# 2. 官网 SQLite：取既有 backup-db.mjs（VACUUM INTO）当晚生成的一致性快照，不直接拷活库
if [ -n "${SQLITE_SNAPSHOT_DIR:-}" ]; then
  snap=$(find "$SQLITE_SNAPSHOT_DIR" -maxdepth 1 -name 'awd-*.db' -mmin -1560 -printf '%T@ %p\n' | sort -n | tail -1 | cut -d' ' -f2-)
  [ -n "$snap" ] || { log "no awd-*.db snapshot newer than 26h in $SQLITE_SNAPSHOT_DIR"; false; }
  gzip -c "$snap" >"$WORK/website-awd.db.gz"
  log "sqlite snapshot $(basename "$snap")"
fi

# 3. 文件存储：TAR_SETS 每行「名字|基准目录|成员…」。排除浏览器缓存、本机备份目录、SQLite 活库（已由快照覆盖）
while IFS='|' read -r name base members; do
  [ -n "$name" ] || continue
  rc=0
  # shellcheck disable=SC2086
  tar -czf "$WORK/$name.tar.gz" -C "$base" --warning=no-file-changed \
    --exclude=.cache --exclude=data/backups --exclude='awd.db' --exclude='awd.db-wal' --exclude='awd.db-shm' \
    $members || rc=$?
  [ "$rc" -le 1 ] || { log "tar $name failed rc=$rc"; false; }
  [ "$rc" -eq 0 ] || log "WARN tar $name: some files changed while being read"
  n=$(tar -tzf "$WORK/$name.tar.gz" | wc -l)
  log "tar $name $(stat -c %s "$WORK/$name.tar.gz") bytes, $n entries"
done <<<"${TAR_SETS:-}"

# 4. 清单 + 上传（清单最后传：桶里有 SHA256SUMS 即表示当天这套备份完整）
cd "$WORK"
sha256sum -- * >SHA256SUMS

put() {  # 单次签名 PUT（V1 签名，Content-MD5 由 OSS 服务端校验）；单文件上限 5 GB
  local f=$1 key="$OSS_PREFIX/$DAY/$1" md5 date sig
  md5=$(openssl dgst -md5 -binary "$f" | base64)
  date=$(LC_ALL=C date -u '+%a, %d %b %Y %H:%M:%S GMT')
  sig=$(printf 'PUT\n%s\napplication/octet-stream\n%s\n/%s/%s' "$md5" "$date" "$OSS_BUCKET" "$key" | python3 -c '
import base64, hashlib, hmac, os, sys
print(base64.b64encode(hmac.new(os.environ["OSS_ACCESS_KEY_SECRET"].encode(), sys.stdin.buffer.read(), hashlib.sha1).digest()).decode())')
  curl -fsS --retry 3 --retry-delay 5 -o /dev/null -T "$f" \
    -H "Date: $date" -H "Content-MD5: $md5" -H "Content-Type: application/octet-stream" \
    -H "Authorization: OSS $OSS_ACCESS_KEY_ID:$sig" \
    "https://$OSS_BUCKET.$OSS_ENDPOINT/$key"
  log "uploaded $key $(stat -c %s "$f") bytes"
}

total=0
for f in $(ls | grep -v '^SHA256SUMS$') SHA256SUMS; do
  put "$f"
  total=$((total + $(stat -c %s "$f")))
done
log "OK objects=$(ls | wc -l) bytes=$total seconds=$(( $(date +%s) - START ))"
