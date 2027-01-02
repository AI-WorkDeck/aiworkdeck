// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// AI 正在改文件时用户切到别的对话：编辑器指令只有页面能执行，切走期间和刚切回来那一下到的指令以前
// 被无声丢掉，文件里少改几处，界面却写「已修改」。这里用真的 useAgentStream + 真的 agentClientActions，
// 配一个照后端写法做的假服务端（事件编号、断线补发、认领、超时作废），断言：
// 文件里写进的处数 = AI 发出的处数，一处不少、一处不重；写不进的，后端要明确收到「没有写入」。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'
import { createSerialQueue } from '../../src/utils/asyncSerialize.js'

const ACTIONS_SRC = readFileSync(new URL('../../src/pages/project-overview/agentClientActions.js', import.meta.url), 'utf8')
const FORMATS = { Word: 'find_replace', Excel: 'sheet_write_cells', PPT: 'slide_replace_text' }
const COMMAND_TIMEOUT_MS = 120000

const settle = async () => { for (let i = 0; i < 6; i++) await new Promise(resolve => setImmediate(resolve)) }

/** 一段对话的后端：SseEmitterService 的编号与补发 + EditorBridgeService 的认领与放弃。 */
class Conversation {
  constructor(id) {
    Object.assign(this, { id, seq: 0, buffer: [], link: null, running: true, pending: new Map(), connects: 0, claims: false })
  }
  connect(lastId, claims, signal) {
    this.link?.close()
    this.claims = claims
    this.connects++
    let controller
    const body = new ReadableStream({ start(c) { controller = c } })
    const link = { open: true, close: () => { if (link.open) { link.open = false; controller.close() } } }
    link.push = text => { if (link.open) controller.enqueue(new TextEncoder().encode(text)) }
    signal?.addEventListener('abort', link.close, { once: true })
    this.link = link
    link.push('event:connected\ndata:Connection established ' + (this.server || 'run-1') + '\n\n')
    const from = lastId ? Number(lastId) : this.delivered || 0
    for (const frame of this.buffer.filter(f => f.seq > from)) link.push(frame.text)
    if (this.running) this.emit('state_recovery', { content: '', events: [] })
    this.emit('run_state', { status: this.running ? 'RUNNING' : 'FINISHED' })
    return { ok: true, status: 200, body }
  }
  emit(event, data) {
    const frame = { seq: ++this.seq, text: `event:${event}\nid:${this.seq}\ndata:${JSON.stringify(data)}\n\n` }
    this.buffer.push(frame)
    if (this.link?.open) { this.link.push(frame.text); this.delivered = frame.seq }
    return frame
  }
  command(action, params, extra = {}) {
    const requestId = `${this.id}-r${this.seq + 1}`
    const entry = { claimed: false, dropped: false }
    entry.outcome = new Promise(resolve => {
      entry.resolve = result => { clearTimeout(entry.timer); this.pending.delete(requestId); entry.result = result; resolve(result) }
    })
    entry.timer = setTimeout(() => {
      entry.dropped = !entry.claimed
      entry.resolve({ success: false, data: { code: entry.claimed ? 'EDITOR_RESULT_TIMEOUT' : 'EDITOR_NOT_EXECUTED' } })
    }, COMMAND_TIMEOUT_MS)
    this.pending.set(requestId, entry)
    entry.frame = this.emit('client_action', { tool: 'editor_command', action, requestId, conversationId: this.id, params, ...extra })
    return entry
  }
  claim(requestId) {
    const entry = this.pending.get(requestId)
    if (!entry || entry.claimed) return false
    return (entry.claimed = true)
  }
  /** 收下用户的一条消息。receipt 是回执；held 时回执先扣着，等 release()。 */
  async receive() {
    if (this.held) await new Promise(resolve => { this.release = resolve })
    const data = { status: 'accepted', messageId: `m${this.received = (this.received || 0) + 1}`, state: 'applied', ...this.receipt }
    return { ok: true, status: 200, json: async () => data }
  }
  finish() { this.running = false; this.emit('bubble_end', {}); this.emit('run_state', { status: 'FINISHED' }) }
}

