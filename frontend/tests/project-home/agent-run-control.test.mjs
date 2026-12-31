// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 用户控制 3/4/5：撤销本次 AI 修改、停止时的修改计数、暂停/继续。
//
// 纯判据直接 import；useAgentStream / ChatInterface 带 @/ 别名与 uni 全局，
// 与本目录既有用例同口径：pause() 按函数体抽出来真跑，模板与分支做源码契约断言。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import {
  cancelledEditedDocument,
  formatUndoFiles,
  beginUndoHold,
  shouldOfferRunUndo,
  stopNoticeForCancelled,
  takeUnfinishedUndo,
  undoResultView,
} from '../../src/utils/agentRunControl.js'

const read = (rel) => readFileSync(new URL(rel, import.meta.url), 'utf8')
const STREAM = read('../../src/composables/useAgentStream.js')
const CI = read('../../src/components/ChatInterface.vue')
const t = (key, params) => (params ? `${key}${JSON.stringify(params)}` : key)

function bodyOf(code, signature) {
  const start = code.indexOf(signature)
  if (start < 0) return null
  let depth = 0
  for (let i = start; i < code.length; i++) {
    if (code[i] === '{') depth++
    else if (code[i] === '}') { depth--; if (depth === 0) return code.slice(start, i + 1) }
  }
  return null
}

// ---- 4. 停止时的结果摘要 ----

test('cancelled 带修改次数时写「已停止。已完成 N 次文档修改」，否则沿用「已停止生成」', () => {
  assert.equal(stopNoticeForCancelled({ documentEdited: true, documentEdits: 3 }, t),
    'agentStream.stopConfirmedWithEdits{"count":3}')
  assert.equal(stopNoticeForCancelled({ documentEdited: false, documentEdits: 0 }, t), 'agentStream.stopConfirmed')
  assert.equal(stopNoticeForCancelled(null, t), 'agentStream.stopConfirmed', '旧后端只给 message')
  assert.equal(cancelledEditedDocument({ documentEdits: 2 }), true)
  assert.equal(cancelledEditedDocument({ documentEdited: true }), true, '只带布尔也认')
  assert.equal(cancelledEditedDocument({ message: 'x' }), false)
})

test('两条 cancelled 分支都把载荷交给 noteStopConfirmed，主分支还给气泡标 documentEdited', () => {
  const code = STREAM
  assert.match(code, /if \(evt === 'cancelled'\) noteStopConfirmed\(d\)/, '气泡指针为空的兜底分支')
  assert.match(code, /noteStopConfirmed\(cancelledPayload\)/, '正常分支')
  assert.match(code, /currentAssistantBubble\.value\.documentEdited = true/, '停止的那一轮同样能撤销')
  const note = bodyOf(code, 'const noteStopConfirmed = (payload) => {')
  assert.ok(note && /stopNoticeForCancelled\(payload, t\)/.test(note))
})

// ---- 3. 撤销本次 AI 修改 ----

test('撤销入口：只在最后一条、流已结束、改过文档的气泡下出现', () => {
  const edited = { documentEdited: true, isStreaming: false }
  assert.equal(shouldOfferRunUndo(edited, { isLatest: true, isStreaming: false }), true)
  assert.equal(shouldOfferRunUndo(edited, { isLatest: false, isStreaming: false }), false, '只挂最后一条')
  assert.equal(shouldOfferRunUndo(edited, { isLatest: true, isStreaming: true }), false, '运行中不给撤销')
  assert.equal(shouldOfferRunUndo({ documentEdited: false }, { isLatest: true }), false, '只读轮次没有可撤销的')
  assert.equal(shouldOfferRunUndo({ documentEdited: true, isStreaming: true }, { isLatest: true }), false)
  assert.equal(shouldOfferRunUndo({ documentEdited: true, stopNotice: 'agentStream.stopConfirmed' },
    { isLatest: true, isStreaming: false }), true, '停止的那一轮已经落地的修改同样可以撤销')
})

