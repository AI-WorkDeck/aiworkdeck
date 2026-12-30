// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// The gateway sends a hint key per model (long_files, safety_retention); the picker and the Office add-in hold the wording.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')

test('the desktop picker shows known hint keys only', () => {
  const src = read('../../src/components/ModelSelectorDropdown.vue')
  const keys = new Function(`${src.match(/const NOTE_KEYS = .*/)[0]}; return NOTE_KEYS`)()
  const body = src.match(/ {4}noteKey\(m\) \{\n([\s\S]*?)\n {4}\},/)[1]
  const noteKey = new Function('NOTE_KEYS', 'm', body).bind(null, keys)
  assert.equal(noteKey({ note: 'long_files' }), 'chat.modelNoteLongFiles')
  assert.equal(noteKey({ note: 'safety_retention' }), 'chat.modelNoteSafetyRetention')
  for (const m of [{}, { note: null }, { note: 'something_new' }, { note: 'toString' }]) assert.equal(noteKey(m), '')
  assert.match(src, /<text v-if="noteKey\(m\)" class="model-note-tag">\{\{ \$t\(noteKey\(m\)\) \}\}<\/text>/)
})

test('the wording exists in all 20 languages, desktop and add-in', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(locales.length, 20)
  for (const loc of locales) {
    const chat = (await import(new URL(`${loc}/chat.js`, dir))).default
    const addin = read(`../../../office-addin/taskpane/locales/${loc}.js`)
    for (const key of ['modelNoteLongFiles', 'modelNoteSafetyRetention']) {
      assert.ok(chat[key]?.trim(), `${loc} ${key}`)
      assert.equal(addin.match(new RegExp(`^\\s*"?${key}"?: (["'])(.*)\\1,$`, 'm'))?.[2], chat[key], `${loc} ${key}`)
    }
  }
  const view = read('../../../office-addin/taskpane/components/ChatView.vue')
  assert.match(view, /m\.note === 'safety_retention'" class="row-note">\{\{ t\('modelNoteSafetyRetention'\) \}\}/)
})
