// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3163: Shift+Left "often" selected nothing. A moment after every selection change the page measured both ends
// of the selection (for dragging the selected text), and putting the selection back left its moving end on the right: the
// next Shift+Left or Shift+Up took the selection back instead of growing it, and Shift+Down past a short line forgot its
// column. Only key presses with a pause between them show it, so every key is pressed both ways here. The page now
// measures when the mouse next moves, so the mouse is also moved between the presses. Real keys, real engine.
import assert from 'node:assert/strict'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

preflight()
const LINE = '甲方应当在合同签订后三十日内支付全部价款，逾期支付的按日计算违约金。The seller shall deliver goods on time. '
const PARA = LINE + LINE + LINE
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser, { viewport: { width: 1200, height: 800 } })
  const ok = async (a, p = {}) => {
    const r = await page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
    assert.equal(r.success, true, a + ': ' + JSON.stringify(r))
    return r
  }
  const pause = ms => new Promise(r => setTimeout(r, ms))
  const mac = await page.evaluate(() => /Mac/i.test(navigator.platform)), MOD = mac ? 'Meta' : 'Control'
  const caretBefore = async (word) => {
    const at = await ok('find_text_locations', { keyword: word })
    await ok('set_selection', { anchor: at.matches[0].anchorId })
    await ok('collapse_selection', { to: 'start' })
    await ok('clear_anchors', {})
    await pause(150)
  }
  const selected = async () => String((await ok('get_selection', {})).text || '')
  let nudge = 0
  const press = async (mods, key, times, gap, mouse = false) => {
    for (const m of mods) await page.keyboard.down(m)
    for (let i = 0; i < times; i++) {
      await page.keyboard.press(key)
      if (mouse) { await pause(60); await page.mouse.move(600 + (nudge ^= 1), 300) }
      if (gap) await pause(gap)
    }
    for (const m of mods.slice().reverse()) await page.keyboard.up(m)
    await pause(250)
    return selected()
  }
  const check = (name, fn) => { try { fn(); console.log('  ok  ' + name) } catch (e) { failed++; console.log('FAIL  ' + name + '  ' + e.message.split('\n').slice(0, 6).join(' ')) } }

  await ok('set_track_changes', { on: false })
  await ok('ui_command', { name: 'select_all' })
  await ok('replace_selection', { text: ['第一段' + PARA, '第二段' + LINE + '此处停' + LINE + LINE, '第三段' + PARA].join('\n') })
  await page.mouse.click(600, 300)   // the keyboard goes where a click in the text puts it
  await pause(300)

  const combos = [
    ['Shift+Left', ['Shift'], 'ArrowLeft'], ['Shift+Right', ['Shift'], 'ArrowRight'], ['Shift+Up', ['Shift'], 'ArrowUp'], ['Shift+Down', ['Shift'], 'ArrowDown'],
    ['Shift+Alt+Left', ['Shift', 'Alt'], 'ArrowLeft'], ['Shift+Alt+Right', ['Shift', 'Alt'], 'ArrowRight'], ['Shift+Alt+Up', ['Shift', 'Alt'], 'ArrowUp'], ['Shift+Alt+Down', ['Shift', 'Alt'], 'ArrowDown'],
    ['Shift+' + MOD + '+Left', ['Shift', MOD], 'ArrowLeft'], ['Shift+' + MOD + '+Right', ['Shift', MOD], 'ArrowRight'], ['Shift+' + MOD + '+Up', ['Shift', MOD], 'ArrowUp'], ['Shift+' + MOD + '+Down', ['Shift', MOD], 'ArrowDown'],
  ]
  const everyKey = async (where, keys = combos, mouse = false) => {
    for (const [name, mods, key] of keys) {
      await caretBefore('此处停')
      const once = await press(mods, key, 1, 0)
      await caretBefore('此处停')
      const fast = await press(mods, key, 3, 0)
      await caretBefore('此处停')
      const slow = await press(mods, key, 3, 400, mouse)
      check(`${where}: ${name} selects (${once.length} characters, ${slow.length} after three presses)`, () => {
        assert.ok(once.length > 0, 'one press selected nothing')
        assert.ok(slow.length >= once.length, `three presses selected ${slow.length}, one selected ${once.length}`)
        // Measuring the ends in between makes Writer forget the column it aims for: one character either way at each of
        // the two pauses. The end that stays put must not move at all.
        const byLine = mouse && /^Shift\+(Alt\+)?(Up|Down)$/.exec(name)
        if (!byLine) return assert.equal(slow, fast, 'presses with a pause between them select something else than quick ones')
        const [long, short] = slow.length > fast.length ? [slow, fast] : [fast, slow]
        assert.ok(long.length - short.length <= 2, `with pauses ${slow.length} characters, without ${fast.length}`)
        assert.ok(byLine[2] === 'Up' ? long.endsWith(short) : long.startsWith(short), 'the end that stays put moved')
      })
    }
  }
  await everyKey('plain')
  const backwards = combos.filter(([name]) => /Left$|^Shift\+Up$/.test(name))
  await everyKey('plain, the mouse moves in between', backwards, true)

  await caretBefore('此处停')
  const at = await page.evaluate(async () => {
    const c = (await window.__loExecutor.executeCommand('get_cursor_rect', {})).nativeCaret, s = document.getElementById('qtcanvas').getBoundingClientRect()
    const scale = s.width / c.frameWidth, menu = Math.max(0, s.height - c.frameHeight * scale)
    return { x: s.left + c.x * scale, y: s.top + menu + (c.y + c.height / 2) * scale }
  })
  await press(['Shift'], 'ArrowRight', 3, 0)
  await page.mouse.move(at.x + 10, at.y); await pause(250); await page.mouse.move(at.x + 12, at.y)
  const pointer = await page.evaluate(() => document.getElementById('qtcanvas').style.cursor)
  check('text selected with the keys can still be picked up with the mouse', () => assert.equal(pointer, 'default'))

  await caretBefore('此处停')
  const grown = []
  for (let i = 0; i < 6; i++) grown.push(await press(['Shift'], 'ArrowLeft', 1, 0))
  check('Shift+Left, let go and pressed again: one more character each time', () => assert.deepEqual(grown, [1, 2, 3, 4, 5, 6].map(n => LINE.slice(-n))))
  const back = []
  for (let i = 0; i < 2; i++) back.push(await press(['Shift'], 'ArrowRight', 1, 0))
  check('then Shift+Right gives them back one by one', () => assert.deepEqual(back, [5, 4].map(n => LINE.slice(-n))))

  await caretBefore('此处停')
  const toStart = await press(['Shift', MOD], 'ArrowUp', 1, 0)
  await caretBefore('此处停')
  const toEnd = await press(['Shift', MOD], 'ArrowDown', 1, 0)
  check('Shift+' + MOD + '+Up / Down select to the start / end of the document', () => {
    assert.ok(toStart.startsWith('第一段') && toStart.endsWith(LINE), toStart.length + ' characters')
    assert.ok(toEnd.startsWith('此处停') && toEnd.endsWith(LINE), toEnd.length + ' characters')
  })

  // tracked changes on both sides of the caret, in every way of showing them
  await ok('set_track_changes', { on: true })
  for (const word of ['逾期支付', '全部价款']) {
    const at = await ok('find_text_locations', { keyword: word })
    for (const i of [2, 1]) {
      const again = i === 2 ? at : await ok('find_text_locations', { keyword: word })
      await ok('set_selection', { anchor: again.matches[Math.min(i + 1, again.matches.length - 1)].anchorId })
      await ok('delete_backward', {})
      await ok('clear_anchors', {})
    }
  }
  for (const mode of ['all', 'final', 'balloons']) {
    await ok('set_revision_view', { mode, user: true })
    await pause(500)
    await everyKey('changes, ' + mode, backwards, true)
  }
} finally {
  await browser.close()
  server.close()
}
console.log(failed ? `${failed} failed` : 'all passed')
process.exit(failed ? 1 : 0)
