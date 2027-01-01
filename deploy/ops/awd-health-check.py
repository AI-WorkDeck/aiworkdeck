#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Single-box health & threshold check for AI WorkDeck server instances.

Runs from awd-health-check.timer (every minute). Reads each instance's loopback
management port (application-ops.yml): /actuator/health and /actuator/prometheus,
plus local disk usage and, when configured, the website AI gateway's nginx access log,
and (opt-in) the age of a small object that a job on another machine writes into an OSS bucket
after each successful run, and (opt-in, once a day) whether the AI-PPT image models in AWD_HC_ZDR_MODELS still
have a zero-data-retention provider on OpenRouter. Alerts through the existing ops
channel (Aliyun SMS notification template SMS_512065498 "站点${name}于${time}探测失败",
the same one site-probe uses; optional Resend e-mail). Stdlib only.

Alert policy: a check alerts after N consecutive failures, then stays quiet until it
recovers (recovery is e-mailed + logged; the SMS template only says "failed") or until
AWD_HC_REPEAT_HOURS have passed. Whole-machine-down is NOT this script's job: the
cross-machine site-probe covers it by probing the public /api/health/ready.

Usage: awd-health-check.py [--dry-run] [--test]
  --dry-run  evaluate and print, never send, do not touch the state file
  --test     send one test alert through every configured channel and exit
