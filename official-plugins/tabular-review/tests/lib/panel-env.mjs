// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 在 JSDOM 里起一个面板，桥接到假宿主。脚本按 index.html 的顺序求值。
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { createHash } from 'node:crypto'
import { createFakeHost, sdkFor } from './fake-host.mjs'

const require = createRequire(import.meta.url)
export const { JSDOM } = (() => {
  try { return createRequire(new URL('../../../../frontend/package.json', import.meta.url))('jsdom') } catch (e) { return require('jsdom') }
})()
const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')
const html = read('../../web/index.html')
const SCRIPTS = ['panel-l10n.js', 'table-model.js', 'skill-md-playbook.js', 'templates.js', 'ui.js', 'bridge.js', 'grid.js', 'xlsx.js', 'docx.js', 'column-view.js', 'column-authoring.js', 'panel.js'].map((n) => read('../../web/' + n))

export const M = require('../../web/table-model.js')
export const TPL = require('../../web/templates.js')

/** 宿主算法：与 ExtractionColumn.hash 及 table-model.js promptHash 逐字节一致 */
export function hostHash(col, tableInstructions) {
  const deps = Array.isArray(col.dependsOnColumnIds) ? col.dependsOnColumnIds.filter(Boolean) : []
  const pb = col.playbookFileId ? String(col.playbookFileId) : null
  const lang = col.outputLanguage && !/^auto$/i.test(String(col.outputLanguage).trim()) ? String(col.outputLanguage).trim() : ''
  const inst = typeof tableInstructions === 'string' ? tableInstructions.trim() : ''
  const hasV2 = !!(lang || inst)
  const hasV1 = !!(deps.length || pb)
  const arr = [col.title, col.prompt || '', col.type, col.choices || [], col.guidance || '']
  if (hasV1 || hasV2) arr.push(deps, pb)
  if (hasV2) arr.push(lang, inst)
  const s = JSON.stringify(arr)
  return createHash('sha256').update(s, 'utf8').digest('hex').slice(0, 32)
}

export const tick = async (n = 30) => { for (let i = 0; i < n; i++) await new Promise((r) => setImmediate(r)) }
export const wait = (ms) => new Promise((r) => setTimeout(r, ms))

export function makeHost(opts) { return createFakeHost(Object.assign({ hash: hostHash }, opts || {})) }

export async function openPanel(host, { language = 'zh-CN', projectId = '5', pollMs = 5 } = {}) {
  const dom = new JSDOM(html, { runScripts: 'outside-only', pretendToBeVisual: true, url: 'https://plugin.invalid/' })
  const w = dom.window
  w.TextEncoder = TextEncoder
  w.__TR_POLL_MS__ = pollMs
  w.awd = sdkFor(host, { pluginId: 'tabular-review', projectId, language, theme: 'light' })
  SCRIPTS.forEach((s) => w.eval(s))
  await tick(60)
  const doc = w.document
  const q = (sel) => doc.querySelector(sel)
  const qa = (sel) => [...doc.querySelectorAll(sel)]
  const btn = (text) => qa('button').find((b) => b.textContent.trim() === text || b.textContent.trim().startsWith(text))
  const cell = (fileId, colId) => q('td[data-cell="' + fileId + '|' + colId + '"]')
  const key = (k, extra) => doc.dispatchEvent(new w.KeyboardEvent('keydown', Object.assign({ key: k, bubbles: true }, extra || {})))
  /** 等到条件成立（假宿主每次 status 推进一步，面板每 pollMs 轮询一次） */
  async function until(fn, ms = 3000) {
    const end = Date.now() + ms
    for (;;) {
      await tick(5)
      if (fn()) return true
      if (Date.now() > end) throw new Error('timeout waiting for ' + fn)
      await wait(5)
    }
  }
  return { dom, w, doc, q, qa, btn, cell, key, until, state: () => w.__TR_STATE__, close: () => w.close() }
}

/** 一张已经跑完的表：files × cols，返回宿主与表 id */
export async function seededHost({ files, cols, answer, failures, failureDetails, partial, ai, text, kv, unknown, confirmAbove, tableCost, download, ocr, excludedRuns, parseDrl, suggestColumns, improvePrompt, teamTemplates, collab, tableInstructions } = {}) {
  const host = makeHost({ files, answer, failures, failureDetails, partial, ai: ai || { ready: true, channel: 'platform' }, text, kv, unknown, confirmAbove, tableCost, download, ocr, excludedRuns, parseDrl, suggestColumns, improvePrompt, teamTemplates, collab })
  if (cols) {
    const { doc } = await host.call('docs.create', { name: '重大合同审阅', kind: M.KIND })
    const meta = { schema: 1, template: 'ma' }
    if (tableInstructions) meta.tableInstructions = tableInstructions
    const set = { meta, view: {} }
    cols.forEach((c, i) => { set['col:' + c.id] = M.colEntry(Object.assign({ order: i }, c)) })
    files.forEach((f, i) => { set['row:' + f.id] = { fileId: f.id, pathAtAdd: f.path, order: i } })
    await host.call('docs.patch', { id: doc.id, set })
    host.tableId = doc.id
  }
  return host
}

export async function runAll(host, cols, files, extra) {
  const { runId } = await host.call('extract.start', Object.assign({ tableId: host.tableId, files: files.map((f) => f.id), columns: cols.map((c) => M.columnSpec(c)), language: 'zh-CN' }, extra || {}))
  if (host.runs.get(runId).status === 'awaiting_confirmation') await host.call('extract.confirm', { runId })
  host.finishAll()
  return runId
}
