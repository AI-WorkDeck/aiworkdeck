// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { DEFAULT_BRAND_DIR, KIT_DIR, loadBrand } from '../lib/brand.mjs'
import { checkSchema } from '../lib/schema.mjs'
import { registryKeyErrors, validateBrand } from '../validate.mjs'

const ACME = path.join(KIT_DIR, 'fixtures', 'acme')

/** Validates a changed copy of acme and returns the errors as one text. */
function broken(change, options) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-'))
  try {
    fs.cpSync(ACME, dir, { recursive: true })
    const edit = (name, fn) => {
      const file = path.join(dir, name)
      const json = JSON.parse(fs.readFileSync(file, 'utf8'))
      fn(json)
      fs.writeFileSync(file, JSON.stringify(json))
    }
    change({ dir, edit, write: (rel, data) => fs.writeFileSync(path.join(dir, rel), data) })
    return validateBrand(dir, options).errors.join('\n')
  } finally { fs.rmSync(dir, { recursive: true }) }
}

test('the default brand and both test brands are ready for release', () => {
  assert.deepEqual(validateBrand(DEFAULT_BRAND_DIR).errors, [])
  assert.deepEqual(validateBrand(ACME).errors, [])
  assert.deepEqual(validateBrand(path.join(KIT_DIR, 'fixtures', 'onesite')).errors, [])
})

test('a checkout copy of fixtures/onesite passes release validation, but editing it into another brand still requires replacing placeholder logos', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-onesite-copy-'))
  try {
    const copy = path.join(tmp, 'brand', 'fixtures', 'onesite')
    fs.cpSync(path.join(KIT_DIR, 'fixtures', 'onesite'), copy, { recursive: true })
    assert.deepEqual(validateBrand(copy).errors, [])
    const file = path.join(copy, 'brand.json')
    const edited = JSON.parse(fs.readFileSync(file, 'utf8'))
    edited.name.ascii = 'MyRealDesk'
    fs.writeFileSync(file, JSON.stringify(edited))
    assert.match(validateBrand(copy).errors.join('\n'), /logo\/mark\.png: is still the placeholder picture/)
  } finally { fs.rmSync(tmp, { recursive: true }) }
})

test('secrets are refused', () => {
  const word = ['PRIVATE', 'KEY'].join(' ')
  assert.match(broken(({ write }) => write('keys/update.pub.pem', `-----BEGIN ${word}-----\nx\n-----END ${word}-----\n`)), /contains the words PRIVATE KEY/)
  assert.match(broken(({ write }) => write('logo/note.txt', Buffer.from(word, 'utf16le'))), /note\.txt: contains the words PRIVATE KEY/)
  assert.match(broken(({ write }) => write('store/release.jks', 'x')), /release\.jks: this file type can hold a secret/)
  assert.match(broken(({ write }) => write('.env', 'A=1')), /\.env: this file type/)
})

test('a missing grammar form is named', () => {
  assert.match(broken(({ edit }) => edit('brand.json', (b) => { delete b.name.locales['tr-TR'].forms.loc })), /name\.locales\.tr-TR\.forms\.loc: is missing/)
  assert.equal(broken(({ edit }) => edit('brand.json', (b) => { delete b.name.locales['tr-TR']; b.features.locales = ['en-US', 'zh-CN'] })), '', 'languages that are not offered need no forms')
})

