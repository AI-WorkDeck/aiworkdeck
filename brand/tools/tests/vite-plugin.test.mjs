// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { DEFAULT_BRAND_DIR, KIT_DIR, assetPath, loadBrand } from '../lib/brand.mjs'
import brandPlugin, { brandMessages, signInCopy } from '../vite-plugin-brand.mjs'

const REPO = path.resolve(KIT_DIR, '..')
const ACME = path.join(KIT_DIR, 'fixtures/acme')
const read = (rel) => fs.readFileSync(path.join(REPO, rel), 'utf8')
const plugin = (env, assets) => {
  const [main, scss] = brandPlugin({ env, assets })
  main.configResolved({ base: './' })
  return { main, scss }
}
const LOGOS = { 'static/iconmark_v2.png': 'logo.mark', 'static/logo_full_v2.png': 'logo.lockup' }

test('the default brand leaves the token files alone and names the page', () => {
  const { main, scss } = plugin({})
  assert.equal(main.transform(read('frontend/src/App.vue'), 'App.vue'), undefined)
  assert.equal(scss.config({ css: { preprocessorOptions: { scss: { additionalData: read('frontend/src/uni.scss') } } } }), undefined)
  const editor = read('frontend/src/zetaoffice/editor.html')
  assert.equal(main.transformIndexHtml.handler(editor), editor)
  assert.equal(scss.transformIndexHtml.handler('<title>[[brand]]</title>'), '<title>AI WorkDeck</title>')
  assert.match(main.transform(read('frontend/src/pages.json'), '/src/pages-json-js').code, /"navigationBarTitleText": "AI WorkDeck"/)
})

test('another brand gets its colours, fonts, radius and shadows in all four files', () => {
  const { main, scss } = plugin({ AWD_BRAND_DIR: ACME })
  const { palette, theme } = loadBrand({ dir: ACME })
  const was = loadBrand({ dir: DEFAULT_BRAND_DIR }).palette.roles.light.accent
  const app = main.transform(read('frontend/src/App.vue'), 'App.vue').code
  assert.ok(app.includes(`--awd-accent: ${palette.roles.light.accent};`))
  assert.ok(app.includes(`--awd-accent: ${palette.roles.dark.accent};`))
  assert.ok(app.includes(`--awd-radius-lg: ${theme.radius.lg}px;`))
  assert.ok(app.includes(`--awd-font-sans: ${theme.fonts.sans};`))
  assert.ok(app.includes(`--awd-shadow-island: ${theme.shadows.island.dark};`))
  assert.ok(app.includes(`--awd-glass-float-clear: ${theme.glass.tint.float.light.clear}%;`) && app.includes(`--awd-glass-edge: ${theme.glass.edge.light};`))
  const sass = scss.config({ css: { preprocessorOptions: { scss: { additionalData: read('frontend/src/uni.scss') } } } }).css.preprocessorOptions.scss.additionalData
  assert.ok(sass.includes(`$awd-forest: ${palette.roles.light.accent};`))
  const office = main.transform(read('office-addin/taskpane/styles.css'), 'styles.css').code
  assert.ok(office.includes(`--awd-primary: ${palette.roles.light.accent};`))
  const editor = main.transformIndexHtml.handler(read('frontend/src/zetaoffice/editor.html'))
  assert.ok(editor.includes(`--awd-accent: ${palette.roles.dark.accent};`))
  assert.match(editor, /@font-face \{ font-family: 'Acme Sans'; src: url\('\.\/static\/brand-fonts\/AcmeSans-Regular\.ttf'\)/)
  const page = main.transformIndexHtml.handler(read('frontend/index.html'))
  assert.ok(page.includes(`--awd-bg, ${palette.roles.light.bg}`) && page.includes(`content="${palette.roles.dark.bg}"`))
  assert.ok(main.transform(read('frontend/src/pages.json'), '/src/pages-json-js').code.includes(`"backgroundColor": "${palette.roles.light.bg}"`))
  for (const text of [app, office, editor]) assert.ok(!text.includes(`: ${was};`))
})

test('a brand without optional fields still exports them', async () => {
  const { main } = plugin({ AWD_BRAND_DIR: path.join(KIT_DIR, 'fixtures/onesite') })
  assert.match(await main.load(main.resolveId('virtual:brand')), /export const source = undefined\n/)
})

test('a brand with light colours only and no shadows builds', () => {
  const { main } = plugin({ AWD_BRAND_DIR: path.join(KIT_DIR, 'fixtures/onesite') })
  const { palette, theme } = loadBrand({ dir: path.join(KIT_DIR, 'fixtures/onesite') })
  const { bg } = palette.roles.light
  assert.equal(theme.shadows, undefined)
  assert.equal(theme.glass, undefined)
  const app = main.transform(read('frontend/src/App.vue'), 'App.vue').code
  assert.equal(app.split(`--awd-bg: ${bg};`).length, 3)
  assert.ok(app.includes(`--awd-shadow-island: ${palette.roles.light['shadow-md']};`), 'its own colours, not those of the default brand')
  assert.ok(app.includes('--awd-glass-float-clear: 100%;') && app.includes('--awd-blur-dialog: 0px;'), 'no glass and no blur')
  assert.equal(main.transformIndexHtml.handler(read('frontend/index.html')).split(bg).length, 5)
})

/** A copy of a test brand with changes in its JSON files; run(dir) may be async. */
async function changed(base, edits, run) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-changed-'))
  try {
    fs.cpSync(path.join(KIT_DIR, base), dir, { recursive: true })
    for (const [name, edit] of Object.entries(edits)) {
      const file = path.join(dir, `${name}.json`)
      const json = JSON.parse(fs.readFileSync(file, 'utf8'))
      edit(json)
      fs.writeFileSync(file, JSON.stringify(json))
    }
    return await run(dir)
  } finally { fs.rmSync(dir, { recursive: true }) }
}

