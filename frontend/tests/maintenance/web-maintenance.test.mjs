// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3198: what the workbench does while the server is under maintenance. The real maintenance service,
// request() and useAgentStream run here; only the network, uni and i18n are stubbed.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { nextTick, reactive } from 'vue'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'
import { needsCloudEpoch } from '../../../shared/cloud-epoch.mjs'
import { createMaintenanceMonitor, describeMaintenance } from '../../../shared/maintenance.mjs'
import { errorTextFor } from '../../src/utils/userMessage.js'
import { accountRequiredError, isAccountRequired, isCreditsRequired } from '../../src/utils/requireAccountCore.js'

const read = (path) => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const API = read('services/api.js')
const REQUEST = API.slice(API.indexOf('async function request(options)'), API.indexOf('// 查询公司基础信息'))
const SERVICE = read('services/maintenance.js').replace(/^import .*$/gm, '').replace(/^export /gm, '')
const LOGIN = read('pages/login/login.vue')
const WORKBENCH = read('pages/project-overview/project-overview.vue')

const BASE = 'https://server.test'
const down = (until = null) => ({ code: 503, maintenance: { until }, message: '正在维护，稍后恢复。 / Under maintenance.' })

async function flush() {
  for (let i = 0; i < 6; i++) {
    await new Promise((resolve) => setImmediate(resolve))
    await nextTick()
  }
}

function method(name, scope, page = WORKBENCH) {
  const start = page.indexOf(`    async ${name}(`)
  assert.ok(start > 0, name)
  const source = page.slice(start, page.indexOf('\n    },', start) + '\n    }'.length)
  return new Function(...Object.keys(scope), `return ({ ${source} }).${name}`)(...Object.values(scope))
}

/** One browser page talking to one server; server.reply is what it answers for ordinary calls. */
function page({ desktop = false } = {}) {
  const calls = [], server = { down: null, status: 200, body: { code: 0, data: 'ok' } }
  const p = {}
  let session = 'synthetic-session'
  const listeners = {}
  globalThis.window = {
    addEventListener: (name, fn) => { (listeners[name] ||= new Set()).add(fn) },
    removeEventListener: (name, fn) => listeners[name]?.delete(fn),
    dispatchEvent: (event) => { for (const fn of [...(listeners[event.type] || [])]) fn(event) },
  }
  globalThis.document = { visibilityState: 'visible', addEventListener: () => {} }
  const answer = () => server.down ? [503, server.down] : [server.status, server.body]
  globalThis.fetch = async (url) => {
    url = String(url)
    calls.push(url)
    let [status, body] = answer()
    if (url.endsWith('/api/desktop/maintenance')) { body = { maintenance: server.down?.maintenance || null }; status = 200 }
    if (status === 200 && url.includes('/api/agent/connect/')) {
      return { ok: true, status, url, headers: new Headers(), body: { getReader: () => ({ read: () => new Promise((resolve, reject) => { p.drop = () => reject(new TypeError('network error')) }) }) } }
    }
    if (status === 200 && url.includes('/api/agent/chat')) {
      body = { data: { status: 'accepted', messageId: 'm-1', state: 'applied', submissionMode: 'steer' } }
    }
    if (status === 200 && url.includes('/tasks/active')) body = []
    return Object.defineProperty(new Response(JSON.stringify(body), { status }), 'url', { value: url })
  }
  const t = (key, args) => args?.time ? `${key} ${args.time}` : key
  const maintenance = new Function(
    'reactive', 'i18n', 't', 'getApiBaseUrl', 'isDesktopHost', 'createMaintenanceMonitor', 'describeMaintenance',
    SERVICE + '\nreturn { serverMaintenance, maintenanceText, onServerRecovered, unreachableText, pageServerDown, noteAnswer, noteResponse, retryMaintenance, SERVER_RECOVERED_EVENT }',
  )(reactive, { global: { locale: 'zh-CN' } }, t, () => BASE, () => desktop, createMaintenanceMonitor, describeMaintenance)
  const signIn = []
  const deps = {
    noteAnswer: maintenance.noteAnswer, needsCloudEpoch, t,
    uni: {
      request: (options) => {
        const [statusCode, data] = answer()
        setImmediate(() => options.success({ statusCode, data, header: {} }))
        return {}
      },
      showToast: () => {}, reLaunch: ({ url }) => signIn.push(url),
    },
    getApiBaseUrl: () => BASE, getAuthHeaders: () => session ? { 'X-Session-Id': session } : {}, getSessionId: () => session,
    accountRequiredError, isCreditsRequired, isAccountRequired, isDesktopHost: () => desktop, getCloudAccountGeneration: () => 0,
    clearSession: () => { session = null }, isOnLoginPage: () => false, getAccountStatus: async () => ({}),
    loadAccountUi: async () => ({ handleWorkspaceSessionFailure: async () => false, handleAccountExpired: () => signIn.push('expired'), requireAccountFor4011: async () => false }),
    console: { log() {}, warn() {}, error() {} },
  }
  const request = new Function(...Object.keys(deps),
    REQUEST.replaceAll("import('@/utils/requireAccount.js')", 'loadAccountUi()') + '\nreturn request')(...Object.values(deps))
  return Object.assign(p, {
    server, calls, maintenance, request, signIn, session: () => session,
    async recover() { server.down = null; await maintenance.retryMaintenance(); await flush() },
    stream: () => buildAgentStreamFactory({
      expose: 'isConnected', noteAnswer: maintenance.noteAnswer, noteResponse: maintenance.noteResponse, pageServerDown: maintenance.pageServerDown,
      SERVER_RECOVERED_EVENT: maintenance.SERVER_RECOVERED_EVENT, getApiBaseUrl: () => BASE, promptAccountAction: () => {},
    }),
    count: (part) => calls.filter((url) => url.includes(part)).length,
  })
}

