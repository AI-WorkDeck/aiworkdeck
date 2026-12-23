// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Findings of the independent review of step 0 (dev-board#2615). The number in each name is the finding.
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import zlib from 'node:zlib'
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
  copyOf(dir, 'frontend/src', 'frontend/package.json', 'office-addin/taskpane', 'design', 'scripts')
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
  git(ours, 'init', '-q'); git(ours, 'add', '-A'); git(ours, 'commit', '-qm', 'one')
  git(dir, 'clone', '-q', '--bare', ours, fork); git(dir, 'clone', '-q', fork, work)
  git(work, 'remote', 'add', 'upstream', ours); git(work, 'switch', '-qc', 'my-brand')
  put(work, { '.github/workflows/my-desktop.yml': 'mine\n' })
  git(work, 'add', '.github/workflows/my-desktop.yml'); git(work, 'commit', '-qm', 'Build workflow of my brand'); git(work, 'push', '-qu', 'origin', 'my-brand')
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