test('darkMode false is light from the first frame, also when the palette still has dark colours', () => changed('fixtures/acme', { brand: (b) => { b.features.darkMode = false } }, (dir) => {
  const { main } = plugin({ AWD_BRAND_DIR: dir })
  const { light, dark } = loadBrand({ dir }).palette.roles
  const page = main.transformIndexHtml.handler(read('frontend/index.html'))
  assert.ok(page.includes(light.bg) && !page.includes(dark.bg))
  assert.ok(!main.transform(read('frontend/src/App.vue'), 'App.vue').code.includes(dark.accent))
}))

test('virtual:brand and pictures come from the brand folder', async () => {
  const { main } = plugin({ AWD_BRAND_DIR: ACME }, LOGOS)
  assert.equal(main.resolveId('virtual:brand'), main.resolveId('#brand'))
  const code = await main.load(main.resolveId('virtual:brand'))
  assert.match(code, /export const id = "acme"/)
  assert.match(code, /export const isDefault = false/)
  assert.equal(await main.load(main.resolveId('/static/iconmark_v2.png')), 'export default "./static/iconmark_v2.png"')
  assert.equal(main.resolveId('/static/close.png'), undefined)
  const emitted = {}
  main.generateBundle.call({ emitFile: (f) => { emitted[f.fileName] = f.source } })
  assert.deepEqual(emitted['static/iconmark_v2.png'], fs.readFileSync(assetPath(loadBrand({ dir: ACME }), 'logo.mark')))
  assert.deepEqual(Object.keys(emitted).sort(), ['static/brand-fonts/AcmeSans-Regular.ttf', 'static/iconmark_v2.png', 'static/logo_full_v2.dark.png', 'static/logo_full_v2.en-US.dark.png', 'static/logo_full_v2.en-US.png', 'static/logo_full_v2.png'])
})

test('the logo with the name: one per language and one for dark when the brand has them', async () => {
  const lockups = async (env) => JSON.parse(/export const lockups = (.*)/.exec(await plugin(env, LOGOS).main.load('\0awd-brand'))[1])
  assert.deepEqual(await lockups({}), { main: { light: './static/logo_full_v2.png' } })
  assert.deepEqual(await lockups({ AWD_BRAND_DIR: ACME }), {
    main: { light: './static/logo_full_v2.png', dark: './static/logo_full_v2.dark.png' },
    'en-US': { light: './static/logo_full_v2.en-US.png', dark: './static/logo_full_v2.en-US.dark.png' },
  })
})

