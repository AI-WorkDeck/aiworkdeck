// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/** 中途换到备用模型时，气泡下面写明回答是哪个模型写的；不进正文，重开对话仍在。 */
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

const read = (p) => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')

function finishedBubble(end) {
  const s = buildAgentStreamFactory({ expose: 'handleEvent, createAssistantBubble, currentAssistantBubble' })
  s.currentAssistantBubble.value = s.createAssistantBubble()
  s.handleEvent('text_delta', JSON.stringify({ content: '<final>好的。</final>' }))
  s.handleEvent('bubble_end', JSON.stringify({ status: 'finished', ...end }))
  return s.currentAssistantBubble.value
}

test('结束事件里的模型名落在单独的字段，不进正文；没换过模型时为空', () => {
  const bubble = finishedBubble({ answeredModel: 'Kimi K3' })
  assert.equal(bubble.answeredModel, 'Kimi K3')
  assert.equal(bubble.content.trim(), '好的。')
  assert.equal(finishedBubble({}).answeredModel, '')
})

test('气泡里看得到它，重开对话从历史里取回', () => {
  assert.match(read('components/AgentMessage/RootBubble.vue'), /<div v-if="bubble\.answeredModel"[^>]*>\{\{ \$t\('chat\.answeredByModel', \{ name: bubble\.answeredModel \}\) \}\}<\/div>/)
  assert.match(read('components/ChatInterface.vue'), /bubble\.answeredModel = msg\.answeredModel \|\| ''/)
})
