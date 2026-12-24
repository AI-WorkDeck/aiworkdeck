// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Findings of the independent review of step 0 (dev-board#2615). The number in each name is the finding.
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { checkOutput } from '../check-output.mjs'
import { scanSource } from '../check-source.mjs'
import { DEFAULT_BRAND_DIR, KIT_DIR, loadBrand } from '../lib/brand.mjs'
import { collect, diff } from '../snapshot.mjs'
import { validateBrand } from '../validate.mjs'

const REPO = path.resolve(KIT_DIR, '..')
const ACME = path.join(KIT_DIR, 'fixtures/acme')
const load = (dir) => loadBrand({ dir, env: {} })

function scratch(fn) {
  const dir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'brand-review-')))
  const done = () => fs.rmSync(dir, { recursive: true, force: true })
  let out
  try { out = fn(dir) } catch (e) { done(); throw e }
  return out?.then ? out.finally(done) : (done(), out)
}
const put = (dir, files) => { for (const [rel, data] of Object.entries(files)) { fs.mkdirSync(path.dirname(path.join(dir, rel)), { recursive: true }); fs.writeFileSync(path.join(dir, rel), data) } }
const edit = (file, fn) => { const json = JSON.parse(fs.readFileSync(file, 'utf8')); fn(json); fs.writeFileSync(file, JSON.stringify(json)) }
/** Release errors of a changed copy of a brand. */
const validated = (change, { from = ACME, ...options } = {}) => scratch((tmp) => {
  const dir = path.join(tmp, 'brand')
  fs.cpSync(from, dir, { recursive: true })
  change({ dir, json: (name, fn) => edit(path.join(dir, `${name}.json`), fn), write: (rel, text) => put(dir, { [rel]: text }) })
  return validateBrand(dir, from === ACME ? options : { defaultDir: dir, ...options }).errors.join('\n')
})
const found = (files, brand = load(ACME)) => scratch((dir) => { put(dir, files); const { found: hits, sealed } = checkOutput([dir], { brand }); return [...new Set([...hits.map((h) => h.key), ...sealed.map((s) => `sealed: ${s.kind}`)])] })
const compare = (root, ...args) => spawnSync(process.execPath, ['--no-warnings', path.join(KIT_DIR, 'tools/snapshot.mjs'), ...args, '--root', root], { encoding: 'utf8' })
const copyOf = (dir, ...parts) => { for (const p of parts) fs.cpSync(path.join(REPO, p), path.join(dir, p), { recursive: true, filter: (f) => !/[\\/](node_modules|dist|target)$/.test(f) }) }

test('1: a missing recording of the backend settings fails the comparison', () => scratch((dir) => {
  copyOf(dir, 'backend/src/main/resources/i18n')
  put(dir, { 'official-plugins/x': '' })
  fs.cpSync(path.join(KIT_DIR, 'fixtures/golden'), path.join(dir, 'golden'), { recursive: true })
  fs.rmSync(path.join(dir, 'golden/backend/properties.json'), { force: true })
  const run = compare(dir, '--compare', '--scope', 'backend', '--golden', path.join(dir, 'golden'))
  assert.match(run.stderr, /backend\/properties\.json: is missing/)
  assert.notEqual(run.status, 0)
}))

test('1: the backend settings are recorded, with the values that messages and addresses depend on', () => {
  const golden = JSON.parse(fs.readFileSync(path.join(KIT_DIR, 'fixtures/golden/backend/properties.json'), 'utf8'))
  for (const profile of ['default', 'desktop', 'cloud', 'case']) assert.equal(golden[profile]['sms.template-code'], 'SMS_483655011', profile)
  assert.equal(golden.default['ai.plugins.registry-public-key'].match(/sha256:[0-9a-f]{64}/g).length, 3)
  assert.equal(golden.java['X-Source-Code'], 'https://github.com/AI-WorkDeck/aiworkdeck')
  assert.ok(fs.existsSync(path.join(REPO, 'backend/src/test/java/com/checkba/brand/BrandSnapshotTest.java')))
})

