// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { createRequire } from 'node:module'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import test from 'node:test'
import * as esm from '../lib/brand.mjs'
import { brandValues } from '../lib/scan.mjs'
import * as tokens from '../lib/tokens.mjs'

const cjs = createRequire(import.meta.url)('../lib/brand.cjs')
const ACME = path.join(esm.KIT_DIR, 'fixtures', 'acme')
const read = (f) => fs.readFileSync(path.join(esm.KIT_DIR, f), 'utf8')

test('both module forms export the same names, and the token code is the same text', () => {
  assert.deepEqual(Object.keys(esm).sort(), Object.keys(cjs).sort())
  const body = (f) => read(`tools/lib/${f}`).replace(/^(module\.exports = |export ).*$/m, '')
  assert.equal(body('tokens.mjs'), body('tokens.cjs'))
  assert.equal(tokens.resolveTokens('[[brand]]', { brand: 'x' }), 'x')
})

test('AWD_BRAND_DIR picks the brand; unset means the default brand', () => {
  assert.equal(esm.loadBrand({ env: {} }).id, 'aiworkdeck')
  assert.equal(esm.loadBrand({ env: {} }).isDefault, true)
  const acme = esm.loadBrand({ env: { AWD_BRAND_DIR: ACME } })
  assert.equal(acme.id, 'acme')
  assert.equal(acme.isDefault, false)
  assert.throws(() => esm.brandDir({ AWD_BRAND_DIR: 'brand/acme' }), /absolute path/)
})

test('names, forms, company and site values reach the tokens', () => {
  const acme = esm.loadBrand({ dir: ACME, env: {} })
  const say = (text, locale, site) => esm.resolveTokens(text, esm.tokenValues(acme, locale, site))
  assert.equal(say("[[brand:loc]] [[brand:rel]]", 'tr-TR'), "Acme Desk'te Acme Desk'teki")
  assert.equal(say('[[brand:subj]] [[brand:dir]]', 'ko'), '애크미 데스크가 애크미 데스크로')
  assert.equal(say('[[brand]] [[brand.short]] [[company]]', 'zh-Hans'), '顶点案头 顶点 顶点测试有限公司')
  assert.equal(say('[[company]] {code} [[support.email]] [[web.host]]', 'de-DE', 'intl'), 'Acme Testing Ltd {code} help@acmedesk.test www.acmedesk.test')
  assert.equal(say('[[source.url]]', 'en-US'), '', 'acme names no source address')
  assert.deepEqual(['zh-CN', 'zh-TW', 'tr-TR'].map((l) => say('[[brand.tagline]]', l)), ['测试品牌的案头', '測試品牌的案頭', 'The desk for testing.'])
  const one = esm.loadBrand({ dir: path.join(esm.KIT_DIR, 'fixtures', 'onesite'), env: {} })
  assert.equal(esm.tokenValues(one, 'zh-TW')['brand.tagline'], one.copy.copy.tagline.zh, 'without a Traditional text zh-TW shows the Chinese one')
  assert.equal(say('[[brand:comp]]-Konto', 'de'), 'Acme-Desk-Konto')
  assert.equal(say('~/[[data.dir]]/logs', 'en-US'), '~/.acmedesk/logs')
  assert.equal(say('localhost:[[desktop.port]]/mcp', 'en-US'), 'localhost:5469/mcp')
  assert.equal(esm.resolveTokens('[[desktop.port]]', esm.tokenValues(esm.loadBrand({ env: {} }), 'en-US')), '5269')
  assert.equal(esm.resolveTokens('[[data.dir]]', esm.tokenValues(esm.loadBrand({ env: {} }), 'zh-CN')), '.aiworkdeck')
  assert.throws(() => say('[[brand:acc]]', 'en-US'), /\[\[brand:acc\]\] has no value; add forms\.acc .* brand\.json/)
  assert.equal(say('[[wiki link]] stays', 'en-US'), '[[wiki link]] stays')
})

