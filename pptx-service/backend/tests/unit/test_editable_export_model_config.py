# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""
dev-board#2863: the editable export runs in a background thread, so the AI account chosen
for this request must travel with the task all the way to text styling and background redraw.
"""

import os

from PIL import Image


def test_editable_export_uses_the_model_config_of_this_request(client, app, monkeypatch):
    from models import Page, Task, db
    from services import ai_service_manager, export_service, task_manager as tm
    from services import image_editability

    created = client.post("/api/projects", json={
        "creation_type": "outline",
        "outline": [{"title": "封面", "points": ["要点"]}],
    })
    project_id = created.get_json()["data"]["project_id"]
    page = Page.query.filter_by(project_id=project_id).first()
    if page is None:
        page = Page(project_id=project_id, order_index=0)
        db.session.add(page)
    Image.new("RGB", (160, 90), "white").save(os.path.join(app.config["UPLOAD_FOLDER"], "slide.png"))
    page.generated_image_path = "slide.png"
    db.session.commit()

    service = object()
    asked = []

    def fake_get_ai_service(force_new=False, model_config=None):
        asked.append(model_config)
        return service

    monkeypatch.setattr(ai_service_manager, "get_ai_service", fake_get_ai_service)

    styled_with = []
    monkeypatch.setattr(
        image_editability.TextAttributeExtractorFactory, "create_caption_model_extractor",
        staticmethod(lambda ai_service=None, **_: styled_with.append(ai_service)))

    redrawn_with = []

    class Stop(Exception):
        pass

    def fake_defaults(*_, ai_service=None, **__):
        redrawn_with.append(ai_service)
        raise Stop("far enough")

    monkeypatch.setattr(image_editability.ServiceConfig, "from_defaults", staticmethod(fake_defaults))

    # Run the task in place instead of on the pool.
    monkeypatch.setattr(tm.task_manager, "submit_task", lambda task_id, func, **kw: func(task_id, **kw))

    config = {"provider": "openai", "api_key": "sk-account-B-fake",
              "api_base": "https://api.example.com/v1", "text_model": "t", "image_model": "i"}
    response = client.post(f"/api/projects/{project_id}/export/editable-pptx", json={"model_config": config})

    assert response.status_code in (200, 202), response.get_json()
    assert asked == [config]
    assert styled_with == [service]
    assert redrawn_with == [service], Task.query.first().error_message