test('2: a token that the program does not replace is a difference', async () => {
  // From the PR on that lets a program replace tokens, its own tests cover it; until then a token must show.
  const plugin = path.join(REPO, 'brand/tools/vite-plugin-brand.mjs')
  const frontendReplaces = fs.existsSync(plugin) && fs.readFileSync(plugin, 'utf8').includes('function brandMessages')
  const addinReplaces = fs.existsSync(path.join(REPO, 'office-addin/taskpane/lib/brand.js'))
  await scratch(async (dir) => {
    copyOf(dir, 'frontend/src', 'frontend/package.json', 'office-addin', 'design', 'scripts')
    fs.symlinkSync(KIT_DIR, path.join(dir, 'brand'))
    const token = (rel, find) => { const file = path.join(dir, rel); const text = fs.readFileSync(file, 'utf8'); assert.match(text, find); fs.writeFileSync(file, text.replace(find, '$1[[brand]]')) }
    if (!frontendReplaces) {
      token('frontend/src/locales/en-US/onboarding.js', /(: '[^'\n]*)AI WorkDeck/)
      const now = await collect(dir, ['frontend'])
      assert.ok(Object.values(now.frontend['strings.json']['en-US/onboarding']).some((t) => String(t).includes('[[brand]]')), 'frontend shows the raw token')
    }
    if (!addinReplaces) {
      token('office-addin/taskpane/locales/de-DE.js', /(legalSummary"?: ")AI WorkDeck/)
      assert.match((await collect(dir, ['office-addin']))['office-addin']['strings.json']['de-DE'].legalSummary, /\[\[brand\]\]/)
    }
  })
})

test('2: a change inside the function that assembles the messages is a difference', () => scratch(async (dir) => {
  copyOf(dir, 'frontend/src', 'frontend/scripts', 'frontend/package.json', 'frontend/vite.config.js', 'office-addin/taskpane', 'design', 'scripts')
  if (fs.existsSync(path.join(REPO, 'brand'))) fs.symlinkSync(KIT_DIR, path.join(dir, 'brand'))
  const index = path.join(dir, 'frontend/src/i18n/index.js')
  const text = fs.readFileSync(index, 'utf8')
  assert.ok(text.includes('out[locale][ns] = mod.default || mod'))
  fs.writeFileSync(index, text.replace('out[locale][ns] = mod.default || mod', "out[locale][ns] = JSON.parse(JSON.stringify(mod.default || mod).replaceAll('AI WorkDeck', 'Changed'))"))
  const now = await collect(dir, ['frontend'])
  assert.ok(!JSON.stringify(now.frontend['strings.json']).includes('AI WorkDeck'))
}))

test('3: the phone colours are required by the schema, not by the folder that is checked', () => {
  const own = { from: DEFAULT_BRAND_DIR }
  assert.match(validated(({ json }) => json('palette', (p) => { delete p.mobile.L.accent }), own), /palette\.json mobile\.L\.accent: is missing/)
  assert.match(validated(({ json }) => json('palette', (p) => { p.mobile.L.accent = null })), /mobile\.L\.accent/)
  assert.match(validated(({ json }) => json('palette', (p) => { p.mobile.AvD.inkBg = 'pine' })), /mobile\.AvD\.inkBg/)
  assert.match(validated(({ json }) => json('palette', (p) => { p.roles.light.glass = 'greenish' })), /roles\.light\.glass/)
})

test('4: each revision is read with its own brand', () => scratch(async (dir) => {
  const make = (name) => {
    const root = path.join(dir, name)
    fs.cpSync(DEFAULT_BRAND_DIR, path.join(root, 'brand/aiworkdeck'), { recursive: true })
    edit(path.join(root, 'brand/aiworkdeck/brand.json'), (b) => { b.name.full = `${name} Brand` })
    put(root, { 'desktop/main/brand.js': '', 'desktop/main/legal-notices.json': '{}', 'desktop/x.js': '', 'backend/src/main/java/com/checkba/service/LangText.java': 'BrandConfig.get().resolve("[[brand]]")', 'official-plugins/x': '' })
    return root
  }
  const [old, now] = [make('Old'), make('New')]
  const changes = diff(await collect(old, ['backend']), await collect(now, ['backend']))
  assert.ok(changes.some((d) => d.text.includes('Old Brand')) && changes.some((d) => d.text.includes('New Brand')), JSON.stringify(changes))
}))

