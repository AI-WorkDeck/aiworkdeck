// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The real firstTaskRunner.js on a stand-in workbench page: what is sent, when, and what is left alone.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as firstTasks from '../../src/components/welcome/firstTasks.js'

const source = readFileSync(new URL('../../src/pages/project-overview/firstTaskRunner.js', import.meta.url), 'utf8')
  .replace(/^import .*\n/gm, '').replace(/const pause = .*\n/, '').replace('export default', 'return')
const PROMPT = 'welcome.firstContractPrompt'

/** onTick runs while the runner waits; every wait moves the clock 250 ms */
function workbench({ onTick = () => {}, scratch = true, hasProject = false, box = '', ready = true, account = true } = {}) {
  const log = [], store = new Map(), clock = { now: 0, ticks: 0 }
  const uniStorage = { getStorageSync: k => store.get(k) ?? '', setStorageSync: (k, v) => store.set(k, v) }
  const deps = {
    ...firstTasks, uniStorage,
    createSampleFile: async (id, kind) => { log.push(['sample', id, kind]); const file = { id: 7, name: `${kind}.docx` }; if (!page.chatWorkspaceFiles.some(f => f.id === 7)) page.chatWorkspaceFiles.push(file); return { data: file } },
    removeSampleFile: async (id, fileId) => { log.push(['remove', id, fileId]); page.chatWorkspaceFiles = page.chatWorkspaceFiles.filter(f => f.id !== fileId); return { code: 0, removed: true } },
    requireAccount: async () => account, errorText: (e, text) => text,
    uni: { showToast: ({ title }) => log.push(['toast', title]) },
    Date: { now: () => clock.now },
    pause: async (ms) => { clock.now += ms; clock.ticks++; await onTick(page, clock.ticks) },
  }
  const mixin = new Function(...Object.keys(deps), source)(...Object.values(deps))
  const chat = {
    text: box, running: false, answer: '', currentConversationId: null,
    tag: '', composerText: () => chat.tag + chat.text, typedText: () => chat.text, fillComposer: (x) => { chat.text = x; chat.tag = ''; chat.focus++ }, clearComposer: () => { chat.text = ''; chat.tag = '' }, focus: 0, focusComposer() {},
    menuState: () => ({ aiRunning: chat.running, lastAnswer: chat.answer }),
    begin() { chat.currentConversationId = 'c1'; chat.running = true; return page.noteFirstTaskProgress() },
    end(answer) { chat.running = false; chat.answer = answer; return page.noteFirstTaskProgress() },
    sendQuickPrompt: (x) => { log.push(['send', x]); chat.text = ''; chat.begin() },
    sendExternalPrompt: async (x, options) => { log.push(['send beside', x, options.fileId]); chat.text = chat.typedMeanwhile || ''; chat.begin(); return 'c1' } /* the panel swaps its input box */,
    uploadLocalFilesAndAddContext: async ([f]) => { page.chatWorkspaceFiles.push({ id: 9, name: f.name }); chat.tag = `@${f.name} ×` },
  }
  const page = {
    ...mixin.data(), projectId: 3, hasProject, isScratchWorkspace: hasProject && scratch,
    $t: k => k, $nextTick: async () => {}, $refs: { chatInterface: chat },
    leftFiles: [], rightFiles: [], chatWorkspaceFiles: [], currentActiveTab: null, ready, failed: false,
    switchViewMode: async () => { page.switched = true; if (!page.hasProject) { page.hasProject = true; page.isScratchWorkspace = scratch } return true },
    handleChatSidebarNewChat: () => { chat.currentConversationId = null; chat.answer = ''; chat.text = '' }, // swaps the box too
    loadChatWorkspaceFiles: async () => {},
    handleFileDeleted: ({ ids }) => { log.push(['close', ...ids]) },
    openFile: (f) => { page.leftFiles.push(f); page.currentActiveTab = f; log.push(['open', f.name]) },
    onExplorerOcr: async () => { if (page.ready) page.chatWorkspaceFiles.push({ id: 8, name: 'x.docx' }) },
    getLibreExecutorMap: () => (page.ready ? { 'left:7': 'editor' } : {}),
    libreBootingInstances: () => (page.ready ? [] : [{ fileId: 7, budgetMs: 200000 }]),
    libreLoadFailureOf: () => (page.failed ? { code: 'x' } : null),
  }
  for (const [name, fn] of Object.entries(mixin.methods)) page[name] = fn.bind(page)
  Object.defineProperty(page, 'firstTasksHere', { get: () => mixin.computed.firstTasksHere.call(page) })
  return { page, chat, log, clock, leave: () => mixin.beforeUnmount.call(page), left: () => firstTasks.firstTasksLeft(uniStorage), over: () => firstTasks.firstTasksOver(uniStorage), sends: () => log.filter(x => x[0].startsWith('send')), toasts: () => log.filter(x => x[0] === 'toast').map(x => x[1]) }
}
const opening = (change) => workbench({ ready: false, onTick: (page, n) => { if (n === 3) change(page, page.$refs.chatInterface); if (n === 6) page.ready = true } })