test('POST /undo 的结果：成功换成已撤销；部分失败点名并保留入口；快照没了撤掉入口', () => {
  const ok = undoResultView(200, { status: 'ok', restored: ['A.docx', 'B.docx'], failures: [] }, t)
  assert.equal(ok.state, 'done')
  assert.match(ok.message, /A\.docx.*B\.docx/, '多文件逐个点名')

  const partial = undoResultView(200, { status: 'partial', restored: ['A.docx'],
    failures: [{ fileId: 2, name: 'B.docx', error: 'reload failed' }] }, t)
  assert.equal(partial.state, 'idle', '失败的那几份还可以重试')
  assert.match(partial.message, /chat\.undoRunPartial/)
  assert.match(partial.message, /B\.docx/)

  const failed = undoResultView(200, { status: 'failed', restored: [],
    failures: [{ fileId: 1, name: 'A.docx', error: 'editor not ready' }] }, t)
  assert.equal(failed.state, 'idle')
  assert.match(failed.message, /chat\.undoRunFailed/)

  assert.equal(undoResultView(404, { code: 'NO_CHECKPOINT' }, t).state, 'gone')
  assert.equal(undoResultView(409, { code: 'RUN_ACTIVE' }, t).message, 'chat.undoRunBusy')
  assert.equal(undoResultView(409, { code: 'UNDO_IN_PROGRESS' }, t).state, 'idle', '不能停在「正在恢复…」')
  assert.equal(undoResultView(403, { message: 'denied' }, t).state, 'idle')
})

test('确认框文件清单：有名字逐个列出，没有就说「本次运行改过的文档」', () => {
  assert.equal(formatUndoFiles([{ fileId: 1, name: 'A.docx' }, 'B.docx'], t),
    'chat.undoRunFileName{"name":"A.docx"}chat.undoRunFileSeparatorchat.undoRunFileName{"name":"B.docx"}')
  assert.equal(formatUndoFiles([], t), 'chat.undoRunFilesUnknown')
})

test('ChatInterface：撤销行挂在 RootBubble 之后，确认后才 POST，入口出不出先问 GET /undo', () => {
  assert.match(CI, /<view v-if="showRunUndo\(msg, index\)" class="run-undo-row">/)
  assert.match(CI, /\$t\('chat\.undoRun'\)/)
  const handler = bodyOf(CI, 'const handleUndoRun = () => {')
  assert.ok(handler, '找不到 handleUndoRun')
  assert.ok(handler.indexOf('uni.showModal') < handler.indexOf("agentRunApi('undo', 'POST', conversationId)"),
    '恢复会丢弃本轮全部修改（含此后的手改），必须先确认')
  assert.match(handler, /undoRunConfirmContent/)
  assert.match(CI, /agentRunApi\('undo'\)/, '快照只在后端内存里（24 小时 TTL），出不出入口要问后端')
})

// dev-board#1963：轮次结束后后端关掉了本会话的 SSE，撤销的编辑器指令（doc_checkpoint_restore）
// 没有通道送达，后端干等 2×180 秒。POST 之前先把 SSE 接回来。
test('ChatInterface：撤销前先重连本会话 SSE，编辑器指令才有通道送达', () => {
  const handler = bodyOf(CI, 'const handleUndoRun = () => {')
  const reattach = handler.indexOf('await reattachSSE(')
  assert.ok(reattach > 0, '撤销前要 reattachSSE')
  assert.ok(reattach < handler.indexOf("agentRunApi('undo', 'POST', conversationId)"), '必须在 POST 之前')
})

test('POST /undo 回 EDITOR_DISCONNECTED：保留入口可重试，提示用后端给的说明', () => {
  const v = undoResultView(409, { code: 'EDITOR_DISCONNECTED', message: 'Reopen and retry' }, t)
  assert.equal(v.state, 'idle')
  assert.match(v.message, /chat\.undoRunNotUndone/)
  assert.match(v.message, /Reopen and retry/)
})

test('撤销没成功：文件确定没变才说「还是 AI 改过的样子」；分不清就请用户核对，不露出状态码与英文报错', () => {
  const failed = unchanged => undoResultView(200, { status: 'failed', restored: [],
    failures: [{ fileId: 1, name: 'A.docx', error: 'why', unchanged }] }, t)
  assert.match(failed(true).message, /chat\.undoRunNotUndone.*A\.docx.*why/)
  assert.match(failed(false).message, /chat\.undoRunFailed/)
  for (const v of [undoResultView(500, null, t, 'A.docx'), undoResultView(0, null, t, 'A.docx')]) {
    assert.equal(v.state, 'idle')
    assert.equal(v.message, 'chat.undoRunUnconfirmed{"files":"A.docx"}')
  }
})

