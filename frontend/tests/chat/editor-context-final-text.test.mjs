// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2127：对话上下文读编辑器正文/选区要按最终文本语义，修订删除的字不能当现行文本进上下文。
// 真引擎验证见 tests/lowa-e2e/chat-context-final-text.mjs；这里钉住宿主一侧确实要了最终文本。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readEditorChatContext } from '../../src/utils/chatEditorContext.js'

// 与 worker 相同的分流：带 __agent 的读走最终文本；不带的读默认内联视图，删除的字还在正文里。
function fakeEngine() {
  const calls = []
  const inline = '甲方应于十日内付款，逾期按日万分之五支付违约金。'
  const final = '甲方应于十日内付款。'
  const execute = async (action, params) => {
    calls.push([action, params])
    const text = params && params.__agent === true ? final : inline
    if (action === 'get_selection') return { success: true, text }
    if (action === 'get_document_text') return { success: true, paragraphs: [{ index: 0, text }, { index: 1, text: '第二条 其他。' }] }
    throw new Error('unexpected ' + action)
  }
  return { execute, calls }
}

test('tracked deletions do not reach the chat context as live text', async () => {
  const { execute, calls } = fakeEngine()
  const ctx = await readEditorChatContext(execute)
  assert.equal(ctx.documentText, '甲方应于十日内付款。\n第二条 其他。')
  assert.equal(ctx.selectionText, '甲方应于十日内付款。')
  assert.ok(!ctx.documentText.includes('违约金') && !ctx.selectionText.includes('违约金'))
  assert.deepEqual(calls.map(([a]) => a), ['get_selection', 'get_document_text'])
})

test('a failed read leaves only that part empty', async () => {
  const ctx = await readEditorChatContext(async action => {
    if (action === 'get_selection') throw new Error('engine busy')
    return { success: true, paragraphs: [{ text: '正文' }] }
  })
  assert.deepEqual(ctx, { selectionText: '', documentText: '正文' })
})