test('5: a stale or missing generated phone file stops the comparison', () => scratch(async (dir) => {
  put(dir, {
    'contract/tools/gen.mjs': '', 'contract/strings.json': '{}', 'project.config.json': '{}',
    'contract/tools/lib.mjs': `export const loadContract = () => ({})
export const outputs = () => new Map([['miniprogram/tokens.wxss', 'page{--accent:#1E4D45}']])
export const brandOutputs = () => new Map([['ios/Generated/Brand.xcconfig', 'BRAND = 1\\n'], ['ios/Generated/icon.png', Buffer.from([1, 2])]])`,
    'miniprogram/tokens.wxss': 'page{--accent:#1E4D45}', 'ios/project.yml': '', 'android/app/build.gradle.kts': 'DEFAULT_WXPAY_APP_ID = "wx1"\n', 'harmony/AppScope/app.json5': '{}',
  })
  await collect(dir, ['mobile']) // nothing generated yet: the generator is asked
  put(dir, { 'miniprogram/tokens.wxss': 'page{--accent:#FF0000}' })
  await assert.rejects(collect(dir, ['mobile']), /miniprogram\/tokens\.wxss is not what the generator gives/)
  put(dir, { 'miniprogram/tokens.wxss': 'page{--accent:#1E4D45}', 'ios/Generated/Brand.xcconfig': 'BRAND = 1\n' })
  await assert.rejects(collect(dir, ['mobile']), /ios\/Generated\/icon\.png is missing/)
  put(dir, { 'ios/Generated/icon.png': Buffer.from([1, 3]) })
  await assert.rejects(collect(dir, ['mobile']), /icon\.png is not what the generator gives/)
}))

test('6: our website as origin, alias or extra domain of another brand is refused', () => {
  const web = (fn) => validated(({ json }) => json('brand', (b) => fn(b.sites.cn)))
  assert.match(web((s) => { s.web.aliases.push('https://aiworkdeck.com') }), /sites\.cn\.web\.aliases\.1: .* default brand/)
  assert.match(web((s) => { s.web.origin = 'https://www.aiworkdeck.com' }), /sites\.cn\.web\.origin: .* default brand/)
  assert.match(web((s) => { s.web.altHosts = [{ origin: 'https://x.workdeck.ai', contactEmail: 'a@b.example' }] }), /sites\.cn\.web\.altHosts\.0\.origin: .* default brand/)
  assert.match(web((s) => { s.contactEmail = 'hi@aiworkdeck.com' }), /sites\.cn\.contactEmail: .* default brand/)
})

test('6: an address of ours that a brand names on purpose does not excuse other addresses', () => {
  const brand = structuredClone(load(ACME))
  brand.brand.links = { docs: 'https://docs.aiworkdeck.com/guide', repo: 'https://github.com/AI-WorkDeck/aiworkdeck' }
  assert.deepEqual(found({ 'a.js': 'go("https://docs.aiworkdeck.com/guide")' }, brand), [])
  assert.deepEqual(found({ 'a.js': 'go("https://www.aiworkdeck.com/presentation")' }, brand), ['sites.cn.web.origin'])
  assert.deepEqual(found({ 'a.js': 'go("https://docs.aiworkdeck.com/other")' }, brand), ['sites.cn.web.origin'])
  assert.deepEqual(found({ 'a.js': 'go("https://github.com/AI-WorkDeck/aiworkdeck/blob/master/LICENSE")' }, brand), [])
  assert.notDeepEqual(found({ 'a.js': 'go("https://github.com/AI-WorkDeck/other")' }, brand), [])
  const alias = structuredClone(load(ACME))
  alias.brand.sites.cn.web.aliases.push('https://aiworkdeck.com')
  assert.deepEqual(found({ 'a.js': 'go("https://www.aiworkdeck.com/presentation")' }, alias), ['sites.cn.web.origin'])
})

test('7: texts of a brand are checked with the tokens of their own site and language', () => {
  const terms = 'legal/intl/en-US/terms.md'
  const text = (t) => validated(({ write }) => write(terms, t))
  assert.match(text('Write to [[support.mail]].'), /terms\.md: unknown token \[\[support\.mail\]\]/)
  assert.match(text('In [[brand:loc]].'), /terms\.md: .*\[\[brand:loc\]\]/)
  assert.match(text('See [[source.url]] for details.'), /terms\.md: \[\[source\.url\]\] is empty for this brand/)
  assert.match(text('  \n'), /terms\.md: is empty/)
  assert.match(text('TODO write the terms'), /open item: legal\/intl\/en-US\/terms\.md/)
  assert.equal(text('Terms of [[brand]] by [[company]].'), '')
  assert.match(validated(({ write }) => write('store/appstore/en-US/name.txt', '')), /name\.txt: is empty/)
})

test('7: a replacement value must not hold a token itself', () => {
  assert.match(validated(({ json }) => json('brand', (b) => { b.name.locales['en-US'] = { full: '[[brand.short]] Desk' } })), /name\.locales\.en-US\.full: holds the token \[\[brand\.short\]\]/)
  assert.match(validated(({ json }) => json('copy', (c) => { c.copy.tagline.en = '[[brand]] for testing.' })), /copy\.json copy\.tagline\.en: holds the token/)
  assert.equal(validated(({ json }) => json('brand', (b) => { b.messaging.sms.intlTemplate = 'Your [[brand]] code is {code}.' })), '', 'the message template is a text, not a replacement value')
  assert.match(validated(({ json }) => json('brand', (b) => { b.messaging.sms.intlTemplate = 'Your [[brnad]] code is {code}.' })), /intlTemplate: unknown token/)
})

