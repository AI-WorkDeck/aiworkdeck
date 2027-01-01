// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3178: the engine stopped, words may be missing, and the user has not had the notice on screen yet: the file is
// still opening again, or it recovered behind another tab. Every way out says so first, once. Nothing missing or already
// seen: no question. The way out is the page's own code; what an editor says is tested in engine-crash-words / engine-stall.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { flushDirtyEditors } from '../../src/pages/project-overview/flushDirtyEditors.js'
import { createDesktopQuitGuard, flushQuitWorkbenches, registerQuitSave, unregisterQuitSave } from '../../src/utils/desktopQuitGuard.js'

const { tellLoss, quitQuestion } = await import('../../src/utils/untoldLoss.js').catch(() => ({}))
const read = path => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const page = read('pages/project-overview/project-overview.vue')
const method = (name, next) => page.slice(page.indexOf('    async ' + name + '('), page.indexOf(next, page.indexOf('    async ' + name + '(')))

const SAYS = 'on disk: 12:03, the last words may be missing'
/** state: reopening (the first seconds after the stop), recovered (behind another tab), fine (nothing missing or already seen) */
const editor = (state, name = 'Contract.docx') => {
  let untold = state === 'fine' ? '' : SAYS
  return { ready: state !== 'reopening', file: { id: 7, name }, dirty: false, saving: false, reloads: 0,
    flushSave: async () => true, untoldLoss: () => untold, lossTold: () => { untold = '' },
    reloadFromBackend: async function () { this.reloads++; return true } }
}
const dialogs = answer => {
  const shown = []
  globalThis.uni = { showModal: o => { shown.push(o); o.success({ confirm: answer }) }, showToast() {}, reLaunch: o => { shown.left = o.url; o.success?.() } }
  return shown
}
const checkDialog = shown => {
  assert.equal(shown.length, 1)
  assert.match(shown[0].title + shown[0].content, /Contract\.docx/)
  assert.match(shown[0].content, /on disk: 12:03, the last words may be missing/)
  assert.doesNotMatch(shown[0].content, /leaveBody/, 'not called "not saved yet"')
}

const ways = {
  'switching projects': vm => vm.leaveWorkbench('/project'),
  'opening another folder': vm => vm.flushBeforeLeaving(),
  'signing out': vm => vm.handleLogout().then(r => r !== false),
}
for (const [way, go] of Object.entries(ways)) for (const state of ['reopening', 'recovered', 'fine']) for (const answer of [true, false]) {
  test(`${way}, ${state}, ${answer ? 'leave' : 'stay'}`, async () => {
    const shown = dialogs(answer)
    let signedOut = false
    const vm = { _libreRefs: { 'left:7': editor(state) }, $t: k => k, confirmVersionBeforeLeaving: async () => true, leaveChat() {}, stayInChat() {} }
    Object.assign(vm, new Function('flushDirtyEditors', 'uni', 'confirmLeaveWithDrafts', 'leaveAttempt', 'clearSession', 'tellLoss', 'return {' +
      method('leaveWorkbench', '    goAllProjects()') + method('flushBeforeLeaving', '    async deleteWorkspaceProject(') + method('handleLogout', '    onFileTreeQuickAction(') + '}')(
      flushDirtyEditors, uni, async () => true, () => ({}), () => { signedOut = true }, tellLoss))
    const left = await go(vm)
    if (state === 'fine') { assert.equal(shown.length, 0); assert.equal(left, true); return }
    checkDialog(shown)
    assert.equal(left, answer)
    if (!answer) assert.equal(shown.left, undefined)
    if (way === 'signing out') assert.equal(signedOut, answer, 'the session is cleared only after the answer')
    await go(vm)
    assert.equal(shown.length, 1, 'said once')
  })
}

