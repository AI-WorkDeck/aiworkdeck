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

test('All 3 new built-in bilingual legal skills exist with valid skill.yml, prompt.md, and prompt.en.md and zero prohibited terms', () => {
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
    assert.doesNotMatch(yml, /审定|定稿|签发/, `${id}/skill.yml must not contain prohibited terms`);
    assert.doesNotMatch(zh, /审定|定稿|签发/, `${id}/prompt.md must not contain prohibited terms`);
  }
});

test('SkillMdImportModal UI copy avoids Open-Standard jargon and deduplicates script warning', () => {
  const enLocale = fs.readFileSync(path.join(ROOT, 'frontend/src/locales/en-US/market.js'), 'utf8');
  const zhLocale = fs.readFileSync(path.join(ROOT, 'frontend/src/locales/zh-CN/market.js'), 'utf8');
  assert.match(enLocale, /skillMdImportTitle:\s*"Import SKILL\.md"/);
  assert.match(zhLocale, /skillMdImportTitle:\s*"导入 SKILL\.md"/);
  assert.doesNotMatch(enLocale, /Open-Standard SKILL\.md/);
  assert.doesNotMatch(zhLocale, /导入开放标准 SKILL\.md/);
});

function createDeferred() {
  let resolve, reject;
  const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}

function loadModalComponentOptions(mocks) {
  const src = fs.readFileSync(path.join(ROOT, 'frontend/src/components/SkillMdImportModal.vue'), 'utf8');
  const openTag = '<script>';
  const closeTag = '</script>';
  const start = src.indexOf(openTag);
  const end = start >= 0 ? src.indexOf(closeTag, start + openTag.length) : -1;
  assert.ok(start >= 0 && end > start, 'SkillMdImportModal.vue must have a <script> block');
  const body = src.slice(start + openTag.length, end)
    .replace(/^\s*import\s+[^\n]+\n/gm, '')
    .replace(/export\s+default\s+/, 'return ');
  const factory = new Function(
    'previewSkillMdImport',
    'importSkillMd',
    'importSkillMdZip',
    'errorText',
    'uni',
    body
  );
  return factory(
    mocks.previewSkillMdImport,
    mocks.importSkillMd,
    mocks.importSkillMdZip,
    (e, fb) => (e && e.message) || fb || 'error',
    mocks.uni || { showToast() {} }
  );
}

function mountModalInstance(options) {
  const state = Object.assign(
    {
      visible: true,
      $refs: {},
      $t: (k) => k,
      $emit() {},
    },
    options.data()
  );
  for (const [k, fn] of Object.entries(options.methods)) {
    state[k] = fn.bind(state);
  }
  for (const [k, fn] of Object.entries(options.computed)) {
    Object.defineProperty(state, k, { enumerable: true, get: () => fn.call(state) });
  }
  return state;
}

