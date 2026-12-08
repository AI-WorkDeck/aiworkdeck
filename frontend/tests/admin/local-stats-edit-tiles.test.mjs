// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// patrol 20261205-0350: "Manual edit actions" had no data source and always read 0.
// The lead's rule: never show a fake 0 — the tile stays hidden until a real source exists.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const pane = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')

test('local stats shows AI edit actions but no manual edit tile', () => {
  assert.match(pane, /editorActions\.agent/)
  assert.doesNotMatch(pane, /editorActions\.human/)
  assert.doesNotMatch(pane, /kpiHumanEdits/)
})

const week = readFileSync(new URL('../../src/components/admin/TeamWeekBoard.vue', import.meta.url), 'utf8')

test('team week board has no AI edits tile (agentEditActions is always 0)', () => {
  assert.doesNotMatch(week, /agentEditActions/)
  assert.doesNotMatch(week, /weekKpiAiEdits/)
})
