// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { createRequire } from 'node:module'
import path from 'node:path'
import test from 'node:test'
import * as esm from '../lib/brand.mjs'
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
  assert.throws(() => say('[[brand:acc]]', 'en-US'), /has no value/)
  assert.equal(say('[[wiki link]] stays', 'en-US'), '[[wiki link]] stays')
})

test('resolveBrand is plain JSON and holds keys, copy and tokens for each site and language', () => {
  const brand = esm.resolveBrand(esm.loadBrand({ env: {} }))
  assert.deepEqual(JSON.parse(JSON.stringify(brand)), brand)
  assert.deepEqual(Object.keys(brand.tokens), ['cn', 'intl'])
  assert.equal(Object.keys(brand.tokens.cn).length, 20)
  assert.equal(brand.tokens.intl['ja-JP']['support.email'], 'hi@workdeck.ai')
  assert.equal(brand.keys.registry.length, 2)
  assert.deepEqual(brand.keys.pack, brand.keys.registry)
  assert.match(brand.keys.update, /^-----BEGIN PUBLIC KEY-----/)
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
    assert.deepEqual(copy.copy, old)
    assert.deepEqual(name, { zh: brand.name.full, en: brand.name.full })
  }
  assert.equal(theme.radius.lg, 10)
})
