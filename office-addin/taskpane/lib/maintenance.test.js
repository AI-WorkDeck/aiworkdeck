// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Server maintenance in the task pane (dev-board#3198):
//   node --test office-addin/taskpane/lib/maintenance.test.js
import test, { afterEach, beforeEach } from 'node:test'
import assert from 'node:assert/strict'

const store = new Map()
globalThis.localStorage = {
  getItem: (k) => (store.has(k) ? store.get(k) : null),
  setItem: (k, v) => { store.set(k, String(v)) },
  removeItem: (k) => { store.delete(k) }
}
globalThis.Office = { context: { document: { url: 'file:///C:/cases/主合同.docx' } } }
globalThis.Word = {
  run: async (cb) => cb({ document: { body: { load() {}, text: '' } }, sync: async () => {} })
}

const chat = await import('./chatSession.js')
const { setAuthExpiredHandler, fetchMyProjects, postChat, createConversation } = await import('./api.js')
const { serverMaintenance, maintenanceText, retryMaintenance } = await import('./maintenance.js')
const { createSseConnection } = await import('./sse.js')
const { fetchQuote, createPull, saveToProject } = await import('./transfer.js')
const { t } = await import('./i18n.js')

const SETTINGS = { serverUrl: 'https://cloud.example', token: 'awdt_t' }
const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
const maintenance = (until = null) => json({ code: 503, maintenance: { until }, message: 'x' }, 503)

/** down: 'maintenance' | 'plain503' | 'denied' | '' ; streams: the open SSE bodies, close one to drop the line */
const server = { down: '', history: [], calls: [], streams: [] }
const realFetch = globalThis.fetch
let expired

beforeEach(() => {
  store.clear()
  Object.assign(server, { down: '', history: [], calls: [], streams: [] })
  expired = []
  setAuthExpiredHandler((token) => expired.push(token))
  globalThis.fetch = async (url) => {
    url = String(url)
    server.calls.push(url)
    if (server.down === 'maintenance') return maintenance()
    if (server.down === 'plain503') return json({ message: 'x' }, 503)
    if (server.down === 'denied') return json({ message: 'x' }, 401)
    if (url.includes('/api/ai/history')) return json(server.history)
    if (url.endsWith('/api/agent/conversations')) return json({ conversationId: 'conv-new' })
    if (url.includes('/api/agent/connect/')) {
      return new Response(new ReadableStream({ start(c) { server.streams.push(c) } }), { status: 200 })
    }
    if (url.includes('/api/ai/models')) return json({ models: [{ id: 'm', name: 'M' }], defaultModel: 'm' })
    if (url.endsWith('/api/projects/my')) return json([{ id: 1, name: 'P' }])
    return json({ status: 'ok' })
  }
})
afterEach(async () => {
  server.down = ''
  await retryMaintenance()
  await settle()
  chat.newConversation()
  await settle()
  await chat.stop()
  globalThis.fetch = realFetch
})

const settle = () => new Promise((resolve) => setTimeout(resolve, 20))
const connects = (id = '') => server.calls.filter((u) => u.includes('/api/agent/connect/' + id)).length

test('maintenance keeps the sign-in; 401 still means it expired', async () => {
  server.down = 'maintenance'
  await assert.rejects(fetchMyProjects(SETTINGS), (e) => Boolean(e.maintenance) && e.message === t('maintenance'))
  assert.deepEqual(expired, [])
  assert.equal(serverMaintenance.active, true)
  assert.equal(maintenanceText(), t('maintenance'))

  server.down = 'denied'
  await assert.rejects(fetchMyProjects(SETTINGS), (e) => !e.maintenance)
  assert.deepEqual(expired, ['awdt_t'])
  assert.equal(serverMaintenance.active, false, 'an ordinary answer ends the maintenance state')
})

test('a 503 without the maintenance object is an ordinary server error', async () => {
  server.down = 'plain503'
  await assert.rejects(fetchMyProjects(SETTINGS), (e) => !e.maintenance)
  assert.equal(serverMaintenance.active, false)
})

