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

test('a brand without a source address shows the copyright line only', () => {
  const html = evaluate('onesite', `
    import fs from 'node:fs'
    import { renderLegalNoticeHtml } from './legal-notice-html.mjs'
    console.log(JSON.stringify(renderLegalNoticeHtml(fs.readFileSync('taskpane.html', 'utf8'))))`)
  const footer = html.match(/<footer[\s\S]*<\/footer>/)[0]
  assert.match(footer, /独站测试有限公司/)
  assert.doesNotMatch(footer, /<a |<details|AGPL|\{\{/)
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
const parseXml = (file) => execFileSync('python3', ['-I', '-c', 'import sys, xml.dom.minidom as m; print(m.parse(sys.argv[1]).toxml())', file], { encoding: 'utf8' })

test('a name with quotes and & gives valid XML, HTML and scripts', () => {
  const name = `O'Neil & <Sons> "Law"`
  withNames('acme', name, (dir) => {
    const out = path.join(dir, 'out')
    const build = (args) => execFileSync(process.execPath, args, { cwd: addin, stdio: 'pipe', env: { ...process.env, ADDIN_BASE_URL: '', AWD_BRAND_DIR: dir } })
    build(['scripts/build-manifest.mjs', '--out', path.join(out, 'office')])
    // build-wps needs a built task pane; an empty one is enough for the files it writes itself
    const dist = path.join(addin, 'dist')
    const placeholder = !fs.existsSync(dist)
    if (placeholder) { fs.mkdirSync(dist); fs.writeFileSync(path.join(dist, 'taskpane-wps.html'), '<html></html>') }
    try {
      build(['scripts/build-wps.mjs', '--out', path.join(out, 'wps')])
    } finally { if (placeholder) fs.rmSync(dist, { recursive: true }) }
    assert.match(parseXml(path.join(out, 'office/manifest.xml')), /DefaultValue="打开 O'Neil &amp; &lt;Sons&gt; &quot;Law&quot;"/)
    assert.match(parseXml(path.join(out, 'wps/wps/manifest.xml')), /O'Neil &amp; &lt;Sons&gt;/)
    assert.match(parseXml(path.join(out, 'wps/wps/ribbon.xml')), /label="O'Neil &amp; &lt;Sons&gt; &quot;Law&quot;"/)
    parseXml(path.join(out, 'wps/jsplugins.xml'))
    const install = fs.readFileSync(path.join(out, 'wps/install.html'), 'utf8')
    assert.match(install, /<title>O&#39;Neil &amp; &lt;Sons&gt; &quot;Law&quot; - WPS/)
    assert.ok(!install.includes('<Sons>') && !install.includes('<SONS>'))
    for (const f of fs.readdirSync(path.join(out, 'wps/wps/js'))) execFileSync(process.execPath, ['--check', path.join(out, 'wps/wps/js', f)])
  })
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
