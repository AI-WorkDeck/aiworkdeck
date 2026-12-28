// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { joinManagedBlock, memoryReasonText, splitManagedBlock } from '../../src/composables/memoryBrowserState.mjs'

const source = readFileSync(
  new URL('../../src/components/MemoryBrowser.vue', import.meta.url), 'utf8')

function deferred() {
  let resolve
  const promise = new Promise((done) => { resolve = done })
  return { promise, resolve }
}

function loadOptions(api, uni, setGlobalOverlay) {
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
    .replace(/import\s*\{[\s\S]*?\}\s*from\s*'@\/services\/api\.js'\s*/, '')
    .replace(/import\s*\{[^}]*\}\s*from\s*'@\/composables\/memoryBrowserState\.mjs'\s*/, '')
    .replace(/import\s*\{\s*setGlobalOverlay\s*\}\s*from\s*'@\/utils\/overlayState\.js'\s*/, '')
    .replace(/export\s+default/, 'return')
  return new Function(
    'deleteMemoryFile', 'downloadMemoryFile', 'getMemoryFile', 'getMemoryFiles',
    'getMemorySpaces', 'saveMemoryFile', 'markdownFileLinks', 'joinManagedBlock', 'memoryReasonText', 'splitManagedBlock',
    'setGlobalOverlay', 'uni', 'getMemoryFacts', 'clearMemoryFacts', script,
  )(
    api.deleteMemoryFile, api.downloadMemoryFile, api.getMemoryFile, api.getMemoryFiles,
    api.getMemorySpaces, api.saveMemoryFile, () => [], joinManagedBlock, memoryReasonText, splitManagedBlock,
    setGlobalOverlay, uni, api.getMemoryFacts, api.clearMemoryFacts,
  )
}

// setGlobalOverlay 默认是空操作：大多数用例不关心弹窗态的全局 overlay 计数，
// 只有专门测它的用例（见文末）才会传入一个能记录调用的 spy。
function makeVm(api, uni = { showToast() {}, showModal() {} }, setGlobalOverlay = () => {}) {
  const options = loadOptions(api, uni, setGlobalOverlay)
  const vm = Object.assign({ open: true, projectId: 7, inline: false, $t: (key) => key }, options.data())
  for (const [name, method] of Object.entries(options.methods)) vm[name] = method.bind(vm)
  for (const [name, computed] of Object.entries(options.computed)) {
    Object.defineProperty(vm, name, { get: computed.bind(vm) })
  }
  vm.watchers = options.watch
  // mounted/beforeUnmount 不像 methods 那样被自动绑定进 vm——只有明确测生命周期钩子
  // 的用例（见文末的 overlay 组）才需要它们，这里只是把它们暴露出来供按需调用。
  if (options.mounted) vm.mounted = options.mounted.bind(vm)
  if (options.beforeUnmount) vm.beforeUnmount = options.beforeUnmount.bind(vm)
  return vm
}

const space = (id) => ({ id, label: id, available: true, writable: true })
const file = (owner, revision = 2) => ({ path: 'remember.md', content: `${owner} content`, revision, writable: true })

test('a late file read cannot attach the old space document to the new active space', async () => {
  const oldRead = deferred()
  const api = {
    getMemoryFiles: async () => [{ path: 'remember.md' }],
    getMemoryFile: (spaceId) => spaceId === 'personal' ? oldRead.promise : Promise.resolve(file('team')),
  }
  const vm = makeVm(api)
  vm.activeSpace = space('personal')

  const pendingOldRead = vm.openFile('remember.md')
  await vm.selectSpace(space('team:1'))
  oldRead.resolve(file('personal'))
  await pendingOldRead

  assert.equal(vm.activeSpace.id, 'team:1')
  assert.equal(vm.current.content, 'team content')
  assert.equal(vm.draft, 'team content')
})

test('a late save response cannot replace a document opened in another space', async () => {
  const oldSave = deferred()
  const api = {
    getMemoryFiles: async () => [{ path: 'remember.md' }],
    getMemoryFile: async () => file('team'),
    saveMemoryFile: () => oldSave.promise,
  }
  const vm = makeVm(api)
  vm.activeSpace = space('personal')
  vm.current = file('personal', 1)
  vm.currentSpaceId = 'personal'
  vm.draft = 'personal edit'

  const pendingSave = vm.saveCurrent()
  await vm.selectSpace(space('team:1'))
  oldSave.resolve(file('personal saved', 2))
  await pendingSave

  assert.equal(vm.activeSpace.id, 'team:1')
  assert.equal(vm.current.content, 'team content')
  assert.equal(vm.draft, 'team content')
})

