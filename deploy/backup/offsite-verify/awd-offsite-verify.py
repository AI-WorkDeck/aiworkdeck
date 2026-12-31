#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Runs the daily off-site check of the server backups and says so in the bucket. Stdlib only, Python 3.8+.

launchd starts it every 15 minutes. From 08:30 Beijing time it runs `awd-inc-backup.py verify` once a day for each
site, queues a message if something is wrong, and when every message is out it writes one small object into that
site's bucket. The server watches the age of that object (deploy/ops/awd-health-check.py): no fresh object means this
machine is off, this job stopped, or its messages do not get through.

It also watches files that other daily jobs on this machine write, so that a job that stopped is noticed.

Messages carry no output of the check: names in it may belong to customers. See README.md.
"""
import datetime
import fcntl
import importlib.util
import json
import os
import re
import stat
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.realpath(__file__))
TOOL = "awd-inc-backup.py"
START = "08:30"          # Beijing
FAILS_BEFORE_ALERT = 3   # a check that did not finish is tried again every 15 minutes
CHECK_TIMEOUT = 2 * 3600
SEND_TIMEOUT = 60
LOG_LIMIT = 5 << 20
BEIJING = datetime.timezone(datetime.timedelta(hours=8))
SITE = re.compile(r"[a-z0-9-]+\Z")


def now():
    return time.time()


def beijing(ts):
    return datetime.datetime.fromtimestamp(ts, BEIJING)


def private_json(path):
    with open(path, encoding="utf-8") as f:
        if os.fstat(f.fileno()).st_mode & 0o022:
            raise ValueError("%s 别人能改，不使用" % os.path.basename(path))
        return json.load(f)


def read_key(path):
    st = os.lstat(path)
    if not stat.S_ISREG(st.st_mode) or st.st_uid != os.getuid() or st.st_mode & 0o077:
        raise ValueError("key.env 必须是自己的普通文件，权限 600")
    with open(path, encoding="utf-8") as f:
        pairs = dict(line.strip().split("=", 1) for line in f if "=" in line and not line.startswith("#"))
    return {k: pairs[k].strip() for k in ("OSS_ACCESS_KEY_ID", "OSS_ACCESS_KEY_SECRET")}


def load_tool(base):
    sys.dont_write_bytecode = True
    spec = importlib.util.spec_from_file_location("inc_backup", os.path.join(base, TOOL))
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


class Job:
    def __init__(self, base):
        self.base = base
        self.settings = private_json(os.path.join(base, "settings.json"))
        self.sites = self.settings["sites"]
        if not all(SITE.match(s) for s in self.sites):
            raise ValueError("站点名只能用小写字母、数字和横杠")
        self.state_path = os.path.join(base, "state.json")
        try:
            with open(self.state_path, encoding="utf-8") as f:
                self.state = json.load(f)
        except (OSError, ValueError):  # nothing to repair: the worst case is that today's check runs again
            self.state = {}
        for k, empty in (("sites", {}), ("watch", {}), ("queue", [])):
            self.state.setdefault(k, empty)

    def save(self):
        tmp = self.state_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(self.state, f, ensure_ascii=False)
        os.replace(tmp, self.state_path)

    # -- messages

    def say(self, subject, *lines):
        text = "\n".join(lines + ("时间：%s（北京）" % beijing(now()).strftime("%Y-%m-%d %H:%M"),))
        self.state["queue"].append(["[备份站外核对] " + subject, text])
        self.save()

    def send(self):
        """Oldest first; stops at the first failure and tries again at the next start. True if nothing is left."""
        while self.state["queue"]:
            subject, text = self.state["queue"][0]
            try:
                p = subprocess.run(self.settings["notify"] + [subject], input=text.encode("utf-8"),
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=SEND_TIMEOUT)
                problem = p.returncode and "exit code %d" % p.returncode
            except (OSError, subprocess.SubprocessError) as e:
                problem = type(e).__name__
            if problem:
                print("message not sent: %s; %d waiting" % (problem, len(self.state["queue"])))
                return False
            print("message sent: " + subject)
            del self.state["queue"][0]
            self.save()
        return True

    # -- the daily check

    def config(self, site):
        """(path, content) of a site's configuration, checked before every use."""
        path = os.path.join(self.base, site, "config.json")
        conf = private_json(path)
        if conf.get("notify"):
            raise ValueError("config.json 里不能有 notify：它会把核对原文发出去")
        beat = conf["heartbeat"]
        if not beat or beat.startswith("/") or ".." in beat:
            raise ValueError("heartbeat 不能为空，不能以 / 开头，不能带 ..")
        if beat.startswith(conf["prefix"].strip("/") + "/"):
            raise ValueError("heartbeat 不能放在备份目录里")
        return path, conf

    def check(self, site):
        """(number of alerts, highest level among them). Raises if the check did not finish."""
        folder = os.path.join(self.base, site)
        config, conf = self.config(site)
        env = {"PATH": "/usr/bin:/bin", "HOME": os.path.expanduser("~")}
        env.update(read_key(os.path.join(folder, "key.env")))
        cmd = [sys.executable, "-I", "-X", "utf8", os.path.join(self.base, TOOL), "verify", "--config", config,
               "--overdue-out", os.path.join(folder, "overdue.tsv")]
        path = os.path.join(folder, "verify.log")
        if os.path.exists(path) and os.path.getsize(path) > LOG_LIMIT:
            os.replace(path, path + ".1")
        with open(path, "a+b") as log:
            log.write(("\n== %s\n" % beijing(now()).isoformat(timespec="seconds")).encode())
            log.flush()
            start = log.seek(0, 2)
            code = subprocess.run(cmd, env=env, stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                                  timeout=CHECK_TIMEOUT).returncode
            log.seek(start)
            out = log.read().decode("utf-8", "replace")
        # The exit code alone is not enough: 1 is also what a crash or a bad configuration returns.
        m = re.search(r"^\[(正常|告警 (\d+) 项)\] 备份核对 %s$" % re.escape(conf["prefix"].strip("/")), out, re.M)
        count = int(m.group(2) or 0) if m else None
        if count is None or code != (1 if count else 0):
            raise ValueError("退出码 %d，没有完整结果" % code)
        return count, "【最高级】" in out

    def daily(self, site, today):
        st = self.state["sites"].setdefault(site, {})
        if st.get("done") == today:
            return
        if st.get("day") != today:
            st.update(day=today, fails=0)
        look = "看详情（在核对机上）：less '%s'" % os.path.join(self.base, site, "verify.log")
        try:
            count, top = self.check(site)
        except Exception as e:  # one broken site must not keep the other from being checked
            st["fails"] += 1
            # KeyError and the like carry no value from key.env, and the log stays on this machine
            print("%s: check did not finish (%d today): %s: %s" % (site, st["fails"], type(e).__name__, e))
            if st["fails"] == FAILS_BEFORE_ALERT:
                st["bad"] = True
                self.say("%s：今天的核对没跑完" % site, "已试 %d 次，之后每 15 分钟再试。" % st["fails"], look)
            self.save()
            return
        print("%s: checked, %d alerts" % (site, count))
        st["done"], st["beat"] = today, False
        was_bad, st["bad"] = st.get("bad"), bool(count)
        if count:
            self.say("%s：告警 %d 项%s" % (site, count, "，含最高级" if top else ""), look)
        elif was_bad:
            self.say("%s：已恢复正常" % site)
        self.save()

    def heartbeat(self, site, today):
        st = self.state["sites"].get(site, {})
        if st.get("done") != today or st.get("beat"):
            return True
        oss = None
        try:
            tool = load_tool(self.base)
            conf = self.config(site)[1]
            oss = tool.OSS(conf, read_key(os.path.join(self.base, site, "key.env")))
            oss.put_bytes(conf["heartbeat"], (tool.iso(now()) + "\n").encode())
        except Exception as e:  # tried again at the next start; the server reports it if it stays this way
            print("%s: heartbeat not written: %s: %s" % (site, type(e).__name__, e))
            return False
        finally:
            if oss:
                oss.close()
        print("%s: heartbeat written" % site)
        st["beat"] = True
        self.save()
        return True

    # -- other jobs on this machine

    def watch(self, today):
        for w in self.settings.get("watch", []):
            st = self.state["watch"].setdefault(w["name"], {"late": 0})
            try:
                late = now() - os.stat(os.path.expanduser(w["file"])).st_mtime > w["max_age_hours"] * 3600
            except OSError:
                late = True
            if late:
                st["late"] += 1
                # The second time in a row: right after a long power cut the other job needs its turn first.
                if st["late"] >= 2 and st.get("told") != today:
                    st["told"] = today
                    self.say("%s 没有按时运行" % w["name"], "它的记录文件超过 %s 小时没有更新。" % w["max_age_hours"])
            else:
                if st.get("told"):
                    self.say("%s 已恢复运行" % w["name"])
                st.update(late=0, told=None)
            self.save()

    def run(self):
        at = beijing(now())
        today = at.strftime("%Y-%m-%d")
        if at.strftime("%H:%M") >= START:
            for site in self.sites:
                self.daily(site, today)
        self.watch(today)
        # Only a machine whose messages get through counts as working.
        ok = self.send()
        return 0 if ok and all([self.heartbeat(s, today) for s in self.sites]) else 1


def main(argv, base=HERE):
    if argv not in ([], ["--test"]):
        print("usage: awd-offsite-verify.py [--test]")
        return 2
    os.umask(0o077)
    if os.stat(base).st_mode & 0o077:
        print("the folder must be private (chmod 700)")
        return 2
    with open(os.path.join(base, ".lock"), "w") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            print("still running")
            return 0
        job = Job(base)
        if argv:
            job.say("测试消息，不用处理")
            return 0 if job.send() else 1
        return job.run()


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