test('locale files carry the name, its grammar forms, the company, the address and the data folder of the brand', async () => {
  const messages = (brand, rel) => brandMessages(path.join(REPO, 'frontend/src/locales', rel), brand)
  const acme = loadBrand({ dir: ACME })
  const texts = async (rel) => JSON.stringify(await messages(acme, rel))
  for (const [rel, expected] of [
    ['tr-TR/account.js', acme.brand.name.locales['tr-TR'].forms.acc],
    ['zh-CN/admin.js', acme.brand.company.legalName.zh],
    ['en-US/workbench.js', acme.brand.contact.supportEmail.replace('@', "{'@'}")],
    ['en-US/market.js', `~/${acme.brand.ids.dataDirName}/plugins/`],
  ]) assert.ok((await texts(rel)).includes(expected), `${rel} has "${expected}"`)
  for (const locale of fs.readdirSync(path.join(REPO, 'frontend/src/locales')).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))) {
    for (const file of fs.readdirSync(path.join(REPO, 'frontend/src/locales', locale))) {
      const text = await texts(`${locale}/${file}`)
      assert.ok(!text.includes('[[brand') && !/AI[ -]WorkDeck/.test(text), `${locale}/${file}`)
    }
  }
})

test('zh-TW gets the traditional copy, or the simplified one line by line when it is missing', () => {
  const { copy } = loadBrand({ dir: DEFAULT_BRAND_DIR }).copy
  assert.equal(signInCopy(copy, 'x', 'zh-Hant').tagline, '律師的 IDE')
  const partial = structuredClone(copy)
  delete partial.lead['zh-Hant']
  assert.equal(signInCopy(partial, 'x', 'zh-Hant').lead, copy.lead.zh)
  assert.equal(signInCopy(partial, 'x', 'zh-Hant').edition, copy.edition['zh-Hant'])
})

test('the sign-in panel shows copy.json of the brand', async () => {
  const file = (locale) => path.join(REPO, 'frontend/src/locales', locale, 'onboarding.js')
  const acme = loadBrand({ dir: ACME })
  assert.equal((await brandMessages(file('zh-CN'), acme)).unlock.brand.tagline, acme.copy.copy.tagline.zh)
  assert.equal((await brandMessages(file('de-DE'), acme)).unlock.brand.tagline, acme.copy.copy.tagline.en)
  const own = loadBrand({ dir: DEFAULT_BRAND_DIR })
  assert.deepEqual((await brandMessages(file('en-US'), own)).unlock.brand, signInCopy(own.copy.copy, own.brand.name.full, 'en'))
})

test('a brand offers its own languages only; a missing form names the language, the form and the file', async () => {
  const { main } = plugin({ AWD_BRAND_DIR: path.join(KIT_DIR, 'fixtures/onesite') })
  const locales = path.join(REPO, 'frontend/src/locales')
  assert.equal(await main.load(path.join(locales, 'tr-TR/account.js')), 'export default {}')
  assert.ok((await main.load(path.join(locales, 'zh-CN/account.js'))).length > 1000)
  for (const rel of ['frontend/src/locales/registry.js', 'office-addin/taskpane/locales/registry.js']) {
    const registry = await import(`data:text/javascript,${encodeURIComponent(main.transform(read(rel), rel).code)}`)
    assert.deepEqual([...registry.SUPPORTED_LOCALE_CODES], ['zh-CN', 'en-US'], rel)
    assert.equal(registry.matchSystemLocale('tr'), 'en-US')
  }
  const acme = loadBrand({ dir: ACME })
  delete acme.brand.name.locales['tr-TR'].forms.acc
  await assert.rejects(brandMessages(path.join(locales, 'tr-TR/account.js'), acme), /tr-TR\/account\.js uses \[\[brand:acc\]\].*name\.locales\.tr-TR\.forms\.acc to .*acme\/brand\.json/)
})

test('a name with quotes and signs is written correctly into pages.json and the page title', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-name-'))
  try {
    fs.cpSync(path.join(KIT_DIR, 'fixtures/onesite'), dir, { recursive: true })
    const file = path.join(dir, 'brand.json')
    const json = JSON.parse(fs.readFileSync(file, 'utf8'))
    json.name.locales = { 'zh-CN': { full: 'Law "A&B" <Desk>' } }
    fs.writeFileSync(file, JSON.stringify(json))
    const { main, scss } = plugin({ AWD_BRAND_DIR: dir })
    assert.equal(scss.transformIndexHtml.handler('<title>[[brand]]</title>'), '<title>Law &quot;A&amp;B&quot; &lt;Desk&gt;</title>')
    assert.equal(JSON.parse(main.transform('{"name": "[[brand]]"}', '/src/manifest-json-js').code).name, 'Law "A&B" <Desk>')
  } finally { fs.rmSync(dir, { recursive: true }) }
})

