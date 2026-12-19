// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2533: the review panel floats over the right side of the editor
// webview. Writer draws its own context menu inside the Qt canvas, so with a
// full-width canvas a right-click next to the panel opened the menu under it
// (only "Ctrl+" of the shortcut column showed). The host now tells the guest
// how much of its right side is covered; the canvas gives that strip up and
// Writer keeps its popup inside the visible part.
import assert from 'node:assert/strict'
import { PNG } from 'pngjs'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

preflight()
const VIEW = { width: 1000, height: 700 }
const PANEL = 320
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
try {
  const page = await openEditor(browser, { viewport: VIEW })
  const exec = (action, params = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), action, params)
  const ok = async (action, params) => {
    const result = await exec(action, params)
    assert.equal(result.success, true, action + ': ' + JSON.stringify(result))
    return result
  }
  const pause = ms => new Promise(resolve => setTimeout(resolve, ms))
  const canvasRect = () => page.$eval('#qtcanvas', n => { const r = n.getBoundingClientRect(); return { left: r.left, right: r.right, top: r.top, bottom: r.bottom } })
  const cover = async (px) => {
    await page.evaluate(px => window.postMessage({ __lo: 'lo-relay', type: 'cover-right', px }, location.origin), px)
    await pause(1500)
  }

  await ok('ui_command', { name: 'select_all' })
  await ok('replace_selection', { text: '第4.2条 许可方可以提前三十日书面通知被许可方终止本协议，无须说明理由。'.repeat(6) })
  await ok('resolve_all_revisions', { action: 'accept' })

  await cover(PANEL)
  const shrunk = await canvasRect()
  assert.ok(shrunk.right <= VIEW.width - PANEL + 1, 'canvas gives up the covered strip ' + JSON.stringify(shrunk))

  // A text point 100 px left of the panel edge (too close for a popup to fit on its right), on the caret's line.
  const raw = await ok('get_cursor_rect')
  const point = await page.evaluate((raw, edge) => {
    const s = document.getElementById('qtcanvas').getBoundingClientRect(), c = raw.nativeCaret
    const scale = s.width / c.frameWidth
    return { x: edge - 100, y: s.top + Math.max(0, s.height - c.frameHeight * scale) + (c.y + c.height / 2) * scale }
  }, raw, VIEW.width - PANEL)
  await page.mouse.click(point.x, point.y)
  await pause(400)

  const shot = (x0, x1) => page.screenshot({ clip: { x: x0, y: Math.max(0, point.y - 20), width: x1 - x0, height: Math.min(VIEW.height - point.y + 20, 320) } })
    .then(b => PNG.sync.read(b))
  const changed = (a, b) => {
    let n = 0
    for (let i = 0; i < a.data.length; i += 4) {
      if (Math.abs(a.data[i] - b.data[i]) + Math.abs(a.data[i + 1] - b.data[i + 1]) + Math.abs(a.data[i + 2] - b.data[i + 2]) > 48) n++
    }
    return n
  }
  const visibleBand = [Math.max(0, point.x - 300), point.x - 10]
  const before = await shot(...visibleBand)
  await page.mouse.move(point.x, point.y)
  await page.mouse.down({ button: 'right' })
  await pause(600)
  await page.mouse.up({ button: 'right' })
  await pause(400)
  const inView = changed(before, await shot(...visibleBand))
  await page.screenshot({ path: process.env.SHOT || '/tmp/review-panel-context-menu.png' })
  console.log('MENU_PIXELS', JSON.stringify({ inView, canvas: shrunk, point }))
  assert.ok(inView >= 1500, 'Writer menu opens into the visible part, left of a click next to the panel (' + inView + ' px changed)')
  await page.keyboard.press('Escape')
  await pause(300)
  console.log('PASS menu next to the review panel stays visible')

  await cover(0)
  const full = await canvasRect()
  assert.ok(full.right >= VIEW.width - 1, 'closing the panel gives the canvas its full width back ' + JSON.stringify(full))
  console.log('PASS canvas back to full width')
} finally {
  await browser.close()
  await new Promise(resolve => server.close(resolve))
}