test('delete confirmation keeps the file identity shown in the modal', async () => {
  let modal
  const deletes = []
  const api = {
    deleteMemoryFile: async (...args) => { deletes.push(args) },
    getMemoryFiles: async () => [],
  }
  const vm = makeVm(api, {
    showToast() {},
    showModal(options) { modal = options },
  })
  vm.activeSpace = space('personal')
  vm.current = { path: 'a.md', revision: 3, writable: true }
  vm.currentSpaceId = 'personal'
  vm.confirmDelete()
  vm.current = { path: 'b.md', revision: 8, writable: true }

  await modal.success({ confirm: true })

  assert.deepEqual(deletes, [['personal', 'a.md', 3]])
})

test('selecting a visible space supersedes a pending space refresh without leaving loading stuck', async () => {
  const oldSpaces = deferred()
  const vm = makeVm({
    getMemorySpaces: () => oldSpaces.promise,
    getMemoryFiles: async () => [],
  })
  vm.spaces = [space('team:1')]

  const pendingRefresh = vm.loadSpaces()
  assert.equal(vm.loading, true)
  await vm.selectSpace(vm.spaces[0])
  assert.equal(vm.loading, false)

  oldSpaces.resolve([space('personal')])
  await pendingRefresh
  assert.equal(vm.loading, false)
  assert.equal(vm.activeSpace.id, 'team:1')
})

test('changing project while open reloads its project-scoped spaces', async () => {
  const projects = []
  const vm = makeVm({
    getMemorySpaces: async (projectId) => { projects.push(projectId); return [] },
  })
  vm.projectId = 8

  await vm.watchers.projectId.call(vm)

  assert.deepEqual(projects, [8])
})

test('a delete refresh superseded by navigation does not issue another read in the new space', async () => {
  const oldRefresh = deferred()
  const reads = []
  const vm = makeVm({
    deleteMemoryFile: async () => {},
    getMemoryFiles: (spaceId) => spaceId === 'personal'
      ? oldRefresh.promise
      : Promise.resolve([{ path: 'team.md' }]),
    getMemoryFile: async (spaceId, path) => {
      reads.push([spaceId, path])
      return { path, content: 'team', revision: 1, writable: true }
    },
  })
  vm.activeSpace = space('personal')
  vm.current = { path: 'old.md', revision: 1, writable: true }
  vm.currentSpaceId = 'personal'

  const pendingDelete = vm.deleteCurrent()
  await Promise.resolve()
  await vm.selectSpace(space('team:1'))
  oldRefresh.resolve([{ path: 'personal-next.md' }])
  await pendingDelete

  assert.deepEqual(reads, [['team:1', 'team.md']])
})

// v0.38.3 走查 D5：uni 的 v-model 有 100ms 节流，打完字立刻点保存/创建，
// data 里还是旧值，末尾几个字就丢了。保存与创建必须读控件当下的值。
const liveRef = (value) => ({ $el: { querySelector: () => ({ value }) } })

test('D5: save right after typing sends what the editor shows, not the throttled v-model value', async () => {
  const saves = []
  const vm = makeVm({
    saveMemoryFile: async (payload) => { saves.push(payload); return { ...payload, revision: 2, writable: true } },
    getMemoryFiles: async () => [{ path: 'remember.md' }],
  })
  vm.activeSpace = space('personal')
  vm.current = file('personal', 1)
  vm.currentSpaceId = 'personal'
  vm.draft = 'personal content'
  vm.$refs = { editor: liveRef('personal content plus the last words') }

  await vm.saveCurrent()

  assert.equal(saves.length, 1)
  assert.equal(saves[0].content, 'personal content plus the last words')
  assert.equal(vm.draft, 'personal content plus the last words')
})

test('D5: creating a topic right after typing uses the input value shown on screen', async () => {
  const saves = []
  const vm = makeVm({
    saveMemoryFile: async (payload) => { saves.push(payload); return { path: payload.path, revision: 1, content: payload.content } },
    getMemoryFiles: async () => [],
    getMemoryFile: async (spaceId, path) => ({ path, revision: 1, content: '', writable: true }),
  })
  vm.activeSpace = space('personal')
  vm.newTopic = 'client-pre'
  vm.$refs = { topicInput: liveRef('client-preferences') }

  await vm.createTopic({ detail: { x: 1, y: 2 } })

  assert.equal(saves[0]?.path, 'client-preferences.md')
})