// 撤销期间打字、切换都挡住；出了结果（哪怕已不在原来那段对话）一定告诉用户；按钮恢复可点。
function runUndoClick(respond) {
  const log = []
  const undo = { value: { key: 'conv-1:b1', available: true, files: [{ name: 'A.docx' }], state: 'idle' } }
  const conversation = { value: 'conv-1' }
  const deps = {
    runUndo: undo, isStreaming: { value: false }, currentConversationId: conversation, t, formatUndoFiles, undoResultView,
    reattachSSE: async id => { log.push('sse ' + id) },
    agentRunApi: async (path, method, id) => { log.push(`${method} ${id}`); return respond({ undo, conversation }) },
    beginUndoHold: () => { log.push('hold'); return () => log.push('release') },
    announceAiChangesWithdrawn: () => log.push('withdrawn'),
    uni: { showModal: o => { if (o.success) return o.success({ confirm: true }); log.push('modal ' + o.content) }, showToast: o => log.push('toast ' + o.title) },
  }
  new Function(...Object.keys(deps), `${bodyOf(CI, 'const handleUndoRun = () => {')}; handleUndoRun()`)(...Object.values(deps))
  return { log, undo, conversation }
}
const answers = (status, body) => async () => ({ status, json: async () => body })
const settled = async () => { for (let i = 0; i < 5; i++) await new Promise(r => setImmediate(r)) }

test('撤销没成功：先挡住输入再发请求，出结果后放开、弹窗说清、按钮可再点', async () => {
  const w = runUndoClick(answers(200, { status: 'failed', restored: [], failures: [{ name: 'A.docx', error: 'why', unchanged: true }] }))
  await settled()
  assert.deepEqual(w.log.slice(0, 4), ['hold', 'sse conv-1', 'POST conv-1', 'release'])
  assert.match(w.log[4], /^modal chat\.undoRunNotUndone/)
  assert.equal(w.undo.value.state, 'idle')
  assert.equal(w.undo.value.available, true)
})

test('等结果时最后一条气泡换了、或人已在别的对话：结果照样告诉用户，不套到别的对话头上', async () => {
  const elsewhere = runUndoClick(async ({ undo, conversation }) => {
    conversation.value = 'conv-2'
    undo.value = { key: 'conv-2:b9', available: true, files: [], state: 'idle' }
    return { status: 500, json: async () => { throw new Error('no body') } }
  })
  await settled()
  assert.ok(elsewhere.log.some(line => line.startsWith('modal chat.undoRunUnconfirmed')), elsewhere.log.join())
  assert.equal(elsewhere.undo.value.state, 'idle')

  const rebuilt = runUndoClick(async ({ undo }) => {
    undo.value = { key: 'conv-1:b2', available: true, files: [], state: 'idle' }
    return { status: 200, json: async () => ({ status: 'ok', restored: ['A.docx'], failures: [] }) }
  })
  await settled()
  assert.equal(rebuilt.undo.value.state, 'done')
})

test('撤销途中应用被关：下次打开提醒核对一次；正常出结果的不提醒', () => {
  const store = new Map(), listeners = new Set(), calls = []
  const storage = { getItem: k => store.get(k) ?? null, setItem: (k, v) => store.set(k, v), removeItem: k => store.delete(k) }
  const win = { localStorage: storage, focus() {}, addEventListener: (n, f, c) => listeners.add(f), removeEventListener: (n, f, c) => listeners.delete(f) }
  const ui = { showLoading: o => calls.push('show ' + o.mask), hideLoading: () => calls.push('hide') }
  const release = beginUndoHold({ files: 'A.docx', title: 'x', win, ui, overlay: on => calls.push('overlay ' + on) })
  let stopped = 0
  ;[...listeners][0]({ preventDefault: () => stopped++, stopImmediatePropagation: () => stopped++ })
  assert.equal(stopped, 2, '撤销期间按键不进文档')
  assert.equal(takeUnfinishedUndo(storage), 'A.docx', '还没 release 就没了 = 应用中途被关')
  assert.equal(takeUnfinishedUndo(storage), '', '只提醒一次')
  release()
  assert.equal(listeners.size, 0)
  assert.deepEqual(calls, ['overlay true', 'show true', 'hide', 'overlay false'])
  beginUndoHold({ files: 'B.docx', title: 'x', win, ui, overlay() {} })()
  assert.equal(takeUnfinishedUndo(storage), '')
})

