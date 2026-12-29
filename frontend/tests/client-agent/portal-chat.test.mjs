// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1896: the client portal's AI assistant chat.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { options, instance, translator, source } from './harness.mjs'

async function chat(api = {}) {
  const calls = []
  const opts = options('components/dd/ClientAgentChat.vue', {
    portalAgentMessages: api.messages || (async () => ({ messages: [] })),
    portalAgentAsk: api.ask || (async () => ({})),
    portalAgentEscalate: api.escalate || (async () => ({})),
    getAppLanguage: () => 'zh-CN',
    errorTextFor: (e, fallback) => fallback,
    isRawTechnicalText: () => false,
  })
  const vm = instance(opts, { $t: await translator(), connectionId: 'portal-1', info: { name: '合成问答助手', lawyerName: '陆律师', lawyerSignature: '陆律师', greeting: '你好' }, $emit: (...a) => calls.push(a) })
  vm.schedule = () => {}
  return { vm, calls }
}

test('every line says who wrote it: the client, the AI (named as AI) or the lawyer', async () => {
  const { vm } = await chat()
  assert.equal(vm.author({ role: 'CLIENT' }), '你')
  assert.equal(vm.author({ role: 'AI', authorName: '合成问答助手' }), '合成问答助手（AI）')
  assert.equal(vm.author({ role: 'LAWYER', authorName: '陆知微' }), '律师 · 陆知微')
  assert.equal(vm.author({ role: 'LAWYER' }), '律师 · 陆律师')
})

test('with no lawyer name the reply is signed neutrally, never "律师 · 律师" (dev-board#2142)', async () => {
  const { vm } = await chat()
  vm.info = { ...vm.info, lawyerName: '律师', lawyerSignature: '' }
  assert.equal(vm.author({ role: 'LAWYER', authorName: '' }), '律师')
  assert.equal(vm.author({ role: 'LAWYER', authorName: '陆知微' }), '律师 · 陆知微')
})

test('a question shows at once; the pending answer is re-read until it is done', async () => {
  const seen = []
  const { vm } = await chat({
    ask: async (id, text, key) => { assert.equal(text, '试用期多久'); assert.ok(key); return { question: { id: 1, role: 'CLIENT', text, status: 'done' }, answer: { id: 2, role: 'AI', text: '', status: 'pending' } } },
    messages: async (id, after, ids) => { seen.push([after, ids]); return { messages: [], updated: [{ id: 2, role: 'AI', text: '最长六个月。', status: 'done', outcome: 'ANSWERED', sources: ['试用期'] }] } },
  })
  vm.draft = '试用期多久'
  await vm.send()
  assert.equal(vm.messages.length, 2)
  assert.equal(vm.waiting, true, 'no second question while the first is being answered')
  await vm.send()
  await vm.poll()
  assert.deepEqual(seen[0], [2, [2]])
  assert.equal(vm.messages[1].text, '最长六个月。')
  assert.equal(vm.waiting, false)
})

test('asking for the lawyer marks the answer; refusals stop the chat, other errors do not', async () => {
  const { vm, calls } = await chat({ escalate: async (id, messageId) => ({ id: messageId, role: 'AI', status: 'done', escalated: true }) })
  vm.messages = [{ id: 2, role: 'AI', status: 'done', escalated: false }]
  await vm.askLawyer(vm.messages[0])
  assert.equal(vm.messages[0].escalated, true)
  vm.stop(Object.assign(new Error('提问太频繁'), { status: 429 }))
  assert.equal(vm.stopped, false)
  assert.equal(vm.error, '提问太频繁')
  vm.stop(Object.assign(new Error('x'), { status: 403, reason: 'ACCESS_REVOKED' }))
  assert.equal(vm.stopped, true)
  assert.equal(calls[0][0], 'access-revoked')
})

test('the AI disclaimer and badge are always on screen, and the template has no hard-coded text', () => {
  const text = source('components/dd/ClientAgentChat.vue')
  const template = text.slice(text.indexOf('<template>'), text.indexOf('<script>'))
  assert.match(template, /clientAgent\.portal\.disclaimer/)
  assert.match(template, /clientAgent\.portal\.badge/)
  assert.doesNotMatch(template, /\p{Script=Han}/u)
})

