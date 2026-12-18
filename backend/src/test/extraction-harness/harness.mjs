// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Real-model recall harness for server-side extraction runs (dev-board#2506). Test tool, not shipped.
// Drives a running local-mode backend over REST: uploads a fixture folder into a new project, creates a table doc for
// the plugin, starts one extraction run with the given columns, waits (confirming the host spend prompt itself), then
// writes the cells as the flat JSON list that phase1/fixtures/gen/score.py reads.
//
// usage: node harness.mjs --api http://127.0.0.1:19822 --dir <fixture folder> --name <project name>
//                         --columns <columns.json> --set <key in columns.json> --lang zh-CN --out <dir>
// --project <id> reuses an existing project (paths from its file tree) instead of uploading --dir.
// The backend must have the plugin installed (manifest with file_read + ai). A local-mode backend started with
// AWD_BACKEND_ACCESS_TOKEN needs that launch token: pass --token-file <file> (read here, never printed).
import fs from 'node:fs'
import path from 'node:path'

const args = Object.fromEntries(process.argv.slice(2).reduce((acc, v, i, a) => (v.startsWith('--') ? acc.concat([[v.slice(2), a[i + 1]]]) : acc), []))
const API = args.api || 'http://127.0.0.1:19822'
const PLUGIN = args.plugin || 'tabular-review'
const OK = new Set(['docx', 'doc', 'pdf', 'xlsx', 'xls', 'pptx', 'txt', 'md', 'csv'])
const cols = JSON.parse(fs.readFileSync(args.columns, 'utf8'))[args.set]
if (!cols) throw new Error('no column set ' + args.set)
fs.mkdirSync(args.out, { recursive: true })

const TOKEN = args['token-file'] ? fs.readFileSync(args['token-file'], 'utf8').trim() : ''
async function api(method, p, body) {
  const isForm = body instanceof FormData
  const headers = body && !isForm ? { 'Content-Type': 'application/json' } : {}
  if (TOKEN) headers['X-AWD-Local-Token'] = TOKEN
  const r = await fetch(API + p, { method, headers, body: body == null ? undefined : isForm ? body : JSON.stringify(body) })
  const t = await r.text()
  let j
  try { j = JSON.parse(t) } catch { j = t }
  if (!r.ok) throw new Error(`${method} ${p} -> ${r.status} ${t.slice(0, 300)}`)
  if (j && typeof j === 'object' && j.code === 1) throw new Error(`${method} ${p} -> ${j.reason || ''} ${j.message || ''}`)
  return j
}

