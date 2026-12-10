// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#2180: Backspace / Delete next to the invisible end anchor of a comment range must not
// delete the anchor. Before the fix one key press there silently deleted the whole comment (track
// changes off) or stripped its range (track changes on; docx lost commentRangeStart/End).
// Word's behaviour: the key deletes the visible character, the comment keeps its (shrunk) range.
//
// Real engine, user path only: the document is typed, the comment added on a Shift+Right selection,
// keys go through the same executor actions as the keyboard overlay, plus real keystrokes into the overlay. Every case checks the saved
// docx: commentRangeStart = commentRangeEnd = commentReference = comments.xml entries = 1.
// COMMENT_ANCHOR_WORKER=<path> serves another worker (for example master's, to see it red).
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { fileURLToPath } from 'node:url'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const workerPath = process.env.COMMENT_ANCHOR_WORKER || fileURLToPath(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url))
preflight()
const server = await startServer({ patchServed(url, b) { return url === '/office_thread.js' ? fs.readFileSync(workerPath) : b } })
const browser = await launchBrowser(await loadPuppeteer())

const P1 = 'Hello commented world.'
const toEnd = [['select_paragraph', { index: 1 }], ['collapse_selection', { to: 'end' }]]
const times = (n, step) => Array(n).fill(step)
// [name, steps, expected paragraph 1 text per view kind, expected comment anchor text per view kind]
// view kinds: 'shown' = what is left in the model (All view, or untracked), 'final' = Final view text.
const CASES = [
  ['Backspace at the end of a commented paragraph', [...toEnd, ['delete_backward']],
    { untracked: 'Hello commented world', tracked: P1 }, { untracked: 'commented world', tracked: P1.slice(6) }],
  ['Backspace x3 there', [...toEnd, ...times(3, ['delete_backward'])],
    { untracked: 'Hello commented wor', tracked: P1 }, { untracked: 'commented wor', tracked: P1.slice(6) }],
  ['Delete with the caret just before the anchor', [...toEnd, ['move_cursor', { dir: 'left' }], ['delete_forward']],
    { untracked: P1 + 'Third.', tracked: P1 }, { untracked: P1.slice(6), tracked: P1.slice(6) }],
  ['Backspace right after a range that ends mid-paragraph', [...toEnd, ['insert_at_cursor', { text: ' Tail' }], ...times(5, ['move_cursor', { dir: 'left' }]), ['delete_backward']],
    { untracked: 'Hello commented world Tail', tracked: P1 + ' Tail' }, { untracked: 'commented world', tracked: P1.slice(6) }],
  ['Undo after that Backspace', [...toEnd, ['delete_backward'], ['undo']],
    { untracked: P1, tracked: P1 }, { untracked: P1.slice(6), tracked: P1.slice(6) }],
  // Real keystrokes through the keyboard overlay (the path a user's keys take), human pace.
  ['real keys: Backspace x3 at the end of the paragraph', [...toEnd, ...times(3, ['key', 'Backspace'])],
    { untracked: 'Hello commented wor', tracked: P1 }, { untracked: 'commented wor', tracked: P1.slice(6) }],
  ['real keys: Delete with the caret just before the anchor', [...toEnd, ['key', 'ArrowLeft'], ['key', 'Delete']],
    { untracked: P1 + 'Third.', tracked: P1 }, { untracked: P1.slice(6), tracked: P1.slice(6) }],
]
const MODES = [
  { name: 'All view, track changes off', view: 'all', track: false },
  { name: 'All view, track changes on', view: 'all', track: true },
  { name: 'Final view, track changes on', view: 'final', track: true },
]