See deploy/cloud/README.md (运维监控) for configuration.
"""
import base64
import datetime
import email.utils
import glob
import hashlib
import hmac
import json
import os
import re
import sys
import time
import urllib.parse
import urllib.request
import uuid

ENV = os.environ
UA = "awd-health-check/1"  # Resend's edge rejects Python's default User-Agent


def env_float(name, default):
    return float(ENV.get(name, default))


TARGETS = [t.split("=", 1) for t in ENV.get("AWD_HC_TARGETS", "addin=http://127.0.0.1:19696").split()]
DISK_PATHS = [d.split("=", 1) for d in ENV.get("AWD_HC_DISK_PATHS", "root=/").split()]
STATE_FILE = ENV.get("AWD_HC_STATE", os.path.join(ENV.get("STATE_DIRECTORY", "/var/lib/awd-health-check"), "state.json"))
RATIO_5XX = env_float("AWD_HC_5XX_RATIO", "0.05")
MIN_5XX = env_float("AWD_HC_5XX_MIN", "5")
HEAP_RATIO = env_float("AWD_HC_HEAP_RATIO", "0.90")
DISK_FREE_RATIO = env_float("AWD_HC_DISK_FREE_RATIO", "0.10")
DISK_FREE_MIN = env_float("AWD_HC_DISK_FREE_MIN_GB", "5") * 1024 ** 3
REPEAT_SECONDS = env_float("AWD_HC_REPEAT_HOURS", "6") * 3600
# Website AI gateway (dev-board#1783): label=nginx-access-log, one per site on this box. Empty = check off.
AI_SITES = [s.split("=", 1) for s in ENV.get("AWD_HC_AI_SITES", "").split()]
AI_PATHS = re.compile(ENV.get("AWD_HC_AI_PATHS", r"^/api/account/ai/v1/chat/completions$"))
AI_FAIL_STATUS = re.compile(ENV.get("AWD_HC_AI_FAIL_STATUS", r"^(5\d\d|429)$"))  # platform-side refusals; 4xx are per user
AI_WINDOW = env_float("AWD_HC_AI_WINDOW_MINUTES", "15") * 60
AI_MIN_FAILS = env_float("AWD_HC_AI_MIN_FAILS", "3")
AI_RECOVER = env_float("AWD_HC_AI_RECOVER_MINUTES", "180") * 60
ZDR_MODELS = ENV.get("AWD_HC_ZDR_MODELS", "").split()  # empty = check off, no outbound request
ZDR_URL = ENV.get("AWD_HC_ZDR_URL", "https://openrouter.ai/api/v1/endpoints/zdr")
ZDR_INTERVAL = 24 * 3600
# Jobs that run elsewhere, e.g. the daily off-site backup check: label=https://BUCKET.oss-REGION[-internal].aliyuncs.com/KEY.
# The label is the alert name; at most 20 characters, the SMS template cuts the rest. Empty = check off, no outbound request.
# Taken apart in check_heartbeats: a mistake in it must not stop the other checks.
HEARTBEATS = ENV.get("AWD_HC_HEARTBEATS", "").split()
HEARTBEAT_HOURS = 26
# consecutive failures before alerting (heap and pool waits are noisy by nature; the AI window debounces itself)
NEEDED = {"health": 2, "5xx": 2, "heap": 3, "dbpool": 3, "disk": 2, "ai": 1, "ailog": 2, "zdr": 1,
          "heartbeat": 30}  # hours matter here, not minutes: ride out a short OSS or network problem

SAMPLE = re.compile(r'^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{(.*)\})?\s+(\S+)')
LABEL = re.compile(r'(\w+)="((?:[^"\\]|\\.)*)"')


def fetch(url, timeout=10):
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:  # 503 from health still carries a body
        return e.code, e.read().decode("utf-8", "replace")


def parse_prometheus(text):
    out = []
    for line in text.splitlines():
        if not line or line[0] == "#":
            continue
        m = SAMPLE.match(line)
        if m:
            try:
                out.append((m.group(1), dict(LABEL.findall(m.group(3) or "")), float(m.group(4))))
            except ValueError:
                pass
    return out


def total(samples, name, pred=lambda labels: True):
    return sum(v for n, l, v in samples if n == name and pred(l) and v == v)  # v==v drops NaN


def check_target(name, base, prev):
    """Returns ([(check_key, kind, ok, detail)], counters_for_next_run, info)."""
    results, counters, info = [], None, {}
    try:
        status, body = fetch(base + "/actuator/health")
        doc = json.loads(body)
        down = [k for k, c in (doc.get("components") or {}).items() if c.get("status") != "UP"]
        ok = status == 200 and doc.get("status") == "UP"
        results.append((name + "-health", "health", ok, "" if ok else f"{doc.get('status')} {','.join(down)}"))
    except Exception as e:  # unreachable / not JSON: the process is down or wedged
        results.append((name + "-health", "health", False, f"unreachable: {e.__class__.__name__}"))
        return results, None, info
    try:
        _, text = fetch(base + "/actuator/prometheus")
        s = parse_prometheus(text)
    except Exception as e:
        results.append((name + "-metrics", "health", False, f"metrics: {e.__class__.__name__}"))
        return results, None, info

    app = lambda l: not l.get("uri", "").startswith("/actuator")
    req = total(s, "http_server_requests_seconds_count", app)
    err = total(s, "http_server_requests_seconds_count", lambda l: app(l) and l.get("status", "").startswith("5"))
    counters = {"req": req, "err": err}
    if prev and req >= prev["req"] and err >= prev["err"]:  # counters reset on restart: skip one round
        d_req, d_err = req - prev["req"], err - prev["err"]
        ok = not (d_err >= MIN_5XX and d_req > 0 and d_err / d_req >= RATIO_5XX)
        results.append((name + "-5xx", "5xx", ok, f"{int(d_err)}/{int(d_req)} 5xx since last run"))

    used = total(s, "jvm_memory_used_bytes", lambda l: l.get("area") == "heap")
    cap = sum(v for n, l, v in s if n == "jvm_memory_max_bytes" and l.get("area") == "heap" and v > 0)
    if cap:
        results.append((name + "-heap", "heap", used / cap < HEAP_RATIO, f"heap {used / cap:.0%} of {cap / 2 ** 20:.0f}MB"))

    pending = total(s, "hikaricp_connections_pending")
    active = total(s, "hikaricp_connections_active")
    pool_max = total(s, "hikaricp_connections_max")
    results.append((name + "-dbpool", "dbpool", pending < 1, f"pool active {active:.0f}/{pool_max:.0f}, waiting {pending:.0f}"))

    info = {
        "sse": total(s, "awd_sse_connections"),
        "agent_runs": total(s, "awd_agent_runs_active"),
        "threads": total(s, "jvm_threads_live_threads"),
        "db_active": active,
    }
    return results, counters, info


def check_disk(label, path):
    st = os.statvfs(path)
    free, size = st.f_bavail * st.f_frsize, st.f_blocks * st.f_frsize
    ok = free >= DISK_FREE_MIN and (size == 0 or free / size >= DISK_FREE_RATIO)
    return label + "-disk", "disk", ok, f"{path} free {free / 1024 ** 3:.1f}GB ({free / max(size, 1):.0%})"


# nginx "combined": ... [24/Dec/2026:18:40:54 +0800] "POST /path?q HTTP/1.1" 200 ...
ACCESS = re.compile(r'\[(\d\d)/(\w{3})/(\d{4}):(\d\d):(\d\d):(\d\d) ([+-])(\d\d)(\d\d)\] "(\S+) ([^" ?]+)[^"]*" (\d{3}) ')
MONTHS = {m: i + 1 for i, m in enumerate("Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split())}


def access_lines(path, since):
    """(epoch, path, status) for log lines at or after `since`, reading the file backwards from its end."""
    out = []
    with open(path, "rb") as f:
        pos, carry = f.seek(0, 2), b""
        while pos > 0:
            step = min(pos, 1 << 18)
            pos -= step
            f.seek(pos)
            lines = (f.read(step) + carry).split(b"\n")
            carry = lines.pop(0) if pos > 0 else b""  # possibly cut mid-line; finished on the next block
            older = False
            for line in reversed(lines):
                m = ACCESS.search(line.decode("utf-8", "replace"))
                if not m:
                    continue
                d, mon, y, hh, mm, ss, sign, oh, om, _method, url, status = m.groups()
                offset = (int(oh) * 3600 + int(om) * 60) * (1 if sign == "+" else -1)
                ts = datetime.datetime(int(y), MONTHS.get(mon, 1), int(d), int(hh), int(mm), int(ss),
                                       tzinfo=datetime.timezone(datetime.timedelta(seconds=offset))).timestamp()
                if ts < since:
                    older = True  # finish this block, then stop: the log is written in time order
                else:
                    out.append((ts, url, status))
            if older:
                break
    return out


def check_ai_site(label, log, alerted, now):
    """Requests reach the AI gateway but none succeed: >= AI_MIN_FAILS refusals and no 2xx in AI_WINDOW.
    Once alerted it stays failed until a 2xx appears or AI_RECOVER passes with no refusal: users who are
    refused tend to give up and retry an hour later, and that must not read as a recovery (11-17 replay)."""
    key, since = label + "-ai", now - (max(AI_WINDOW, AI_RECOVER) if alerted else AI_WINDOW)
    # the day's rotated file (logrotate dateext/delaycompress, BT -YYYYMMDD) still covers the window after midnight
    files = [log] + [p for p in glob.glob(glob.escape(log) + "-*") + [log + ".1"]
                     if not p.endswith(".gz") and os.path.isfile(p) and os.path.getmtime(p) >= since]
    try:
        rows = [r for p in files for r in access_lines(p, since)]
    except OSError as e:
        return key, "ailog", False, f"{log}: {e.__class__.__name__}"
    ok_n = fail_n = fail_long = 0
    for ts, url, status in rows:
        if not AI_PATHS.search(url):
            continue
        recent = ts >= now - AI_WINDOW
        if status.startswith("2"):
            ok_n += recent
        elif AI_FAIL_STATUS.search(status):
            fail_n += recent
            fail_long += 1
    detail = f"AI gateway {ok_n} ok / {fail_n} refused in {AI_WINDOW / 60:.0f}min"
    if alerted:
        return key, "ai", ok_n > 0 or fail_long == 0, detail + f", {fail_long} refused in {AI_RECOVER / 60:.0f}min"
    return key, "ai", not (fail_n >= AI_MIN_FAILS and ok_n == 0), detail


def check_zdr(models):
    try:
        status, body = fetch(ZDR_URL)
        if status != 200:
            raise OSError(f"HTTP {status}")
        served = {e.get("model_id") for e in json.loads(body)["data"]}
    except Exception as e:
        return [("zdr-" + m, "zdr", False, f"ZDR list unavailable: {e.__class__.__name__}: {e}") for m in models]
    return [("zdr-" + m, "zdr", m in served, "ZDR provider listed" if m in served else "no ZDR provider on OpenRouter")
            for m in models]


def check_heartbeat(label, url, now, hours):
    """Age of one OSS object by its Last-Modified, i.e. OSS's clock. The key may only read this object."""
    try:
        u = urllib.parse.urlsplit(url)
        bucket, region = re.match(r"([^.]+)\.oss-(.+?)(?:-internal)?\.aliyuncs\.com$", u.hostname).groups()
        stamp = datetime.datetime.fromtimestamp(now, datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        headers = {"x-oss-content-sha256": "UNSIGNED-PAYLOAD", "x-oss-date": stamp}
        # OSS signature V4; the same algorithm as sign_v4 in deploy/backup/awd-inc-backup.py
        canonical = "\n".join(["GET", f"/{bucket}{u.path}", "", *(f"{k}:{v}" for k, v in headers.items()), "", "",
                               "UNSIGNED-PAYLOAD"])
        scope = f"{stamp[:8]}/{region}/oss/aliyun_v4_request"
        to_sign = "\n".join(["OSS4-HMAC-SHA256", stamp, scope, hashlib.sha256(canonical.encode()).hexdigest()])
        key = ("aliyun_v4" + ENV["AWD_HC_HEARTBEAT_KEY_SECRET"]).encode()
        for part in scope.split("/"):
            key = hmac.new(key, part.encode(), hashlib.sha256).digest()
        signature = hmac.new(key, to_sign.encode(), hashlib.sha256).hexdigest()
        headers["Authorization"] = (f"OSS4-HMAC-SHA256 Credential={ENV['AWD_HC_HEARTBEAT_KEY_ID']}/{scope},"
                                    f"Signature={signature}")
        with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=10) as r:
            age = now - email.utils.parsedate_to_datetime(r.headers["Last-Modified"]).timestamp()
    except urllib.error.HTTPError as e:
        return label, "heartbeat", False, f"cannot read: HTTP {e.code}"
    except Exception as e:  # wrong setting, network, no Last-Modified
        return label, "heartbeat", False, f"cannot read: {e.__class__.__name__}"
    return label, "heartbeat", age <= hours * 3600, f"last run {age / 3600:.1f}h ago"


