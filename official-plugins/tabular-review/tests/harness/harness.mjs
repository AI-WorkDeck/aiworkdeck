// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 假宿主页面：把插件放进 sandbox="allow-scripts allow-forms" 的 iframe（没有 allow-same-origin，与 PluginPane 一致），
// 走真实的 postMessage 桥（init / call / result），由 tests/lib/fake-host.mjs 应答。
// URL 参数：scene=firstrun|choosing|running|interrupted|budget|failed|done|signedout|partial|scan  theme=light|dark  lang=zh|en  data=ref|synthetic  bare=1  nocheck=1
import { createFakeHost } from '/lib/fake-host.mjs'
import { fromReference, synthetic } from '/harness/demo-data.mjs'

const qs = new URLSearchParams(location.search)
const scene = qs.get('scene') || 'done'
const theme = qs.get('theme') === 'dark' ? 'dark' : 'light'
const LOCALES = { zh: 'zh-CN', en: 'en-US', ar: 'ar-SA' }
const asked = LOCALES[qs.get('lang')] ? qs.get('lang') : 'zh'
const lang = asked === 'zh' ? 'zh' : 'en'
if (theme === 'dark') document.body.classList.add('dark')
if (qs.get('bare')) document.body.classList.add('bare')
document.getElementById('tab').textContent = lang === 'zh' ? '表格审阅' : 'Tabular review'

function loadScript(src) {
  return new Promise((resolve, reject) => { const s = document.createElement('script'); s.src = src; s.onload = resolve; s.onerror = reject; document.head.appendChild(s) })
}
await loadScript('/web/table-model.js')
const M = window.AWD_TR_MODEL

let demo
if (qs.get('data') !== 'synthetic') {
  try { const r = await fetch('/demo-data.json'); if (r.ok) demo = fromReference(await r.json(), lang) } catch (e) { /* 没有参考数据 */ }
}
if (!demo) demo = synthetic(lang)
// nocheck=1：AI 一格也没标需核对（看“需核对”筛出空表时的说明）
if (qs.get('nocheck')) {
  const raw = demo.answer
  demo.answer = (fid, col) => {
    const a = Object.assign({}, raw(fid, col), { verified: true })
    if (a.conflict && a.conflict.kind !== 'amended') delete a.conflict
    if (col.type === 'yesno' && a.basis === 'clause' && typeof (a.value || {}).bool !== 'boolean') a.value = Object.assign({}, a.value, { bool: true })
    return a
  }
}

const failures = Object.assign({}, demo.failures)
if (scene === 'failed') demo.files.filter((f, i) => i % 47 === 17).slice(0, 3).forEach((f) => { failures[f.id] = 'model_error' })
const host = createFakeHost({
  collab: qs.has('collab'),
  files: demo.files, answer: demo.answer, text: demo.text, failures, partial: demo.partial, hash: (c) => M.promptHash(c),
  ai: { ready: true, channel: 'platform' },
  confirmAbove: 100000, filesPerStep: 6, centsPerCall: 0.07, onSignIn: async () => true
})
window.__host = host
if (qs.has('collab')) {
  const original = host.call.bind(host)
  let tableId, read = false
  host.call = async (method, params) => {
    if (method === 'tabular.notifications.list') return { notifications: [{ id: 'fixture-notification', kind: 'COMMENT_MENTION', read,
      target: { tableId, fileId: demo.files[1].id, columnId: demo.cols[0].id } }], unread: read ? 0 : 1 }
    if (method === 'tabular.notifications.read') { read = true; return { read: true } }
    const result = await original(method, params)
    if (method === 'docs.create') tableId = result.doc.id
    return result
  }
}

