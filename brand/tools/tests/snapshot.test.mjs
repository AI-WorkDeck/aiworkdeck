// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { KIT_DIR } from '../lib/brand.mjs'
import { collect, diff } from '../snapshot.mjs'

const REPO = path.resolve(KIT_DIR, '..')
const compare = (root) => spawnSync(process.execPath, [path.join(KIT_DIR, 'tools/snapshot.mjs'), '--compare', '--scope', 'plugins', '--root', root], { encoding: 'utf8' })

/** A copy of the plugin folder in which change() has edited files. */
function changedPlugins(change, { hostReplacesTokens = true } = {}) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-snap-'))
  try {
    fs.cpSync(path.join(REPO, 'official-plugins'), path.join(root, 'official-plugins'), { recursive: true, filter: (p) => !/[\\/](node_modules|target|backend)$/.test(p) })
    // Panel texts are read through the plugin SDK and the context the workbench sends.
    for (const rel of ['sdk/plugin-sdk', 'frontend/src/config', 'frontend/scripts', 'frontend/package.json', 'scripts']) fs.cpSync(path.join(REPO, rel), path.join(root, rel), { recursive: true })
    fs.symlinkSync(KIT_DIR, path.join(root, 'brand'))
    fs.mkdirSync(path.join(root, 'backend/src/main/java'), { recursive: true })
    fs.writeFileSync(path.join(root, 'backend/src/main/java/PluginTexts.java'), hostReplacesTokens ? 'class PluginTexts { String s = BrandConfig.get().resolve("l10n/en-US.json", "en-US"); }' : '')
    change((rel, from, to) => {
      const file = path.join(root, 'official-plugins', rel)
      const text = fs.readFileSync(file, 'utf8')
      assert.ok(text.includes(from), `${rel} contains ${from}`)
      fs.writeFileSync(file, text.replaceAll(from, to))
    })
    return compare(root)
  } finally { fs.rmSync(root, { recursive: true }) }
}