for (const state of ['reopening', 'recovered', 'fine']) for (const answer of [true, false]) {
  test(`quitting, ${state}, ${answer ? 'leave' : 'stay'}`, async t => {
    const shown = dialogs(answer)
    const vm = { _libreRefs: { 'left:7': editor(state) }, flushTabSnapshot() {} }
    const from = page.indexOf('registerQuitSave(this, async')
    new Function('registerQuitSave', 'flushDirtyEditors', page.slice(from, page.indexOf('\n    })\n', from) + 8)).call(vm, registerQuitSave, flushDirtyEditors)
    t.after(() => unregisterQuitSave(vm))
    const app = read('App.vue'), at = app.indexOf('leaveUnsaved: editors =>')
    const leaveUnsaved = new Function('uni', 'quitQuestion', 'return {' + app.slice(at, app.indexOf('progress: stage', at)) + '}').call({ $t: k => k }, uni, quitQuestion).leaveUnsaved
    const guard = createDesktopQuitGuard({ prepare: async () => ({ ready: true, running: 0, suspended: 0 }), abort: async () => ({ paused: 0 }),
      flush: flushQuitWorkbenches, confirm: async () => true, progress: async () => true, errorText: k => k, leaveUnsaved })
    const res = await guard.prepare()
    if (state === 'fine') { assert.equal(shown.length, 0); assert.deepEqual(res, { ok: true }); return }
    checkDialog(shown)
    assert.equal(res.ok, answer)
    assert.deepEqual(await guard.prepare(), { ok: true })
    assert.equal(shown.length, 1, 'said once')
  })
}

test('quitting with one file not saved and another with missing words: both by name, only the first is "not saved yet"', () => {
  const t = (k, p) => k + (p ? JSON.stringify(p) : '')
  const text = quitQuestion([{ file: { name: 'a.docx' }, dirty: true, unsavedCloseDetail: () => 'A' }, editor('recovered')], t)
  assert.match(text, /leaveBody\{"fields":"a\.docx"\}/)
  assert.match(text, /a\.docx — A\nContract\.docx — on disk/)
})

function pool(state) {
  const src = read('pages/project-overview/librePool.js').replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
  const from = src.indexOf('    scheduleLibreEvictRetry(key) {')
  const cut = (name, next) => src.slice(src.indexOf('    ' + name), src.indexOf(next, src.indexOf('    ' + name)))
  assert.ok(from > 0)
  const methods = new Function('LIBRE_WEIGHT_BUDGET', 'return {' + cut('clearLibreEvictRetry(key) {', '    notifyLibreEvictBlocked(') +
    cut('async evictLibreInstance(key) {', '    // 后端就地改了某文件的内容，而该文件**没有**') + cut('unloadInactiveLibreInstances(fileId) {', '    // 版本记录落了新的一版') + '}')(1)
  const inst = editor(state)
  const vm = { ...methods, _libreRefs: { 'left:7': inst }, libreLruKeys: ['left:1', 'left:7'], activeFileIdLeft: 1, activeFileIdRight: null, retries: 0, spares: [],
    libreWeightOf: () => 1, exceedsLibreInstanceBudget: () => true, notifyLibreEvictBlocked() {}, scheduleLibreEvictRetry() { this.retries++ }, pruneLibreSpare(key) { this.spares.push(key) } }
  return { vm, inst }
}
for (const state of ['reopening', 'recovered', 'fine']) {
  test(`a tab in the back is put away to save memory, ${state}`, async () => {
    const { vm, inst } = pool(state)
    await vm.evictLibreInstance('left:7')
    assert.equal(vm.libreLruKeys.includes('left:7'), state !== 'fine')
    assert.equal(vm.retries, state === 'fine' ? 0 : 1, 'tried again later')
    inst.lossTold()
    await vm.evictLibreInstance('left:7')
    assert.equal(vm.libreLruKeys.includes('left:7'), false)
  })
  test(`the file of a tab in the back is changed outside the editor, ${state}`, () => {
    const { vm, inst } = pool(state)
    vm.unloadInactiveLibreInstances(7)
    assert.equal(vm.libreLruKeys.includes('left:7'), state !== 'fine')
    assert.equal(inst.reloads, state === 'fine' ? 0 : 1, 'takes the new content in place')
    assert.deepEqual(vm.spares, state === 'fine' ? ['left:7'] : [])
  })
  test(`moving a tab to the other pane, ${state}: told, and moved`, async () => {
    const shown = dialogs(false)
    const src = read('pages/project-overview/tabDragSplit.js')
    const from = src.indexOf('    async flushTabBeforePaneMove(')
    const vm = { leftFiles: [{ id: 7 }], _libreRefs: { 'left:7': editor(state) }, useLibreEditor: () => true, $t: k => k }
    Object.assign(vm, new Function('tellLoss', 'return {' + src.slice(from, src.indexOf('\n    },\n', from) + 8) + '}')(tellLoss))
    assert.equal(await vm.flushTabBeforePaneMove(7, 'left'), true)
    if (state === 'fine') { assert.equal(shown.length, 0); return }
    checkDialog(shown)
    assert.equal(shown[0].showCancel, false)
  })
}