test('a site with a company of its own names that one, and only that one', () => {
  const def = esm.loadBrand({ env: {} })
  const company = (locale, site) => esm.tokenValues(def, locale, site).company
  const [gongFu, us] = ['BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED', 'Zhen Shan Mei Grace Legacy US Limited']
  assert.deepEqual(['zh-CN', 'zh-TW', 'en-US', 'de-DE'].map((l) => company(l, 'intl')), [us, us, us, us], 'it has no Chinese name')
  assert.deepEqual(['zh-CN', 'en-US'].map((l) => company(l, 'cn')), ['北京公富信息技术有限公司', gongFu])
  assert.equal(company('en-US'), gongFu, 'without a site the default one, cn, counts')
  assert.equal(esm.tokenValues(def, 'en-US', 'intl')['company.short'], us, 'no short name given')
  assert.equal(esm.resolveBrand(def).tokens.intl['zh-CN'].company, us)
  const values = (loaded) => brandValues(loaded).filter((v) => v.key.startsWith('sites.') && v.key.includes('.company.'))
  assert.ok(['Zhen Shan Mei Grace Legacy US Limited', '10745170', '8 The Green, STE A, Dover, DE 19901, USA'].every((v) => values(def).some((x) => x.value === v)), 'the checks for other brands look for it')
  const acme = esm.loadBrand({ dir: ACME, env: {} })
  assert.deepEqual(['cn', 'intl'].map((s) => esm.tokenValues(acme, 'en-US', s).company), ['Acme Testing Ltd', 'Acme Testing Ltd'])
  assert.deepEqual(values(acme), [])
})

test('site tokens name every site, and are empty when the brand has no such site', () => {
  const sites = (dir) => {
    const t = esm.tokenValues(esm.loadBrand({ dir, env: {} }), 'en-US')
    return ['web.cn', 'web.intl', 'web.us', 'web.backends', 'support.main', 'source.url'].map((k) => t[k])
  }
  assert.deepEqual(sites(esm.DEFAULT_BRAND_DIR), ['aiworkdeck.com', 'workdeck.ai', 'aiworkdeck.us', 'addin.aiworkdeck.com / addin.workdeck.ai', 'hi@aiworkdeck.com', 'https://github.com/AI-WorkDeck/aiworkdeck'])
  assert.deepEqual(sites(ACME), ['acmedesk.example', 'acmedesk.test', '', 'api.acmedesk.example / api.acmedesk.test', 'help@acmedesk.example', ''])
  assert.deepEqual(sites(path.join(esm.KIT_DIR, 'fixtures', 'onesite')), ['solodesk.example', '', '', 'api.solodesk.example', 'care@solodesk.example', ''])
})

test('resolveBrand is plain JSON and holds keys, copy and tokens for each site and language', () => {
  const brand = esm.resolveBrand(esm.loadBrand({ env: {} }))
  assert.deepEqual(JSON.parse(JSON.stringify(brand)), brand)
  assert.deepEqual(Object.keys(brand.tokens), ['cn', 'intl'])
  assert.equal(Object.keys(brand.tokens.cn).length, 20)
  assert.equal(brand.tokens.intl['ja-JP']['support.email'], 'hi@workdeck.ai')
  assert.equal(brand.keys.registry.length, brand.trust.registryKeys.length)
  assert.deepEqual(brand.keys.pack, brand.keys.registry)
  assert.match(brand.keys.update, /^-----BEGIN PUBLIC KEY-----/)
  assert.match(brand.keys.updateNext, /^-----BEGIN PUBLIC KEY-----/)
  assert.notEqual(brand.keys.updateNext, brand.keys.update)
  assert.equal(esm.resolveBrand(esm.loadBrand({ env: { AWD_BRAND_DIR: path.join(esm.KIT_DIR, 'fixtures', 'acme') } })).keys.updateNext, null, 'optional')
})

test('TODO values stop a build and show as TODO in a draft', () => {
  const dir = fs.mkdtempSync(path.join(fs.realpathSync(process.env.TMPDIR || '/tmp'), 'brand-'))
  try {
    fs.cpSync(ACME, dir, { recursive: true })
    const file = path.join(dir, 'brand.json')
    fs.writeFileSync(file, fs.readFileSync(file, 'utf8').replace('"short": "Acme"', '"short": "TODO ask"'))
    assert.throws(() => esm.loadBrand({ dir, env: {} }), /TODO values.*name\.short/)
    assert.equal(esm.loadBrand({ dir, env: { AWD_BRAND_DRAFT: '1' } }).brand.name.short, 'TODO')
  } finally { fs.rmSync(dir, { recursive: true }) }
})

