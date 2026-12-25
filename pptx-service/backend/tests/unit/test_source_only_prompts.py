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