test('maintenance keeps the sign-in and says so, with the time when there is one', async () => {
  const p = page()
  p.server.down = down('2099-01-03T01:40:00+08:00')
  await assert.rejects(p.request({ url: '/api/projects' }), (e) => e.status === 503 && !!e.maintenance)
  assert.equal(p.session(), 'synthetic-session')
  assert.deepEqual(p.signIn, [])
  assert.equal(p.maintenance.serverMaintenance.active, true)
  assert.match(p.maintenance.maintenanceText(), /^errors\.maintenanceOn .+/)
  p.server.down = down()
  await p.request({ url: '/api/projects' }).catch(() => {})
  assert.equal(p.maintenance.maintenanceText(), 'errors.maintenance')
  await p.recover()
  assert.equal(p.maintenance.serverMaintenance.active, false)
  assert.equal((await p.request({ url: '/api/projects' })).data, 'ok')
})

test('401 and 4010 still mean the sign-in expired', async () => {
  for (const [status, body] of [[401, { code: 4010 }], [200, { code: 4010, message: 'Expired' }]]) {
    const p = page()
    Object.assign(p.server, { status, body })
    await assert.rejects(p.request({ url: '/api/projects' }), (e) => !e.maintenance)
    assert.equal(p.maintenance.serverMaintenance.active, false)
    if (status === 200) assert.deepEqual([p.session(), p.signIn.length], [null, 1])
  }
})

test('an ordinary 503 is not maintenance', async () => {
  // the second one is the web page a proxy sends when one address calls too often
  const limited = '<html><head><title>503 Service Temporarily Unavailable</title></head><body><center><h1>503 Service Temporarily Unavailable</h1></center><hr><center>nginx</center></body></html>'
  for (const body of [{ code: 503, message: 'busy' }, limited]) {
    const p = page()
    Object.assign(p.server, { status: 503, body })
    await assert.rejects(p.request({ url: '/api/projects' }), (e) => e.status === 503 && !e.maintenance)
    assert.equal(p.maintenance.serverMaintenance.active, false)
    assert.equal(p.session(), 'synthetic-session')
  }
})