test('7: a finished page that shows a raw token fails the output check', () => {
  assert.deepEqual(found({ 'out/index.html': '<h1>[[brand]]</h1>' }), ['unreplaced token'])
  assert.deepEqual(found({ 'App/Info.plist': '<string>[[brand.short]]</string>' }), ['unreplaced token'])
  assert.deepEqual(found({ 'assets/index.js': 'x="[[brand]]"' }), [], 'a script replaces its tokens when it runs')
  for (const root of ['app.jar/static', 'backend/target/classes/static']) {
    for (const page of ['feedback-console', 'tabular-share']) assert.deepEqual(found({ [`${root}/${page}/index.html`]: '<title>[[brand]]</title>' }), [], `the backend fills in ${root}/${page}`)
    assert.deepEqual(found({ [`${root}/other/index.html`]: '<title>[[brand]]</title>' }), ['unreplaced token'], 'the backend fills in no other page')
  }
  const panel = 'app.jar/bundled-plugins/lawfirm-management/web/index.html'
  assert.deepEqual(found({ [panel]: '<title>律所管理 · [[brand]]</title>' }), [], 'panel.js fills in the title')
  assert.deepEqual(found({ [panel]: '<title>x</title><h1>[[brand]]</h1>' }), ['unreplaced token'], 'panel.js does not fill in the text of the page in Chinese')
})

test('8: copy.json is checked field by field', () => {
  assert.match(validated(({ write }) => write('copy.json', '{"copy":null}')), /copy\.json copy: must be object/)
  assert.match(validated(({ json }) => json('copy', (c) => { delete c.copy.tagline.zh })), /copy\.tagline\.zh: is missing/)
  assert.match(validated(({ json }) => json('copy', (c) => { c.copy.lead = 'text' })), /copy\.lead: must be object/)
  assert.match(validated(({ json }) => json('copy', (c) => { c.copy.tagline.accent.en = 'nothing' })), /copy\.tagline\.accent\.en: must be the end of the tagline/)
})

test('9: a listing that was begun must be complete', () => {
  assert.match(validated(({ dir }) => fs.rmSync(path.join(dir, 'store/appstore/en-US/name.txt'))), /store\/appstore\/en-US\/name\.txt: is missing/)
  assert.equal(validated(({ dir }) => fs.rmSync(path.join(dir, 'store/appstore'), { recursive: true })), '', 'no listing at all is a note')
  for (const b of ['acme', 'onesite']) assert.deepEqual(validateBrand(path.join(KIT_DIR, 'fixtures', b)).notes, [], `${b} has every listing`)
})

test('10: only a namespace line may name the Android code namespace', () => {
  const count = (files) => scratch((dir) => { put(dir, files); return Object.values(scanSource(dir, ['mobile'], { repo: 'mobile', files: Object.keys(files) }).counts.mobile).reduce((a, b) => a + b, 0) })
  assert.equal(count({ 'android/app/build.gradle.kts': 'android {\n    namespace = "com.aiworkdeck.mobile"\n}' }), 0)
  assert.equal(count({ 'android/app/src/main/kotlin/A.kt': 'package com.aiworkdeck.mobile\nimport com.aiworkdeck.mobile.model.*' }), 0)
  assert.equal(count({ 'android/app/build.gradle.kts': 'applicationId = "com.aiworkdeck.mobile"' }), 1)
  assert.equal(count({ 'android/app/src/main/kotlin/A.kt': 'val id = "com.aiworkdeck.mobile"' }), 1)
})

/** A zip made by the system's Python, not by code of ours. */
const pythonZip = (target, name, source) => assert.equal(spawnSync('python3', ['-I', '-c', 'import sys,zipfile\nz=zipfile.ZipFile(sys.argv[1],"w",zipfile.ZIP_DEFLATED)\nz.write(sys.argv[3],sys.argv[2])\nz.close()', target, name, source]).status, 0)

