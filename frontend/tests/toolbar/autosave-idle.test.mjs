// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// office-tier1 O8：自动保存空闲门随上次导出耗时伸缩（2 倍，夹在 1.5–8 秒），小文件不变。
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'

const src = fs.readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const start = src.indexOf('function autoSaveIdleMs(')
const fn = new Function(src.slice(start, src.indexOf('\n}\n', start) + 2) + '\nreturn autoSaveIdleMs')()

test('small documents keep the 1.5 s idle window; slow exports widen it, capped at 8 s', () => {
  assert.equal(fn(undefined), 1500)
  assert.equal(fn(20), 1500)
  assert.equal(fn(700), 1500)
  assert.equal(fn(1000), 2000)
  assert.equal(fn(2700), 5400)
  assert.equal(fn(30000), 8000)
})

test('the autosave gate uses the adaptive window, not a fixed 1.5 s', () => {
  assert.match(src, /sinceCmd < idleNeeded/)
  assert.doesNotMatch(src, /sinceCmd < 1500/)
})

// dev-board#2169: a slow export (1000 tracked changes: ~1.5 s) must not start mid-typing or
// within 3.5 s of the last key; the crash-loss ceiling is 40x the export, 10 s to 60 s, never under 4x (dev-board#3178).
const gateStart = src.indexOf('function autoSaveGate(')
const consts = src.match(/const FORCE_SAVE_DIRTY_AGE_MS = \d+[\s\S]*?const SLOW_EXPORT_FORCE_FACTOR = \d+/)[0]
const gate = new Function(src.slice(start, src.indexOf('\n}\n', start) + 2) + consts + '\n' + src.slice(gateStart, src.indexOf('\n}\n', gateStart) + 2) + '\nreturn autoSaveGate')()

test('small documents keep the 1.5 s idle gate and the 10 s ceiling (60 s while an AI command runs)', () => {
  assert.deepEqual(gate(undefined, false), { idleMs: 1500, forceAfterMs: 10000 })
  assert.deepEqual(gate(120, false), { idleMs: 1500, forceAfterMs: 10000 })
  assert.deepEqual(gate(120, true), { idleMs: 1500, forceAfterMs: 60000 })
})

test('slow exports wait for 3.5 s of quiet and are only forced after 40x the export, 10 s to 60 s', () => {
  assert.deepEqual(gate(250, false), { idleMs: 3500, forceAfterMs: 10000 })
  assert.deepEqual(gate(1473, false), { idleMs: 3500, forceAfterMs: 58920 }, 'baseline: 1000 redlines')
  assert.deepEqual(gate(500, true), { idleMs: 3500, forceAfterMs: 60000 }, 'an AI command runs')
  assert.deepEqual(gate(2700, false), { idleMs: 5400, forceAfterMs: 60000 })
  assert.deepEqual(gate(17000, false), { idleMs: 8000, forceAfterMs: 68000 }, '150-page export')
})

test('autoSave takes both numbers from autoSaveGate', () => {
  assert.match(src, /const \{ idleMs: idleNeeded, forceAfterMs: forceAfter \} = autoSaveGate\(this\._lastExportMs, this\._cmdBusy > 0\)/)
})

// dev-board#2196: Writer drops mouse moves while an export runs, so autosave must not start an export
// while a mouse button is down or within 300 ms of a press (a forced save included).
const holdStart = src.indexOf('function pointerHoldsSave(')
const holdConsts = src.match(/const POINTER_SAVE_HOLD_MS = \d+\nconst POINTER_STUCK_MS = \d+/)[0]
const holds = new Function(holdConsts + '\n' + src.slice(holdStart, src.indexOf('\n}\n', holdStart) + 2) + '\nreturn pointerHoldsSave')()

test('a held mouse button or a press in the last 300 ms holds the autosave export', () => {
  assert.equal(holds(0, 0, 5000), false, 'no press yet')
  assert.equal(holds(1000, 0, 1100), true, 'button down')
  assert.equal(holds(1000, 0, 20000), true, 'long drag still down')
  assert.equal(holds(1000, 0, 31001), false, 'press with no release is ignored after 30 s')
  assert.equal(holds(1000, 1050, 1200), true, 'quick click: within 300 ms of the press')
  assert.equal(holds(1000, 1050, 1300), false, '300 ms after the press, released')
  assert.equal(holds(1000, 900, 1200), true, 'an older release does not count')
})

test('autoSave checks the pointer before any export, ahead of the forced-save ceiling', () => {
  const body = src.slice(src.indexOf('    async autoSave() {'))
  const hold = body.indexOf('pointerHoldsSave(this._pointerDownAt, this._pointerUpAt, Date.now())')
  assert.ok(hold > 0 && hold < body.indexOf('autoSaveGate(') && hold < body.indexOf('this.saveDocument('))
  assert.match(src, /msg\.type === 'pointer'\) \{\n\s+if \(msg\.down\) \{ this\._pointerDownAt = Date\.now\(\);.*\}\n\s+else this\._pointerUpAt = Date\.now\(\)/)
  const guest = fs.readFileSync(new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
  assert.match(guest, /\['pointerdown', 'pointerup', 'pointercancel'\][\s\S]{0,200}type: 'pointer', down: event === 'pointerdown'/)
})
