// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Patrol rank-1 rows moved to lane B (lead 12-08):
//  1204-0050   "Delete all history" (irreversible) was a green, pre-focused primary button.
//  1205-0350b  Settings › Usage statistics said "Data that never leaves this computer" and listed
//              documents, chats and file names, which do leave it with Cloud backup or cloud AI on.
//              The list is what telemetry never includes, so the title now says exactly that.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { normalizeModalOptions } from '../../src/utils/dialogCore.js'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')

test('1204-0050: the delete-all-history confirm is a danger dialog (red button, focus on Cancel)', () => {
  const src = read('../../src/components/version/VersionPanel.vue')
  const method = src.slice(src.indexOf('confirmDisable() {'), src.indexOf('async enable()'))
  const calls = []
  const uni = { showModal: (o) => calls.push(o), showToast() {} }
  new Function('uni', 'disableVersionControl', 'errorText', `return { ${method} }`)(uni, async () => {}, () => '')
    .confirmDisable.call({ busy: false, $t: (k) => k })
  assert.equal(calls.length, 1)
  assert.equal(normalizeModalOptions(calls[0], (k) => k).danger, true)
})

test('1205-0350b: the telemetry list title no longer claims the data never leaves the computer', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  const titles = Object.fromEntries(await Promise.all(locales.map(async (l) => [l, (await import(new URL(`${l}/admin.js`, dir))).default.telemetryPrivacyTitle])))
  assert.equal(titles['en-US'], 'Never included in usage statistics')
  assert.equal(titles['zh-CN'], '使用统计中永远不会包含的数据')
  for (const [l, v] of Object.entries(titles)) assert.ok(v && !/leaves|离开|離開|verlassen|quittent|salen|saem/.test(v), l)
})