test('11: an executable jar with a launcher in front is opened, inside a zip too', () => scratch((dir) => {
  put(dir, { 'a.txt': 'AI WorkDeck '.repeat(50) })
  pythonZip(path.join(dir, 'plain.jar'), 'title.txt', path.join(dir, 'a.txt'))
  const jar = Buffer.concat([Buffer.from('#!/bin/sh\nexec java -jar "$0" "$@"\n'), fs.readFileSync(path.join(dir, 'plain.jar'))])
  put(dir, { 'app.jar': jar })
  pythonZip(path.join(dir, 'outer.zip'), 'lib/app.jar', path.join(dir, 'app.jar'))
  assert.deepEqual(found({ 'run.jar': jar }), ['name.full'])
  assert.deepEqual(found({ 'outer.zip': fs.readFileSync(path.join(dir, 'outer.zip')) }), ['name.full'])
}))

test('12: short names in UTF-16, ports in settings and escaped spaces are found', () => {
  const short = Buffer.from('公富', 'utf16le')
  const wrap = (b) => Buffer.concat([Buffer.alloc(4), b, Buffer.alloc(4)])
  assert.deepEqual(found({ 'a.exe': wrap(short) }), ['company.shortName.zh'])
  assert.deepEqual(found({ 'a.bin': wrap(Buffer.from(short).swap16()) }), ['company.shortName.zh'])
  assert.deepEqual(found({ 'a.bin': Buffer.concat([Buffer.from([0x31, 0x75, 0x12, 0x9a]), short, Buffer.from([0x77, 0x61, 0x02, 0x55])]) }), [], 'the same four bytes in the middle of other data')
  for (const text of ['server.port=5269', '"port": 5369', 'PORT: "5169"', '${SERVER_PORT:5269}']) assert.equal(found({ 'a.txt': text }).length, 1, text)
  assert.deepEqual(found({ 'a.txt': 'transport 5269 items, id=5269' }), [])
  for (const text of ['AI\\u0020WorkDeck', 'AI\\x20WorkDeck']) assert.deepEqual(found({ 'a.js': `t="${text}"` }), ['name.full'], text)
})

test('13: every finished icon of ours is found without a further option', () => {
  const icons = fs.readdirSync(path.join(REPO, 'office-addin/assets')).filter((f) => /^icon-\d+\.png$/.test(f))
  assert.ok(icons.length >= 4)
  for (const icon of icons) assert.equal(found({ 'assets/x.png': fs.readFileSync(path.join(REPO, 'office-addin/assets', icon)) }).length, 1, icon)
  const small = fs.readFileSync(path.join(REPO, 'office-addin/assets', 'icon-16.png'))
  assert.equal(found({ 'a.js': `i="data:image/png;base64,${small.toString('base64')}"` }).length, 1, 'inlined in a script')
})

