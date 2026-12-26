# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""generate_json 只取第一份完整的 JSON 数组或对象（dev-board#2879）。

qwen3.8-max 写大纲时会把最外层 ] 数错：多一个（json 报 Extra data）或少一个（数组没收尾）。
多一个要能取回完整的大纲；少一个、被截断、或多出的 ] 落在中间时必须失败并走原有重试。
"""
import json

import pytest

from services.ai_service import AIService, parse_first_json

PAGES = [
    {"title": "案件简报", "points": ["原告：甲公司", "被告：乙公司"]},
    {"title": "基本情况", "points": ["合同金额：100万元"]},
    {"title": "下一步", "points": ["补充验收记录"]},
]
OUTLINE = json.dumps(PAGES, ensure_ascii=False)


class FakeTextProvider:
    def __init__(self, text):
        self.text = text
        self.calls = 0

    def generate_text(self, prompt, thinking_budget=0):
        self.calls += 1
        return self.text

    def generate_with_image(self, prompt, image_path, thinking_budget=0):
        self.calls += 1
        return self.text


def service(text):
    svc = AIService.__new__(AIService)
    svc.text_provider = FakeTextProvider(text)
    svc._get_text_thinking_budget = lambda: 0
    return svc


@pytest.mark.parametrize("text", [
    OUTLINE,
    OUTLINE + "\n以上是大纲，共三页。",
    "```json\n" + OUTLINE + "\n```",
    "好的，下面是大纲：\n```json\n" + OUTLINE + "\n```\n如需调整请告诉我。",
    # 真实样本改写：qwen3.8-max 原文以 "]}]]" 收尾，多一个 ]
    OUTLINE + "]",
    # 原来的 .strip("```json") 按字符剥，会把结尾说明里的 j/s/o/n 字母吃掉，围栏留在中间
    "```json\n" + OUTLINE + "\n```\nOutline in json",
])
def test_generate_json_returns_first_complete_outline(text):
    svc = service(text)
    assert svc.generate_json("prompt") == PAGES
    assert svc.text_provider.calls == 1


@pytest.mark.parametrize("text", [
    # 真实样本改写：原文以 "]}" 收尾，少最外层 ]
    OUTLINE[:-1],
    # 被截断在字符串中间
    OUTLINE[:40],
    # 多出的 ] 落在中间：只取第一份会悄悄丢掉第三页
    json.dumps(PAGES[:2], ensure_ascii=False) + ", " + json.dumps(PAGES[2], ensure_ascii=False) + "]",
    # 后面又跟一份数组：分不清哪份是大纲，按丢页处理，重试
    OUTLINE + "\n" + json.dumps([{"title": "另一份", "points": []}], ensure_ascii=False),
    # 字符串数组（页面描述）多出的 ] 落在中间：只取第一份会悄悄丢掉第三页
    '["页1描述", "页2描述"], "页3描述"]',
    '["页1", "页2"]\n["页3"]',
    # 说明文字里的方括号本身是合法 JSON：不能把它当成结果
    '共 [3] 页，如下：\n```json\n["页1", "页2", "页3"]\n```',
    '参考资料 [] 之后：["a", "b"]',
    # 中间多一个 ] 又恰好在逗号后截断
    '["页1", "页2"],\n',
    "抱歉，无法生成大纲。",
    "",
])
def test_generate_json_incomplete_or_ambiguous_fails_after_retries(text):
    svc = service(text)
    with pytest.raises(json.JSONDecodeError):
        svc.generate_json("prompt")
    assert svc.text_provider.calls == 3


def test_generate_json_with_image_uses_same_parsing():
    assert service("```json\n" + OUTLINE + "]\n```").generate_json_with_image("p", "x.png") == PAGES
    svc = service(OUTLINE[:-1])
    with pytest.raises(json.JSONDecodeError):
        svc.generate_json_with_image("p", "x.png")
    assert svc.text_provider.calls == 3


def test_parse_first_json_string_array_with_extra_bracket():
    assert parse_first_json('["页1", "页2", "页3"]]') == ["页1", "页2", "页3"]
    assert parse_first_json('```json\n["页1", "页2"]\n```\n共两页。') == ["页1", "页2"]


def test_parse_first_json_object_and_nested_values():
    assert parse_first_json('说明 {"a": [1, {"b": "json"}]} 结束') == {"a": [1, {"b": "json"}]}
