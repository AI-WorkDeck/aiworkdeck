// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 换负责人在历史与审计日志里都要有话说，20 个语种一个不少（dev-board#2715）。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync } from 'node:fs'

const root = new URL('../../src/locales/', import.meta.url)
const locales = readdirSync(root).filter((n) => /^[a-z]{2}-[A-Z]{2}$/.test(n))

test('每个语种都有换负责人的历史句子与审计名称', async () => {
  assert.equal(locales.length, 20)
  for (const l of locales) {
    const version = (await import(new URL(`${l}/version.js`, root))).default
    const audit = JSON.stringify((await import(new URL(`${l}/auditLog.js`, root))).default)
    assert.match(version.eventOwnerTaken || '', /\{who\}/, l)
    assert.match(version.eventOwnerAssigned || '', /\{who\}/, l)
    assert.match(version.eventOwnerAssigned || '', /\{name\}/, l)
    assert.match(audit, /"PROJECT_OWNER_CHANGED":"[^"]+"/, l)
  }
})
