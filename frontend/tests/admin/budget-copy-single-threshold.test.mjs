// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1202-0550：花费提醒只剩一个阈值（余额提醒），说明文案还写着「两个阈值 / either」。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const admin = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
const section = admin.slice(admin.indexOf("$t('platform.budgetTitle')"), admin.indexOf("$t('platform.budgetSave')"))

test('the spending-alerts card still has exactly one threshold field', () => {
  assert.equal((section.match(/v-model="budgetForm\./g) || []).length, 1)
})

test('its subtitle no longer talks about two thresholds', async () => {
  for (const [loc, bad] of [['en-US', /\beither\b/i], ['zh-CN', /两个/], ['zh-TW', /兩個/]]) {
    const { default: platform } = await import(`../../src/locales/${loc}/platform.js`)
    assert.doesNotMatch(platform.budgetSubtitle, bad, loc)
  }
})
