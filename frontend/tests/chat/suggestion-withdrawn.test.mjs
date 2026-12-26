// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2793: a suggestion made before AI changes were rejected, undone or rolled back must not stay on screen.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { JSDOM } from 'jsdom'
import { compile } from '@vue/compiler-dom'
import { AI_CHANGES_WITHDRAWN, announceAiChangesWithdrawn, createWithdrawalReporter, withdrawsChanges } from '../../src/utils/aiChangesWithdrawn.js'
import { startEditorEndpoint } from '../../src/composables/zetaOfficeEditorEndpoint.js'

// Vue keeps the document it was loaded with, so the page has to exist first.
const { window } = new JSDOM('<div id="input" contenteditable></div>', { pretendToBeVisual: true })
const { document } = window
Object.assign(globalThis, { window, document })
for (const name of ['Element', 'HTMLElement', 'SVGElement', 'Node']) globalThis[name] = window[name]
const Vue = await import('vue')

const read = path => readFileSync(new URL(`../../src/${path}`, import.meta.url), 'utf8')
const tick = () => new Promise(resolve => setTimeout(resolve, 0))

function fakeUni() {
  const handlers = new Map()
  return {
    $on: (name, fn) => handlers.set(name, [...(handlers.get(name) || []), fn]),
    $off: (name, fn) => handlers.set(name, (handlers.get(name) || []).filter(f => f !== fn)),
    $emit: (name, ...args) => (handlers.get(name) || []).forEach(fn => fn(...args)),
    getStorageSync: () => '', setStorageSync() {}, handlers,
  }
}

async function mount({ suggest, streaming = Vue.ref(false) }) {
  globalThis.uni = fakeUni()
  const input = document.getElementById('input')
  input.getClientRects = () => [{}]
  const calls = { withdrawn: [], suggest: 0 }
  const source = read('composables/useChatSuggestions.js').replace(/^import .*$/gm, '').replace(/^export /gm, '')
  const useChatSuggestions = new Function('computed', 'ref', 'watch', 'onBeforeUnmount', 'nextTick', 'requestChatSuggestion',
    'recordChatSuggestionFeedback', 'withdrawChatSuggestions', 'isDesktopHost', 'AI_CHANGES_WITHDRAWN', `${source}\nreturn useChatSuggestions`)(
    Vue.computed, Vue.ref, Vue.watch, Vue.onBeforeUnmount, Vue.nextTick,
    () => { calls.suggest++; return suggest() }, async () => {}, async scope => { calls.withdrawn.push(scope.conversationId) }, () => true, AI_CHANGES_WITHDRAWN)
  let finish, chips
  const app = Vue.createApp({
    setup() {
      chips = useChatSuggestions({ conversationId: Vue.ref('c1'), modelId: Vue.ref('m'), projectId: () => 1, activeFileId: () => 2,
        input: Vue.ref(input), inputPrompt: Vue.ref(''), streaming, readOnly: () => false, identity: () => 'u',
        onFinished: fn => { finish = fn } })
      return () => null
    },
  })
  app.mount(document.createElement('div'))
  return { chips, calls, finish: () => finish(), app }
}

test('rejecting AI changes removes the shown suggestion and marks the conversation once, without a new request', async () => {
  const { chips, calls, finish, app } = await mount({ suggest: async () => ({ id: 's', text: '修改后合同中的违约金比例已是 0.1%，请用新比例重新计算' }) })
  await finish()
  assert.ok(chips.show.value)
  assert.match(chips.suggestion.value.text, /0\.1%/)
  announceAiChangesWithdrawn()
  assert.equal(chips.suggestion.value, null)
  assert.ok(!chips.show.value)
  announceAiChangesWithdrawn()
  await tick()
  assert.deepEqual(calls.withdrawn, ['c1'])
  assert.equal(calls.suggest, 1, 'no new model call')
  assert.equal(chips.suggestion.value, null)
  app.unmount()
  assert.deepEqual(uni.handlers.get(AI_CHANGES_WITHDRAWN), [])
})

test('a suggestion still being generated when the changes are withdrawn is never shown', async () => {
  let release
  const { chips, finish, app } = await mount({ suggest: () => new Promise(resolve => { release = resolve }) })
  const done = finish()
  await tick()
  announceAiChangesWithdrawn()
  release({ id: 's', text: '请用新比例重新计算' })
  await done
  assert.equal(chips.suggestion.value, null)
  app.unmount()
})

test('withdrawn while the answer is still being written: told again at the end, and nothing is suggested for that answer', async () => {
  const streaming = Vue.ref(true)
  const { chips, calls, finish, app } = await mount({ streaming, suggest: async () => ({ id: 's', text: '违约金已是0.1%，请重新计算' }) })
  announceAiChangesWithdrawn(); await tick()
  streaming.value = false; await finish(); await tick()
  assert.deepEqual([calls.withdrawn.length, calls.suggest, chips.suggestion.value], [2, 0, null])
  // the next turn is an ordinary one again
  streaming.value = true; await tick(); streaming.value = false; await finish()
  assert.equal(calls.suggest, 1)
  app.unmount()
})