test('the portal shows the assistant tab only while the lawyer has it open, and opens on it when nothing is to check', async () => {
  const opts = options('components/dd/DdClientWorkspace.vue', {
    DdClientChecklist: null, ClientPortalChat: null, ClientAgentChat: null, listCloudConnections: async () => [],
    isClientPortalBuild: () => true, connectDdClient: null, listDdClientConnections: async () => [], removeDdClientConnection: null,
    ddClientRead: async () => [], ddClientWrite: null, ddClientIdentity: () => '', pollDdClientNotifications: null,
    ddNotificationPermission: () => 'unavailable', enableDdNotifications: null,
    portalAgentInfo: async () => ({ available: true, name: '合成问答助手' }),
  })
  const vm = instance(opts, { $t: await translator() })
  vm.connections = [{ id: 'portal-1', projectId: 2 }]
  vm.selectedId = 'portal-1'
  assert.equal(vm.agentAvailable, false)
  await vm.loadAgentInfo()
  assert.equal(vm.agentAvailable, true)
  assert.equal(vm.view, 'agent')
  vm.revokedIds.push('portal-1')
  assert.equal(vm.agentAvailable, false)
})

test('a case the lawyer deleted: the portal says the assistant is closed, and an open chat stops (dev-board#3020)', async () => {
  const closed = Object.assign(new Error('server words'), { status: 403, reason: 'CASE_CLOSED' })
  let refusal = closed
  const vm = instance(options('components/dd/DdClientWorkspace.vue', {
    DdClientChecklist: null, ClientPortalChat: null, ClientAgentChat: null, listCloudConnections: async () => [],
    isClientPortalBuild: () => true, connectDdClient: null, listDdClientConnections: async () => [], removeDdClientConnection: null,
    ddClientRead: async () => [], ddClientWrite: null, ddClientIdentity: () => '', pollDdClientNotifications: null,
    ddNotificationPermission: () => 'unavailable', enableDdNotifications: null,
    portalAgentInfo: async () => { throw refusal },
  }), { $t: await translator() })
  vm.connections = [{ id: 'portal-1', projectId: 2 }]
  vm.selectedId = 'portal-1'
  await vm.loadAgentInfo()
  assert.deepEqual([vm.caseClosed, vm.agentAvailable], [true, false])
  refusal = Object.assign(new Error('x'), { status: 500 })
  await vm.loadAgentInfo()
  assert.equal(vm.caseClosed, false, 'any other failure only hides the tab')
  assert.match(source('components/dd/DdClientWorkspace.vue'), /v-if="caseClosed"[^>]*>\{\{ \$t\('clientAgent\.portal\.caseClosed'\)/)

  const { vm: open } = await chat({ messages: async () => { throw closed } })
  await open.poll()
  assert.equal(open.stopped, true)
  assert.equal(open.error, '这份案卷已停用，不能再向 AI 助手提问，请直接联系律师。')
})

test('joining with a code shows the assistant tab even though the selection is set before the project list loads', async () => {
  const opts = options('components/dd/DdClientWorkspace.vue', {
    DdClientChecklist: null, ClientPortalChat: null, ClientAgentChat: null, listCloudConnections: async () => [],
    isClientPortalBuild: () => true, connectDdClient: async () => ({ id: 'portal-9', projectId: 4 }),
    listDdClientConnections: async () => [{ id: 'portal-9', projectId: 4 }], removeDdClientConnection: null,
    ddClientRead: async () => [], ddClientWrite: null, ddClientIdentity: () => '', pollDdClientNotifications: null,
    ddNotificationPermission: () => 'unavailable', enableDdNotifications: null,
    portalAgentInfo: async () => ({ available: true, name: '合成问答助手' }),
  })
  const vm = instance(opts, { $t: await translator() })
  vm.code = 'CODE'
  // No watcher runs here, as when the watcher fired before the list arrived: load() itself must fetch the assistant.
  await vm.join()
  await new Promise(r => setTimeout(r, 0))
  assert.equal(vm.agentAvailable, true)
})
