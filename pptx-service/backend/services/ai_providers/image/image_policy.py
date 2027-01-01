# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""[checkba] Image-model policy applied inside the pack, so it also reaches hosts whose backend is not updated.

- Zero-retention substitution: a backend that predates platform.intl.ppt-image-model still asks for
  google/gemini-3-pro-image-preview with provider.zdr=true (international channel). That model has no
  zero-retention endpoint on OpenRouter any more, so every slide would fail. Under zdr routing it is swapped for
  an open model that has one (PPT_ZDR_IMAGE_SUBSTITUTE, default microsoft/mai-image-2.7-flash). Requests without
  zdr routing (mainland channel, own keys) are never changed.
- Output modalities: image-only models are refused when the request asks for ["text", "image"].
- Reference pictures: a slide generated from a template picture is retried once without the pictures when the
  model refuses them as input (plain layout from the style description). Edits keep their failure instead: an edit
  without the slide it changes would replace the slide, so the old picture stays.
- Busy replies: HTTP 429 means the request was turned away before any work, so it is retried a few times with
  back-off. Other errors are never retried (a repeated image request may be billed twice).
- HTTP 502 means the request may have been processed already (dev-board#3198): no text, caption, inpainting or OCR
  call is repeated after one. Refusals, timeouts and the other 5xx keep their retries.
"""
import os
import random

NO_ZDR_IMAGE_MODELS = {"google/gemini-3-pro-image-preview"}
DEFAULT_ZDR_SUBSTITUTE = "microsoft/mai-image-2.7-flash"
IMAGE_ONLY_PREFIXES = ("microsoft/mai-image",)
BUSY_RETRY_DELAYS = (4.0, 10.0, 20.0)  # seconds before retries 1..3 (plus up to 25% jitter)
PLATFORM_IMAGE_WORKERS = 4


def resolve_image_model(model, provider_routing):
    """The model to call: the requested one, or the zero-retention substitute (see module doc)."""
    if model in NO_ZDR_IMAGE_MODELS and isinstance(provider_routing, dict) and provider_routing.get("zdr") is True:
        return os.getenv("PPT_ZDR_IMAGE_SUBSTITUTE", DEFAULT_ZDR_SUBSTITUTE).strip() or DEFAULT_ZDR_SUBSTITUTE
    return model


def modalities_for(model, requested=None):
    if requested:
        return list(requested)
    if model and model.startswith(IMAGE_ONLY_PREFIXES):
        return ["image"]
    return ["text", "image"]


def status_of(error):
    """HTTP status of an error or of the error it was raised from (wrappers keep it as __cause__)."""
    seen = 0
    while error is not None and seen < 5:
        code = getattr(error, "status_code", None)
        if isinstance(code, int):
            return code
        error, seen = error.__cause__, seen + 1
    return None


REFERENCE_REJECTED = (400, 413, 415, 422)


def reference_rejected(error):
    """The request was refused as invalid input (not billed); with pictures attached, they are the usual cause."""
    return status_of(error) in REFERENCE_REJECTED


def is_busy(error):
    return status_of(error) == 429


def busy_delay(attempt):
    """Delay before retry number attempt (1-based); None once the retries are used up."""
    if attempt > len(BUSY_RETRY_DELAYS):
        return None
    base = BUSY_RETRY_DELAYS[attempt - 1]
    return base + random.uniform(0, base / 4)


def image_workers(requested, api_key):
    """The platform channel admits a few requests per user at a time; more only come back busy."""
    if api_key and str(api_key).startswith("awdai_"):
        return max(1, min(int(requested or PLATFORM_IMAGE_WORKERS), PLATFORM_IMAGE_WORKERS))
    return requested


def failure_kind(error):
    """Short, content-free reason for one failed slide picture (stored in the task progress)."""
    code = status_of(error)
    if code == 429:
        return "busy"
    if code in (401, 402):
        return "account"
    if code in (403, 404):
        return "model_unavailable"
    return "other"


def maybe_processed(error):
    """The error, or one it was raised from, is an HTTP 502: openai status_code, google-genai code, requests response."""
    seen = 0
    while error is not None and seen < 8:
        codes = (getattr(error, "status_code", None), getattr(error, "code", None),
                 getattr(getattr(error, "response", None), "status_code", None))
        if 502 in [code for code in codes if isinstance(code, int)]:
            return True
        error, seen = error.__cause__ or error.__context__, seen + 1
    return False


def may_resend(error):
    """For tenacity: retry=retry_if_exception(image_policy.may_resend)."""
    return isinstance(error, Exception) and not maybe_processed(error)


def stop_resend_after_502(response):
    """httpx response hook: the OpenAI SDK honours this header and does not send the request again."""
    if response.status_code == 502:
        response.headers["x-should-retry"] = "false"


NO_RESEND_HOOKS = {"response": [stop_resend_after_502]}
