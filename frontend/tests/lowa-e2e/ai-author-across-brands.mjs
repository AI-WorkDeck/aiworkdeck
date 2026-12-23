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
import { fixture } from './_revision-fixture.mjs'
import { authorKind } from '../../src/utils/reviewGrouping.js'

const [mode, ...args] = process.argv.slice(2)
const anchorOf = (found) => (found.locations || found.matches || found.results)[0].anchorId
const USER = '陆知微', OTHER = '王律师'

/** A docx in which a colleague has made n insertions and written m comments, the way a long contract comes in. */
async function longDocument(n, m) {
  const zip = await JSZip.loadAsync(Uint8Array.from(await fixture(false)))
  const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"', by = `w:author="${OTHER}" w:date="2026-10-08T08:00:00Z"`
  const paragraph = (i) => `<w:p><w:r><w:t xml:space="preserve">第${i + 1}条 </w:t></w:r>${i < n ? `<w:ins w:id="${i + 1}" ${by}><w:r><w:t>同事改${i}</w:t></w:r></w:ins>` : ''}`
    + (i < m ? `<w:commentRangeStart w:id="${i}"/><w:r><w:t>批注处</w:t></w:r><w:commentRangeEnd w:id="${i}"/><w:r><w:commentReference w:id="${i}"/></w:r>` : '') + '</w:p>'
  const body = Array.from({ length: Math.max(n, m) + 1 }, (_, i) => paragraph(i)).join('')
  zip.file('word/document.xml', (await zip.file('word/document.xml').async('string')).replace(/<w:body>[\s\S]*?<w:sectPr>/, () => `<w:body>${body}<w:sectPr>`))
  if (m) {
    zip.file('word/comments.xml', `<?xml version="1.0" encoding="UTF-8"?><w:comments ${W}>${Array.from({ length: m }, (_, i) => `<w:comment w:id="${i}" ${by}><w:p><w:r><w:t>意见${i}</w:t></w:r></w:p></w:comment>`).join('')}</w:comments>`)
    const add = async (name, before, text) => zip.file(name, (await zip.file(name).async('string')).replace(before, () => text + before))
    if (!/comments\.xml/.test(await zip.file('[Content_Types].xml').async('string'))) await add('[Content_Types].xml', '</Types>', '<Override PartName="/word/comments.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.comments+xml"/>')
    const rels = 'word/_rels/document.xml.rels', link = '<Relationship Id="rIdComments" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/comments" Target="comments.xml"/>'
    if (!zip.file(rels)) zip.file(rels, `<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${link}</Relationships>`)
    else if (!/comments\.xml/.test(await zip.file(rels).async('string'))) await add(rels, '</Relationships>', link)
  }
  return zip.generateAsync({ type: 'base64' })
}

if (mode.startsWith('--')) {
  const [file, revisions, comments] = args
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
    const load = (bytes, authorName) => page.evaluate((b64, author) => { const s = atob(b64), u = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) u[i] = s.charCodeAt(i); return window.__loExecutor.executeCommand('load_document', { bytes: u, name: 'x.docx', authorName: author }) }, bytes, authorName)
    const out = {}
    if (mode === '--write') {
      await exec('set_track_changes', { on: false }); await exec('replace_selection', { text: '甲方应于三十日内付款。' }); await exec('goto', { type: 'end' }); await exec('set_track_changes', { on: true })
      await exec('load_document', { authorName: OTHER }); await exec('insert_at_cursor', { text: '同事改' })
      await exec('load_document', { authorName: USER }); await exec('insert_at_cursor', { text: '本人改' })
      await exec('insert_at_cursor', { text: 'AI改', __agent: true })
      out.dirtyBefore = await exec('debug_open_dirty')
      fs.writeFileSync(file, await save())
      out.dirtyAfter = await exec('debug_open_dirty')
    } else if (mode === '--write-long') {
      await load(await longDocument(+revisions, +comments), USER)
      const plain = async () => { const t = Date.now(); await save(); return Date.now() - t }
      await plain()
      out.saveBefore = await plain()
      await exec('goto', { type: 'end' })
      if (+comments) out.wrote = await exec('add_comment', { anchor: anchorOf(await exec('find_text_locations', { keyword: `第${+comments + 1}条` })), comment: 'AI批注', __agent: true })
      else out.wrote = await exec('insert_at_cursor', { text: 'AI改', __agent: true })
      let t = Date.now()
      fs.writeFileSync(file, await save()); out.saveWithAiChange = Date.now() - t
      out.saveAfter = await plain()
      if (!out.wrote.success) throw new Error(JSON.stringify(out.wrote))
    } else if (mode === '--read-long') {
      await load(fs.readFileSync(file).toString('base64'), USER)
      const last = await exec('list_revisions', { index: +revisions, limit: 1 })
      out.aiAuthors = (await exec('list_revisions', { limit: 1 })).aiAuthors
      out.last = last.revisions?.[0]
      out.none = (await exec('list_revisions', { index: +revisions + 1, limit: 1 })).revisions?.length || 0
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
const run = (step, dist, file, ...sizes) => {
  const r = spawnSync(process.execPath, ['--no-warnings', fileURLToPath(import.meta.url), step, file, ...sizes.map(String)], { encoding: 'utf8', env: { ...process.env, LOWA_DIST_DIR: dist } })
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
  // The number of changes in the document must not decide whether the AI change is recognised.
  for (const [n, m] of [[200, 0], [201, 0], [900, 0], [0, 520]]) {
    const label = m ? `${m} comments of a colleague, then an AI comment` : `${n} changes of a colleague, then an AI change`, file = path.join(dir, `long-${n}-${m}.docx`)
    const wrote = run('--write-long', otherDist, file, n, m)
    check(`${label}: the file names its AI author`, (await property(file)).includes(otherName), wrote)
    if (n) {
      const r = run('--read-long', ownDist, file, n, m)
      check(`${label}: recognised in the default product`, r.last?.text === 'AI改' && authorKind(r.last.author, USER, r.aiAuthors) === 'ai' && r.none === 0, r)
    }
    console.log(`       save in ms: before ${wrote.saveBefore}, with the AI change ${wrote.saveWithAiChange}, after ${wrote.saveAfter}`)
  }
} finally { fs.rmSync(dir, { recursive: true }) }
process.exit(failed ? 1 : 0)
