#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""The two changed copies of the old nightly backup. The round trip needs AWD_BACKUP_TEST_PG=1 and a throwaway PostgreSQL."""
import gzip
import hashlib
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
OLD_LINE = 'pg pg_dumpall --globals-only | gzip >"$WORK/pg-globals.sql.gz"\n'
QUERY_LINE = "dbs=$(pg psql -AtXc "
BLOCK = re.compile(r"# 角色：只导.*?\n# 角色到此为止\n", re.S)
SITES = {  # the file that runs on the server now, and our databases there
    "singapore": ("122c9cbd06f208619dfb678e793c7a3d3db4b7326d0b6e12516e9cd5355e9d8f", ["aiworkdeck_cloud"]),
    "beijing": ("3013fe78b528d8ff5c137df5cbf38b0343de03e426fe52d9384b1d25393bf0ec", ["aiworkdeck_case", "aiworkdeck_cloud"]),
}
# runuser and curl are always replaced. The other three only on a Mac, which has no GNU versions of them.
STUBS = {
    "runuser": '#!/bin/bash\nshift 3\nexec "$@"\n',
    "curl": '#!/bin/bash\nfor url in "$@"; do :; done\nwhile [ "$1" != -T ]; do shift; done\n'
            'to="$BUCKET_DIR/${url#https://*/}"; mkdir -p "${to%/*}"; cp "$2" "$to"\n',
}
MAC_STUBS = {
    "stat": '#!/bin/bash\n[ "$1 $2" = "-c %s" ] && exec /usr/bin/stat -f %z "$3"\nexit 1\n',
    "tar": '#!/bin/bash\na=(); for x in "$@"; do [ "$x" = --warning=no-file-changed ] || a+=("$x"); done\nexec /usr/bin/tar "${a[@]}"\n',
    "find": '#!/bin/bash\n/usr/bin/find "${@:1:$#-2}" -exec /usr/bin/stat -f "%m %N" {} +\n',
}


def text(site):
    with open(os.path.join(HERE, "awd-offsite-backup-%s.sh" % site), encoding="utf-8") as f:
        return f.read()


def original(site):
    """Undo our change. The digest test proves that this is the file on the server."""
    lines = BLOCK.sub("", text(site)).splitlines(True)
    del lines[1:3]
    at = [i for i, line in enumerate(lines) if line.startswith(QUERY_LINE)]
    lines.insert(at[0], OLD_LINE)
    return "".join(lines)


class Files(unittest.TestCase):
    def test_only_the_role_export_differs_from_the_file_on_the_server(self):
        for site, (digest, _) in SITES.items():
            self.assertEqual(hashlib.sha256(original(site).encode("utf-8")).hexdigest(), digest, site)

    def test_the_query_is_the_one_the_new_backup_uses(self):
        def sql(source):
            found = re.findall(r"<<'SQL'[^\n]*\n(.*?)\nSQL\n", source, re.S)
            self.assertEqual(len(found), 1)
            return found[0]
        with open(os.path.join(HERE, "..", "awd-inc-backup-db.sh"), encoding="utf-8") as f:
            wanted = sql(f.read())
        for site in SITES:
            self.assertEqual(sql(text(site)), wanted, site)

    def test_readme_has_the_digest_of_each_file(self):
        with open(os.path.join(HERE, "README.md"), encoding="utf-8") as f:
            readme = f.read()
        for site, (digest, _) in SITES.items():
            self.assertIn(digest, readme)
            self.assertIn(hashlib.sha256(text(site).encode("utf-8")).hexdigest(), readme, site)