// ---- 5. 暂停 / 继续 ----

function executePause(fetchImpl, streaming = true) {
  const pausePending = { value: false }
  const isStreaming = { value: streaming }
  const build = new Function('currentConversationId', 'isStreaming', 'pausePending', 'fetch',
    'getApiBaseUrl', 'getSessionId', 'setTimeout', 'clearTimeout', 'AbortController', 'console',
    `${bodyOf(STREAM, 'const pause = async () => {')}; return pause`)
  const calls = []
  const pause = build({ value: 'conv-1' }, isStreaming, pausePending,
    async (url, options) => { calls.push([url, options.method]); return fetchImpl(url, options) },
    () => 'http://api', () => 's', setTimeout, clearTimeout, AbortController, { warn: () => {} })
  return { pausePending, isStreaming, calls, promise: pause() }
}

test('暂停打中活跃轮次：POST /api/agent/pause，挂起「正在暂停」等终态事件', async () => {
  const state = executePause(async () => ({ ok: true, json: async () => ({ status: 'ok', paused: true }) }))
  assert.equal(state.pausePending.value, true, '点下就显示「正在暂停」，不等网络')
  assert.equal(await state.promise, 'pending')
  assert.deepEqual(state.calls, [['http://api/api/agent/pause/conv-1', 'POST']])
  assert.equal(state.pausePending.value, true, '要等 bubble_end paused 才撤')
})

test('暂停没打中（轮次已结束）或请求失败：撤掉「正在暂停」', async () => {
  const miss = executePause(async () => ({ ok: true, json: async () => ({ status: 'ok', paused: false }) }))
  assert.equal(await miss.promise, 'finished')
  assert.equal(miss.pausePending.value, false)

  const failed = executePause(async () => ({ ok: false, status: 403 }))
  assert.equal(await failed.promise, 'failed')
  assert.equal(failed.pausePending.value, false)

  const idle = executePause(async () => { throw new Error('should not be called') }, false)
  assert.equal(await idle.promise, 'finished', '没在跑就不发请求')
  assert.equal(idle.calls.length, 0)
})

test('任何终态事件都清掉「正在暂停」；user_pause 走既有「继续」按钮并有自己的提示语', () => {
  assert.match(STREAM, /else if \(evt === 'bubble_end' \|\| evt === 'error'\) \{\s*pausePending\.value = false/)
  const cancelledBranch = STREAM.slice(STREAM.indexOf("} else if (evt === 'cancelled') {"))
  assert.match(cancelledBranch.slice(0, 600), /pausePending\.value = false/)
  assert.match(STREAM, /roundSettled = true\s*pausePending\.value = false/, '气泡指针为空的兜底分支')
  // bubble_end paused 原样把 reason 交给 agentPaused，continue-bar 据此渲染
  assert.match(STREAM, /agentPaused\.value = d\.status === 'paused' \? \{ reason: d\.reason \|\| '' \} : null/)
  const hint = bodyOf(CI, 'const continueHint = computed(() => {')
  assert.match(hint, /reason === 'user_pause'\) return t\('chat\.continueHintUserPaused'\)/)
  assert.match(hint, /t\('chat\.continueHintPausedGeneric'\)/, '原因未知（切回会话的 run_state）不猜成步数上限')
})

test('思考态输入区只保留一个清楚的停止键（两处输入区一致），暂停中仍显示提示条（dev-board#2520）', () => {
  const stops = CI.match(/<button[^\n]*class="stop-btn"/g) || []
  assert.equal(stops.length, 2, '空会话与有消息两套输入区各有一个停止键')
  assert.equal((CI.match(/class="pause-btn"/g) || []).length, 0, '不再并排渲染易与停止键混淆的暂停方块键')
  assert.match(CI, /v-if="isStreaming && pausePending"[^>]*>\s*<text class="link-hint">\{\{ \$t\('chat\.pausePending'\) \}\}/)
})

