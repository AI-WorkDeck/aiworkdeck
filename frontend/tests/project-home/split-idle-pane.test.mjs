// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Patrol 1203-0410: the idle right pane of split view only said "Right pane idle". It now takes a dropped tab
// (same handlers as the right tab bar) and says how to fill it. Explorer clicks already follow the focused pane.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')

test('the idle right pane is a tab drop zone and shows the how-to hint', () => {
  const at = page.indexOf('<view v-else-if="!activeFileRight" class="pane-empty"')
  assert.ok(at > 0, 'idle right pane found')
  const block = page.slice(at, page.indexOf('</view>', at))
  assert.match(block, /@dragover\.prevent="onTabDropZoneDragOver\('right'\)"/)
  assert.match(block, /@drop\.prevent="onTabDropOnZone\(\$event, 'right'\)"/)
  assert.match(block, /\$t\('workbenchOps\.rightPaneHint'\)/)
})

test('the hint exists in every locale', async () => {
  for (const l of ['ar-SA', 'de-DE', 'el-GR', 'en-US', 'es-ES', 'fr-FR', 'hi-IN', 'id-ID', 'it-IT', 'ja-JP', 'ko-KR', 'ms-MY', 'nl-NL', 'pt-BR', 'ru-RU', 'th-TH', 'tr-TR', 'vi-VN', 'zh-CN', 'zh-TW']) {
    const mod = await import(new URL(`../../src/locales/${l}/workbenchOps.js`, import.meta.url))
    assert.ok((mod.default || mod).rightPaneHint, l)
  }
})