test('D5: the confirm event value wins over a stale v-model value', async () => {
  const saves = []
  const vm = makeVm({
    saveMemoryFile: async (payload) => { saves.push(payload); return { path: payload.path, revision: 1, content: payload.content } },
    getMemoryFiles: async () => [],
    getMemoryFile: async (spaceId, path) => ({ path, revision: 1, content: '', writable: true }),
  })
  vm.activeSpace = space('personal')
  vm.newTopic = 'deadl'

  await vm.createTopic({ detail: { value: 'deadlines' } })

  assert.equal(saves[0]?.path, 'deadlines.md')
})

test('D2: content over the 128 KiB contract is refused locally with a message instead of a failed request', async () => {
  const saves = []
  const toasts = []
  const vm = makeVm({ saveMemoryFile: async (payload) => { saves.push(payload); return payload } },
    { showToast(options) { toasts.push(options.title) }, showModal() {} })
  vm.activeSpace = space('personal')
  vm.current = file('personal', 1)
  vm.currentSpaceId = 'personal'
  vm.draft = '中'.repeat(50000) // 150000 UTF-8 bytes
  vm.$refs = {}

  assert.equal(vm.draftTooLarge, true)
  await vm.saveCurrent()

  assert.equal(saves.length, 0)
  assert.deepEqual(toasts, ['chat.memoryTooLarge'])
})

test('unsaved edits are flagged until the save lands', async () => {
  const vm = makeVm({})
  vm.current = file('personal', 1)
  vm.draft = 'personal content'
  vm.serverDraft = 'personal content'
  assert.equal(vm.hasUnsavedChanges, false)
  vm.draft = 'personal content edited'
  assert.equal(vm.hasUnsavedChanges, true)
})

// dev-board#879: 设置页「记忆」栏目从「点按钮才弹窗」改成内嵌编辑（inline），
// 而 ChatInterface 里的原弹窗保留不变。inline 态既不该有背景遮罩/关闭钮，
// 也不该去接管桌面端 BrowserView 的遮挡（那是给「盖住全屏」的弹窗用的，
// 内嵌态根本不盖任何东西）。

test('inline mode never emits close on backdrop tap and never touches the global overlay', async () => {
  const calls = []
  const vm = makeVm({ getMemorySpaces: async () => [] }, undefined, (active) => calls.push(active))
  let closed = false
  vm.$emit = (name) => { if (name === 'close') closed = true }
  vm.inline = true

  vm.open = true
  vm.mounted()
  vm.onBackdropTap()
  await vm.watchers.open.call(vm, false)
  vm.beforeUnmount()

  assert.equal(closed, false)
  assert.deepEqual(calls, [])
})

test('popup mode emits close on backdrop tap', () => {
  const vm = makeVm({ getMemorySpaces: async () => [] })
  let closed = false
  vm.$emit = (name) => { if (name === 'close') closed = true }
  vm.inline = false

  vm.onBackdropTap()

  assert.equal(closed, true)
})

test('popup mode holds the global overlay while open, once per open/close transition', async () => {
  const calls = []
  const vm = makeVm({ getMemorySpaces: async () => [] }, undefined, (active) => calls.push(active))
  vm.inline = false
  vm.open = false

  vm.mounted() // mounted closed: must not touch the overlay
  assert.deepEqual(calls, [])

  vm.open = true
  await vm.watchers.open.call(vm, true)
  assert.deepEqual(calls, [true])

  // re-firing the same value (e.g. a redundant watcher tick) must not double-count
  await vm.watchers.open.call(vm, true)
  assert.deepEqual(calls, [true])

  vm.open = false
  await vm.watchers.open.call(vm, false)
  assert.deepEqual(calls, [true, false])
})

test('popup mode releases the overlay on unmount even if it was never explicitly closed first', async () => {
  const calls = []
  const vm = makeVm({ getMemorySpaces: async () => [] }, undefined, (active) => calls.push(active))
  vm.inline = false
  vm.open = true
  vm.mounted()
  assert.deepEqual(calls, [true])

  vm.beforeUnmount()
  assert.deepEqual(calls, [true, false])

  // unmounting again (or any further release) must not drive another false call
  // for a slot this instance no longer holds
  vm.beforeUnmount()
  assert.deepEqual(calls, [true, false])
})