@unittest.skipUnless(os.environ.get("AWD_BACKUP_TEST_PG") == "1", "needs a throwaway PostgreSQL")
class RoundTrip(unittest.TestCase):
    def psql(self, sql, db="postgres", user=None):
        cmd = ["psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-d", db] + (["-U", user] if user else [])
        return subprocess.run(cmd, input=sql, stdout=subprocess.PIPE, universal_newlines=True, check=True, env=self.env).stdout

    def create(self, kind, name, rest=""):
        self.psql("create %s %s %s" % (kind, name, rest))
        self.addCleanup(self.psql, "drop %s if exists %s" % (kind, name))

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir)
        stubs = dict(STUBS, **(MAC_STUBS if sys.platform == "darwin" else {}))
        os.mkdir(self.path("bin"))
        for name, body in stubs.items():
            with open(self.path("bin", name), "w") as f:
                f.write(body)
            os.chmod(self.path("bin", name), 0o755)
        self.env = dict(os.environ, PATH=self.path("bin") + os.pathsep + os.environ["PATH"], PGUSER="postgres",
                        AWD_BACKUP_ENV=self.path("env"))
        # Things the old backup also carries, to see that they still arrive.
        os.makedirs(self.path("site", "files", ".cache"))
        for name in ("合同.txt", ".cache/skip"):
            with open(self.path("site", "files", name), "w") as f:
                f.write("synthetic " + name)
        os.mkdir(self.path("snap"))
        with sqlite3.connect(self.path("snap", "awd-1.db")) as db:
            db.execute("create table t (x)")
            db.execute("insert into t values (42)")
        db.close()
        with open(self.path("env"), "w") as f:
            f.write("OSS_BUCKET=b\nOSS_ENDPOINT=e\nOSS_PREFIX=p\nOSS_ACCESS_KEY_ID=i\nOSS_ACCESS_KEY_SECRET=s\n"
                    "SQLITE_SNAPSHOT_DIR='%s'\nTAR_SETS='files|%s|files'\n" % (self.path("snap"), self.path("site")))

    def path(self, *parts):
        return os.path.join(self.dir, *parts)

    def run_backup(self, source, name):
        """Run it as it is, apart from the two fixed paths. Returns exit code, {file name: path}, log."""
        for old, new in (("LOG=/var/log/awd-offsite-backup.log", "LOG='%s'" % self.path(name + ".log")),
                         ("/var/tmp/", self.path("") + "/")):
            self.assertEqual(source.count(old), 1)
            source = source.replace(old, new)
        with open(self.path(name + ".sh"), "w", encoding="utf-8") as f:
            f.write(source)
        code = subprocess.run(["bash", self.path(name + ".sh")], env=dict(self.env, BUCKET_DIR=self.path(name))).returncode
        got = {f: os.path.join(d, f) for d, _, files in os.walk(self.path(name)) for f in files}
        with open(self.path(name + ".log"), encoding="utf-8") as f:
            return code, got, f.read()

    def build(self, dbs):
        # Our roles, one database each, and another project on the same server.
        self.create("role", "other_app", "login password 'other-secret'")
        for db in dbs:
            self.create("role", db, "login connection limit 40 password 'our-secret'")
            self.create("database", db, "owner %s" % db)
            if self.psql("select 1 from pg_available_extensions where name = 'vector'"):
                self.psql("create extension vector; create table v (e vector(3)); insert into v values ('[1,2,3]'); "
                          "alter table v owner to %s" % db, db)
            self.psql("create schema s; create table s.t (id serial primary key, note text unique); "
                      "insert into s.t (note) select '第' || g || '行' from generate_series(1, 5000) g; "
                      "create view w as select count(*) n from s.t", db, db)

    def state(self, db):
        tables = self.psql("select format('%I.%I', schemaname, tablename) from pg_tables where schemaname in ('public', 's') order by 1", db).split()
        rows = [self.psql("select count(*), md5(string_agg(x::text, '|' order by x::text)) from %s x" % t, db) for t in tables]
        owners = self.psql("select n.nspname, relname, relkind, relowner::regrole, relacl from pg_class c join pg_namespace n "
                           "on n.oid = relnamespace where nspname in ('public', 's') order by 1, 2", db)
        roles = self.psql("select rolname, rolcanlogin, rolsuper, rolconnlimit from pg_roles where rolname = '%s'" % db)
        return tables, rows, owners, roles, self.psql("select last_value from s.t_id_seq", db), \
            self.psql("select datdba::regrole from pg_database where datname = '%s'" % db)

    def round_trip(self, site):
        dbs = SITES[site][1]
        self.build(dbs)
        if site == "singapore":
            self.create("database", "other_db", "owner other_app")
        code, old, _ = self.run_backup(original(site), "old")
        self.assertEqual(code, 0)
        with gzip.open(old["pg-globals.sql.gz"], "rt", encoding="utf-8") as f:
            leaked = f.read()
        self.assertIn("other_app", leaked)      # the problem, so that its absence below means something
        self.assertIn("PASSWORD '", leaked)

        before = {db: self.state(db) for db in dbs}
        code, got, log = self.run_backup(text(site), "new")
        self.assertEqual(code, 0, log)
        self.assertEqual(set(got), set(old))
        with open(got["SHA256SUMS"], encoding="utf-8") as f:
            for line in f:
                digest, name = line.split()
                with open(got[name], "rb") as g:
                    self.assertEqual(hashlib.sha256(g.read()).hexdigest(), digest, name)
        with gzip.open(got["pg-globals.sql.gz"], "rt", encoding="utf-8") as f:
            roles = f.read()
        for word in ("other", "PASSWORD", "SCRAM", "md5", "secret"):
            self.assertNotIn(word, roles + log)
        self.assertEqual(re.findall(r"^CREATE ROLE (\S+)", roles, re.M), dbs)

        # The trial run in README.md, step 3.
        with open(os.path.join(HERE, "README.md"), encoding="utf-8") as f:
            trial = re.search(r"   \{ echo 'set -Eeuo.*?zcat [^\n]*\n", f.read(), re.S).group(0)
        os.mkdir(self.path("trial"))
        with open(self.path("trial.new"), "w", encoding="utf-8") as f:
            f.write(text(site))
        trial = trial.replace("/root/awd-offsite-backup.sh.new", self.path("trial.new")).replace("zcat", "gzip -dc")
        shown = subprocess.run(["bash", "-c", trial], env=dict(self.env, D=self.path("trial")), stdout=subprocess.PIPE, check=True).stdout
        self.assertEqual(shown.decode("utf-8"), roles)

        # Everything of ours is gone, then the steps in BACKUP.md.
        for db in dbs:
            self.psql("drop database %s" % db)
        for db in dbs:
            self.psql("drop role %s" % db)
        self.psql(roles)
        for db in dbs:
            self.assertEqual(self.psql("select rolpassword is null from pg_authid where rolname = '%s'" % db), "t\n")
            subprocess.run(["createdb", "-O", db, db], env=self.env, check=True)
            subprocess.run(["pg_restore", "--exit-on-error", "-d", db, got["pg-%s.dump" % db]], env=self.env, check=True)
            self.assertEqual(self.state(db), before[db])
            self.psql("alter role %s password 'set-by-hand'" % db)
            self.assertEqual(self.psql("insert into s.t (note) values ('new') returning id; select n from w", db, db), "5001\n5001\n")
        with gzip.open(got["website-awd.db.gz"]) as f, open(self.path("back.db"), "wb") as g:
            shutil.copyfileobj(f, g)
        db = sqlite3.connect(self.path("back.db"))
        self.assertEqual(db.execute("select x from t").fetchall(), [(42,)])
        db.close()
        os.mkdir(self.path("back"))
        subprocess.run(["tar", "-xzf", got["files.tar.gz"], "-C", self.path("back")], check=True)
        self.assertEqual(os.listdir(self.path("back", "files")), ["合同.txt"])

    def test_singapore(self):
        self.round_trip("singapore")

    def test_beijing(self):
        self.round_trip("beijing")

    def test_a_group_of_another_project_stops_it_before_any_upload(self):
        self.build(["aiworkdeck_cloud"])
        self.psql("grant other_app to aiworkdeck_cloud")
        code, got, log = self.run_backup(text("singapore"), "new")
        self.assertNotEqual(code, 0)
        self.assertEqual(got, {})
        self.assertIn("FAILED", log)


if __name__ == "__main__":
    unittest.main()
