// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1896: the lawyer's builder tab (interview, test chat, publish, to-dos) and its workbench wiring.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync } from 'node:fs'
import { options, instance, translator, source } from './harness.mjs'
import { normalizeMessageTarget } from '../../src/utils/messageTargets.js'
import { formatMoney } from '../../src/utils/assignmentFormat.js'

/** A published assistant as a case library with limits returns it (dev-board#3010). */
const onCase = limit => ({ exists: true, status: 'ACTIVE', publishedByMe: true, limit: { currency: 'CNY', monthlyCents: 3000, isDefault: true, maxCents: 1000000, month: '2026-12', clients: 4, spent: [], ...limit } })

async function builder(api = {}) {
  const sent = {}
  globalThis.uni = { showToast: t => { sent.toast = t.title }, showModal: o => o.success({ confirm: true }) }
  const opts = options('components/client-agent/ClientAgentBuilder.vue', {
    clientAgentFolders: api.folders || (async () => ({ folders: [{ path: '客户须知', notes: 2 }, { path: '客户须知/劳动', notes: 1 }], scopeName: '合成团队' })),
    clientAgentProject: api.project || (async () => ({ linked: true, draft: null, remote: null })),
    clientAgentUpdates: api.updates || (async () => ({ known: true, updates: 0, blocked: 0 })),
    saveClientAgentDraft: api.save || (async (id, def) => { sent.saved = def; return def }),
    testClientAgent: api.test || (async () => ({ outcome: 'ANSWERED', answer: '最长六个月。', sources: ['试用期'] })),
    publishClientAgent: api.publish || (async (id, def) => { sent.published = def; return { exists: true, status: 'ACTIVE', docCount: 2 } }),
    setClientAgentStatus: api.status || (async (id, status) => ({ exists: true, status })),
    setClientAgentLimit: api.limit || (async (id, cents) => { sent.limit = cents; return onCase({ monthlyCents: cents }) }),
    formatMoney,
    deleteClientAgent: async () => { sent.deleted = true },
    clientAgentEscalations: api.todos || (async () => []),
    resolveClientAgentEscalation: api.resolve || (async (p, id, reply) => { sent.resolved = [id, reply]; return { id, status: 'DONE', reply } }),
    reconnectOfficialCloud: api.reconnect || (async () => { sent.reconnected = (sent.reconnected || 0) + 1 }),
    getAppLanguage: () => 'zh-CN',
    errorText: (e, fallback) => (e && e.message) || fallback,
    topUpClosed: () => !!api.topUpClosed,
    personalName: name => name,
    requireCloudConsent: api.consent || (async () => {}),
    CloudAiConsentCard: {},
  })
  const vm = instance(opts, { $t: await translator(), projectId: 5 })
  return { vm, sent }
}

test('the draft wins over the published definition; with neither the interview starts empty', async () => {
  const { vm } = await builder({ project: async () => ({ linked: true, draft: { name: '草稿名', folders: ['A'] }, remote: { exists: true, status: 'ACTIVE', definition: { name: '已发布名' } } }) })
  await vm.load()
  assert.equal(vm.def.name, '草稿名')
  assert.deepEqual(vm.def.folders, ['A'])
  assert.equal(vm.statusKey, 'ACTIVE')
  const fresh = (await builder()).vm
  await fresh.load()
  assert.equal(fresh.def.name, '')
  assert.equal(fresh.statusKey, 'draft')
})

test('publishing needs the case library and at least one folder', async () => {
  const { vm, sent } = await builder({ project: async () => ({ linked: false }) })
  await vm.load()
  vm.toggleFolder('客户须知', true)
  assert.equal(vm.canPublish, false, 'not in the case library')
  const linked = await builder()
  await linked.vm.load()
  assert.equal(linked.vm.canPublish, false, 'no folder yet')
  linked.vm.toggleFolder('客户须知', true)
  linked.vm.toggleFolder('客户须知/劳动', true)
  linked.vm.toggleFolder('客户须知/劳动', false)
  assert.equal(linked.vm.canPublish, true)
  await linked.vm.publish()
  assert.deepEqual(linked.sent.published.folders, ['客户须知'])
  assert.equal(linked.vm.remote.status, 'ACTIVE')
  assert.equal(linked.sent.toast, '已发布，受邀客户现在可以在客户门户里提问')
  assert.equal(sent.published, undefined)
})

