# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""python3 -I deploy/backup/sqlite-snapshot/awd-sqlite-snapshot_test.py   (made-up data in a temporary folder)

As root it also checks that the service, which runs as another user, can still write after a snapshot.
AWD_BACKUP_TEST_SYSTEMD=1 also installs the real units; it writes to /etc and /opt: throwaway machines only, as root.
"""
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "awd-sqlite-snapshot.py")
WRITER = """
import sqlite3, sys
db = sqlite3.connect(sys.argv[1], isolation_level=None)
db.execute("insert into card(text) values('written by the service')")
print(db.execute("select count(*) from card").fetchone()[0])
"""


class Case(unittest.TestCase):
    def setUp(self):
        # The unit has PrivateTmp, so it cannot see anything the test puts in /tmp or /var/tmp.
        outside = "/opt" if os.environ.get("AWD_BACKUP_TEST_SYSTEMD") else None
        self.tmp = os.path.realpath(tempfile.mkdtemp(prefix="awd-snap-test.", dir=outside))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        os.chmod(self.tmp, 0o755)
        self.live, self.out = os.path.join(self.tmp, "live"), os.path.join(self.tmp, "out")
        os.mkdir(self.live, 0o750)
        os.mkdir(self.out, 0o700)
        self.db = os.path.join(self.live, "board.db")
        con = sqlite3.connect(self.db)
        con.execute("pragma journal_mode=wal")
        con.execute("create table card(id integer primary key, text)")
        con.executemany("insert into card(text) values(?)", [("x" * 300,)] * 2000)
        con.commit()
        con.close()  # leaves no -wal behind, as on the server most of the time

    def run_it(self, *args):
        p = subprocess.run([sys.executable, "-I", SCRIPT, *(args or (self.db, self.out, "promotion-board"))],
                           stdout=subprocess.PIPE, stderr=subprocess.PIPE, universal_newlines=True)
        return p.returncode, p.stdout + p.stderr

    def files(self):
        return sorted(os.listdir(self.out))

    def put(self, name, data=b"old"):
        with open(os.path.join(self.out, name), "wb") as f:
            f.write(data)

    def rows(self, path):
        con = sqlite3.connect("file:%s?immutable=1" % path, uri=True)
        try:
            self.assertEqual(con.execute("pragma integrity_check").fetchall(), [("ok",)])
            return con.execute("select count(*) from card").fetchone()[0]
        finally:
            con.close()


class SnapshotTest(Case):
    def test_one_file_that_opens_alone(self):
        rc, text = self.run_it()
        self.assertEqual(rc, 0, text)
        (name,) = self.files()
        self.assertRegex(name, r"\Apromotion-board-\d{8}T\d{6}Z\.db\Z")
        path = os.path.join(self.out, name)
        self.assertEqual((self.rows(path), os.stat(path).st_mode & 0o777), (2000, 0o600))
        with open(path, "rb") as f:
            self.assertEqual(f.read(20)[18:20], b"\x01\x01")  # not WAL any more

    def test_includes_what_is_only_in_the_wal(self):
        con = sqlite3.connect(self.db)
        self.addCleanup(con.close)
        con.execute("pragma wal_autocheckpoint=0")
        con.execute("insert into card(text) values('only in the -wal file')")
        con.commit()
        alone = os.path.join(self.tmp, "plain-copy.db")
        shutil.copyfile(self.db, alone)
        self.assertEqual(self.rows(alone), 2000)  # what copying the file would give
        self.assertEqual(self.run_it()[0], 0)
        self.assertEqual(self.rows(os.path.join(self.out, self.files()[0])), 2001)

    def test_consistent_while_the_service_writes(self):
        """Every transaction adds a pair; a copy with half a pair would not be one moment."""
        stop = threading.Event()

        def write():
            con = sqlite3.connect(self.db, timeout=30)
            while not stop.is_set():
                con.execute("insert into card(text) values('a')")
                con.execute("insert into card(text) values('b')")
                con.commit()
            con.close()
        t = threading.Thread(target=write)
        t.start()
        try:
            seen = []
            for i in range(5):
                out = os.path.join(self.tmp, "out%d" % i)
                os.mkdir(out, 0o700)
                rc, text = self.run_it(self.db, out, "promotion-board")
                self.assertEqual(rc, 0, text)
                seen.append(self.rows(os.path.join(out, os.listdir(out)[0])))
        finally:
            stop.set()
            t.join()
        self.assertEqual([n % 2 for n in seen], [0] * 5)
        self.assertGreater(seen[-1], seen[0])

    def test_keeps_the_newest_and_touches_only_its_own(self):
        others = ["awd-2026-12-31.db", "promotion-board-notes.db", "promotion-board-old-20260101T000000Z.db", "x"]
        for name in others + ["promotion-board-20260101T000000Z.db", "promotion-board-20260102T000000Z.db", ".promotion-board.part"]:
            self.put(name)
        self.assertEqual(self.run_it(self.db, self.out, "promotion-board", "2")[0], 0)
        own = [n for n in self.files() if n not in others]
        self.assertEqual((len(own), own[0]), (2, "promotion-board-20260102T000000Z.db"))
        time.sleep(1.1)
        self.assertEqual(self.run_it()[0], 0)
        self.assertEqual(sorted(n for n in self.files() if n in others), sorted(others))
        self.assertEqual(len(self.files()), len(others) + 1)

    def test_a_bad_source_leaves_the_last_copy(self):
        self.put("promotion-board-20260101T000000Z.db")
        bad = os.path.join(self.tmp, "bad.db")
        with open(self.db, "rb") as f:
            good = f.read()
        half = len(good) // 2
        for data in (b"", b"not a database" * 99, good[:half] + b"\xff" * 8192 + good[half + 8192:]):
            with open(bad, "wb") as f:
                f.write(data)
            rc, text = self.run_it(bad, self.out, "promotion-board")
            self.assertEqual(rc, 1, text)
            self.assertIn("FAILED", text)
            self.assertEqual(self.files(), ["promotion-board-20260101T000000Z.db"])
        missing = os.path.join(self.tmp, "missing.db")
        self.assertEqual(self.run_it(missing, self.out, "promotion-board")[0], 1)
        self.assertFalse(os.path.exists(missing))

    def test_refuses_an_unsafe_folder_or_name(self):
        link = os.path.join(self.tmp, "link")
        os.symlink(self.out, link)
        for args in ((self.db, link, "promotion-board"), (self.db, os.path.join(self.tmp, "none"), "promotion-board"),
                     (self.db, self.out, "awd"), (self.db, self.out, "awd-x"), (self.db, self.out, "../x"),
                     (self.db, self.out, "promotion-board", "0"), (self.db, self.out)):
            self.assertEqual(self.run_it(*args)[0], 1, args)
        os.chmod(self.out, 0o750)
        self.assertEqual(self.run_it()[0], 1)
        self.assertEqual(self.files(), [])

    @unittest.skipUnless(hasattr(os, "geteuid") and os.geteuid() == 0, "needs root")
    def test_the_service_can_still_write(self):
        uid = 12345
        for path in (self.live, self.db):
            os.chown(path, uid, uid)

        def write():
            p = subprocess.run([sys.executable, "-I", "-c", WRITER, self.db], preexec_fn=lambda: (os.setgid(uid), os.setuid(uid)),
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, universal_newlines=True)
            self.assertEqual(p.returncode, 0, p.stdout)
            return int(p.stdout)
        self.assertEqual(write(), 2001)
        self.assertFalse(os.path.exists(self.db + "-wal"))  # so the snapshot, as root, is the one to create it
        self.assertEqual(self.run_it()[0], 0)
        print("left beside the database:", {n: os.stat(os.path.join(self.live, n)).st_uid for n in os.listdir(self.live)})
        self.assertEqual({os.stat(os.path.join(self.live, n)).st_uid for n in os.listdir(self.live)}, {uid})
        self.assertEqual(write(), 2002)

    @unittest.skipUnless(os.environ.get("AWD_BACKUP_TEST_SYSTEMD"), "AWD_BACKUP_TEST_SYSTEMD=1 to run under systemd")
    def test_under_systemd(self):
        def install(src, path):
            self.assertFalse(os.path.exists(path), "%s exists: not a throwaway machine" % path)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            self.addCleanup(os.remove, path)
            shutil.copyfile(src, path)
        units = [n for n in os.listdir(HERE) if n.endswith((".service", ".timer"))]
        self.assertEqual(len(units), 3)
        for n in units:
            install(os.path.join(HERE, n), "/etc/systemd/system/" + n)
        install(SCRIPT, "/opt/aiworkdeck/ops/awd-sqlite-snapshot.py")
        install(os.path.join(HERE, "..", "awd-inc-backup-alert.py"), "/opt/aiworkdeck/ops/awd-inc-backup-alert.py")
        box, conf = os.path.join(self.tmp, "box"), os.path.join(self.tmp, "conf.json")
        for path, text in ((conf, "{}"), (os.path.join(self.tmp, "probe.py"), "CONF = %r\ndef send_mail(conf, subject, text):\n"
                           "    open(%r, 'a').write(subject + '\\n' + text)\n    return True\ndef send_sms(conf, name, detail):\n"
                           "    open(%r, 'a').write('SMS ' + name + '\\n')\n    return True\n" % (conf, box, box)),
                           (os.path.join(self.tmp, "env"), "SNAPSHOT_DATABASE=%s\nSNAPSHOT_FOLDER=%s\n" % (self.db, self.out))):
            with open(path, "w", encoding="utf-8") as f:
                f.write(text)
        install(os.path.join(self.tmp, "probe.py"), "/usr/local/sbin/site-probe.py")
        install(os.path.join(self.tmp, "env"), "/etc/aiworkdeck/sqlite-snapshot.env")
        self.addCleanup(subprocess.run, ["systemctl", "daemon-reload"])
        subprocess.run(["systemctl", "daemon-reload"], check=True)
        subprocess.run(["systemd-analyze", "verify", "/etc/systemd/system/awd-sqlite-snapshot.timer"], check=True)
        if subprocess.run(["systemctl", "start", "awd-sqlite-snapshot.service"]).returncode:
            subprocess.run(["journalctl", "--sync"])
            self.fail(subprocess.run(["journalctl", "-u", "awd-sqlite-snapshot.service", "-n", "20", "-o", "cat"],
                                     stdout=subprocess.PIPE, universal_newlines=True).stdout)
        self.assertEqual(len(self.files()), 1)
        self.assertFalse(os.path.exists(box))
        os.remove(self.db)
        self.assertNotEqual(subprocess.run(["systemctl", "start", "awd-sqlite-snapshot.service"]).returncode, 0)
        text = ""
        for _ in range(100):
            if os.path.exists(box):
                with open(box, encoding="utf-8") as f:
                    text = f.read()
            if "SMS" in text:
                break
            time.sleep(0.2)
        self.assertRegex(text, r"\A\[备份失败\] \S+ 看板库快照未完成 ")
        self.assertIn("服务：awd-sqlite-snapshot.service\n", text)
        self.assertTrue(text.endswith("SMS 看板库快照\n"), text)
        self.assertNotRegex(text, re.escape(self.tmp))
        self.assertEqual(len(self.files()), 1)


if __name__ == "__main__":
    unittest.main()
