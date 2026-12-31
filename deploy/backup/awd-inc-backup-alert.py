#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Tells us by mail and SMS that a unit failed: the one named as argument, awd-inc-backup.service if none is.
Started by OnFailure= of that unit.

The message leaves the machine: host, unit, time, exit code and the command to look with, nothing from any log.
The outcome of each channel goes to this unit's own journal; if one did not get through, the unit fails.
--test sends one mail that says it is a test, and no SMS.
"""
import datetime
import importlib.util
import json
import socket
import subprocess
import sys

UNITS = {"awd-inc-backup.service": "增量备份", "awd-sqlite-snapshot.service": "看板库快照"}  # names for the message
SITE_PROBE = "/usr/local/sbin/site-probe.py"  # installed on every server; its mail and SMS settings are used as they are


def exit_code(unit):
    """Such as "1 (exit-code)" or "15 (signal)"; "unknown" must not stop the alert."""
    try:
        out = subprocess.run(["systemctl", "show", unit, "-p", "Result", "-p", "ExecMainStatus"], stdout=subprocess.PIPE,
                             universal_newlines=True, timeout=20).stdout
        v = dict(line.split("=", 1) for line in out.splitlines() if "=" in line)
        return "%s (%s)" % (v["ExecMainStatus"], v["Result"])
    except (OSError, KeyError, subprocess.SubprocessError):
        return "unknown"


def attempt(channel, send, *args):
    try:
        result = send(*args)
        ok = result is True  # site-probe.py returns True or False; anything else is not a success we know
        detail = ascii(result)
    except (Exception, SystemExit) as e:  # the other channel still has to be tried
        ok, detail = False, type(e).__name__  # not str(e): a request URL in it may carry a signature
    print("%s: %s, %s" % (channel, "sent" if ok else "FAILED", detail), file=sys.stdout if ok else sys.stderr, flush=True)
    return ok


def main(argv):
    unit = argv[0] if argv and argv != ["--test"] else "awd-inc-backup.service"
    if len(argv) > 1 or unit not in UNITS:  # a typing error must not wake anybody
        print("usage: awd-inc-backup-alert.py [--test | %s]" % " | ".join(UNITS), file=sys.stderr)
        return 2
    socket.setdefaulttimeout(30)
    spec = importlib.util.spec_from_file_location("site_probe", SITE_PROBE)
    sp = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(sp)
    with open(sp.CONF, encoding="utf-8") as f:
        conf = json.load(f)
    host = socket.gethostname()
    if argv == ["--test"]:
        return 0 if attempt("mail", sp.send_mail, conf, "[备份告警测试] %s 增量备份" % host, "这是测试，备份本身没有出错。") else 1
    now = datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=8)))
    text = "主机：%s\n服务：%s\n时间：%s（北京时间）\n退出码：%s\n查看：journalctl -u %s\n" % (
        host, unit, now.strftime("%Y-%m-%d %H:%M:%S"), exit_code(unit), unit)
    # The SMS template has room for a short name and the time only.
    done = [attempt("mail", sp.send_mail, conf, "[备份失败] %s %s未完成 %s" % (host, UNITS[unit], now.strftime("%m-%d %H:%M")), text),
            attempt("sms", sp.send_sms, conf, UNITS[unit], "")]
    return 0 if all(done) else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