test('the conversation list is kept, and an unread one says maintenance instead of no conversations', async () => {
  const p = page()
  const toasts = []
  const load = method('fetchChatHistory', {
    getAiConversations: () => p.request({ url: '/api/ai/conversations' }), maintenanceText: p.maintenance.maintenanceText,
    uni: { showToast: (o) => toasts.push(o.title) }, console: { error() {} },
  })
  const vm = { projectId: 1, chatHistoryList: [], chatHistoryUnread: '', $t: (key) => key }
  p.server.down = down()
  await load.call(vm)
  assert.equal(vm.chatHistoryUnread, 'errors.maintenance')
  vm.chatHistoryList = [{ id: 'c-1' }]
  await load.call(vm)
  assert.deepEqual(vm.chatHistoryList, [{ id: 'c-1' }])
  assert.deepEqual(toasts, [])
  // both places that say "no conversations" ask chatHistoryUnread first
  assert.match(WORKBENCH, /:unread-text="chatHistoryUnread"/)
  assert.match(WORKBENCH, /chatHistoryUnread \|\| \$t\('workbench\.noHistory'\)/)
  await p.recover()
})

test('error boxes and toasts carry the expected time', async () => {
  const p = page()
  p.server.down = down('2099-01-03T01:40:00+08:00')
  const error = await p.request({ url: '/api/projects' }).catch((e) => e)
  const sentence = p.maintenance.maintenanceText()
  assert.match(sentence, /^errors\.maintenanceOn .+/)
  assert.equal(errorTextFor(error, 'fallback', (key) => key), sentence)
  const box = read('components/AwdInlineError.vue')
  const text = box.slice(box.indexOf('    text() {'), box.indexOf('    showAction() {')).trim().replace(/,$/, '')
  const show = (error) => new Function(`return ({ ${text} }).text`)().call({ error, message: { key: 'timeout' }, messageText: '', $t: (key) => key })
  assert.equal(show(error), sentence)
  assert.equal(show(new Error('timeout')), 'errors.timeout')
  await p.recover()
})

test('the model list that maintenance kept from loading says so and loads after recovery', async () => {
  const chat = read('components/ChatInterface.vue')
  assert.equal(chat.split("unreachableText($t('chat.modelsUnavailableFailed'))").length, 3, 'both input boxes')
  const p = page()
  let loads = 0
  const modelsUnavailable = { value: true }
  const line = chat.match(/stopServerRecovered = (onServerRecovered\(.*\))\n/)[1]
  const stop = new Function('onServerRecovered', 'modelsUnavailable', 'refreshAiState', 'return ' + line)(
    p.maintenance.onServerRecovered, modelsUnavailable, () => { loads++; modelsUnavailable.value = false })
  for (let i = 0; i < 2; i++) { // the second time the list is there and is left alone
    p.server.down = down()
    await p.request({ url: '/api/ai/models' }).catch(() => {})
    assert.equal(p.maintenance.unreachableText('models unavailable'), 'errors.maintenance')
    await p.recover()
    assert.equal(loads, 1)
  }
  stop()
})

test('opening the page during maintenance does not ask a signed-in user to sign in, and goes on after recovery', async () => {
  const p = page()
  const opened = []
  const resume = method('tryAutoResume', {
    getSessionId: p.session, getCurrentUser: () => ({ role: 'LAWYER' }), getMyProjects: () => p.request({ url: '/api/projects/my' }),
    syncRecentToMenu: () => {}, console: { warn() {} },
    uni: { reLaunch: ({ url }) => opened.push(url), getStorageSync: () => 7 },
  }, LOGIN)
  const vm = { resumeWaiting: false }
  p.maintenance.onServerRecovered(() => { if (vm.resumeWaiting) resume.call(vm) })
  p.server.body = { code: 0, data: [{ id: 7 }] }
  p.server.down = down()
  await resume.call(vm)
  assert.equal(vm.resumeWaiting, true)
  assert.deepEqual(opened, [])
  await p.recover()
  assert.deepEqual(opened, ['/pages/project-overview/project-overview?id=7'])
  assert.match(LOGIN, /<view v-if="!resumeWaiting" class="auth-tabs">/)
  assert.match(LOGIN, /<template v-if="resumeWaiting"><\/template>/)
})