test('names replaced by tokens give the same snapshot, in a language with grammar forms too', () => {
  const file = fs.readdirSync(path.join(REPO, 'official-plugins')).map((p) => `${p}/l10n/tr-TR.json`).find((f) => fs.existsSync(path.join(REPO, 'official-plugins', f)) && /AI WorkDeck('te\b|\[\[)|\[\[brand:loc\]\]/.test(fs.readFileSync(path.join(REPO, 'official-plugins', f), 'utf8')))
  const run = changedPlugins((edit) => {
    const text = fs.readFileSync(path.join(REPO, 'official-plugins', file), 'utf8')
    if (/AI WorkDeck'te\b(?!ki)/.test(text)) edit(file, "AI WorkDeck'te ", '[[brand:loc]] ')
  })
  assert.equal(run.status, 0, run.stderr)
})

test('a token in a plugin text is a difference as long as the plugin host does not replace it', () => {
  const file = 'aifirm-partner/l10n/en-US.json'
  const run = changedPlugins((edit) => { if (fs.readFileSync(path.join(REPO, 'official-plugins', file), 'utf8').includes('AI WorkDeck')) edit(file, 'AI WorkDeck', '[[brand]]') }, { hostReplacesTokens: false })
  assert.equal(run.status, 1)
  assert.match(run.stderr, /after: .*\[\[brand\]\]/)
})

test('a changed name fails and is shown; a wrong grammar form too', () => {
  const file = 'aifirm-partner/l10n/en-US.json'
  const name = fs.readFileSync(path.join(REPO, 'official-plugins', file), 'utf8').includes('AI WorkDeck') ? 'AI WorkDeck' : '[[brand]]'
  const run = changedPlugins((edit) => edit(file, name, 'Other Desk'))
  assert.equal(run.status, 1)
  assert.match(run.stderr, /DIFF {2}plugins\/strings\.json aifirm-partner\/en-US > .*\n\s+before: .*AI WorkDeck.*\n\s+after: /)
})

test('tokens in program code resolve in every language, with the right company name', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-snap-'))
  try {
    // Panel texts are read through the plugin SDK and the context the workbench sends.
    for (const rel of ['sdk/plugin-sdk', 'frontend/src/config', 'frontend/scripts', 'frontend/package.json', 'scripts']) fs.cpSync(path.join(REPO, rel), path.join(root, rel), { recursive: true })
    fs.symlinkSync(KIT_DIR, path.join(root, 'brand'))
    fs.mkdirSync(path.join(root, 'backend/src/main/java'), { recursive: true })
    fs.mkdirSync(path.join(root, 'backend/src/main/java/com/checkba/service'), { recursive: true })
    fs.writeFileSync(path.join(root, 'backend/src/main/java/com/checkba/service/LangText.java'), 'class LangText { String of(String s) { return BrandConfig.get().resolve(s, "zh-CN"); } }')
    const texts = async (source) => { fs.writeFileSync(path.join(root, 'backend/src/main/java/A.java'), source); return Object.values((await collect(root, ['backend'])).backend['strings-code.json'])[0] }
    const before = await texts(`of("北京公富信息技术有限公司的 AI WorkDeck", "BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED", "AI WorkDeck'te", 'AI WorkDeck\\'i', "AI WorkDeck은")`)
    const after = await texts(`of("[[company]]的 [[brand]]", "[[company]]", "[[brand:loc]]", '[[brand:acc]]', "[[brand:topic]]")`)
    assert.equal(Object.keys(before).length, 5)
    assert.deepEqual(after, before)
  } finally { fs.rmSync(root, { recursive: true }) }
})

test('a new text is reported and does not fail; a new config value does', () => {
  const [text] = diff({ a: { 'strings.json': { g: { x: '1' } } } }, { a: { 'strings.json': { g: { x: '1', y: '2' } } } })
  assert.equal(text.added, true)
  const [value] = diff({ a: { 'app.json': { x: 1 } } }, { a: { 'app.json': { x: 1, y: 2 } } })
  assert.equal(value.added, false)
  assert.deepEqual(diff({ a: { 't.xml': 'a\nb' } }, { a: { 't.xml': 'a\nb' } }), [])
})

test('git ignores no file of the brand kit', () => {
  const run = spawnSync('git', ['status', '--porcelain', '--ignored', '--', 'brand'], { cwd: REPO, encoding: 'utf8' })
  assert.equal(run.status, 0, run.stderr)
  assert.deepEqual(run.stdout.split('\n').filter((l) => l.startsWith('!!') && !l.includes('.DS_Store')), [])
})

test('a panel that only mentions brandText in a comment shows its tokens, and that is a difference', () => {
  const run = changedPlugins((edit) => {
    const file = 'pitch-materials/web/panel.js'
    edit(file, '(window.awd?.brandText || String)(', '/* window.awd.brandText */ (')
  })
  assert.equal(run.status, 1)
  assert.match(run.stderr, /pitch-materials > .*panel\.err\./)
})

test('a panel is compared as it ships: its own text function, its dictionary, its SDK; in an older app too', () => {
  for (const [file, from, to, shown] of [
    ['project-im/web/panel-l10n.js', '"panel.inviteJoinHow": "', '"panel.inviteJoinHow": "Changed ', /project-im > .*en-US.*panel\.inviteJoinHow/],
    ['lawfirm-management/web/expenses-l10n.js', '"cloud.intro": "', '"cloud.intro": "Changed ', /lawfirm-management > .*en-US.*cloud\.intro/],
    ['project-im/web/panel-l10n.js', '"panel.inviteJoinHow"', '"panel.renamed"', /project-im > .*en-US.*panel\.inviteJoinHow/],
    // The two changes the reviewer planted: the text function without the brand (the title still has it), a language that is gone
    ['project-im/web/panel.js', "const t = (key, vars = {}) => (window.awd?.brandText || String)(", 'const t = (key, vars = {}) => String(', /project-im > .*en-US.*panel\.inviteJoinHow[^]*sign in to the \[\[brand\]\] app/],
    ['project-im/web/panel-l10n.js', '"en-US": {', '"en-XX": {', /project-im > .*en-US[^]*no texts for this language/],
    ['tencent-meeting/web/awd-plugin-sdk.js', 'return values[key];', "return 'Changed';", /tencent-meeting\/en-US > /],
    ['tencent-meeting/web/awd-plugin-sdk.js', 'packaged[context.language]', 'packaged.none', /tencent-meeting > .*in an older app/],
    ['tencent-meeting/web/panel.js', 'const t = (key) =>', 'const words = (key) =>', /tencent-meeting > [^]*no text function/],
    ['calendar/web/assets/', 'window.awd.brandText(', 'String(', /calendar > .*assets/],
  ]) {
    const run = changedPlugins((edit) => {
      const at = path.join(REPO, 'official-plugins', file)
      edit(file.endsWith('/') ? file + fs.readdirSync(at).find((f) => fs.readFileSync(path.join(at, f), 'utf8').includes(from)) : file, from, to)
    })
    assert.equal(run.status, 1, `${file}: ${from}`)
    assert.match(run.stderr, shown)
  }
})

test('code is told from comments, also behind a quote in a regular expression', async () => {
  const { codeMatches } = await import('../snapshots/common.mjs')
  const file = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'brand-code-')), 'a.js')
  const has = (text) => { fs.writeFileSync(file, text); return codeMatches(file, /\bbrandText\(/) }
  try {
    for (const quote of ['`', "'", '"']) {
      assert.equal(has(`const a = s.replace(/[${quote}*_]/g, '')\n// brandText(x)\n`), false, quote)
      assert.equal(has(`const a = s.replace(/[${quote}*_]/g, '')\nbrandText(x)\n`), true, quote)
    }
    assert.equal(has('const half = a / 2 // brandText(x)\nconst b = c / d\n'), false)
    assert.equal(has("const url = 'https://x.example' + brandText(y)\n"), true, 'the slashes of an address start no comment')
    assert.equal(has('String s = """\n it\'s "one" // text\n """; /* brandText(x) */\n'), false, 'a Java text block')
  } finally { fs.rmSync(path.dirname(file), { recursive: true }) }
})