let failed = 0
const check = (label, cond, detail) => { console.log((cond ? 'PASS ' : 'FAIL ') + label + (cond ? '' : '  ' + JSON.stringify(detail))); if (!cond) failed++ }
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.ok(r && r.success !== false, a + ' ' + JSON.stringify(r)); return r }
  const exportBytes = () => page.evaluate(async () => { const r = await window.__loExecutor.executeCommand('export_document', { name: 'c.docx' }); return r && r.bytes ? Array.from(r.bytes) : [] })

  // Base document: three plain (untracked) paragraphs, a comment on "commented world." in the second.
  await ok('set_track_changes', { on: false })
  await ok('goto', { type: 'start' })
  for (const [i, t] of ['First paragraph.', P1, 'Third.'].entries()) { await ok('insert_at_cursor', { text: t }); if (i < 2) await ok('insert_paragraph') }
  await ok('select_paragraph', { index: 1 }); await ok('collapse_selection', { to: 'start' })
  for (let i = 0; i < 6; i++) await ok('move_cursor', { dir: 'right' })
  for (let i = 0; i < P1.length - 6; i++) await ok('move_cursor', { dir: 'right', extend: true })
  assert.equal((await ok('get_selection')).text, P1.slice(6))
  await ok('add_comment_at_selection', { comment: 'Check the amount.' })
  const base = await exportBytes()

  const docxCounts = async (bytes) => {
    const zip = await JSZip.loadAsync(Uint8Array.from(bytes))
    const d = await zip.file('word/document.xml').async('string')
    const c = (await zip.file('word/comments.xml')?.async('string')) || ''
    const n = (re) => (d.match(re) || []).length
    return { rangeStart: n(/<w:commentRangeStart\b/g), rangeEnd: n(/<w:commentRangeEnd\b/g), reference: n(/<w:commentReference\b/g), comments: (c.match(/<w:comment\b/g) || []).length }
  }
  check('base document: one comment with its range', JSON.stringify(await docxCounts(base)) === JSON.stringify({ rangeStart: 1, rangeEnd: 1, reference: 1, comments: 1 }), await docxCounts(base))

  for (const mode of MODES) {
    for (const [name, steps, text, anchor] of CASES) {
      await ok('load_document', { name: 'c.docx', bytes: base })
      await ok('set_track_changes', { on: mode.track })
      await ok('set_revision_view', { mode: mode.view })
      for (const [a, p] of steps) {
        if (a !== 'key') { await ok(a, p); continue }
        await page.focus('[data-lo-ime]')
        await page.keyboard.press(p)
        await new Promise((r) => setTimeout(r, 400)) // the overlay hands the key to the engine
      }
      await ok('get_doc_kind') // office thread is serial: every key above has run
      const kind = mode.track && mode.view === 'all' ? 'tracked' : 'untracked' // Final view shows the text as after the edit
      const label = `${mode.name}: ${name}`
      const para = (await ok('get_paragraph', { index: 1 })).text
      check(label + ': text', para === text[kind], { para, want: text[kind] })
      const lc = await ok('list_comments')
      check(label + ': comment kept with its text range', lc.count === 1 && lc.comments[0].content === 'Check the amount.' && lc.comments[0].anchorText === anchor[kind], lc.comments)
      const counts = await docxCounts(await exportBytes())
      check(label + ': saved docx keeps the range', counts.rangeStart === 1 && counts.rangeEnd === 1 && counts.reference === 1 && counts.comments === 1, counts)
    }
  }

  // RC 0.94.1 send-back (Q, row 2): the real review document (another author's tracked delete + insert in the
  // same paragraph, 80+ revisions). After a comment on 定型, a click right after 型 can leave the view cursor as an
  // invisible selection of just the comment's end anchor; the key then deleted that selection (= the anchor).
  // Both ways into that state: the user's click, and the same selection made by the API (no mouse geometry).
  const QA_DOC = Array.from(fs.readFileSync(fileURLToPath(new URL('./fixtures/review-tracked-comment.docx', import.meta.url))))
  const toScreen = (c) => page.evaluate((c2) => { const r = document.querySelector('#qtcanvas').getBoundingClientRect(), s = r.width / c2.frameWidth
    return { x: r.left + c2.x * s, y: r.top + Math.max(0, r.height - c2.frameHeight * s) + (c2.y + c2.height / 2) * s } }, c)
  const caretText = async () => { const c = await exec('get_cursor_context', { radius: 2 }); return c && c.success !== false ? c.before + '|' + c.after : '' }
  const caretAfterXing = async () => {
    const at = (await ok('get_paragraph', { index: 2 })).text.indexOf('定型')
    await ok('select_paragraph', { index: 2 }); await ok('collapse_selection', { to: 'start' })
    for (let i = 0; i < at + 2; i++) await ok('move_cursor', { dir: 'right' })
    return at
  }
  const commentOnDingXing = async (mode) => {
    await ok('load_document', { name: 'review.docx', bytes: QA_DOC })
    await new Promise((r) => setTimeout(r, 1000))
    await ok('set_track_changes', { on: mode.track }); await ok('set_revision_view', { mode: mode.view })
    const at = await caretAfterXing()
    const before = await toScreen((await ok('get_cursor_rect')).nativeCaret)
    await ok('select_paragraph', { index: 2 }); await ok('collapse_selection', { to: 'start' })
    for (let i = 0; i < at; i++) await ok('move_cursor', { dir: 'right' })
    for (let i = 0; i < 2; i++) await ok('move_cursor', { dir: 'right', extend: true })
    await ok('add_comment_at_selection', { comment: 'QA RC 批注 2204' })
    await new Promise((r) => setTimeout(r, 500))
    // The new comment has the keyboard; one click into the page text hands it back to the body (the comment
    // margin moved the page, so this lands somewhere in the text, not at 型).
    await page.mouse.click(before.x, before.y + 24)
    await new Promise((r) => setTimeout(r, 400))
  }
  // [key, text edit when the deletion is visible, anchor text when it is]. Tracked All view: text and anchor unchanged.
  const QA_KEYS = [['Backspace', ['定型号', '定号'], '定'], ['Delete', ['型号的', '型的'], '定型']]
  for (const mode of MODES) {
    for (const [key, text, anchor] of QA_KEYS) {
      for (const via of ['click', 'api']) {
        const label = `review document, ${mode.name}: ${via === 'click' ? 'click after 型' : 'anchor-only selection'} + ${key}`
        await commentOnDingXing(mode)
        if (via === 'click') {
          // Read where the caret after 型 is drawn now, then click exactly there.
          await caretAfterXing()
          const p = await toScreen((await ok('get_cursor_rect')).nativeCaret)
          let placed = false
          for (const dy of [0, 24, 16, 32, 8, -8, 40]) {
            await ok('goto', { type: 'start' }); await page.mouse.click(p.x, p.y + dy); await new Promise((r) => setTimeout(r, 300))
            if (/型\|号/.test(await caretText())) { placed = true; break }
          }
          check(label + ': click put the caret after 型', placed, await caretText())
          if (!placed) continue
        } else {
          // The anchor sits right after 型: select just it (an empty-looking selection, as the click leaves it).
          await caretAfterXing()
          const sel = await ok('move_cursor', { dir: 'right', extend: true })
          check(label + ': selection holds only the anchor', (await ok('get_selection')).text === '', sel)
        }
        const base = (await ok('get_paragraph', { index: 2 })).text
        await page.focus('[data-lo-ime]')
        await page.keyboard.press(key)
        await new Promise((r) => setTimeout(r, 400))
        await ok('get_doc_kind')
        const shown = mode.track && mode.view === 'all' // the deletion stays visible as a tracked change
        const want = shown ? base : base.replace(text[0], text[1])
        const para = (await ok('get_paragraph', { index: 2 })).text
        check(label + ': text', para === want, { para, want })
        const lc = await ok('list_comments')
        check(label + ': comment kept with its text range', lc.count === 1 && lc.comments[0].anchorText === (shown ? '定型' : anchor), lc.comments)
        const counts = await docxCounts(await exportBytes())
        check(label + ': saved docx keeps the range', counts.rangeStart === 1 && counts.rangeEnd === 1 && counts.reference === 1 && counts.comments === 1, counts)
      }
    }
  }
} finally { await browser.close(); server.close() }
console.log(failed ? `${failed} FAILED` : 'all passed')
process.exit(failed ? 1 : 0)
