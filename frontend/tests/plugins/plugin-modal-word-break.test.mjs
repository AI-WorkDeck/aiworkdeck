// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Business plugins keep uni-h5's own modal, whose title and body use word-break: break-all and split
// words mid-word ("deli very" in the calendar's Delete confirm, QA RC 0.94.0 N4). plugin-app/App.vue
// overrides it; every shipped bundle must carry that override. Real-browser check:
// tests/plugins/calendar-delete-confirm-browser.mjs (20 languages, two widths).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync, readFileSync } from 'node:fs'
import { resolve, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { BUSINESS_PLUGINS } from '../../scripts/business-plugin-stamp.mjs'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../../..')
const rule = /uni-modal \.uni-modal__title,\s*uni-modal \.uni-modal__bd\s*\{[^}]*word-break:\s*normal[^}]*overflow-wrap:\s*anywhere/

for (const id of BUSINESS_PLUGINS) {
  test(`${id}: plugin modal breaks between words, not mid-word`, () => {
    const dir = resolve(root, 'official-plugins', id, 'web/assets')
    const css = readdirSync(dir).filter(f => f.endsWith('.css')).map(f => readFileSync(resolve(dir, f), 'utf8')).join('\n')
    assert.match(css, rule)
  })
}