const t0 = Date.now()
let pid = args.project
const ids = {}
async function walk(abs, rel, parentId) {
  for (const e of fs.readdirSync(abs, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
    if (e.name.startsWith('.')) continue
    const a = path.join(abs, e.name)
    const r = rel ? rel + '/' + e.name : e.name
    if (e.isDirectory()) {
      const f = await api('POST', `/api/projects/${pid}/files/folder`, { parentId, name: e.name })
      await walk(a, r, f.id ?? f.data?.id)
    } else {
      const ext = e.name.split('.').pop().toLowerCase()
      if (!OK.has(ext)) continue
      const bytes = fs.readFileSync(a)
      const row = await api('POST', `/api/projects/${pid}/files/file`, { parentId, name: e.name, fileType: ext, fileSize: bytes.length })
      const fid = row.id ?? row.data?.id
      for (let t = 0; ; t++) {
        const fd = new FormData()
        fd.append('file', new Blob([bytes]), e.name)
        try { await api('POST', `/api/files/${fid}/upload`, fd); break } catch (err) {
          if (!/-> 423 /.test(err.message) || t > 30) throw err
          await new Promise(res => setTimeout(res, 2000))
        }
      }
      ids[r] = fid
    }
  }
}
if (pid) {
  const res = await api('GET', `/api/projects/${pid}/files?tree=true`)
  const rows = Array.isArray(res) ? res : res.data
  const byRow = new Map(rows.map(r => [r.id, r]))
  const pathOf = r => { const parts = []; let cur = r; while (cur) { parts.unshift(cur.name); cur = cur.parentId ? byRow.get(cur.parentId) : null } return parts.join('/') }
  for (const r of rows) {
    if (r.isFolder || r.isDeleted) continue
    if (!OK.has(String(r.name).split('.').pop().toLowerCase())) continue
    ids[pathOf(r)] = r.id
  }
} else {
  const pr = await api('POST', '/api/projects', { name: args.name, projectType: 'BLANK' })
  pid = pr.id ?? pr.data?.id
  await walk(args.dir, '', null)
}
const byId = Object.fromEntries(Object.entries(ids).map(([k, v]) => [String(v), k]))
console.log(`project ${pid}: ${Object.keys(ids).length} files in ${Date.now() - t0} ms`)

const base = `/api/plugins/${PLUGIN}/projects/${pid}`
const doc = (await api('POST', base + '/docs', { name: args.name, kind: 'tabular-review.table' })).data.doc
const start = await api('POST', base + '/extract/runs', { tableId: doc.id, files: Object.values(ids).map(String), columns: cols, language: args.lang || 'zh-CN' })
const runId = start.data.runId
console.log('run', runId)
const t1 = Date.now()
let status
for (;;) {
  status = (await api('GET', `${base}/extract/runs/${runId}`)).data
  const st = status.run.status
  if (st === 'awaiting_confirmation') {
    console.log('estimate', JSON.stringify(status.run.estimate), JSON.stringify(status.run.cost))
    await api('POST', `${base}/extract/runs/${runId}/confirm`)
    continue
  }
  if (!['queued', 'reading', 'running'].includes(st)) break
  process.stdout.write(`\r${st} files ${status.run.counts.filesDone}/${status.run.counts.filesTotal} calls ${status.run.counts.calls}   `)
  await new Promise(res => setTimeout(res, 3000))
}
const seconds = Math.round((Date.now() - t1) / 1000)
console.log(`\nfinished ${status.run.status} in ${seconds}s`, JSON.stringify(status.run.counts), JSON.stringify(status.run.cost))

let cells = []
let since = 0
for (;;) {
  const page = (await api('GET', `${base}/extract/tables/${doc.id}/cells?sinceSeq=${since}&limit=1000`)).data
  cells = cells.concat(page.cells)
  if (page.next == null) break
  since = page.next
}
const titleOf = Object.fromEntries(cols.map(c => [c.id, c.title]))

function answerText(c) {
  const v = c.value || {}
  let head = v.text || ''
  if (!head && v.date) head = v.date
  if (!head && v.amount) head = `${v.amount.value}${v.amount.currency ? ' ' + v.amount.currency : ''}`
  const parts = [head, v.reason].filter(Boolean)
  if (c.conflict && c.conflict.note) parts.push(c.conflict.note)
  return parts.join('；')
}

const flat = cells.map(c => {
  const quote = (c.quotes || []).map(q => q.text).join(' … ')
  let status = 'ai_draft'
  if (c.basis === 'silent') status = 'not_found'
  else if (c.basis === 'not_read') status = 'error'
  return { file: byId[c.fileId] || c.fileId, column: titleOf[c.columnId] || c.columnId, answer: c.basis === 'clause' ? answerText(c) : '', quote, status,
    verified: c.verified, basis: c.basis, conflict: c.conflict ? c.conflict.kind : null, check: !!(c.value && c.value.check) }
})
fs.writeFileSync(path.join(args.out, 'cells.flat.json'), JSON.stringify(flat, null, 1))
fs.writeFileSync(path.join(args.out, 'cells.raw.json'), JSON.stringify(cells, null, 1))
fs.writeFileSync(path.join(args.out, 'run.json'), JSON.stringify({ projectId: pid, tableId: doc.id, runId, seconds, status }, null, 1))
const count = (pred) => cells.filter(pred).length
console.log(JSON.stringify({ cells: cells.length, clause: count(c => c.basis === 'clause'), unverified: count(c => c.basis === 'clause' && !c.verified),
  silent: count(c => c.basis === 'silent'), notRead: count(c => c.basis === 'not_read'), conflicts: count(c => c.conflict),
  check: count(c => c.value && c.value.check) }))
