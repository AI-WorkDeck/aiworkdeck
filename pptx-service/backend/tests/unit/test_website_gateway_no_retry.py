# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""
dev-board#3172 Item 8: PPT service website gateway (awdai_) never retries empty responses or
transport/5xx/409/405 failures, while preserving non-blank bad-JSON retries (3) and direct/BYOK
retries (3).
"""
import json
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

BACKEND_DIR = Path(__file__).resolve().parents[2]
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

from services.ai_providers.text.openai_provider import OpenAITextProvider
from services.ai_service import AIService, EmptyModelResponseError


class _StubServer:
    def __init__(self, mode: str):
        self.mode = mode
        self.count = 0
        self.headers_seen = []
        self.lock = threading.Lock()
        parent = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                _ = self.rfile.read(length)
                with parent.lock:
                    parent.count += 1
                    parent.headers_seen.append({k.lower(): v for k, v in self.headers.items()})
                if parent.mode == "drop":
                    self.connection.close()
                    return
                if parent.mode in ("503", "502", "409", "405"):
                    code = int(parent.mode)
                    body = b'{"error":"service_unavailable","message":"failed"}'
                    self.send_response(code)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.wfile.write(body)
                    return
                content = "" if parent.mode == "empty" else "not valid json"
                payload = json.dumps({
                    "id": "cmpl-test",
                    "object": "chat.completion",
                    "created": 1,
                    "model": "test-model",
                    "choices": [{"index": 0, "message": {"role": "assistant", "content": content}, "finish_reason": "stop"}],
                }).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(payload)

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    @property
    def base_url(self) -> str:
        return f"http://127.0.0.1:{self.httpd.server_address[1]}/v1"

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


class WebsiteGatewayNoRetryTest(unittest.TestCase):
    def _make_service(self, api_key: str, base_url: str) -> AIService:
        provider = OpenAITextProvider(api_key=api_key, api_base=base_url, model="test-model")
        svc = AIService.__new__(AIService)
        svc.text_provider = provider
        svc._get_text_thinking_budget = lambda: 0
        return svc

    def test_gateway_empty_response_stops_at_one_call(self):
        srv = _StubServer("empty")
        try:
            svc = self._make_service("awdai_synthetic", srv.base_url)
            with self.assertRaises(EmptyModelResponseError):
                svc.generate_json("give json")
            self.assertEqual(srv.count, 1, "website gateway empty response must send 1 request only")
            self.assertTrue(srv.headers_seen[0].get("x-request-id"), "gateway call carries X-Request-Id")
            self.assertEqual(srv.headers_seen[0].get("connection", "").lower(), "close")
        finally:
            srv.close()

    def test_gateway_bad_json_keeps_three_attempts(self):
        srv = _StubServer("badjson")
        try:
            svc = self._make_service("awdai_synthetic", srv.base_url)
            with self.assertRaises(json.JSONDecodeError):
                svc.generate_json("give json")
            self.assertEqual(srv.count, 3, "non-blank bad JSON keeps 3 attempts")
        finally:
            srv.close()

    def test_gateway_http_and_drop_failures_send_once(self):
        for mode in ("503", "502", "409", "405", "drop"):
            with self.subTest(mode=mode):
                srv = _StubServer(mode)
                try:
                    svc = self._make_service("awdai_synthetic", srv.base_url)
                    with self.assertRaises(Exception):
                        svc.generate_json("give json")
                    self.assertEqual(srv.count, 1, f"gateway mode={mode} must send 1 request only")
                finally:
                    srv.close()

    def test_direct_key_empty_and_bad_json_keep_three_attempts(self):
        for mode in ("empty", "badjson"):
            with self.subTest(mode=mode):
                srv = _StubServer(mode)
                try:
                    svc = self._make_service("sk-direct-synthetic", srv.base_url)
                    with self.assertRaises(json.JSONDecodeError):
                        svc.generate_json("give json")
                    self.assertEqual(srv.count, 3, f"direct key mode={mode} keeps 3 attempts")
                finally:
                    srv.close()


if __name__ == "__main__":
    unittest.main()
