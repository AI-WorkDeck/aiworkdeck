// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Another brand (AWD_BRAND_DIR) gets its own id, names, hosts and icons, and nothing of the default brand.
import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const addin = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const brandDir = (name) => path.join(addin, '../brand/fixtures', name)
const run = (brand, args) => execFileSync(process.execPath, args, { cwd: addin, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, ADDIN_BASE_URL: '', AWD_BRAND_DIR: brandDir(brand) } })
const evaluate = (brand, code) => JSON.parse(run(brand, ['--input-type=module', '-e', code]))
const DEFAULT_BRAND = /AI ?WorkDeck|aiworkdeck|workdeck\.ai|5d9024e8/i

test('the manifest of another brand holds its id, names and addresses', () => {
  const out = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-addin-'))
  try {
    run('acme', ['scripts/build-manifest.mjs', '--out', out])
    const manifest = fs.readFileSync(path.join(out, 'manifest.xml'), 'utf8').replace(/<!-- SPDX.*?-->/g, '')
    assert.match(manifest, /<Id>20733bd9-b712-41b2-9606-2d3b52bf759f<\/Id>/)
    assert.match(manifest, /<DisplayName DefaultValue="顶点案头">\s*<Override Locale="en-US" Value="Acme Desk"\/>/)
    assert.match(manifest, /<SupportUrl DefaultValue="https:\/\/www\.acmedesk\.example"\/>/)
    assert.match(manifest, /https:\/\/api\.acmedesk\.example\/office-addin\/taskpane\.html/)
    assert.doesNotMatch(manifest, DEFAULT_BRAND)
    assert.doesNotMatch(manifest, /\[\[|\{\{/)
  } finally { fs.rmSync(out, { recursive: true, force: true }) }
})

test('servers, account links, languages and texts follow the brand', () => {
  const acme = evaluate('acme', `
    import { resolveDefaultServerUrl } from './taskpane/lib/settings.js'
    import { legalUrl, rechargeUrl } from './taskpane/lib/site.js'
    import * as i18n from './taskpane/lib/i18n.js'
    i18n.setLang('fr-FR')
    console.log(JSON.stringify({
      own: resolveDefaultServerUrl('https://x.example', 'https://api.acmedesk.test'),
      ours: resolveDefaultServerUrl('https://x.example', 'https://addin.aiworkdeck.com'),
      account: rechargeUrl('https://api.acmedesk.example'), none: rechargeUrl('https://addin.aiworkdeck.com'),
      terms: legalUrl('https://api.acmedesk.test', 'terms'),
      languages: i18n.OFFERED_LOCALES.map((l) => l.code), french: i18n.getLangTag(), port: i18n.t('serverUrlPlaceholder'), name: i18n.brandName() }))`)
  assert.deepEqual(acme, {
    own: 'https://api.acmedesk.test', ours: 'https://x.example',
    account: 'https://acmedesk.example/account', none: '',
    terms: 'https://acmedesk.test/legal/terms',
    languages: ['zh-CN', 'zh-TW', 'en-US', 'ja-JP', 'ko-KR', 'tr-TR'], french: 'en-US',
    port: 'e.g. https://ai.yourfirm.com or http://127.0.0.1:5469', name: 'Acme Desk',
  })
})

test('a brand without a source address shows its copyright line and the original project, without links', () => {
  const html = evaluate('onesite', `
    import fs from 'node:fs'
    import { renderLegalNoticeHtml } from './legal-notice-html.mjs'
    console.log(JSON.stringify(renderLegalNoticeHtml(fs.readFileSync('taskpane.html', 'utf8'))))`)
  const footer = html.match(/<footer[\s\S]*<\/footer>/)[0]
  assert.match(footer, /独站测试有限公司/)
  assert.match(footer, /Based on AI WorkDeck/)
  assert.doesNotMatch(footer, /<a |<details|\{\{/)
})

/** A copy of a test brand with other names, for as long as run() takes. */
function withNames(brand, name, run) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brand-'))
  try {
    fs.cpSync(brandDir(brand), dir, { recursive: true })
    const file = path.join(dir, 'brand.json')
    const json = JSON.parse(fs.readFileSync(file, 'utf8'))
    json.name.full = name
    json.name.locales['zh-CN'].full = name
    fs.writeFileSync(file, JSON.stringify(json))
    return run(dir)
  } finally { fs.rmSync(dir, { recursive: true, force: true }) }
}
/** Reads files with a real XML parser: every attribute value and text, by element. A file that is not well-formed fails. */
const parseXml = (...files) => JSON.parse(execFileSync('python3', ['-I', '-c', `
import json, sys, xml.etree.ElementTree as E
def walk(e): return [e.tag.split('}')[-1], e.attrib, (e.text or '').strip(), [walk(c) for c in e]]
print(json.dumps([walk(E.parse(f).getroot()) for f in sys.argv[1:]]))`, ...files], { encoding: 'utf8' }))
const find = (node, tag) => [...(node[0] === tag ? [node] : []), ...node[3].flatMap((child) => find(child, tag))]

const NAMES = [`O'Neil & <Sons> "Law"`, 'A--B', '-A-', 'A--', '--', ']]> x', '<!-- x -->', '&amp; &#39; &lt;', `$& $1 $\` $'`, '`${x}` \\ %s', 'Ünï 案头 😀', '[[brand]]']

test('any name gives XML, HTML and scripts that a parser reads back as that name', () => {
  // build-wps needs a built task pane; an empty one is enough for the files it writes itself
  const dist = path.join(addin, 'dist')
  const placeholder = !fs.existsSync(dist)
  if (placeholder) { fs.mkdirSync(dist); fs.writeFileSync(path.join(dist, 'taskpane-wps.html'), '<html></html>') }
  try {
    for (const name of NAMES) withNames('acme', name, (dir) => {
      const out = path.join(dir, 'out')
      const build = (args) => execFileSync(process.execPath, args, { cwd: addin, stdio: 'pipe', env: { ...process.env, ADDIN_BASE_URL: '', AWD_BRAND_DIR: dir } })
      build(['scripts/build-manifest.mjs', '--out', path.join(out, 'office')])
      build(['scripts/build-wps.mjs', '--out', path.join(out, 'wps')])
      fs.writeFileSync(path.join(out, 'Info.plist'), build(['--input-type=module', '-e', `import { infoPlist } from './installer/plist.mjs'; process.stdout.write(infoPlist('1.2.3'))`]))
      const [office, wps, ribbon, jsplugins, plist] = parseXml(path.join(out, 'office/manifest.xml'), path.join(out, 'wps/wps/manifest.xml'),
        path.join(out, 'wps/wps/ribbon.xml'), path.join(out, 'wps/jsplugins.xml'), path.join(out, 'Info.plist'))
      assert.equal(find(office, 'ProviderName')[0][2], name.trim())
      assert.equal(find(office, 'DisplayName')[0][1].DefaultValue, name)
      assert.equal(find(office, 'String').find((s) => s[1].id === 'TaskpaneButton.Label')[1].DefaultValue, `打开 ${name}`)
      assert.equal(find(office, 'Override').find((o) => o[1].Value.startsWith('Open '))[1].Value, `Open ${name}`)
      assert.equal(find(wps, 'Description')[0][2], `${name} 法律 AI 工作台`)
      assert.equal(find(ribbon, 'tab')[0][1].label, name)
      assert.equal(find(jsplugins, 'jspluginonline').length, 3)
      assert.ok(find(plist, 'string').some((s) => s[2] === `安装 ${name} Office 插件`))
      const install = fs.readFileSync(path.join(out, 'wps/install.html'), 'utf8')
      assert.ok(!install.includes('<Sons>') && !install.includes('<SONS>') && !install.includes('<title><!--'))
      for (const f of fs.readdirSync(path.join(out, 'wps/wps/js'))) execFileSync(process.execPath, ['--check', path.join(out, 'wps/wps/js', f)])
    })
  } finally { if (placeholder) fs.rmSync(dist, { recursive: true }) }
})

test('a server address with & and a missing part of the template', async () => {
  const out = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-addin-'))
  try {
    run('acme', ['scripts/build-manifest.mjs', '--url', 'https://x.example/a&b', '--out', out])
    const [office] = parseXml(path.join(out, 'manifest.xml'))
    assert.equal(find(office, 'SourceLocation')[0][1].DefaultValue, 'https://x.example/a&b/taskpane.html')
    assert.equal(find(office, 'AppDomain')[0][2], 'https://x.example')
  } finally { fs.rmSync(out, { recursive: true, force: true }) }
  const { rewriteXml } = await import('../xml.mjs')
  const same = '<?xml version="1.0"?>\n<a  b = \'1 &gt; 0\' c="">\n<!-- x --><d/>t &amp; u</a>\n'
  assert.equal(rewriteXml(same, (v) => v), same, 'what does not change stays byte for byte')
  assert.throws(() => rewriteXml('<a b="1></a>', (v) => v), /not XML/)
  assert.throws(() => rewriteXml('<a/>x\u0001', (v) => v + '\u0001'), /character/)
})

test('every language the brand offers has its own texts in the built task pane', () => {
  // Vite turns import.meta.glob into imports of all locale files; loadDictionaries gets that object.
  const code = `
    import fs from 'node:fs'
    import * as i18n from './taskpane/lib/i18n.js'
    const modules = {}
    for (const f of fs.readdirSync('taskpane/locales').sort()) modules['../locales/' + f] = await import(process.cwd() + '/taskpane/locales/' + f)
    i18n.loadDictionaries(modules)
    i18n.setLang('ja-JP')
    console.log(JSON.stringify({ codes: Object.keys(i18n.LOCALE_DICTIONARIES).sort(), project: i18n.t('defaultProjectName') }))`
  const acme = evaluate('acme', code)
  assert.deepEqual(acme.codes, ['en-US', 'ja-JP', 'ko-KR', 'tr-TR', 'zh-CN', 'zh-TW'])
  assert.equal(acme.project, '一時プロジェクト')
  assert.equal(evaluate('../aiworkdeck', code).codes.length, 20)
})

test('a missing name form in an offered language stops, it does not hide the other languages', () => {
  const code = `
    import * as i18n from './taskpane/lib/i18n.js'
    let error = ''
    try { i18n.loadDictionaries({ '../locales/ja-JP.js': { default: { x: '[[brand:nothere]]' } } }) } catch (e) { error = e.message }
    console.log(JSON.stringify(error))`
  assert.match(evaluate('acme', code), /\[\[brand:nothere\]\] has no value/)
})

test('another brand names itself and the original project in the legal notice, without contributors and a trademark claim', () => {
  const footer = (dir) => execFileSync(process.execPath, ['--input-type=module', '-e', `
    import fs from 'node:fs'
    import { renderLegalNoticeHtml } from './legal-notice-html.mjs'
    process.stdout.write(renderLegalNoticeHtml(fs.readFileSync('taskpane.html', 'utf8')).split('<footer')[1].split('</footer>')[0])`],
  { cwd: addin, encoding: 'utf8', env: { ...process.env, AWD_BRAND_DIR: dir } })
  const copy = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-'))
  try {
    fs.cpSync(brandDir('acme'), copy, { recursive: true })
    const file = path.join(copy, 'brand.json')
    const brand = JSON.parse(fs.readFileSync(file, 'utf8'))
    brand.source = { url: 'https://git.acmedesk.example/desk', noticeText: { zh: '顶点的说明。', en: 'Notice of Acme.' } }
    fs.writeFileSync(file, JSON.stringify(brand))
    for (const [dir, own] of [[brandDir('acme'), ''], [copy, 'Notice of Acme. ']]) {
      const html = footer(dir)
      assert.match(html, />© 2026 Acme Testing Ltd</)
      assert.ok(html.includes(`>${own}Based on AI WorkDeck. Copyright 2026 `), html)
      assert.doesNotMatch(html, /and Acme Desk contributors|贡献者|商标|a trademark|Trademark(?!")/)
      assert.deepEqual([...html.matchAll(/href="([^"]+)\/LICENSE"/g)].map((m) => m[1]), own ? Array(2).fill('https://git.acmedesk.example/desk/blob/master') : [])
    }
  } finally {
    fs.rmSync(copy, { recursive: true })
  }
})

test('where the brand sells no top-up, the add-in offers none and names the operator', () => {
  const read = (brand, server) => evaluate(brand, `
    import { rechargeTitleKey, rechargeUrl, sellsTopUp, signUpUrl } from './taskpane/lib/site.js'
    console.log(JSON.stringify([sellsTopUp('${server}'), rechargeUrl('${server}'), !!signUpUrl('${server}'), rechargeTitleKey('${server}')]))`)
  assert.deepEqual(read('acme', 'https://api.acmedesk.example'), [true, 'https://acmedesk.example/account', true, 'rechargeTitle'])
  const own = JSON.parse(fs.readFileSync(path.join(brandDir('onesite'), 'brand.json'), 'utf8')).sites.cn.hosts.cloudBackend
  assert.deepEqual(read('onesite', own), [false, '', true, 'recharge'])
  assert.deepEqual(read('onesite', 'https://addin.yourfirm.com'), [false, '', false, 'recharge'])
  const session = fs.readFileSync(path.join(addin, 'taskpane/lib/chatSession.js'), 'utf8')
  assert.equal(session.match(/'quotaExhaustedNotice'/g).length, session.match(/sellsTopUp\([^)]*\) \? 'quotaExhaustedNotice' : 'quotaExhaustedNoticeNoTopUp'/g).length)
})
