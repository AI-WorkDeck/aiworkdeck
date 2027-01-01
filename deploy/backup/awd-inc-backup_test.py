# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""python3 -I deploy/backup/awd-inc-backup_test.py   (synthetic data, local stand-in for OSS, no network)

AWD_BACKUP_TEST_LARGE=1 also sends and restores a file over 5 GB (needs 6 GB of free disk).
AWD_BACKUP_TEST_PG=1 also runs the database export; it needs a throwaway PostgreSQL reachable as `postgres`.
"""
import ast
import contextlib
import errno
import gzip
import importlib.util
import io
import json
import os
import random
import resource
import shutil
import signal
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "awd-inc-backup.py")


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


B = load("inc_backup", SCRIPT)
F = load("fake_oss", os.path.join(HERE, "fake_oss.py"))
DAY = 86400
GIT_ENV = dict(os.environ, GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL="/dev/null", GIT_AUTHOR_NAME="t",
               GIT_AUTHOR_EMAIL="t@example.invalid", GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid")


def read(path, mode="r"):
    with open(path, mode) as f:
        return f.read()


def git(*args, **kw):
    return subprocess.run(["git"] + list(args), env=GIT_ENV, check=True, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, **kw).stdout.decode().strip()


class Case(unittest.TestCase):
    def setUp(self):
        self.tmp = os.path.realpath(tempfile.mkdtemp(prefix="awd-inc-test."))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.data = os.path.join(self.tmp, "src", "data")
        os.makedirs(os.path.join(self.data, "projects"))
        self.fake = F.FakeOSS(B)
        self.addCleanup(self.fake.close)
        # 04:05 in Beijing, days ahead of the real clock so that files made by the test look settled.
        self.fake.time = float((int(time.time()) // DAY + 10) * DAY + 20 * 3600 + 300)
        for name, value in (("now", lambda: self.fake.time), ("sleep", lambda s: None),
                            ("PART_THRESHOLD", B.PART_THRESHOLD), ("PART_SIZE", B.PART_SIZE), ("log", self.capture)):
            self.addCleanup(setattr, B, name, getattr(B, name))
            setattr(B, name, value)
        self.lines = []
        self.rules_file = os.path.join(self.tmp, "rules.xml")
        self.set_rules()
        self.n = 0

    def capture(self, msg):
        self.lines.append(msg)

    def set_rules(self, **kw):
        self.fake.lifecycle_xml = F.rules(**kw)
        with open(self.rules_file, "w") as f:
            f.write(self.fake.lifecycle_xml)

    def conf(self, who="backup", **kw):
        c = {"endpoint": self.fake.endpoint, "region": self.fake.region, "bucket": self.fake.bucket, "prefix": "inc",
             "expire_days": 20, "keep_days": 4, "state_dir": os.path.join(self.tmp, "state-" + who),
             "rules_file": self.rules_file, "work_dir": self.tmp,
             "sources": [{"name": "cloud", "base": os.path.join(self.tmp, "src"), "members": ["data"],
                          "exclude": ["data/.ocr-cache", "data/awd.db*", "data/vault-blobs/tmp"]}]}
        c.update(kw)
        path = os.path.join(self.tmp, "conf-%s.json" % who)
        with open(path, "w") as f:
            json.dump(c, f)
        return B.load_config(path)

    def oss(self, who):
        oss = B.OSS(self.conf(who), {"OSS_ACCESS_KEY_ID": who, "OSS_ACCESS_KEY_SECRET": "secret-" + who})
        self.addCleanup(oss.close)
        return oss

    def write(self, rel, data, base=None):
        path = os.path.join(base or self.data, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as f:
            f.write(data)
        return path

    def backup(self, **kw):
        b = B.Backup(self.conf(**kw), self.oss("backup"))
        self.last = b
        return b.run()

    def restore(self, snapshot="latest", only=None):
        self.n += 1
        out = os.path.join(self.tmp, "out%d" % self.n)
        self.r = B.Restore(self.conf("restore"), self.oss("restore"))
        return self.r.run(snapshot, out, only), out

    def verify(self, **kw):
        v = B.Verify(self.conf("verify"), self.oss("verify"))
        return v.run(**kw)

    def snapshots(self):
        return sorted(k.split("/")[2] for k, vs in self.fake.objects.items()
                      if k.endswith("/DONE") and not vs[-1]["marker"])

    def blob(self, data):
        return "inc/blobs/" + B.hashlib.sha256(data).hexdigest()

    def same_tree(self, a, b):
        def tree(root):
            res = {}
            for d, dirs, files in os.walk(os.fsencode(root)):
                for n in dirs + files:
                    p = os.path.join(d, n)
                    st = os.lstat(p)
                    kind = os.readlink(p) if os.path.islink(p) else None if os.path.isdir(p) else read(p, "rb")
                    mt = None if os.path.islink(p) else st.st_mtime_ns
                    res[os.path.relpath(p, os.fsencode(root))] = (B.stat.S_IFMT(st.st_mode), kind, mt,
                                                                  None if os.path.islink(p) else st.st_mode)
            return res
        self.assertEqual(tree(a), tree(b))


class Basics(unittest.TestCase):
    def test_signature_matches_the_official_sdk(self):
        """Vectors from aliyun/alibabacloud-oss-python-sdk-v2, tests/unit/signer/test_v4.py."""
        query = [("param1", "value1"), ("+param1", "value3"), ("|param1", "value4"), ("+param2", None), ("|param2", None), ("param2", None)]
        headers = {"x-oss-head1": "value", "abc": "value", "zabc": "value", "xyz": "value", "content-type": "text/plain",
                   "x-oss-content-sha256": "UNSIGNED-PAYLOAD"}
        for at, extra, want in (
                (1702743657, {}, "e21d18daa82167720f9b1047ae7e7f1ce7cb77a31e8203a7d5f4624fa0284afe"),
                (1702784856, {"x-oss-security-token": "token"}, "b94a3f999cf85bcdc00d332fbd3734ba03e48382c36fa4d5af5df817395bd9ea")):
            stamp = B.snap_id(at)
            got = B.sign_v4("PUT", "/bucket/1234+-/123/1.txt", query, dict(headers, **dict(extra, **{"x-oss-date": stamp})),
                            "sk", "cn-hangzhou", stamp)
            self.assertEqual(got, want)

    def test_crc64_both_ways(self):
        slow = B._crc64_python()
        self.assertEqual(slow(b"123456789"), 0x995DC9BBDF1939FA)
        self.assertEqual(B.crc64(b"123456789"), 0x995DC9BBDF1939FA)
        data = random.Random(1).getrandbits(8 * 5000).to_bytes(5000, "big")
        self.assertEqual(slow(data), B.crc64(data))
        self.assertEqual(B.crc64(data[1234:], B.crc64(data[:1234])), B.crc64(data))
        self.assertEqual(slow(data[1234:], slow(data[:1234])), B.crc64(data))

    def test_part_sizes_are_fixed(self):
        self.assertEqual((B.PART_THRESHOLD, B.PART_SIZE), (100 * 1024 * 1024, 64 * 1024 * 1024))

    @unittest.skipIf(sys.version_info < (3, 8), "needs feature_version")
    def test_runs_on_python_36(self):
        with open(SCRIPT, encoding="utf-8") as f:
            ast.parse(f.read(), feature_version=(3, 6))

    def test_only_https_outside_this_machine(self):
        env = {"OSS_ACCESS_KEY_ID": "a", "OSS_ACCESS_KEY_SECRET": "b"}
        with self.assertRaises(B.BackupError):
            B.OSS({"endpoint": "http://oss.example.invalid", "bucket": "b", "region": "r"}, env)

    def test_count_rows(self):
        dump = b"COPY public.a (x) FROM stdin;\n1\n2\n\\.\n\nCOPY public.b (x) FROM stdin;\n\\.\n"
        self.assertEqual(B.count_rows(io.BytesIO(dump)), {"public.a": 2, "public.b": 0})


class Rules(unittest.TestCase):
    def test_good(self):
        self.assertEqual(B.check_rules(F.rules(), "inc", 20, 4), [])
        self.assertIn(F.XMLNS, F.rules())
        self.assertEqual(B.check_rules(F.rules().replace(F.XMLNS, ""), "inc", 20, 4), [])

    def test_damaged_xml(self):
        with self.assertRaisesRegex(B.BackupError, "XML"):
            B.check_rules(F.rules()[:-20], "inc", 20, 4)

    def bad(self, xml, word):
        got = "；".join(B.check_rules(xml, "inc", 20, 4))
        self.assertIn(word, got)

    def test_every_missing_piece_is_named(self):
        g = F.rules()
        self.bad(g.replace("<AbortMultipartUpload><Days>7</Days></AbortMultipartUpload>", ""), "未完成分片")
        self.bad(g.replace("<AbortMultipartUpload><Days>7", "<AbortMultipartUpload><Days>8"), "未完成分片")
        self.bad(g.replace("ExpiredObjectDeleteMarker>true", "ExpiredObjectDeleteMarker>false"), "删除标记")
        self.bad(g.replace("<Prefix></Prefix>", "<Prefix>old/</Prefix>"), "删除标记")
        self.bad(g.replace("<Days>20", "<Days>21"), "20 天")
        self.bad(g.replace("<NoncurrentDays>4", "<NoncurrentDays>7"), "4 天")
        self.bad(F.rules(prefix="other"), "没有")
        self.bad(F.rules(status="Disabled"), "没有")
        self.bad(g.replace("<Prefix>inc/</Prefix>", "<Prefix>inc/blobs/</Prefix>"), "一部分")
        self.bad(g.replace("<Prefix>inc/</Prefix>", "<Prefix>inc/</Prefix><Tag><Key>a</Key></Tag>"), "标签")

    def test_similar_prefix_is_not_ours(self):
        self.assertTrue(B.check_rules(F.rules(prefix="in"), "inc", 20, 4))  # rule on in/ does not cover inc/

    def test_second_rule_with_other_days(self):
        extra = "<Rule><ID>all</ID><Prefix></Prefix><Status>Enabled</Status><Expiration><Days>21</Days></Expiration></Rule>"
        self.bad(F.rules().replace("</LifecycleConfiguration>", extra + "</LifecycleConfiguration>"), "[20, 21]")


class BackupRestore(Case):
    def seed(self):
        self.write("projects/1/合同 终稿（二）.docx", b"contract")
        self.write("projects/1/a b%2F+&?#.txt", b"odd name")
        self.write("projects/1/copy.docx", b"contract")
        self.write("projects/1/empty.txt", b"")
        os.makedirs(os.path.join(self.data, "projects/2/空目录"))
        os.symlink("../1/copy.docx", os.path.join(self.data, "projects/2/link"))
        os.symlink("missing-target", os.path.join(self.data, "projects/2/dangling"))
        os.chmod(self.write("projects/1/private.key", b"k"), 0o600)

    def test_first_backup_and_restore(self):
        self.seed()
        self.write(".ocr-cache/x", b"cache")
        self.write("awd.db", b"live db")
        self.write("projects/1/awd.db", b"a user's own file of that name")
        sid = self.backup()
        result, out = self.restore()
        self.assertEqual((result["snapshot"], result["missing"]), (sid, []))
        self.assertFalse(os.path.exists(out + "/cloud/data/.ocr-cache"))
        self.assertFalse(os.path.exists(out + "/cloud/data/awd.db"))
        self.assertTrue(os.path.exists(out + "/cloud/data/projects/1/awd.db"))
        self.same_tree(self.data + "/projects", out + "/cloud/data/projects")

    @unittest.skipIf(sys.platform == "darwin", "macOS does not allow such names")
    def test_name_that_is_not_utf8(self):
        p = os.path.join(os.fsencode(self.data), b"projects", b"\xba\xcf\xcd\xac.doc")
        with open(p, "wb") as f:
            f.write(b"gbk")
        self.backup()
        _, out = self.restore()
        self.same_tree(self.data, out + "/cloud/data")

    def test_unchanged_changed_deleted(self):
        self.seed()
        first = self.backup()
        self.fake.time += DAY
        self.backup()
        self.assertEqual(self.last.sent, 0)
        self.write("projects/1/copy.docx", b"changed")
        os.unlink(os.path.join(self.data, "projects/1/private.key"))
        self.fake.time += DAY
        self.backup()
        self.assertEqual(self.last.sent, 1)
        _, out = self.restore()
        self.same_tree(self.data, out + "/cloud/data")
        _, out = self.restore(first)
        self.assertEqual(read(out + "/cloud/data/projects/1/copy.docx", "rb"), b"contract")
        self.assertTrue(os.path.exists(out + "/cloud/data/projects/1/private.key"))

    def test_same_size_and_mtime_but_new_content(self):
        p = self.write("projects/1/a", b"one")
        st = os.stat(p)
        self.backup()
        with open(p, "r+b") as f:
            f.write(b"two")
        os.utime(p, ns=(st.st_mtime_ns, st.st_mtime_ns))
        self.fake.time += DAY
        self.backup()
        _, out = self.restore()
        self.assertEqual(read(out + "/cloud/data/projects/1/a", "rb"), b"two")

    def test_renewal_rereads_the_file(self):
        """Content whose timestamps were forged must not be uploaded under the old name."""
        p = self.write("projects/1/a", b"good")
        self.backup()
        with open(p, "wb") as f:
            f.write(b"evil")
        db = sqlite3.connect(os.path.join(self.tmp, "state-backup", "backup-state.db"))
        db.execute("update files set sig=?", (B.file_sig(os.stat(p)),))
        db.commit()
        db.close()
        self.fake.time += 5 * DAY
        self.backup()
        for key, vs in self.fake.objects.items():
            if "/blobs/" in key:
                for v in vs:
                    self.assertEqual(key, self.blob(v["data"]))
        _, out = self.restore()
        self.assertEqual(read(out + "/cloud/data/projects/1/a", "rb"), b"evil")

    def test_renewed_every_five_days(self):
        self.write("projects/1/a", b"kept")
        for day in range(11):
            self.backup()
            self.fake.time += DAY - 60  # starting a little earlier each day must not skip a renewal
        self.assertEqual(len(self.fake.objects[self.blob(b"kept")]), 3)

    def test_missing_source_stops(self):
        shutil.rmtree(self.data)
        with self.assertRaisesRegex(B.BackupError, "目录不在"):
            self.backup()
        self.assertEqual(self.fake.objects, {})

    def test_wrong_rules_stop_before_any_upload(self):
        self.write("projects/1/a", b"x")
        self.set_rules(keep=7)
        with self.assertRaisesRegex(B.BackupError, "没有上传任何内容"):
            self.backup()
        self.assertEqual(self.fake.log, [])

    def test_formal_bucket_takes_only_the_two_approved_sets(self):
        for e, k, renew in ((20, 4, 5), (19, 4, 4)):
            self.assertEqual(self.conf(bucket="formal", expire_days=e, keep_days=k)["renew_days"], renew)
        with self.assertRaises(B.BackupError):
            self.conf(bucket="formal", expire_days=21)

    # -- multipart

    def small_parts(self):
        B.PART_THRESHOLD, B.PART_SIZE = 1000, 640

    def test_multipart(self):
        self.small_parts()
        data = os.urandom(2000)
        self.write("projects/1/big", data)
        self.write("projects/1/edge", data[:1000])
        self.backup()
        self.assertRegex(self.fake.objects[self.blob(data)][-1]["etag"], "-4$")
        self.assertNotIn("-", self.fake.objects[self.blob(data[:1000])][-1]["etag"])
        _, out = self.restore()
        self.same_tree(self.data, out + "/cloud/data")
        self.fake.time += 5 * DAY
        self.backup()
        etags = {v["etag"] for v in self.fake.objects[self.blob(data)]}
        self.assertEqual((len(self.fake.objects[self.blob(data)]), len(etags)), (2, 1))

    def test_crc_mismatch_leaves_no_done(self):
        self.small_parts()
        for size in (10, 2000):
            data = os.urandom(size)
            path = self.write("projects/1/f", data)
            self.fake.fault = lambda who, m, k, q: "badcrc" if "/blobs/" in k and "partNumber" not in q else None
            with self.assertRaisesRegex(B.BackupError, "CRC64"):
                self.backup()
            self.assertEqual(self.snapshots(), [])
            self.fake.fault = None
            state = sqlite3.connect(os.path.join(self.tmp, "state-backup", "backup-state.db"))
            self.assertEqual(state.execute("select count(*) from blobs").fetchone()[0], 0)
            state.close()
            os.unlink(path)

    def test_odd_crc_header_is_a_clean_failure(self):
        self.write("projects/1/f", b"x")
        for value in ("", "not-a-number", "\u00b2".encode("utf-8").decode("latin-1")):
            self.fake.fault = lambda who, m, k, q: {"x-oss-hash-crc64ecma": value}
            with self.assertRaisesRegex(B.BackupError, "CRC64"):
                self.backup()

    def test_multipart_answers(self):
        self.small_parts()
        data = os.urandom(2000)
        self.write("projects/1/big", data)
        self.fake.fault = lambda who, m, k, q: {"ETag": ""} if m == "POST" else None  # then it is read from the XML
        self.backup()
        self.assertEqual(self.last.used[self.blob(data)[10:]][2], self.fake.objects[self.blob(data)][-1]["etag"])
        self.fake.fault = None
        real = self.fake.serve
        self.fake.serve = lambda h, key, q, body: (200, {}, b"<InitiateMultipartUploadResult/>") \
            if "uploads" in q else real(h, key, q, body)
        self.write("projects/1/big2", os.urandom(2000))
        self.fake.time += 60
        with self.assertRaisesRegex(B.BackupError, "UploadId"):
            self.backup()

    def test_big_file_changing_while_sent_is_not_completed(self):
        B.PART_THRESHOLD = B.PART_SIZE = 1 << 20  # larger than Python's read buffer
        path = self.write("projects/1/big", os.urandom(3 << 20))

        def change(who, m, k, q):
            if q.get("partNumber") == "1":
                with open(path, "r+b") as f:
                    f.seek(5 << 19)
                    f.write(os.urandom(8))
        self.fake.fault = change
        with self.assertRaisesRegex(B.BackupError, "变化"):
            self.backup()
        self.assertEqual((self.fake.objects, len(self.fake.uploads)), ({}, 3))

    def test_dead_parts_are_cleared_after_seven_days(self):
        self.small_parts()
        self.write("projects/1/big", os.urandom(2000))
        self.fake.fault = lambda who, m, k, q: "drop" if q.get("partNumber") == "3" else None
        with self.assertRaises(B.OSSError):
            self.backup()
        self.assertEqual((len(self.fake.uploads), self.snapshots()), (1, []))
        self.fake.time += 6 * DAY
        self.fake.run_lifecycle()
        self.assertEqual(len(self.fake.uploads), 1)
        self.fake.time += 2 * DAY
        self.fake.run_lifecycle()
        self.assertEqual(self.fake.uploads, {})

    # -- things that go wrong

    def test_short_network_faults_are_survived(self):
        self.seed()
        hits = {}

        def flaky(who, m, k, q):
            hits[k] = hits.get(k, 0) + 1
            return ("drop", 503, None)[min(hits[k], 3) - 1]
        self.fake.fault = flaky
        self.backup()
        hits.clear()
        self.fake.fault = lambda who, m, k, q: "truncate" if m == "GET" and k and flaky(who, m, k, q) else None
        result, out = self.restore()
        self.assertEqual((result["missing"], result["fallbacks"]), ([], 0))
        self.same_tree(self.data, out + "/cloud/data")

    def test_big_bodies_are_sent_in_small_blocks(self):
        """The socket timeout covers one sendall(): 100 MiB in one call fails on a line below about 0.9 MB/s."""
        sizes, real = [], socket.socket.sendall

        def sendall(sock, data, *flags):
            sizes.append(len(data))
            return real(sock, data, *flags)
        self.addCleanup(setattr, socket.socket, "sendall", real)
        socket.socket.sendall = sendall
        self.oss("backup").put_bytes("inc/blobs/x", b"x" * (8 << 20))
        self.assertGreaterEqual(sum(sizes), 8 << 20)
        self.assertLessEqual(max(sizes), 1 << 20)
        self.assertEqual(self.fake.lengths, [("PUT", str(8 << 20))])

    def test_no_done_whatever_upload_fails(self):
        self.seed()
        for part in ("/blobs/", "/manifest.json", "/blobs.idx", "/DONE"):
            self.fake.fault = lambda who, m, k, q: "drop" if part in k else None
            with self.assertRaises(B.OSSError):
                self.backup()
            self.assertEqual(self.snapshots(), [])
            self.fake.time += 60
        self.fake.fault = None
        self.backup()
        self.assertEqual(self.restore()[0]["missing"], [])

    def test_lost_or_damaged_state_uploads_everything_again(self):
        self.seed()
        self.backup()
        total = self.last.sent
        state = os.path.join(self.tmp, "state-backup", "backup-state.db")
        for damage in (lambda: os.unlink(state), lambda: self.write(state, b"not a database" * 99)):
            damage()
            self.fake.time += 60
            self.backup()
            self.assertEqual(self.last.sent, total)
            self.assertIn("全部重传", "".join(self.lines))
        self.fake.time += 60
        self.backup(prefix="inc")  # same target: state kept
        self.assertEqual(self.last.sent, 0)
        self.set_rules(prefix="new")
        self.fake.prefix = "new"
        self.backup(prefix="new")  # other target: state of the old one says nothing about it
        self.assertEqual(self.last.sent, total)

    def test_two_runs_at_once(self):
        self.write("projects/1/a", b"x")
        with B.single_run(self.conf()["state_dir"], "backup"):
            with self.assertRaisesRegex(B.BackupError, "还没跑完"):
                self.backup()

    def test_failed_database_export_stops(self):
        for cmd in (["/bin/sh", "-c", "exit 3"], ["/bin/sh", "-c", "true"]):
            with self.assertRaisesRegex(B.BackupError, "数据库导出失败"):
                self.backup(db_export=cmd)
        self.assertEqual(self.fake.objects, {})

    def test_database_is_exported_before_files_are_read(self):
        late = os.path.join(self.data, "projects", "late")
        self.backup(db_export=["/bin/sh", "-c", 'env > "$1/env"; echo x > "%s"' % late, "sh"])
        _, out = self.restore()
        self.assertTrue(os.path.exists(out + "/cloud/data/projects/late"))
        self.assertNotIn("OSS_", read(out + "/db/env"))

    def restless(self, path):
        """Makes the file look changed after every single read."""
        ino, real, n = os.stat(path).st_ino, B.file_sig, []
        B.file_sig = lambda st: real(st) + (":%d" % len(n) if st.st_ino == ino and not n.append(1) else "")
        self.addCleanup(setattr, B, "file_sig", real)

    def test_file_that_never_settles_fails_the_run(self):
        self.restless(self.write("projects/1/live.db", b"half"))
        with self.assertRaisesRegex(B.BackupError, "变化") as e:
            self.backup()
        self.assertEqual(self.snapshots(), [])
        self.assertNotIn("live.db", str(e.exception))
        with open(os.path.join(self.tmp, "state-backup", "unsettled-file.txt")) as f:
            self.assertEqual(f.read(), "cloud/data/projects/1/live.db\n")

    def test_file_allowed_to_be_restless_is_counted_and_reported(self):
        self.restless(self.write("logs/app.log", b"line"))
        sources = self.conf()["sources"]
        sources[0]["allow_unstable"] = ["data/logs/*.log"]
        sid = self.backup(sources=sources)
        self.assertEqual(json.loads(self.fake.objects["inc/snapshots/%s/DONE" % sid][-1]["data"].decode())["unstable"], 1)
        alerts, _ = self.verify()
        self.assertEqual(len(alerts), 1)
        self.assertIn("一直在变", alerts[0])

    def test_only_puts_announce_a_length(self):
        self.seed()
        self.backup()
        self.restore()
        self.assertEqual({(m, n is None) for m, n in self.fake.lengths}, {("PUT", False), ("GET", True)})

    def test_nothing_goes_to_the_system_temp_folder(self):
        self.seed()
        old = tempfile.tempdir
        self.addCleanup(setattr, tempfile, "tempdir", old)
        tempfile.tempdir = os.path.join(self.tmp, "not-there")
        packed = os.path.join(self.tmp, "x.db")
        db = sqlite3.connect(packed)
        db.execute("create table u(a)")
        db.commit()
        db.close()
        for work_dir in (self.tmp, None):  # None: next to the state, still not the system's
            self.backup(work_dir=work_dir, db_export=["/bin/sh", "-c", 'gzip -c "%s" > "$1/x.db.gz"' % packed, "sh"])
            self.fake.time += 60
            r = B.Restore(self.conf("restore", work_dir=work_dir), self.oss("restore"))
            r.c["work_dir"] = work_dir or r.c["state_dir"]
            self.assertEqual(r.sample("latest", 0), 0)
            out = os.path.join(self.tmp, "out-%s" % bool(work_dir))
            r.run("latest", out)
            self.assertEqual(B.check_restored(out, r.manifest, r.c["work_dir"])["bad"], [])
        self.assertEqual(self.conf(work_dir=None)["work_dir"], self.conf()["state_dir"])

    def test_state_is_private_whatever_the_umask(self):
        self.addCleanup(os.umask, os.umask(0))
        self.write("projects/1/a", b"a")
        state = os.path.join(self.tmp, "state-backup", "backup-state.db")
        os.makedirs(os.path.dirname(state), 0o700)
        self.write(state, b"")
        verify_state = os.path.join(self.tmp, "state-verify", "verify-state.db")
        for _ in range(2):  # new files, then files that were opened up in between
            self.backup()
            self.verify()
            for path in (state, verify_state):
                self.assertEqual(os.stat(path).st_mode & 0o777, 0o600)
                os.chmod(path, 0o644)
        os.chmod(os.path.dirname(state), 0o755)
        with self.assertRaisesRegex(B.BackupError, "state_dir"):
            self.backup()

    def test_sqlite_snapshot_is_checked_before_it_is_packed(self):
        """The export script with stand-ins for the PostgreSQL tools."""
        tools, snaps = os.path.join(self.tmp, "bin"), os.path.join(self.tmp, "sqlite")
        os.mkdir(snaps)
        for name, body in (("psql", "echo one"), ("pg_dump", "echo dump"), ("pg_restore", ":")):
            os.chmod(self.write(name, b"#!/bin/sh\n" + body.encode() + b"\n", tools), 0o755)
        snap = os.path.join(snaps, "awd-2026.db")
        db = sqlite3.connect(snap)
        db.execute("pragma journal_mode=wal")
        db.execute("create table u(a)")
        db.executemany("insert into u values(?)", [("x" * 500,)] * 200)
        db.commit()
        db.close()
        with open(snap, "rb") as f:
            good = f.read()

        def export(more=""):
            out = tempfile.mkdtemp(dir=self.tmp)
            env = {"PATH": tools + ":" + os.environ["PATH"], "PG_RUN": "", "PG_DATABASES": "one", "PG_ROLES": "one",
                   "SQLITE_SNAPSHOT_DIR": snaps, "SQLITE_MORE_SNAPSHOTS": more}
            p = subprocess.run(["bash", os.path.join(HERE, "awd-inc-backup-db.sh"), out], env=env,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            return p.returncode, p.stdout.decode(), out
        code, text, out = export()
        self.assertEqual((code, sorted(os.listdir(out))),
                         (0, ["pg-one.dump", "pg-one.rows", "pg-roles.sql", "website-awd.db.gz"]), text)
        with gzip.open(os.path.join(out, "website-awd.db.gz")) as f:
            self.assertEqual(f.read(), good)
        half = len(good) // 2
        for bad in (b"", good[:half], good[:half] + b"\xff" * 4096 + good[half + 4096:], b"not a database" * 99):
            self.write(snap, bad)
            code, text, out = export()
            self.assertEqual((code, os.path.exists(out + "/website-awd.db.gz")), (1, False), text)
            self.assertIn("damaged or empty", text)
        self.write(snap, good)
        self.write(snap + "-wal", b"pending")
        self.assertIn("not finished", export()[1])
        os.remove(snap + "-wal")

        # Other databases: the newest one counts, whoever made it, and a missing one is a failed backup.
        boards = os.path.join(self.tmp, "boards")
        os.mkdir(boards)
        old, new = (self.write("board-%s.db" % n, d, boards) for n, d in (("1", b"older"), ("by-hand", good)))
        os.utime(old, (time.time() - 60,) * 2)
        code, text, out = export(" board=%s " % boards)
        self.assertEqual((code, sorted(os.listdir(out))),
                         (0, ["board.db.gz", "pg-one.dump", "pg-one.rows", "pg-roles.sql", "website-awd.db.gz"]), text)
        with gzip.open(os.path.join(out, "board.db.gz")) as f:
            self.assertEqual(f.read(), good)
        code, text, _ = export("board=%s\nother=%s" % (boards, boards))  # "other" would be left out without a word
        self.assertEqual(code, 1, text)
        self.assertIn("one line only", text)
        os.utime(new, (time.time() - 27 * 3600,) * 2)
        self.assertIn("board is damaged or empty", export("board=" + boards)[1])
        os.utime(old, (time.time() - 27 * 3600,) * 2)
        for more, why in (("board=" + boards, "no SQLite snapshot board-*.db newer than 26 hours"), ("board", "NAME=/FOLDER"),
                          ("board=boards", "NAME=/FOLDER"), ("../x=" + boards, "only letters"), ("=" + boards, "is not set"),
                          ("website-awd=" + boards, "two databases")):
            code, text, _ = export(more)
            self.assertEqual(code, 1, more)
            self.assertIn(why, text)

    # -- Git

    def repo(self, name="projects/7.git"):
        work, bare = os.path.join(self.tmp, "work"), os.path.join(self.data, name)
        git("init", "-q", "-b", "main", work)
        self.write("f", b"1", work)
        git("-C", work, "add", ".")
        git("-C", work, "commit", "-qm", "1")
        git("clone", "-q", "--bare", work, bare)
        return bare

    def test_repository_is_restored_and_checked(self):
        bare = self.repo()
        git("--git-dir", bare, "repack", "-adq")
        self.write("HEAD.lock", b"", bare)
        self.backup()
        _, out = self.restore()
        check = B.check_restored(out, self.r.manifest, self.tmp)
        self.assertEqual((check["bad"], check["heads"]),
                         ([], {"cloud/data/projects/7.git": git("--git-dir", bare, "rev-parse", "HEAD")}))
        self.assertFalse(os.path.exists(out + "/cloud/data/projects/7.git/HEAD.lock"))
        pack = os.path.join(out, "cloud/data/projects/7.git/objects/pack")
        os.unlink(os.path.join(pack, [n for n in os.listdir(pack) if n.endswith(".pack")][0]))
        self.assertTrue(B.check_restored(out, self.r.manifest, self.tmp)["bad"])

    def test_repack_during_the_scan_starts_that_repository_over(self):
        bare = self.repo()
        real, done = B.Backup.packs, []

        def packs(path):
            if not done:
                done.append(1)
                found = real(path)
                git("--git-dir", bare, "repack", "-adq")
                return found
            return real(path)
        B.Backup.packs = staticmethod(packs)
        self.addCleanup(setattr, B.Backup, "packs", staticmethod(real))
        self.backup()
        _, out = self.restore()
        self.assertEqual(B.check_restored(out, self.r.manifest, self.tmp)["bad"], [])
        # What only the first attempt saw is not listed.
        idx = self.fake.objects["inc/snapshots/%s/blobs.idx" % self.last.id][-1]["data"].decode()
        self.assertEqual({line.split("\t")[0] for line in idx.splitlines()},
                         {e["h"] for e in self.r.manifest["entries"] if e["t"] == "f"})

    def test_pack_refs_during_the_scan_loses_no_branch(self):
        for n, trigger in enumerate((b"packed-refs", b"refs/heads/loose")):
            bare = self.repo("projects/%d.git" % n)
            shutil.rmtree(os.path.join(self.tmp, "work"))
            git("--git-dir", bare, "pack-refs", "--all")
            git("--git-dir", bare, "branch", "loose")
            want, real, done = git("--git-dir", bare, "show-ref"), B.Backup.visit, []

            def visit(backup, path, rel):
                real(backup, path, rel)
                if rel.endswith(b"%d.git/" % n + trigger) and not done:
                    done.append(1)
                    git("--git-dir", bare, "pack-refs", "--all")
            B.Backup.visit = visit
            self.addCleanup(setattr, B.Backup, "visit", real)
            self.fake.time += 60
            self.backup()
            B.Backup.visit = real
            _, out = self.restore()
            self.assertEqual(done, [1])
            self.assertEqual(git("--git-dir", out + "/cloud/data/projects/%d.git" % n, "show-ref"), want)

    def test_repository_that_never_settles_fails_the_run(self):
        self.repo()
        real, n = B.Backup.packs, []
        B.Backup.packs = staticmethod(lambda path: n.append(1) or [b"x%d" % len(n)] * (len(n) % 2 == 0))
        self.addCleanup(setattr, B.Backup, "packs", staticmethod(real))
        with self.assertRaisesRegex(B.BackupError, "Git 仓库"):
            self.backup()
        self.assertEqual(self.snapshots(), [])

    def test_repository_deleted_during_the_scan(self):
        bare = self.repo()
        self.write("projects/9/z", b"z")
        real = B.Backup.packs

        def packs(path):
            shutil.rmtree(bare, True)
            return [b"gone.pack"]
        B.Backup.packs = staticmethod(packs)
        self.addCleanup(setattr, B.Backup, "packs", staticmethod(real))
        self.backup()
        result, _ = self.restore()
        self.assertEqual((result["files"], result["missing"], self.last.vanished), (1, [], 1))

    # -- restore

    def test_expired_and_overwritten_blobs_come_from_older_versions(self):
        for name in ("expired", "overwritten", "fine"):
            self.write("projects/1/" + name, name.encode())
        self.backup()
        self.fake.time += 3600
        self.fake.put(self.blob(b"expired"), b"", marker=True)
        self.fake.put(self.blob(b"overwritten"), b"garbage bye")
        result, out = self.restore()
        self.assertEqual((result["missing"], result["fallbacks"]), ([], 2))
        self.same_tree(self.data, out + "/cloud/data")

    def test_version_uploaded_after_the_snapshot_is_the_last_resort(self):
        self.write("projects/1/a", b"abc")
        self.backup()
        key = self.blob(b"abc")
        self.fake.objects[key] = []
        for data in (b"xyz", b"abc", b"xyz"):
            self.fake.time += 3600
            self.fake.put(key, data)
        self.assertEqual(self.restore()[0]["fallbacks"], 1)

    def test_missing_blob_is_reported_not_skipped(self):
        self.write("projects/1/a", b"a")
        self.write("projects/1/b", b"b")
        self.backup()
        del self.fake.objects[self.blob(b"a")]
        result, out = self.restore()
        self.assertEqual(result["missing"], ["cloud/data/projects/1/a"])
        self.assertFalse(os.path.exists(out + "/cloud/data/projects/1/a"))
        self.assertTrue(os.path.exists(out + "/cloud/data/projects/1/b"))

    def test_one_file_and_non_empty_target(self):
        self.seed()
        self.backup()
        result, out = self.restore(only="cloud/data/projects/1/copy.docx")
        self.assertEqual((result["files"], os.listdir(out + "/cloud/data/projects")), (1, ["1"]))
        with self.assertRaisesRegex(B.BackupError, "不是空的"):
            self.r.run("latest", out)
        with self.assertRaisesRegex(B.BackupError, "没有要找的"):
            self.restore(only="cloud/data/projects/1/cop")

    def test_manifest_cannot_write_outside(self):
        self.write("projects/1/a", b"a")
        self.backup()
        r = B.Restore(self.conf("restore"), self.oss("restore"))
        real = r.open_snapshot

        def tampered(wanted):
            sid = real(wanted)
            r.manifest["entries"][-1]["p"] = "cloud/../../escape"
            return sid
        r.open_snapshot = tampered
        with self.assertRaisesRegex(B.BackupError, "不安全"):
            r.run("latest", os.path.join(self.tmp, "out"))

    def test_monthly_sample(self):
        self.seed()
        self.backup()
        r = B.Restore(self.conf("restore"), self.oss("restore"))
        self.assertEqual(r.sample("latest", 0), 0)
        self.fake.objects[self.blob(b"contract")][-1]["data"] = b"cOntract"
        self.assertEqual(r.sample("latest", 0), 1)

    # -- permissions

    def test_identities(self):
        self.write("projects/1/a", b"a")
        sid = self.backup()
        self.assertEqual({(w, m) for w, m, _, _, _ in self.fake.log}, {("backup", "PUT")})
        self.verify()
        seen = {(m, k.split("/")[-1]) for w, m, k, _, s in self.fake.log if w == "verify"}
        self.assertEqual(seen, {("GET", ""), ("GET", "DONE"), ("GET", "blobs.idx")})
        snap = "inc/snapshots/%s/" % sid
        for who, method, key, query in (
                ("backup", "GET", self.blob(b"a"), ()), ("backup", "GET", "", [("versions", None)]),
                ("backup", "DELETE", self.blob(b"a"), ()), ("backup", "DELETE", self.blob(b"a"), [("versionId", "V1")]),
                ("backup", "PUT", "", [("lifecycle", None)]),
                ("backup", "PUT", "inc-verify/heartbeat", ()), ("backup", "PUT", "inc-other/x", ()), ("backup", "PUT", "x", ()),
                ("verify", "GET", "other/snapshots/x/DONE", ()), ("verify", "GET", "inc-verify/heartbeat", ()),
                ("verify", "GET", self.blob(b"a"), ()), ("verify", "GET", snap + "manifest.json", ()),
                ("verify", "HEAD", self.blob(b"a"), ()), ("verify", "PUT", snap + "DONE", ()),
                ("restore", "PUT", self.blob(b"a"), ()), ("restore", "DELETE", self.blob(b"a"), ())):
            with self.assertRaises(B.OSSError) as e:
                self.oss(who).call(method, key, query)
            self.assertEqual(e.exception.status, 403, (who, method, key))


class Verifying(Case):
    def setUp(self):
        super().setUp()
        for i in range(10):
            self.write("projects/1/%d" % i, b"content %d" % i)
        self.sid = self.backup()
        self.fake.time += 4 * 3600
        self.assertEqual(self.verify()[0], [])

    def alerts(self, *words):
        alerts, _ = self.verify()
        self.assertEqual(len(alerts), len(words), alerts)
        for a, w in zip(alerts, words):
            self.assertIn(w, a)
        return alerts

    def test_no_new_backup(self):
        self.fake.time += 23 * 3600
        self.alerts("小时前")

    def test_nothing_at_all(self):
        self.fake.objects.clear()
        self.alerts("没有任何完整的备份")

    def test_missing_blob(self):
        del self.fake.objects[self.blob(b"content 3")]
        self.alerts("缺 1 块")

    def test_expired_blob_still_listed_as_old_version(self):
        self.fake.put(self.blob(b"content 3"), b"", marker=True)
        self.alerts("缺 1 块")

    def test_replaced_blob(self):
        self.fake.put(self.blob(b"content 3"), b"garbage 3")
        self.alerts("ETag 与索引不符", "最高级")

    def test_replaced_blob_and_index_together(self):
        """Only the copy kept on this machine can notice it."""
        self.fake.put(self.blob(b"content 3"), b"garbage 3")
        base = "inc/snapshots/%s/" % self.sid
        idx = self.fake.objects[base + "blobs.idx"][-1]["data"]
        old = self.fake.objects[self.blob(b"content 3")][0]["etag"]
        idx = idx.replace(old.encode(), self.fake.objects[self.blob(b"content 3")][-1]["etag"].encode())
        done = json.loads(self.fake.objects[base + "DONE"][-1]["data"].decode())
        done["idx"]["sha256"] = B.hashlib.sha256(idx).hexdigest()
        self.fake.put(base + "blobs.idx", idx)
        self.fake.put(base + "DONE", json.dumps(done).encode())
        self.alerts("快照文件被改写", "块内容被换过")

    def test_repeated_upload_of_a_snapshot_file_is_no_alarm(self):
        key = "inc/snapshots/%s/DONE" % self.sid  # the answer got lost, so it was sent twice
        self.fake.put(key, self.fake.objects[key][0]["data"])
        self.alerts()

    def test_listing_that_is_not_one(self):
        real = self.fake.list_versions
        self.fake.list_versions = lambda q: b"<Something/>"
        with self.assertRaisesRegex(B.BackupError, "认不出来"):
            self.restore()
        self.fake.list_versions = real

    def test_index_does_not_match_done(self):
        self.fake.put("inc/snapshots/%s/blobs.idx" % self.sid, b"")
        self.alerts("快照文件被改写", "核不过")

    def test_sudden_drop(self):
        for i in range(3):
            os.unlink(os.path.join(self.data, "projects/1/%d" % i))
        self.fake.time += DAY
        self.backup()
        self.alerts("文件数比上一套少", "块数比上一套少", "总字节比上一套少")
        self.assertEqual(self.verify()[0], [])

    def test_unknown_object(self):
        self.fake.put("inc/stray", b"x")
        self.alerts("不认识")

    def test_lag_objects_belong_to_test_buckets_only(self):
        self.fake.put("inc/lag/20270101T000000Z/000", b"x")
        self.alerts()
        v = B.Verify(self.conf("verify"), self.oss("verify"))
        v.c["bucket"] = "formal"
        self.assertIn("不认识", "".join(v.run()[0]))

    def keep_alive(self, days):
        """Daily backups with a bucket whose rules never run."""
        for _ in range(days):
            self.fake.time += DAY
            self.write("projects/1/0", b"content %d" % self.fake.time)
            self.backup()

    def test_27_days_counts_current_versions(self):
        self.write("projects/1/old", b"deleted by its user")
        self.fake.time += 60
        self.backup()
        os.unlink(os.path.join(self.data, "projects/1/old"))
        self.keep_alive(28)
        out = os.path.join(self.tmp, "overdue.tsv")
        alerts, _ = self.verify(overdue_out=out)
        self.assertEqual(len(alerts), 1)
        self.assertRegex(alerts[0], r"超过 27 天.*当前版本 [1-9]")
        rows = [line.split("\t") for line in read(out).splitlines()[1:]]
        by_key = {r[0]: r for r in rows}
        self.assertEqual(by_key[self.blob(b"deleted by its user")][3:], ["yes", "yes"])
        # still in use: the overdue version may go because a newer upload of it exists
        self.assertEqual(by_key[self.blob(b"content 3")][3:], ["no", "yes"])

    def test_overdue_list_protects_what_a_snapshot_needs(self):
        self.keep_alive(28)
        key = self.blob(b"content 3")
        self.fake.objects[key] = self.fake.objects[key][:1]
        out = os.path.join(self.tmp, "overdue.tsv")
        self.verify(overdue_out=out)
        row = [r for r in read(out).splitlines() if r.startswith(key)][0]
        self.assertTrue(row.endswith("\tNO"))
        self.assertTrue(self.deletable(out))
        # A newer upload under the same name does not count when its content is another one.
        self.fake.put(key, b"garbage 3")
        self.assertNotIn(key, self.deletable(out))
        self.fake.objects[key].pop()
        idx = self.fake.objects["inc/snapshots/%s/blobs.idx" % self.snapshots()[-3]][-1]
        kept, idx["data"] = idx["data"], b"unreadable"
        self.assertEqual(self.deletable(out), [])
        idx["data"] = kept
        self.assertTrue(self.deletable(out))
        # An index and its DONE replaced by a matching pair can be read, and would hide what the snapshot needs.
        base = "inc/snapshots/%s/" % self.snapshots()[-3]
        done = json.loads(self.fake.objects[base + "DONE"][-1]["data"].decode())
        done.update(blobs=0, bytes=0)
        done["idx"]["sha256"] = B.hashlib.sha256(b"").hexdigest()
        self.fake.put(base + "blobs.idx", b"")
        self.fake.put(base + "DONE", json.dumps(done).encode())
        self.assertEqual(self.deletable(out), [])

    def deletable(self, out):
        self.verify(overdue_out=out)
        with open(out) as f:
            rows = [r.split("\t") for r in f.read().split("\n")[1:-1]]
        self.assertTrue(rows and all(len(r) == 5 for r in rows))
        return [r[0] for r in rows if r[4] == "yes"]

    def test_names_in_the_bucket_cannot_forge_the_overdue_list(self):
        """The server's own identity may write any name; the list steers an administrator's deletions."""
        used = self.blob(b"content 3")
        row = "%s\tV000001\t2026-01-01T00:00:00Z\tno\tyes" % used
        names = ["inc/stray\n" + row, "inc/stray\t" + row, "inc/blobs/" + "0" * 64 + "\n", "inc/blobs/" + "0" * 64 + "\tx",
                 "inc/snapshots/%s/DONE\n" % self.sid, "inc/snapshots/%s/other" % self.sid, "inc/stray\rb"]
        out = os.path.join(self.tmp, "overdue.tsv")
        start = self.fake.time
        self.keep_alive(28)
        self.assertTrue(self.deletable(out))
        for name in names:
            self.fake.put(name, b"x")
            self.fake.objects[name][0]["mtime"] = start
            self.assertEqual(self.deletable(out), [], name)
            with open(out, "rb") as f:
                lines = f.read().split(b"\n")
            self.assertEqual(sum(l.startswith(used.encode() + b"\tV000001\t2026-01-01") for l in lines), 0)
            self.assertNotIn(b"\r", b"".join(lines))
            del self.fake.objects[name]
        # Known in a test bucket, but not what the administrator's credentials cover.
        self.fake.put("inc/lag/a", b"x")
        self.fake.objects["inc/lag/a"][0]["mtime"] = start
        self.assertFalse([k for k in self.deletable(out) if "lag" in k])
        # Version ids are not ours to choose; one that needs quoting is written as it is, or left alone.
        self.fake.objects[used][0]["id"] = "CAEQ/+a=="
        self.assertIn(used, self.deletable(out))
        with open(out) as f:
            self.assertIn(used + "\tCAEQ/+a==\t", f.read())
        self.fake.objects[used][0]["id"] = "V1\tx"
        self.assertNotIn(used + "\tV1\t", read(out) if self.deletable(out) else "")

    def test_old_delete_markers(self):
        self.fake.put("inc/blobs/" + "0" * 64, b"", marker=True)
        self.keep_alive(28)
        self.assertIn("删除标记超过", "".join(self.verify()[0]))

    def test_wrong_rules_alert_at_once(self):
        self.set_rules(expire=21)
        self.alerts("过期规则不对")

    def test_rules_switched_off_for_a_day(self):
        self.set_rules(status="Disabled")
        alerts, notes = self.verify()
        self.assertEqual(alerts, [])
        self.assertIn("被停用", "".join(notes))
        self.fake.time += 20 * 3600
        self.set_rules()
        self.backup()
        self.set_rules(status="Disabled")
        self.fake.time += 4 * 3600
        self.alerts("被停用")
        self.set_rules()
        self.assertEqual(self.verify()[0], [])
        self.set_rules(status="Disabled")
        self.assertEqual(self.verify()[0], [])  # counted anew

    def test_oldest_promised_snapshot_lost_a_blob(self):
        self.keep_alive(2)
        first = self.blob(b"content 0")
        del self.fake.objects[first]
        self.alerts("最早应能恢复的一套")

    def test_report_goes_out_even_when_the_check_breaks(self):
        box = os.path.join(self.tmp, "mail")
        conf = self.conf("verify", notify=["/bin/sh", "-c", 'echo "$1" > "%s"; cat >> "%s"' % (box, box), "sh"])
        path = os.path.join(self.tmp, "conf-verify.json")
        env = {"OSS_ACCESS_KEY_ID": "verify", "OSS_ACCESS_KEY_SECRET": "secret-verify"}
        old = dict(os.environ)
        self.addCleanup(lambda: (os.environ.clear(), os.environ.update(old)))
        os.environ.update(env)
        self.assertEqual(B.main(["verify", "--config", path]), 0)
        self.assertIn("[正常] 备份核对 " + conf["prefix"], read(box))
        self.fake.fault = lambda *a: 500
        self.assertEqual(B.main(["verify", "--config", path]), 2)
        self.assertIn("没跑完", read(box))


class Timeline(Case):
    def simulate(self, lag, days, late=0, sets=(20, 4)):
        """Daily backups; one file deleted right after its first upload. Returns its age when really gone."""
        self.set_rules(expire=sets[0], keep=sets[1])
        self.fake.expire, self.fake.keep, self.fake.lag = sets[0], sets[1], lag
        self.fake.time += late
        gone = self.write("projects/1/gone", b"gone")
        self.write("projects/1/kept", b"kept")
        start, result = self.fake.time, None
        self.promised = []
        for day in range(days):
            if day == 1:
                os.unlink(gone)
            self.write("projects/1/daily", b"day %d" % day)
            self.backup(expire_days=sets[0], keep_days=sets[1])
            self.promised.append(self.last.id)
            for _ in range(48):
                self.fake.time += 1800
                self.fake.run_lifecycle()
                if result is None and self.blob(b"gone") not in self.fake.objects:
                    result = (self.fake.time - start) / DAY
        return result

    def test_forty_days(self):
        age = self.simulate(lag=1.0, days=40)
        self.assertLess(age, 28)
        self.assertEqual(self.verify()[0], [])
        for back in (1, 7, 15):  # index -15 is the backup made 14 days before the last one
            result, out = self.restore(self.promised[-back])
            self.assertEqual(result["missing"], [])
            self.assertEqual(read(out + "/cloud/data/projects/1/daily", "rb"), b"day %d" % (40 - back))
        self.assertLess(sum("/blobs/" in k for k in self.fake.objects), 30)

    def test_deleted_file_is_gone_in_time(self):
        """The reviewer's edge figures: finishing after 00:00 UTC (08:00 in Beijing) costs a whole extra day."""
        self.assertAlmostEqual(self.simulate(1.05, 32), 27.20, delta=0.03)

    def test_deleted_file_uploaded_after_eight(self):
        self.assertAlmostEqual(self.simulate(1.05, 32, late=4 * 3600), 28.05, delta=0.03)

    def test_deleted_file_with_the_other_set(self):
        # 1.97, not 2: at two full days each stage crosses one more midnight and the total jumps to 29.
        self.assertAlmostEqual(self.simulate(1.97, 32, late=4 * 3600, sets=(19, 4)), 27.98, delta=0.03)