test('the template gates the mask, header, and close button on !inline so the settings-page embed renders no dialog chrome', () => {
  const template = source.match(/<template>([\s\S]*?)<\/template>/)[1]
  assert.match(template, /:class="inline \? 'memory-inline' : 'memory-mask'"/)
  assert.match(template, /:class="inline \? 'memory-panel-inline' : 'memory-dialog'"/)
  assert.match(template, /<view v-if="!inline" class="memory-header">/)
})

// patrol 1201-2255: remember.md shows no internal markers, and saving puts the topic block back.
test('remember.md opens without the managed markers and saves with them restored', async () => {
  const stored = '# Personal Memory\n<!-- memory-topics:start -->\n- [Prefs](prefs.md)\n<!-- memory-topics:end -->\n'
  const saved = []
  const api = {
    getMemoryFiles: async () => [{ path: 'remember.md' }, { path: 'prefs.md' }],
    getMemoryFile: async () => ({ path: 'remember.md', content: stored, revision: 1, writable: true }),
    saveMemoryFile: async (req) => { saved.push(req); return { path: 'remember.md', content: req.content, revision: 2, writable: true } },
  }
  const vm = makeVm(api)
  vm.activeSpace = space('personal')
  await vm.openFile('remember.md')
  assert.equal(vm.draft, '# Personal Memory\n')
  assert.equal(vm.hasUnsavedChanges, false)
  vm.draft = '# Personal Memory\nPrefers short answers.\n'
  await vm.saveCurrent()
  assert.equal(saved.length, 1)
  assert.equal(saved[0].content, '# Personal Memory\n<!-- memory-topics:start -->\n- [Prefs](prefs.md)\n<!-- memory-topics:end -->\nPrefers short answers.\n')
  assert.equal(vm.draft, '# Personal Memory\nPrefers short answers.\n')
  assert.equal(vm.hasUnsavedChanges, false)
})

test('unavailable team and firm scopes show labels, not the raw reason codes', () => {
  const vm = makeVm({})
  assert.equal(vm.reasonText('no_team', 'chat.memoryUnavailable'), 'team.memoryNoTeam')
  assert.equal(vm.reasonText('no_firm', 'chat.memoryUnavailable'), 'team.memoryNoFirm')
  assert.ok(!/space\.reason \|\|/.test(source) && !/activeSpace\.reason \|\|/.test(source), 'template still prints a raw reason')
})

// dev-board#2801：AI 自己记下的项目要点不是文件，只有项目空间有；能看，能写的人才能清。
test('project facts show only for the project space and can be cleared there', async () => {
  const cleared = [], asked = []
  const api = {
    getMemorySpaces: async () => [space('personal'), { ...space('project:7'), scope: 'project' }],
    getMemoryFiles: async () => [{ path: 'remember.md' }], getMemoryFile: async id => file(id),
    getMemoryFacts: async id => { asked.push(id); return { content: '- 交易各方' } },
    clearMemoryFacts: async id => { cleared.push(id) },
  }
  let confirm
  const vm = makeVm(api, { showToast() {}, showModal: options => { confirm = options.success } })
  await vm.loadSpaces()
  assert.deepEqual([vm.activeSpace.id, vm.facts, asked], ['personal', '', []])
  vm.scope = 'project'
  await vm.loadSpaces()
  assert.deepEqual([vm.activeSpace.id, vm.facts, asked], ['project:7', '- 交易各方', ['project:7']])
  vm.confirmClearFacts(); await confirm({ confirm: false })
  assert.deepEqual([cleared, vm.facts], [[], '- 交易各方'])
  vm.confirmClearFacts(); await confirm({ confirm: true })
  assert.deepEqual([cleared, vm.facts], [['project:7'], ''])
  vm.activeSpace = { ...vm.activeSpace, writable: false }; confirm = null
  vm.confirmClearFacts()
  assert.equal(confirm, null)
})

test('the date of a page is written the way the interface language writes it, in the common calendar', () => {
  const vm = makeVm({})
  const written = (locale) => { vm.$i18n = { locale }; return vm.formatUpdated('2026-12-25T23:46:35') }
  assert.equal(written('zh-CN'), '2026年12月25日 23:46')
  assert.match(written('en-US'), /^Dec 25, 2026, 11:46\sPM$/)
  assert.match(written('ar-SA'), /2026|٢٠٢٦/)
  assert.equal(vm.formatUpdated('not a date'), 'not a date')
})
