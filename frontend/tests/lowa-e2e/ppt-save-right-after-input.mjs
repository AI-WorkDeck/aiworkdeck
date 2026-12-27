// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Saving a PPT while the caret is still in a text box (0.98.0 walk C1). Two separate losses:
//  1. Text reaches Impress as posted key events (postNativeKeys), applied on Qt's next event-loop turn; an export
//     queued straight behind an IME commit (Cmd+S) stored the slide before the text was in it.
//  2. The toolbar reads get_ui_state after every keystroke. That UNO read of the shape being edited, through a shape
//     reference the worker kept until the next GC, fixed the text every later read returned, so later saves of the
//     open text box wrote the old (often empty) title. get_ui_state now reads command states while text is being
//     edited and lets go of its references (#2657).
// Real mouse click into the placeholder, CDP IME commit / plain typing, save, reopen the exported bytes; then keep
// typing in the same box (caret kept) and save again.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { preflight, startServer, launchBrowser, loadPuppeteer, openEditor, here } from './_boot.mjs'
const TEMPLATE = path.resolve(here, '../../../backend/src/main/resources/new-document/blank-16x9.pptx')
// Worker under test: PPT_SAVE_WORKER=<office_thread.js> (default: this tree's source), served in place of dist's.
const WORKER = process.env.PPT_SAVE_WORKER || path.resolve(here, '../../src/zetaoffice/public/office_thread.js')
preflight([['blank-16x9.pptx', TEMPLATE], ['office_thread.js', WORKER]])
const server = await startServer({ patchServed: (url, bytes) => url === '/office_thread.js' ? fs.readFileSync(WORKER) : bytes })
const browser = await launchBrowser(await loadPuppeteer())
const pause = ms => new Promise(r => setTimeout(r, ms))
try {
  const page = await openEditor(browser, { viewport: { width: 1280, height: 900 } })
  const exec = async (a, p = {}) => { const r = await page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p); assert.equal(r.success, true, a + ': ' + JSON.stringify(r)); return r }
  const exportBytes = () => page.evaluate(async () => {
    const r = await window.__loExecutor.executeCommand('export_document', { name: 'New presentation.pptx', saveSnapshotId: 1 })
    if (!r.success) throw Error(JSON.stringify(r)); return Array.from(r.bytes)
  })
  const savedTitle = async bytes => {
    await exec('load_document', { bytes, name: 'reopen.pptx' })
    return (await exec('slide_get_page', { slideNumber: 1 })).shapes[0].text || ''
  }
  const cdp = await page.createCDPSession()
  const ime = (pinyin, text) => async () => {
    await cdp.send('Input.imeSetComposition', { text: pinyin, selectionStart: pinyin.length, selectionEnd: pinyin.length }); await pause(500)
    await cdp.send('Input.insertText', { text })
  }
  const cases = [
    // [label, input, toolbar read after input, gap before save, expected]
    ['ime, save at once', ime('ceshiban', '测试版'), false, 0, '测试版'],
    ['ascii, save at once', () => page.keyboard.type('Hello'), false, 0, 'Hello'],
    ['ime + toolbar read, 2 s', ime('ceshiban', '测试版'), true, 2000, '测试版'],
    ['ascii + toolbar read, 500 ms', () => page.keyboard.type('Hello'), true, 500, 'Hello'],
  ]
  let checks = 0
  const check = (actual, expected, label) => { checks++; console.log((actual === expected ? 'ok   ' : 'FAIL ') + label + ': disk=' + JSON.stringify(actual) + ' want ' + JSON.stringify(expected)); assert.equal(actual, expected, label) }
  for (const [label, input, toolbarRead, gap, expected] of cases) {
    for (let round = 1; round <= 2; round++) {
      await exec('load_document', { bytes: Array.from(fs.readFileSync(TEMPLATE)), name: 'New presentation.pptx' })
      await exec('set_chrome', { all: false })
      await pause(2000)
      await page.mouse.click(630, 385) // the title placeholder of the 16:9 template at this viewport
      await pause(1000)
      if (toolbarRead) await exec('get_ui_state', { scope: 'selection' })
      await input()
      if (toolbarRead) { await pause(400); await exec('get_ui_state', { scope: 'selection' }) }
      if (gap) await pause(gap)
      const first = await exportBytes()
      // keep typing in the same box: the caret must still be there, and the next save must have both parts
      await page.keyboard.type('Z'); await pause(800)
      if (toolbarRead) await exec('get_ui_state', { scope: 'selection' })
      const second = await exportBytes()
      check(await savedTitle(first), expected, label + ' round ' + round + ': first save')
      check(await savedTitle(second), expected + 'Z', label + ' round ' + round + ': save after typing on')
    }
  }
  console.log('PASS PPT text box saved while still being edited keeps its text (at once, after toolbar reads, typing on after the save; ' + checks + ' checks)')
} finally { await browser.close(); await new Promise(r => server.close(r)) }
