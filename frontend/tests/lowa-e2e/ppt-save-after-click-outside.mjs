// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// PPT text typed in a text box must reach the saved file after the user clicks outside the box (0.98.0 Windows
// walk 12-26, faults A/B/C; Mac walk 12-25 with typing during an autosave). The host is emulated the way
// LibreOfficeEditor keeps its books: a save (export_document with saveSnapshotId) clears dirty, a 'modified' from the
// worker after that snapshot sets it, Cmd+S and closing the tab export only when dirty. "disk" is the last saved
// bytes; the text is read from ppt/slides/slide1.xml of those bytes, not from any UI flag.
// The toolbar reads get_ui_state({scope:'selection'}) after every keystroke, as the real toolbar does.
// Worker under test: PPT_SAVE_WORKER=<office_thread.js> (default: this tree's source), served in place of dist's.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import zlib from 'node:zlib'
import { preflight, startServer, launchBrowser, loadPuppeteer, openEditor, here } from './_boot.mjs'
import { exportHasLatestInput } from '../../src/utils/savedInputCheck.js'
const TEMPLATE = path.resolve(here, '../../../backend/src/main/resources/new-document/blank-16x9.pptx')
const WORKER = process.env.PPT_SAVE_WORKER || path.resolve(here, '../../src/zetaoffice/public/office_thread.js')
preflight([['blank-16x9.pptx', TEMPLATE], ['office_thread.js', WORKER]])
const ONLY = process.env.PPT_SAVE_CASES ? new Set(process.env.PPT_SAVE_CASES.split(',')) : null
const ROUNDS = Number(process.env.PPT_SAVE_ROUNDS || 2)

