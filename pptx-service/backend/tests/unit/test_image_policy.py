# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Pack-side image policy: zero-retention substitution, modalities, 16:9, busy retries, reference fallback.

Runs the real provider class with a mocked SDK client; never makes paid calls."""
import ast
import base64
import importlib.util
import logging
import re
from io import BytesIO
from pathlib import Path
from types import SimpleNamespace
from typing import Optional, List
from unittest.mock import Mock

import pytest
from PIL import Image

ROOT = Path(__file__).parents[2]


def load_policy():
    spec = importlib.util.spec_from_file_location('image_policy_t', ROOT / 'services/ai_providers/image/image_policy.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


policy = load_policy()


class Status(Exception):
    def __init__(self, code):
        super().__init__(f'status {code}')
        self.status_code = code


def provider(model='google/gemini-3-pro-image-preview', routing=None, api_key='test-key'):
    source = ROOT / 'services/ai_providers/image/openai_provider.py'
    cls = next(n for n in ast.parse(source.read_text()).body if isinstance(n, ast.ClassDef))
    cls.bases = []
    sleeps = []
    scope = dict(image_policy=policy, time=SimpleNamespace(sleep=sleeps.append), Image=Image, Optional=Optional,
                 List=List, BytesIO=BytesIO, base64=base64, re=re, logger=logging.getLogger('policy-test'),
                 requests=Mock(), OpenAI=Mock(), get_config=lambda: SimpleNamespace(OPENAI_TIMEOUT=30))
    exec(compile(ast.Module(body=[cls], type_ignores=[]), str(source), 'exec'), scope)
    instance = scope['OpenAIImageProvider'](api_key, 'https://openrouter.ai/api/v1', model=model,
                                            provider_routing=routing)
    return instance, sleeps


def image_response():
    out = BytesIO()
    Image.new('RGB', (16, 9), 'blue').save(out, format='PNG')
    url = 'data:image/png;base64,' + base64.b64encode(out.getvalue()).decode()
    return dict(choices=[dict(message=dict(role='assistant', content=None,
                                           images=[dict(type='image_url', image_url=dict(url=url))]))])


INTL = {'zdr': True, 'data_collection': 'deny', 'ignore': ['DeepSeek']}


def test_intl_request_for_the_model_without_zdr_endpoint_uses_the_substitute(monkeypatch):
    monkeypatch.delenv('PPT_ZDR_IMAGE_SUBSTITUTE', raising=False)
    instance, _ = provider(routing=INTL)
    instance.client.chat.completions.create.return_value = image_response()
    instance.generate_image('slide')
    kwargs = instance.client.chat.completions.create.call_args.kwargs
    assert kwargs['model'] == 'microsoft/mai-image-2.7-flash'
    assert kwargs['modalities'] == ['image']
    assert kwargs['extra_body']['provider'] == INTL


def test_substitute_is_configurable(monkeypatch):
    monkeypatch.setenv('PPT_ZDR_IMAGE_SUBSTITUTE', 'microsoft/mai-image-2.7')
    assert policy.resolve_image_model('google/gemini-3-pro-image-preview', INTL) == 'microsoft/mai-image-2.7'


@pytest.mark.parametrize('routing', [None, {}, {'order': ['wafer']}, {'zdr': False}])
def test_requests_without_zdr_routing_keep_their_model(routing):
    # mainland channel (Bailian) and own keys send no zdr routing: the model must not change
    instance, _ = provider(routing=routing)
    instance.client.chat.completions.create.return_value = image_response()
    instance.generate_image('slide')
    kwargs = instance.client.chat.completions.create.call_args.kwargs
    assert kwargs['model'] == 'google/gemini-3-pro-image-preview'
    assert kwargs['modalities'] == ['text', 'image']


def test_qwen_platform_model_is_never_substituted():
    assert policy.resolve_image_model('qwen-image-3.0', INTL) == 'qwen-image-3.0'
    assert policy.modalities_for('qwen-image-3.0') == ['text', 'image']


def test_new_backend_sending_mai_directly_gets_image_only_modalities():
    instance, _ = provider(model='microsoft/mai-image-2.7-flash', routing=INTL)
    instance.client.chat.completions.create.return_value = image_response()
    instance.generate_image('slide')
    assert instance.client.chat.completions.create.call_args.kwargs['modalities'] == ['image']


def test_every_slide_request_asks_for_16_9():
    instance, _ = provider(model='microsoft/mai-image-2.7-flash', routing=INTL)
    instance.client.chat.completions.create.return_value = image_response()
    instance.generate_image('slide', aspect_ratio='16:9', resolution='2K')
    body = instance.client.chat.completions.create.call_args.kwargs['extra_body']
    assert body['image_config']['aspect_ratio'] == '16:9'


def test_busy_reply_is_retried_with_backoff_then_succeeds():
    instance, sleeps = provider(model='microsoft/mai-image-2.7-flash', routing=INTL)
    instance.client.chat.completions.create.side_effect = [Status(429), Status(429), image_response()]
    image = instance.generate_image('slide')
    assert image.size == (16, 9)
    assert instance.client.chat.completions.create.call_count == 3
    assert len(sleeps) == 2 and sleeps[0] >= 4 and sleeps[1] >= 10


def test_busy_retries_are_bounded():
    instance, sleeps = provider(model='microsoft/mai-image-2.7-flash', routing=INTL)
    instance.client.chat.completions.create.side_effect = Status(429)
    with pytest.raises(Exception) as error:
        instance.generate_image('slide')
    assert instance.client.chat.completions.create.call_count == 4
    assert len(sleeps) == 3
    assert policy.failure_kind(error.value) == 'busy'


@pytest.mark.parametrize('code', [500, 502, 401, 404])
def test_other_failures_are_not_resent(code):
    instance, sleeps = provider(model='microsoft/mai-image-2.7-flash', routing=INTL)
    instance.client.chat.completions.create.side_effect = Status(code)
    with pytest.raises(Exception):
        instance.generate_image('slide')
    instance.client.chat.completions.create.assert_called_once()
    assert sleeps == []


def template():
    return Image.new('RGB', (32, 18), 'white')


def test_template_picture_rejected_falls_back_to_text_only_slide():
    instance, _ = provider(model='microsoft/mai-image-2.7-flash', routing=INTL)
    instance.client.chat.completions.create.side_effect = [Status(400), image_response()]
    image = instance.generate_image('slide', ref_images=[template()])
    assert image is not None
    first, second = instance.client.chat.completions.create.call_args_list
    first_parts = first.kwargs['messages'][1]['content']
    second_parts = second.kwargs['messages'][1]['content']
    assert any(p['type'] == 'image_url' for p in first_parts)
    assert all(p['type'] != 'image_url' for p in second_parts)


def test_edit_never_drops_the_slide_it_changes():
    instance, _ = provider(model='microsoft/mai-image-2.7-flash', routing=INTL)
    instance.client.chat.completions.create.side_effect = Status(400)
    with pytest.raises(Exception):
        instance.generate_image('edit', ref_images=[template()], reference_required=True)
    instance.client.chat.completions.create.assert_called_once()


def test_reference_accepted_is_sent_once_with_the_picture():
    instance, _ = provider(model='microsoft/mai-image-2.7-flash', routing=INTL)
    instance.client.chat.completions.create.return_value = image_response()
    instance.generate_image('slide', ref_images=[template()])
    parts = instance.client.chat.completions.create.call_args.kwargs['messages'][1]['content']
    assert parts[0]['type'] == 'image_url'
    instance.client.chat.completions.create.assert_called_once()


def test_failure_kinds_are_content_free():
    wrapped = Exception('Error generating image: secret prompt')
    wrapped.__cause__ = Status(404)
    assert policy.failure_kind(wrapped) == 'model_unavailable'
    assert policy.failure_kind(Status(402)) == 'account'
    assert policy.failure_kind(ValueError('x')) == 'other'


def test_platform_channel_image_workers_are_capped():
    assert policy.image_workers(8, 'awdai_x') == 4
    assert policy.image_workers(8, 'sk-or-x') == 8
