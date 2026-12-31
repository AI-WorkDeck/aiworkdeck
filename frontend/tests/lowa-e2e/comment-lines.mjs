#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Real engine, judged on the saved docx: a comment written in several lines is saved as that many paragraphs and is
// still in lines after reopening. It used to be saved as one paragraph with the line breaks dropped. All four ways to
// write one are run: the toolbar, a reply, the AI, and editing an existing comment; plain and tracked documents.
//  - five saves in a row write the same comments; author, date, replied-to comment and covered words stay;
//  - every comment the test did not touch is written exactly as before, and a one-line comment as one plain paragraph;
//  - one undo takes the new comment away, one redo brings it back with its lines.
//
// Run: npm run test:lowa-comment-lines   (from frontend/; LOWA_DIST_DIR selects another build). OUT=<dir> keeps the files.
import { createRequire } from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
const AdmZip = createRequire(import.meta.url)('adm-zip')

preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail) => { console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (ok ? '' : '  — ' + JSON.stringify(detail)?.slice(0, 700))); if (!ok) failures++ }
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)
const FIXTURE = Array.from(fs.readFileSync(new URL('./fixtures/tracked-1000.docx', import.meta.url)))
const LINES = ['First line', '', '第三行 <a> & b'], TEXT = LINES.join('\n')