test('values of the default brand are refused', () => {
  const change = (fn) => broken(({ edit }) => edit('brand.json', fn))
  assert.match(change((b) => { b.ids.ports[1] = 5269 }), /ids\.ports\.1: "5269" belongs to the default brand/)
  assert.match(change((b) => { b.ids.dataDirName = '.aiworkdeck' }), /ids\.dataDirName/)
  assert.match(change((b) => { b.sites.cn.hosts.registry = 'https://other.aiworkdeck.com/api' }), /sites\.cn\.hosts\.registry: .* is an address of the default brand/)
  assert.match(change((b) => { b.update.manifestUrls.default.push('https://github.com/AI-WorkDeck/aiworkdeck/releases/latest/download/manifest.json') }), /update\.manifestUrls\.default\.1/)
  assert.match(change((b) => { b.id = 'aiworkdeck' }), /choose another id/)
  assert.match(broken(({ dir }) => fs.copyFileSync(path.join(DEFAULT_BRAND_DIR, 'keys/update.pub.pem'), path.join(dir, 'keys/update.pub.pem'))), /is the default brand's key update\.pub\.pem/)
  assert.match(broken(({ dir, edit }) => {
    fs.copyFileSync(path.join(DEFAULT_BRAND_DIR, 'keys/update.pub.pem'), path.join(dir, 'keys/update-next.pub.pem'))
    edit('brand.json', (b) => { b.update.nextPublicKey = 'keys/update-next.pub.pem' })
  }), /is the default brand's key update\.pub\.pem/)
  assert.match(change((b) => { b.update.nextPublicKey = 'keys/update-next.pub.pem' }), /update\.nextPublicKey/, 'the file is missing')
})

test('an id that is a word for test versions is refused: 0.98.0-rc.1 must stay older than 0.98.0', () => {
  for (const id of ['rc', 'beta', 'alpha2', 'preview']) assert.match(broken(({ edit }) => edit('brand.json', (b) => { b.id = id })), /is a word for test versions/, id)
  for (const id of ['rcdesk', 'my-beta-firm']) assert.doesNotMatch(broken(({ edit }) => edit('brand.json', (b) => { b.id = id })), /test versions/, id)
})

test('a URL scheme is reserved: no app registers one yet', () => {
  assert.match(broken(({ edit }) => edit('brand.json', (b) => { b.ids.urlScheme = 'acmedesk' })), /ids\.urlScheme: reserved/)
})

test('firm portals are host plus path, and never ours in another brand', () => {
  const portal = (v) => broken(({ edit }) => edit('brand.json', (b) => { b.sites.cn.hosts.firmPortals = [v] }))
  assert.equal(portal('portal.acmedesk.example/all'), '')
  for (const v of ['https://portal.acmedesk.example/all', '*.acmedesk.example/all', 'portal.acmedesk.example/all?x=1', 'portal.acmedesk.example', 'portal.acmedesk.example/', 'portal.acmedesk.example/a/../b', 'portal.acmedesk.example/*']) assert.match(portal(v), /firmPortals\[0\].*does not match/, v)
  for (const v of ['aifirm.aiworkdeck.com/all', 'new.aiworkdeck.com/x', 'x.workdeck.ai/y']) assert.match(portal(v), /hosts\.firmPortals\.0: .* default brand/, v)
})

test('file download hosts are bare host names, and never ours in another brand', () => {
  const host = (v) => broken(({ edit }) => edit('brand.json', (b) => { b.sites.cn.hosts.fileDownloads = [v] }))
  assert.equal(host('files-dl.acmedesk.example'), '')
  for (const v of ['https://files-dl.acmedesk.example', 'files-dl.acmedesk.example/', 'files-dl.acmedesk.example:443', '*.acmedesk.example', 'Files.acmedesk.example', '10.0.0.1', 'localhost']) assert.match(host(v), /fileDownloads\[0\].*does not match/, v)
  assert.match(host('files-dl.aiworkdeck.com'), /hosts\.fileDownloads\.0: .* default brand/)
})

test('marketplace keys of the default brand equal the trusted ones: none lost, none left over', () => {
  const { registryKeys } = JSON.parse(fs.readFileSync(path.join(DEFAULT_BRAND_DIR, 'brand.json'), 'utf8')).trust
  const pem = (dir, rel) => fs.readFileSync(path.join(dir, rel), 'utf8').trim().split('\n').map((l) => `      ${l}`).join('\n')
  const yml = (pems) => `ai:\n  plugins:\n    registry-public-key: |\n${pems.join('\n')}\n\n  packs:\n    dir: packs\n`
  const ours = registryKeys.map((k) => pem(DEFAULT_BRAND_DIR, k))
  const check = (pems) => registryKeyErrors(DEFAULT_BRAND_DIR, registryKeys, yml(pems))
  assert.deepEqual(check(ours), [])
  assert.match(check([...ours, pem(ACME, 'keys/registry.pub.pem')]).join(), /lacks the key/)
  assert.match(check(ours.slice(1)).join(), /is not trusted by/)
  assert.deepEqual(registryKeyErrors(DEFAULT_BRAND_DIR, registryKeys, 'ai:\n  plugins:\n    registry-public-key: ${brand.keys.registry}\n'), [], 'nothing to compare once the backend reads the brand')
})

test('missing files, unknown keys, wrong types and open items are named', () => {
  assert.match(broken(({ dir }) => fs.rmSync(path.join(dir, 'logo/mark.png'))), /assets\.logo\.mark: logo\/mark\.png does not exist/)
  assert.match(broken(({ dir }) => fs.rmSync(path.join(dir, 'legal/intl/en-US/terms.md'))), /legal\/intl\/en-US\/terms\.md: is missing/)
  assert.match(broken(({ edit }) => edit('brand.json', (b) => { b.colour = 'red' })), /brand\.json colour: is not a known key/)
  assert.match(broken(({ edit }) => edit('brand.json', (b) => { b.update.enabled = 'yes' })), /update\.enabled: must be boolean/)
  assert.match(broken(({ edit }) => edit('palette.json', (p) => { delete p.roles.dark })), /roles\.dark: is missing/)
  assert.match(broken(({ write }) => write('legal/cn/zh-CN/terms.md', '[[brnad]]')), /unknown token \[\[brnad\]\]/)
  const todo = ({ edit }) => edit('brand.json', (b) => { b.contact.supportEmail = 'TODO ask them' })
  assert.match(broken(todo), /open item: brand\.json contact\.supportEmail: TODO ask them/)
  assert.equal(broken(todo, { draft: true }), '')
})

test('an optional group is complete or absent', () => {
  const theme = (fn) => broken(({ edit }) => edit('theme.json', fn))
  assert.match(theme((t) => { delete t.radius.mobile.field }), /theme\.json radius\.mobile\.field: is missing/)
  assert.equal(theme((t) => { delete t.radius.mobile }), '')
  for (const bad of [12.5, -1, 10000]) assert.match(theme((t) => { t.radius.mobile.md = bad }), /theme\.json radius\.mobile\.md: /, `${bad}`)
  assert.equal(theme((t) => { t.radius.mobile.sm = 0; t.radius.mobile.pill = 9999; t.radius.md = 7.5 }), '')
  assert.match(theme((t) => { delete t.shadows.card }), /theme\.json shadows\.card: is missing/)
  assert.match(theme((t) => { delete t.shadows.card.dark }), /shadows\.card\.dark: is missing/)
  assert.equal(theme((t) => { delete t.shadows }), '')
  assert.equal(theme((t) => { delete t.glass }), '')
  assert.match(theme((t) => { delete t.glass.blur.clear }), /theme\.json glass\.blur\.clear: is missing/)
  assert.match(theme((t) => { delete t.glass.tint.float.dark }), /glass\.tint\.float\.dark: is missing/)
  assert.match(theme((t) => { t.fonts.mobile = { sans: 'serif' } }), /theme\.json fonts\.mobile\.mono: is missing/)
  assert.match(broken(({ edit }) => edit('palette.json', (p) => { delete p.mobile.L.track })), /palette\.json mobile\.L\.track: is missing/)
})

test('the default brand must have the texts of every shop; another brand gets a note', () => {
  const copy = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-'))
  try {
    fs.cpSync(DEFAULT_BRAND_DIR, copy, { recursive: true })
    const check = () => validateBrand(copy, { defaultDir: copy }).errors.join('\n')
    assert.equal(check(), '')
    fs.rmSync(path.join(copy, 'store/googleplay/en-US/title.txt'))
    assert.match(check(), /store\/googleplay\/en-US\/title\.txt: is missing/)
    fs.rmSync(path.join(copy, 'store/appstore'), { recursive: true })
    assert.match(check(), /store\/appstore\/: has no store texts/)
  } finally { fs.rmSync(copy, { recursive: true }) }
  const other = path.join(copy + '-acme')
  try {
    fs.cpSync(ACME, other, { recursive: true })
    fs.rmSync(path.join(other, 'store/harmony'), { recursive: true })
    const { errors, notes } = validateBrand(other)
    assert.deepEqual(errors, [])
    assert.match(notes.join('\n'), /store\/harmony\/: has no store texts/)
  } finally { fs.rmSync(other, { recursive: true, force: true }) }
})

test('contrast is recomputed, for the website colours too', () => {
  assert.match(broken(({ edit }) => edit('palette.json', (p) => { p.roles.light['text-2'] = '#CCCCCC' })), /contrast light\/text-2-on-bg: declared .* is 1\./)
  assert.match(broken(({ edit }) => edit('palette.json', (p) => { p.web = { roles: { light: { ...p.roles.light, accent: '#999999' } }, contrast: { 'light/accent-on-bg': 2.5 } } })), /web\.contrast light\/accent-on-bg/)
})

test('the source block is optional', () => {
  assert.equal(JSON.parse(fs.readFileSync(path.join(ACME, 'brand.json'), 'utf8')).source, undefined)
  assert.equal(broken(({ edit }) => edit('brand.json', (b) => { b.source = { url: 'https://code.example/acme' } })), '')
})

test('a schema keyword without an implementation is an error', () => {
  assert.throws(() => checkSchema({}, { oneOf: [] }, 1), /does not implement/)
})

test('pricing.json is optional, and wrong prices are named', () => {
  const change = (fn) => broken(({ edit }) => edit('pricing.json', fn))
  assert.equal(broken(({ dir }) => fs.rmSync(path.join(dir, 'pricing.json'))), '')
  assert.equal(change((p) => { delete p.intl; p.cn = { topUp: p.cn.topUp } }), '', 'every block counts by itself')
  assert.match(change((p) => { p.cn.pro.monthly = 88.5 }), /pricing\.json cn\.pro\.monthly: must be integer/)
  assert.match(change((p) => { p.cn.pro.monthly = 1000001 }), /cn\.pro\.monthly: is above 1000000/)
  assert.match(change((p) => { p.cn.pro.intro = p.cn.pro.monthly }), /cn\.pro\.intro: must be below monthly/)
  assert.match(change((p) => { p.cn.pro.credits.weekly = 99999999 }), /cn\.pro\.credits\.weekly: must not be above/)
  assert.match(change((p) => { p.intl.topUp.amounts.reverse() }), /intl\.topUp\.amounts: must be in rising order/)
  assert.match(change((p) => { p.cn.marketplace.authorPercent = 101 }), /authorPercent: is above 100/)
  assert.match(change((p) => { p.cn.yearly = 1 }), /cn\.yearly: is not a known key/)
  assert.match(broken(({ edit, write }) => { write('pricing.json', '{"cn":{"topUp":{"amounts":[1]}}}'); edit('brand.json', (b) => { b.sites.cn.enabled = false; b.sites.default = 'intl' }) }), /pricing\.json cn: the site is not enabled/)
  assert.match(broken(({ write }) => write('pricing.json', '{')), /pricing\.json: /)
})

test('a language with its own lockup needs one for dark backgrounds when the brand has one', () => {
  const logo = (fn) => broken(({ edit }) => edit('brand.json', (b) => fn(b.assets.logo)))
  assert.match(logo((l) => { delete l.locales['en-US'].lockupOnDark }), /logo\.locales\.en-US\.lockupOnDark: is missing/)
  assert.match(logo((l) => { l.locales['en-US'].lockup = 'logo/none.png' }), /logo\/none\.png does not exist/)
  assert.match(logo((l) => { l.locales['xx-XX'] = l.locales['en-US'] }), /"xx-XX" is not one of the languages/)
})

test('the default brand cannot lose its prices by accident', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-'))
  try {
    const dir = path.join(tmp, 'aiworkdeck')
    const file = path.join(dir, 'pricing.json')
    fs.cpSync(DEFAULT_BRAND_DIR, dir, { recursive: true })
    const good = fs.readFileSync(file, 'utf8')
    const errors = () => validateBrand(dir, { defaultDir: dir }).errors.join('\n')
    assert.equal(errors(), '')
    const without = (site, unlock) => { const p = JSON.parse(good); delete p[site].unlocks[unlock]; fs.writeFileSync(file, JSON.stringify(p)) }
    without('intl', 'stage.unlimited')
    assert.match(errors(), /pricing\.json intl\.unlocks\.stage\.unlimited: is missing; without it the default brand would lose this limit/)
    assert.throws(() => loadBrand({ dir, env: {} }), /intl\.unlocks\.stage\.unlimited/)
    fs.writeFileSync(file, good.slice(0, 100))
    assert.match(errors(), /pricing\.json: /)
    assert.throws(() => loadBrand({ dir, env: {} }), /pricing\.json/)
    fs.rmSync(file)
    assert.match(errors(), /pricing\.json cn\.unlocks\.clipboard\.unlimited: is missing/)
    assert.throws(() => loadBrand({ dir, env: {} }), /pricing\.json cn\.unlocks\.clipboard\.unlimited/)
  } finally { fs.rmSync(tmp, { recursive: true }) }
})

test('review 5: one rule for product ids, the strictest of the shops', () => {
  const change = (fn) => broken(({ edit }) => edit('pricing.json', fn))
  const id = (n) => 'a'.repeat(n)
  const put = (shop, name, amount = 700) => change((p) => { p.cn.topUp.products = { [shop]: { [name]: amount } } })
  for (const shop of ['appstore', 'googleplay', 'wxvp']) {
    assert.equal(put(shop, id(40)), '', `${shop}: 40 characters`)
    assert.match(put(shop, id(41)), new RegExp(`topUp\\.products\\.${shop}\\.a{41}: is not a valid key here`), `${shop}: 41 characters`)
    for (const bad of ['Credits.50', 'credits-50', '.credits', '_credits']) assert.match(put(shop, bad), /is not a valid key here/, `${shop}: ${bad}`)
  }
  assert.equal(put('googleplay', 'credits.usd.7'), '')
  assert.match(put('wxvp', 'credits.cny.7'), /is not a valid key here/, 'WeChat takes no dots')
  assert.match(put('wxvp', 'credits', 10001), /is above 10000/, 'WeChat takes 100 yuan at most for one item')
  assert.match(change((p) => { p.cn.pro.products.appstore = id(41) }), /pro\.products\.appstore: .* does not match/)
  assert.match(change((p) => { p.cn.topUp.products.appstore[p.cn.pro.products.appstore] = 700 }), /plus\.monthly\.cny\.88 is the plan and a top-up/)
})

test('review 6: the summary prints every price, also a shop product with two zeros missing', () => {
  // Written by hand, not made with the formatter.
  assert.deepEqual(validateBrand(ACME).prices, [
    'cn    Acme Plus, 30 days: ¥88.00, each of the first three months ¥12.00; 330 credits included, at most 110 in a week',
    'cn    Acme Plus, App Store plus.monthly.cny.88: ¥88.00',
    'cn    top-up, website, desktop app and Android: ¥10.50 for 10.5 credits',
    'cn    top-up, website, desktop app and Android: ¥70.00 for 70 credits',
    'cn    top-up, App Store topup.cny.20: ¥20.00 for 20 credits',
    'cn    top-up, App Store topup.cny.70: ¥70.00 for 70 credits',
    'cn    unlock clipboard.unlimited: ¥6.00',
    'cn    marketplace: 55% for the author, authors may hand in paid items',
    'intl  Acme Plus, 30 days: $13.00; 41 credits included, at most 17 in a week',
    'intl  top-up, website and desktop app: $1.99 for 1.99 credits',
    'intl  top-up, website and desktop app: $16.00 for 16 credits',
    'intl  top-up, website and desktop app: $44.00 for 44 credits',
    'intl  unlock stage.unlimited: $4.50',
    'intl  marketplace: 60% for the author, no paid items from authors',
  ])
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-'))
  try {
    fs.cpSync(ACME, dir, { recursive: true })
    const p = JSON.parse(fs.readFileSync(path.join(dir, 'pricing.json'), 'utf8'))
    p.cn.topUp.products.appstore['topup.cny.70'] = 70
    fs.writeFileSync(path.join(dir, 'pricing.json'), JSON.stringify(p))
    assert.ok(validateBrand(dir).prices.includes('cn    top-up, App Store topup.cny.70: ¥0.70 for 0.7 credits'))
  } finally { fs.rmSync(dir, { recursive: true }) }
})

test('review 6: an empty block is an error, an absent one is not', () => {
  const change = (fn) => broken(({ edit }) => edit('pricing.json', fn))
  for (const [at, fn] of [
    ['cn', (p) => { p.cn = {} }], ['cn.unlocks', (p) => { p.cn.unlocks = {} }], ['cn.pro.products', (p) => { p.cn.pro.products = {} }],
    ['cn.topUp.products', (p) => { p.cn.topUp.products = {} }], ['intl.topUp.products.googleplay', (p) => { p.intl.topUp.products = { googleplay: {} } }],
  ]) assert.match(change(fn), new RegExp(`pricing\\.json ${at.replaceAll('.', '\\.')}: is empty; leave it out`), at)
  assert.match(broken(({ write }) => write('pricing.json', '{}')), /pricing\.json: names no site; leave the file out/)
  assert.equal(change((p) => { delete p.cn.unlocks; delete p.cn.pro.products; delete p.cn.topUp.products }), '')
})

test('review 6: the prices of the default brand are compared with the recorded ones', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-'))
  try {
    const dir = path.join(tmp, 'aiworkdeck')
    const file = path.join(dir, 'pricing.json')
    fs.cpSync(DEFAULT_BRAND_DIR, dir, { recursive: true })
    const good = fs.readFileSync(file, 'utf8')
    const errors = (fn) => { const p = JSON.parse(good); fn(p); fs.writeFileSync(file, JSON.stringify(p)); return validateBrand(dir, { defaultDir: dir }).errors.join('\n') }
    assert.equal(errors(() => {}), '')
    assert.match(errors((p) => { p.cn.topUp.products.appstore['credits.cny.50'] = 50 }), /pricing\.json cn\.topUp\.products\.appstore\.credits\.cny\.50: is 50, recorded is 5000/)
    assert.match(errors((p) => { delete p.cn.pro }), /cn\.pro\.monthly: is missing, recorded is 14900/)
    assert.match(errors((p) => { p.intl.pro.products = { appstore: 'x' } }), /intl\.pro\.products\.appstore: is "x", not recorded/)
    for (const bad of [true, '1990', 0, 19.9]) {
      errors((p) => { p.cn.unlocks['stage.unlimited'] = bad })
      assert.throws(() => loadBrand({ dir, env: {} }), /cn\.unlocks\.stage\.unlimited/, `loader: ${JSON.stringify(bad)}`)
    }
  } finally { fs.rmSync(tmp, { recursive: true }) }
})
