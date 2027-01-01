#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Real engine: after a comment is added or answered, the keyboard is back in the page. The engine used to keep it in
// the new comment's own editor for a while (in some views for good): there was no text selection, selecting text threw
// an empty RuntimeException, and letters typed then were lost. Judged with real key presses and on the saved docx,
// in each of the four revision views, for a comment of one line and of several lines (added, answered, edited):
//  - at once after the command there is a text selection and another range can be selected;
//  - letters typed at once are all in the page, right after the commented words, and in no comment;
//  - the comment holds its own text and still covers the same words.
//
// Run: npm run test:lowa-comment-keyboard   (from frontend/; LOWA_DIST_DIR selects another build)
import { createRequire } from 'node:module'
import fs from 'node:fs'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
const AdmZip = createRequire(import.meta.url)('adm-zip')

const DEBUG = String.raw`
  debug_text_selection() { return { success: true, there: ctrl.getSelection() !== null }; },
`
function patchServed(u, c) {
  if (u === '/office_thread.js') return Buffer.from(c.toString('utf8').replace('const EXEC = {', 'const EXEC = {\n' + DEBUG), 'utf8')
  if (/^\/assets\/editor-.*\.js$/.test(u)) return Buffer.from(c.toString('utf8').replace(/(['"])get_hyperlink_at_cursor\1/, '$&,"debug_text_selection"'), 'utf8')
  return c
}

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
let failures = 0
const check = (label, ok, detail) => { console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (ok ? '' : '  — ' + JSON.stringify(detail))); if (!ok) failures++ }
const FIXTURE = Array.from(fs.readFileSync(new URL('./fixtures/tracked-1000.docx', import.meta.url)))
const WORDS = 4

let page
const raw = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
const ok = async (a, p) => { const r = await raw(a, p); if (!r || r.success === false) throw new Error(a + ' ' + JSON.stringify(r).slice(0, 300)); return r }
const selectWords = async (index) => {
  await ok('select_paragraph', { index }); await ok('collapse_selection', { to: 'start' })
  for (let i = 0; i < WORDS; i++) await ok('move_cursor', { dir: 'right', extend: true })
  return (await ok('get_selection')).text
}
const plain = (xml) => [...xml.matchAll(/<w:t(?: [^>]*)?>([^<]*)<\/w:t>/g)].map((m) => m[1]).join('')
const saved = async () => {
  const zip = new AdmZip(Buffer.from(Object.values((await ok('export_document', { name: 'c.docx' })).bytes)))
  const doc = zip.readAsText('word/document.xml')
  return {
    text: plain(doc),
    comments: [...zip.readAsText('word/comments.xml').matchAll(/<w:comment [^>]*w:id="(\d+)"[\s\S]*?<\/w:comment>/g)].map((m) => {
      const s = doc.indexOf(`<w:commentRangeStart w:id="${m[1]}"/>`), e = doc.indexOf(`<w:commentRangeEnd w:id="${m[1]}"/>`)
      return { text: plain(m[0]), covers: s >= 0 && e > s ? plain(doc.slice(s, e)) : null }
    }),
  }
}

for (const view of ['all', 'final', 'margin', 'balloons']) {
  for (const way of ['add', 'reply', 'add lines', 'reply lines', 'edit lines']) {
    const [kind, lines] = way.split(' ')
    const name = `${way}, ${view}: `, note1 = lines ? 'First\nnote' : 'First note', note2 = lines ? 'Second\nnote' : 'Second note'
    const flat = (t) => t.replace(/\n/g, '') // `plain` joins the paragraphs of a comment
    if (page) await page.close()
    page = await openEditor(browser, { clipboard: false })
    const open = async () => {
      await ok('load_document', { name: 't.docx', bytes: FIXTURE })
      await ok('set_track_changes', { on: true })
      await ok('set_revision_view', { mode: view })
    }
    const act = async (index, text) => {
      const words = await selectWords(index)
      await ok('add_comment_at_selection', { comment: kind === 'add' ? text : 'Parent ' + index })
      if (kind === 'reply') {
        await sleep(800)
        const parent = (await ok('list_comments')).comments.find((c) => c.content === 'Parent ' + index)
        await ok('reply_comment', { id: parent.id, text, asUser: true })
      }
      if (kind === 'edit') {
        await sleep(800)
        const own = (await ok('list_comments')).comments.find((c) => c.content === 'Parent ' + index)
        await ok('update_comment', { id: own.id, content: text })
      }
      return words
    }
    // selecting: the very next command
    try {
      await open()
      await act(1, note1)
      check(name + 'there is a text selection at once', (await ok('debug_text_selection')).there, 'the keyboard is in the comment')
      const next = await selectWords(3).catch((e) => String(e))
      check(name + 'another range can be selected at once', next.length === WORDS, next)
    } catch (e) { check(name + 'selecting ran to its end', false, String(e.message)) }
    // typing: real keys at a typist's pace
    try {
      await open()
      const words = await selectWords(1), before = (await saved()).text
      await act(1, note2)
      await page.focus('[data-lo-ime]')
      for (const k of 'xyz') { await page.keyboard.press(k); await sleep(60) }
      await sleep(800)
      const now = await saved(), at = now.text.indexOf('xyz')
      check(name + 'letters typed at once are in the page', at >= 0 && now.text.replace('xyz', '') === before, { at })
      check(name + 'and in no comment', !now.comments.some((c) => /[xyz]/.test(c.text)), now.comments.filter((c) => /[xyz]/.test(c.text)))
      const note = now.comments.find((c) => c.text === (kind === 'reply' ? 'Parent 1' : flat(note2)))
      check(name + 'the comment keeps its text and its words', note && note.covers === words, { note, words })
      check(name + 'the reply is saved', kind !== 'reply' || now.comments.some((c) => c.text.endsWith(flat(note2))))
      check(name + 'the letters follow in the same paragraph', at > now.text.indexOf(words) && at < now.text.indexOf(words) + 120, { at, words: now.text.indexOf(words) })
    } catch (e) { check(name + 'typing ran to its end', false, String(e.message)) }
  }
}
await browser.close(); server.close()
console.log(failures ? `FAIL ${failures}` : 'ALL PASS')
process.exit(failures ? 1 : 0)