test('history is not shown as empty, and comes back with the line after recovery', async () => {
  store.set('awd_addin_token', SETTINGS.token)
  await chat.activateSession({ settings: SETTINGS, projectId: '41' })
  chat.newConversation()
  await settle()
  server.history = [{ role: 'USER', content: '旧问题' }, { role: 'ASSISTANT', content: '<final>旧回答</final>' }]

  server.down = 'maintenance'
  await chat.switchConversation('conv-old')
  assert.equal(chat.historyWaiting.value, true)
  assert.equal(chat.messages.value.length, 0)

  // Sending meanwhile must not start a fresh conversation over the old one
  chat.input.value = '新问题'
  await chat.send()
  assert.equal(chat.input.value, '新问题')
  assert.equal(chat.sendFailed.value, true)

  server.down = ''
  const before = connects()
  await retryMaintenance()
  await settle()
  assert.equal(chat.historyWaiting.value, false)
  assert.deepEqual(chat.messages.value.map((m) => m.text), ['旧问题', '旧回答'])
  assert.equal(connects(), before + 1)
  assert.ok(server.calls.at(-1).endsWith('/connect/conv-old'))
  assert.equal(chat.input.value, '新问题', 'nothing is sent on its own')
})

test('the text being sent goes back to the input box and is sent only when the user asks', async () => {
  await chat.activateSession({ settings: SETTINGS, projectId: '42' })
  server.down = 'maintenance'
  chat.input.value = '请审查第三条'
  await chat.send()
  assert.equal(chat.input.value, '请审查第三条')
  assert.equal(chat.banner.value, t('sendFailed'))
  assert.equal(chat.messages.value.length, 0)

  server.down = ''
  server.calls.length = 0
  await retryMaintenance()
  await settle()
  assert.equal(server.calls.filter((u) => u.endsWith('/api/agent/chat')).length, 0)
  await chat.send()
  assert.equal(chat.input.value, '')
  assert.equal(server.calls.filter((u) => u.endsWith('/api/agent/chat')).length, 1)
})

test('a file whose upload failed stays with its retry button', async () => {
  await chat.activateSession({ settings: SETTINGS, projectId: '43' })
  server.down = 'maintenance'
  await chat.uploadLocalFiles([new File(['x'], 'a.txt')])
  const [entry] = chat.uploadingFiles.value
  assert.equal(entry.status, 'failed')
  assert.equal(entry.error, t('uploadFailed'))
  assert.equal(entry.file.name, 'a.txt')
  chat.removeUpload(entry.key)
})

test('a dropped line stops retrying under maintenance and resumes once, never after another pane took over', async () => {
  const connect = () => createSseConnection({ baseUrl: SETTINGS.serverUrl, token: 't', conversationId: 'line-1', onEvent() {} })
  const conn = connect()
  await conn.ready
  server.down = 'maintenance'
  server.streams.at(-1).close()
  await settle()
  await conn.reconnectNow()
  const parkedAt = connects('line-1')
  await new Promise((resolve) => setTimeout(resolve, 1500))
  assert.equal(connects('line-1'), parkedAt, 'no retry loop of its own')
  server.down = ''
  await conn.resume()
  assert.equal(connects('line-1'), parkedAt + 1)
  conn.close()

  const taken = connect()
  await taken.ready
  server.streams.at(-1).enqueue(new TextEncoder().encode('event: superseded\ndata: {}\n\n'))
  server.streams.at(-1).close()
  await settle()
  const seen = connects('line-1')
  await taken.resume()
  assert.equal(connects('line-1'), seen)
  taken.close()
})

test('the old-webview channel waits for the body before it decides', async () => {
  class FakeXhr {
    readyState = 0; status = 0; responseText = ''
    open() {} setRequestHeader() {} getResponseHeader() { return null } abort() {}
    send() {
      queueMicrotask(() => {
        this.status = 503
        this.readyState = 2; this.onreadystatechange()
        this.responseText = JSON.stringify({ maintenance: { until: null } })
        this.readyState = 4; this.onreadystatechange()
      })
    }
  }
  const stream = globalThis.ReadableStream
  globalThis.XMLHttpRequest = FakeXhr
  delete globalThis.ReadableStream
  let conn
  try {
    conn = createSseConnection({ baseUrl: SETTINGS.serverUrl, token: 't', conversationId: 'c', onEvent() {} })
  } finally {
    globalThis.ReadableStream = stream
  }
  await assert.rejects(conn.ready, (e) => Boolean(e.maintenance))
  delete globalThis.XMLHttpRequest
  conn.close()
})