test('the default brand equals the source files that still decide', () => {
  const { brand, palette, theme, copy } = esm.loadBrand({ env: {} })
  const repo = path.resolve(esm.KIT_DIR, '..')
  const palettePath = path.join(repo, 'design/tokens/awd-palette.json')
  if (fs.existsSync(palettePath)) {
    const old = JSON.parse(fs.readFileSync(palettePath, 'utf8'))
    for (const k of ['version', 'roles', 'frozen', 'contrast']) assert.deepEqual(palette[k], old[k], k)
    assert.deepEqual(palette.logo, old.brand)
  }
  const copyPath = path.join(repo, 'design/copy/brand-copy.json')
  if (fs.existsSync(copyPath)) {
    const { brand: name, ...old } = JSON.parse(fs.readFileSync(copyPath, 'utf8')).copy
    const withoutTraditional = JSON.parse(JSON.stringify(copy.copy, (k, v) => (k === 'zh-Hant' ? undefined : v)))
    assert.deepEqual(withoutTraditional, old)
    assert.deepEqual(name, { zh: brand.name.full, en: brand.name.full })
  }
  assert.equal(theme.radius.lg, 10)
})

test('the Traditional Chinese copy is what the app shows today', async () => {
  const texts = JSON.parse(read('fixtures/golden/frontend/strings.json'))['zh-TW/onboarding']
  const file = path.resolve(esm.KIT_DIR, '../frontend/src/locales/zh-TW/onboarding.js')
  const now = (await import(pathToFileURL(file).href)).default.unlock.brand
  const { copy } = esm.loadBrand({ env: {} }).copy
  const t = (v) => v['zh-Hant']
  assert.deepEqual([t(copy.tagline), t(copy.lead), t(copy.sourcesCaption), t(copy.valueStatement)], ['tagline', 'lead', 'sourcesCaption', 'valueStatement'].map((k) => texts[`unlock.brand.${k}`]))
  // The other lines do not name the brand, so they are compared while the app still has them as texts.
  const shown = now
  if (JSON.stringify(shown).includes('[[')) return
  assert.deepEqual([t(copy.edition), t(copy.tagline), t(copy.tagline.accent), t(copy.lead), t(copy.sourcesCaption), t(copy.valueStatement)], [shown.edition, shown.tagline, shown.taglineAccent, shown.lead, shown.sourcesCaption, shown.valueStatement])
  for (const s of copy.sources) assert.equal(t(s), shown.sources[s.key], s.key)
})

test('palette.web holds what the website renders today', () => {
  const css = JSON.parse(read('fixtures/golden/website/css.json'))[':root']
  const { light, dark } = esm.loadBrand({ env: {} }).palette.web.roles
  const map = {
    'king-forest': light.accent, 'king-forest-darker': light['accent-hover'], 'king-forest-lighter': dark.accent, 'king-forest-lightest': light['accent-soft'],
    'king-mint': light.mint, 'king-bamboo': light.bamboo, 'king-gold': light.gold, 'king-gold-line': light['gold-line'], 'king-gold-text': light['gold-text'], 'king-gold-soft': light['gold-soft'],
    'neutral-white': light.surface, 'neutral-dark-bg': dark.surface, 'neutral-gray-dark': light.text, 'neutral-gray-medium': light['text-2'], 'neutral-gray-faint': light['text-3'], 'neutral-gray-light': light['surface-3'], 'neutral-gray-pale': light.bg,
    'border-strong': light['border-strong'], 'accent-hover': light['accent-hover'], danger: light.danger, 'danger-text': light['danger-text'], 'danger-soft': light['danger-soft'], 'warning-text': light['warning-text'], 'warning-soft': light['warning-soft'],
  }
  for (const [name, value] of Object.entries(map)) assert.equal(value, css[`--${name}`], name)
})

test('prices, edition and lockup per language', () => {
  const [def, acme, onesite] = ['aiworkdeck', 'fixtures/acme', 'fixtures/onesite'].map((d) => esm.loadBrand({ dir: path.join(esm.KIT_DIR, d), env: {} }))
  assert.equal(def.pricing.cn.pro.monthly, 14900)
  assert.deepEqual([onesite.pricing, esm.resolveBrand(onesite).pricing], [null, null])
  assert.deepEqual(esm.resolveBrand(acme).pricing, acme.pricing)
  assert.deepEqual(['zh-CN', 'zh-TW', 'de-DE'].map((l) => esm.tokenValues(def, l)['brand.edition']), ['社区版', '社群版', 'Community Edition'])
  const lockup = (b, ...args) => path.basename(esm.lockupPath(b, ...args))
  assert.deepEqual([lockup(acme, 'zh-CN'), lockup(acme, 'en'), lockup(acme, 'en-US', { onDark: true }), lockup(acme, 'zh-CN', { onDark: true })], ['lockup.png', 'lockup-en.png', 'lockup-en-dark.png', 'lockup-dark.png'])
  assert.equal(lockup(onesite, 'en-US', { onDark: true }), 'lockup.png')
})
