// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 记忆页上方「项目成员都能看到」的提示（dev-board#2669）：只在有别的律师的项目里出现；页面开着时加人也马上出现。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import zhChat from '../../src/locales/zh-CN/chat.js'
import zhShell from '../../src/locales/zh-CN/shell.js'
import zhFileTree from '../../src/locales/zh-CN/fileTree.js'
import { PROJECT_MEMBERS_CHANGED, hasOtherMembers, readProjectSharing } from '../../src/utils/projectSharing.js'

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom')
const { compileScript, parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement', 'Event', 'KeyboardEvent']) globalThis[key] = dom.window[key]
globalThis.requestAnimationFrame = (f) => setImmediate(f)
const Vue = require('vue/dist/vue.cjs.js')
const read = (rel) => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
const tick = async () => { for (let i = 0; i < 6; i++) { await new Promise((r) => setImmediate(r)); await Vue.nextTick() } }
const words = (key) => { const [ns, k] = key.split('.'); return ({ chat: zhChat, shell: zhShell, fileTree: zhFileTree, common: {} })[ns]?.[k] ?? key }
const NOTICE = '项目成员都能看到这里的内容，他们的 AI 也会用到。AI 会自动把对话里的案件事实存到这里。'

const OWNER = { userId: 1, username: 'lin', role: 'OWNER' }
const PEER = { userId: 2, username: 'zhou', role: 'COLLABORATOR' }
const CLIENT = { userId: 3, username: 'client-a', role: 'CLIENT' }

// 一个假的 uni 事件总线：工作台在 loadProjectMembers 结束时就是往这里 $emit
function bus() {
  const handlers = {}
  return {
    $on: (e, f) => { (handlers[e] ||= []).push(f) },
    $off: (e, f) => { handlers[e] = (handlers[e] || []).filter((h) => h !== f) },
    $emit: (e, p) => { for (const f of handlers[e] || []) f(p) },
    showToast: () => {},
    count: (e) => (handlers[e] || []).length,
  }
}

function server({ local = [OWNER], cloud = null } = {}) {
  const s = {
    local, cloud,
    getProjectMembers: async () => ({ code: 0, data: structuredClone(s.local) }),
    checkCloud: async () => ({ code: 0, data: { linked: !!s.cloud } }),
    getCloudMembers: async () => ({ code: 0, data: { members: structuredClone(s.cloud || []) } }),
  }
  return s
}

test('who counts: only other lawyers on the matter; clients and closed accounts do not', () => {
  assert.equal(hasOtherMembers([OWNER], []), false)
  assert.equal(hasOtherMembers([OWNER, PEER], []), true)
  assert.equal(hasOtherMembers([OWNER, CLIENT], []), false)
  assert.equal(hasOtherMembers([OWNER, { ...PEER, deleted: true }], []), false)
  // 案件库名单里的同一个人不算两个
  assert.equal(hasOtherMembers([{ ...OWNER, accountId: 'acc-1' }], [{ accountId: 'acc-1', username: 'awd_lin', role: 'OWNER' }]), false)
  assert.equal(hasOtherMembers([{ ...OWNER, accountId: 'acc-1' }], [{ accountId: 'acc-1', role: 'OWNER' }, { accountId: 'acc-2', username: 'awd_zhou', role: 'MEMBER' }]), true)
})

test('reading: local list, case library only when linked, failures count as not shared', async () => {
  assert.equal(await readProjectSharing(7, server()), false)
  assert.equal(await readProjectSharing(7, server({ local: [OWNER, PEER] })), true)
  assert.equal(await readProjectSharing(7, server({ cloud: [{ accountId: 'acc-9', username: 'awd_wu', role: 'MEMBER' }] })), true)
  const s = server({ local: [OWNER, PEER] })
  let cloudCalls = 0
  s.getCloudMembers = async () => { cloudCalls += 1; return { code: 0, data: { members: [] } } }
  await readProjectSharing(7, s)
  assert.equal(cloudCalls, 0, 'not linked: the case library is not asked')
  const broken = server({ local: [OWNER, PEER], cloud: [] })
  broken.getCloudMembers = async () => { throw new Error('offline') }
  assert.equal(await readProjectSharing(7, broken), true, 'case library down: the local list still decides')
  const down = server()
  down.getProjectMembers = async () => { throw new Error('403') }
  assert.equal(await readProjectSharing(7, down), false)
  assert.equal(await readProjectSharing(null, server({ local: [OWNER, PEER] })), false)
})

async function mountBrowser({ members, scope = 'project' }) {
  const uni = bus()
  const calls = []
  const { descriptor } = parse(read('components/MemoryBrowser.vue'))
  const source = descriptor.script.content.replace(/^import[\s\S]*?from\s*'[^']+'\s*$/gm, '').replace('export default', 'return')
  const spaces = [
    { id: 'p7', scope: 'project', label: '某案', available: true, writable: true },
    { id: 'u1', scope: 'user', label: '个人记忆', available: true, writable: true },
  ]
  const deps = {
    uni,
    PROJECT_MEMBERS_CHANGED,
    readProjectSharing,
    getProjectMembers: (...a) => { calls.push('members'); return members.getProjectMembers(...a) },
    checkCloud: (...a) => members.checkCloud(...a),
    getCloudMembers: (...a) => members.getCloudMembers(...a),
    getMemorySpaces: async () => structuredClone(spaces),
    getMemoryFiles: async () => [{ path: 'remember.md', title: '某案' }],
    getMemoryFacts: async () => ({ content: '当事人：甲公司' }),
    getMemoryFile: async (spaceId, path) => ({ path, revision: 1, content: '# 某案\n', writable: true }),
    saveMemoryFile: async () => ({}), deleteMemoryFile: async () => ({}), downloadMemoryFile: async () => ({}), clearMemoryFacts: async () => ({}),
    errorText: (e, f) => f, displayServerLabel: (_t, s) => s,
    joinManagedBlock: (t) => t, markdownFileLinks: () => [], memoryReasonText: (_t, _r, f) => f,
    splitManagedBlock: (text) => ({ text, block: null }), setGlobalOverlay: () => {},
  }
  const options = new Function(...Object.keys(deps), source)(...Object.values(deps))
  options.template = descriptor.template.content
  const host = document.body.appendChild(document.createElement('div'))
  const app = Vue.createApp({ render: () => Vue.h(options, { open: true, inline: true, projectId: 7, scope }) })
  app.config.globalProperties.$t = words
  app.config.compilerOptions.isCustomElement = (tag) => ['view', 'text'].includes(tag)
  app.directive('awd-modal', {})
  app.mount(host)
  await tick()
  const notice = () => host.querySelector('[data-shared-notice]')
  return { host, uni, calls, notice, close: () => { app.unmount(); host.remove() } }
}

test('memory page: single-member project has no notice', async () => {
  const p = await mountBrowser({ members: server() })
  assert.ok(p.host.querySelector('.memory-facts'), 'the fact card is on the page')
  assert.equal(p.notice(), null)
  p.close()
})

test('memory page: project with another lawyer shows the notice above the fact card and the files', async () => {
  const p = await mountBrowser({ members: server({ local: [OWNER, PEER] }) })
  assert.equal(p.notice()?.textContent.trim(), NOTICE)
  const order = [...p.host.querySelectorAll('[data-shared-notice], .memory-facts, .memory-body')].map((el) => el.className)
  assert.deepEqual(order, ['memory-shared-notice', 'memory-facts', 'memory-body memory-body-inline'])
  p.close()
})

test('memory page: a client is not another member', async () => {
  const p = await mountBrowser({ members: server({ local: [OWNER, CLIENT] }) })
  assert.equal(p.notice(), null)
  p.close()
})

test('memory page: the personal space has no notice even in a shared project', async () => {
  const p = await mountBrowser({ members: server({ local: [OWNER, PEER] }), scope: 'user' })
  assert.equal(p.host.querySelector('.memory-space.active').textContent.trim(), zhChat.memoryScopeUser)
  assert.equal(p.notice(), null)
  p.close()
})

test('memory page: a member added while the page is open makes the notice appear at once', async () => {
  const members = server()
  const p = await mountBrowser({ members })
  assert.equal(p.notice(), null)
  members.local = [OWNER, PEER] // 工作台里刚加了一个人
  p.uni.$emit(PROJECT_MEMBERS_CHANGED, { projectId: 7 })
  await tick()
  assert.equal(p.notice()?.textContent.trim(), NOTICE)
  // 另一个项目的变动不影响这一页
  members.local = [OWNER]
  p.uni.$emit(PROJECT_MEMBERS_CHANGED, { projectId: 8 })
  await tick()
  assert.ok(p.notice())
  p.close()
  assert.equal(p.uni.count(PROJECT_MEMBERS_CHANGED), 0, 'unmounting stops listening')
})

async function mountKept({ members, matter = true }) {
  const uni = bus()
  const { descriptor } = parse(read('components/KeptMemory.vue'))
  const compiled = compileScript(descriptor, { id: 'kept', inlineTemplate: true }).content
  const source = compiled.replace(/^import \{([^}]*)\} from ['"]vue['"]$/gm, (_, n) => `const {${n.replace(/ as /g, ': ')}} = Vue`)
    .replace(/^import .*$/gm, '').replace('export default', 'return')
  const deps = {
    Vue, uni, PROJECT_MEMBERS_CHANGED, readProjectSharing,
    memoryToOpen: Vue.ref(null), formatDay: () => '12月1日', t: words,
    getProjectMembers: (...a) => members.getProjectMembers(...a),
    checkCloud: (...a) => members.checkCloud(...a),
    getCloudMembers: (...a) => members.getCloudMembers(...a),
    getKeptLines: async () => ({ matter, lines: [{ space: 'project', path: 'kept/a.md', revision: 1, text: '函末写明回复期限', date: '2025-11-03T10:20:00', writable: true }] }),
    changeKeptLine: async () => ({}),
    MemoryBrowser: { template: '<div />' },
    SettingsSection: { props: ['title'], template: '<section><h2>{{ title }}</h2><slot name="actions" /><slot /></section>' },
  }
  const component = new Function(...Object.keys(deps), source)(...Object.values(deps))
  const host = document.body.appendChild(document.createElement('div'))
  const app = Vue.createApp({ render: () => Vue.h(component, { projectId: 7 }) })
  app.config.globalProperties.$t = words
  app.mount(host)
  await tick()
  return { host, uni, notice: () => host.querySelector('[data-shared-notice]'), close: () => { app.unmount(); host.remove() } }
}

test('「AI 记住的」page: notice only in a shared matter, and it appears when a member is added', async () => {
  const single = await mountKept({ members: server() })
  assert.ok(single.host.querySelector('[data-kept]'))
  assert.equal(single.notice(), null)
  single.close()

  const noMatter = await mountKept({ members: server({ local: [OWNER, PEER] }), matter: false })
  assert.equal(noMatter.notice(), null, 'no matter open: nothing here is shared')
  noMatter.close()

  const members = server()
  const p = await mountKept({ members })
  assert.equal(p.notice(), null)
  members.local = [OWNER, PEER]
  p.uni.$emit(PROJECT_MEMBERS_CHANGED, { projectId: 7 })
  await tick()
  assert.equal(p.notice()?.textContent.trim(), NOTICE)
  p.close()
})

test('every locale has the notice', async () => {
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => d.name)
  assert.equal(locales.length, 20)
  for (const loc of locales) {
    const mod = await import(new URL(`${loc}/chat.js`, dir))
    assert.ok(String(mod.default.memorySharedNotice || '').trim(), loc)
  }
})

// 工作台那一端：加人成功后 onInviteMemberSuccess → loadProjectMembers，结束时广播；记忆页就在同一个总线上听。
const overview = read('pages/project-overview/project-overview.vue')
function overviewMethod(name, deps) {
  const match = overview.match(new RegExp(`\\n    async ${name}\\([^\\n]*\\) \\{\\n([\\s\\S]*?)\\n    \\},`))
  assert.ok(match, name)
  return new Function(...Object.keys(deps), `return async function() {${match[1]}}`)(...Object.values(deps))
}

for (const linked of [false, true]) {
  test(`workbench: adding a member (${linked ? 'case library' : 'local'} project) updates an open memory page`, async () => {
    const members = linked ? server({ cloud: [{ accountId: 'acc-1', username: 'awd_lin', role: 'OWNER' }] }) : server()
    members.local = [{ ...OWNER, accountId: 'acc-1' }]
    const p = await mountBrowser({ members })
    assert.equal(p.notice(), null)
    const { mergeMembers } = await import('../../src/utils/mergeMembers.js')
    const vm = {
      projectId: 7, projectInfoLoaded: true, hasNamedProject: true, collabCloud: { linked },
      async fetchCollabState() {},
    }
    vm.loadProjectMembers = overviewMethod('loadProjectMembers', {
      uni: p.uni, mergeMembers,
      getProjectMembers: (id) => members.getProjectMembers(id),
      getCloudMembers: (id) => members.getCloudMembers(id),
    }).bind(vm)
    vm.onInviteMemberSuccess = overviewMethod('onInviteMemberSuccess', {}).bind(vm)
    // 邀请成功：本机项目加在本机名单里，案件库项目加在库那边
    if (linked) members.cloud = [...members.cloud, { accountId: 'acc-2', username: 'awd_zhou', role: 'MEMBER' }]
    else members.local = [...members.local, PEER]
    await vm.onInviteMemberSuccess()
    await tick()
    assert.equal(p.notice()?.textContent.trim(), NOTICE)
    p.close()
  })
}

test('the workbench announces the same event name the memory page listens to', () => {
  assert.ok(overview.includes(`'${PROJECT_MEMBERS_CHANGED}'`))
})

// 欢迎页的项目列表也挂着加人弹窗，那里加人不经过工作台：弹窗自己广播，开着的记忆页照样马上出现提示。
for (const cloud of [false, true]) {
  test(`add-member dialog (${cloud ? 'case library' : 'local'}) tells an open memory page, wherever it was opened from`, async () => {
    const members = cloud ? server({ cloud: [{ accountId: 'acc-1', username: 'awd_lin', role: 'OWNER' }] }) : server()
    members.local = [{ ...OWNER, accountId: 'acc-1' }]
    const p = await mountBrowser({ members })
    assert.equal(p.notice(), null)
    const dialog = read('components/InviteMemberDialog.vue')
    const match = dialog.match(/\n    async submitMemberInvite\(\) \{\n([\s\S]*?)\n    \},/)
    assert.ok(match, 'submitMemberInvite')
    const submit = new Function('uni', 'PROJECT_MEMBERS_CHANGED', 'lookupIdentifier', 'addCloudMember', 'addProjectMember', 'setTimeout',
      `return async function() {${match[1]}}`)(
      p.uni, PROJECT_MEMBERS_CHANGED, (x) => x,
      async () => { members.cloud = [...members.cloud, { accountId: 'acc-2', username: 'awd_zhou', role: 'MEMBER' }] },
      async () => { members.local = [...members.local, PEER] },
      () => {})
    const vm = { loading: false, canSubmit: true, identifier: 'awd_zhou', isCloudTrack: cloud, projectId: 7, role: 'MEMBER',
      candidate: { displayName: '周' }, $t: (k) => k, $emit() {}, close() {} }
    await submit.call(vm)
    await tick()
    assert.equal(vm.errorMessage, '')
    assert.equal(p.notice()?.textContent.trim(), NOTICE)
    p.close()
  })
}

// 协作抽屉（案件库成员管理）里加人：抽屉报 members-changed，工作台接到后重读名单并广播，开着的记忆页马上出现提示。
test('collab drawer: adding a case-library member updates an open memory page', async () => {
  const members = server({ cloud: [{ accountId: 'acc-1', username: 'awd_lin', role: 'OWNER' }] })
  members.local = [{ ...OWNER, accountId: 'acc-1' }]
  const p = await mountBrowser({ members })
  assert.equal(p.notice(), null)
  assert.match(overview, /<CollabDialog[\s\S]*?@members-changed="loadProjectMembers"/)
  const { mergeMembers } = await import('../../src/utils/mergeMembers.js')
  const wb = { projectId: 7, projectInfoLoaded: true, hasNamedProject: true, collabCloud: { linked: true }, async fetchCollabState() {} }
  wb.loadProjectMembers = overviewMethod('loadProjectMembers', {
    uni: p.uni, mergeMembers,
    getProjectMembers: (id) => members.getProjectMembers(id),
    getCloudMembers: (id) => members.getCloudMembers(id),
  }).bind(wb)
  const drawer = read('components/collab/CollabDialog.vue')
  const match = drawer.match(/\n    async onAddMember\(\) \{\n([\s\S]*?)\n    \},/)
  assert.ok(match, 'onAddMember')
  const add = new Function('uni', 'addCloudMember', 'errorText', `return async function() {${match[1]}}`)(
    p.uni,
    async () => { members.cloud = [...members.cloud, { accountId: 'acc-2', username: 'awd_zhou', role: 'MEMBER' }] },
    (e, d) => d)
  const pending = []
  const vm = { memberBusy: false, candidate: { alreadyMember: false }, projectId: 7, addContact: 'awd_zhou', addRole: 'MEMBER',
    $t: (k) => k, clearCandidate() {}, async loadMembers() {},
    $emit(name) { if (name === 'members-changed') pending.push(wb.loadProjectMembers()) } }
  await add.call(vm)
  await Promise.all(pending)
  await tick()
  assert.equal(p.notice()?.textContent.trim(), NOTICE)
  p.close()
})
