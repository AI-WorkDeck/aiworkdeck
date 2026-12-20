// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';

const ROOT = path.resolve(import.meta.dirname, '../../..');

test('SkillMdImportModal uses native button via uni-h5 dynamic component, zero hardcoded Chinese, and safe preview/import wiring', () => {
  const src = fs.readFileSync(path.join(ROOT, 'frontend/src/components/SkillMdImportModal.vue'), 'utf8');
  assert.match(src, /previewSkillMdImport/);
  assert.match(src, /importSkillMd/);
  assert.match(src, /importSkillMdZip/);
  assert.match(src, /skippedScripts/);
  assert.match(src, /skillMdSafetyNote/);
  assert.match(src, /skillMdOverwritePrompt/);
  assert.doesNotMatch(src, /<button[\s>]/, 'uni-h5 components must use <component :is="\'button\'">');
  const template = src.match(/<template>([\s\S]*?)<\/template>/)?.[1] || '';
  const nonCommentLines = template
    .split('\n')
    .filter((line) => !line.trim().startsWith('<!--') && !line.trim().endsWith('-->'))
    .join('\n');
  assert.doesNotMatch(nonCommentLines, /[\u4e00-\u9fff]/, 'Template must not contain hardcoded Chinese text');
});

test('MarketSidebarPanel, MarketDetailPane, and MarketPane expose Import/Export SKILL.md entry points and provenance', () => {
  const sidebar = fs.readFileSync(path.join(ROOT, 'frontend/src/components/MarketSidebarPanel.vue'), 'utf8');
  assert.match(sidebar, /SkillMdImportModal/);
  assert.match(sidebar, /market\.importSkillMdBtn/);
  assert.match(sidebar, /importedFormat === 'skill-md'/);

  const detail = fs.readFileSync(path.join(ROOT, 'frontend/src/components/MarketDetailPane.vue'), 'utf8');
  assert.match(detail, /exportSkillMd/);
  assert.match(detail, /market\.exportSkillMdBtn/);
  assert.match(detail, /market\.kvProvenance/);
  assert.match(detail, /market\.sourceImportedSkillMd/);
  assert.match(detail, /installedInfo\.importedFormat === 'skill-md'/);

  const pane = fs.readFileSync(path.join(ROOT, 'frontend/src/components/MarketPane.vue'), 'utf8');
  assert.match(pane, /SkillMdImportModal/);
  assert.match(pane, /market\.importSkillMdBtn/);
});

test('All 3 new built-in bilingual legal skills exist with valid skill.yml, prompt.md, and prompt.en.md', () => {
  for (const id of ['citation-hallucination-audit', 'closing-cp-checklist', 'deal-issues-list']) {
    const dir = path.join(ROOT, 'backend/skills', id);
    const yml = fs.readFileSync(path.join(dir, 'skill.yml'), 'utf8');
    const zh = fs.readFileSync(path.join(dir, 'prompt.md'), 'utf8');
    const en = fs.readFileSync(path.join(dir, 'prompt.en.md'), 'utf8');
    assert.match(yml, new RegExp(`^id:\\s*${id}$`, 'm'));
    assert.match(yml, /zh-CN/);
    assert.match(yml, /en-US/);
    assert.match(yml, /tool_policy:\s*passthrough/);
    assert.match(zh, /不构成法律意见/);
    assert.match(en, /does not constitute legal advice/i);
  }
});