test('14: the two-branch procedure of the README takes our updates without a conflict', () => scratch((dir) => {
  const { GIT_AUTHOR_NAME, GIT_AUTHOR_EMAIL, GIT_COMMITTER_NAME, GIT_COMMITTER_EMAIL, GIT_DIR, ...env } = process.env
  const git = (cwd, ...args) => { const r = spawnSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@t.example', '-c', 'commit.gpgsign=false', '-c', 'init.defaultBranch=master', ...args], { cwd, env, encoding: 'utf8' }); assert.equal(r.status, 0, `git ${args.join(' ')}: ${r.stderr}`); return r.stdout.trim() }
  const [ours, fork, work] = ['ours', 'fork.git', 'work'].map((d) => path.join(dir, d))
  put(ours, { 'app.js': 'one\n', '.github/workflows/ci.yml': 'a\n' })
  git(ours, 'init', '-q'); git(ours, 'add', '-A'); git(ours, 'commit', '-qm', 'one'); git(ours, 'tag', 'v0')
  put(ours, { 'unreleased.js': '' }); git(ours, 'add', '-A'); git(ours, 'commit', '-qm', 'not released yet') // the fork is made from this commit
  git(dir, 'clone', '-q', '--bare', ours, fork); git(dir, 'clone', '-q', fork, work)
  git(work, 'remote', 'add', 'upstream', ours); git(work, 'fetch', '-q', 'upstream', '--tags'); git(work, 'switch', '-qc', 'my-brand', 'v0')
  put(work, { '.github/workflows/my-desktop.yml': 'mine\n' })
  git(work, 'add', '.github/workflows/my-desktop.yml'); git(work, 'commit', '-qm', 'Build workflow of my brand'); git(work, 'push', '-qu', 'origin', 'my-brand')
  assert.equal(git(work, 'diff', '--name-only', 'v0', 'my-brand'), '.github/workflows/my-desktop.yml', 'nothing unreleased in the first build')
  for (const release of ['v1', 'v2']) {
    put(ours, { 'app.js': `${release}\n`, '.github/workflows/ci.yml': `${release}\n`, [`new-${release}.js`]: '' })
    git(ours, 'add', '-A'); git(ours, 'commit', '-qm', release); git(ours, 'tag', release)
    git(work, 'fetch', '-q', 'upstream', '--tags')
    git(work, 'switch', '-q', 'master'); git(work, 'merge', '-q', '--ff-only', 'upstream/master'); git(work, 'push', '-q', 'origin', 'master')
    git(work, 'switch', '-q', 'my-brand'); git(work, 'merge', '-q', '--no-edit', release); git(work, 'push', '-q', 'origin', 'my-brand')
    assert.equal(git(work, 'diff', '--name-only', release, 'my-brand'), '.github/workflows/my-desktop.yml', 'my-brand is our release plus one file')
    assert.equal(git(work, 'rev-parse', 'master'), git(ours, 'rev-parse', 'master'))
  }
}))

test('14: a new brand needs a square mark; ours is a named exception', () => {
  assert.match(validated(({ dir }) => fs.copyFileSync(path.join(dir, 'logo/lockup.png'), path.join(dir, 'logo/mark.png'))), /assets\.logo\.mark: logo\/mark\.png must be square/)
  assert.deepEqual(validateBrand(DEFAULT_BRAND_DIR).errors, [])
  assert.match(fs.readFileSync(path.join(ACME, 'templates/email/sign-in-code.en-US.html'), 'utf8'), /<title>.+<\/title>/)
  assert.match(validated(({ write }) => write('templates/email/sign-in-code.en-US.html', '<p>{code}</p>')), /sign-in-code\.en-US\.html: has no <title>/)
})

// ---- Second round (section "Recheck" of the review)

test('2b: a raw token in an assembled text fails, also in a key that is new', () => scratch((dir) => {
  put(dir, { 'official-plugins/x/manifest.json': '{"id":"x","name":"X"}', 'official-plugins/x/l10n/en-US.json': '{"a":"Open AI WorkDeck"}' })
  put(dir, { 'backend/src/main/java/com/checkba/service/ai/PluginTexts.java': '// l10n BrandConfig.get().resolve(\nclass PluginTexts {}' })
  const golden = path.join(dir, 'golden')
  assert.equal(compare(dir, '--record', '--scope', 'plugins', '--golden', golden).status, 0)
  assert.equal(compare(dir, '--compare', '--scope', 'plugins', '--golden', golden).status, 0)
  edit(path.join(dir, 'official-plugins/x/l10n/en-US.json'), (j) => { j['new.key'] = 'Open [[brand.tagline]]' })
  const run = compare(dir, '--compare', '--scope', 'plugins', '--golden', golden)
  assert.equal(run.status, 1)
  assert.match(run.stderr, /RAW {3}plugins\/strings\.json x\/en-US > new\.key: .*\[\[brand\.tagline\]\]/)
  assert.notEqual(compare(dir, '--record', '--scope', 'plugins', '--golden', golden).status, 0, 'a raw token is not recorded either')
}))

test('2b: the Traditional Chinese sign-in texts are recorded', () => {
  const texts = JSON.parse(fs.readFileSync(path.join(KIT_DIR, 'fixtures/golden/frontend/strings.json'), 'utf8'))['zh-TW/onboarding']
  const { copy } = load(DEFAULT_BRAND_DIR).copy
  for (const [key, line] of [['tagline', copy.tagline], ['lead', copy.lead], ['sourcesCaption', copy.sourcesCaption], ['valueStatement', copy.valueStatement]]) assert.equal(texts[`unlock.brand.${key}`], line['zh-Hant'])
})

test('2b: a text that only one website has is a difference, whichever site it is', async () => {
  const { textsOfSites } = await import('../snapshots/website.mjs')
  const { strings, differs } = textsOfSites({ cn: { en: { a: 'x', b: 'same' } }, intl: { en: { b: 'same', c: 'z' } } })
  assert.deepEqual(strings, { en: { a: 'x', b: 'same' } })
  assert.deepEqual(differs, { en: { a: null, c: 'z' } })
})

test('2b: a comment does not prove that a program replaces tokens', () => scratch(async (dir) => {
  put(dir, {
    'official-plugins/x/manifest.json': '{"name":"[[brand]]"}', 'backend/src/main/java/com/checkba/service/PluginL10n.java': '// "l10n" BrandConfig.get().resolve(\nclass PluginL10n {}',
    'backend/src/main/java/com/checkba/service/LangText.java': '/* BrandConfig.get().resolve(x) */ class LangText {}', 'backend/src/main/java/com/checkba/A.java': 'class A { String s = "[[brand]]"; }',
  })
  const now = await collect(dir, ['plugins', 'backend'])
  assert.equal(now.plugins['manifests.json'].x.name, '[[brand]]')
  assert.match(JSON.stringify(now.backend['strings-code.json']), /\[\[brand\]\]/)
}))

test('6b: a host is compared without its final dot and in lower case; extra domains and their contacts too', () => {
  const site = (fn) => validated(({ json }) => json('brand', (b) => fn(b.sites.cn)))
  for (const origin of ['https://www.aiworkdeck.com.', 'https://WWW.AIWorkDeck.com', 'https://www.aiworkdeck.com:443']) assert.match(site((s) => { s.web.origin = origin }), /sites\.cn\.web\.origin/, origin)
  assert.match(site((s) => { s.hosts.registry = 'https://WWW.AIWorkDeck.com./api' }), /hosts\.registry: .* default brand/)
  assert.match(site((s) => { s.web.altHosts = [{ origin: 'https://more.acmedesk.example', contactEmail: 'legal@AIWorkDeck.us.' }] }), /altHosts\.0\.contactEmail: .* default brand/)
  const brand = structuredClone(load(ACME))
  brand.brand.sites.cn.web.origin = 'https://www.aiworkdeck.com.'
  assert.deepEqual(found({ 'a.html': 'https://www.aiworkdeck.com./' }, brand), ['sites.cn.web.origin'], 'only source and links may name an address of ours')
})

test('7b, 9b: texts are checked where brand.json says they are', () => {
  const moved = (from, to, set, write, text) => validated(({ dir, json, write: w }) => { fs.renameSync(path.join(dir, from), path.join(dir, to)); json('brand', set); w(write, text) })
  assert.match(moved('legal/intl', 'policies', (b) => { b.sites.intl.legal.textsDir = 'policies' }, 'policies/en-US/terms.md', 'Write to [[support.mail]]'), /policies\/en-US\/terms\.md: unknown token/)
  assert.match(moved('legal/intl', 'policies', (b) => { b.sites.intl.legal.textsDir = './policies/' }, 'policies/en-US/terms.md', 'In [[brand:loc]]'), /policies\/en-US\/terms\.md: \[\[brand:loc\]\]/)
  const mail = moved('templates/email', 'messages', (b) => { b.messaging.mail.templatesDir = 'messages' }, 'messages/sign-in-code.en-US.html', '<p>[[source.url]]</p>')
  assert.match(mail, /messages\/sign-in-code\.en-US\.html: has no <title>/)
  assert.match(mail, /messages\/sign-in-code\.en-US\.html: \[\[source\.url\]\] is empty/)
  assert.match(moved('store', 'listings', (b) => { b.store.dir = 'listings' }, 'listings/appstore/en-US/name.txt', ''), /listings\/appstore\/en-US\/name\.txt: is empty/)
  assert.match(validated(({ json }) => json('brand', (b) => { b.sites.intl.legal.textsDir = '../elsewhere' })), /textsDir: .*outside the brand folder/)
})

test('7b: a raw token in a finished page is found in every encoding and at every archive level', () => scratch((dir) => {
  const page = '<h1>[[brand]]</h1>'
  const wide = Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from(page, 'utf16le')])
  put(dir, { 'index.html': page, 'Info.plist': wide })
  pythonZip(path.join(dir, 'a.zip'), 'site/index.html', path.join(dir, 'index.html'))
  pythonZip(path.join(dir, 'b.zip'), 'App/Info.plist', path.join(dir, 'Info.plist'))
  pythonZip(path.join(dir, 'c.zip'), 'deep/a.zip', path.join(dir, 'a.zip'))
  for (const f of ['Info.plist', 'a.zip', 'b.zip', 'c.zip']) assert.deepEqual(found({ [f]: fs.readFileSync(path.join(dir, f)) }), ['unreplaced token'], f)
  assert.deepEqual(found({ 'Info.plist': Buffer.from(wide).swap16() }), ['unreplaced token'], 'the other byte order')
  const encodings = (data) => scratch((d) => { put(d, { 'Info.plist': data }); return checkOutput([d], { brand: load(ACME) }).found.map((h) => h.encoding) })
  assert.deepEqual([encodings(page), encodings(wide), encodings(Buffer.from(wide).swap16())], [['utf8'], ['utf16le'], ['utf16be']])
}))

