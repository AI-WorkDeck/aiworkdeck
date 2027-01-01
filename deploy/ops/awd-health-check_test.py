#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Offline test for awd-health-check.py: fake actuator on a random loopback port,
no alert channel configured (nothing is sent). Run: python3 deploy/ops/awd-health-check_test.py"""
import datetime
import http.server
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "awd-health-check.py")
FAKE = {"health": (200, {"status": "UP", "components": {"db": {"status": "UP"}}}), "req": 100, "err": 0,
        "heap_used": 100e6, "pending": 0, "zdr": (200, []), "zdr_hits": 0}
MODEL = "microsoft/mai-image-2.7-flash"


def prom():
    return "\n".join([
        "# TYPE http_server_requests_seconds_count counter",
        f'http_server_requests_seconds_count{{method="GET",status="200",uri="/api/x"}} {FAKE["req"] - FAKE["err"]}',
        f'http_server_requests_seconds_count{{method="GET",status="500",uri="/api/x"}} {FAKE["err"]}',
        'http_server_requests_seconds_count{method="GET",status="500",uri="/actuator/prometheus"} 999',
        f'jvm_memory_used_bytes{{area="heap",id="G1 Old Gen"}} {FAKE["heap_used"]}',
        'jvm_memory_max_bytes{area="heap",id="G1 Eden Space"} -1.0',
        'jvm_memory_max_bytes{area="heap",id="G1 Old Gen"} 1.0E9',
        f'hikaricp_connections_pending{{pool="HikariPool-1"}} {FAKE["pending"]}',
        'hikaricp_connections_active{pool="HikariPool-1"} 3', 'hikaricp_connections_max{pool="HikariPool-1"} 30',
        'awd_sse_connections{stream="chat"} 4', 'awd_sse_connections{stream="desktop"} NaN',
        'awd_agent_runs_active 2', ""])


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/zdr":
            FAKE["zdr_hits"] += 1
            code, ids = FAKE["zdr"]
            self.send_response(code)
            self.end_headers()
            self.wfile.write(json.dumps({"data": [{"model_id": i, "provider_name": "Azure"} for i in ids]}).encode())
            return
        code, body = (FAKE["health"][0], json.dumps(FAKE["health"][1])) if self.path == "/actuator/health" else (200, prom())
        self.send_response(code)
        self.end_headers()
        self.wfile.write(body.encode())

    def log_message(self, *a):
        pass


class HealthCheckTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()

    def setUp(self):
        FAKE.update(health=(200, {"status": "UP", "components": {"db": {"status": "UP"}}}), req=100, err=0,
                    heap_used=100e6, pending=0, zdr=(200, [MODEL]), zdr_hits=0)
        self.dir = tempfile.mkdtemp()

    def run_check(self, *args, **extra):
        env = {k: v for k, v in os.environ.items() if not k.startswith(("SMS_", "RESEND", "AWD_HC_"))}
        env.update(AWD_HC_TARGETS=f"t=http://127.0.0.1:{self.server.server_port}", AWD_HC_DISK_PATHS=f"tmp={self.dir}",
                   AWD_HC_STATE=os.path.join(self.dir, "state.json"), AWD_HC_DISK_FREE_MIN_GB="0", AWD_HC_DISK_FREE_RATIO="0")
        env.update(extra)
        return subprocess.run([sys.executable, "-I", SCRIPT, *args], env=env, capture_output=True, text=True, check=True).stdout

    def test_all_ok(self):
        self.run_check()
        out = self.run_check()
        self.assertNotIn("FAIL", out)
        self.assertIn("OK   t-5xx 0/0", out)  # /actuator 5xx are excluded
        self.assertIn("sse=4 agent_runs=2", out)  # NaN gauges are ignored

    def test_db_down_alerts_after_two_runs_then_recovers(self):
        FAKE["health"] = (503, {"status": "DOWN", "components": {"db": {"status": "DOWN"}, "ping": {"status": "UP"}}})
        first = self.run_check()
        self.assertIn("FAIL t-health DOWN db", first)
        self.assertNotIn("alert", first)
        second = self.run_check()
        self.assertIn("alert -> sms: not configured; email: not configured", second)
        self.assertNotIn("alert", self.run_check())  # no repeat until recovery / repeat window
        FAKE["health"] = (200, {"status": "UP"})
        self.assertIn("recovered", self.run_check())

    def test_5xx_rate_heap_and_pool(self):
        self.run_check()  # baseline counters
        FAKE.update(req=200, err=20, heap_used=950e6, pending=2)
        out = self.run_check()
        self.assertIn("FAIL t-5xx 20/100", out)
        self.assertIn("FAIL t-heap heap 95%", out)
        self.assertIn("FAIL t-dbpool", out)
        FAKE.update(req=300, err=40)
        self.assertIn("t-5xx 20/100 5xx since last run\n  alert", self.run_check())

    def run_zdr(self, *args, url=None):
        return self.run_check(*args, AWD_HC_ZDR_MODELS=MODEL,
                              AWD_HC_ZDR_URL=url or f"http://127.0.0.1:{self.server.server_port}/zdr")

    def age_zdr_state(self):
        path = os.path.join(self.dir, "state.json")
        with open(path) as f:
            state = json.load(f)
        state["checks"]["zdr-" + MODEL]["checked_at"] -= 24 * 3600 + 1
        with open(path, "w") as f:
            json.dump(state, f)

    def test_zdr_present(self):
        self.assertIn(f"OK   zdr-{MODEL}", self.run_zdr())

    def test_zdr_absent_would_alert(self):
        FAKE["zdr"] = (200, ["other/model"])
        out = self.run_zdr("--dry-run")
        self.assertIn(f"FAIL zdr-{MODEL} no ZDR provider on OpenRouter\n  would alert", out)

    def test_zdr_endpoint_down_is_a_fail_not_a_crash(self):
        out = self.run_zdr("--dry-run", url="http://127.0.0.1:9/zdr")
        self.assertIn(f"FAIL zdr-{MODEL} ZDR list unavailable", out)
        FAKE["zdr"] = (500, [])
        self.assertIn("HTTP 500", self.run_zdr("--dry-run"))

    def test_zdr_once_per_day_keeps_state_between_runs(self):
        FAKE["zdr"] = (200, [])
        self.assertIn("alert -> sms: not configured", self.run_zdr())
        FAKE["zdr"] = (200, [MODEL])
        out = self.run_zdr()  # inside the window: no query, no repeat, no "recovered"
        self.assertEqual(FAKE["zdr_hits"], 1)
        self.assertNotIn("zdr-", out)
        self.assertNotIn("recovered", out)
        self.age_zdr_state()
        self.assertIn("recovered", self.run_zdr())
        self.assertEqual(FAKE["zdr_hits"], 2)

    def test_zdr_sms_name_fits_the_template(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("hc", SCRIPT)
        hc = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(hc)
        self.assertLessEqual(len(hc.sms_name("zdr-microsoft/mai-image-2.7-flash")), 20)

    def test_sms_names_are_chinese_and_never_look_like_a_url(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("hc", SCRIPT)
        hc = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(hc)
        self.assertEqual(hc.sms_name("addin-heap"), "addin内存不足")  # label not configured
        hc.SMS_LABELS = {"addin": "国内云端", "case": "case.aiworkdeck.com 案件库"}
        self.assertEqual(hc.sms_name("addin-heap"), "国内云端内存不足")
        self.assertEqual(hc.sms_name("case-health"), "案件库不可用")  # a domain in the config is dropped too
        self.assertEqual(hc.sms_name("addin.workdeck.ai"), "服务异常")
        for kind in set(hc.NEEDED) - {"zdr", "ailog"}:  # ailog reports under the -ai key
            name = hc.sms_name("addin-" + kind)
            self.assertTrue(name.startswith("国内云端") and len(name) > 4, name)
            self.assertLessEqual(len(name), 20)
            self.assertNotIn(".", name)

    def test_the_sms_that_is_sent_carries_the_chinese_name(self):
        import importlib.util
        import urllib.parse
        spec = importlib.util.spec_from_file_location("hc", SCRIPT)
        hc = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(hc)
        hc.ENV = {"SMS_ACCESS_KEY_ID": "id", "SMS_ACCESS_KEY_SECRET": "secret", "AWD_HC_PHONES": "0"}
        hc.SMS_LABELS = {"addin": "国内云端"}
        sent = []
        hc.fetch = lambda url, timeout=10: (sent.append(url), (200, '{"Code":"OK"}'))[1]
        self.assertIn("sms: ok", hc.notify("addin-health", "detail"))
        query = urllib.parse.parse_qs(urllib.parse.urlparse(sent[0]).query)
        self.assertEqual(json.loads(query["TemplateParam"][0])["name"], "国内云端不可用")

    def test_zdr_disabled_by_default(self):
        out = self.run_check(AWD_HC_ZDR_URL=f"http://127.0.0.1:{self.server.server_port}/zdr")
        self.assertNotIn("zdr-", out)
        self.assertEqual(FAKE["zdr_hits"], 0)

    def test_unreachable_and_dry_run(self):
        out = subprocess.run([sys.executable, "-I", SCRIPT, "--dry-run"], capture_output=True, text=True, check=True,
                             env={**os.environ, "AWD_HC_TARGETS": "t=http://127.0.0.1:9", "AWD_HC_DISK_PATHS": f"tmp={self.dir}",
                                  "AWD_HC_STATE": os.path.join(self.dir, "s.json")}).stdout
        self.assertIn("FAIL t-health unreachable", out)
        self.assertFalse(os.path.exists(os.path.join(self.dir, "s.json")))

    def test_ai_check_off_by_default(self):
        self.assertNotIn("-ai ", self.run_check())


class HeartbeatTest(unittest.TestCase):
    """Age of an object another machine writes into OSS. The signed request and the age limit are tested together with
    the job that writes it: deploy/backup/offsite-verify/awd-offsite-verify_test.py."""
    def run_check(self, **extra):
        env = {k: v for k, v in os.environ.items() if not k.startswith(("SMS_", "RESEND", "AWD_HC_"))}
        env.update(AWD_HC_TARGETS="", AWD_HC_DISK_PATHS="other=" + self.dir, AWD_HC_STATE=os.path.join(self.dir, "state.json"),
                   AWD_HC_DISK_FREE_MIN_GB="0", AWD_HC_DISK_FREE_RATIO="0")
        env.update(extra)
        return subprocess.run([sys.executable, "-I", "-X", "utf8", SCRIPT], env=env, stdout=subprocess.PIPE, check=True).stdout.decode()

    def setUp(self):
        self.dir = tempfile.mkdtemp()

    URL = "https://bucket.oss-cn-test-internal.aliyuncs.com/one/heartbeat"

    def test_off_by_default(self):
        self.assertNotIn("cannot read", self.run_check())

    def test_unreadable_alerts_after_thirty_rounds(self):
        # no key configured: refused before any request is made
        rounds = [self.run_check(AWD_HC_HEARTBEATS=f"备份站外核对={self.URL}") for _ in range(31)]
        self.assertIn("FAIL 备份站外核对 cannot read: KeyError", rounds[0])
        self.assertEqual([i for i, out in enumerate(rounds, 1) if "alert ->" in out], [30])

    def test_wrong_address_is_a_fail_not_a_crash(self):
        for url in ("https://example.invalid/one", "nonsense"):
            self.assertIn("FAIL x cannot read: ", self.run_check(AWD_HC_HEARTBEATS="x=" + url))

    def test_wrong_settings_fail_only_this_check(self):
        good = f"x={self.URL}"
        for beats, hours in ((f"备份 核对={self.URL}", "26"), (self.URL, "26"), (f"={self.URL}", "26"), ("x=", "26"),
                             (good, ""), (good, "26h"), (good, "nan"), (good, "inf"), (good, "0")):
            out = self.run_check(AWD_HC_HEARTBEATS=beats, AWD_HC_HEARTBEAT_HOURS=hours)
            self.assertIn("FAIL 报到检查设置 AWD_HC_", out, (beats, hours))
            self.assertIn("OK   other-disk", out)
            self.assertNotIn("aliyuncs", out)
            self.assertEqual("FAIL x cannot read: KeyError" in out, beats == good)  # still looked at
        self.assertIn("OK   报到检查设置", self.run_check(AWD_HC_HEARTBEATS=good))
        out = self.run_check(AWD_HC_HEARTBEAT_HOURS="")  # check off
        self.assertNotIn("报到", out)


CHAT = "/api/account/ai/v1/chat/completions"


def access(ago, status, url=CHAT, method="POST", now=None):
    """One nginx "combined" line, `ago` seconds before `now`, in +0800 like the servers."""
    t = datetime.datetime.fromtimestamp((now or time.time()) - ago, datetime.timezone(datetime.timedelta(hours=8)))
    return (f'203.0.113.9 - - [{t.strftime("%d")}/{"Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split()[t.month - 1]}'
            f'/{t.strftime("%Y:%H:%M:%S")} +0800] "{method} {url} HTTP/1.1" {status} 120 "-" "ua"\n')


class AiGatewayTest(unittest.TestCase):
    """dev-board#1783: the website AI gateway refuses every request while pages still load."""

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.log = os.path.join(self.dir, "www.example.log")
        self.reset()

    def write(self, *lines, path=None):
        with open(path or self.log, "a") as f:
            f.writelines(lines)

    def reset(self, *lines):
        open(self.log, "w").close()
        self.write(*lines)

    def run_ai(self, *args):
        env = {k: v for k, v in os.environ.items() if not k.startswith(("SMS_", "RESEND", "AWD_HC_"))}
        env.update(AWD_HC_TARGETS="", AWD_HC_DISK_PATHS="", AWD_HC_AI_SITES=f"cn={self.log}",
                   AWD_HC_STATE=os.path.join(self.dir, "state.json"))
        return subprocess.run([sys.executable, "-I", SCRIPT, *args], env=env, capture_output=True, text=True, check=True).stdout

    def test_all_refused_alerts_once_then_recovers_on_success(self):
        self.write(access(3000, 200), access(600, 503), access(300, 503), access(60, 503))
        out = self.run_ai()
        self.assertIn("FAIL cn-ai AI gateway 0 ok / 3 refused in 15min", out)
        self.assertIn("alert -> sms: not configured; email: not configured", out)
        self.assertNotIn("alert", self.run_ai())  # quiet until recovery or the repeat window
        self.write(access(1, 200))
        out = self.run_ai()
        self.assertIn("OK   cn-ai AI gateway 1 ok / 3 refused", out)
        self.assertIn("recovered", out)
        self.assertNotIn("recovered", self.run_ai())

    def test_no_alert_when_some_succeed_or_too_few_or_user_errors(self):
        self.write(access(500, 503), access(400, 503), access(300, 503), access(200, 200))
        self.assertIn("OK   cn-ai AI gateway 1 ok / 3 refused", self.run_ai())
        self.reset(access(500, 503), access(400, 502))  # only two refusals
        self.assertIn("OK   cn-ai AI gateway 0 ok / 2 refused", self.run_ai())
        # per-user 4xx, client hang-ups, other endpoints, and refusals older than the window do not count
        self.reset(access(1200, 503), access(500, 402), access(400, 401), access(300, 499),
                   access(200, 503, url="/api/account/ai/v1/usage"), access(100, 503, method="GET", url="/zh"))
        self.assertIn("OK   cn-ai AI gateway 0 ok / 0 refused", self.run_ai())

    def test_trickle_of_refusals_does_not_flap(self):
        self.write(access(800, 503), access(700, 503), access(600, 429))
        self.assertIn("alert", self.run_ai())
        self.reset(access(2400, 503), access(60, 499))  # window empty, refusal 40 min ago: still down
        out = self.run_ai()
        self.assertIn("FAIL cn-ai AI gateway 0 ok / 0 refused in 15min, 1 refused in 180min", out)
        self.assertNotIn("recovered", out)
        self.reset(access(11000, 503))  # three hours with no refusal: clean recovery
        self.assertIn("recovered", self.run_ai())

    def test_window_spans_rotated_file_and_query_string(self):
        rotated = self.log + "-20261224"
        self.write(access(400, 503, url=CHAT + "?x=1"), access(300, 502), path=rotated)
        self.write(access(30, 503))
        self.write(access(30, 503), path=self.log + "-20261223.gz")  # compressed history is ignored
        self.assertIn("FAIL cn-ai AI gateway 0 ok / 3 refused", self.run_ai("--dry-run"))

    def test_unreadable_log_alerts_after_two_runs(self):
        os.remove(self.log)
        self.assertNotIn("alert", self.run_ai())
        out = self.run_ai()
        self.assertIn("FAIL cn-ai", out)
        self.assertIn("FileNotFoundError", out)
        self.assertIn("alert", out)


class AccessLogReaderTest(unittest.TestCase):
    def test_backward_reader_crosses_block_boundaries(self):
        sys.dont_write_bytecode = True  # no __pycache__ next to the script
        spec = importlib.util.spec_from_file_location("hc", SCRIPT)
        hc = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(hc)
        now = int(time.time())
        with tempfile.NamedTemporaryFile("w", suffix=".log", delete=False) as f:
            for i in range(6000, 0, -1):  # ~600 KB, several 256 KB blocks
                f.write(access(i, 200 if i % 2 else 503, now=now))
        rows = hc.access_lines(f.name, now - 900)
        os.remove(f.name)
        self.assertEqual(len(rows), 900)
        self.assertEqual(sum(s == "503" for _, _, s in rows), 450)
        self.assertTrue(all(u == CHAT for _, u, _ in rows))


if __name__ == "__main__":
    unittest.main()