test('1: the contract request goes out once, when the sample is open', async () => {
  const w = opening(() => {})
  await w.page.startFirstTask('contract')
  assert.deepEqual(w.sends(), [['send', PROMPT]])
  assert.equal(w.clock.ticks, 6)
})

test('1: nothing is sent once the user has changed, deleted, sent or left it', async () => {
  const cases = {
    changed: [(page, chat) => { chat.text = 'I act for the Seller' }, 'I act for the Seller'],
    deleted: [(page, chat) => { chat.text = '' }, ''],
    'another file in front': [(page) => page.openFile({ id: 99, name: 'own.docx' }), ''],
    'another conversation': [(page, chat) => { chat.currentConversationId = 'old' }, ''],
    'sent and stopped by hand': [(page, chat) => { chat.text = ''; chat.begin(); return chat.end('failed') }, ''],
    'another file and own words': [(page, chat) => { page.openFile({ id: 99, name: 'own.docx' }); chat.text = 'mine' }, 'mine'],
    'sample closed': [(page) => { page.leftFiles = []; page.currentActiveTab = null }, ''],
  }
  for (const [name, [change, text]] of Object.entries(cases)) {
    const w = opening(change)
    await w.page.startFirstTask('contract')
    assert.deepEqual(w.sends(), [], name)
    assert.equal(w.chat.text, text, name)
    assert.equal(w.chat.focus, 1, `${name}: the cursor stays where the user is working`)
    assert.equal(w.page.firstTaskBusy, false, name)
  }
})

test('1: sent by hand while the sample opens, it is still the sample and gets its next step', async () => {
  const w = opening((page, chat) => { chat.text = ''; return chat.begin() })
  await w.page.startFirstTask('contract')
  assert.equal(w.sends().length, 0)
  await w.chat.end('finished')
  assert.equal(w.page.firstTask.done, true)
})

test('1: leaving the workbench ends the wait', async () => {
  const w = workbench({ ready: false, onTick: (page, n) => { if (n === 2) w.leave() } })
  await w.page.startFirstTask('contract')
  assert.deepEqual([w.clock.ticks, w.sends().length], [2, 0])
})

test('1: a question about another file while the sample opens is not the sample', async () => {
  const w = opening((page, chat) => { page.openFile({ id: 99, name: 'own.docx' }); return chat.begin() })
  await w.page.startFirstTask('contract')
  await w.chat.end('finished')
  assert.deepEqual([w.page.firstTask, w.sends().length, w.left().length], [null, 0, 3])
})

test('1: clearing the chat box empties it without taking the cursor', () => {
  const vue = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  const body = vue.match(/const clearComposer = \(\) => \{([\s\S]*?)\n    \}/)[1]
  let focused = 0, synced = 0
  const richInput = { value: { textContent: 'x', focus: () => focused++ } }, inputPrompt = { value: 'x' }
  new Function('richInput', 'inputPrompt', 'syncContextFilesWithInlineTags', body)(richInput, inputPrompt, () => synced++)
  assert.deepEqual([richInput.value.textContent, inputPrompt.value, focused, synced], ['', '', 0, 1])
})

