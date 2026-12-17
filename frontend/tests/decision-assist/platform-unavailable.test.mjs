// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Patrol 1203-0430: decision assistance was offered on the China platform (Bailian), where
// legal/PRIVACY.md says it never runs. The backend reports decisionAssistAvailable in
// /api/ai/config; the control then shows it as off, disables the switch and drops the OpenRouter copy.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const CONTROL = readFileSync(new URL('../../src/components/DecisionAssistControl.vue', import.meta.url), 'utf8')
const CHAT = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')

test('control: unavailable shows off, disables the switch and hides the OpenRouter data notes', () => {
  assert.match(CONTROL, /unavailable: \{ type: Boolean, default: false \}/)
  assert.match(CONTROL, /isOn\(\) \{ return this\.enabled && !this\.unavailable \}/)
  assert.match(CONTROL, /:disabled="unavailable"/)
  assert.match(CONTROL, /@click="!unavailable && \$emit\('toggle'\)"/)
  assert.match(CONTROL, /unavailable \? 'chat\.decisionAssistUnavailable'/)
  assert.match(CONTROL, /<details v-if="!localOnly && !unavailable" class="decision-assist-details">/)
})

test('chat: availability comes from /api/ai/config and defaults to available', () => {
  assert.match(CHAT, /decisionAssistAvailable\.value = res\?\.decisionAssistAvailable !== false/)
  assert.match(CHAT, /const decisionAssistAvailable = ref\(true\)/)
  // 开关在右上角「⋯」菜单（dev-board#2460）：ChatInterface 把可用性传进菜单，菜单再传给开关
  assert.match(CHAT, /<ChatMoreMenu [\s\S]*?:decision-assist-available="decisionAssistAvailable"/)
  const MENU = readFileSync(new URL('../../src/components/chat/ChatMoreMenu.vue', import.meta.url), 'utf8')
  const uses = MENU.match(/<DecisionAssistControl [^>]*\/>/g) || []
  assert.equal(uses.length, 1)
  for (const u of uses) assert.match(u, /:unavailable="!decisionAssistAvailable"/)
})

test('every locale explains it is unavailable on the China platform', async () => {
  for (const loc of ['zh-CN', 'zh-TW', 'en-US', 'ja-JP', 'ar-SA']) {
    const src = readFileSync(new URL(`../../src/locales/${loc}/chat.js`, import.meta.url), 'utf8')
    assert.match(src, /"?decisionAssistUnavailable"?: /, loc)
  }
})