test('a second withdrawal after a stopped or failed turn is reported too', async () => {
  const streaming = Vue.ref(false)
  const { calls, finish, app } = await mount({ streaming, suggest: async () => null })
  await finish(); announceAiChangesWithdrawn(); await tick()
  streaming.value = true; streaming.value = false // stopped at once: no finish callback, no tick in between
  announceAiChangesWithdrawn(); await tick()
  assert.equal(calls.withdrawn.length, 2)
  app.unmount()
})

test('a blank answer is no suggestion', async () => {
  for (const answer of [null, { id: null, text: null }, { id: 's', text: '  ' }]) {
    const { chips, finish, app } = await mount({ suggest: async () => answer })
    await finish()
    assert.ok(!chips.show.value)
    app.unmount()
  }
})

test('both composers render nothing at all without a suggestion', () => {
  const tags = read('components/ChatInterface.vue').match(/<ChatSuggestionControl [\s\S]*?\/>/g)
  assert.equal(tags.length, 2)
  for (const tag of tags) {
    const render = suggestion => {
      const host = document.createElement('div')
      const app = Vue.createApp({ render: new Function('Vue', compile(tag).code)(Vue), components: { ChatSuggestionControl: { template: '', render: () => Vue.h('i') } },
        data: () => ({ visibleSuggestion: suggestion, chatSuggestions: { available: true, edit() {}, dismiss() {} } }) })
      app.mount(host)
      return host.children.length
    }
    assert.deepEqual([render(null), render({ id: 's', text: '列出风险点' })], [0, 1])
  }
})

// The workbench's own subscribe / unsubscribe code, with no chat panel mounted at all.
function workbench({ projectId = 3, active = true, desktop = true, send }) {
  globalThis.uni = fakeUni()
  const page = read('pages/project-overview/project-overview.vue')
  const on = page.match(/if \(isDesktopHost\(\)\) \{\n      const report = createWithdrawalReporter[\s\S]*?\n    \}/)[0]
  const off = page.match(/if \(this\._onAiChangesWithdrawn\) \{[\s\S]*?\n    \}/)[0]
  const names = ['isDesktopHost', 'createWithdrawalReporter', 'withdrawChatSuggestions', 'AI_CHANGES_WITHDRAWN']
  const bind = code => new Function(...names, code)
  const vm = { projectId, isActiveOverviewInstance: () => active }
  const values = [() => desktop, createWithdrawalReporter, send, AI_CHANGES_WITHDRAWN]
  bind(on).call(vm, ...values)
  return { vm, unmount: () => bind(off).call(vm, ...values) }
}

test('with no conversation open the workbench reports the matter itself', async () => {
  const sent = []
  const send = async scope => { sent.push(scope) }
  const page = workbench({ send })
  announceAiChangesWithdrawn(); await tick()
  announceAiChangesWithdrawn(8); await tick() // a proposal that belongs to another matter
  assert.deepEqual(sent, [{ projectId: 3 }, { projectId: 8 }])
  page.vm.projectId = '5'; announceAiChangesWithdrawn(); await tick()
  assert.deepEqual(sent.at(-1), { projectId: 5 })
  page.unmount(); announceAiChangesWithdrawn(); await tick()
  assert.equal(sent.length, 3)
  for (const other of [{ active: false }, { desktop: false }, { projectId: null }, { projectId: '' }]) {
    workbench({ send, ...other }); announceAiChangesWithdrawn(); await tick()
  }
  assert.equal(sent.length, 3, 'a covered page, the web version and no matter send nothing')
})

test('repeated undos while a report is on its way become one more report; a failed one does not block the next', async () => {
  const waiting = []
  const report = createWithdrawalReporter(() => 3, () => new Promise((resolve, reject) => waiting.push({ resolve, reject })))
  report(); report(); report()
  assert.equal(waiting.length, 1)
  waiting[0].reject(new Error('offline')); await tick()
  assert.equal(waiting.length, 2)
  waiting[1].resolve(); await tick()
  report(); assert.equal(waiting.length, 3)
})

