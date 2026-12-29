// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The real firstTaskRunner.js on a stand-in workbench page: what is sent, when, and what is left alone.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as firstTasks from '../../src/components/welcome/firstTasks.js'
import { lastAsked, turnState } from '../../src/utils/askedTurn.js'
import { requiresAiAccount } from '../../src/utils/requireAccountCore.js'

const source = readFileSync(new URL('../../src/pages/project-overview/firstTaskRunner.js', import.meta.url), 'utf8')
  .replace(/^import .*\n/gm, '').replace(/const pause = .*\n/, '').replace('export default', 'return')
const PROMPT = 'welcome.firstContractPrompt'
const LAW = 'welcome.firstLawPrompt'
const STATUS = { finished: 'finished', waiting: 'awaiting_input', failed: '' }

/** onTick runs while the runner waits; every wait moves the clock 250 ms */
function workbench({ onTick = () => {}, scratch = true, hasProject = false, box = '', ready = true, account = true, provider = 'AWD_CLOUD', ids = [7], onSampleRequest = async () => {} } = {}) {
  const asked = [], log = [], store = new Map(), clock = { now: 0, ticks: 0 }
  const uniStorage = { getStorageSync: k => store.get(k) ?? '', setStorageSync: (k, v) => store.set(k, v) }
  const deps = {
    ...firstTasks, uniStorage,
    createSampleFile: async (projectId, kind, reuse) => {
      const last = reuse?.id || reuse // the file number
      log.push(['sample', projectId, kind, last])
      await onSampleRequest(page, last)
      const id = last ? Number(last) : ids.length > 1 ? ids.shift() : ids[0]
      const file = { id, name: page.chatWorkspaceFiles.find(f => f.id === id)?.name || `${kind}.docx` }
      if (!page.chatWorkspaceFiles.some(f => f.id === id)) page.chatWorkspaceFiles.push(file)
      return { data: file }
    },
    requiresAiAccount,
    getAiConfig: async () => { if (!provider) throw new Error('offline'); return { activeProvider: provider } },
    requireAccount: async ({ reason }) => { asked.push(reason); return account }, errorText: (e, text) => text,
    uni: { showToast: ({ title }) => log.push(['toast', title]) },
    Date: { now: () => clock.now },
    pause: async (ms) => { clock.now += ms; clock.ticks++; await onTick(page, clock.ticks) },
  }
  const mixin = new Function(...Object.keys(deps), source)(...Object.values(deps))
  const chat = {
    text: box, running: false, bubbles: [], asked: 0, currentConversationId: null,
    tag: '', composerText: () => chat.tag + chat.text, typedText: () => chat.text, fillComposer: (x) => { chat.text = x; chat.tag = ''; chat.focus++ }, clearComposer: () => { chat.text = ''; chat.tag = '' }, focus: 0, focusComposer() {},
    menuState: () => ({ aiRunning: chat.running }), lastAsked: () => lastAsked(chat.bubbles), turnState: id => turnState(chat.bubbles, id),
    // The text defaults to the sample's own request
    begin(text = page.firstTask?.kind === 'law' ? LAW : PROMPT, askedAs = null) {
      chat.bubbles.push({ role: 'USER', clientRequestId: `r${++chat.asked}`, askedAs, content: text }, { role: 'ASSISTANT', isStreaming: true })
      chat.currentConversationId ||= 'c1'; chat.running = true
      return page.noteFirstTaskProgress()
    },
    cut() { return chat.bubbles.splice(chat.bubbles.findLastIndex(b => b.role === 'USER'))[0] },
    /** Rolled back by the user: the question goes back into the box */
    rollBack() { chat.text = chat.cut().content; return page.noteFirstTaskProgress() },
    /** 「重试」 or the consent card: cut and sent again in one go */
    retry() { const last = chat.cut(); return chat.begin(last.content, last.askedAs || last.clientRequestId) },
    end(answer) { chat.running = false; Object.assign(chat.bubbles.at(-1), { isStreaming: false, status: STATUS[answer] }); return page.noteFirstTaskProgress() },
    sendQuickPrompt: (x) => { log.push(['send', x]); chat.text = ''; chat.begin(x) },
    sendExternalPrompt: async (x, options) => { log.push(['send beside', x, options.fileId]); chat.text = chat.typedMeanwhile || ''; chat.begin(x); return 'c1' } /* the panel swaps its input box */,
    uploadLocalFilesAndAddContext: async ([f]) => { page.chatWorkspaceFiles.push({ id: 9, name: f.name }); chat.tag = `@${f.name} ×` },
  }
  const page = {
    ...mixin.data(), projectId: 3, hasProject, isScratchWorkspace: hasProject && scratch,
    $t: k => k, $nextTick: async () => {}, $refs: { chatInterface: chat },
    leftFiles: [], rightFiles: [], chatWorkspaceFiles: [], currentActiveTab: null, ready, failed: false,
    switchViewMode: async () => { page.switched = true; if (!page.hasProject) { page.hasProject = true; page.isScratchWorkspace = scratch } return true },
    handleChatSidebarNewChat: () => { chat.currentConversationId = null; chat.bubbles = []; chat.text = '' }, // swaps the box too
    loadChatWorkspaceFiles: async () => {},
    openFile: (f) => { page.leftFiles.push(f); page.currentActiveTab = f; log.push(['open', f.name]) },
    onExplorerOcr: async () => { if (page.ready) page.chatWorkspaceFiles.push({ id: 8, name: 'x.docx' }) },
    getLibreExecutorMap: () => (page.ready ? { 'left:7': 'editor' } : {}),
    libreBootingInstances: () => (page.ready ? [] : [{ fileId: 7, budgetMs: 200000 }]),
    libreLoadFailureOf: () => (page.failed ? { code: 'x' } : null),
  }
  for (const [name, fn] of Object.entries(mixin.methods)) page[name] = fn.bind(page)
  // Vue watches the tab in front; here a plain setter stands in for it
  let front = null
  Object.defineProperty(page, 'currentActiveTab', {
    get: () => front,
    set: (tab) => { const before = front?.id; front = tab; if (tab?.id !== before) mixin.watch?.['currentActiveTab.id']?.call(page, tab?.id, before) },
  })
  /** The user opens another conversation: the page learns its number from the chat panel */
  const openChat = (id, bubbles = []) => { Object.assign(chat, { currentConversationId: id, bubbles, running: false }); mixin.watch?.currentConversationId?.call(page, id) }
  Object.defineProperty(page, 'firstTasksHere', { get: () => mixin.computed.firstTasksHere.call(page) })
  return { page, chat, log, asked, clock, openChat, leave: () => mixin.beforeUnmount.call(page), left: () => firstTasks.firstTasksLeft(uniStorage), over: () => firstTasks.firstTasksOver(uniStorage), sends: () => log.filter(x => x[0].startsWith('send')), samples: () => log.filter(x => x[0] === 'sample').map(x => x[3] || null), toasts: () => log.filter(x => x[0] === 'toast').map(x => x[1]) }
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
  w.openChat('old', [{ role: 'USER', clientRequestId: 'o', content: 'old' }, { role: 'ASSISTANT', status: 'finished' }])
  await w.page.noteFirstTaskProgress()
  assert.deepEqual([w.page.firstTask, w.left().length], [null, 3])
  // Retry on the failed answer itself also counts
  const r = workbench()
  await r.page.startFirstTask('law'); await r.chat.end('failed'); await r.chat.retry()
  assert.equal(r.page.firstTask.failed, false)
  await r.chat.end('finished')
  assert.equal(r.page.firstTask.done, true)
})