test('a message sent during maintenance stays in the conversation and is never resent by itself', async () => {
  const p = page()
  const s = p.stream()
  try {
    p.server.down = down()
    await s.sendMessage({ prompt: '把第四条改成三十天', projectId: 1 }).catch(() => {})
    await flush()
    const mine = s.bubbles.value.find((b) => b.role === 'USER')
    assert.equal(mine.content, '把第四条改成三十天')
    assert.ok(s.bubbles.value.find((b) => b.role === 'ASSISTANT')?.errorNotice, 'the failed round shows its error card')
    const sent = p.count('/api/agent/chat')
    await p.recover()
    assert.equal(p.count('/api/agent/chat'), sent)
  } finally { s.resetSSE() }
})

test('the stream waits for the one probe during maintenance and connects again right after recovery', async () => {
  const p = page()
  const s = p.stream()
  try {
    p.server.down = down()
    await s.sendMessage({ prompt: '你好', projectId: 1 }).catch(() => {})
    await flush()
    const tries = p.count('/api/agent/connect/')
    await new Promise((resolve) => setTimeout(resolve, 1500)) // longer than the first ordinary backoff
    assert.equal(p.count('/api/agent/connect/'), tries, 'no retry loop of its own')
    assert.equal(s.isConnected.value, false)
    await p.recover()
    await new Promise((resolve) => setTimeout(resolve, 1500))
    await flush()
    assert.equal(p.count('/api/agent/connect/'), tries + 1)
    assert.equal(s.isConnected.value, true)
  } finally { s.resetSSE() }
})

test('a connection dropped by maintenance waits too, then connects once', async () => {
  const p = page()
  const s = p.stream()
  try {
    await s.sendMessage({ prompt: '你好', projectId: 1 })
    await flush()
    assert.equal(s.isConnected.value, true)
    p.server.down = down()
    await p.request({ url: '/api/projects' }).catch(() => {})
    p.drop()
    await new Promise((resolve) => setTimeout(resolve, 1500))
    assert.equal(p.count('/api/agent/connect/'), 1, 'no retry loop of its own')
    assert.equal(s.linkStatus.value.state, 'reconnecting')
    await p.recover()
    await new Promise((resolve) => setTimeout(resolve, 1500))
    assert.equal(p.count('/api/agent/connect/'), 2)
    assert.equal(s.isConnected.value, true)
  } finally { s.resetSSE() }
})

test('desktop: the local backend reports maintenance, and its ordinary answers do not end it', async () => {
  const p = page({ desktop: true })
  p.server.body = { code: 1, reason: 'maintenance', message: 'Under maintenance' }
  await assert.rejects(p.request({ url: '/api/account/profile' }), (e) => !!e.maintenance)
  assert.equal(p.session(), 'synthetic-session')
  assert.equal(p.maintenance.pageServerDown(), false, 'local streams keep running')
  p.server.body = { code: 0, data: 'local' }
  assert.equal((await p.request({ url: '/api/projects' })).data, 'local')
  assert.equal(p.maintenance.serverMaintenance.active, true)
  await p.recover()
  assert.equal(p.maintenance.serverMaintenance.active, false)
})

const HTML_502 = '<html><h1>502 Bad Gateway</h1></html>'

