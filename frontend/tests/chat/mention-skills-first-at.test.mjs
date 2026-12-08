// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Patrol 1205-2010: "@" (titled "Reference a project file or skill") listed no skills until the skill dropdown had been
// opened once, and the marketplace told users to pick skills with "/", which does nothing. The first "@" now loads the
// skill list; the marketplace copy points at "@".
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')

test('the first @ of a composer loads the skill list once', () => {
  const start = chat.indexOf('    const detectMention = () => {')
  const fn = chat.slice(start, chat.indexOf('\n    }\n', start))
  assert.match(fn, /if \(!skillsLoadedForMention\) \{ skillsLoadedForMention = true; loadAvailableSkills\(\) \}/)
  assert.ok(fn.indexOf('loadAvailableSkills') > fn.indexOf('mentionOpen.value = true'), 'only when the picker opens')
})

test('marketplace scenario note points at @ in every locale, not the dead / shortcut', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir).filter(l => /^[a-z]{2}-[A-Z]{2}$/.test(l))
  assert.equal(locales.length, 20)
  for (const l of locales) {
    const mod = await import(new URL(`${l}/market.js`, dir))
    const note = (mod.default || mod).scenarioNote
    assert.ok(note.includes('@') && !note.includes('/'), `${l}: ${note}`)
  }
})
