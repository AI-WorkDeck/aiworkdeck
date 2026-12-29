// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 计划模式的续轮（dev-board#1978）：PLAN 模式后端只下发只读工具。计划卡「执行」以 AGENT 起跑，
// 输入框却仍停在 PLAN；执行中弹出的问题卡（含破坏性确认）与「继续」若按输入框模式回发，
// 续轮就成了 PLAN、写不了任何东西。续轮必须沿用上一轮实际发出的模式。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const SRC = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')

function slice(from, to) {
  const i = SRC.indexOf(from)
  assert.ok(i >= 0, `找不到 ${from}`)
  const j = SRC.indexOf(to, i)
  assert.ok(j > i, `找不到 ${to}`)
  return SRC.slice(i, j)
}

test('sendMessage 记下实际发出的模式，continuationMode 优先用它', () => {
  const code = slice('let lastRunMode', 'const refreshDecisionAssistPreference')
  const sent = []
  const make = new Function('currentModeId', 'sendAgentMessage', 'syncDecisionAssistPreference', 'decisionAssistState', 'props', 'beginPptTurn',
    `${code}; return { sendMessage, continuationMode }`)
  const currentModeId = { value: 'PLAN' }
  const api = make(currentModeId, (o) => sent.push(o), () => false, { ownerStillCurrent: () => true }, {}, (id) => id)
  assert.equal(api.continuationMode(), 'PLAN', '还没发过：退回输入框模式')
  api.sendMessage({ prompt: 'proceed', mode: 'AGENT' })
  assert.equal(sent[0].mode, 'AGENT')
  assert.equal(api.continuationMode(), 'AGENT', '计划卡「执行」之后的续轮应沿用 AGENT')
  api.sendMessage({ prompt: 'x', mode: 'PLAN' })
  assert.equal(api.continuationMode(), 'PLAN')
})

test('问题卡回答与「继续」都按 continuationMode 发送', () => {
  const answer = slice('handleQuestionAnswer: async (option) => {', '// Upload Dialog')
  assert.doesNotMatch(answer, /mode:\s*currentModeId\.value/)
  assert.equal((answer.match(/mode:\s*continuationMode\(\)/g) || []).length, 2)
  const cont = slice('const continueAnswer = async', 'const markDocumentChangedSinceCut')
  assert.match(cont, /mode:\s*continuationMode\(\)/)
})