test('a 502 on something that changes data says it may be done, and is not maintenance; reading fails as before', async () => {
  const p = page()
  const maybe = (e) => e.maybeProcessed === true && e.status === 502 && !e.maintenance && e.message === 'errors.maybeProcessed'
  Object.assign(p.server, { status: 502, body: HTML_502 })
  for (const method of ['POST', 'PUT', 'DELETE', 'PATCH']) {
    await assert.rejects(p.request({ url: '/api/projects/7/files/file', method }), maybe, method)
  }
  await assert.rejects(p.request({ url: '/api/projects' }), (e) => !e.maybeProcessed && !e.maintenance)
  await assert.rejects(p.request({ url: '/api/projects/7/search', method: 'POST' }), (e) => !e.maybeProcessed)
  // With a sentence of its own it is no less uncertain; the sentence is kept
  for (const body of [{ code: 1, message: 'The other site did not answer' }, { code: 502, message: 'The case library can not be reached', data: { kind: 'k' } }]) {
    p.server.body = body
    await assert.rejects(p.request({ url: '/api/projects/7/files/file', method: 'POST' }),
      (e) => e.maybeProcessed === true && e.status === 502 && e.message === body.message && e.data.code === body.code)
    await assert.rejects(p.request({ url: '/api/projects' }), (e) => !e.maybeProcessed && e.message === body.message)
  }
  // The proxy's bare words are nobody's sentence
  for (const message of ['Bad Gateway', '502 Bad Gateway']) {
    p.server.body = { code: 502, message }
    await assert.rejects(p.request({ url: '/api/projects/7/files/file', method: 'POST' }), maybe)
  }
  // Every other refusal stays what it was
  for (const status of [429, 500, 504]) {
    Object.assign(p.server, { status, body: { code: status, message: 'busy' } })
    await assert.rejects(p.request({ url: '/api/projects/7/files/file', method: 'POST' }), (e) => !e.maybeProcessed && !e.maintenance, String(status))
  }
  p.server.status = 502
  // The proxy's answer as JSON is marked; its sentence, written in two languages, is never shown
  p.server.body = { code: 502, reason: 'maybe_processed', message: '甲 / A' }
  await assert.rejects(p.request({ url: '/api/projects/7/files/file', method: 'POST' }), maybe)
  await assert.rejects(p.request({ url: '/api/projects' }), (e) => !e.maybeProcessed && e.status === 502 && !e.message.includes('甲'))
  const text = JSON.stringify(p.server.body)
  assert.ok(maybe(p.maintenance.noteAnswer('https://w.example/api/projects/7/files/file', 502, text, undefined, 'POST')))
  assert.equal(p.maintenance.serverMaintenance.active, false)
  assert.equal(p.session(), 'synthetic-session')
  assert.deepEqual(p.signIn, [])
})

test('desktop: the local backend says a remote request may have been processed', async () => {
  const p = page({ desktop: true })
  p.server.body = { code: 1, reason: 'maybe_processed', message: 'x' }
  await assert.rejects(p.request({ url: '/api/account/profile' }), (e) => e.maybeProcessed === true && !e.maintenance)
  assert.equal(p.maintenance.serverMaintenance.active, false)
})

test('a 502 does not end a maintenance that is under way', async () => {
  const p = page()
  p.server.down = down()
  await p.request({ url: '/api/projects' }).catch(() => {})
  p.server.down = null
  Object.assign(p.server, { status: 502, body: HTML_502 })
  await p.request({ url: '/api/projects' }).catch(() => {})
  assert.equal(p.maintenance.serverMaintenance.active, true)
  Object.assign(p.server, { status: 200, body: { code: 0 } })
  await p.recover()
})

test('a question that got a 502 is sent once, stays in the conversation and says it may be done', async () => {
  const p = page()
  const s = p.stream()
  const answer = globalThis.fetch
  globalThis.fetch = async (url, options) => {
    const response = await answer(url, options)
    if (!String(url).includes('/api/agent/chat')) return response
    return Object.defineProperty(new Response(HTML_502, { status: 502 }), 'url', { value: String(url) })
  }
  try {
    await s.sendMessage({ prompt: '把第四条改成三十天', projectId: 1 }).catch(() => {})
    await new Promise((resolve) => setTimeout(resolve, 1500))
    await flush()
    assert.equal(p.count('/api/agent/chat'), 1)
    assert.equal(s.bubbles.value.find((b) => b.role === 'USER').content, '把第四条改成三十天')
    assert.equal(s.bubbles.value.find((b) => b.role === 'ASSISTANT').errorNotice.key, 'maybeProcessed')
  } finally { s.resetSSE() }
})