test('3: another question in the same conversation is never the result of the sample', async () => {
  for (const before of ['failed', 'waiting on consent']) {
    const w = workbench()
    await w.page.startFirstTask('law')
    await w.chat.end('failed')
    if (before !== 'failed') { w.page.firstTask.failed = false; w.chat.bubbles.at(-1).consentRequired = true }
    await w.chat.begin('my own question')
    await w.chat.end('finished')
    assert.deepEqual([w.page.firstTask.done, w.page.firstTask.failed, w.left().includes('law')], [false, before === 'failed', true], before)
  }
  // Asked by hand while the sample was opening, with the sample in front
  const early = opening((page, chat) => { chat.text = ''; return chat.begin('what is a closing date?') })
  await early.page.startFirstTask('contract')
  await early.chat.end('finished')
  assert.deepEqual([early.page.firstTask, early.sends(), early.left().length], [null, [], 3])
  // The request with words of the user's own added is still the sample
  const more = opening((page, chat) => { chat.text = ''; return chat.begin(`${PROMPT} Keep it short.`) })
  await more.page.startFirstTask('contract')
  await more.chat.end('finished')
  assert.equal(more.page.firstTask.done, true)
})

test('3: a question that cuts into the running sample is not its result', async () => {
  const w = workbench()
  await w.page.startFirstTask('law')
  Object.assign(w.chat.bubbles.at(-1), { isStreaming: false, content: 'half' })
  await w.chat.begin('my own question')
  await w.chat.end('finished')
  assert.deepEqual([w.page.firstTask.done, w.page.firstTask.failed, w.left().includes('law')], [false, true, true])
})