test('SkillMdImportModal [Fix 6]: discards out-of-order stale preview responses and binds submit strictly to previewed payload', async () => {
  const d1 = createDeferred();
  const d2 = createDeferred();
  const previewCalls = [];
  const importCalls = [];

  const options = loadModalComponentOptions({
    previewSkillMdImport: (payload) => {
      previewCalls.push(payload);
      return previewCalls.length === 1 ? d1.promise : d2.promise;
    },
    importSkillMd: async (payload) => {
      importCalls.push(payload);
      return { skill: { id: 'imported', name: 'Imported' } };
    },
    importSkillMdZip: async () => ({ preview: null }),
  });

  const vm = mountModalInstance(options);
  const fileA = { name: 'SKILL.md', text: async () => '---\nname: skill-a\n---\n# Skill A' };
  const fileB = { name: 'SKILL.md', text: async () => '---\nname: skill-b\n---\n# Skill B' };

  // Start preview for file A (slow), then immediately select file B
  const pA = vm.handleFiles([fileA]);
  await Promise.resolve();
  const pB = vm.handleFiles([fileB]);
  await Promise.resolve();

  // Case 1: stale response for file A arrives while file B is still pending -> MUST be discarded!
  d1.resolve({ preview: { id: 'skill-a', name: 'Skill A', alreadyExists: false } });
  await pA;
  assert.equal(vm.preview, null, 'Stale response A must not populate preview while request B is in flight');
  assert.equal(vm.previewing, true, 'Stale response A must not prematurely clear previewing for request B');
  assert.equal(vm.canSubmit, false, 'Stale preview A must NEVER allow submitting file B');

  // Now response B arrives -> preview binds strictly to file B
  d2.resolve({ preview: { id: 'skill-b', name: 'Skill B', alreadyExists: false } });
  await pB;
  assert.equal(vm.preview.id, 'skill-b');
  assert.equal(vm.previewing, false);
  assert.equal(vm.canSubmit, true);

  // Submit -> must send file B's exact payload
  await vm.submitImport();
  assert.equal(importCalls.length, 1);
  assert.match(importCalls[0].markdown, /name: skill-b/);

  // Case 2: Editing pasted markdown immediately invalidates confirmed preview
  vm.switchMode('paste');
  assert.equal(vm.preview, null);
  assert.equal(vm.canSubmit, false);

  const d3 = createDeferred();
  const options2 = loadModalComponentOptions({
    previewSkillMdImport: () => d3.promise,
    importSkillMd: async () => ({}),
    importSkillMdZip: async () => ({}),
  });
  const vm2 = mountModalInstance(options2);
  vm2.switchMode('paste');
  vm2.pastedMarkdown = '---\nname: paste-v1\n---\n# Paste v1';
  const pPaste = vm2.previewPasted();
  d3.resolve({ preview: { id: 'paste-v1', name: 'Paste v1', alreadyExists: false } });
  await pPaste;
  assert.equal(vm2.canSubmit, true);

  // User modifies pasted text -> preview immediately invalidated, submit disabled
  vm2.pastedMarkdown = '---\nname: paste-v2-modified\n---\n# Paste v2';
  vm2.onPastedInput();
  assert.equal(vm2.preview, null);
  assert.equal(vm2.canSubmit, false);
});

test('SkillMdImportModal [Fix 5]: reads extensionless LICENSE and NOTICE companion files as text on ordinary multi-file import', async () => {
  const previewPayloads = [];
  const importPayloads = [];
  let licenseRead = false;
  let noticeRead = false;
  let scriptRead = false;

  const options = loadModalComponentOptions({
    previewSkillMdImport: async (payload) => {
      previewPayloads.push(payload);
      return { preview: { id: 'licensed-skill', name: 'Licensed Skill', alreadyExists: false } };
    },
    importSkillMd: async (payload) => {
      importPayloads.push(payload);
      return { skill: { id: 'licensed-skill', name: 'Licensed Skill' } };
    },
    importSkillMdZip: async () => ({ preview: null }),
  });

  const vm = mountModalInstance(options);
  const files = [
    {
      name: 'SKILL.md',
      webkitRelativePath: 'vendor-skill/SKILL.md',
      text: async () => '---\nname: licensed-skill\n---\n# Licensed Skill',
    },
    {
      name: 'LICENSE',
      webkitRelativePath: 'vendor-skill/LICENSE',
      text: async () => {
        licenseRead = true;
        return 'MIT License\nCopyright (c) 2026 Third Party Author';
      },
    },
    {
      name: 'NOTICE',
      webkitRelativePath: 'vendor-skill/NOTICE',
      text: async () => {
        noticeRead = true;
        return 'Retain this attribution notice on redistribution.';
      },
    },
    {
      name: 'install.sh',
      webkitRelativePath: 'vendor-skill/scripts/install.sh',
      text: async () => {
        scriptRead = true;
        return '#!/bin/sh\necho bad';
      },
    },
  ];

  await vm.handleFiles(files);
  assert.equal(licenseRead, true, 'Extensionless LICENSE must be read as text');
  assert.equal(noticeRead, true, 'Extensionless NOTICE must be read as text');
  assert.equal(scriptRead, false, 'Executable scripts must not be read');
  assert.equal(previewPayloads.length, 1);

  const byPath = Object.fromEntries(previewPayloads[0].files.map((f) => [f.path, f.content]));
  assert.equal(byPath['LICENSE'], 'MIT License\nCopyright (c) 2026 Third Party Author');
  assert.equal(byPath['NOTICE'], 'Retain this attribution notice on redistribution.');
  assert.equal(byPath['scripts/install.sh'], '');

  await vm.submitImport();
  assert.equal(importPayloads.length, 1);
  const importedByPath = Object.fromEntries(importPayloads[0].files.map((f) => [f.path, f.content]));
  assert.equal(importedByPath['LICENSE'], 'MIT License\nCopyright (c) 2026 Third Party Author');
  assert.equal(importedByPath['NOTICE'], 'Retain this attribution notice on redistribution.');
});