test('新增文案在中英文词条里都有', async () => {
  const zh = (await import('../../src/locales/zh-CN/chat.js')).default
  const en = (await import('../../src/locales/en-US/chat.js')).default
  for (const key of ['pauseRun', 'pausePending', 'pauseFailed', 'continueHintUserPaused', 'continueHintPausedGeneric',
    'undoRun', 'undoRunNotUndone', 'undoRunUnconfirmed', 'undoRunConfirmContent', 'undoRunDone', 'undoRunPartial', 'undoRunUnavailable']) {
    assert.ok(zh[key] && en[key], key)
  }
  const zhStream = (await import('../../src/locales/zh-CN/agentStream.js')).default
  assert.match(zhStream.stopConfirmedWithEdits, /\{count\}/)
})

// ---- 真跑 composable：事件 → 气泡 / 状态 ----

async function liveStream() {
  const { buildAgentStreamFactory } = await import('../_lib/agent-stream-factory.mjs')
  const s = buildAgentStreamFactory({ expose: 'handleEvent, currentAssistantBubble, createAssistantBubble' })
  const bubble = s.createAssistantBubble()
  bubble.isStreaming = true
  s.bubbles.value.push(bubble)
  s.currentAssistantBubble.value = s.bubbles.value[0]
  s.isStreaming.value = true
  return { s, bubble: s.bubbles.value[0], event: (name, data) => s.handleEvent(name, JSON.stringify(data)) }
}

test('cancelled 带修改次数：气泡标 documentEdited 并写「已完成 N 次文档修改」', async () => {
  const { s, bubble, event } = await liveStream()
  event('cancelled', { message: 'stopped', documentEdited: true, documentEdits: 2 })
  assert.equal(bubble.documentEdited, true)
  assert.equal(bubble.stopNotice, 'agentStream.stopConfirmedWithEdits')
  assert.equal(s.isStreaming.value, false)
  assert.equal(shouldOfferRunUndo(bubble, { isLatest: true, isStreaming: s.isStreaming.value }), true)
})

test('Q26 cancelled 带条款编号提示：接在本轮回答末尾；不带就不动正文', async () => {
  const notice = '**条款编号需要核对**：本轮修改后，以下编号与前后条款对不上。\n- 「第十三条 网络安全责任保险」：第十三条重复出现（上一次在段 25）'
  const a = await liveStream()
  a.event('cancelled', { message: 'stopped', documentEdited: true, documentEdits: 1, numberingNotice: notice })
  assert.ok(a.bubble.content.endsWith('\n\n' + notice + '\n'), JSON.stringify(a.bubble.content))
  const b = await liveStream()
  const before = b.bubble.content
  b.event('cancelled', { message: 'stopped', documentEdited: true, documentEdits: 1 })
  assert.equal(b.bubble.content, before)
})

test('cancelled 没有修改：不标 documentEdited，不出撤销入口', async () => {
  const { bubble, event } = await liveStream()
  event('cancelled', { message: 'stopped', documentEdited: false, documentEdits: 0 })
  assert.equal(bubble.documentEdited, false)
  assert.equal(shouldOfferRunUndo(bubble, { isLatest: true, isStreaming: false }), false)
})

test('bubble_end paused/user_pause：清掉「正在暂停」，挂上「继续」，本轮改过文档则可撤销', async () => {
  const { s, bubble, event } = await liveStream()
  s.pausePending.value = true
  event('bubble_end', { status: 'paused', reason: 'user_pause', documentEdited: true })
  assert.equal(s.pausePending.value, false)
  assert.deepEqual(s.agentPaused.value, { reason: 'user_pause' })
  assert.equal(s.agentRunStatus.value, 'PAUSED')
  assert.equal(bubble.documentEdited, true)
})

// ---- Q22：空失败的一轮，「重试」直接重发 ----
test('Q22 isEmptyFailedTurn：失败且什么都没产出才直接重发；有任何产出仍走确认框', async () => {
  const { isEmptyFailedTurn } = await import('../../src/utils/agentRunControl.js')
  const failed = { errorNotice: { kind: 'MALFORMED' }, content: '', processes: [], fileChanges: [], artifacts: [], documentEdited: false }
  assert.equal(isEmptyFailedTurn(failed), true)
  assert.equal(isEmptyFailedTurn({ ...failed, errorNotice: null }), false, '没失败不是「重试」')
  assert.equal(isEmptyFailedTurn({ ...failed, content: '部分回答' }), false)
  assert.equal(isEmptyFailedTurn({ ...failed, processes: [{ name: 'doc_find_text' }] }), false)
  assert.equal(isEmptyFailedTurn({ ...failed, documentEdited: true }), false, '改过文档：要讲清楚文档不回滚')
  assert.equal(isEmptyFailedTurn({ ...failed, fileChanges: [{ id: 1 }] }), false)
  assert.equal(isEmptyFailedTurn(null), false)
})