test('a paid transfer is not repeated on its own under maintenance', async () => {
  server.down = 'maintenance'
  await assert.rejects(fetchQuote(SETTINGS, 10), (e) => Boolean(e.maintenance) && !e.unanswered)
  assert.equal(server.calls.length, 1)
})

test('after switching to another server the old one no longer counts', async () => {
  server.down = 'maintenance'
  await assert.rejects(fetchMyProjects({ serverUrl: 'https://old.example', token: 'a' }))
  server.down = ''
  await fetchMyProjects(SETTINGS)
  assert.equal(serverMaintenance.active, false)
})

test('a 502 on something that changes or charges: sent once, says it may be done, is not maintenance', async () => {
  const answer = globalThis.fetch
  const htmlPage = () => new Response('<html>502 Bad Gateway</html>', { status: 502 })
  globalThis.fetch = async (url, options) => {
    await answer(url, options)
    return htmlPage()
  }
  const maybe = (e) => e.maybeProcessed === true && e.status === 502 && !e.maintenance && e.message === t('maybeProcessed')
  const sends = [
    () => postChat(SETTINGS, { conversationId: 'c', prompt: 'x' }),
    () => createConversation(SETTINGS, '41'),
    () => createPull(SETTINGS, { requestId: 'r-1' }),
    () => saveToProject(SETTINGS, 5, 7),
  ]
  for (const send of sends) {
    server.calls.length = 0
    await assert.rejects(send, maybe, String(send))
    assert.equal(server.calls.length, 1, String(send))
  }
  assert.equal(serverMaintenance.active, false)
  // Reading is an ordinary failure
  await assert.rejects(fetchMyProjects(SETTINGS), (e) => !e.maybeProcessed)
  // With a sentence of its own it is no less uncertain; the sentence is kept
  for (const send of sends) for (const code of [1, 502]) {
    let sent = 0
    globalThis.fetch = async () => { sent++; return json({ code, message: 'upstream busy' }, 502) }
    await assert.rejects(send, (e) => e.maybeProcessed === true && e.status === 502 && e.message === 'upstream busy', String(send))
    assert.equal(sent, 1, String(send))
  }
  await assert.rejects(fetchMyProjects(SETTINGS), (e) => !e.maybeProcessed)
  // The proxy's bare words are nobody's sentence
  globalThis.fetch = async () => json({ code: 502, message: 'Bad Gateway' }, 502)
  await assert.rejects(postChat(SETTINGS, {}), maybe)
  // Every other refusal stays what it was
  for (const status of [429, 500, 504]) {
    globalThis.fetch = async () => json({ code: status, message: 'busy' }, status)
    await assert.rejects(postChat(SETTINGS, {}), (e) => !e.maybeProcessed && !e.maintenance, String(status))
  }
  // The proxy's answer as JSON is marked; its sentence, written in two languages, is never shown
  globalThis.fetch = async () => json({ code: 502, reason: 'maybe_processed', message: '甲 / A' }, 502)
  await assert.rejects(postChat(SETTINGS, {}), maybe)
  await assert.rejects(fetchMyProjects(SETTINGS), (e) => !e.maybeProcessed && !e.message.includes('甲'))
})

test('a message that got a 502 stays in the box with that sentence, and is sent again only by the user', async () => {
  store.set('awd_addin_token', SETTINGS.token)
  await chat.activateSession({ settings: SETTINGS, projectId: '41' })
  await settle()
  const answer = globalThis.fetch
  globalThis.fetch = async (url, options) => String(url).endsWith('/api/agent/chat')
    ? (server.calls.push(String(url)), new Response('<html></html>', { status: 502 })) : answer(url, options)
  chat.input.value = 'Check clause 5'
  await chat.send()
  await settle()
  assert.equal(server.calls.filter((u) => u.endsWith('/api/agent/chat')).length, 1)
  assert.equal(chat.input.value, 'Check clause 5')
  assert.equal(chat.banner.value, t('maybeProcessed'))
})
