# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""python3 -I deploy/backup/offsite-verify/awd-offsite-verify_test.py

The real backup and the real `verify` against a local stand-in for OSS; nothing is sent. The last class reads the
heartbeat with the server's own health check, so the two halves cannot drift apart.
"""
import calendar
import contextlib
import fcntl
import importlib.util
import io
import json
import os
import plistlib
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
import urllib.request
from unittest import mock

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
TOOL = os.path.join(HERE, "..", "awd-inc-backup.py")
BEAT = "inc-verify/heartbeat"
FAKE = "secret-verify"  # made up; only the fake OSS on this machine takes it


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


V = load("offsite_verify", os.path.join(HERE, "awd-offsite-verify.py"))
B = load("inc_backup", TOOL)
F = load("fake_oss", os.path.join(HERE, "..", "fake_oss.py"))
H = load("health_check", os.path.join(HERE, "..", "..", "ops", "awd-health-check.py"))


def beijing(text):
    return calendar.timegm(time.strptime(text, "%Y-%m-%d %H:%M")) - 8 * 3600


class Case(unittest.TestCase):
    def setUp(self):
        self.tmp = os.path.realpath(tempfile.mkdtemp(prefix="awd-verify-test."))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.base = os.path.join(self.tmp, "job")
        os.mkdir(self.base, 0o700)
        shutil.copy(TOOL, os.path.join(self.base, "awd-inc-backup.py"))
        self.box, self.broken = os.path.join(self.tmp, "box"), os.path.join(self.tmp, "broken")
        sender = os.path.join(self.tmp, "send")
        self.write(sender, "#!%s\nimport json, os, sys\nif os.path.exists(%r): sys.exit(3)\n"
                   "with open(%r, 'a') as f: f.write(json.dumps([sys.argv[1], sys.stdin.buffer.read().decode(), "
                   "[k for k in os.environ if 'OSS' in k]]) + '\\n')\n" % (sys.executable, self.broken, self.box), 0o700)
        self.other = os.path.join(self.tmp, "other-job.log")
        self.write(self.other, "x")
        self.settings = {"sites": ["one"], "notify": [sender], "watch": []}
        self.fakes = {}
        self.site("one")
        self.clock = beijing("2027-01-10 08:31")
        p = mock.patch.object(V, "now", lambda: self.clock)
        p.start()
        self.addCleanup(p.stop)

    def write(self, path, text, mode=0o600):
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
        os.chmod(path, mode)

    def site(self, name):
        """A bucket with one good backup in it, and the folder of the check for it."""
        fake = F.FakeOSS(B)
        self.addCleanup(fake.close)
        fake.time = time.time()
        folder = os.path.join(self.base, name)
        os.mkdir(folder, 0o700)
        conf = {"endpoint": fake.endpoint, "region": fake.region, "bucket": fake.bucket, "prefix": "inc",
                "expire_days": 20, "keep_days": 4, "state_dir": os.path.join(folder, "state"), "heartbeat": BEAT}
        data = os.path.join(self.tmp, "src-" + name)
        os.mkdir(data)
        self.write(os.path.join(data, "a.txt"), "synthetic " + name)
        os.utime(os.path.join(data, "a.txt"), (1, 1))
        rules = os.path.join(self.tmp, "rules.xml")
        self.write(rules, fake.lifecycle_xml)
        path = os.path.join(self.tmp, "backup-%s.json" % name)
        self.write(path, json.dumps(dict(conf, state_dir=os.path.join(self.tmp, "b-" + name), rules_file=rules, sources=[
            {"name": "s", "base": self.tmp, "members": ["src-" + name], "exclude": []}])))
        c = B.load_config(path)
        oss = B.OSS(c, {"OSS_ACCESS_KEY_ID": "backup", "OSS_ACCESS_KEY_SECRET": "secret-backup"})
        with contextlib.redirect_stdout(io.StringIO()):
            B.Backup(c, oss).run()
        oss.close()
        self.write(os.path.join(folder, "config.json"), json.dumps(conf))
        self.write(os.path.join(folder, "key.env"), "OSS_ACCESS_KEY_ID=verify\nOSS_ACCESS_KEY_SECRET=%s\n" % FAKE)
        self.fakes[name] = fake

    def tick(self, *argv):
        self.write(os.path.join(self.base, "settings.json"), json.dumps(self.settings))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.code = V.main(list(argv), self.base)
        self.out = out.getvalue()
        self.assertNotIn(FAKE, self.out)
        return self.out

    def sent(self):
        """Subjects and texts sent since the last call."""
        if not os.path.exists(self.box):
            return []
        with open(self.box) as f:
            rows = [json.loads(x) for x in f]
        os.remove(self.box)
        for subject, text, keys in rows:
            self.assertEqual(keys, [])
            for word in (FAKE, "blobs", "src-", "a.txt"):
                self.assertNotIn(word, subject + text)
        return [r[:2] for r in rows]

    def beats(self, name="one"):
        return len(self.fakes[name].objects.get(BEAT, []))

    def checks(self, name="one"):
        return sum(1 for who, m, key, q, st in self.fakes[name].log if who == "verify" and "lifecycle" in q)

    def lose_a_blob(self, name="one"):
        objects = self.fakes[name].objects
        del objects[next(k for k in objects if "/blobs/" in k)]

    def later(self, days=0, minutes=15):
        self.clock += days * 86400 + minutes * 60


class Daily(Case):
    def test_good_day_is_silent_checked_once_and_reported_to_the_bucket(self):
        self.clock = beijing("2027-01-10 08:29")
        self.tick()
        self.assertEqual((self.code, self.checks(), self.beats()), (0, 0, 0))
        self.later(minutes=1)
        self.tick()
        self.assertEqual((self.code, self.checks(), self.beats()), (0, 1, 1), self.out)
        self.later(minutes=60)
        self.tick()
        self.assertEqual((self.checks(), self.beats(), self.sent()), (1, 1, []))
        self.later(days=1)
        self.tick()
        self.assertEqual((self.checks(), self.beats(), self.sent()), (2, 2, []))

    def test_alerts_every_day_until_recovered(self):
        saved = dict(self.fakes["one"].objects)
        self.lose_a_blob()
        self.tick()
        (subject, text), = self.sent()
        self.assertRegex(subject, r"one：告警 \d+ 项$")
        self.assertIn("verify.log", text)
        self.assertEqual(self.beats(), 1)  # the check itself did its job
        self.later()
        self.tick()
        self.assertEqual(self.sent(), [])
        self.later(days=1)
        self.tick()
        self.assertEqual(len(self.sent()), 1)
        self.fakes["one"].objects.update(saved)
        self.later(days=1)
        self.tick()
        self.assertIn("已恢复正常", self.sent()[0][0])
        self.later(days=1)
        self.tick()
        self.assertEqual(self.sent(), [])

    def test_replaced_content_is_marked_highest(self):
        self.tick()
        objects = self.fakes["one"].objects
        self.fakes["one"].put(next(k for k in objects if "/blobs/" in k), b"other content")
        self.later(days=1)
        self.tick()
        self.assertIn("含最高级", self.sent()[0][0])

    def test_unfinished_check_is_retried_alerted_once_and_gives_no_heartbeat(self):
        self.fakes["one"].fault = lambda who, *a: 403
        for expected in (0, 0, 1, 0):
            self.tick()
            self.assertEqual(len(self.sent()), expected)
            self.later()
        self.assertEqual(self.fakes["one"].objects.get(BEAT), None)
        self.fakes["one"].fault = None
        self.tick()
        self.assertIn("已恢复正常", self.sent()[0][0])
        self.assertEqual(self.beats(), 1)

    def test_exit_code_1_without_a_result_is_not_a_result(self):
        """A crash and a bad configuration also exit with 1; an empty success is no success either."""
        for body in ("import sys; sys.exit(1)", "raise RuntimeError('x')", "pass",
                     "print('[正常] 备份核对 other')", "import sys; print('[正常] 备份核对 inc'); sys.exit(1)",
                     "print('[告警 2 项] 备份核对 inc')"):
            self.write(os.path.join(self.base, "awd-inc-backup.py"), body)
            self.assertIn("did not finish", self.tick(), body)

    def test_one_broken_site_does_not_stop_the_other(self):
        self.site("two")
        self.settings["sites"] = ["one", "two"]
        os.chmod(os.path.join(self.base, "one", "key.env"), 0o644)
        self.tick()
        self.assertIn("one: check did not finish", self.out)
        self.assertEqual((self.checks("one"), self.checks("two"), self.beats("two")), (0, 1, 1))

    def test_dangerous_settings_are_refused(self):
        path = os.path.join(self.base, "one", "config.json")
        with open(path) as f:
            conf = json.load(f)
        for bad in ({"notify": ["mail"]}, {"heartbeat": "inc/heartbeat"}, {"heartbeat": ""}, {"heartbeat": "/inc/heartbeat"},
                    {"heartbeat": "/inc-verify/heartbeat"}, {"heartbeat": "inc-verify/../inc/heartbeat"}):
            self.write(path, json.dumps(dict(conf, **bad)))
            self.assertIn("did not finish", self.tick(), bad)
        self.assertEqual(self.checks(), 0)

    def test_settings_others_can_change_are_refused(self):
        config, settings = os.path.join(self.base, "one", "config.json"), os.path.join(self.base, "settings.json")
        for mode in (0o620, 0o602):
            os.chmod(config, mode)
            self.assertIn("did not finish", self.tick())
            os.chmod(settings, mode)
            with self.assertRaisesRegex(ValueError, "settings.json"):
                V.main([], self.base)
        self.assertEqual((self.checks(), self.beats()), (0, 0))

    def test_second_start_while_running_does_nothing(self):
        with open(os.path.join(self.base, ".lock"), "w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertIn("still running", self.tick())
        self.assertEqual((self.code, self.checks()), (0, 0))
        self.tick()
        self.assertEqual(self.checks(), 1)

    def test_log_is_set_aside_when_it_gets_large(self):
        log = os.path.join(self.base, "one", "verify.log")
        for size, moved in ((V.LOG_LIMIT, False), (V.LOG_LIMIT + 1, True)):
            with open(log, "wb") as f:
                f.truncate(size)
            self.tick()
            self.assertEqual(os.path.exists(log + ".1"), moved)
            self.later(days=1)
        self.assertEqual(os.path.getsize(log + ".1"), V.LOG_LIMIT + 1)
        self.assertLess(os.path.getsize(log), 10000)
        self.assertEqual(self.checks(), 2)


class Messages(Case):
    def test_heartbeat_waits_until_messages_are_out(self):
        self.lose_a_blob()
        self.write(self.broken, "")
        self.tick()
        self.assertEqual((self.code, self.beats()), (1, 0))
        self.later()
        self.tick()
        self.assertEqual((self.checks(), self.beats()), (1, 0))  # not checked again, still no heartbeat
        os.remove(self.broken)
        self.later()
        self.tick()
        self.assertEqual((self.code, len(self.sent()), self.beats()), (0, 1, 1))

    def test_heartbeat_is_retried_and_never_written_for_an_older_check(self):
        self.fakes["one"].fault = lambda who, m, *a: 403 if m == "PUT" else None
        self.tick()
        self.assertEqual((self.code, self.beats()), (1, 0))
        self.fakes["one"].fault = lambda who, m, *a: 403  # the next day nothing works
        self.later(days=1)
        self.tick()
        self.fakes["one"].fault = lambda who, m, *a: None if m == "PUT" else 403
        self.later()
        self.tick()
        self.assertEqual(self.beats(), 0)

    def test_heartbeat_refused_at_one_site_is_still_written_at_the_next(self):
        self.site("two")
        self.settings["sites"] = ["one", "two"]
        self.fakes["one"].fault = lambda who, m, *a: 403 if m == "PUT" else None
        self.tick()
        self.assertEqual((self.code, self.beats("one"), self.beats("two")), (1, 0, 1))

    def test_heartbeat_address_is_checked_again_before_writing(self):
        self.lose_a_blob()
        self.write(self.broken, "")
        self.tick()  # checked, but the message is stuck; then someone edits the configuration
        os.remove(self.broken)
        path = os.path.join(self.base, "one", "config.json")
        with open(path) as f:
            conf = json.load(f)
        self.write(path, json.dumps(dict(conf, heartbeat="inc/heartbeat")))
        self.tick()
        self.assertIn("heartbeat not written: ValueError", self.out)

    def test_test_message(self):
        self.tick("--test")
        self.assertEqual((self.code, self.checks()), (0, 0))
        self.assertIn("测试消息", self.sent()[0][0])
        self.write(self.broken, "")
        self.tick("--test")
        self.assertEqual(self.code, 1)

    def test_unknown_argument_and_open_folder_do_nothing(self):
        self.tick("--help")
        self.assertEqual((self.code, self.checks()), (2, 0))
        os.chmod(self.base, 0o755)
        self.tick()
        self.assertEqual((self.code, self.checks()), (2, 0))

    def test_damaged_state_only_repeats_the_check(self):
        self.tick()
        self.write(os.path.join(self.base, "state.json"), "{")
        self.tick()
        self.assertEqual((self.code, self.checks()), (0, 2))


class Watching(Case):
    def test_another_job_that_stopped_is_reported_once_a_day(self):
        self.settings["watch"] = [{"name": "other", "file": self.other, "max_age_hours": 26}]
        os.utime(self.other, (self.clock - 25 * 3600,) * 2)
        self.tick()
        self.assertEqual(self.sent(), [])
        self.later(minutes=90)
        self.tick()
        self.assertEqual(self.sent(), [])  # the first time may be just after a long power cut
        self.later()
        self.tick()
        self.assertIn("other 没有按时运行", self.sent()[0][0])
        self.later()
        self.tick()
        self.assertEqual(self.sent(), [])
        self.later(days=1)
        self.tick()
        self.assertEqual(len(self.sent()), 1)
        os.utime(self.other, (self.clock,) * 2)
        self.tick()
        self.assertIn("other 已恢复运行", self.sent()[0][0])
        os.remove(self.other)
        self.tick()
        self.tick()
        self.assertEqual(len(self.sent()), 1)


class Plist(unittest.TestCase):
    def test_paths_and_modes(self):
        with open(os.path.join(HERE, "com.aiworkdeck.offsite-verify.plist"), "rb") as f:
            p = plistlib.load(f)
        self.assertEqual((p["StartInterval"], p["Umask"]), (900, 0o077))
        for path in (p["ProgramArguments"][-1], p["StandardOutPath"], p["StandardErrorPath"], p["WorkingDirectory"]):
            self.assertTrue(path.startswith("__DIR__"))


class ServerSide(Case):
    """The health check on the server reads what this job wrote, with its real request."""

    def look(self, hours=0, who="heartbeat", key=BEAT, **env):
        fake, real, now = self.fakes["one"], urllib.request.urlopen, time.time() + hours * 3600
        fake.time = now

        def to_the_fake(req, timeout):
            self.assertTrue(req.full_url.startswith("https://synthetic-test.oss-cn-test-internal.aliyuncs.com/"))
            return real(urllib.request.Request(fake.endpoint + "/" + req.full_url.split("/", 3)[3],
                                               headers=dict(req.header_items())), timeout=timeout)
        env.update(AWD_HC_HEARTBEAT_KEY_ID=who, AWD_HC_HEARTBEAT_KEY_SECRET="secret-" + who)
        with mock.patch.dict(H.ENV, env), mock.patch.object(urllib.request, "urlopen", to_the_fake):
            settings, (label, kind, ok, detail) = H.check_heartbeats(
                ["备份站外核对=https://synthetic-test.oss-cn-test-internal.aliyuncs.com/" + key], now)
        self.assertTrue(settings[2])
        self.assertEqual((label, kind), ("备份站外核对", "heartbeat"))
        return ok, detail

    def test_fresh_old_missing_and_refused(self):
        self.assertEqual(self.look(), (False, "cannot read: HTTP 404"))
        self.tick()
        self.assertEqual(self.look(), (True, "last run 0.0h ago"))
        self.assertTrue(self.look(hours=25.9)[0])
        self.assertEqual(self.look(hours=26.1), (False, "last run 26.1h ago"))
        self.assertFalse(self.look(hours=2.1, AWD_HC_HEARTBEAT_HOURS="2")[0])
        self.assertTrue(self.look(hours=47.9, AWD_HC_HEARTBEAT_HOURS="48")[0])
        self.assertEqual(self.look(who="backup"), (False, "cannot read: HTTP 403"))
        self.assertEqual(self.look(key="inc/snapshots/x/DONE"), (False, "cannot read: HTTP 403"))

    def test_the_server_cannot_report_for_the_check(self):
        """Whoever takes over the server has its backup key; that key must not be able to say "checked"."""
        with open(os.path.join(self.tmp, "backup-one.json")) as f:
            conf = json.load(f)
        for who in ("backup", "heartbeat"):
            oss = B.OSS(conf, {"OSS_ACCESS_KEY_ID": who, "OSS_ACCESS_KEY_SECRET": "secret-" + who})
            self.addCleanup(oss.close)
            with self.assertRaisesRegex(B.OSSError, "403"):
                oss.put_bytes(BEAT, b"x")
        self.assertEqual(self.look(), (False, "cannot read: HTTP 404"))


if __name__ == "__main__":
    unittest.main(warnings="ignore")