test('the test chat sends only answered turns as history and shows escalations with their reason', async () => {
  const asked = []
  const { vm } = await builder({ test: async (id, def, q, history) => { asked.push(history); return q.includes('传票') ? { outcome: 'ESCALATED', answer: '已转给律师', reason: 'URGENT' } : { outcome: 'ANSWERED', answer: '好', sources: [] } } })
  vm.testDraft = '试用期多久'; await vm.sendTest()
  vm.testDraft = '收到传票怎么办'; await vm.sendTest()
  vm.testDraft = '加班费'; await vm.sendTest()
  assert.deepEqual(asked[2], [{ question: '试用期多久', answer: '好' }])
  assert.equal(vm.testTurns[1].outcome, 'ESCALATED')
  assert.equal(vm.reasonText(vm.testTurns[1].reason), '涉及期限或紧急事项')
})

test('a site that sells no top-up tells the lawyer to contact its operator, in every language (dev-board#3010)', async () => {
  for (const publishedByMe of [true, false]) {
    const remote = { publishedByMe, publishedBy: '合成律师' }
    const open = (await builder()).vm
    open.remote = remote
    assert.match(open.noBalanceText, /充值后/)
    const closed = (await builder({ topUpClosed: true })).vm
    closed.remote = remote
    assert.match(closed.noBalanceText, /请联系本服务的运营方/)
    assert.doesNotMatch(closed.noBalanceText, /充值/)
    assert.equal(closed.noBalanceText.includes('合成律师'), !publishedByMe)
  }
  const locales = readdirSync(new URL('../../src/locales/', import.meta.url)).filter(l => /^[a-z]{2}-[A-Z]{2}$/.test(l))
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    const words = (await import(`../../src/locales/${locale}/clientAgent.js`)).default
    // the first version ends with what happens after a top-up; the second must not keep that sentence
    for (const key of ['noBalance', 'noBalanceOther']) {
      assert.doesNotMatch(words[key + 'NoTopUp'], /充值|儲值|チャージ|충전|top[ -]?up|recharge|recarg|ricaric|aufladen|пополн|nạp thêm|isi ulang/i, locale)
      assert.notEqual(words[key + 'NoTopUp'], words[key], locale)
    }
    assert.ok(words.noBalanceOtherNoTopUp.includes('{name}'), locale)
  }
})

test('a to-do is closed with or without a reply', async () => {
  const { vm, sent } = await builder()
  const item = { id: 9, status: 'OPEN' }
  vm.replies[9] = '  周三面谈  '
  await vm.resolve(item, true)
  assert.deepEqual(sent.resolved, [9, '周三面谈'])
  assert.equal(item.status, 'DONE')
  const other = { id: 10, status: 'OPEN' }
  await vm.resolve(other, false)
  assert.deepEqual(sent.resolved, [10, ''])
})

test('message-center targets open the builder of that case and the tab survives a restart', async () => {
  assert.deepEqual(normalizeMessageTarget({ kind: 'client-agent', projectId: 10 }), { kind: 'client-agent', projectId: '10' })
  assert.equal(normalizeMessageTarget({ kind: 'client-agent' }), null)
  const tabs = await import('../../src/pages/project-overview/tabSnapshot.js')
  assert.ok(tabs.SINGLETON_TAB_TYPES.includes('client-agent'))
  assert.equal(tabs.LOCALIZED_NAME_KEYS['client-agent'], 'clientAgent.tabName')
  const overview = source('pages/project-overview/project-overview.vue')
  assert.match(overview, /<ClientAgentBuilder v-else-if="activeFileLeft\.tabType === 'client-agent'"/)
  assert.match(overview, /<ClientAgentBuilder v-else-if="activeFileRight\.tabType === 'client-agent'"/)
  assert.match(overview, /@click\.stop="openClientAgentTab"/)
  assert.match(source('pages/project-overview/messageCenterTab.js'), /target\.kind === 'client-agent'/)
})