let page, aiName
const raw = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
const ok = async (a, p) => { const r = await raw(a, p); if (!r || r.success === false) throw new Error(a + ' ' + JSON.stringify(r).slice(0, 300)); return r }
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const plain = (x) => [...x.matchAll(/<w:t(?: [^>]*)?>([^<]*)<\/w:t>/g)].map((m) => m[1]).join('').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&')
const paragraphs = (x) => [...x.matchAll(/<w:p(?: [^>]*)?(?:\/>|>[\s\S]*?<\/w:p>)/g)].map((m) => m[0])
const read = (bytes) => {
  const zip = new AdmZip(Buffer.from(bytes)), doc = zip.readAsText('word/document.xml'), ext = zip.readAsText('word/commentsExtended.xml') || ''
  const list = [...zip.readAsText('word/comments.xml').matchAll(/<w:comment (?:[^>]*)>[\s\S]*?<\/w:comment>/g)].map(([xml]) => {
    const at = (n) => xml.match(new RegExp(`^<w:comment [^>]*w:${n}="([^"]*)"`))?.[1], id = at('id'), ps = paragraphs(xml)
    const s = doc.indexOf(`<w:commentRangeStart w:id="${id}"/>`), e = doc.indexOf(`<w:commentRangeEnd w:id="${id}"/>`)
    return { xml, author: at('author'), date: at('date'), lines: ps.map(plain), paraIds: ps.map((p) => p.match(/w14:paraId="([^"]+)"/)?.[1]), covers: s >= 0 && e > s ? plain(doc.slice(s, e)) : null }
  })
  for (const c of list) {
    const parent = c.paraIds.map((p) => p && ext.match(new RegExp(`<w15:commentEx [^>]*w15:paraId="${p}"[^>]*`))?.[0].match(/paraIdParent="([^"]+)"/)?.[1]).find(Boolean)
    c.parent = parent ? list.find((x) => x.paraIds.includes(parent))?.lines.join('\n') : null
  }
  return list
}
const save = async () => Object.values((await ok('export_document', { name: 'c.docx' })).bytes)
const facts = (c) => c && { author: c.author, date: c.date, lines: c.lines, covers: c.covers, parent: c.parent }
// Ids are handed out anew by every save, so they are left out when comments are compared.
const written = (c) => c.xml.replace(/ w:id="\d+"/, '').replace(/ w14:paraId="[^"]+"/g, '')
const selectWords = async (index) => {
  await ok('select_paragraph', { index }); await ok('collapse_selection', { to: 'start' })
  for (let i = 0; i < 4; i++) await ok('move_cursor', { dir: 'right', extend: true })
}
const listed = async (text) => (await ok('list_comments')).comments.filter((c) => c.content.endsWith(text))
const WAYS = {
  toolbar: async (text) => { await selectWords(3); await ok('add_comment_at_selection', { comment: text }) },
  reply: async (text) => { const [c] = await listed('Parent'); await ok('reply_comment', { id: c.id, text, asUser: true }) },
  AI: async (text) => {
    const r = await ok('find_text_locations', { keyword: '违约责任' }), hit = (r.locations || r.matches || r.results)[0]
    aiName = (await ok('add_comment', { anchor: hit.anchorId || hit.anchor, comment: text, __agent: true })).author
  },
  edit: async (text) => { const [c] = await listed('Parent'); await ok('update_comment', { id: c.id, content: text, expectedContent: c.content }) },
}
const only = process.env.WAYS?.split(',')
for (const tracked of [false, true]) for (const [way, write] of Object.entries(WAYS)) {
  if (only && !only.includes(way)) continue
  const name = `${way}, ${tracked ? 'tracked' : 'not tracked'}: `
  try {
    if (page) await page.close()
    page = await openEditor(browser, { clipboard: false })
    const open = async () => {
      await ok('load_document', { name: 't.docx', bytes: FIXTURE, authorName: 'Tester' }); await ok('set_track_changes', { on: tracked })
      await selectWords(1); await ok('add_comment_at_selection', { comment: 'Parent' }); await sleep(600)
      return read(await save())
    }
    const others = (list, text) => list.filter((c) => !c.lines.join('\n').endsWith(text) && !(way === 'edit' && c.lines.join('\n') === 'Parent')).map((c) => [written(c), c.parent])
    const mine = (list, text) => list.filter((c) => c.lines.join('\n').endsWith(text))

    const before = await open()
    await write(TEXT)
    const bytes = await save(), first = read(bytes), [note, ...more] = mine(first, TEXT)
    if (process.env.OUT) fs.writeFileSync(path.join(process.env.OUT, `${way}-${tracked}.docx`), Buffer.from(bytes))
    check(name + 'saved as one comment in the lines typed', note && !more.length && note.lines.length === LINES.length, first.map((c) => c.lines).slice(-3))
    check(name + 'author, date and covered words are there', note && note.author === (way === 'AI' ? aiName : 'Tester') && note.date && note.covers, note)
    check(name + 'the other comments are written as before', same(others(first, TEXT), others(before, TEXT)), [others(first, TEXT).length, others(before, TEXT).length])
    const shown = await listed(TEXT)
    check(name + 'the lines are listed', shown.length === 1, shown)
    let steady = true
    for (let i = 0; i < 4; i++) steady = steady && same(read(await save()).map((c) => [written(c), c.parent]), first.map((c) => [written(c), c.parent]))
    check(name + 'four more saves write the same', steady)
    await ok('load_document', { name: 'again.docx', bytes: Array.from(bytes) })
    check(name + 'reopened: still in lines', (await listed(TEXT)).length === 1, (await ok('list_comments')).comments.map((c) => c.content).slice(-3))
    check(name + 'reopened and saved: the same comments', same(read(await save()).map(facts), first.map(facts)))

    // A one-line comment sets the measure: how it is written, what it answers, how many undo steps it takes.
    const all = async () => (await ok('list_comments')).comments.map((c) => c.content), steps = {}
    for (const text of ['One line', TEXT]) {
      await open(); const start = await all()
      await write(text)
      const [n] = mine(read(await save()), text)
      if (text === 'One line') check(name + 'a one-line comment is one plain paragraph', n && n.lines.length === 1 && !/<w:pPr>|<w:rPr>/.test(n.xml), n?.xml)
      else check(name + 'it answers the same comment as a one-line one', n && n.parent === steps.parent, [n?.parent, steps.parent])
      let undone = 0
      while (undone < 4 && !same(await all(), start)) { await ok('undo'); undone++ }
      if (text === 'One line') { steps.parent = n?.parent; steps.count = undone; continue }
      check(name + 'undo takes as many steps as for one line', undone === steps.count && same(await all(), start), { undone, steps })
      for (let i = 0; i < undone; i++) await ok('redo')
      const [back] = mine(read(await save()), TEXT)
      check(name + 'redo brings the lines back', back && back.lines.length === LINES.length, back?.lines || (await all()).slice(-3))
    }
  } catch (e) { check(name + 'ran to its end', false, String(e.message)); page = null }
}
await browser.close(); server.close()
console.log(failures ? `FAIL ${failures}` : 'ALL PASS')
process.exit(failures ? 1 : 0)