test('a version rollback, a discarded session and an abandoned draft raise the signal; other version operations do not', async () => {
  const withdrawn = [], emitted = []
  const script = path => { const s = read(path); return (s.match(/<script>([\s\S]*?)<\/script>/)?.[1] ?? s).replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '') }
  const saved = globalThis.uni
  globalThis.uni = { showToast() {}, showModal: options => options.success({ confirm: true }) }
  let ids = [4], fails = false
  const api = async () => { if (fails) throw new Error('refused'); return { data: { affectedFileIds: ids } } }
  const announce = id => withdrawn.push(id)
  const actions = new Function('revertToVersion', 'markVersionMilestone', 'createDraft', 'announceAiChangesWithdrawn',
    script('composables/useVersionActions.js').replace('export function', 'function') + '\nreturn createVersionActions')(api, api, api, announce)({
    projectId: () => 3, t: k => k, isBusy: () => false, setBusy() {}, emit: name => emitted.push(name) })
  const bar = new Function('errorText', 'endWorkSession', 'discardWorkSession', 'suggestSessionTitle', 'switchToMainline', 'adoptDraft', 'abandonDraft',
    'announceAiChangesWithdrawn', script('components/version/WorkSessionBar.vue').replace(/export\s+default\s*\{/, 'return {'))(() => '', api, api, api, api, api, api, announce)
  const host = { ...bar.methods, projectId: 3, onDraft: { id: 9 }, busy: false, $t: k => k, $emit: name => emitted.push(name) }
  const rollbacks = [() => actions.confirmRevert('abc'), () => host.confirmDiscard(), () => host.confirmAbandon()]
  for (const run of rollbacks) { run(); await tick() }
  assert.deepEqual(withdrawn, [3, 3, 3])
  assert.deepEqual(emitted, ['reload-files', 'discarded', 'draft-abandoned'])
  await actions.createDraftFrom('abc', 'draft'); await host.returnToMainline(); await host.adopt()
  ids = []; for (const run of rollbacks) { run(); await tick() }
  fails = true; for (const run of rollbacks) { run(); await tick() }
  assert.equal(withdrawn.length, 3, 'nothing rewritten, refused, or not a rollback')
  globalThis.uni = saved
  // the shared reload (a colleague's version, a merge, a due-diligence import) stays silent
  assert.doesNotMatch(read('pages/project-overview/fileOpenTabs.js'), /announceAiChangesWithdrawn/)
})

test('undo and every reject command count as a withdrawal; accept, redo and refused commands do not', () => {
  const ok = { success: true }
  for (const [action, params] of [['undo', {}], ['resolve_revision', { action: 'reject' }], ['resolve_revisions', { action: 'reject' }],
    ['resolve_all_revisions', { action: 'reject' }], ['resolve_revision_at_cursor', { action: 'reject' }]]) {
    assert.equal(withdrawsChanges(action, params, ok), true, action)
    assert.equal(withdrawsChanges(action, { ...params, __agent: true }, ok), false, `the AI's own ${action}`)
    assert.equal(withdrawsChanges(action, params, { success: false }), false, action)
    assert.equal(withdrawsChanges(action, params, { success: false, outcomeUnknown: true }), true, action)
  }
  assert.equal(withdrawsChanges('resolve_revisions', { action: 'reject' }, { success: false, results: [{ success: false }, { success: true }] }), true)
  assert.equal(withdrawsChanges('resolve_all_revisions', { action: 'accept' }, ok), false)
  for (const action of ['redo', 'sheet_write_cells', 'slide_set_shape_text', 'find_replace']) assert.equal(withdrawsChanges(action, {}, ok), false)
})

test('every way of taking AI changes back raises the signal', () => {
  assert.equal(typeof startEditorEndpoint, 'function')
  assert.match(read('composables/zetaOfficeEditorEndpoint.js'), /withdrawsChanges\(action, params, result\)[\s\S]{0,120}type: 'changes-withdrawn'/)
  assert.match(read('components/LibreOfficeEditor.vue'), /msg\.type === 'changes-withdrawn'\) \{\s*announceAiChangesWithdrawn\(\)/)
  assert.match(read('zetaoffice/public/office_thread.js'), /if \(undone\) post\('undone'\)/)
  // the engine's own context menu: intercepted, reported after the native reject, left alone while our command runs
  const worker = read('zetaoffice/public/office_thread.js')
  assert.match(worker, /getInterceptedURLs\(\)[^\n]*'\.uno:RejectTrackedChange'[^\n]*'\.uno:RejectAllTrackedChanges'/)
  assert.match(worker, /indexOf\('\.uno:Reject'\) === 0 && !Object\.keys\(INFLIGHT\)\.length[\s\S]{0,140}native\.dispatch\(command, args\); post\('undone'\)/)
  // plain text: discarding the review and Cmd/Ctrl+Z
  const text = read('components/PlainTextEditor.vue')
  assert.match(text, /discardReview\(this\.projectId, this\.file\.id\)\s*announceAiChangesWithdrawn\(\)/)
  assert.match(text, /isUserEvent\('undo'\)\)\) announceAiChangesWithdrawn\(\)/)
  assert.match(read('zetaoffice/editor-main.js'), /d\.cmd === 'undone'\)[\s\S]{0,120}'changes-withdrawn'/)
  for (const file of ['components/ChatInterface.vue', 'components/PlainTextEditor.vue', 'utils/pendingRevisionStore.js'])
    assert.match(read(file), /^(?!import).*announceAiChangesWithdrawn\(/m, file)
})
