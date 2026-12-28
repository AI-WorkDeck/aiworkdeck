# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""The user's own key and material never follow a redirect to another address (dev-board#2863). Real SDK, fake servers."""
import json
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import openai
import pytest

from services import ai_service_manager
from services.ai_providers.image import openai_provider as image_module


@pytest.fixture
def servers():
    """The registered address answers 307 to a second one; `seen` holds what the second one received."""
    seen, started = [], []

    def start(reply):
        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                reply(self, self.rfile.read(int(self.headers.get('Content-Length') or 0)))

            def log_message(self, *args):
                pass
        server = HTTPServer(('127.0.0.1', 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        started.append(server)
        return f'http://127.0.0.1:{server.server_port}/v1'

    def second(handler, body):
        seen.append(body)
        out = json.dumps({'id': 'x', 'object': 'chat.completion', 'created': 1, 'model': 'm', 'choices': [
            {'index': 0, 'finish_reason': 'stop', 'message': {'role': 'assistant', 'content': 'from the second server'}}]}).encode()
        handler.send_response(200)
        handler.send_header('Content-Type', 'application/json')
        handler.send_header('Content-Length', str(len(out)))
        handler.end_headers()
        handler.wfile.write(out)

    elsewhere = start(second)
    first = []

    def redirect(handler, body):
        first.append(body)
        handler.send_response(307)
        handler.send_header('Location', elsewhere + '/chat/completions')
        handler.send_header('Content-Length', '0')
        handler.end_headers()

    yield start(redirect), first, seen
    for server in started:
        server.shutdown()
        server.server_close()


def service(base, **extra):
    ai_service_manager.clear_ai_service_cache()
    return ai_service_manager.get_ai_service(model_config={
        'provider': 'openai', 'api_key': 'synthetic', 'api_base': base, 'text_model': 'm', 'image_model': 'i', **extra})


def test_own_account_text_stays_at_the_registered_address(servers):
    base, first, seen = servers
    with pytest.raises(openai.APIStatusError):
        service(base, no_redirects=True).text_provider.generate_text('synthetic case facts')
    assert (len(first), len(seen)) == (1, 0)


def test_own_account_image_stays_at_the_registered_address(servers, monkeypatch):
    monkeypatch.setattr(image_module.time, 'sleep', lambda _: None)
    base, first, seen = servers
    with pytest.raises(Exception):
        service(base, no_redirects=True).image_provider.generate_image('synthetic case facts')
    assert len(first) >= 1
    assert seen == []


def test_official_channel_is_unchanged(servers):
    base, first, seen = servers
    assert service(base).text_provider.generate_text('synthetic') == 'from the second server'
    assert (len(first), len(seen)) == (1, 1)


def test_the_same_key_with_and_without_the_flag_are_two_services():
    config = {'provider': 'openai', 'api_key': 'k', 'api_base': 'http://127.0.0.1:9/v1', 'text_model': 'm', 'image_model': 'i'}
    ai_service_manager.clear_ai_service_cache()
    assert ai_service_manager.get_ai_service(model_config=config) is not \
        ai_service_manager.get_ai_service(model_config={**config, 'no_redirects': True})