test('Q22 接线：错误卡的「重试」走 retryFailedTurn（空失败直接重发），重新生成按钮仍弹确认框', () => {
  const root = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(root, /@retry="\$emit\('retry-failed'\)"/)
  assert.match(chat, /@retry-failed="retryFailedTurn\(index\)"/)
  assert.match(chat, /@regenerate="openRegenerateDialog\(index\)"/)
  assert.match(chat, /if \(isEmptyFailedTurn\(bubbles\.value\[assistantIndex\]\)\) return retryAfterConsent\(assistantIndex\)/)
})

test('Q21 接线：账户类 error 载荷带 kind 进 errorNotice；错误卡的「重新登录」强制打开登录层', async () => {
  const { bubble, event } = await liveStream()
  event('error', { message: '平台 AI 通道配置与当前站点不符，请刷新账户连接', code: 1, kind: 'MALFORMED' })
  assert.equal(bubble.errorNotice && bubble.errorNotice.key, 'accountReconnect')
  assert.equal(bubble.errorNotice.action, 'reconnect')
  const root = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  assert.match(root, /@reconnect="reconnectForAi"/)
  assert.match(root, /function reconnectForAi\(\) \{\s*return requireAccount\(\{ reason: 'ai', force: true \}\)/)
  const inline = readFileSync(new URL('../../src/components/AwdInlineError.vue', import.meta.url), 'utf8')
  assert.match(inline, /else if \(a === 'reconnect'\) this\.\$emit\('reconnect'\)/)
})

// ---- Q29：额度用完不再是一句死路的纯文本 ----
test('Q29 no_credits error: catalogued notice with a 充值 button, raw backend text not in the answer', async () => {
  const { bubble, event } = await liveStream()
  event('error', { message: 'AI 额度已用完，这次没有扣费，请充值后重试', code: 1, kind: 'CONFLICT', reason: 'no_credits' })
  assert.equal(bubble.errorNotice && bubble.errorNotice.key, 'balanceLow')
  assert.equal(bubble.errorNotice.action, 'topUp')
  assert.ok(!String(bubble.content || '').includes('额度已用完'))
  const root = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  assert.match(root, /bubble\.errorNotice\.action === 'topUp'/)
  const inline = readFileSync(new URL('../../src/components/AwdInlineError.vue', import.meta.url), 'utf8')
  assert.match(inline, /a === 'topUp'[\s\S]{0,240}requireRecharge\(\)/)
})

// ---- Q24：平台通道的律师看不到 token 数，改给「查看用量」 ----
test('Q24 token_usage 带 platform 时本轮记为平台通道；页脚给「查看用量」，token 数只在提示里', async () => {
  const { s, event } = await liveStream()
  event('token_usage', { promptTokens: 100, completionTokens: 20, totalTokens: 120, platform: false })
  assert.equal(!!s.tokenUsage.value.platform, false)
  event('token_usage', { promptTokens: 100, completionTokens: 20, totalTokens: 120, platform: true })
  assert.equal(s.tokenUsage.value.platform, true)
  assert.equal(s.tokenUsage.value.totalTokens, 240)
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  // 0.92：本轮实扣金额取到之前（或取不到）都回落到「查看用量」
  assert.match(chat, /<text v-else-if="tokenUsage\.platform" class="token-value token-usage-link"[^>]*@tap="openUsageSettings"[^>]*>\{\{ \$t\('chat\.viewUsage'\) \}\}<\/text>/)
  event('token_usage', { promptTokens: 1, completionTokens: 1, totalTokens: 2, platform: true, runId: '0b6c2f1e-1111-4222-8333-944455556666' })
  assert.equal(s.tokenUsage.value.runId, '0b6c2f1e-1111-4222-8333-944455556666')
  assert.match(chat, /openUsageSettings\(\) \{\s*if \(this\.openSettingsTab\) this\.openSettingsTab\(\{ nav: 'account' \}\)/)
})