class Lag(Case):
    def test_choice_has_a_day_of_margin(self):
        for worst, want in ((-0.5, (20, 4, 5)), (3, (20, 4, 5)), (3.01, (19, 4, 4)), (4, (19, 4, 4)), (4.01, None)):
            self.assertEqual(B.choose_retention(worst), want)

    def measure(self, hours, lag=0.5):
        conf = self.conf("lag", expire_days=1, keep_days=1)
        self.fake.expire, self.fake.keep, self.fake.lag = 1, 1, lag
        put, look = self.oss("backup"), self.oss("restore")
        midnight = self.fake.time // DAY * DAY + DAY
        self.fake.time = midnight
        for h in range(24 * 10):
            if h in hours:
                B.lag_put(conf, put, count=3)
            self.fake.run_lifecycle()
            seen = B.lag_observe(conf, look)
            self.fake.time += 3600
        return B.lag_report(seen)

    def test_measured(self):
        worst, pick, why = self.measure([0, 20, 44, 68, 92])  # hour 0 = just after 08:00 in Beijing
        self.assertEqual((pick, why), ((20, 4, 5), []))
        self.assertAlmostEqual(worst, 1.5, delta=0.6)

    def test_no_answer_without_a_batch_after_eight(self):
        _, pick, why = self.measure([20, 44, 68, 92, 116])
        self.assertIsNone(pick)
        self.assertIn("08:00", "".join(why))

    def test_no_answer_from_too_few_or_unfinished_batches(self):
        _, pick, why = self.measure([0, 20, 44, 68, 235])
        self.assertIsNone(pick)
        self.assertEqual(len(why), 2)


    def test_no_answer_when_renewing_did_not_protect(self):
        conf = self.conf("lag", expire_days=3, keep_days=1)
        put, look = self.oss("backup"), self.oss("restore")
        B.lag_put(conf, put, count=1)
        self.fake.time += DAY
        self.assertNotIn("lost", B.lag_observe(conf, look)["renewed"])
        self.fake.put("inc/lag-renewed/0", b"", marker=True)
        self.fake.time += 5 * DAY
        data = B.lag_observe(conf, look)
        self.assertIn("续期", "".join(B.lag_report(data)[2]))
        self.assertIn("续期", "".join(B.lag_report({"objects": data["objects"], "renewed": {}})[2]))