test('3: a reply to what the sample asked back leads to its result', async () => {
  const w = workbench()
  await w.page.startFirstTask('contract')
  await w.chat.end('waiting')
  await w.chat.begin('the Buyer')
  await w.chat.end('finished')
  assert.equal(w.page.firstTask.done, true)
})

test('3: after the consent card the sample goes out again and counts', async () => {
  const w = workbench()
  await w.page.startFirstTask('law')
  w.chat.bubbles.at(-1).consentRequired = true
  await w.chat.end('failed')
  assert.deepEqual([w.page.firstTask.done, w.page.firstTask.failed], [false, false])
  await w.chat.retry()
  await w.chat.end('finished')
  assert.equal(w.page.firstTask.done, true)
})

test('3: rolled back, or another conversation opened: the wait ends and the sample can start again', async () => {
  const cases = {
    'rolled back': async w => { await w.chat.end('waiting'); await w.chat.rollBack() },
    'consent card, then rolled back': async w => { w.chat.bubbles.at(-1).consentRequired = true; await w.chat.end('failed'); await w.chat.rollBack() },
    'another conversation while it runs': async w => w.openChat('old'),
    'a new conversation while it waits': async w => { await w.chat.end('waiting'); w.openChat(null) },
  }
  for (const [name, leave] of Object.entries(cases)) {
    const w = workbench()
    await w.page.startFirstTask('law')
    await leave(w)
    assert.deepEqual([w.page.firstTask, w.left().includes('law')], [null, true], name)
    w.chat.text = ''
    await w.page.startFirstTask('law')
    await w.chat.end('finished')
    assert.deepEqual([w.sends().length, w.page.firstTask.done], [2, true], name)
  }
  // A result or a failure that is already on screen keeps its line
  for (const answer of ['finished', 'failed']) {
    const w = workbench()
    await w.page.startFirstTask('law')
    await w.chat.end(answer)
    w.openChat('old')
    assert.equal(w.page.firstTask[answer === 'finished' ? 'done' : 'failed'], true, answer)
  }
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

test('a scan without a result leaves every file where it is; a retry uses the sample it made', async () => {
  const scan = workbench({ ready: false })
  scan.page.chatWorkspaceFiles.push({ id: 5, name: 'scan.docx' }) // the user's own, with the sample's name
  await scan.page.startFirstTask('scan')
  assert.deepEqual([scan.page.firstTask.done, scan.page.firstTask.failed], [false, true])
  await scan.page.startFirstTask('scan')
  assert.deepEqual(scan.samples(), [null, '7'])
  assert.deepEqual(scan.page.chatWorkspaceFiles.map(f => f.id), [5, 7])
  assert.doesNotMatch(source, /removeSample|DELETE|handleFileDeleted/)
})

test('a retry makes a new sample when the last one may be the user\'s by now', async () => {
  const cases = {
    'open in a tab': page => page.leftFiles.push({ id: 7 }),
    'open on the right': page => page.rightFiles.push({ id: 7 }),
    'still held by an editor': page => { page.getLibreExecutorMap = () => ({ 'spare:7': 'editor' }) },
    renamed: page => { page.chatWorkspaceFiles[0].name = 'mine.pdf' },
    gone: page => { page.chatWorkspaceFiles = [] },
    'another project': page => { page.projectId = 4 },
  }
  for (const [name, change] of Object.entries(cases)) {
    const w = workbench()
    w.page.onExplorerOcr = async () => {}
    await w.page.startFirstTask('scan')
    change(w.page)
    await w.page.startFirstTask('scan')
    assert.deepEqual(w.samples(), [null, null], name)
  }
})

test('a scan result counts when files changed meanwhile, but not from another project', async () => {
  const swapped = workbench()
  swapped.page.chatWorkspaceFiles.push({ id: 5, name: 'own.pdf' })
  swapped.page.onExplorerOcr = async () => { swapped.page.chatWorkspaceFiles = [{ id: 7 }, { id: 8 }] }
  await swapped.page.startFirstTask('scan')
  assert.equal(swapped.page.firstTask.done, true)
  // The result opens beside the sample: that is not moving on to another file
  const beside = workbench()
  beside.page.onExplorerOcr = async () => { beside.page.openFile({ id: 7 }); beside.page.chatWorkspaceFiles.push({ id: 8 }); beside.page.openFile({ id: 8 }) }
  await beside.page.startFirstTask('scan')
  assert.equal(beside.page.firstTask?.done, true)
  const away = workbench()
  away.page.onExplorerOcr = async () => { away.page.projectId = 4 }
  await away.page.startFirstTask('scan')
  assert.equal(away.page.firstTask.done, false)
})

test('1: another file in front clears the unsent request at once, before the editor is ready', async () => {
  for (const [typed, left] of [[null, ''], ['I act for the Seller', 'I act for the Seller']]) {
    let atOnce
    const w = opening((page, chat) => {
      if (typed) chat.text = typed
      page.openFile({ id: 99, name: 'own.docx' })
      atOnce = chat.text
    })
    await w.page.startFirstTask('contract')
    assert.deepEqual([atOnce, w.chat.text, w.sends(), w.page.firstTask], [left, left, [], null])
  }
  // The sample did not open and its request is still in the box
  const late = workbench({ ready: false })
  await late.page.startFirstTask('contract')
  assert.equal(late.chat.text, PROMPT)
  late.page.openFile({ id: 99, name: 'own.docx' })
  assert.deepEqual([late.chat.text, late.page.firstTask.failed], ['', true])
  // A sample that is already being answered is left alone
  const sent = workbench()
  await sent.page.startFirstTask('contract')
  sent.page.openFile({ id: 99, name: 'own.docx' })
  await sent.chat.end('finished')
  assert.equal(sent.page.firstTask.done, true)
})

test('a cancelled sign-in leaves nothing behind', async () => {
  const out = workbench({ account: false })
  await out.page.startFirstTask('contract')
  assert.deepEqual([out.log, out.page.firstTask, out.page.firstTaskBusy], [[], null, false])
})

for (const action of ['renamed', 'opened and edited', 'held by an editor', 'project changed']) {
  test(`a sample ${action} while the retry is on its way is not used again`, async () => {
    const w = workbench({ ready: false, ids: [7, 17], onSampleRequest: async (page, reuse) => {
      if (!reuse) return
      const file = page.chatWorkspaceFiles.find(f => String(f.id) === reuse)
      if (action === 'renamed') file.name = 'mine.pdf'
      else if (action === 'opened and edited') page.openFile(file)
      else if (action === 'held by an editor') page.getLibreExecutorMap = () => ({ 'left:7': 'editor' })
      else page.projectId = 4
    } })
    const used = []
    w.page.onExplorerOcr = async ({ items }) => used.push(items[0].id)
    await w.page.startFirstTask('scan')
    await w.page.startFirstTask('scan')
    assert.deepEqual([w.samples(), used], [[null, '7', null], [7, 17]])
    assert.ok(w.page.chatWorkspaceFiles.some(f => f.id === 7), 'the first file stays')
  })
}

test('own AI without an official account: the contract starts, law and scan ask to sign in first', async () => {
  for (const provider of ['OWN_ACCOUNT', 'OLLAMA']) {
    const contract = workbench({ account: false, provider })
    await contract.page.startFirstTask('contract')
    assert.deepEqual(contract.asked, [], provider)
    assert.deepEqual(contract.sends(), [['send', PROMPT]], provider)
    for (const kind of ['law', 'scan']) {
      const w = workbench({ account: false, provider })
      await w.page.startFirstTask(kind)
      // 'gateway': the sign-in says the service needs the account, not the AI
      assert.deepEqual(w.asked, ['gateway'], `${provider} ${kind}`)
      assert.deepEqual([w.log, w.page.switched, w.page.firstTaskBusy], [[], undefined, false], `${provider} ${kind}`)
    }
  }
})

test('official AI, or an AI that could not be read: all three ask to sign in for the AI, as before', async () => {
  for (const provider of ['AWD_CLOUD', '']) {
    for (const kind of ['contract', 'law', 'scan']) {
      const w = workbench({ account: false, provider })
      await w.page.startFirstTask(kind)
      assert.deepEqual([w.asked, w.log, w.page.switched], [['ai'], [], undefined], `${provider} ${kind}`)
    }
  }
})
