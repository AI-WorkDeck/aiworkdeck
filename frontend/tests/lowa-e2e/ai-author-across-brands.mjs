// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// AI changes stay AI changes when a document moves between two brands. Real engine, two built editors.
//
//   LOWA_ENGINE_DIR=... node tests/lowa-e2e/ai-author-across-brands.mjs <dist of the default brand> <dist of another brand> <its AI name>
//
// Each round runs in its own process, because _boot.mjs serves one dist folder.
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import JSZip from 'jszip'
import { authorKind } from '../../src/utils/reviewGrouping.js'

const [mode, ...args] = process.argv.slice(2)
const USER = '陆知微', OTHER = '王律师'

if (mode === '--write' || mode === '--read') {
  const [file] = args
  const { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } = await import('./_boot.mjs')
  preflight()
  const server = await startServer({}), browser = await launchBrowser(await loadPuppeteer())
  try {
    const page = await openEditor(browser, { clipboard: false })
    const exec = (a, p) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2 || {}), a, p)
    const save = async () => Buffer.from(await page.evaluate(async () => {
      const r = await window.__loExecutor.executeCommand('export_document', { name: 'x.docx' })
      let s = ''; const b = new Uint8Array(r.bytes); for (let i = 0; i < b.length; i += 8192) s += String.fromCharCode(...b.subarray(i, i + 8192)); return btoa(s)
    }), 'base64')
    const out = {}
    if (mode === '--write') {
      await exec('set_track_changes', { on: false }); await exec('replace_selection', { text: '甲方应于三十日内付款。' }); await exec('goto', { type: 'end' }); await exec('set_track_changes', { on: true })
      await exec('load_document', { authorName: OTHER }); await exec('insert_at_cursor', { text: '同事改' })
      await exec('load_document', { authorName: USER }); await exec('insert_at_cursor', { text: '本人改' })
      await exec('insert_at_cursor', { text: 'AI改', __agent: true })
      out.dirtyBefore = await exec('debug_open_dirty')
      fs.writeFileSync(file, await save())
      out.dirtyAfter = await exec('debug_open_dirty')
    } else {
      const bytes = fs.readFileSync(file).toString('base64')
      await page.evaluate((b64, authorName) => { const s = atob(b64), u = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) u[i] = s.charCodeAt(i); return window.__loExecutor.executeCommand('load_document', { bytes: u, name: 'x.docx', authorName }) }, bytes, USER)
      const list = await exec('list_revisions', { limit: 50 })
      out.aiAuthors = list.aiAuthors
      out.revisions = list.revisions.map((r) => ({ author: r.author, text: r.text }))
      out.comments = (await exec('list_comments', {})).aiAuthors
      const ai = list.revisions.find((r) => r.text === 'AI改')
      out.reject = await exec('resolve_revision', { index: ai.index, action: 'reject' })
      out.afterReject = (await exec('list_revisions', { limit: 50 })).revisions.map((r) => r.text)
      out.undo = await exec('undo')
      const again = await exec('list_revisions', { limit: 50 })
      out.afterUndo = again.revisions.map((r) => ({ author: r.author, text: r.text }))
      out.accept = await exec('resolve_revision', { index: again.revisions.find((r) => r.text === 'AI改').index, action: 'accept' })
      out.afterAccept = (await exec('list_revisions', { limit: 50 })).revisions.map((r) => r.text)
      fs.writeFileSync(file, await save())
    }
    console.log('RESULT ' + JSON.stringify(out))
  } finally { await browser.close(); server.close() }
  process.exit(0)
}

const [ownDist, otherDist, otherName] = [mode, ...args]
const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brands-'))
const run = (step, dist, file) => {
  const r = spawnSync(process.execPath, ['--no-warnings', fileURLToPath(import.meta.url), step, file], { encoding: 'utf8', env: { ...process.env, LOWA_DIST_DIR: dist } })
  const line = r.stdout.split('\n').find((l) => l.startsWith('RESULT '))
  if (!line) throw new Error(r.stdout + r.stderr)
  return JSON.parse(line.slice(7))
}
let failed = 0
const check = (label, ok, detail) => { if (!ok) failed++; console.log(`  ${ok ? 'PASS' : 'FAIL'} ${label}${ok ? '' : '  [' + JSON.stringify(detail) + ']'}`) }
const property = async (file) => (await (await JSZip.loadAsync(fs.readFileSync(file))).file('docProps/custom.xml')?.async('string')) || ''
try {
  for (const [from, to, name, label] of [[ownDist, otherDist, 'AI WorkDeck', 'default -> other'], [otherDist, ownDist, otherName, 'other -> default']]) {
    const file = path.join(dir, `${label.replace(/\W+/g, '')}.docx`)
    const wrote = run('--write', from, file)
    check(`${label}: saving does not change whether the document counts as edited`, JSON.stringify(wrote.dirtyBefore) === JSON.stringify(wrote.dirtyAfter), wrote)
    const xml = await property(file)
    if (from === ownDist) check(`${label}: our own files get no new property`, !xml.includes('awd_ai_author'), xml)
    else check(`${label}: the file names its AI author`, xml.includes('awd_ai_author') && xml.includes(otherName), xml)
    const r = run('--read', to, file)
    const kinds = Object.fromEntries(r.revisions.map((x) => [x.text, authorKind(x.author, USER, r.aiAuthors)]))
    check(`${label}: AI, own and other changes are told apart`, kinds['AI改'] === 'ai' && kinds['本人改'] === 'me' && kinds['同事改'] === 'other', { kinds, r })
    check(`${label}: the change keeps its author`, r.revisions.find((x) => x.text === 'AI改')?.author === name, r.revisions)
    check(`${label}: reject removes only the AI change`, !r.afterReject.includes('AI改') && r.afterReject.length === 2, r)
    check(`${label}: undo brings it back as an AI change`, r.afterUndo.some((x) => x.text === 'AI改' && x.author === name), r.afterUndo)
    check(`${label}: accept settles it`, !r.afterAccept.includes('AI改') && r.afterAccept.length === 2, r.afterAccept)
    if (to === ownDist) check(`${label}: the other name survives being saved by the default product`, (await property(file)).includes(otherName), await property(file))
  }
} finally { fs.rmSync(dir, { recursive: true }) }
process.exit(failed ? 1 : 0)
