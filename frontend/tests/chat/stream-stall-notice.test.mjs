// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2213: when the backend watchdog ends a stalled stream after part of the answer arrived, the user
// sees a catalogue notice in their own language (errors.streamInterrupted, with Retry/Continue), the partial
// text stays, and the backend's raw text ("Stream Error: Streaming response stalled ...", or its zh twin)
// never lands in the answer. Reloading history turns the stored marker into a locale key, not a literal.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync } from 'node:fs'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

const PART = 'First point: payment is due thirty days after acceptance.'
const PAYLOADS = {
  'en-US': 'Stream Error: Streaming response stalled for more than 180 seconds',
  'zh-CN': 'Stream Error: 流式响应停滞超过 180 秒',
}

function stream() {
  const s = buildAgentStreamFactory({ expose: 'handleEvent, createAssistantBubble, currentAssistantBubble' })
  const bubble = s.createAssistantBubble()
  bubble.isStreaming = true
  test.after(() => s.resetSSE())
  s.bubbles.value.push(bubble)
  s.currentAssistantBubble.value = bubble
  return { s, bubble }
}

for (const [lang, payload] of Object.entries(PAYLOADS)) {
  test(`watchdog stall after partial text (${lang} backend text): catalogue notice, partial kept, no raw text`, () => {
    const { s, bubble } = stream()
    s.handleEvent('text_delta', JSON.stringify({ content: '<final>' + PART }))
    s.handleEvent('error', payload)
    assert.equal(bubble.errorNotice && bubble.errorNotice.key, 'streamInterrupted')
    assert.ok(bubble.content.includes(PART), 'the partial answer stays: ' + bubble.content)
    assert.ok(!/Stream Error|stalled|停滞/.test(bubble.content), 'raw backend text must not reach the answer: ' + bubble.content)
    assert.equal(bubble.isStreaming, false, 'the spinner ends')
  })
}

// Review 2317 R3-1: zh-TW saves the Traditional form (backend LangText.of -> ZhHantConverter)
for (const marker of ['\n\n[Generation error, interrupted]', '\n\n[生成出错，已中断]', '\n\n[生成出錯，已中斷]']) {
  test(`history: stored marker ${JSON.stringify(marker.trim())} becomes a locale key, not text`, () => {
    const { s } = stream()
    const b = s.parseAssistantHistory(PART + marker)
    assert.equal(b.stopNotice, 'agentStream.stoppedWithError')
    assert.ok(!/Generation error|生成出错/.test(b.content), b.content)
  })
}

test('every locale carries both notices (no fallback to another language)', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(locales.length, 20)
  const zh = (await import(new URL('zh-CN/agentStream.js', dir))).default.stoppedWithError
  for (const loc of locales) {
    const stream = (await import(new URL(`${loc}/agentStream.js`, dir))).default
    const errors = (await import(new URL(`${loc}/errors.js`, dir))).default
    assert.ok(stream.stoppedWithError, `${loc}: agentStream.stoppedWithError`)
    assert.ok(JSON.stringify(errors).includes('"streamInterrupted"'), `${loc}: errors.streamInterrupted`)
    if (!loc.startsWith('zh')) assert.notEqual(stream.stoppedWithError, zh, `${loc}: not the Chinese text`)
  }
})

// Review 2317-r2 R2-1: a continue that failed on an account/generic error is saved as
// half answer + notice + interrupted marker; reloading must still read it as an interrupted answer.
test('history: a failed continue (half answer + notice + marker) still reads as interrupted', () => {
  const { s } = stream()
  const notice = '账户 Credits 余额不足，请充值后重试'
  const b = s.parseAssistantHistory('<final>' + PART + notice + '\n\n[生成出错，已中断]')
  assert.equal(b.stopNotice, 'agentStream.stoppedWithError')
  assert.ok(b.content.includes(PART) && b.content.includes(notice), b.content)
  assert.ok(!/生成出错/.test(b.content), b.content)
})

test('history: the zh-TW cancel marker becomes the stop notice, not text (R3-1)', () => {
  const { s } = stream()
  const b = s.parseAssistantHistory(PART + '\n\n[已中斷]')
  assert.equal(b.stopNotice, 'agentStream.stopConfirmed')
  assert.ok(!/已中斷/.test(b.content), b.content)
})