function world(t) {
  t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'] })
  t.mock.method(console, 'log', () => {})
  t.mock.method(console, 'warn', () => {})
  t.mock.method(console, 'error', () => {})
  const had = 'uni' in globalThis, previous = globalThis.uni
  globalThis.uni = { $emit() {}, $on() {}, $off() {}, showToast() {}, getStorageSync: () => '', setStorageSync() {} }
  const conversations = new Map()
  const conversation = id => conversations.get(id) || conversations.set(id, new Conversation(id)).get(id)
  const files = new Map()                 // fileId -> 写进去的每一笔
  const flushes = []                      // 收到过「收尾」（stream_flush，不算开头的清空）的文件
  const unmounts = []

  const open = () => buildAgentStreamFactory({
    getCurrentInstance: () => ({}),
    onUnmounted: callback => unmounts.push(callback),
    claimEditorCommand: async (id, requestId) => conversation(id).claim(requestId),
    fetch: async (url, { headers, signal, body } = {}) => {
      if (url.endsWith('/agent/chat')) return conversation(JSON.parse(body).conversationId).receive()
      if (!url.includes('/connect/')) return { ok: true, json: async () => [] }
      const id = new URL(url).pathname.split('/').at(-1)
      return conversation(id).connect(headers['Last-Event-ID'], url.includes('editorClaim=true'), signal)
    },
  })

  const stream = open()

  const body = ACTIONS_SRC.replace(/^import .*$/gm, '').replace(/^export function /m, 'function ')
    .replace(/export const agentClientActionMethods = \{/, 'return {')
  const page = { projectId: 1, $refs: {}, $t: key => key, $i18n: { locale: 'zh-CN' } }
  const methods = new Function('sendEditorResult', 'getFileDetail', 'createSerialQueue', 'uni', 'DOC_MUTATED_EVENT',
    'DOC_MUTATED_DEBOUNCE_MS', 'isDocMutatingAction', 'actionBudgetMs', 'isDocEditAction', 'DOC_EDIT_FAILED_EVENT', body)(
    async (id, requestId, success, data, error) => { conversation(id).pending.get(requestId)?.resolve({ success, data, error }) },
    async (projectId, fileId) => ({ id: fileId, name: `f${fileId}` }),
    createSerialQueue, globalThis.uni, 'mutated', 0, () => true, () => 30000, () => true, 'failed')
  for (const [name, fn] of Object.entries(methods)) page[name] = fn.bind(page)
  page.resolveLibreExecutorFileId = executor => executor?.fileId ?? null
  page.libreBootingInstances = () => []
  const show = fileId => {
    if (!files.has(fileId)) files.set(fileId, [])
    page.activeFileIdLeft = fileId
    page.libreOfficeActive = true
    page.libreOfficeExecutor = { fileId, executeCommand: async (action, params) => {
      if (action === 'stream_flush' && !params.discard) flushes.push(fileId)
      if (action === 'stream_insert') files.get(fileId).push(params.text)
      else if (!/^stream_|^set_/.test(action)) files.get(fileId).push(params.n)
      return { success: true }
    } }
  }
  const closeTab = () => { page.activeFileIdLeft = null; page.libreOfficeActive = false; page.libreOfficeExecutor = null }
  page.openFile = async file => show(file.id)
  stream.onClientAction(action => page.handleClientAction(action))

  const wait = async ms => { for (let left = ms; left > 0; left -= 500) { t.mock.timers.tick(Math.min(500, left)); await settle() } }
  const visit = async id => { stream.setConversationId(id); if (id) await stream.reattachSSE(id); await settle() }
  /** 用户在眼前这段对话里点发送：真的 sendMessage，带着此刻编辑器里开着的那份 */
  const send = async (id, receipt) => {
    conversation(id).receipt = receipt
    stream.sendMessage({ prompt: '改一下', projectId: 1, fileId: page.activeFileIdLeft ?? null })
    await settle()
  }
  t.after(async () => {
    unmounts.forEach(callback => callback())
    for (const c of conversations.values()) c.link?.close()
    await settle()
    if (had) globalThis.uni = previous
    else delete globalThis.uni
  })
  /** 并排再开一格，用的是同一页的执行入口 */
  const pane = async id => {
    const before = unmounts.length, own = open()
    own.onClientAction(action => page.handleClientAction(action))
    own.setConversationId(id)
    await own.reattachSSE(id)
    await settle()
    const [unmount] = unmounts.splice(before)
    return { stream: own, close: () => { const stop = own.handOff(action => page.handleClientAction(action)); unmount(); return stop } }
  }
  return { pane, conversation, visit, wait, send, show, closeTab, files, flushes, page }
}

/** AI 一处接一处地改：前一处有了回执才发下一处，中间隔 gapMs。 */
function aiEdits(w, chat, action, count, gapMs, extra) {
  const run = { outcomes: [], done: false }
  run.promise = (async () => {
    for (let n = 1; n <= count; n++) {
      if (n > 1) await new Promise(resolve => setTimeout(resolve, gapMs))
      run.outcomes.push(await chat.command(action, { n }, extra).outcome)
    }
    chat.finish()
    run.done = true
  })()
  return run
}

for (const [format, action] of Object.entries(FORMATS)) {
  for (const [label, awayMs] of [['5 秒', 5000], ['超过一条指令的时限', 150000], ['一直不切回来', 0]]) {
    test(`${format}：AI 改 6 处，改到第 2 处后切走（${label}），6 处都写进去且不重复`, async t => {
      const w = world(t)
      const chat = w.conversation('c1')
      w.show(7)
      await w.visit('c1')
      const run = aiEdits(w, chat, action, 6, 4000, { targetFileId: 7 })
      await w.wait(5000)
      assert.deepEqual(w.files.get(7), [1, 2])
      await w.visit('c2')
      if (awayMs) {
        await w.wait(awayMs)
        await w.visit('c1')
      }
      await w.wait(40000)
      assert.equal(run.done, true)
      assert.deepEqual(w.files.get(7), [1, 2, 3, 4, 5, 6])
      assert.ok(run.outcomes.every(o => o.success))
    })
  }

  test(`${format}：指令发出时页面恰好没连着，切回来补收后写一次`, async t => {
    const w = world(t)
    const chat = w.conversation('c1')
    w.show(7)
    await w.visit('c1')
    await w.visit('c2')
    chat.link.close()                       // 替主连接听着的那条也断了
    const entry = chat.command(action, { n: 1 }, { targetFileId: 7 })
    await w.visit('c1')
    await w.wait(2000)
    assert.deepEqual(w.files.get(7), [1])
    assert.equal(entry.result?.success, true)
  })

  test(`${format}：切走后编辑器里换成了别的文件，不写进那份，后端立即知道没写`, async t => {
    const w = world(t)
    const chat = w.conversation('c1')
    w.show(7)
    await w.visit('c1')
    await w.visit('c2')
    w.show(8)
    for (const extra of [{ targetFileId: 7 }, {}]) {      // 指令写明了文件、没写明文件，都一样
      const entry = chat.command(action, { n: 1 }, extra)
      await w.wait(1000)
      assert.equal(entry.result?.data?.code, 'EDITOR_NOT_EXECUTED')
    }
    assert.deepEqual(w.files.get(8), [])
    assert.deepEqual(w.files.get(7), [])
  })

  test(`${format}：切走后关了标签，后端立即知道没写；重新打开后重做只写一次`, async t => {
    const w = world(t)
    const chat = w.conversation('c1')
    w.show(7)
    await w.visit('c1')
    await w.visit('c2')
    w.closeTab()
    const refused = chat.command(action, { n: 1 }, { targetFileId: 7 })
    await w.wait(1000)
    assert.equal(refused.result?.data?.code, 'EDITOR_NOT_EXECUTED')
    assert.equal(refused.result.data.retryable, true)
    w.show(7)
    const redo = chat.command(action, { n: 1 }, { targetFileId: 7 })
    await w.wait(1000)
    assert.equal(redo.result?.success, true)
    assert.deepEqual(w.files.get(7), [1])
  })

  test(`${format}：后端已经放弃的指令、同一条补发两次，都不会多写`, async t => {
    const w = world(t)
    const chat = w.conversation('c1')
    w.show(7)
    await w.visit('c1')
    chat.link.close()
    const late = chat.command(action, { n: 1 }, { targetFileId: 7 })
    late.dropped = true
    late.resolve({ success: false, data: { code: 'EDITOR_NOT_EXECUTED' } })   // 后端先放弃，页面后连上
    await w.visit('c2')
    await w.visit('c1')
    await w.wait(1000)
    assert.deepEqual(w.files.get(7), [])

    const entry = chat.command(action, { n: 2 }, { targetFileId: 7 })
    chat.link.push(entry.frame.text)                                        // 同编号再来一次
    chat.emit('client_action', JSON.parse(entry.frame.text.match(/data:(.*)/)[1]))   // 换了编号再来一次
    await w.wait(1000)
    assert.deepEqual(w.files.get(7), [2])
  })
}

for (const [format, action] of Object.entries(FORMATS)) {
  test(`${format}：并排的那一格在 AI 改到第 2 处时收起，剩下的照样写完`, async t => {
    const w = world(t)
    const id = `left-${action}`
    const chat = w.conversation(id)
    w.show(7)
    await w.visit('main1')
    const pane = await w.pane(id)
    const run = aiEdits(w, chat, action, 6, 4000, { targetFileId: 7 })
    await w.wait(5000)
    assert.deepEqual(w.files.get(7), [1, 2])
    assert.equal(typeof pane.close(), 'function')
    await w.wait(60000)
    assert.equal(run.done, true)
    assert.deepEqual(w.files.get(7), [1, 2, 3, 4, 5, 6])
    assert.ok(run.outcomes.every(o => o.success))
    assert.equal(chat.link.open, false, '改完以后不再占着连接')
  })
}

test('收起的那一格又在别处打开同一段对话：后台那份停下，逐字写的不重不漏', async t => {
  const w = world(t)
  const chat = w.conversation('left2')
  w.show(7)
  await w.visit('main2')
  const pane = await w.pane('left2')
  chat.emit('client_action', { action: 'doc_open_file_sync', fileId: 7, fileName: 'f7', conversationId: 'left2' })
  await w.wait(1000)
  chat.emit('doc_stream_data', { content: '一' })
  await w.wait(1000)
  pane.close()
  await w.wait(1000)
  chat.emit('doc_stream_data', { content: '二' })
  await w.wait(1000)
  await w.visit('left2')
  chat.emit('doc_stream_data', { content: '三' })
  chat.emit('doc_stream_end', {})
  await w.wait(5000)
  assert.equal(w.files.get(7).join(''), '一二三')
})

test('收起的那一格改完以后后端重启过：再打开时新一轮的改动不能当成已经做过', async t => {
  const w = world(t)
  const chat = w.conversation('left5')
  w.show(7)
  const pane = await w.pane('left5')
  aiEdits(w, chat, 'find_replace', 4, 2000, { targetFileId: 7 })
  await w.wait(1000)
  pane.close()
  await w.wait(60000)
  assert.deepEqual(w.files.get(7), [1, 2, 3, 4])
  Object.assign(chat, { server: 'run-2', seq: 0, buffer: [], delivered: 0, running: true })
  await w.pane('left5')
  const entry = chat.command('find_replace', { n: 5 }, { targetFileId: 7 })
  await w.wait(1000)
  assert.equal(entry.result?.success, true)
  assert.deepEqual(w.files.get(7), [1, 2, 3, 4, 5])
})

test('没有在跑的一格收起时什么都不留；页面拆掉时后台的也停', async t => {
  const w = world(t)
  const idle = w.conversation('left3')
  idle.running = false
  w.show(7)
  const quiet = await w.pane('left3')
  assert.equal(quiet.close(), null)
  const chat = w.conversation('left4')
  const pane = await w.pane('left4')
  const entry = chat.command('find_replace', { n: 1 }, { targetFileId: 7 })
  await w.wait(1000)
  assert.equal(entry.result.success, true)
  const stop = pane.close()
  await w.wait(1000)
  assert.equal(chat.link.open, true)
  stop()
  await w.wait(1000)
  assert.equal(chat.link.open, false)
})

test('逐字写长文时切走再切回：正文一段不少、一段不重、次序不乱', async t => {
  const w = world(t)
  const chat = w.conversation('c1')
  await w.visit('c1')
  const opened = chat.command('doc_open_file_sync', { fileId: 9 })
  await w.wait(2000)
  assert.equal(opened.result?.success, true)
  const expected = []
  const write = async count => {
    for (let i = 0; i < count; i++) {
      const line = `第${expected.length + 1}行\n`
      expected.push(line)
      chat.emit('doc_stream_data', { content: line })
      await w.wait(500)
    }
  }
  await write(3)
  await w.visit('c2')
  await write(4)
  await w.visit('c1')
  await write(3)
  let receipt
  chat.pending.set('end', { resolve: result => { receipt = result } })
  chat.emit('doc_stream_end', { status: 'finished', wrote: true, receiptId: 'end', conversationId: 'c1' })
  await w.wait(3000)
  assert.equal(w.files.get(9).join(''), expected.join(''))
  assert.equal(receipt?.error, null)
})

test('逐字写长文时中间真的缺了一段：不说写完整了', async t => {
  const w = world(t)
  const chat = w.conversation('c1')
  await w.visit('c1')
  chat.command('doc_open_file_sync', { fileId: 9 })
  await w.wait(2000)
  chat.emit('doc_stream_data', { content: '第1行\n' })
  await w.wait(500)
  await w.visit('c2')
  chat.link.close()
  chat.emit('doc_stream_data', { content: '第2行\n' })
  chat.buffer.pop()                         // 断得太久，缓冲里已经没有这一段
  await w.wait(4000)
  chat.emit('doc_stream_data', { content: '第3行\n' })
  let receipt
  chat.pending.set('end', { resolve: result => { receipt = result } })
  chat.emit('doc_stream_end', { status: 'finished', wrote: true, receiptId: 'end', conversationId: 'c1' })
  await w.wait(3000)
  assert.equal(receipt?.success, false)
  assert.ok(receipt.error)
})

test('两段对话轮流切换，各自的修改只写进各自的文件', async t => {
  const w = world(t)
  const a = w.conversation('c1'), b = w.conversation('c2')
  w.show(7)
  await w.visit('c1')
  await w.visit('c2')
  const first = a.command('find_replace', { n: 'a' }, { targetFileId: 7 })
  const second = b.command('find_replace', { n: 'b' }, { targetFileId: 8 })
  await w.wait(1000)
  assert.equal(first.result?.success, true)
  assert.equal(second.result?.data?.code, 'EDITOR_NOT_EXECUTED')
  assert.deepEqual(w.files.get(7), ['a'])
})

for (const format of Object.keys(FORMATS)) {
  test(`${format}：AI 改完后开两次新对话再切回来撤销，编辑器真的收到并完成退回`, async t => {
    const w = world(t)
    const chat = w.conversation('c1')
    w.show(7)
    const done = []
    w.page.handleCheckpointRestore = async action => {
      if (!await action.claim()) return
      done.push(action.params.phase)
      chat.pending.get(action.requestId).resolve({ success: true })
    }
    await w.visit('c1')
    chat.finish()
    await w.visit(null)
    await w.visit(null)
    await w.visit('c1')                                    // 点最上面那条回到原对话
    await w.visit('c1')                                    // 点「撤销」：先把连接接回来
    for (const phase of ['prepare', 'reload']) {
      const step = chat.command('doc_checkpoint_restore', { fileId: 7, restoreId: 'r', phase })
      await w.wait(1000)
      assert.equal(step.result?.success, true, `${phase} 没有送到编辑器`)
    }
    assert.deepEqual(done, ['prepare', 'reload'])
  })
}

/** 复核反例 CE-1：c1 的长文没落地就收尾、还在等；这时 c2 打开自己的文件开始写。 */
test('两段对话都在逐字写：前一段的收尾不碰后一段的文件和状态，只如实说自己没写完', async t => {
  const w = world(t)
  const a = w.conversation('c1'), b = w.conversation('c2')
  await w.visit('c1')
  a.command('doc_open_file_sync', { fileId: 9 })
  await w.wait(1000)
  await w.visit('c2')
  w.show(8)
  a.emit('doc_stream_data', { content: '甲正文\n' })
  await w.wait(500)
  let receiptA, receiptB
  a.pending.set('endA', { resolve: result => { receiptA = result } })
  a.emit('doc_stream_end', { status: 'finished', wrote: true, receiptId: 'endA', conversationId: 'c1' })
  await w.wait(1000)
  assert.equal(receiptA, undefined, '还在等编辑器')

  const opened = b.command('doc_open_file_sync', { fileId: 10 })
  await w.wait(1000)
  assert.equal(opened.result?.success, true)
  b.emit('doc_stream_data', { content: '乙第1行\n' })
  await w.wait(1000)
  assert.deepEqual(w.flushes, [], '前一段的收尾落到了后一段的文件上')
  assert.equal(receiptA?.success, false)
  assert.ok(receiptA.error)
  assert.equal(w.page._docStreamActive, true, '后一段还在写')

  b.emit('doc_stream_data', { content: '乙第2行\n' })
  await w.wait(1000)
  b.pending.set('endB', { resolve: result => { receiptB = result } })
  b.emit('doc_stream_end', { status: 'finished', wrote: true, receiptId: 'endB', conversationId: 'c2' })
  await w.wait(1000)
  assert.equal(receiptB?.error, null)
  assert.equal(w.files.get(10).join(''), '乙第1行\n乙第2行\n')
  assert.deepEqual(w.flushes, [10])
  assert.deepEqual([w.files.get(8), w.files.get(9)], [[], []])
})

test('前一段正往文件里写到一半时后一段开始写：后一段的结果不受前一段影响', async t => {
  const w = world(t)
  const a = w.conversation('c1'), b = w.conversation('c2')
  await w.visit('c1')
  a.command('doc_open_file_sync', { fileId: 9 })
  await w.wait(1000)
  let fail
  const slow = w.page.libreOfficeExecutor, run = slow.executeCommand
  slow.executeCommand = (action, params) => action === 'stream_insert'
    ? new Promise((resolve, reject) => { fail = () => reject(new Error('甲写入失败')) }) : run(action, params)
  a.emit('doc_stream_data', { content: '甲正文\n' })
  await w.wait(500)
  await w.visit('c2')
  b.command('doc_open_file_sync', { fileId: 10 })
  await w.wait(1000)
  b.emit('doc_stream_data', { content: '乙正文\n' })
  fail()
  await w.wait(1000)
  let receiptB
  b.pending.set('endB', { resolve: result => { receiptB = result } })
  b.emit('doc_stream_end', { status: 'finished', wrote: true, receiptId: 'endB', conversationId: 'c2' })
  await w.wait(1000)
  assert.equal(receiptB?.error, null)
  assert.equal(w.files.get(10).join(''), '乙正文\n')
})

for (const [format, action] of Object.entries(FORMATS)) {
  /** 复核反例 CE-2：指令没写明文件，切走时换了文件，又切回来。 */
  test(`${format}：没写明文件的指令，切走换了文件再切回来，不写进那份`, async t => {
    const w = world(t)
    const chat = w.conversation('c1')
    w.show(7)
    await w.visit('c1')
    await w.send('c1', { runId: 'r1' })
    const first = chat.command(action, { n: 1 }, { editorRunId: 'r1' })
    await w.wait(1000)
    assert.equal(first.result?.success, true)
    await w.visit('c2')
    w.show(8)
    await w.visit('c1')
    const second = chat.command(action, { n: 2 }, { editorRunId: 'r1' })
    await w.wait(1000)
    assert.equal(second.result?.data?.code, 'EDITOR_NOT_EXECUTED')
    assert.equal(second.result.data.retryable, true)
    assert.deepEqual(w.files.get(8), [])
    w.show(7)                                // 切回原来那份，重做就写进去
    const redo = chat.command(action, { n: 2 }, { editorRunId: 'r1' })
    await w.wait(1000)
    assert.equal(redo.result?.success, true)
    assert.deepEqual(w.files.get(7), [1, 2])
  })
}

test('没写明文件的指令：用户没切走、在新的一轮里换了文件，照常写进眼前这份', async t => {
  const w = world(t)
  const chat = w.conversation('c1')
  w.show(7)
  await w.visit('c1')
  await w.send('c1', { runId: 'r1' })
  chat.command('find_replace', { n: 1 }, { editorRunId: 'r1' })
  await w.wait(1000)
  chat.finish()
  await w.wait(1000)
  w.show(8)
  await w.send('c1', { runId: 'r2' })
  const next = chat.command('find_replace', { n: 2 }, { editorRunId: 'r2' })
  await w.wait(1000)
  assert.equal(next.result?.success, true)
  assert.deepEqual([w.files.get(7), w.files.get(8)], [[1], [2]])
})

const notWritten = entry => {
  assert.equal(entry.result?.data?.code, 'EDITOR_NOT_EXECUTED')
  assert.equal(entry.result.data.retryable, true)
}

for (const [format, action] of Object.entries(FORMATS)) {
  test(`${format}：点发送后、第一条指令到之前用户换了文件，没写明文件的指令不写进换上的那份`, async t => {
    const w = world(t)
    const chat = w.conversation('c1')
    w.show(7)
    await w.visit('c1')
    await w.send('c1', { runId: 'r1' })
    w.show(8)                                // 用户自己换的，没离开这段对话
    const first = chat.command(action, { n: 1 }, { editorRunId: 'r1' })
    await w.wait(1000)
    notWritten(first)
    assert.deepEqual(w.files.get(8), [])
    w.show(7)
    const redo = chat.command(action, { n: 1 }, { editorRunId: 'r1' })
    await w.wait(1000)
    assert.equal(redo.result?.success, true)
    assert.deepEqual([w.files.get(7), w.files.get(8)], [[1], []])
  })
}

for (const [format, action] of Object.entries(FORMATS)) {
  for (const away of [false, true]) {
    test(`${format}：发送后把原来那份关掉${away ? '（人已切到别的对话）' : ''}，没写明文件的指令不写，剩下开着的那份不动`, async t => {
      const w = world(t)
      const chat = w.conversation('c1')
      w.show(7)
      await w.visit('c1')
      await w.send('c1', { runId: 'r1' })
      if (away) await w.visit('c2')
      w.closeTab()                             // 一份都没开着
      const none = chat.command(action, { n: 1 }, { editorRunId: 'r1' })
      await w.wait(1000)
      notWritten(none)
      w.show(8)                                // 关掉以后露出来的是另一份
      const other = chat.command(action, { n: 1 }, { editorRunId: 'r1' })
      await w.wait(1000)
      notWritten(other)
      assert.match(other.result.error, /不是本次写入的目标文档/)
      assert.deepEqual([w.files.get(7), w.files.get(8)], [[], []])
    })
  }

  test(`${format}：改到一半切到另一个项目，没写明文件的指令不写进那边的文件；回来后没有记录也不猜`, async t => {
    const w = world(t)
    const chat = w.conversation('c1')
    w.show(7)
    await w.visit('c1')
    await w.send('c1', { runId: 'r1' })
    const first = chat.command(action, { n: 1 }, { editorRunId: 'r1' })
    await w.wait(1000)
    assert.equal(first.result?.success, true)
    w.page.projectId = 2
    await w.visit('p2-chat')
    w.show(20)
    const there = chat.command(action, { n: 2 }, { editorRunId: 'r1' })
    await w.wait(1000)
    notWritten(there)
    // 切项目会换掉整个工作台页面，之前记的都没有了
    for (const memory of ['_agentTurnFiles', '_agentLastFiles', '_agentEditorRuns', '_agentOpenTargets']) w.page[memory] = undefined
    const forgotten = chat.command(action, { n: 2 }, { editorRunId: 'r1' })
    await w.wait(1000)
    notWritten(forgotten)
    w.page.projectId = 1
    await w.visit('c1')
    w.show(8)
    const back = chat.command(action, { n: 2 }, { editorRunId: 'r1' })
    await w.wait(1000)
    notWritten(back)
    assert.deepEqual([w.files.get(7), w.files.get(8), w.files.get(20)], [[1], [], []])
  })
}

test('发送后换了文件：AI 自己打开的那份照常写', async t => {
  const w = world(t)
  const chat = w.conversation('c1')
  w.show(7)
  await w.visit('c1')
  await w.send('c1', { runId: 'r1' })
  w.show(8)
  chat.emit('client_action', { action: 'doc_open_file', fileId: 9, conversationId: 'c1', editorRunId: 'r1' })
  await w.wait(1000)
  const entry = chat.command('find_replace', { n: 1 }, { editorRunId: 'r1' })
  await w.wait(1000)
  assert.equal(entry.result?.success, true)
  assert.deepEqual([w.files.get(7), w.files.get(8), w.files.get(9)], [[], [], [1]])
})

test('发送时没有开文件、或页面刷新后没有记录：没写明文件的指令不写进眼前这份', async t => {
  const w = world(t)
  const a = w.conversation('c1'), b = w.conversation('c2')
  await w.visit('c1')
  await w.send('c1', { runId: 'r1' })        // 发送时一份文件都没开
  w.show(8)
  const noFile = a.command('find_replace', { n: 1 }, { editorRunId: 'r1' })
  await w.wait(1000)
  notWritten(noFile)
  await w.visit('c2')                        // 这一轮不是在这个页面上发的
  const unknown = b.command('find_replace', { n: 1 }, { editorRunId: 'r2' })
  await w.wait(1000)
  notWritten(unknown)
  assert.deepEqual(w.files.get(8), [])
})

test('发送的回执还没回来，第一条指令先到：仍按发送时那份核对', async t => {
  const w = world(t)
  const chat = w.conversation('c1')
  w.show(7)
  await w.visit('c1')
  chat.held = true
  await w.send('c1', { runId: 'r1' })
  w.show(8)
  const early = chat.command('find_replace', { n: 1 }, { editorRunId: 'r1' })
  await w.wait(1000)
  notWritten(early)
  w.show(7)
  const right = chat.command('find_replace', { n: 1 }, { editorRunId: 'r1' })
  await w.wait(1000)
  assert.equal(right.result?.success, true)
  chat.release()
  await w.wait(1000)
  assert.deepEqual([w.files.get(7), w.files.get(8)], [[1], []])
})

test('AI 还在忙时换了文件又发一条排队：两轮各按自己发送时的那份', async t => {
  const w = world(t)
  const chat = w.conversation('c1')
  w.show(7)
  await w.visit('c1')
  await w.send('c1', { runId: 'r1' })
  w.show(8)
  await w.send('c1', { runId: 'r1', state: 'pending' })     // 排着队，回执里是正在跑的那一轮
  const first = chat.command('find_replace', { n: 1 }, { editorRunId: 'r1' })
  await w.wait(1000)
  notWritten(first)
  const next = chat.command('find_replace', { n: 2 }, { editorRunId: 'r2' })
  await w.wait(1000)
  assert.equal(next.result?.success, true)
  w.show(7)
  const later = chat.command('find_replace', { n: 3 }, { editorRunId: 'r2' })
  await w.wait(1000)
  notWritten(later)
  assert.deepEqual([w.files.get(7), w.files.get(8)], [[], [2]])
})

test('对话面板在点发送的那一刻取文件，存盘、传图等待期间换的不算；自动重发沿用原来那条的', () => {
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  for (const name of ['handleSubmit', 'confirmRollback', 'sendExternalPrompt']) {
    const from = chat.indexOf(`const ${name} = async (`)
    const body = chat.slice(from, chat.indexOf('\n    }\n', from))
    // 软件替用户发的那条，点下那一刻的文件由页面先记好带进来
    const noted = body.indexOf(`const openFileId = ${name === 'sendExternalPrompt' ? 'tab' : 'props.activeTab'}?.id ?? null`)
    assert.ok(noted > 0 && noted < body.indexOf('await '), name)
    assert.match(body.slice(body.indexOf('sendMessage({')), /^\s+fileId: openFileId,$/m, name)
  }
  assert.equal(chat.match(/\bfileId: openFileWhenAsked\(\)/g).length, 2)
  // 装组件的那张卡：途中换走又换回来，气泡是重新取的，文件要用拦下那一刻记住的
  assert.match(chat, /mark: \(\) => \(\{[^\n]*openFileId: openFileWhenAsked\(\)/)
  assert.match(chat, /fileId: mark\.openFileId,/)
})

/** 复核反例 CE-3：真的 api.js 认领代码，配一个会断的网络。 */
function claimApi(request) {
  const source = readFileSync(new URL('../../src/services/api.js', import.meta.url), 'utf8')
  const pick = pattern => source.match(pattern)?.[0].replace(/^export /, '') || ''
  return new Function('request', 't',
    `${pick(/^const wonClaims = .*$/m)}
${pick(/^export async function claimEditorCommand\([\s\S]*?^\}/m)}
${pick(/^export function sendEditorResult\([\s\S]*?^\}/m)}
return { claimEditorCommand, sendEditorResult }`)(request, key => key)
}

test('认领时网络闪断、第二次说别人已认领：不许报「没有写入」', async () => {
  const sent = []
  const api = claimApi(async ({ url, data }) => {
    sent.push({ url, data })
    if (sent.length === 1) throw new Error('network')
    return { mayRun: false }
  })
  assert.equal(await api.claimEditorCommand('c1', 'r1'), false)
  assert.deepEqual(sent.map(s => s.url.split('/').at(-1)), ['editor-claim', 'editor-claim'])
})

test('认领的两次重试带同一个凭证，之后的回执也带着它；两条指令的凭证不同', async () => {
  const sent = []
  let fails = 1
  const api = claimApi(async ({ url, data }) => {
    sent.push({ url, data })
    if (fails-- > 0) throw new Error('network')
    return { mayRun: true }
  })
  assert.equal(await api.claimEditorCommand('c1', 'r1'), true)
  await api.sendEditorResult('c1', 'r1', false, { code: 'EDITOR_NOT_EXECUTED' }, '换了文件')
  assert.equal(await api.claimEditorCommand('c1', 'r2'), true)
  const [first, retry, result, other] = sent.map(s => s.data.claimToken)
  assert.ok(first && first.length >= 16)
  assert.deepEqual([retry, result], [first, first])
  assert.notEqual(other, first)
})

test('后端收下回执后凭证就清掉；没送到的留着，重发仍带着它', async () => {
  const sent = []
  let down = true
  const api = claimApi(async ({ url, data }) => {
    if (url.endsWith('editor-claim')) return { mayRun: true }
    sent.push(data.claimToken)
    if (down) throw new Error('network')
  })
  await api.claimEditorCommand('c1', 'r1')
  await assert.rejects(api.sendEditorResult('c1', 'r1', true, {}))
  down = false
  await api.sendEditorResult('c1', 'r1', true, {})
  await api.sendEditorResult('c1', 'r1', true, {})
  assert.ok(sent[0])
  assert.deepEqual(sent, [sent[0], sent[0], undefined])
})

test('认领两次都没连上：不执行，带着凭证告诉后端没有写入', async () => {
  const sent = []
  const api = claimApi(async ({ url, data }) => {
    sent.push(data)
    if (url.endsWith('editor-claim')) throw new Error('network')
  })
  assert.equal(await api.claimEditorCommand('c1', 'r1'), false)
  assert.equal(sent.length, 3)
  assert.equal(sent[2].data.code, 'EDITOR_NOT_EXECUTED')
  assert.equal(sent[2].claimToken, sent[0].claimToken)
})
