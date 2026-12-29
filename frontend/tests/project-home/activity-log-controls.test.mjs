// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// patrol 20261205-1210: the top-bar "Activity Log" button silently paused logging.
// patrol 20261204-0150: the status-bar "Logging activity" dot had no tooltip and no action.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const fold = readFileSync(new URL('../../src/pages/project-overview/headerFold.js', import.meta.url), 'utf8')

test('the top-bar control is labelled for what it does and exposes its state', () => {
  const m = /\n    recordingToggleLabel\(\) \{[\s\S]*?\n    \},/.exec(page)
  assert.ok(m)
  const label = new Function(`return ({${m[0]}}).recordingToggleLabel`)()
  assert.equal(label.call({ isRecording: true, $t: k => k }), 'workbench.pauseActivityLog')
  assert.equal(label.call({ isRecording: false, $t: k => k }), 'workbench.resumeActivityLog')
  const btn = /<view[^>]*@tap="toggleRecording"[\s\S]*?>/.exec(page)[0]
  assert.match(btn, /:title="topBarTip\(recordingToggleLabel/)
  assert.match(btn, /:aria-pressed="isRecording \? 'true' : 'false'"/)
  assert.match(fold, /add\('record', this\.recordingToggleLabel, \(\) => this\.toggleRecording\(\), this\.isRecording\)/)
})

test('the status-bar logging item explains itself and opens Activity Log settings', () => {
  const item = /<view v-if="isRecording" class="status-item status-recording[^>]*>/.exec(page)[0]
  assert.match(item, /status-clickable/)
  assert.match(item, /:title="\$t\(isDesktopApp \? 'workbench\.recordingActiveTip' : 'workbenchOps\.recordingActiveTipWeb'\)"/)
  assert.match(item, /@tap="openSettingsTab\(\{ nav: 'work_log' \}\)"/)
})

test('every locale has the three strings', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  for (const loc of readdirSync(dir, { withFileTypes: true }).filter(e => e.isDirectory()).map(e => e.name)) {
    const wb = (await import(new URL(`${loc}/workbench.js`, dir))).default
    for (const k of ['pauseActivityLog', 'resumeActivityLog', 'recordingActiveTip']) assert.ok(wb[k], `${loc}.${k}`)
  }
})
