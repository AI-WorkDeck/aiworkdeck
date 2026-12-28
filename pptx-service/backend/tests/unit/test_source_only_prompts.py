# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Outline and slide-text prompts tell the model to use only the supplied material and mark inferences."""
import importlib.util
from pathlib import Path
from types import SimpleNamespace

spec = importlib.util.spec_from_file_location('prompts_t', Path(__file__).parents[2] / 'services/prompts.py')
prompts = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prompts)


def context():
    return SimpleNamespace(reference_files_content=None, idea_prompt='Summarise the attached complaint',
                           creation_type='idea', outline_text=None, description_text=None)


def test_outline_prompt_keeps_to_the_source():
    text = prompts.get_outline_generation_prompt(context(), language='en')
    assert prompts.SOURCE_ONLY_RULE in text
    assert 'inferred' in text and '推断' in text


def test_slide_text_prompt_keeps_to_the_source():
    text = prompts.get_page_description_prompt(context(), [{'title': 'A'}], {'title': 'A'}, 2, language='zh')
    assert prompts.SOURCE_ONLY_RULE in text


def test_slide_picture_prompt_allows_no_extra_words():
    text = prompts.get_image_generation_prompt('Title: A\n- x', '1. A', 'A', language='en', page_index=2)
    assert prompts.IMAGE_TEXT_ONLY_RULE in text
    assert 'not one word more' in text and '一个字都不要多加' in text
    assert prompts.IMAGE_TEXT_ONLY_RULE in prompts.get_image_generation_prompt('t', 'o', 'c', has_template=False)


def test_slide_edit_adds_no_text_it_was_not_asked_for():
    assert '不要新增指令没有要求的任何文字' in prompts.get_image_edit_prompt('make the title red')
    assert '不要新增指令没有要求的任何文字' in prompts.get_image_edit_prompt('make the title red', 'Title: A')
