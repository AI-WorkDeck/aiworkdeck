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
    link.push('event:connected\ndata:Connection established run-1\n\n')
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
  const unmounts = []

  const stream = buildAgentStreamFactory({
    getCurrentInstance: () => ({}),
    onUnmounted: callback => unmounts.push(callback),
    claimEditorCommand: async (id, requestId) => conversation(id).claim(requestId),
    fetch: async (url, { headers, signal } = {}) => {
      if (!url.includes('/connect/')) return { ok: true, json: async () => [] }
      const id = new URL(url).pathname.split('/').at(-1)
      return conversation(id).connect(headers['Last-Event-ID'], url.includes('editorClaim=true'), signal)
    },
  })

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
  t.after(async () => {
    unmounts.forEach(callback => callback())
    for (const c of conversations.values()) c.link?.close()
    await settle()
    if (had) globalThis.uni = previous
    else delete globalThis.uni
  })
  return { conversation, visit, wait, show, closeTab, files, page }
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