test('2: the other samples stay within reach, after a result and after a failure', async () => {
  const w = workbench()
  await w.page.startFirstTask('contract')
  await w.chat.end('failed')
  assert.deepEqual([w.page.firstTask.failed, w.page.firstTask.left], [true, ['contract', 'law', 'scan']])
  await w.page.startFirstTask('contract')
  await w.chat.end('finished')
  assert.deepEqual([w.page.firstTask.done, w.page.firstTask.left], [true, ['law', 'scan']])
  await w.page.startFirstTask('law')
  await w.chat.end('finished')
  await w.page.startFirstTask('scan')
  assert.deepEqual([w.page.firstTask.done, w.page.firstTask.left, w.over()], [true, [], true])
})

test('2: a second sample does not start while the first one runs', async () => {
  const w = workbench()
  await w.page.startFirstTask('contract')
  await w.page.startFirstTask('law')
  assert.deepEqual([w.sends().length, w.toasts()], [1, ['chat.busyToast']])
})

test('3: only a finished answer in this conversation is a result', async () => {
  for (const [answer, done, failed] of [['finished', true, false], ['failed', false, true], ['waiting', false, false]]) {
    const w = workbench()
    await w.page.startFirstTask('law')
    assert.equal(w.page.firstTask.done, false)
    await w.chat.end(answer)
    assert.deepEqual([w.page.firstTask.done, w.page.firstTask.failed, w.left().includes('law')], [done, failed, !done], answer)
  }
  const w = workbench()
  await w.page.startFirstTask('law')
  w.chat.currentConversationId = 'old'
  await w.chat.end('finished')
  assert.equal(w.page.firstTask.done, false)
  // Retry on the failed answer itself also counts
  const r = workbench()
  await r.page.startFirstTask('law'); await r.chat.end('failed'); await r.chat.begin()
  assert.equal(r.page.firstTask.failed, false)
  await r.chat.end('finished')
  assert.equal(r.page.firstTask.done, true)
})

test('3: the chat panel calls an answer finished only when the backend did', () => {
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  const body = chat.match(/const lastAnswer = \(\) => \{([\s\S]*?)\n    \}/)[1]
  const last = (...list) => new Function('bubbles', body)({ value: list })
  assert.equal(last(), '')
  assert.equal(last({ role: 'USER', content: 'x' }), '')
  assert.equal(last({ role: 'ASSISTANT', content: 'done', status: 'finished' }), 'finished')
  assert.equal(last({ role: 'ASSISTANT', content: 'no network' }), 'failed')
  assert.equal(last({ role: 'ASSISTANT', content: 'x', status: 'finished', errorNotice: {} }), 'failed')
  assert.equal(last({ role: 'ASSISTANT', content: 'x', status: 'paused' }), 'failed')
  assert.equal(last({ role: 'ASSISTANT', content: 'which side?', status: 'awaiting_input' }), 'waiting')
})

test('4: words in the chat box or the Welcome box are kept, and the request goes out beside them', async () => {
  const w = workbench({ box: 'my draft' })
  await w.page.startFirstTask('contract', ' my question ')
  assert.deepEqual(w.sends(), [['send beside', PROMPT, '7']])
  assert.equal(w.chat.text, 'my draft\nmy question')
  const law = workbench()
  await law.page.startFirstTask('law', 'my question')
  assert.deepEqual([law.chat.text, law.sends()[0][0]], ['my question', 'send beside'])
  const busy = workbench()
  busy.chat.typedMeanwhile = 'one more'
  await busy.page.startFirstTask('law', 'my question')
  assert.equal(busy.chat.text, 'my question\none more')
})

test('4: a request left over from an earlier try is not taken for the user\'s words', async () => {
  const w = workbench({ box: PROMPT })
  await w.page.startFirstTask('contract')
  assert.deepEqual([w.sends(), w.chat.text], [[['send', PROMPT]], ''])
})

test('4: "use your own file" fills only an empty box', async () => {
  for (const [box, expected] of [['', 'welcome.firstOwnPrompt'], ['and clause 5?', 'and clause 5?']]) {
    const w = workbench({ box })
    await w.page.runOwnTask('contract', { name: 'own.docx' })
    assert.equal(w.chat.text, expected)
    assert.deepEqual([w.sends(), w.over()], [[], true])
  }
})

