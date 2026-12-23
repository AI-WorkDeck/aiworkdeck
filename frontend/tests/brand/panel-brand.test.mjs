// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Plugin panels carry [[...]] tokens; the host sends the values in the panel's language.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { panelBrand } from '../../src/config/brand.js'
import { BUSINESS_PLUGINS } from '../../scripts/business-plugin-stamp.mjs'
import { listTokens } from '../../../brand/tools/lib/tokens.mjs'

test('the panel context names the product in the language of the app', () => {
  const tr = panelBrand('tr-TR')
  assert.equal(tr.name, 'AI WorkDeck')
  assert.equal(tr.texts['brand:acc'], "AI WorkDeck'i")
  assert.match(tr.mark, /^data:image\/png;base64,/)
  assert.ok(tr.mark.length < 40000)
  assert.equal(panelBrand('xx-XX').name, 'AI WorkDeck')
})

test('a bundled panel holds no product name, and the host has a value for every token it uses', () => {
  for (const id of BUSINESS_PLUGINS) {
    const dir = new URL(`../../../official-plugins/${id}/web/assets/`, import.meta.url)
    const code = readdirSync(dir).filter((f) => f.endsWith('.js')).map((f) => readFileSync(new URL(f, dir), 'utf8').replace(/^\/\*![\s\S]*?\*\//, '')).join('\n')
    assert.doesNotMatch(code, /AI[ -]WorkDeck|aiworkdeck\.com/, id)
    const used = new Set(listTokens(code))
    if (id !== 'favorites') assert.ok(used.size, `${id} uses tokens`)
    const known = new Set(['tr-TR', 'ko-KR', 'de-DE'].flatMap((l) => Object.keys(panelBrand(l).texts)))
    for (const token of used) assert.ok(known.has(token), `${id}: [[${token}]]`)
  }
})

test('the hand-written panels hold no product name either', () => {
  const root = new URL('../../../official-plugins/', import.meta.url)
  const known = new Set(['tr-TR', 'ko-KR', 'de-DE'].flatMap((l) => Object.keys(panelBrand(l).texts)))
  for (const id of readdirSync(root).filter((d) => !d.includes('.') && !BUSINESS_PLUGINS.includes(d))) {
    const web = new URL(`${id}/web/`, root)
    for (const file of readdirSync(web).filter((f) => /\.(js|html|css)$/.test(f))) {
      const text = readFileSync(new URL(file, web), 'utf8').split('\n').filter((l) => !/SPDX-/.test(l)).join('\n')
      assert.doesNotMatch(text, /AI[ -]WorkDeck|AIWorkDeck|\.aiworkdeck/, `${id}/${file}`)
      for (const token of listTokens(text)) assert.ok(known.has(token), `${id}/${file}: [[${token}]]`)
    }
  }
})
