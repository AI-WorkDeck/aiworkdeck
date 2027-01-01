# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""python3 -I deploy/backup/awd-inc-backup-alert_test.py   (stand-in for the mail and SMS sender, nothing is sent)

AWD_BACKUP_TEST_SYSTEMD=1 also installs the real units and makes the real backup fail under systemd.
It writes to /etc, /opt and /usr/local/sbin: throwaway machines only, as root.
"""
import contextlib
import hashlib
import importlib.util
import io
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import textwrap
import time
import unittest
from unittest import mock

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
NEW = os.path.join(HERE, "awd-inc-backup-alert.py")
OLD = os.path.join(HERE, "offsite-alert", "awd-offsite-backup-alert.py")
MARK = "other_project_db"  # stands for a database name in a backup log
SENDER = '''
import json
CONF = %(conf)r
def note(*a):
    with open(%(box)r, "a", encoding="utf-8") as f: f.write(json.dumps(a) + "\\n")
def send_mail(conf, subject, text):
    note("mail", conf["to"], subject, text); %(mail)s
def send_sms(conf, name, detail):
    note("sms", conf["to"], name, detail); %(sms)s
'''


class Case(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="awd-alert-test.")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.box = os.path.join(self.tmp, "box")
        self.probe = os.path.join(self.tmp, "site-probe.py")
        self.sender()

    def sender(self, mail="return True", sms="return True"):
        conf = os.path.join(self.tmp, "conf.json")
        self.write(conf, '{"to": "nobody"}')
        self.write(self.probe, SENDER % {"conf": conf, "box": self.box, "mail": mail, "sms": sms})

    def write(self, path, text, mode=0o644):
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
        os.chmod(path, mode)

    def sent(self):
        if not os.path.exists(self.box):
            return []
        with open(self.box, encoding="utf-8") as f:
            return [json.loads(line) for line in f]

    def check_message(self, exit_code):
        mail, sms = self.sent()
        self.assertEqual(mail[:2], ["mail", "nobody"])
        host = re.escape(socket.gethostname())
        self.assertRegex(mail[2], r"\A\[备份失败\] %s 增量备份未完成 \d\d-\d\d \d\d:\d\d\Z" % host)
        # The whole text, so that nothing can be added to it unnoticed.
        self.assertRegex(mail[3], r"\A主机：%s\n服务：awd-inc-backup\.service\n时间：\d{4}-\d\d-\d\d \d\d:\d\d:\d\d（北京时间）\n"
                                  r"退出码：%s\n查看：journalctl -u awd-inc-backup\.service\n\Z" % (host, re.escape(exit_code)))
        self.assertEqual(sms, ["sms", "nobody", "增量备份", ""])


class NewAlertTest(Case):
    def run_alert(self, *args, **kw):
        """(exit code, stdout, stderr); `systemctl` is a stand-in too."""
        tool = os.path.join(self.tmp, "systemctl")
        self.write(tool, "#!/bin/sh\n" + kw.get("systemctl", 'echo "$*" > "%s/asked"; echo Result=exit-code; echo ExecMainStatus=7'
                                                % self.tmp), 0o755)
        spec = importlib.util.spec_from_file_location("alert", NEW)
        m = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(m)
        self.assertEqual(m.SITE_PROBE, "/usr/local/sbin/site-probe.py")
        self.addCleanup(socket.setdefaulttimeout, socket.getdefaulttimeout())
        socket.setdefaulttimeout(None)
        m.SITE_PROBE = self.probe
        out, err = io.StringIO(), io.StringIO()
        with mock.patch.dict(os.environ, PATH=self.tmp + ":" + os.environ["PATH"]), \
                contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            rc = m.main(list(args))
        return rc, out.getvalue(), err.getvalue()

    def test_message(self):
        self.assertEqual(self.run_alert(), (0, "mail: sent, True\nsms: sent, True\n", ""))
        self.assertEqual(socket.getdefaulttimeout(), 30)  # a sender that hangs must end, so that the other one is tried
        self.check_message("7 (exit-code)")
        with open(os.path.join(self.tmp, "asked")) as f:
            self.assertEqual(f.read(), "show awd-inc-backup.service -p Result -p ExecMainStatus\n")

    def test_still_sent_when_the_exit_code_cannot_be_read(self):
        self.assertEqual(self.run_alert(systemctl="exit 1")[0], 0)
        self.check_message("unknown")

    def test_mail_error_is_shown_and_sms_still_goes_out(self):
        for how, shown in (("raise OSError('https://x/?Signature=abc')", "OSError"), ("return False", "False"),
                           ("return None", "None"), ("raise SystemExit(0)", "SystemExit"), ("return 'sms: 500'", "'sms: 500'"),
                           ("return (True, '')", "(True, '')"), ("return 1", "1"), ("return 200", "200")):
            with self.subTest(how):
                self.sender(mail=how)
                self.assertEqual(self.run_alert(), (1, "sms: sent, True\n", "mail: FAILED, %s\n" % shown))
                self.assertEqual([m[0] for m in self.sent()], ["mail", "sms"])
                os.remove(self.box)

    def test_sms_error_is_shown(self):
        self.sender(sms="raise ValueError()")
        self.assertEqual(self.run_alert(), (1, "mail: sent, True\n", "sms: FAILED, ValueError\n"))

    def test_test_mail(self):
        self.assertEqual(self.run_alert("--test")[0], 0)
        (mail,) = self.sent()
        self.assertIn("测试", mail[2])
        self.sender(mail="return False")
        self.assertEqual(self.run_alert("--test")[0], 1)

    def test_other_arguments_send_nothing(self):
        for args in (["--help"], ["--tes"], ["--test", "x"], [""], ["ssh.service"], ["awd-sqlite-snapshot.service", "x"]):
            with self.subTest(args):
                self.assertEqual(self.run_alert(*args), (2, "", "usage: awd-inc-backup-alert.py [--test | awd-inc-backup.service"
                                                                   " | awd-sqlite-snapshot.service]\n"))
                self.assertEqual(self.sent(), [])

    def test_other_unit(self):
        self.assertEqual(self.run_alert("awd-sqlite-snapshot.service")[0], 0)
        mail, sms = self.sent()
        self.assertIn(" 看板库快照未完成 ", mail[2])
        self.assertIn("服务：awd-sqlite-snapshot.service\n", mail[3])
        self.assertTrue(mail[3].endswith("journalctl -u awd-sqlite-snapshot.service\n"))
        self.assertEqual(sms[2], "看板库快照")
        with open(os.path.join(self.tmp, "asked")) as f:
            self.assertEqual(f.read(), "show awd-sqlite-snapshot.service -p Result -p ExecMainStatus\n")

    def test_backup_unit_starts_this_alert(self):
        def unit(name):
            with open(os.path.join(HERE, name), encoding="utf-8") as f:
                return f.read().splitlines()
        self.assertEqual([x for x in unit("awd-inc-backup.service") if x.startswith("OnFailure")], ["OnFailure=awd-inc-backup-alert.service"])
        self.assertIn("ExecStart=/usr/bin/python3 -I /opt/aiworkdeck/ops/awd-inc-backup-alert.py", unit("awd-inc-backup-alert.service"))


class OldAlertTest(Case):
    def test_no_log_in_the_mail(self):
        with open(OLD, encoding="utf-8") as f:
            code = f.read()
        self.assertEqual(code.count("/usr/local/sbin/site-probe.py"), 1)
        script = os.path.join(self.tmp, "old.py")
        self.write(script, code.replace("/usr/local/sbin/site-probe.py", self.probe))
        # Any program the script starts, such as `tail`, prints a database name here.
        for tool in ("tail", "cat", "journalctl"):
            self.write(os.path.join(self.tmp, tool), "#!/bin/sh\necho %s\n" % MARK, 0o755)
        env = dict(os.environ, PATH=self.tmp + ":" + os.environ["PATH"], PYTHONIOENCODING="utf-8")
        env.pop("AWD_ALERT_NO_SMS", None)
        subprocess.run([sys.executable, "-I", script], env=env, check=True, stdout=subprocess.PIPE)
        mail, sms = self.sent()
        host = socket.gethostname()
        self.assertEqual(mail[3], "awd-offsite-backup.service 在 %s 上失败，当天的 OSS 异地备份不完整。\n"
                                  "排查：journalctl -u awd-offsite-backup；手动重跑：systemctl start awd-offsite-backup\n" % host)
        self.assertEqual(sms[2:], ["异地备份", ""])
        with open(os.path.join(HERE, "offsite-alert", "README.md"), encoding="utf-8") as f:
            steps = f.read()
        self.assertIn(hashlib.sha256(code.encode()).hexdigest() + "  /root/awd-offsite-backup-alert.py.new", steps)  # exactly this file
        self.assertEqual(re.findall(r"install -m (\d+) -o root -g root ", steps), ["750", "750"])  # as it is on the servers
        self.assertIn("应为 750 root:root", steps)

    def test_trial_run_in_the_steps_sends_nothing(self):
        with open(os.path.join(HERE, "offsite-alert", "README.md"), encoding="utf-8") as f:
            ((flags, trial),) = re.findall(r"python3 (.*) - <<'PY'\n(.*?)\n *PY\n", f.read(), re.S)
        self.assertEqual(flags, "-I -B")  # without -B it leaves a cache folder in /usr/local/sbin
        with open(OLD, encoding="utf-8") as f:
            code = f.read()
        script = os.path.join(self.tmp, "old.py")
        self.write(script, code.replace("/usr/local/sbin/site-probe.py", self.probe))
        trial = textwrap.dedent(trial).replace("/usr/local/sbin/awd-offsite-backup-alert.py", script)

        def run():
            p = subprocess.run([sys.executable, *flags.split(), "-"], input=trial.encode(), stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                               env=dict(os.environ, LC_ALL="C"))
            return p.returncode, p.stdout.decode(), p.stderr.decode()
        rc, out, err = run()
        self.assertEqual((rc, err), (0, ""))
        self.assertIn("awd-offsite-backup.service 在 %s 上失败" % socket.gethostname(), out)
        self.assertIn("异地备份", out)
        self.assertNotIn("nobody", out)  # the settings
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "__pycache__")))
        self.assertEqual(self.sent(), [])
        self.write(self.probe, "CONF = %r\n" % os.path.join(self.tmp, "conf.json"))
        self.assertNotEqual(run()[0], 0)  # the sender lost its functions
        self.sender()
        self.write(os.path.join(self.tmp, "conf.json"), "{")
        self.assertNotEqual(run()[0], 0)  # the settings cannot be read
        self.assertEqual(self.sent(), [])


@unittest.skipUnless(os.environ.get("AWD_BACKUP_TEST_SYSTEMD"), "AWD_BACKUP_TEST_SYSTEMD=1 to run under systemd")
class SystemdTest(Case):
    """The real units and the real backup script; only the sender and the database export are stand-ins."""

    RULES = "<LifecycleConfiguration>" + "".join(
        "<Rule><ID>r%d</ID><Prefix>t-inc/</Prefix><Status>Enabled</Status>%s</Rule>" % r for r in enumerate((
            "<Expiration><Days>20</Days></Expiration>",
            "<NoncurrentVersionExpiration><NoncurrentDays>4</NoncurrentDays></NoncurrentVersionExpiration>",
            "<AbortMultipartUpload><Days>7</Days></AbortMultipartUpload>",
            "<Expiration><ExpiredObjectDeleteMarker>true</ExpiredObjectDeleteMarker></Expiration>"))) + "</LifecycleConfiguration>"

    def install(self, path, text, mode=0o644):
        self.assertFalse(os.path.exists(path), "%s exists: not a throwaway machine" % path)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        self.addCleanup(os.remove, path)
        self.write(path, text, mode)

    def journal(self, unit, since):
        subprocess.run(["journalctl", "--sync"], check=True)
        return subprocess.run(["journalctl", "-u", unit, "--since", "@%d" % since, "-o", "cat"], check=True,
                              stdout=subprocess.PIPE).stdout.decode()

    def fail_backup(self):
        """Runs the backup, which fails, and waits for the alert. Returns (alert result, backup journal, alert journal)."""
        since = int(time.time())
        subprocess.run(["systemctl", "reset-failed"], check=True)
        self.assertNotEqual(subprocess.run(["systemctl", "start", "awd-inc-backup.service"]).returncode, 0)
        for _ in range(100):
            out = subprocess.run(["systemctl", "show", "awd-inc-backup-alert.service", "-p", "ActiveState", "-p", "Result",
                                  "-p", "ExecMainExitTimestampMonotonic"], check=True, stdout=subprocess.PIPE).stdout.decode()
            v = dict(line.split("=", 1) for line in out.splitlines())
            if v["ActiveState"] in ("inactive", "failed") and v["ExecMainExitTimestampMonotonic"] != self.last:
                self.last = v["ExecMainExitTimestampMonotonic"]
                break
            time.sleep(0.2)
        else:
            self.fail("the alert did not run: %s" % out)
        return v["Result"], self.journal("awd-inc-backup", since), self.journal("awd-inc-backup-alert", since)

    def test_failed_backup(self):
        self.last = "0"
        for name in ("awd-inc-backup.py", "awd-inc-backup-alert.py", "awd-inc-backup.service", "awd-inc-backup-alert.service"):
            with open(os.path.join(HERE, name), encoding="utf-8") as f:
                self.install(("/etc/systemd/system/" if name.endswith(".service") else "/opt/aiworkdeck/ops/") + name, f.read())
        self.addCleanup(subprocess.run, ["systemctl", "daemon-reload"])
        export = os.path.join(self.tmp, "export.sh")
        self.write(export, "#!/bin/sh\necho pg_dump %s\nexit 9\n" % MARK, 0o755)
        os.mkdir(os.path.join(self.tmp, "state"), 0o700)
        rules = os.path.join(self.tmp, "rules.xml")
        self.write(rules, self.RULES)
        self.install("/etc/aiworkdeck/inc-backup.json", json.dumps({
            "endpoint": "https://127.0.0.1:9", "region": "r", "bucket": "b", "prefix": "t-inc", "expire_days": 20, "keep_days": 4,
            "state_dir": os.path.join(self.tmp, "state"), "rules_file": rules, "db_export": [export],
            "sources": [{"name": "x", "base": self.tmp, "members": ["state"]}]}))
        self.install("/etc/aiworkdeck/inc-backup.env", "OSS_ACCESS_KEY_ID=x\nOSS_ACCESS_KEY_SECRET=x\n", 0o600)
        with open(self.probe, encoding="utf-8") as f:
            self.install("/usr/local/sbin/site-probe.py", f.read())
        subprocess.run(["systemctl", "daemon-reload"], check=True)

        result, backup_log, alert_log = self.fail_backup()
        self.assertIn(MARK, backup_log)  # so there was something that could have leaked
        self.assertEqual(result, "success", alert_log)
        self.check_message("1 (exit-code)")
        self.assertNotIn(MARK, json.dumps(self.sent()))

        os.remove(self.box)
        self.sender(mail="raise OSError()", sms="return False")
        shutil.copyfile(self.probe, "/usr/local/sbin/site-probe.py")
        result, _, alert_log = self.fail_backup()
        self.assertEqual(result, "exit-code")
        self.assertIn("mail: FAILED, OSError\n", alert_log)
        self.assertIn("sms: FAILED, False\n", alert_log)


if __name__ == "__main__":
    unittest.main()
