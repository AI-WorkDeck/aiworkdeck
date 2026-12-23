// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Main-process texts name the brand with tokens (brand/README.md, "Tokens in texts").
const test = require('node:test')
const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const ROOT = path.join(__dirname, '../..')
const { upstreamNotice } = require('../../brand/tools/lib/brand.cjs').resolveBrand(require('../../brand/tools/lib/brand.cjs').loadBrand())
const DEFAULT_NAMES = /ai\s?workdeck|gong fu|公富/i

/** Menu and About window in all 20 interface languages, as the given brand shows them. */
function texts(t, brand) {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brand-texts-'))
  t.after(() => fs.rmSync(home, { recursive: true, force: true }))
  const env = { ...process.env, AWD_BRAND_DIR: path.join(ROOT, 'brand/fixtures', brand) }
  const out = execFileSync(process.execPath, [path.join(ROOT, 'brand/tools/snapshots/desktop-probe.cjs'), ROOT, home], { env, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 })
  return JSON.parse(out).strings
}

test('another brand: menu and About name only that brand, in every language', (t) => {
  const strings = texts(t, 'acme')
  assert.equal(Object.keys(strings).length, 20)
  const all = JSON.stringify(strings)
  assert.doesNotMatch(upstreamNotice ? all.replaceAll(upstreamNotice, '') : all, DEFAULT_NAMES)
  assert.doesNotMatch(all, /\[\[/, 'every token has a value')
  assert.equal(strings['app/zh-CN'].aboutTitle, '关于 顶点案头')
  assert.equal(strings['app/zh-TW'].aboutTitle, '關於 頂點案頭')
  assert.match(strings['app/zh-CN'].about, /<p class="second-line">虚构的测试品牌<\/p>/)
  assert.match(strings['app/ko-KR'].about, /애크미 데스크/)
  assert.equal(strings['app/de-DE'].aboutTitle, 'About Acme Desk', 'a language this brand does not offer falls back to English')
})

test('another brand: About shows its own copyright line, the notice of the original project, and no trademark claim', (t) => {
  for (const brand of ['acme', 'onesite']) {
    for (const [locale, { about }] of Object.entries(texts(t, brand))) {
      assert.match(about, /<p>© 2026 [^<]+</, `${brand} ${locale}`)
      assert.doesNotMatch(upstreamNotice ? about.replace(upstreamNotice, '') : about, /contributors|贡献者|貢獻者|trademark|商标|商標/i, `${brand} ${locale}`)
      if (upstreamNotice) assert.equal(about.split(upstreamNotice).length, 2, `${brand} ${locale}`)
    }
  }
})

test('the packaged brand holds no prices: an update inside the app could not change them', () => {
  const { loadBrand } = require('../../brand/tools/lib/brand.cjs')
  const { packagedBrand } = require('../electron-builder.config.cjs')
  assert.ok(!('pricing' in packagedBrand({ ...loadBrand(), pricing: { cn: {} } }, {})))
})

test('a brand without a source address shows no legal links and no text that points to them', (t) => {
  const { about } = texts(t, 'onesite')['app/en-US']
  assert.doesNotMatch(about, /<nav|href=|[Tt]rademark/)
  assert.match(about, /ABSOLUTELY NO WARRANTY/)
})

test('the start-failure sentence uses the inflected name where a language needs it', () => {
  const { COMPONENT_START_FAILED } = require('../main/component-start-error')
  const { brandText } = require('../main/brand')
  assert.match(brandText(COMPONENT_START_FAILED['tr-TR'], 'tr-TR'), /AI WorkDeck'i yeniden/)
  assert.match(brandText(COMPONENT_START_FAILED['ko-KR'], 'ko-KR'), /AI WorkDeck을 다시/)
})
