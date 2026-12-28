// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'

// Exact built-in prompts in blank-16x9.pptx and the pinned LOWA runtime. These are
// template UI labels, not slide content. Do not apply this list to slides/notes.
const prompts = new Set([
  '8/1/2011', '<#>', '‹#›', '<日期/时间>', '<编号>', '<页脚>', 'Footer',
  'Click to edit Master subtitle style', 'Click to edit Master text styles', 'Click to edit Master title style',
  'Second level', 'Third level', 'Fourth level', 'Fifth level',
  '单击以编辑标题文本格式', '点击以编辑提纲文本格式',
  '第二提纲级别', '第三提纲级别', '第四提纲级别', '第五提纲级别', '第六提纲级别', '第七提纲级别',
])

/** Only for preservation-pptx.py's fixture, never an allowance for other decks.
 * Known baseline: one master expands to eleven; custom master prompt disappears
 * on save 1 and custom layout prompt on save 2. A fix MUST fail this pin so that
 * it is removed alongside the fix. Every other authored string/count is strict.
 * Tracking: private development card 2899; no production code is changed here.
 */
export function assertFixtureMasterText(snapshot, saveNumber) {
  assert.ok([0, 1, 2].includes(saveNumber))
  const counts = {}
  for (const [name, paragraphs] of Object.entries(snapshot.parts)) {
    if (!/^ppt\/(slideMasters|slideLayouts)\//.test(name)) continue
    counts[name] = {}
    for (const text of paragraphs) {
      if (!prompts.has(text)) counts[name][text] = (counts[name][text] || 0) + 1
    }
  }
  const expected = {}
  for (let n = 1; n <= 11; n++) {
    expected[`ppt/slideLayouts/slideLayout${n}.xml`] = {}
    if (saveNumber > 0 || n === 1) expected[`ppt/slideMasters/slideMaster${n}.xml`] = {
      '合成律所 master firm': 1, '自定义页脚 master footer': 1,
    }
  }
  const layoutPart = saveNumber === 0 ? 'ppt/slideLayouts/slideLayout1.xml' : 'ppt/slideMasters/slideMaster1.xml'
  Object.assign(expected[layoutPart], { '合成律所 layout firm': 1, '自定义页脚 layout footer': 1 })
  if (saveNumber === 0) expected['ppt/slideMasters/slideMaster1.xml']['自定义提示 master prompt'] = 1
  if (saveNumber < 2) expected[layoutPart]['自定义提示 layout prompt'] = 1
  assert.deepEqual(counts, expected, `fixture master/layout text after save ${saveNumber}; review card 2899 if fixed`)
}

export function presentationStories(snapshot) {
  return Object.fromEntries(Object.entries(snapshot.parts)
    .filter(([name]) => !/^ppt\/(slideMasters|slideLayouts)\//.test(name)))
}
