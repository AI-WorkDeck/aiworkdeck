// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// POLISH Q8 (Marketplace header) and Q7 (built-in workflow editor, EN).
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')
const pane = read('../../src/components/MarketPane.vue')
const back = read('../../src/utils/globalBack.js')
const editor = read('../../src/components/BuiltinWorkflowEditor.vue')

test('Q8: no custom property is defined as itself (that made the watermark a solid dark "E")', () => {
  for (const m of pane.matchAll(/(--awd-[\w-]+)\s*:\s*var\(\s*(--awd-[\w-]+)\s*\)/g)) {
    assert.notEqual(m[1], m[2], `${m[1]} refers to itself`)
  }
  assert.match(pane, /--awd-hero-watermark-color: rgba\(255, 255, 255, 0\.035\)/)
})

test('Q8: the eyebrow is readable on the hero, the search box fits its placeholder', () => {
  const eyebrow = pane.slice(pane.indexOf('.eyebrow-text {'), pane.indexOf('}', pane.indexOf('.eyebrow-text {')))
  assert.match(eyebrow, /color: var\(--awd-text-on-accent\)/)
  const box = pane.slice(pane.indexOf('.search-box {'), pane.indexOf('}', pane.indexOf('.search-box {')))
  assert.match(box, /width: 420px/)
})

test('Q8: the full Marketplace page has its own Back, so the global back pill stays off', () => {
  assert.match(back, /'pages\/plugin-market\/plugin-market'/)
})

test('Q7: editor textareas wrap at word boundaries; version badge never truncates to "System Def…"', () => {
  const ta = editor.slice(editor.indexOf('.bw-textarea {'), editor.indexOf('}', editor.indexOf('.bw-textarea {')))
  assert.match(ta, /word-break: normal/)
  const badge = editor.slice(editor.indexOf('.bw-workflow-tab-ver {'), editor.indexOf('}', editor.indexOf('.bw-workflow-tab-ver {')))
  assert.doesNotMatch(badge, /max-width: 72px/)
  assert.match(badge, /flex-shrink: 0/)
})
