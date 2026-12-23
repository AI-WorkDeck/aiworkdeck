// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The backend sends topUp: false where the brand sells no top-up; the panel then names the operator (dev-board#2616).
import test from 'node:test'
import assert from 'node:assert/strict'
import { seededHost, openPanel } from './lib/panel-env.mjs'

const banner = async (ai) => {
  const host = await seededHost({ files: [], cols: [], ai: { ready: false, reason: 'no_balance', channel: 'platform', ...ai } })
  const p = await openPanel(host)
  try {
    await p.until(() => p.q('.tr-banner .notice'))
    return p.q('.tr-banner .notice').textContent
  } finally {
    p.close()
  }
}

test('an empty balance asks for a top-up only where one can be bought', async () => {
  assert.equal(await banner({}), '余额不足，充值后才能运行。表里已有的结果都在。')
  assert.equal(await banner({ topUp: false }), '余额不足，无法运行。表里已有的结果都在。请联系本服务的运营方。')
})
