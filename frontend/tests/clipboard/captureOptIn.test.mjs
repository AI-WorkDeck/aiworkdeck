// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#1979: system-wide clipboard capture is off until the user turns it on.
// The toggle must say what it will do (Start / Pause), and the off note must say what turning it on records.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const SRC = readFileSync(new URL('../../plugin-app/clipboard/Panel.vue', import.meta.url), 'utf8')
const TEMPLATE = SRC.match(/<template>([\s\S]*?)<\/template>/)[1]
const LOCALES = new URL('../../src/locales/', import.meta.url)

test('the capture toggle reads Start Recording while off and Pause Recording while on', () => {
  assert.match(TEMPLATE, /capture\.paused \? \$t\('panels\.cpStartCapture'\) : \$t\('panels\.cpPauseCapture'\)/)
})

test('every locale has the start label and an off note that names what recording captures', async () => {
  const dirs = readdirSync(LOCALES, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(dirs.length, 20)
  for (const dir of dirs) {
    const { default: panels } = await import(new URL(`${dir}/panels.js`, LOCALES))
    assert.ok(panels.cpStartCapture, dir)
    assert.notEqual(panels.cpCapturePausedNote, panels.cpCaptureNote, dir)
  }
  const { default: en } = await import(new URL('en-US/panels.js', LOCALES))
  assert.match(en.cpCapturePausedNote, /^Off/)
  assert.match(en.cpCapturePausedNote, /password/i)
})