if (scene !== 'firstrun' && scene !== 'choosing') {
  const { doc } = await host.call('docs.create', { name: demo.tableName, kind: M.KIND })
  const set = { meta: { schema: 1, template: 'ma' }, view: {} }
  demo.cols.forEach((c, i) => { set['col:' + c.id] = M.colEntry(Object.assign({ order: i }, c)) })
  demo.files.forEach((f, i) => { set['row:' + f.id] = { fileId: f.id, pathAtAdd: f.path, order: i } })
  for (let i = 0, keys = Object.keys(set); i < keys.length; i += 400) {
    const part = {}; keys.slice(i, i + 400).forEach((k) => { part[k] = set[k] })
    await host.call('docs.patch', { id: doc.id, set: part })
  }
  host.opts.autoStep = false
  await host.call('extract.start', { tableId: doc.id, files: demo.files.map((f) => f.id), columns: demo.cols.map((c) => M.columnSpec(c)), language: lang === 'zh' ? 'zh-CN' : 'en-US' })
  if (scene === 'running' || scene === 'interrupted' || scene === 'budget') {
    const steps = Math.round((demo.files.length * 0.55) / host.opts.filesPerStep)
    for (let i = 0; i < steps; i++) host.step()
    if (scene === 'interrupted') host.interrupt()
    // 调用额度用完停下（contract-changes 17）：run.error 是宿主的固定句子
    if (scene === 'budget') host.budgetStop(lang === 'zh' ? '本次运行已用完调用额度，已停止。' : 'This run used up its call budget and stopped.')
  } else {
    host.finishAll()
    // 律师层：按顺序挑一些已答的格子确认 / 修改（偏向前面的行，像真实的核对进度）
    const rv = {}
    let seed = 20261218
    const rand = () => ((seed = (seed * 16807) % 2147483647) / 2147483647)
    const cells = [...host.tables.get(doc.id).cells.values()].filter((c) => c.basis === 'clause' && !c.conflict)
    for (let n = 0, guard = 0; n < Math.min(38, cells.length) && guard < 5000; guard++) {
      const c = cells[Math.floor(Math.pow(rand(), 1.8) * cells.length)]
      const k = 'rv:' + c.fileId + ':' + c.columnId
      if (rv[k] || c.fileId === demo.focus) continue
      rv[k] = { state: 'confirmed', at: '2026-12-18T10:30:00Z', aiSeq: c.seq }; n++
    }
    const editable = cells.filter((c) => !rv['rv:' + c.fileId + ':' + c.columnId] && c.fileId !== demo.focus)
    editable.slice(3, 7).forEach((c) => {
      const col = demo.cols.find((x) => x.id === c.columnId)
      rv['rv:' + c.fileId + ':' + c.columnId] = col.type === 'yesno' ? { state: 'edited', short: c.value.bool ? 'no' : 'yes', note: lang === 'zh' ? '例外情形见第 3 款' : 'See the exception in para 3', at: '2026-12-18T10:31:00Z', aiSeq: c.seq }
        : { state: 'edited', value: lang === 'zh' ? '以补充协议为准' : 'Per amendment', note: '', at: '2026-12-18T10:31:00Z', aiSeq: c.seq }
    })
    await host.call('docs.patch', { id: doc.id, set: rv })
  }
}

if (scene === 'signedout') host.opts.ai = { ready: false, reason: 'sign_in', channel: 'platform' }

// ------------------------------------------------------------ postMessage 桥（与 PluginPane 同一协议）
const frame = document.getElementById('plugin')
window.addEventListener('message', async (event) => {
  if (event.source !== frame.contentWindow) return
  const msg = event.data
  if (!msg || msg.awd !== 1 || msg.type !== 'call') return
  try {
    const result = await host.call(msg.method, msg.params || {})
    frame.contentWindow.postMessage({ awd: 1, type: 'result', seq: msg.seq, ok: true, result }, '*')
  } catch (e) {
    frame.contentWindow.postMessage({ awd: 1, type: 'result', seq: msg.seq, ok: false, error: { code: e.code || 'invoke_failed', message: e.message } }, '*')
  }
})
frame.addEventListener('load', () => {
  frame.contentWindow.postMessage({ awd: 1, type: 'init', context: { pluginId: 'tabular-review', projectId: '5', language: LOCALES[asked], theme, themeTokens: {} } }, '*')
})
frame.src = '/web/index.html'
window.__ready = true
window.__focus = demo.focus
