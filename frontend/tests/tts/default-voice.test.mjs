// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1204-0620：英文界面默认选中了中文音色晓晓，英文整句被读成 0.45 秒杂音。默认音色跟界面语言走。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { defaultTtsVoice } from '../../src/utils/ttsText.js'

const VOICES = [
  { voiceId: 'zf_001', locale: 'zh-CN' },
  { voiceId: 'zm_010', locale: 'zh-CN' },
  { voiceId: 'af_maple', locale: 'en-US' },
  { voiceId: 'bf_vale', locale: 'en-GB' },
]
const pick = locale => defaultTtsVoice(VOICES, locale).voiceId

test('English UI gets an English voice; en-GB gets the British one', () => {
  assert.equal(pick('en-US'), 'af_maple')
  assert.equal(pick('en-GB'), 'bf_vale')
})

test('Chinese UIs keep 晓晓; languages without a voice fall back to the first voice', () => {
  assert.equal(pick('zh-CN'), 'zf_001')
  assert.equal(pick('zh-TW'), 'zf_001')
  assert.equal(pick('de-DE'), 'zf_001')
  assert.equal(pick(undefined), 'zf_001')
})

test('the pane uses it only when the user has not chosen a voice', () => {
  const pane = readFileSync(new URL('../../src/components/EasyVoicePane.vue', import.meta.url), 'utf8')
  assert.match(pane, /this\.voices\.find\(v => v\.voiceId === this\.selectedVoiceId\) \|\| defaultTtsVoice\(this\.voices, this\.\$i18n\?\.locale\)/)
})
