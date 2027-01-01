// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2197: the agent run summary said "Ran 1 operations". Each locale either has a singular | plural pair
// (picked by the count the caller passes) or a count-neutral wording; n=1 never shows a plural noun or a raw "|".
import test from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { createI18n } from 'vue-i18n'

const LOCALES = fileURLToPath(new URL('../../src/locales/', import.meta.url))
const KEYS = ['timelineExecuted', 'timelineExecuting', 'timelineExecutionError', 'timelineAwaitingApproval', 'roundsN', 'wroteOnly', 'wroteOnlyNotice']
const codes = readdirSync(LOCALES).filter(d => /^[a-z]{2}-[A-Z]{2}$/.test(d))
const messages = {}
for (const c of codes) messages[c] = { chat: (await import(join(LOCALES, c, 'chat.js'))).default }
const i18n = createI18n({ legacy: false, locale: 'en-US', fallbackLocale: 'en-US', messages, missingWarn: false, fallbackWarn: false })
const t = (loc, key, n) => { i18n.global.locale.value = loc; return i18n.global.t('chat.' + key, { n }, n) }

test('English run summary counts agree with the number', () => {
  assert.equal(t('en-US', 'timelineExecuted', 1), 'Ran 1 operation')
  assert.equal(t('en-US', 'timelineExecuted', 3), 'Ran 3 operations')
  assert.equal(t('en-US', 'timelineExecuting', 1), 'Running 1 operation')
  assert.equal(t('en-US', 'timelineExecutionError', 1), '1 operation · Needs attention')
  assert.equal(t('en-US', 'timelineAwaitingApproval', 2), '2 operations · Waiting for your approval')
  assert.equal(t('en-US', 'roundsN', 1), '1 round')
  assert.equal(t('en-US', 'roundsN', 4), '4 rounds')
})

test('every locale renders the run summary counts for 1 and many without a raw plural pipe', () => {
  assert.equal(codes.length, 20)
  for (const c of codes) for (const k of KEYS) for (const n of [1, 2, 5, 21]) {
    const s = t(c, k, n)
    assert.ok(s.includes(String(n)) && !s.includes('|'), `${c} ${k} n=${n}: ${s}`)
  }
})

test('two-form locales use the singular for 1 and the plural otherwise', () => {
  const singular = { 'de-DE': '1 Vorgang ausgeführt', 'es-ES': 'Se ejecutó 1 operación', 'fr-FR': '1 opération exécutée',
    'it-IT': '1 operazione eseguita', 'nl-NL': '1 bewerking uitgevoerd', 'pt-BR': '1 operação executada',
    'el-GR': 'Εκτελέστηκε 1 λειτουργία', 'hi-IN': '1 ऑपरेशन निष्पादित हुआ' }
  for (const [c, s] of Object.entries(singular)) {
    assert.equal(t(c, 'timelineExecuted', 1), s, c)
    assert.notEqual(t(c, 'timelineExecuted', 2), s.replace('1', '2'), c + ' plural form for 2')
  }
})
