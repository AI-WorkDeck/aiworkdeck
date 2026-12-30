// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Opens each .docx in the real engine, types one word, saves through the product's save guard,
// reopens the saved file and compares every other word of the whole file with the original
// (docx-full-text.py). Mac and Windows; needs Python 3 (PYTHON=... to choose it).
//   node docx-roundtrip.mjs <folder|file.docx>... --out <folder> [--no-edit] [--only <regex>]
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs);
//      DOCX_GUARD_SRC = docxSaveGuard.js of another version, or "none" for versions without it
//      (docxFieldText.js, which prepares the file before opening, is taken from the same folder).
// Exit code: 0 every file kept its text or was refused; 1 something changed; 2 could not run.
import fs from 'node:fs'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const MARK = 'ZQX改动处'
const args = process.argv.slice(2)
const take = (name, value) => { const i = args.indexOf(name); if (i < 0) return undefined; return args.splice(i, value ? 2 : 1)[value ? 1 : 0] }
const out = take('--out', true), only = take('--only', true), edit = !take('--no-edit')
if (!out || !args.length) { console.error('usage: node docx-roundtrip.mjs <folder|file.docx>... --out <folder> [--no-edit] [--only <regex>]'); process.exit(2) }
const files = args.flatMap(a => fs.statSync(a).isDirectory() ? fs.readdirSync(a).filter(f => /\.docx$/i.test(f) && !f.startsWith('~$')).sort().map(f => path.join(a, f)) : [a])
  .filter(f => !only || new RegExp(only).test(path.basename(f)))
preflight()
fs.mkdirSync(out, { recursive: true })
const guardSrc = process.env.DOCX_GUARD_SRC || fileURLToPath(new URL('../../src/utils/docxSaveGuard.js', import.meta.url))
const guard = guardSrc === 'none' ? null : await import(pathToFileURL(path.resolve(guardSrc)).href)
const fieldSrc = guard && path.join(path.dirname(path.resolve(guardSrc)), 'docxFieldText.js')
const hold = fieldSrc && fs.existsSync(fieldSrc) ? (await import(pathToFileURL(fieldSrc).href)).holdFields : bytes => bytes
const python = process.env.PYTHON || ['python3', 'python', 'py'].find(p => spawnSync(p, ['-c', 'import sys; assert sys.version_info[0] == 3']).status === 0)
if (!python) { console.error('Python 3 not found; set PYTHON'); process.exit(2) }
const compare = fileURLToPath(new URL('./docx-full-text.py', import.meta.url))
const quiet = () => {}

const server = await startServer(), browser = await launchBrowser(await loadPuppeteer())
const rows = []
try {
  let page = await openEditor(browser, { clipboard: false })
  const call = async (action, params = {}) => {
    const { bytes, ...rest } = params
    const answer = await page.evaluate(async (a, p, b64) => {
      if (b64) p.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const r = await window.__loExecutor.executeCommand(a, p)
      if (!r?.bytes) return { ...r }
      const u = new Uint8Array(r.bytes); let s = ''
      for (let i = 0; i < u.length; i += 8192) s += String.fromCharCode(...u.subarray(i, i + 8192))
      return { ...r, bytes: undefined, b64: btoa(s) }
    }, action, rest, bytes && Buffer.from(bytes).toString('base64'))
    if (answer.b64) answer.bytes = new Uint8Array(Buffer.from(answer.b64, 'base64'))
    return answer
  }
  for (const file of files) {
    const name = path.basename(file), saved = path.join(out, name), row = { file: name }
    rows.push(row)
    try {
      const source = new Uint8Array(fs.readFileSync(file))
      const baseline = guard && await guard.readDocxBaseline(source, { log: quiet })
      const opened = await call('load_document', { name, bytes: await hold(source) })
      if (!opened.success) { row.result = 'NOT OPENED'; row.detail = JSON.stringify(opened).slice(0, 200); continue }
      if (edit) { const typed = await call('insert_at_cursor', { text: MARK }); if (!typed.success) row.note = 'edit refused' }
      let exported = await call('export_document', { name })
      if (exported.success && guard) exported = await guard.guardDocxExport(exported, { baseline, log: quiet })
      if (!exported.success) { row.result = 'REFUSED'; row.detail = exported.code; continue }
      fs.writeFileSync(saved, exported.bytes)
      const again = await call('load_document', { name, bytes: await hold(exported.bytes) })
      if (!again.success) { row.result = 'NOT REOPENED'; row.detail = JSON.stringify(again).slice(0, 200); continue }
      const diff = spawnSync(python, [compare, file, saved, '--typed', MARK], { encoding: 'utf8', env: { ...process.env, PYTHONIOENCODING: 'utf-8' } })
      row.result = ['SAME', 'CHANGED'][diff.status] || 'CANNOT COMPARE'
      row.detail = (diff.status ? diff.stdout || diff.stderr : '').trim()
    } catch (error) {
      row.result = 'ENGINE FAILED'; row.detail = String(error?.message || error).slice(0, 200)
      try { await page.close() } catch { /* already gone */ }
      page = await openEditor(browser, { clipboard: false })
    } finally {
      console.log(row.result.padEnd(9), name + (row.note ? ' (' + row.note + ')' : '') + (row.detail ? '\n    ' + row.detail.split('\n').slice(0, 8).map(l => l.slice(0, 200)).join('\n    ') : ''))
    }
  }
} finally {
  fs.writeFileSync(path.join(out, 'results.json'), JSON.stringify(rows, null, 2))
  await browser.close(); server.close()
}
const count = {}
for (const r of rows) count[r.result] = (count[r.result] || 0) + 1
console.log('DONE ' + JSON.stringify({ files: rows.length, ...count }))
process.exit(rows.some(r => !['SAME', 'REFUSED'].includes(r.result)) ? 1 : 0)