test('4: the user\'s words are the text of the box without its file tags', () => {
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  const code = chat.match(/const typedText = ([\s\S]*?\.trim\(\))\n/)[1]
  const typed = (text, ...tags) => new Function('richInput', 'composerText', `return (${code})()`)({ value: { querySelectorAll: () => tags.map(innerText => ({ innerText })) } }, () => text)
  assert.equal(typed('@own.docx\n×', '@own.docx\n×'), '')
  assert.equal(typed('@a.docx × and clause 5?', '@a.docx ×'), 'and clause 5?')
  assert.equal(typed('plain'), 'plain')
})

test('5: an editor that is late or could not open the file sends nothing', async () => {
  const late = workbench({ ready: false })
  await late.page.startFirstTask('contract')
  assert.ok(late.clock.now > 200000 && late.clock.now < 201000, 'the editor\'s own allowance')
  const broken = workbench()
  broken.page.failed = true
  await broken.page.startFirstTask('contract')
  for (const w of [late, broken]) {
    assert.deepEqual([w.sends(), w.toasts(), w.chat.text, w.page.firstTask.failed], [[], ['welcome.firstNotReady'], PROMPT, true])
  }
})

test('6: no sample file in a project or among the loose files', async () => {
  const open = workbench({ hasProject: true, scratch: false })
  assert.equal(open.page.firstTasksHere, false)
  await open.page.startFirstTask('contract')
  assert.equal(open.page.switched, undefined, 'the view of the user\'s project stays as it is')
  const other = workbench({ scratch: false }) // the workspace that opened is not the scratch one
  await other.page.startFirstTask('scan')
  assert.deepEqual([open.log, other.log], [[], []])
  assert.equal(workbench({ hasProject: true }).page.firstTasksHere, true)
})

test('10: the own contract must be a Word file; a scan may be a PDF', () => {
  const accept = new Function(source.match(/const ACCEPT = .*/)[0] + '; return ACCEPT')()
  assert.deepEqual([accept.contract, accept.scan.includes('.pdf')], ['.docx,.doc', true])
})

test('a scan without a result takes its own sample back, and nothing else', async () => {
  const removed = w => w.log.filter(x => x[0] === 'remove')
  const scan = workbench({ ready: false })
  scan.page.chatWorkspaceFiles.push({ id: 5, name: 'own.pdf' })
  for (let i = 1; i <= 2; i++) {
    await scan.page.startFirstTask('scan')
    assert.deepEqual([scan.page.firstTask.done, scan.page.firstTask.failed], [false, true])
    assert.deepEqual(removed(scan), Array(i).fill(['remove', 3, 7]))
    assert.deepEqual(scan.page.chatWorkspaceFiles.map(f => f.id), [5])
  }
  const good = workbench()
  await good.page.startFirstTask('scan')
  assert.deepEqual([good.page.firstTask.done, removed(good)], [true, []])
  // A sample that was there before this click may have been worked with
  const older = workbench({ ready: false })
  older.page.chatWorkspaceFiles.push({ id: 7, name: 'scan.docx' })
  await older.page.startFirstTask('scan')
  assert.deepEqual(removed(older), [])
  // The result came out while another file was removed: still a result
  const swapped = workbench()
  swapped.page.chatWorkspaceFiles.push({ id: 5, name: 'own.pdf' })
  swapped.page.onExplorerOcr = async () => { swapped.page.chatWorkspaceFiles = [{ id: 7 }, { id: 8 }] }
  await swapped.page.startFirstTask('scan')
  assert.deepEqual([swapped.page.firstTask.done, removed(swapped)], [true, []])
  // Gone to another project meanwhile: its files say nothing about the scan
  const away = workbench()
  away.page.onExplorerOcr = async () => { away.page.projectId = 4 }
  await away.page.startFirstTask('scan')
  assert.deepEqual([away.page.firstTask.done, removed(away)], [false, []])
})

test('a cancelled sign-in leaves nothing behind', async () => {
  const out = workbench({ account: false })
  await out.page.startFirstTask('contract')
  assert.deepEqual([out.log, out.page.firstTask, out.page.firstTaskBusy], [[], null, false])
})