test('8b: a wrong shape gives a field message, not a crash', () => {
  assert.match(validated(({ json }) => json('copy', (c) => { c.copy.tagline.en = 5 })), /copy\.json copy\.tagline\.en: must be string/)
  assert.match(validated(({ write }) => write('copy.json', '{"copy":"TODO copy"}'), { draft: true }), /copy\.json copy: must be object/)
  for (const [name, text] of [['theme', '{"fonts":"TODO"}'], ['palette', '{"roles":null}'], ['brand', '{"schemaVersion":1,"id":"x","sites":"TODO"}'], ['brand', '[]'], ['copy', 'null']]) assert.notEqual(validated(({ write }) => write(`${name}.json`, text), { draft: true }), '', `${name} ${text}`)
})

test('10b: the exemption belongs to the declaration, not to its line', () => {
  const count = (text, rel = 'android/app/build.gradle.kts') => scratch((dir) => { put(dir, { [rel]: text }); return Object.values(scanSource(dir, ['mobile'], { repo: 'mobile', files: [rel] }).counts.mobile).reduce((a, b) => a + b, 0) })
  assert.equal(count('namespace = "com.aiworkdeck.mobile"; applicationId = "com.aiworkdeck.mobile"'), 1)
  assert.equal(count('applicationId = "com.aiworkdeck.mobile.preview"'), 1)
  assert.equal(count('applicationId = "com.aiworkdeck.mobile.anything"'), 1)
  assert.equal(count('package com.aiworkdeck.mobile; val a = "com.aiworkdeck.mobile"', 'android/A.kt'), 1)
  assert.equal(count('    namespace = "com.aiworkdeck.mobile"'), 0)
  assert.equal(count('import com.aiworkdeck.mobile.model.Item', 'android/A.kt'), 0)
})

