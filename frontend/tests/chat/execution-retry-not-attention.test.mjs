// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2086（巡检 1203-1310）：插图前两次调用失败、随后同一工具重试成功，文档已插好图，
// 过程卡却仍是红色「2 个操作 · 需要注意」。失败之后同名工具成功了，就不再把整轮标成需要注意。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { hasUnrecoveredError, toolNameOf } from '../../src/utils/executionErrors.js'

const tool = (code, status) => ({ type: 'tool', code, status })

test('a failure retried successfully by the same tool does not need attention (the patrol case)', () => {
  const procs = [
    { items: [tool('doc_insert_image({"fileId": 12})', 'error')] },
    { items: [tool('list_tools()', 'success'), tool('doc_insert_image({"fileId": 12, "width": 400})', 'error')] },
    { items: [tool('doc_insert_image({"fileId": 12, "width": 300})', 'success')] },
  ]
  assert.equal(hasUnrecoveredError(procs), false)
})

test('a failure that nothing recovered still needs attention', () => {
  assert.equal(hasUnrecoveredError([{ items: [tool('doc_insert_image({})', 'error'), tool('list_tools()', 'success')] }]), true)
  // 成功在失败之前，不算挽回
  assert.equal(hasUnrecoveredError([{ items: [tool('doc_find_replace({})', 'success'), tool('doc_find_replace({})', 'error')] }]), true)
  // 换了别的工具成功，不算同一目标达成
  assert.equal(hasUnrecoveredError([{ items: [tool('doc_insert_image({})', 'error'), tool('doc_insert_at_cursor({})', 'success')] }]), true)
  // 非工具项的失败照旧标红
  assert.equal(hasUnrecoveredError([{ items: [{ type: 'text', status: 'error' }] }]), true)
  // 认不出工具名的失败不猜
  assert.equal(hasUnrecoveredError([{ items: [tool('', 'error'), tool('', 'success')] }]), true)
})

test('no failure, no attention; wps_ aliases count as the same tool', () => {
  assert.equal(hasUnrecoveredError([{ items: [tool('doc_get_document_text()', 'success')] }]), false)
  assert.equal(hasUnrecoveredError([]), false)
  assert.equal(toolNameOf('wps_insert_image({})'), 'doc_insert_image')
  assert.equal(hasUnrecoveredError([{ items: [tool('wps_insert_image({})', 'error'), tool('doc_insert_image({})', 'success')] }]), false)
})

test('the chat bubble marks a turn red through this rule', () => {
  const src = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  assert.match(src, /const hasError = entry => entry\.type === 'execution' && \(missedIn\(entry\)\.length > 0 \|\| hasUnrecoveredError\(entry\.procs\)\)/)
})
