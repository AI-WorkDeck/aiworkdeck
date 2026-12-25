# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Exercise the real OpenAI SDK against an in-memory HTTP transport, without paid calls."""
import ast
from pathlib import Path
from types import SimpleNamespace

import httpx
import openai
import pytest


def image_policy_module():
    import importlib.util
    path = Path(__file__).parents[2] / 'services/ai_providers/image/image_policy.py'
    spec = importlib.util.spec_from_file_location('image_policy_under_test', path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def text_provider(transport):
    # Load only this provider class, avoiding the unrelated Gemini/Flask app import tree.
    source = Path(__file__).parents[2] / 'services/ai_providers/text/openai_provider.py'
    cls = next(n for n in ast.parse(source.read_text()).body if isinstance(n, ast.ClassDef))
    scope = {
        'image_policy': image_policy_module(),
        'time': __import__('time'),
        'TextProvider': object,
        'strip_think_tags': lambda text: text,
        'logger': __import__('logging').getLogger('test-text-provider'),
        'get_config': lambda: SimpleNamespace(OPENAI_TIMEOUT=1, OPENAI_MAX_RETRIES=2),
        'OpenAI': lambda **kwargs: openai.OpenAI(
            **kwargs, http_client=httpx.Client(transport=httpx.MockTransport(transport))),
    }
    exec(compile(ast.Module(body=[cls], type_ignores=[]), str(source), 'exec'), scope)
    return scope['OpenAITextProvider']


@pytest.mark.parametrize('failure', ['503', 'timeout'])
@pytest.mark.parametrize('domestic', [True, False])
def test_paid_text_retry_policy_uses_actual_sdk(monkeypatch, failure, domestic):
    calls = []

    def transport(request):
        calls.append(request)
        assert request.method == 'POST'
        assert request.url.path.endswith('/chat/completions')
        if failure == 'timeout':
            raise httpx.ReadTimeout('synthetic timeout', request=request)
        return httpx.Response(503, json={'error': {'message': 'synthetic unavailable'}})

    monkeypatch.setattr(openai._base_client.time, 'sleep', lambda _: None)
    Provider = text_provider(transport)
    key = 'awdai_synthetic' if domestic else 'synthetic-openrouter-key'
    base = 'https://www.aiworkdeck.com/api/account/ai/v1' if domestic else 'https://openrouter.ai/api/v1'
    provider = Provider(key, base, 'synthetic-text-model')
    try:
        with pytest.raises(openai.APITimeoutError if failure == 'timeout' else openai.InternalServerError):
            provider.generate_text('Synthetic prompt')
        assert provider.client.max_retries == (0 if domestic else 2)
        assert len(calls) == (1 if domestic else 3)
        assert all(r.headers['authorization'] == 'Bearer ' + key for r in calls)
    finally:
        provider.client.close()


@pytest.mark.parametrize('routing', [None, {'allow_fallbacks': True, 'zdr': True}])
def test_provider_routing_is_sent_verbatim_only_when_given(routing):
    bodies = []

    def transport(request):
        import json
        bodies.append(json.loads(request.content))
        return httpx.Response(200, json={'id': 'gen-1', 'object': 'chat.completion', 'created': 0, 'model': 'm',
                                         'choices': [{'index': 0, 'finish_reason': 'stop',
                                                      'message': {'role': 'assistant', 'content': 'ok'}}]})

    Provider = text_provider(transport)
    provider = Provider('synthetic-openrouter-key', 'https://openrouter.ai/api/v1', 'synthetic-text-model',
                        provider_routing=routing)
    try:
        assert provider.generate_text('Synthetic prompt') == 'ok'
        if routing is None:
            assert 'provider' not in bodies[0], 'request unchanged without routing'
        else:
            assert bodies[0]['provider'] == routing
    finally:
        provider.client.close()


def test_zero_retention_refusal_is_logged_with_model_only(caplog):
    def transport(request):
        return httpx.Response(404, json={'error': {'message': 'No endpoints found matching your data policy (Zero data retention)'}})

    Provider = text_provider(transport)
    provider = Provider('synthetic-openrouter-key', 'https://openrouter.ai/api/v1', 'anthropic/claude-sonnet-5.5',
                        provider_routing={'zdr': True})
    try:
        with caplog.at_level('WARNING'), pytest.raises(openai.NotFoundError):
            provider.generate_text('Secret prompt text')
        lines = [r.getMessage() for r in caplog.records if 'Zero-data-retention refusal' in r.getMessage()]
        assert lines == ['Zero-data-retention refusal (no ZDR endpoint available): model=anthropic/claude-sonnet-5.5 (ppt text)']
        assert 'Secret' not in caplog.text
    finally:
        provider.client.close()