test('12b: a byte order mark is no neighbour, and a report is no port', () => {
  const short = Buffer.from('公富', 'utf16le')
  assert.deepEqual(found({ 'a.txt': Buffer.concat([Buffer.from([0xff, 0xfe]), short, Buffer.from([0x0a, 0])]) }), ['company.shortName.zh'])
  for (const text of ['{"report":5269}', 'support: 5269', 'export=5269', 'viewport = 5369']) assert.deepEqual(found({ 'a.json': text }), [], text)
  for (const text of ['{"serverPort":5269}', 'BACKEND_PORT=5269', '{"port":5269}']) assert.equal(found({ 'a.json': text }).length, 1, text)
})

test('14b: a mark whose size cannot be read is refused', () => {
  assert.match(validated(({ write }) => write('logo/mark.png', 'no picture')), /assets\.logo\.mark: the size of logo\/mark\.png cannot be read/)
  const svg = (text) => validated(({ json, write }) => { json('brand', (b) => { b.assets.logo.mark = 'logo/mark.svg' }); write('logo/mark.svg', text) })
  assert.match(svg('<svg xmlns="http://www.w3.org/2000/svg" width="1024" height="300"><path d="M0 0"/></svg>'), /must be square.*1024x300/)
  assert.match(svg('<svg xmlns="http://www.w3.org/2000/svg"><path d="M0 0"/></svg>'), /cannot be read/)
  assert.equal(svg('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path d="M0 0"/></svg>'), '')
})

test('every check says how much it looked at, and nothing at all is a failure', () => scratch((dir) => {
  put(dir, { 'official-plugins/.keep': '', 'golden/plugins/strings.json': '{}', 'golden/plugins/manifests.json': '{}' })
  const empty = compare(dir, '--compare', '--scope', 'plugins', '--golden', path.join(dir, 'golden'))
  assert.notEqual(empty.status, 0)
  assert.match(empty.stderr, /plugins: nothing was compared/)
  spawnSync('git', ['init', '-q'], { cwd: dir }); spawnSync('git', ['add', '-A'], { cwd: dir })
  const source = spawnSync(process.execPath, [path.join(KIT_DIR, 'tools/check-source.mjs'), '--root', dir, '--scope', 'desktop'], { encoding: 'utf8' })
  assert.equal(source.status, 1)
  assert.match(source.stderr, /desktop: no file was searched/)
  const full = spawnSync(process.execPath, ['--no-warnings', path.join(KIT_DIR, 'tools/snapshot.mjs'), '--compare', '--scope', 'plugins', '--root', REPO], { encoding: 'utf8' })
  assert.match(full.stdout, /plugins: [\d,]+ texts and values compared/)
  assert.match(spawnSync(process.execPath, [path.join(KIT_DIR, 'tools/validate.mjs'), ACME], { encoding: 'utf8' }).stdout, /valid \(release; \d+ files, \d+ texts checked\)/)
}))
