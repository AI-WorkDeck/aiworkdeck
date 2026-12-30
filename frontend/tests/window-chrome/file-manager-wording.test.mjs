// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2783：这三句话在 Windows / Linux 上也照样显示，不能点名 mac 的访达。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync } from 'node:fs'

const root = new URL('../../src/locales/', import.meta.url)
const locales = readdirSync(root, { withFileTypes: true }).filter(e => e.isDirectory()).map(e => e.name)
const KEYS = [['files', 'fileTypeHintOpenLocal'], ['files', 'archiveDragReady'], ['account', 'newProjectSubtitle']]

test('20 语种的三句通用文案都不提 Finder / 访达', async () => {
  assert.equal(locales.length, 20)
  const bad = []
  for (const locale of locales) {
    for (const [ns, key] of KEYS) {
      const value = (await import(new URL(`${locale}/${ns}.js`, root))).default[key]
      assert.ok(value, `${locale} ${ns}.${key} 缺失`)
      if (/Finder|访达|訪達/i.test(value)) bad.push(`${locale} ${ns}.${key}`)
    }
  }
  assert.deepEqual(bad, [])
})