const DEBUG = 'debug_save_books() { return { success: true, posts: MOD_POSTS, snapPosts: SNAP_POSTS }; },'
// Every 'modified' the worker actually sends (all paths: modify listener, end of a batch, reportImpressChange), and how
// many had been sent when the last save snapshot went out: the host's dirty flag is "a modified after the snapshot".
function patchWorker(src) {
  const anchors = ['function post(cmd, data) {', 'const EXEC = {']
  for (const a of anchors) assert.ok(src.includes(a), 'worker anchor missing: ' + a)
  return 'let MOD_POSTS = 0, SNAP_POSTS = 0;\n' + src
    .replace(anchors[0], anchors[0] + "\n  if (cmd === 'modified') MOD_POSTS++;\n  if (cmd === 'save-snapshot') SNAP_POSTS = MOD_POSTS;")
    .replace(anchors[1], anchors[1] + '\n' + DEBUG)
}
const server = await startServer({ patchServed(url, bytes) {
  if (url === '/office_thread.js') return Buffer.from(patchWorker(fs.readFileSync(WORKER, 'utf8')))
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_save_books"'))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
const pause = ms => new Promise(r => setTimeout(r, ms))

// The visible text of a slide in a pptx: every <a:t> of ppt/slides/slideN.xml, joined.
function slideText(bytes, n = 1) {
  const b = Buffer.from(bytes)
  let eocd = b.length - 22
  while (eocd >= 0 && b.readUInt32LE(eocd) !== 0x06054b50) eocd--
  assert.ok(eocd >= 0, 'not a zip')
  let p = b.readUInt32LE(eocd + 16)
  const want = 'ppt/slides/slide' + n + '.xml'
  for (let i = 0, count = b.readUInt16LE(eocd + 10); i < count; i++) {
    const method = b.readUInt16LE(p + 10), csize = b.readUInt32LE(p + 20)
    const nlen = b.readUInt16LE(p + 28), xlen = b.readUInt16LE(p + 30), clen = b.readUInt16LE(p + 32), local = b.readUInt32LE(p + 42)
    const name = b.toString('utf8', p + 46, p + 46 + nlen)
    if (name === want) {
      const start = local + 30 + b.readUInt16LE(local + 26) + b.readUInt16LE(local + 28)
      const raw = b.subarray(start, start + csize)
      const xml = (method === 0 ? raw : zlib.inflateRawSync(raw)).toString('utf8')
      return [...xml.matchAll(/<a:t>([^<]*)<\/a:t>/g)].map(m => m[1]).join('')
    }
    p += 46 + nlen + xlen + clen
  }
  throw Error(want + ' not in the file')
}

try {
  const page = await openEditor(browser, { viewport: { width: 1280, height: 900 } })
  const exec = async (a, p = {}) => { const r = await page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p); assert.equal(r.success, true, a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  const cdp = await page.createCDPSession()
  // positions in the 16:9 template at this viewport (slide spans y 97..788)
  const TITLE = [630, 385], GREY = [400, 845], BLANK = [300, 200]
  let snapId = 0, disk = null
  const books = () => exec('debug_save_books')
  const dirty = async () => { const b = await books(); return b.posts > b.snapPosts }
  const exportStart = () => page.evaluate(id => window.__loExecutor.executeCommand('export_document', { name: 'New presentation.pptx', saveSnapshotId: id })
    .then(r => { if (!r.success) throw Error(JSON.stringify(r)); return { bytes: Array.from(r.bytes), verify: r.verify || null } }), ++snapId)
  // the host's check of each save (LibreOfficeEditor.saveDocument, savedInputCheck.js): a healthy save must read the text
  // typed last back positively; "could not confirm" (null) counts as a failure too. Pending (text still being edited)
  // keeps the document dirty in the host and is counted, not checked.
  let verified = 0, pendingSaves = 0
  const save = async () => {
    const r = await exportStart(); disk = r.bytes
    if (r.verify && r.verify.pending) pendingSaves++
    else if (r.verify) {
      verified++
      const has = await exportHasLatestInput(new Uint8Array(disk), r.verify)
      if (has !== true) results.push(['save check did not read the latest input back (' + has + '): ' + JSON.stringify(r.verify) + ' disk=' + JSON.stringify(slideText(disk)), false])
    }
    return disk
  }
  // Cmd+S, closing the tab and quitting: LibreOfficeEditor.flushSave asks the engine to settle its input first
  // (get_doc_kind settle; an older worker ignores the flag), then exports only when dirty.
  // final: closing the tab or quitting (closeFile / flushDirtyEditors pass it): a text still being edited is ended first.
  // The host takes "clean" only from an answer that says settled.
  // A dirty editor's Cmd+S exports straight away; a clean one, and every final flush (dirty or not), settles first
  // (LibreOfficeEditor.runFlush, #2657 R1).
  const saveIfDirty = async ({ final = false } = {}) => {
    if (!final && await dirty()) { await save(); return true }
    const r = await exec('get_doc_kind', { settle: true, endTextEdit: final })
    // OLD_WORKER=1: negative control against a worker without the settle answer (its result has no settled flag)
    if (!process.env.OLD_WORKER) assert.equal(r.settled, true, 'the engine answers that it settled')
    if (await dirty()) { await save(); return true } return false
  }
  const closeTab = () => saveIfDirty({ final: true })
  // The toolbar reads the state after every keystroke; with readsOn false no command runs while the user types
  // (both happen: the toolbar refreshes on selection/modified events, which can be throttled away).
  let readsOn = true
  const toolbarRead = () => readsOn ? exec('get_ui_state', { scope: 'selection' }) : null
  const typeAscii = async text => { for (const ch of text) { await page.keyboard.type(ch); await toolbarRead(); await pause(60) } }
  const typeIme = async (pinyin, text) => {
    await cdp.send('Input.imeSetComposition', { text: pinyin, selectionStart: pinyin.length, selectionEnd: pinyin.length }); await pause(400)
    await cdp.send('Input.insertText', { text }); await toolbarRead(); await pause(300); await toolbarRead()
  }
  const click = async ([x, y]) => { await page.mouse.click(x, y); await pause(800) }
  const fresh = async ({ twoSlides = false } = {}) => {
    await exec('load_document', { bytes: Array.from(fs.readFileSync(TEMPLATE)), name: 'New presentation.pptx' })
    await exec('set_chrome', { all: false }); await pause(2000)
    if (twoSlides) { await exec('slide_add_page', {}); await goToSlide(1); await pause(800) }
    disk = null; snapId = 0
    await save() // the file exists on disk before the user types (new presentation)
    await click(TITLE); await toolbarRead()
  }
  // the slide panel's click: office_activate_item (OfficeNavigation)
  const goToSlide = async n => { const nav = await exec('office_get_navigation'); await exec('office_activate_item', { id: n, documentSeq: nav.documentSeq }) }
  const SUBTITLE = [630, 575]
  const onDisk = () => slideText(disk)
  const results = []
  const check = (label, actual, expected) => { label = (readsOn ? '[toolbar reads] ' : '[no reads] ') + label; const ok = actual === expected; results.push([label, ok, actual, expected]); console.log((ok ? 'ok   ' : 'FAIL ') + label + ': disk=' + JSON.stringify(actual) + ' want ' + JSON.stringify(expected)) }

  const cases = {
    // A: type, click outside, Cmd+S; then a second Cmd+S
    'A-grey': async () => {
      await fresh(); await typeAscii('Hello')
      await click(GREY); await saveIfDirty(); check('A grey canvas, Cmd+S', onDisk(), 'Hello')
      await saveIfDirty(); check('A grey canvas, second Cmd+S', onDisk(), 'Hello')
    },
    'A-grey-ime': async () => {
      await fresh(); await typeIme('ceshiban', '测试版')
      await click(GREY); await saveIfDirty(); check('A grey canvas (IME), Cmd+S', onDisk(), '测试版')
      await saveIfDirty(); check('A grey canvas (IME), second Cmd+S', onDisk(), '测试版')
    },
    'A-blank-ascii': async () => {
      await fresh(); await typeAscii('Hello')
      await click(BLANK); await saveIfDirty(); check('A blank slide area (ascii), Cmd+S', onDisk(), 'Hello')
    },
    'A-blank': async () => {
      await fresh(); await typeIme('ceshiban', '测试版')
      await click(BLANK); await saveIfDirty(); check('A blank slide area, Cmd+S', onDisk(), '测试版')
      await saveIfDirty(); check('A blank slide area, second Cmd+S', onDisk(), '测试版')
    },
    // A with an autosave while the caret was still in the box (the host autosaves 1.5 s after the last key)
    'A-autosave': async () => {
      await fresh(); await typeAscii('Hello'); await pause(1500); await saveIfDirty()
      await typeAscii('World'); await click(GREY); await saveIfDirty(); check('A autosave in box, then click outside, Cmd+S', onDisk(), 'HelloWorld')
      await saveIfDirty(); check('A autosave in box, second Cmd+S', onDisk(), 'HelloWorld')
    },
    // B: the text must not wait for the next edit of the box
    'B-lag': async () => {
      await fresh(); await typeIme('ceshiban', '测试版'); await pause(1500); await saveIfDirty()
      await click(BLANK); await pause(1500); await saveIfDirty()
      check('B click outside after an autosave, autosave', onDisk(), '测试版')
    },
    // C: close the tab after typing and clicking outside
    'C-close': async () => {
      await fresh(); await typeAscii('Hello'); await pause(1500); await saveIfDirty()
      await typeAscii('Close'); await click(GREY); await closeTab()
      check('C close tab after click outside', onDisk(), 'HelloClose')
    },
    'C-close-noautosave': async () => {
      await fresh(); await typeAscii('Hello'); await click(BLANK); await closeTab()
      check('C close tab after click outside (no autosave)', onDisk(), 'Hello')
    },
    // Esc ends the edit without moving the selection (the 12-25 workaround was two Esc, then save)
    'E-esc': async () => {
      await fresh(); await typeAscii('Hello'); await pause(1500); await saveIfDirty()
      await typeAscii('Esc'); await page.keyboard.press('Escape'); await pause(300); await page.keyboard.press('Escape'); await pause(800); await saveIfDirty()
      check('E autosave in box, Esc twice, Cmd+S', onDisk(), 'HelloEsc')
    },
    // click into the other text box (0.97.2 Windows: lost 2/2), then save; with and without an autosave in the box
    'F-other-box': async () => {
      await fresh(); await typeAscii('Hello'); await click(SUBTITLE); await saveIfDirty()
      check('F click into the other text box, Cmd+S', onDisk(), 'Hello')
      await fresh(); await typeAscii('Hello'); await pause(1500); await saveIfDirty(); await typeAscii('Box'); await click(SUBTITLE); await saveIfDirty()
      check('F autosave in box, click into the other text box, Cmd+S', onDisk(), 'HelloBox')
    },
    // go to another slide from the slide panel, then save
    'G-other-slide': async () => {
      await fresh({ twoSlides: true }); await typeAscii('Hello'); await pause(1500); await saveIfDirty()
      await typeAscii('Next'); await goToSlide(2); await pause(800); await saveIfDirty()
      check('G autosave in box, go to slide 2, Cmd+S', onDisk(), 'HelloNext')
    },
    // save at once after the click, no pause (Cmd+S pressed right after it)
    'H-at-once': async () => {
      await fresh(); await typeAscii('Hello'); await pause(1500); await saveIfDirty(); await typeAscii('Now')
      await page.mouse.click(...GREY); await saveIfDirty()
      check('H autosave in box, click outside and Cmd+S at once', onDisk(), 'HelloNow')
    },
    // close the tab or quit with the caret still in the box, after an autosave and after an AI read of the slide
    'I-close-in-box': async () => {
      await fresh(); await typeAscii('Hello'); await pause(1500); await saveIfDirty(); await typeAscii('Quit'); await closeTab()
      check('I autosave in box, close tab / quit with the caret still in it', onDisk(), 'HelloQuit')
      await fresh(); await typeAscii('Hello'); await exec('slide_get_page', { slideNumber: 1 }); await pause(1500); await saveIfDirty()
      await typeAscii('AI'); await closeTab()
      check('I AI read while editing, autosave, close tab with the caret in the box', onDisk(), 'HelloAI')
    },
    // F3: the slide typed on moves; the save must still have its text
    'J-moved-slide': async () => {
      await fresh({ twoSlides: true }); await typeAscii('Moved'); await click(GREY); await pause(1500); await saveIfDirty()
      await page.mouse.click(...TITLE); await pause(800); await page.keyboard.press('End'); await typeAscii('More'); await click(GREY)
      await exec('slide_move_page', { slideNumber: 1, toPosition: 2 }); await pause(800); await saveIfDirty()
      check('J typed on slide 1, slide moved to second, Cmd+S', slideText(disk, 2), 'MovedMore')
    },
    // 12-25 Mac: typing while an autosave is in flight, then click outside + Cmd+S
    'D-inflight': async () => {
      await fresh(); await typeAscii('Hello'); await pause(1500)
      const pending = (async () => { if (await dirty()) disk = (await exportStart()).bytes })()
      await typeAscii('World')
      await pending
      await click(GREY); await saveIfDirty(); check('D typing during an autosave, click outside, Cmd+S', onDisk(), 'HelloWorld')
      await saveIfDirty(); check('D second Cmd+S', onDisk(), 'HelloWorld')
    },
  }
  for (let round = 1; round <= ROUNDS; round++)
    for (const reads of [true, false])
      for (const [name, run] of Object.entries(cases)) if (!ONLY || ONLY.has(name)) { readsOn = reads; console.log('-- ' + name + (reads ? '' : ' (no reads)') + ' round ' + round); await run() }
  const failed = results.filter(r => !r[1])
  assert.equal(failed.length, 0, failed.length + ' of ' + results.length + ' checks failed:\n' + failed.map(f => f[0] + ': ' + JSON.stringify(f[2]) + ' want ' + JSON.stringify(f[3])).join('\n'))
  console.log('PASS PPT text typed in a box reaches the saved file after clicking outside (' + results.length + ' checks, ' + verified + ' saves read back by savedInputCheck, ' + pendingSaves + ' pending)')
} finally { await browser.close(); await new Promise(r => server.close(r)) }