/** A website with nothing but texts that show the time they see: when a module loads, when a text is asked for, and through each way to ask. */
function clockWebsite(use) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-clock-'))
  const [root, golden] = [path.join(dir, 'site'), path.join(dir, 'golden')]
  const write = (at, text) => { fs.mkdirSync(path.dirname(at), { recursive: true }); fs.writeFileSync(at, text) }
  for (const [file, text] of Object.entries({
    'app/globals.css': ':root { --a: 1px; }',
    'lib/site-config.ts': "export const siteConfig = { otherSite: { id: 'x' } }, siteOrigins = {}, siteConfigOf = () => ({}), publicEntityForHost = () => 'x', SITE_LEGAL_EFFECTIVE_DATE = '', SITE_PRIVACY_EFFECTIVE_DATE = '', US_SITE_ORIGIN = ''",
    'next.config.ts': 'export default { headers: async () => [] }',
    'i18n-config.ts': "export const i18n = { locales: ['en'] }",
    'get-dictionary.ts': "const loaded = Date.now()\nexport const getDictionary = async () => ({ loaded: `AI WorkDeck ${loaded}`, now: `AI WorkDeck ${Date.now()}`, date: `AI WorkDeck ${new Date().toISOString()}`, called: `AI WorkDeck ${Date.parse(Date())}`, given: `AI WorkDeck ${new Date('2001-02-03').toISOString()} ${new Date(5).getTime()} ${new Date() instanceof Date}` })",
    'content/legal/index.ts': "export const loadLegalDoc = async (kind: string) => ({ doc: kind + (Date.now() >= Date.parse('2027-01-02T00:00:00+08:00') ? ' new' : ' old') })",
  })) write(path.join(root, file), text)
  const setClock = (text) => write(path.join(golden, 'website/clock.json'), text)
  const run = (mode) => spawnSync(process.execPath, ['--no-warnings', path.join(KIT_DIR, 'tools/snapshot.mjs'), mode, '--root', root, '--golden', golden], { encoding: 'utf8' })
  return Promise.resolve(use({ root, golden, setClock, run })).finally(() => fs.rmSync(dir, { recursive: true }))
}

test('the website is read at the time in the golden files, never at the time of today', () => clockWebsite(async ({ root, golden, setClock }) => {
  setClock('{ "now": "2031-05-06T07:08:09Z" }')
  const { website } = await collect(root, ['website'], golden)
  const at = Date.parse('2031-05-06T07:08:09Z')
  assert.deepEqual(website['strings.json'].en, {
    loaded: `AI WorkDeck ${at}`, now: `AI WorkDeck ${at}`, date: 'AI WorkDeck 2031-05-06T07:08:09.000Z', called: `AI WorkDeck ${at}`, given: 'AI WorkDeck 2001-02-03T00:00:00.000Z 5 true',
  })
}))

test('recording keeps the time; a text that changes at its date is seen when that time moves', () => clockWebsite(({ golden, setClock, run }) => {
  setClock('{ "now": "2027-01-01T23:59:59+08:00" }')
  const recorded = run('--record')
  assert.equal(recorded.status, 0, recorded.stderr)
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(golden, 'website/clock.json'), 'utf8')), { now: '2027-01-01T23:59:59+08:00' })
  const same = run('--compare')
  assert.equal(same.status, 0, same.stderr)
  setClock('{ "now": "2027-01-02T00:00:00+08:00" }')
  const moved = run('--compare')
  assert.equal(moved.status, 1)
  for (const kind of ['terms', 'privacy', 'mobile-privacy']) assert.match(moved.stderr, new RegExp(`DIFF {2}website/legal-cn\\.json ${kind} en`))
}))

test('without a clear time in the golden files the website is not read at all', () => clockWebsite(async ({ root, golden, setClock }) => {
  await assert.rejects(collect(root, ['website'], golden), /clock\.json/)
  // Without a zone the time would depend on the computer.
  for (const bad of ['{}', '{ "now": "" }', '{ "now": "soon" }', '{ "now": 5 }', '{ "now": "2026-12-31" }', '{ "now": "2026-12-31T12:00:00" }', '{ "now": "2026-13-31T12:00:00Z" }']) {
    setClock(bad)
    await assert.rejects(collect(root, ['website'], golden), /clock\.json/, bad)
  }
}))
