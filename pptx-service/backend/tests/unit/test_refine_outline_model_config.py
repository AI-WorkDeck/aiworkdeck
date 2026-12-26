# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""
dev-board#2863: Switching AI accounts must take effect immediately on PPTX outline refinement.
ai_service_manager.get_ai_service must never silently reuse a previous request's model_config.
"""

from services import ai_service_manager


def _account_config(api_key: str, api_base: str, text_model: str, image_model: str):
    return {
        "provider": "openai",
        "api_key": api_key,
        "api_base": api_base,
        "text_model": text_model,
        "image_model": image_model,
    }


def test_get_ai_service_uses_switched_account_and_never_reuses_previous(monkeypatch):
    ai_service_manager.clear_ai_service_cache()

    created = []

    class FakeTextProvider:
        def __init__(self, api_key=None, api_base=None, model=None, provider_routing=None):
            self.api_key = api_key
            self.api_base = api_base
            self.model = model
            created.append(("text", api_key, api_base, model))

    class FakeImageProvider:
        def __init__(self, api_key=None, api_base=None, model=None, provider_routing=None, modalities=None):
            self.api_key = api_key
            self.api_base = api_base
            self.model = model

    class FakeAIService:
        def __init__(self, text_provider, image_provider):
            self.text_provider = text_provider
            self.image_provider = image_provider

    monkeypatch.setattr(ai_service_manager, "OpenAITextProvider", FakeTextProvider)
    monkeypatch.setattr(ai_service_manager, "OpenAIImageProvider", FakeImageProvider)
    monkeypatch.setattr(ai_service_manager, "AIService", FakeAIService)

    cfg_a = _account_config("sk-account-A-fake", "https://api.deepseek.com", "deepseek-v4-pro", "deepseek-flash")
    cfg_b = _account_config("sk-account-B-fake", "https://openrouter.ai/api/v1", "deepseek/deepseek-v4-pro", "qwen/qwen3.7-flash")

    ai_service_manager.set_active_model_config(cfg_a)
    svc_a = ai_service_manager.get_ai_service(model_config=cfg_a)
    assert svc_a.text_provider.api_key == "sk-account-A-fake"
    assert svc_a.text_provider.model == "deepseek-v4-pro"

    # Switching to Account B must use Account B immediately.
    svc_b = ai_service_manager.get_ai_service(model_config=cfg_b)
    assert svc_b.text_provider.api_key == "sk-account-B-fake"
    assert svc_b.text_provider.model == "deepseek/deepseek-v4-pro"
    assert svc_b is not svc_a

    # Calling without model_config must NOT reuse Account A or Account B's dynamic config.
    fallback_sentinel = object()
    monkeypatch.setattr(ai_service_manager, "_ai_service_instance", fallback_sentinel)
    svc_none = ai_service_manager.get_ai_service()
    assert svc_none is fallback_sentinel


def test_refine_outline_endpoint_uses_request_model_config_after_account_switch(client, monkeypatch):
    from controllers import project_controller

    ai_service_manager.clear_ai_service_cache()

    create_resp = client.post("/api/projects", json={
        "creation_type": "outline",
        "outline": [{"title": "封面", "points": ["要点"]}],
    })
    assert create_resp.status_code == 201
    project_id = create_resp.get_json()["data"]["project_id"]

    used_configs = []

    class FakeAIService:
        def __init__(self, cfg):
            self.cfg = cfg

        def refine_outline(self, current_outline, user_requirement, project_context, previous_requirements=None, language="zh"):
            used_configs.append(self.cfg)
            return [{"title": "封面（已改）", "points": ["新要点"]}]

        def flatten_outline(self, outline):
            return list(outline)

    monkeypatch.setattr(
        project_controller,
        "get_ai_service",
        lambda force_new=False, model_config=None: FakeAIService(model_config),
    )

    cfg_a = _account_config("sk-account-A-fake", "https://api.deepseek.com", "deepseek-v4-pro", "deepseek-flash")
    cfg_b = _account_config("sk-account-B-fake", "https://openrouter.ai/api/v1", "deepseek/deepseek-v4-pro", "qwen/qwen3.7-flash")

    r1 = client.post(f"/api/projects/{project_id}/refine/outline", json={
        "user_requirement": "第一轮修改",
        "language": "zh",
        "model_config": cfg_a,
    })
    assert r1.status_code == 200

    r2 = client.post(f"/api/projects/{project_id}/refine/outline", json={
        "user_requirement": "切换账户后修改",
        "language": "zh",
        "model_config": cfg_b,
    })
    assert r2.status_code == 200

    assert len(used_configs) == 2
    assert used_configs[0]["api_key"] == "sk-account-A-fake"
    assert used_configs[1]["api_key"] == "sk-account-B-fake"
    assert used_configs[1]["text_model"] == "deepseek/deepseek-v4-pro"
