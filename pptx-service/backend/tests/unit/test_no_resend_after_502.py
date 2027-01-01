# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""
dev-board#3198: HTTP 502 means the request may have been processed and charged, so nothing sends it again by itself.
Other failures (503) keep their retries.
"""
import sys
from pathlib import Path

import pytest
import requests
import tenacity

BACKEND_DIR = Path(__file__).resolve().parents[2]
for entry in (BACKEND_DIR, Path(__file__).resolve().parent):
    if str(entry) not in sys.path:
        sys.path.insert(0, str(entry))

from test_website_gateway_no_retry import _StubServer

from services.ai_providers.image.baidu_inpainting_provider import BaiduInpaintingProvider
from services.ai_providers.image.gemini_inpainting_provider import GeminiInpaintingProvider
from services.ai_providers.image.genai_provider import GenAIImageProvider
from services.ai_providers.ocr.baidu_accurate_ocr_provider import BaiduAccurateOCRProvider
from services.ai_providers.ocr.baidu_table_ocr_provider import BaiduTableOCRProvider
from services.ai_providers.text.genai_provider import GenAITextProvider
from services.ai_providers.text.openai_provider import OpenAITextProvider
from services.file_parser_service import FileParserService


@pytest.fixture
def server(request):
    srv = _StubServer(request.param)
    yield srv
    srv.close()


@pytest.mark.parametrize("server,expected", [("502", 1), ("503", 3)], indirect=["server"])
def test_own_key_text_request(server, expected):
    provider = OpenAITextProvider(api_key="sk-synthetic", api_base=server.base_url, model="test-model")
    with pytest.raises(Exception):
        provider.generate_text("x")
    assert server.count == expected


def _failure(kind, status):
    if kind == "requests":
        response = requests.Response()
        response.status_code = status
        return requests.exceptions.HTTPError("failed", response=response)
    error = RuntimeError("failed")
    error.code = status
    return error


@pytest.mark.parametrize("method,kind", [
    (GenAITextProvider.generate_text, "genai"),
    (GenAITextProvider.generate_with_image, "genai"),
    (GenAIImageProvider.generate_image, "genai"),
    (GeminiInpaintingProvider.inpaint_image, "genai"),
    (BaiduInpaintingProvider.inpaint, "requests"),
    (BaiduAccurateOCRProvider.recognize, "requests"),
    (BaiduTableOCRProvider.recognize_table, "requests"),
])
def test_decorated_calls(method, kind):
    """The retry rule that is really on each method, applied to a call that fails."""
    for status, expected in ((502, 1), (503, method.retry.stop.max_attempt_number)):
        calls = []

        def call():
            calls.append(status)
            raise _failure(kind, status)

        with pytest.raises(Exception):
            method.retry.copy(wait=tenacity.wait_none(), before_sleep=None)(call)
        assert len(calls) == expected, status


@pytest.mark.parametrize("server,resent", [("502", False), ("503", True)], indirect=["server"])
def test_image_caption(server, resent, monkeypatch, tmp_path):
    from PIL import Image
    picture = tmp_path / "a.png"
    Image.new("RGB", (4, 4)).save(picture)
    monkeypatch.setattr("time.sleep", lambda _seconds: None)
    service = FileParserService(mineru_token="", openai_api_key="sk-synthetic", openai_api_base=server.base_url,
                                image_caption_model="test-model", provider_format="openai")
    monkeypatch.setattr("utils.path_utils.find_mineru_file_with_prefix", lambda _url: picture, raising=False)
    captions, failed = service._generate_captions_parallel(["/files/mineru/a.png"])
    assert (captions, failed) == ([""], 1)
    assert (server.count > 1) is resent, server.count