test('a text whose token is empty for the brand stops the build', async () => {
  const acme = loadBrand({ dir: ACME })
  acme.brand.contact.supportEmail = ''
  await assert.rejects(brandMessages(path.join(REPO, 'frontend/src/locales/en-US/workbench.js'), acme), /uses \[\[support\.main\]\], which brand "acme" does not have or leaves empty/)
})

test('a brand with one language works on a computer in another one, with old saved choices too (review 9)', async () => {
  for (const [offered, first] of [[['zh-CN'], 'zh-CN'], [['zh-CN', 'en-US'], 'en-US'], [['ja-JP'], 'ja-JP']]) {
    await changed('fixtures/onesite', { brand: (b) => { b.features.locales = offered } }, async (dir) => {
      const { main } = plugin({ AWD_BRAND_DIR: dir })
      const rel = 'frontend/src/locales/registry.js'
      const registry = await import(`data:text/javascript,${encodeURIComponent(main.transform(read(rel), rel).code)}`)
      for (const code of ['en-GB', 'zh-HK', 'zh-TW', 'zh', 'in-ID', 'tr-TR', 'ja', 'xx', '', undefined]) {
        const entry = registry.getLocaleEntry(code)
        assert.ok(entry?.nativeName && entry.lowaUiLang, `${offered}: ${code}`)
        assert.ok(offered.includes(registry.matchSystemLocale(code)), `${offered}: ${code} -> ${registry.matchSystemLocale(code)}`)
        const normal = registry.normalizeLocaleCode(code)
        assert.ok(normal === '' || offered.includes(normal), `${offered}: ${code} -> ${normal}`)
      }
      for (const country of ['TW', 'ID', 'US', 'CN']) assert.ok(['', ...offered].includes(registry.matchCountryToLocale(country)), country)
      assert.equal(registry.matchSystemLocale('sv'), first)
      if (offered.includes('zh-CN')) assert.equal(registry.normalizeLocaleCode('zh-HK'), 'zh-CN')
    })
  }
})

test('colours that carry our hue as numbers: the default keeps them to the digit, another brand gets its roles (review 3)', () => {
  const lines = {
    'frontend/src/components/LibreOfficeEditor.vue': 'background: rgba(230, 249, 240, 0.25); border: 2px dashed',
    'frontend/src/pages/project-overview/project-overview.vue': 'var(--awd-accent) 0%, #2D7A52 100%',
    'frontend/src/components/version/VersionTimeline.vue': '$rail-main-line: rgba(46, 90, 80, .28);\n$rail-draft-line: rgba(137, 168, 160, .45);',
    'frontend/src/utils/appTheme.js': "'--awd-review-comment-bg': 'rgba(137, 168, 160, 0.18)'",
    'frontend/src/components/media/MediaControls.vue': '--mp-active-bg: rgba(137, 168, 160, 0.24);',
    'frontend/src/pages/project-overview/project-overview.scss': '0 1px 3px rgba(46, 90, 80, 0.2)',
  }
  const own = plugin({}).main
  const acme = plugin({ AWD_BRAND_DIR: ACME }).main
  for (const [rel, line] of Object.entries(lines)) {
    const text = read(rel)
    const id = path.join(REPO, rel)
    assert.ok(text.includes(line), `${rel}: ${line}`)
    assert.equal(own.transform(text, id), undefined, rel)
    assert.doesNotMatch(acme.transform(text, id).code, /46, ?90, ?80|137, ?168, ?160|230, ?249, ?240|#2D7A52/i, rel)
  }
  const timeline = acme.transform(read('frontend/src/components/version/VersionTimeline.vue'), path.join(REPO, 'frontend/src/components/version/VersionTimeline.vue')).code
  assert.ok(timeline.includes('$rail-main-line: color-mix(in srgb, var(--awd-accent) 28%, transparent);'))
  assert.equal(own.transform('a { color: rgba(46, 90, 80, .1) }', '/x/node_modules/y.css'), undefined)
})