class Process(Case):
    """The real command line, in its own process, on the real clock."""

    def setUp(self):
        super().setUp()
        self.fake.time = time.time()
        for i in range(30):
            self.write("projects/1/%d" % i, os.urandom(3000))
        self.conf()

    def start(self, *args, **kw):
        env = {"PATH": os.environ["PATH"], "OSS_ACCESS_KEY_ID": "backup", "OSS_ACCESS_KEY_SECRET": "secret-backup", "LC_ALL": "C"}
        # -B: under test_disk_full, root would leave truncated caches in Python's own library.
        return subprocess.Popen([sys.executable, "-I", "-B", SCRIPT] + list(args) + ["--config", os.path.join(self.tmp, "conf-backup.json")],
                                env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **kw)

    def test_killed_half_way(self):
        def slow(who, m, k, q):
            time.sleep(0.02)
        self.fake.fault = slow
        p = self.start("backup")
        while len(self.fake.log) < 10:
            if p.poll() is not None:
                self.fail("stopped by itself: " + p.communicate()[0].decode())
            time.sleep(0.01)
        p.send_signal(signal.SIGKILL)
        p.communicate()
        self.assertEqual(self.snapshots(), [])
        sent = len(self.fake.objects)
        self.fake.fault = None
        self.fake.time = time.time()
        p = self.start("backup")
        out = p.communicate()[0].decode()
        self.assertEqual(p.returncode, 0, out)
        self.assertIn("完成", out)
        self.assertNotIn("secret-backup", out)
        self.assertLessEqual(sum(len(v) for v in self.fake.objects.values()), 30 + 1 + 3, "went on from %d" % sent)
        self.assertEqual(self.restore()[0]["missing"], [])

    def test_disk_full(self):
        """No file may grow past 4 KB, which is what a full disk does: first to the state, then to the manifest."""
        def limit():
            signal.signal(signal.SIGXFSZ, signal.SIG_IGN)
            resource.setrlimit(resource.RLIMIT_FSIZE, (4096, 4096))
        p = self.start("backup", preexec_fn=limit)
        out = p.communicate()[0].decode()
        self.assertEqual(p.returncode, 1, out)
        self.assertIn("失败：OperationalError", out)
        self.assertNotIn("Traceback", out)
        self.assertEqual(self.snapshots(), [])

        finish, old = B.Backup.finish, resource.getrlimit(resource.RLIMIT_FSIZE)
        def full(backup, work):
            resource.setrlimit(resource.RLIMIT_FSIZE, (4096, old[1]))
            try:
                finish(backup, work)
            finally:
                resource.setrlimit(resource.RLIMIT_FSIZE, old)
        self.addCleanup(signal.signal, signal.SIGXFSZ, signal.signal(signal.SIGXFSZ, signal.SIG_IGN))
        B.Backup.finish = full
        self.addCleanup(setattr, B.Backup, "finish", finish)
        with self.assertRaises(OSError) as e:
            self.backup()
        self.assertEqual(e.exception.errno, errno.EFBIG)
        self.assertEqual(len(self.fake.objects), 30)
        self.assertEqual(self.snapshots(), [])

    def test_rules_command(self):
        for keep, code in ((4, 0), (7, 1)):
            self.set_rules(keep=keep)
            p = self.start("rules", "--xml", self.rules_file)
            out = p.communicate()[0].decode()
            self.assertEqual(p.returncode, code, out)


