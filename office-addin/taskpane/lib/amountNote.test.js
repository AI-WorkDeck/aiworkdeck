// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * dev-board#2810：金额提醒只给人看。窗格里它是消息上的单独字段，不进 msg.text
 * （正文、引文核对都从 text 取），重开会话时从历史里取回。
 */
import test from 'node:test'
import assert from 'node:assert/strict'

const store = new Map()
globalThis.localStorage = {
  getItem: (k) => (store.has(k) ? store.get(k) : null),
  setItem: (k, v) => { store.set(k, String(v)) },
  removeItem: (k) => { store.delete(k) }
}
// 存过盘的文档才会接着上次的会话
globalThis.Office = { context: { document: { url: 'file:///C:/cases/test.docx' } } }
globalThis.Word = { run: async (cb) => cb({ document: { body: { load() {}, text: '' } }, sync: async () => {} }) }

const { documentKey } = await import('./hostBridge.js')
const { activateSession, messages, input, send, stop } = await import('./chatSession.js')

const NOTE = '以下金额没有在文件里找到：2,265元。'
const json = (body, ok = true, status = 200) => ({ ok, status, json: async () => body })
const event = (name, data) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`

function openStream(chunks) {
  const queue = [...chunks]
  return { ok: true, status: 200, body: { getReader: () => ({
    read: () => (queue.length
      ? Promise.resolve({ done: false, value: new TextEncoder().encode(queue.shift()) })
      : new Promise(() => {}))
  }) } }
}

async function until(cond) {
  for (let i = 0; i < 300 && !cond(); i++) await new Promise((r) => setTimeout(r, 20))
  return cond()
}

async function open(name, history, chunks = [], projectId = '77') {
  globalThis.fetch = async (url) => {
    const u = String(url)
    if (u.includes('/api/ai/history')) return json(history)
    if (u.endsWith('/api/agent/conversations')) return json({ conversationId: 'conv-' + name })
    if (u.includes('/api/agent/connect/')) return openStream(chunks)
    if (u.endsWith('/api/agent/chat')) return json({ code: 0 })
    return json({}, false, 404)
  }
  await activateSession({ settings: { serverUrl: 'https://x.example', token: 'awdt_' + name }, projectId })
}

test('结束事件里的那一句是单独的字段，正文里没有', async () => {
  const original = globalThis.fetch
  try {
    await open('live', [])
    await stop()
    await open('live', [], [
      event('text_delta', { content: '<final>违约金为2,265元。</final>' }),
      event('bubble_end', { status: 'finished', amountNote: NOTE, answeredModel: 'Kimi K3' })
    ])
    input.value = '违约金多少'
    await send()
    const last = () => messages.value[messages.value.length - 1]
    assert.ok(await until(() => last() && last().role === 'assistant' && last().amountNote))
    assert.equal(last().amountNote, NOTE)
    assert.equal(last().answeredModel, 'Kimi K3')
    assert.equal(last().text.trim(), '违约金为2,265元。')
  } finally {
    await stop()
    globalThis.fetch = original
  }
})

test('重开会话仍看得到，正文里仍没有', async () => {
  const original = globalThis.fetch
  store.clear()
  store.set(`awd_addin_conv_word_78_${documentKey()}`, 'conv-old')
  try {
    await open('old', [
      { role: 'USER', content: '违约金多少' },
      { role: 'ASSISTANT', content: '<final>违约金为2,265元。</final>', amountNote: NOTE, answeredModel: 'Kimi K3' }
    ], [], '78')
    const last = messages.value[messages.value.length - 1]
    assert.equal(last.amountNote, NOTE)
    assert.equal(last.answeredModel, 'Kimi K3')
    assert.equal(last.text.trim(), '违约金为2,265元。')
  } finally {
    await stop()
    globalThis.fetch = original
  }
})