test('intl site hides the builder entry until case.workdeck.ai exists (#1991)', async () => {
  const { clientAgentBuilderAvailable, clientAgentTabMethods } = await import('../../src/pages/project-overview/clientAgentTab.js')
  assert.equal(clientAgentBuilderAvailable('intl'), false)
  assert.equal(clientAgentBuilderAvailable('cn'), true)
  assert.equal(clientAgentBuilderAvailable(''), true)
  const host = (site) => ({ hasNamedProject: true, licenseSite: site, leftFiles: [], rightFiles: [], splitMode: false, focusedPane: 'left', $t: k => k, $nextTick() {}, triggerWorkbenchResize() {} })
  const intl = host('intl')
  clientAgentTabMethods.openClientAgentTab.call(intl)
  assert.equal(intl.leftFiles.length, 0)
  const cn = host('cn')
  clientAgentTabMethods.openClientAgentTab.call(cn)
  assert.equal(cn.leftFiles[0].tabType, 'client-agent')
  const overview = source('pages/project-overview/project-overview.vue')
  assert.match(overview, /v-if="hasNamedProject && !isClientView && clientAgentAvailable"[^>]*@click\.stop="openClientAgentTab"/)
  assert.match(overview, /this\.licenseSite = \(status && status\.site\) \|\| ''/)
  // The template flag must be a real computed on the workbench (an undefined name hides the entry on every site).
  assert.match(overview, /computed: \{\n    clientAgentAvailable\(\) \{\n      return clientAgentBuilderAvailable\(this\.licenseSite\)/)
  assert.match(overview, /import \{ clientAgentTabMethods, clientAgentBuilderAvailable \} from '\.\/clientAgentTab\.js'/)
})

test('no AI access on the case library: the publisher reconnects from the notice, not by signing in again (dev-board#2001)', async () => {
  let ready = false
  const project = async () => ({ linked: true, remote: { exists: true, status: 'ACTIVE', publishedByMe: true, billingReady: ready } })
  const { vm, sent } = await builder({ project, reconnect: async () => { sent.reconnected = true; ready = true } })
  await vm.load()
  const text = source('components/client-agent/ClientAgentBuilder.vue')
  assert.match(text, /@click="reconnect"/)
  assert.doesNotMatch(vm.$t('clientAgent.billingNotReady'), /登录/)
  await vm.reconnect()
  assert.equal(sent.reconnected, true)
  assert.equal(vm.remote.billingReady, true, 'status re-read after reconnecting')
  assert.equal(sent.toast, vm.$t('clientAgent.reconnectedReady'))
  assert.equal(vm.busy, false)

  const still = await builder({ project: async () => ({ linked: true, remote: { exists: true, status: 'ACTIVE', publishedByMe: true, billingReady: false } }) })
  await still.vm.load(); await still.vm.reconnect()
  assert.equal(still.sent.toast, still.vm.$t('clientAgent.reconnectedNotReady'))

  const failed = await builder({ reconnect: async () => { throw new Error('网络不通') } })
  await failed.vm.reconnect()
  assert.equal(failed.sent.toast, '网络不通')
  assert.equal(failed.vm.busy, false)
  // someone else published: they have to reconnect on their own computer
  assert.match(vm.$t('clientAgent.billingNotReadyOther', { name: '王律师' }), /王律师/)
})

test('the monthly limit is saved in hundredths and only when it is an amount (dev-board#3010)', async () => {
  const { vm, sent } = await builder({ project: async () => ({ linked: true, remote: onCase({}) }) })
  await vm.load()
  assert.equal(vm.limitState, 'on')
  assert.equal(vm.savedLimit, '30')
  // uni-app turns a template <form> into its own component, where a native submit button does nothing.
  const markup = source('components/client-agent/ClientAgentBuilder.vue')
  assert.doesNotMatch(markup, /<form\b/)
  assert.match(markup, /<component :is="'button'" type="button"[^>]*@click="saveLimit"/)
  for (const [typed, cents] of [['45', 4500], [' 12,5 ', 1250], ['0', 0], ['10000', 1000000], ['19.99', 1999]]) {
    vm.limitDraft = typed
    await vm.saveLimit()
    assert.equal(sent.limit, cents, typed)
    assert.equal(vm.remote.limit.monthlyCents, cents)
    assert.equal(sent.toast, vm.$t('clientAgent.limit.saved'))
  }
  sent.limit = null
  for (const typed of ['', '-1', 'abc', '1.234', '10000.01', '1e3']) {
    vm.limitDraft = typed
    await vm.saveLimit()
    assert.equal(sent.limit, null, typed)
    assert.match(sent.toast, /10000/)
  }
  const failed = await builder({ project: async () => ({ linked: true, remote: onCase({}) }), limit: async () => { throw new Error('网络不通') } })
  await failed.vm.load(); failed.vm.limitDraft = '45'; await failed.vm.saveLimit()
  assert.equal(failed.sent.toast, '网络不通')
  assert.equal(failed.vm.limitDraft, '45', 'what was typed stays')
  assert.equal(failed.vm.busy, false)
})

test('what is only counted for now and a question that did not fit are told apart from a limit used up (dev-board#3010)', () => {
  const markup = source('components/client-agent/ClientAgentBuilder.vue')
  assert.match(markup, /v-if="row\.heldCents"[^>]*>\{\{ \$t\('clientAgent\.limit\.held', \{ amount: money\(row\.heldCents\) \}\)/)
  assert.match(markup, /row\.level >= 100 \? 'reached' : row\.level >= 90 \? 'short' : 'near'/)
})

test('an older case library is said to have no limit in force; before publishing the default is announced (dev-board#3010)', async () => {
  const old = (await builder({ project: async () => ({ linked: true, remote: { exists: true, status: 'ACTIVE' } }) })).vm
  await old.load()
  assert.equal(old.limitState, 'unsupported')
  assert.match(old.$t('clientAgent.limit.unsupported'), /还没有生效/)
  const fresh = (await builder({ project: async () => ({ linked: true, remote: { exists: false, limit: { currency: 'USD', monthlyCents: 500 } } }) })).vm
  await fresh.load()
  assert.equal(fresh.limitState, 'before')
  assert.match(fresh.$t('clientAgent.limit.before', { amount: fresh.money(500) }), /约 \$5\.00/)
  const none = (await builder({ project: async () => ({ linked: true, remote: { exists: false } }) })).vm
  await none.load()
  assert.equal(none.limitState, '')
  assert.equal(none.reasonText('BUDGET'), '这位客户本月 AI 费用上限的剩余金额不够回答这个问题')
})

test('an older case library is only said not to be upgraded: publishing again would not make it comparable (dev-board#3010)', async () => {
  const limit = { currency: 'CNY', monthlyCents: 3000, clients: 0, spent: [] }
  for (const [remote, limitState, unknown] of [[{}, 'unsupported', false], [{ limit, agentId: 7, version: 1 }, 'on', true]]) {
    const { vm } = await builder({
      project: async () => ({ linked: true, remote: { exists: true, status: 'ACTIVE', ...remote } }),
      updates: async () => ({ known: false }),
    })
    await vm.load(); await new Promise(resolve => setTimeout(resolve))
    assert.deepEqual([vm.updates.known, vm.limitState, vm.unknown], [false, limitState, unknown])
  }
})

test('the client portal knows nothing about limits or balances (dev-board#3010)', () => {
  for (const rel of ['components/dd/ClientAgentChat.vue', 'components/dd/DdClientWorkspace.vue'])
    assert.doesNotMatch(source(rel), /clientAgent\.limit|noBalance|NO_CREDITS|BUDGET|monthlyCents/, rel)
})

test('the builder template has no hard-coded text', () => {
  const text = source('components/client-agent/ClientAgentBuilder.vue')
  assert.doesNotMatch(text.slice(text.indexOf('<template>'), text.indexOf('<script>')), /\p{Script=Han}/u)
})

test('notes changed after publishing: the lawyer sees how many, and what is kept from AI comes first (dev-board#3010)', async () => {
  const PUBLISHED = '2026-12-20T04:00:00Z', AGAIN = '2026-12-28T04:00:00Z'
  let answer = { known: true, updates: 0, blocked: 0 }
  const asked = []
  const { vm } = await builder({
    project: async () => ({ linked: true, draft: { folders: ['客户须知'] }, remote: { exists: true, status: 'ACTIVE', agentId: 7, version: 1, publishedAt: PUBLISHED } }),
    updates: async (id, agentId, version) => { asked.push([agentId, version]); return answer },
    publish: async () => { answer = { known: true, updates: 0, blocked: 0 }; return { exists: true, status: 'ACTIVE', agentId: 7, version: 2, publishedAt: AGAIN } },
  })
  const settle = () => new Promise(resolve => setTimeout(resolve))
  await vm.load(); await settle()
  assert.equal(vm.outdated, false, 'nothing changed')
  answer = { known: true, updates: 3, blocked: 1 }
  await vm.loadUpdates()
  assert.equal(vm.outdated, true)
  vm.remote.status = 'PAUSED'
  assert.equal(vm.outdated, false, 'clients see nothing while it is paused')
  vm.remote.status = 'ACTIVE'
  await vm.publish(); await settle()
  assert.deepEqual(asked, [[7, 1], [7, 1], [7, 2]], 'compared with the version clients see')
  assert.equal(vm.outdated, false)
  answer = { known: false }
  await vm.loadUpdates()
  assert.equal(vm.outdated, false)
  assert.equal(vm.updates.known, false)
  assert.match(vm.$t('clientAgent.updates.count', { count: 3, time: '12/20 12:00' }), /3 处更新.*仍是 12\/20 12:00/)

  const text = source('components/client-agent/ClientAgentBuilder.vue')
  const notice = text.slice(text.indexOf('v-if="outdated"'), text.indexOf('</div>', text.indexOf('v-if="outdated"')))
  assert.ok(notice.indexOf('updates.blocked') > 0 && notice.indexOf('updates.blocked') < notice.indexOf('updates.count'))
  assert.match(notice, /@click="publish"/)
  assert.match(notice, /v-if="updates\.blocked"[^>]*@click="toggleStatus"/, 'pausing is one click away while clients may still see it')
  assert.match(text, /v-if="unknown"[^>]*>\{\{ \$t\('clientAgent\.updates\.unknown'\)/)
})

test('notes that cannot be read and a failed comparison are each said, and the last result stays (dev-board#3010)', async () => {
  let answer = async () => ({ known: true, updates: 2, blocked: 0, unreadable: 1 })
  const { vm } = await builder({
    project: async () => ({ linked: true, draft: { folders: ['客户须知'] }, remote: { exists: true, status: 'ACTIVE', version: 1, publishedAt: 'a' } }),
    updates: () => answer(),
    publish: async () => ({ exists: true, status: 'ACTIVE', version: 2, publishedAt: 'b' }),
  })
  const settle = () => new Promise(resolve => setTimeout(resolve))
  await vm.load(); await settle()
  assert.deepEqual([vm.outdated, vm.unreadable, vm.updatesFailed], [true, 1, false])
  answer = async () => { throw new Error('offline') }
  await vm.loadUpdates()
  assert.deepEqual([vm.outdated, vm.updates.updates, vm.updatesFailed], [true, 2, true], 'the earlier result stays, and the failure is said')
  answer = async () => ({ known: true, updates: 0, blocked: 0, unreadable: 0 })
  await vm.loadUpdates()
  assert.deepEqual([vm.outdated, vm.unreadable, vm.updatesFailed], [false, 0, false])
  answer = async () => { throw new Error('offline') }
  await vm.loadUpdates()
  assert.equal(vm.updatesFailed, true)
  answer = () => new Promise(() => {})
  await vm.publish()
  assert.deepEqual([vm.updates, vm.updatesFailed], [null, false], 'a new version starts clean')

  const text = source('components/client-agent/ClientAgentBuilder.vue')
  assert.match(text, /v-if="unreadable"[^>]*role="status"[^>]*>\{\{ \$t\('clientAgent\.updates\.unreadable'/)
  assert.match(text, /v-if="updatesFailed"[^>]*role="status"[^>]*>\{\{ outdated \|\| unreadable \? \$t\('clientAgent\.updates\.failedKept'\) : \$t\('clientAgent\.updates\.failed'\)/)
  assert.match(vm.$t('clientAgent.updates.failed'), /这次没能比对/)
  assert.match(vm.$t('clientAgent.updates.failedKept'), /这次没能比对.*之前查到的结果/)
})

test('deleting the assistant takes its update reminder and a failed comparison with it', async () => {
  let answer = async () => ({ known: true, updates: 2, blocked: 0, unreadable: 1 })
  const { vm } = await builder({
    project: async () => ({ linked: true, draft: { folders: ['客户须知'] }, remote: { exists: true, status: 'ACTIVE', version: 1, publishedAt: 'a' } }),
    updates: () => answer(),
  })
  await vm.load(); await new Promise(resolve => setTimeout(resolve))
  answer = async () => { throw new Error('offline') }
  await vm.loadUpdates()
  assert.deepEqual([vm.unreadable, vm.updatesFailed], [1, true])
  vm.remove(); await new Promise(resolve => setTimeout(resolve))
  assert.deepEqual([vm.remote, vm.updates, vm.updatesFailed], [{ exists: false }, null, false])
})

test('a failure about an earlier version is not shown for the new one', async () => {
  let fail
  const { vm } = await builder({ updates: () => new Promise((resolve, reject) => { fail = reject }) })
  vm.remote = { exists: true, status: 'ACTIVE', version: 1, publishedAt: 'a' }
  const waiting = vm.loadUpdates()
  vm.remote = { exists: true, status: 'ACTIVE', version: 2, publishedAt: 'b' }
  fail(new Error('late'))
  await waiting
  assert.equal(vm.updatesFailed, false)
})

test('an answer about an earlier version or another case is dropped', async () => {
  // published again, or deleted and published anew elsewhere: the time may well be the same
  for (const next of [{ agentId: 7, version: 2 }, { agentId: 8, version: 1 }]) {
    let release
    const { vm } = await builder({ updates: () => new Promise(resolve => { release = resolve }) })
    vm.remote = { exists: true, status: 'ACTIVE', agentId: 7, version: 1, publishedAt: 'a' }
    const waiting = vm.loadUpdates()
    vm.remote = { exists: true, status: 'ACTIVE', ...next, publishedAt: 'a' }
    release({ known: true, updates: 5, blocked: 0 })
    await waiting
    assert.equal(vm.updates, null)
  }
})
