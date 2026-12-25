// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1907：提交成功后的结果页按 Esc、点遮罩都关不掉，遮罩挡住整个工作台。
// 草稿（form）保持模态，免得误触丢稿；结果页与「我的反馈」只读，Esc 与点外部即可关闭。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { join, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { canDismissFeedback } from '../../src/utils/feedbackDismiss.js'

const SRC = join(dirname(fileURLToPath(import.meta.url)), '../../src')
const WIDGET = readFileSync(join(SRC, 'components/FeedbackWidget.vue'), 'utf8')

test('结果页与我的反馈可 Esc/点外部关闭；草稿与提交中不行', () => {
  assert.equal(canDismissFeedback('result', false), true)
  assert.equal(canDismissFeedback('mine', false), true)
  assert.equal(canDismissFeedback('form', false), false)
  assert.equal(canDismissFeedback('result', true), false)
})

test('遮罩只认点在遮罩本身（.self），点面板内部不关', () => {
  assert.match(WIDGET, /class="awdfb-mask awd-scrim"[^>]*@click\.self="dismissOutside"/)
})

test('Esc 监听随面板开关挂上/摘掉，卸载时也摘掉', () => {
  assert.match(WIDGET, /addEventListener\('keydown', this\._onKeydown\)/)
  assert.ok((WIDGET.match(/removeEventListener\('keydown', this\._onKeydown\)/g) || []).length >= 1)
  assert.match(WIDGET, /e\.key === 'Escape'/)
})
