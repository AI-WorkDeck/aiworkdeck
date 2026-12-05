// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Every UI string is a token in l10n/<locale>.json; the panel's web/l10n.js mirror stays in sync;
// the panel uses host theme tokens only (no colour literals).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import { renderL10n } from '../scripts/build-l10n.mjs'

const root = join(dirname(fileURLToPath(import.meta.url)), '..')
const read = (p) => readFileSync(join(root, p), 'utf8')
const locales = readdirSync(join(root, 'l10n')).filter((f) => f.endsWith('.json')).map((f) => f.slice(0, -5)).sort()
const tables = Object.fromEntries(locales.map((l) => [l, JSON.parse(read(`l10n/${l}.json`))]))
const html = read('web/index.html')
// Drop every open...close section (index.html is our own file; indexOf, not a regex sanitizer).
function cut(text, open, close) {
  let out = ''
  let i = 0
  for (;;) {
    const a = text.indexOf(open, i)
    if (a < 0) return out + text.slice(i)
    const b = text.indexOf(close, a + open.length)
    out += text.slice(i, a)
    if (b < 0) return out
    i = b + close.length
  }
}
const placeholders = (s) => (s.match(/\{\w+\}/g) || []).sort().join(',')

test('the example ships the plugin l10n pair (zh-CN fallback + en-US)', () => {
  assert.deepEqual(locales, ['en-US', 'zh-CN'])
})

test('locales have the same keys and placeholders, all non-empty strings', () => {
  const keys = Object.keys(tables['en-US']).sort()
  for (const l of locales) {
    assert.deepEqual(Object.keys(tables[l]).sort(), keys, l)
    for (const k of keys) {
      assert.equal(typeof tables[l][k], 'string', `${l} ${k}`)
      assert.ok(tables[l][k].trim(), `${l} ${k} empty`)
      assert.equal(placeholders(tables[l][k]), placeholders(tables['en-US'][k]), `${l} ${k} placeholders`)
    }
  }
})

test('web/l10n.js is regenerated from l10n/*.json', () => {
  assert.equal(read('web/l10n.js').replace(/\r\n/g, '\n'), renderL10n().replace(/\r\n/g, '\n'),
    'run: node examples/zotero-bibtex-web-plugin/scripts/build-l10n.mjs')
})

test('every key the panel and manifest use exists', () => {
  const used = new Set()
  for (const m of html.matchAll(/data-i18n(?:-placeholder)?="([^"]+)"/g)) used.add(m[1])
  for (const m of read('web/panel.js').matchAll(/\bt\('([\w.]+)'/g)) used.add(m[1])
  for (const m of read('manifest.json').matchAll(/"%([\w.]+)%"/g)) used.add(m[1])
  assert.ok(used.size > 20, `only ${used.size} keys found: the scan is broken`)
  for (const k of used) {
    for (const l of locales) assert.ok(k in tables[l], `${l} lacks ${k}`)
  }
})

test('no hardcoded UI text: element text and placeholders in index.html are empty, no Han text outside the SPDX header', () => {
  const body = cut(cut(cut(html, '<!--', '-->'), '<script', '</script>'), '<style', '</style>')
  for (const m of body.matchAll(/>([^<]+)</g)) {
    assert.equal(m[1].trim(), '', `literal text in markup: ${m[1].trim()}`)
  }
  assert.doesNotMatch(body, /\splaceholder="/)
  assert.doesNotMatch(cut(html, '<!--', '-->'), /\p{Script=Han}/u)
  for (const f of ['web/panel.js', 'web/citations.js', 'web/i18n.js']) {
    assert.doesNotMatch(read(f).replace(/^\s*\/\/.*$/gm, ''), /\p{Script=Han}/u, f)
  }
})

test('styles use host --awd-* tokens only: no hex, rgb/hsl or named colours', () => {
  const css = (html.match(/<style>([^]*?)<\/style>/) || [])[1]
  assert.ok(css)
  assert.doesNotMatch(css, /#[0-9a-f]{3,8}\b/i)
  assert.doesNotMatch(css, /\b(rgb|rgba|hsl|hsla|oklch)\(/i)
  assert.doesNotMatch(css, /:\s*(white|black|red|blue|green|gray|grey)\b/i)
  for (const m of css.matchAll(/var\((--[\w-]+)/g)) assert.match(m[1], /^--awd-/)
})

test('panel language follows the host: exact, same language, then en-US; missing keys stay visible', () => {
  const ctx = {}
  vm.runInNewContext(read('web/i18n.js'), ctx)
  const { pickLocale, translate } = ctx.PanelI18n
  assert.equal(pickLocale('zh-CN', tables), 'zh-CN')
  assert.equal(pickLocale('zh-TW', tables), 'zh-CN')
  assert.equal(pickLocale('en-GB', tables), 'en-US')
  assert.equal(pickLocale('ar-SA', tables), 'en-US')
  assert.equal(pickLocale(undefined, tables), 'en-US')
  assert.equal(translate(tables, 'zh-CN', 'ui.loaded', { count: 3, file: 'a.bib' }), '已从 a.bib 载入 3 条。')
  assert.equal(translate(tables, 'en-US', 'ui.genericError', { code: 'x' }), 'Failed: x {message}')
  assert.equal(translate(tables, 'zh-CN', 'ui.nope'), 'ui.nope')
})

test('manifest: web plugin with file_read + editor only, no network, SDK copy byte-identical', () => {
  const m = JSON.parse(read('manifest.json'))
  assert.equal(m.frontendEntry, 'web/index.html')
  assert.deepEqual(m.permissions, ['file_read', 'editor'])
  assert.deepEqual(readFileSync(join(root, 'web/awd-plugin-sdk.js')), readFileSync(join(root, '../../sdk/plugin-sdk/awd-plugin-sdk.js')))
})