def check_heartbeats(entries, now):
    """A wrong setting is a failed check of its own; everything that can still be read is checked."""
    if not entries:
        return []
    problems, hours = [], HEARTBEAT_HOURS
    try:
        hours = float(ENV.get("AWD_HC_HEARTBEAT_HOURS", hours))
        if not 0 < hours < float("inf"):
            raise ValueError
    except ValueError:
        hours = HEARTBEAT_HOURS
        problems.append(f"AWD_HC_HEARTBEAT_HOURS is not a number above 0, using {hours}")
    good = [(label, url) for label, _, url in (e.partition("=") for e in entries) if label and url]
    if len(good) < len(entries):  # the entry itself is not shown: it may be an address
        problems.append(f"AWD_HC_HEARTBEATS: {len(entries) - len(good)} of {len(entries)} entries are not NAME=URL")
    return [("报到检查设置", "heartbeat", not problems, "; ".join(problems))] + [
        check_heartbeat(label, url, now, hours) for label, url in good]


# ---- alert channels (same as site-probe) ----

def pct(s):
    return urllib.parse.quote(str(s), safe="~")


def send_sms(name):
    key, secret = ENV.get("SMS_ACCESS_KEY_ID"), ENV.get("SMS_ACCESS_KEY_SECRET")
    phones = ENV.get("AWD_HC_PHONES", "").replace(" ", "")
    if not (key and secret and phones):
        return "sms: not configured"
    params = {
        "AccessKeyId": key, "Action": "SendSms", "Format": "JSON", "PhoneNumbers": phones,
        "RegionId": "cn-hangzhou", "SignName": ENV.get("SMS_SIGN_NAME", "京微资易科技"),
        "SignatureMethod": "HMAC-SHA1", "SignatureNonce": uuid.uuid4().hex, "SignatureVersion": "1.0",
        "TemplateCode": ENV.get("AWD_HC_SMS_TEMPLATE", "SMS_512065498"),
        # template variable rule: name=others (keep short), time must be YYYY-MM-DD hh:mm:ss
        "TemplateParam": json.dumps({"name": name[:20], "time": datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")},
                                    ensure_ascii=False),
        "Timestamp": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "Version": "2017-05-25",
    }
    query = "&".join(f"{pct(k)}={pct(params[k])}" for k in sorted(params))
    digest = hmac.new((secret + "&").encode(), ("GET&%2F&" + pct(query)).encode(), hashlib.sha1).digest()
    url = f"https://dysmsapi.aliyuncs.com/?Signature={pct(base64.b64encode(digest).decode())}&{query}"
    _, body = fetch(url)
    code = json.loads(body).get("Code")
    return "sms: ok" if code == "OK" else f"sms: {code}"


def send_email(subject, text):
    key, to = ENV.get("RESEND_API_KEY"), ENV.get("AWD_HC_EMAIL_TO")
    if not (key and to):
        return "email: not configured"
    payload = json.dumps({"from": ENV.get("AWD_HC_EMAIL_FROM", "AI WorkDeck Ops <ops@aiworkdeck.com>"),
                          "to": to.split(","), "subject": subject, "text": text}).encode()
    req = urllib.request.Request("https://api.resend.com/emails", data=payload, method="POST", headers={
        "Authorization": "Bearer " + key, "Content-Type": "application/json", "User-Agent": UA})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return f"email: {r.status}"
    except urllib.error.HTTPError as e:
        return f"email: {e.code}"


# "addin=国内云端 case=国内案件库": which box and service, in words the person on call recognises
SMS_LABELS = dict(p.split("=", 1) for p in ENV.get("AWD_HC_SMS_NAMES", "").split() if "=" in p)
SMS_KINDS = {"health": "不可用", "5xx": "报错过多", "heap": "内存不足", "dbpool": "数据库排队", "disk": "磁盘不足", "ai": "AI全被拒"}
DOMAIN = re.compile(r"[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+")


def sms_name(key):
    """Chinese name for the SMS template variable (cut at 20 characters by send_sms).
    Aliyun rejects a variable that looks like a URL (isv.PARAM_NOT_SUPPORT_URL), and a bare domain counts,
    so anything domain-shaped is dropped here. The e-mail and the log keep the original key."""
    if key.startswith("zdr-"):
        return "AI-PPT配图模型无零留存"
    label, _, kind = key.rpartition("-")
    if kind in SMS_KINDS:
        name = SMS_LABELS.get(label, label) + SMS_KINDS[kind]
    else:
        name = key
    return DOMAIN.sub("", name).strip() or "服务异常"


def notify(key, detail, recovered=False):
    host = os.uname().nodename
    subject = f"[{host}] {key} {'recovered' if recovered else 'FAILED'}"
    out = [] if recovered else [send_sms(sms_name(key))]
    out.append(send_email(subject, f"{subject}\n{detail}\n{datetime.datetime.now().isoformat(timespec='seconds')}"))
    return "; ".join(out)


def safe_notify(key, detail, recovered=False):
    try:
        return notify(key, detail, recovered)
    except Exception as e:  # never let a channel failure kill the run
        return f"notify error: {e.__class__.__name__}: {e}"


def main(argv):
    if "--test" in argv:
        print(safe_notify("告警测试", "test alert from awd-health-check --test"))
        return 0
    dry = "--dry-run" in argv
    try:
        with open(STATE_FILE) as f:
            state = json.load(f)
    except (OSError, ValueError):
        state = {}
    counters, checks = state.get("counters", {}), state.get("checks", {})
    results = []
    for name, base in TARGETS:
        r, c, info = check_target(name, base.rstrip("/"), counters.get(name))
        results += r
        if c is None:
            counters.pop(name, None)
        else:
            counters[name] = c
        if info:
            print(f"{name}: " + " ".join(f"{k}={v:.0f}" for k, v in info.items()))
    for label, path in DISK_PATHS:
        try:
            results.append(check_disk(label, path))
        except OSError as e:
            results.append((label + "-disk", "disk", False, f"{path}: {e.strerror}"))
    for label, log in AI_SITES:
        results.append(check_ai_site(label, log, bool(checks.get(label + "-ai", {}).get("alerted_at")), time.time()))
    results += check_heartbeats(HEARTBEATS, time.time())

    now = time.time()
    # Once a day per model. Between runs the key is simply not evaluated, so its stored state
    # (fails / alerted_at) stays as it is: no minute-by-minute re-alert, no false "recovered".
    # A lasting failure is therefore repeated daily, not every AWD_HC_REPEAT_HOURS.
    # --dry-run always queries.
    due_models = [m for m in ZDR_MODELS
                  if dry or now - checks.get("zdr-" + m, {}).get("checked_at", 0) >= ZDR_INTERVAL]
    if due_models:
        for m in due_models:
            checks.setdefault("zdr-" + m, {"fails": 0, "alerted_at": None})["checked_at"] = now
        results += check_zdr(due_models)
    for key, kind, ok, detail in results:
        st = checks.setdefault(key, {"fails": 0, "alerted_at": None})
        print(f"{'OK  ' if ok else 'FAIL'} {key} {detail}")
        if ok:
            if st["alerted_at"] and not dry:
                print(f"  recovered -> {safe_notify(key, detail, recovered=True)}")
            st.update(fails=0, alerted_at=None)
            continue
        st["fails"] += 1
        due = st["alerted_at"] is None or now - st["alerted_at"] >= REPEAT_SECONDS
        if st["fails"] >= NEEDED[kind] and due:
            if dry:
                print("  would alert")
            else:
                print(f"  alert -> {safe_notify(key, detail)}")
                st["alerted_at"] = now

    if not dry:
        os.makedirs(os.path.dirname(STATE_FILE), exist_ok=True)
        tmp = STATE_FILE + ".tmp"
        with open(tmp, "w") as f:
            json.dump({"counters": counters, "checks": checks}, f)
        os.replace(tmp, STATE_FILE)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