@unittest.skipUnless(os.environ.get("AWD_BACKUP_TEST_LARGE"), "AWD_BACKUP_TEST_LARGE not set")
class Large(Case):
    def test_over_5_gb(self):
        path = os.path.join(self.data, "projects", "big.bin")
        size = 5 * 1024 ** 3 + 12345
        with open(path, "wb") as f:
            f.truncate(size)
            f.seek(size - 5)
            f.write(b"\0\0\0\0\0")
        self.backup()
        self.assertEqual([v[-1]["size"] for k, v in self.fake.objects.items() if "/blobs/" in k], [size])
        result, out = self.restore()
        self.assertEqual(result["missing"], [])
        self.assertEqual(os.path.getsize(out + "/cloud/data/projects/big.bin"), size)


@unittest.skipUnless(os.environ.get("AWD_BACKUP_TEST_PG"), "AWD_BACKUP_TEST_PG not set")
class Databases(Case):
    def test_export_and_restore(self):
        def psql(sql, db="postgres", user="postgres"):
            return subprocess.run(["psql", "-U", user, "-AtX", "-v", "ON_ERROR_STOP=1", "-d", db], input=sql.encode(),
                                  check=True, stdout=subprocess.PIPE).stdout.decode().strip()
        no_roles = 'drop role if exists inc_owner, inc_reader, "inc App", inc_set, inc_public, inc_group, "inc\nBad";'
        self.addCleanup(psql, no_roles)
        psql("create database inc_src;")
        self.addCleanup(psql, "drop database if exists inc_src;")
        # Another project on the same server. Its role is in a built-in role that is also granted something in our database.
        psql("create role inc_other_role login password 'theirs'; create database inc_other owner inc_other_role; "
             "grant pg_read_all_stats to inc_other_role;".replace("; ", ";\n"))  # one statement at a time
        self.addCleanup(psql, "drop database inc_other;\ndrop role inc_other_role;")
        # Ours: an owner that cannot log in, the login role that is only its member, a role with one grant, one that only
        # has a setting in the database, and a login role PostgreSQL has no record of there, known from PG_ROLES alone.
        roles = ("create role inc_owner;\ncreate role \"inc App\" login password 'ours' connection limit 9;\n"
                 "create role inc_reader login;\ncreate role inc_set;\ncreate role inc_public login;\n")
        psql(roles + 'grant inc_owner to "inc App";\nalter role "inc App" set statement_timeout = 90000;\n'
             "alter database inc_src owner to inc_owner;\n"
             "alter role inc_set in database inc_src set work_mem = '6MB';\n"
             "alter role postgres in database inc_src set work_mem = '5MB';")  # must not become a CREATE ROLE postgres
        hashes = psql("select rolpassword from pg_authid where rolpassword is not null and rolname like 'inc%';").split()
        self.assertEqual(len(hashes), 2)
        psql("create table t(a text); insert into t select 'line' || E'\\n' || g from generate_series(1, 57) g; create table e(a int); "
             "alter table t owner to inc_owner; grant select on e to inc_reader; grant select on e to pg_read_all_stats;", "inc_src")
        snaps = os.path.join(self.tmp, "sqlite")
        os.mkdir(snaps)
        db = sqlite3.connect(os.path.join(snaps, "awd-2026.db"))
        db.execute("create table u(a)")
        db.commit()
        db.close()
        env = {"PG_RUN": "", "PG_DATABASES": "inc_src", "PG_ROLES": " inc_public  inc_reader", "SQLITE_SNAPSHOT_DIR": snaps, "PGUSER": "postgres"}
        old = dict(os.environ)
        self.addCleanup(lambda: (os.environ.clear(), os.environ.update(old)))
        os.environ.update(env)
        self.backup(db_export=[os.path.join(HERE, "awd-inc-backup-db.sh")])
        _, out = self.restore()
        check = B.check_restored(out, self.r.manifest, self.tmp)
        self.assertEqual(check["bad"], [])
        with open(out + "/db/pg-roles.sql") as f:
            made = f.read()
        self.assertEqual([x.split(" WITH ")[0] for x in made.splitlines() if x.startswith("CREATE")],
                         ['CREATE ROLE "inc App"', "CREATE ROLE inc_owner", "CREATE ROLE inc_public", "CREATE ROLE inc_reader",
                          "CREATE ROLE inc_set"])
        self.assertIn("NOSUPERUSER INHERIT NOCREATEROLE NOCREATEDB LOGIN NOREPLICATION NOBYPASSRLS CONNECTION LIMIT 9;", made)
        self.assertIn("statement_timeout", made)
        # Nothing of the other project and no password hash in any exported file, packed or unpacked.
        for name in os.listdir(out + "/db"):
            path = os.path.join(out, "db", name)
            with open(path, "rb") as f:
                data = f.read()
            if name.endswith(".dump"):
                data += subprocess.run(["pg_restore", "-C", "-f", "-", path], check=True, stdout=subprocess.PIPE).stdout
            elif name.endswith(".gz"):
                data += gzip.decompress(data)
            for secret in ["inc_other"] + hashes:
                self.assertNotIn(secret.encode(), data, name)
        self.assertEqual(read(out + "/db/pg-inc_src.rows"), "public.e\t0\npublic.t\t57\n")
        self.assertEqual(sorted(f for f in os.listdir(out + "/db") if f.startswith("pg-")),
                         ["pg-inc_src.dump", "pg-inc_src.rows", "pg-roles.sql"])
        # As on a new server: neither the database nor its roles exist. Roles first, then the database, then log in.
        psql("drop database inc_src;\n" + no_roles)
        psql(made)
        subprocess.run(["pg_restore", "-U", "postgres", "--exit-on-error", "-C", "-d", "postgres", out + "/db/pg-inc_src.dump"], check=True)
        self.assertEqual(psql("select count(*) from t;", "inc_src", "inc App"), "57")
        self.assertEqual(psql("select count(*) from e;", "inc_src", "inc_reader"), "0")
        self.assertEqual(psql("select pg_get_userbyid(datdba) from pg_database where datname = 'inc_src';"), "inc_owner")
        self.assertEqual(psql("select setconfig from pg_db_role_setting where setrole = 'inc_set'::regrole;"), "{work_mem=6MB}")
        self.assertEqual(psql("select current_user;", "inc_src", "inc_public"), "inc_public")

        def export(**env):
            out = tempfile.mkdtemp(dir=self.tmp)
            run = subprocess.run([os.path.join(HERE, "awd-inc-backup-db.sh"), out], env=dict(os.environ, **env),
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            return run.returncode, run.stderr.decode(), sorted(os.listdir(out)), out

        def refused(why, **env):
            code, err, files, _ = export(**env)
            self.assertNotEqual(code, 0, env)
            self.assertIn(why, err)
            self.assertEqual([f for f in files if f != "pg-roles.sql"], [], env)  # stopped before the first database
        # A list that is missing, hides a name, or could be read as something other than names.
        for name in ("PG_DATABASES", "PG_ROLES"):
            for value in ("", "  "):
                refused(name + " is not set", **{name: value})
            for value in ("inc_src\ninc_other", "inc_src\tinc_other", "inc_src\n", "a/b", "../x", "dbname=inc_src", "inc'src", "incé"):
                refused(name + ": only letters", **{name: value})
        for value, found in (("no_such_database", "1 names, but this server has 0"), ("inc_src inc_src", "2 names, but this server has 1"),
                             ("inc_src no_such_database", "2 names, but this server has 1")):
            refused(found, PG_DATABASES=value)
        refused("no such role on this server: no_such_role", PG_ROLES="inc_public no_such_role")
        # A role of ours in a group that is not on the list: stop and name it; once the group is listed, it goes along.
        psql("create role inc_group;\ngrant pg_read_all_data to inc_group;\ngrant inc_group to inc_set;")
        refused("inc_set is in inc_group")
        code, err, _, out = export(PG_ROLES="inc_public inc_group")
        self.assertEqual(code, 0, err)
        made = read(out + "/pg-roles.sql")
        for line in ("CREATE ROLE inc_group WITH ", "GRANT inc_group TO inc_set;", "GRANT pg_read_all_data TO inc_group;"):
            self.assertIn(line, made)
        psql("drop role inc_group;\ngrant postgres to inc_set;")
        refused("inc_set is in postgres")
        refused("inc_set is in postgres", PG_ROLES="inc_public postgres")
        psql("revoke postgres from inc_set;\ncreate role \"inc\nBad\";\ngrant inc_owner to \"inc\nBad\";")
        refused(r'control character in a role name or in the name of its setting: "inc\nBad"')
        psql('drop role "inc\nBad";')
        self.assertEqual(export()[0], 0)
        # An old SQLite snapshot must fail the whole backup.
        os.utime(os.path.join(snaps, "awd-2026.db"), (1, 1))
        with self.assertRaisesRegex(B.BackupError, "数据库导出失败"):
            self.backup(db_export=[os.path.join(HERE, "awd-inc-backup-db.sh")])


if __name__ == "__main__":
    unittest.main(warnings="ignore")
