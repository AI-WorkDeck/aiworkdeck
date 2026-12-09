// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2115 (QA N19): the Charts conversation never shows pipeline internals to the lawyer.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { humanizeChartsInternals } from '../../src/utils/chartsInternalNames.js'

const EN = { workingFile: 'working notes', check: 'an automatic check' }
const ZH = { workingFile: '中间结果', check: '自动核对' }

test('QA N19 narration: file names, check codes and file ids become plain words', () => {
  const out = humanizeChartsInternals('I need scope.txt to write verdicts.json; check_classify failed for 起诉状.docx (fileId=69).', EN)
  assert.equal(out, 'I need working notes to write working notes; an automatic check failed for 起诉状.docx.')
  assert.equal(humanizeChartsInternals('已提交 parts.json，check_head_subsequence 未通过（fileId: 69）', ZH), '已提交 中间结果，自动核对 未通过')
})

test('folder IDs are dropped from the delivery note (B5-2132)', () => {
  assert.equal(humanizeChartsInternals('A folder named "时间轴" already exists (folder 152). I will use another name.', EN),
    'A folder named "时间轴" already exists. I will use another name.')
  assert.equal(humanizeChartsInternals('已存在同名文件夹（文件夹 152）。', EN), '已存在同名文件夹。')
  assert.equal(humanizeChartsInternals('saved (folderId=152).', EN), 'saved.')
  assert.equal(humanizeChartsInternals('The folder 2025 timeline is ready.', EN), 'The folder 2025 timeline is ready.')
})

test('ordinary text and real document names are untouched', () => {
  for (const s of ['起诉状.docx', 'The parts of the timeline are ready.', 'Please check the items below.', '证据清单.json 已上传']) {
    assert.equal(humanizeChartsInternals(s, EN), s)
  }
  assert.equal(humanizeChartsInternals('', EN), '')
  assert.equal(humanizeChartsInternals(null, EN), null)
})

test('wiring: the panel runs every model text through both guards with localized labels', () => {
  const panel = readFileSync(new URL('../../src/components/LitigationVisualPanel.vue', import.meta.url), 'utf8')
  assert.match(panel, /humanizeChartsInternals\(humanizeToolNames\(/)
  assert.ok(panel.includes("this.$t('panels.litInternalWorkingFile')") && panel.includes("this.$t('panels.litInternalCheck')"))
})