// In the browser the tabs come back first and the answer "this site has the editor" comes after them.
for (const pane of ['left', 'right']) test(`the file that was open when the page loaded keeps its editor when another one is opened, ${pane} pane`, () => {
  const src = read('pages/project-overview/librePool.js').replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
  const pool = new Function('host', 'isDesktopHost', src.replace('export const librePoolMethods = {', 'return {'))({}, () => false)
  const id = pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight', files = pane + 'Files', P = pane === 'left' ? 'Left' : 'Right'
  const body = page.slice(page.indexOf(`    ${pane}LibreFiles() {`), page.indexOf('\n    },\n', page.indexOf(`    ${pane}LibreFiles() {`)) + 7)
  const watcher = page.match(/\n    libreOfficePreferred\(.*\) \{[\s\S]*?\n    \},\n/)?.[0] || ''
  const vm = { ...pool, ...new Function('return {' + body + '}')(), libreOfficePreferred: false, splitMode: pane === 'right', focusedPane: pane, leftFiles: [], rightFiles: [],
    activeFileIdLeft: null, activeFileIdRight: null, libreLruKeys: [], libreSpares: [], _libreRefs: {}, useLibreEditor(f) { return this.libreOfficePreferred && !!f }, scheduleLibreSpare() {},
    get activeFileLeft() { return this.leftFiles.find(f => f.id === this.activeFileIdLeft) }, get activeFileRight() { return this.rightFiles.find(f => f.id === this.activeFileIdRight) } }
  const watch = new Function('return {' + watcher + '}')().libreOfficePreferred
  const open = n => { vm[id] = n; vm.onActiveOfficeFileChanged(pane, vm['activeFile' + P]) }
  vm[files].push({ id: 7, name: 'Contract.docx' }, { id: 8, name: 'second.docx' })
  open(7)
  vm.libreOfficePreferred = true; watch?.call(vm, true)
  open(8)
  assert.deepEqual(vm[pane + 'LibreFiles']().map(f => f.id), [7, 8], 'the words just typed in it are still there')
})

test('all 20 languages have every part of the question', async () => {
  const dir = new URL('../../src/locales/', import.meta.url), locales = readdirSync(dir).filter(d => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    const load = async ns => (await import(new URL(`${locale}/${ns}.js`, dir).href)).default
    const [editorText, common, projects] = await Promise.all(['editor', 'common', 'projects'].map(load))
    for (const key of ['engineReopenAt', 'engineReopenDisk', 'engineUnsavedLost', 'engineWordsUnsure', 'engineCopyKept', 'keepEditing']) assert.ok(editorText[key], locale + ' ' + key)
    assert.ok(editorText.status.bootFailed && editorText.engineReopenAt.includes('{time}'), locale)
    assert.ok(common.close && common.confirm && projects.unsaved.docsTitle, locale)
  }
})
