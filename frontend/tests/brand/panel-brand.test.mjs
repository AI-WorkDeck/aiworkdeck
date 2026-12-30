// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Plugin panels carry [[...]] tokens; the host sends the values in the panel's language.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { panelBrand } from '../../src/config/brand.js'
import { BUSINESS_PLUGINS } from '../../scripts/business-plugin-stamp.mjs'
import { listTokens } from '../../../brand/tools/lib/tokens.mjs'

test('the panel context names the product in the language of the app', () => {
  const tr = panelBrand('tr-TR')
  assert.equal(tr.name, 'AI WorkDeck')
  assert.equal(tr.texts['brand:acc'], "AI WorkDeck'i")
  assert.match(tr.mark, /^data:image\/png;base64,/)
  assert.ok(tr.mark.length < 40000)
  assert.equal(panelBrand('xx-XX').name, 'AI WorkDeck')
})

test('a panel gets the contact and website of the site in use (review 8)', () => {
  assert.equal(panelBrand('en-US', 'intl').texts['support.email'], 'hi@workdeck.ai')
  assert.equal(panelBrand('en-US', 'intl').texts['web.origin'], 'https://www.workdeck.ai')
  assert.equal(panelBrand('en-US', 'cn').texts['support.email'], 'hi@aiworkdeck.com')
  assert.equal(panelBrand('en-US', 'unknown').texts['web.origin'], 'https://www.aiworkdeck.com')
  assert.match(readFileSync(new URL('../../src/components/PluginPane.vue', import.meta.url), 'utf8'), /brand: panelBrand\(getAppLanguage\(\), siteLinks\(\)\.current\)/)
})

test('tokens in what a user wrote stay as written; those in our text are filled (review 2)', async () => {
  const { compileMessage } = await import('../../scripts/panel-messages.mjs')
  const window = { awd: { brandText: (text) => text.replaceAll('[[brand]]', 'Acme') } }
  const run = async (message, values) => {
    // As a module, the way the panel build loads it
    const code = `export default (window) => { const $b = (t) => window.awd.brandText(t); return ${compileMessage(message)} }`
    const fn = (await import(`data:text/javascript,${encodeURIComponent(code)}`)).default(window)
    const ctx = { normalize: (parts) => parts.join(''), interpolate: (v) => v, named: (k) => values[k], plural: (forms) => forms[0], type: 'text' }
    return typeof fn === 'function' ? fn(ctx) : fn
  }
  assert.equal(await run('Delete "{title}" from [[brand]]?', { title: 'Review [[brand]]' }), 'Delete "Review [[brand]]" from Acme?')
  assert.equal(await run('Open [[brand]]', {}), 'Open Acme')
  const key = '</script>\u2028"x'
  assert.doesNotMatch(compileMessage({ [key]: 'a' }), /[<>\u2028]/)
  assert.deepEqual(Object.keys(await run({ [key]: 'a' }, {})), [key])
  assert.doesNotMatch(readFileSync(new URL('../../plugin-app/adapters/i18n.js', import.meta.url), 'utf8'), /postTranslation/)
})

test('the logo in an empty panel also shows in an older app, from the packaged file (review 5)', () => {
  for (const id of ['clipboard', 'favorites']) {
    const source = readFileSync(new URL(`../../plugin-app/${id}/Panel.vue`, import.meta.url), 'utf8')
    const expression = source.match(/brandMark: (.+),\n/)[1]
    const mark = (window) => new Function('window', `return ${expression}`)(window)
    assert.equal(mark({ awd: { context: {} }, AWD_PACKAGED_BRAND: { mark: 'data:packed' } }), 'data:packed')
    assert.equal(mark({ awd: { context: { brand: { mark: 'data:host' } } }, AWD_PACKAGED_BRAND: { mark: 'data:packed' } }), 'data:host')
    assert.equal(mark({ awd: { context: {} } }), '')
  }
})

test('a bundled panel holds no product name, and the host has a value for every token it uses', () => {
  for (const id of BUSINESS_PLUGINS) {
    const dir = new URL(`../../../official-plugins/${id}/web/assets/`, import.meta.url)
    const code = readdirSync(dir).filter((f) => f.endsWith('.js')).map((f) => readFileSync(new URL(f, dir), 'utf8').replace(/^\/\*![\s\S]*?\*\//, '')).join('\n')
    assert.doesNotMatch(code, /AI[ -]WorkDeck|aiworkdeck\.com/, id)
    const used = new Set(listTokens(code))
    if (id !== 'favorites') assert.ok(used.size, `${id} uses tokens`)
    const known = new Set(['tr-TR', 'ko-KR', 'de-DE'].flatMap((l) => Object.keys(panelBrand(l).texts)))
    for (const token of used) assert.ok(known.has(token), `${id}: [[${token}]]`)
  }
})

test('the hand-written panels hold no product name either', () => {
  const root = new URL('../../../official-plugins/', import.meta.url)
  const known = new Set(['tr-TR', 'ko-KR', 'de-DE'].flatMap((l) => Object.keys(panelBrand(l).texts)))
  for (const id of readdirSync(root).filter((d) => !d.includes('.') && !BUSINESS_PLUGINS.includes(d))) {
    const web = new URL(`${id}/web/`, root)
    for (const file of readdirSync(web).filter((f) => /\.(js|html|css)$/.test(f))) {
      const text = readFileSync(new URL(file, web), 'utf8').split('\n').filter((l) => !/SPDX-/.test(l)).join('\n')
      assert.doesNotMatch(text, /AI[ -]WorkDeck|AIWorkDeck|\.aiworkdeck/, `${id}/${file}`)
      for (const token of listTokens(text)) assert.ok(known.has(token), `${id}/${file}: [[${token}]]`)
    }
  }
})

test('panel titles name the product as before, also in an older app (review 6)', () => {
  const root = new URL('../../../official-plugins/', import.meta.url)
  const read = (f) => readFileSync(new URL(f, root), 'utf8')
  const sdk = read('../sdk/plugin-sdk/awd-plugin-sdk.js')
  const packaged = { 'zh-CN': { brand: 'Acme 中' }, 'en-US': { brand: 'Acme' } }
  const open = (html, code, context, packed) => {
    const document = { title: read(html).match(/<title>(.*?)<\/title>/)[1], documentElement: {}, body: { dataset: {} } }
    const window = { parent: {}, addEventListener() {}, AWD_PACKAGED_BRAND: packed }
    new Function('window', sdk)(window)
    window.awd.context = context
    new Function('window', 'document', 'context', 'localStorage', code)(window, document, context, { getItem: () => '' })
    return document.title
  }
  const im = read('project-im/web/panel.js'), dpia = read('dpia-workbench/web-src/main.jsx'), meeting = read('tencent-meeting/web/panel.js'), firm = read('lawfirm-management/web/panel.js')
  const cases = {
    'project-im': ['项目沟通', 'Project Chat', `${im.slice(im.indexOf('const PAGE_TITLE'), im.indexOf('\n', im.indexOf('const PAGE_TITLE')))}
      const EN_EXACT = { ${im.match(/'项目沟通 · .*/)[0]} }; const trEn = (s) => EN_EXACT[s] || s, translateSubtree = () => {}; let enObserverReady = true, MutationObserver;
      ${im.slice(im.indexOf('  function maybeEnableEnglish('), im.indexOf('    translateSubtree(document.body);'))} }
      maybeEnableEnglish(context)`],
    'dpia-workbench': ['DPIA 工作台', 'DPIA Workbench', `${dpia.slice(dpia.indexOf('const PAGE_TITLE'), dpia.indexOf('\n', dpia.indexOf('const PAGE_TITLE')))}
      let isEnglishMode = context.language === 'en-US'; const EN_EXACT = { ${dpia.match(/'DPIA 工作台 · .*/)[0]} }; const trEn = (s) => isEnglishMode && EN_EXACT[s] || s
      ${dpia.slice(dpia.indexOf('function showTitle('), dpia.indexOf('\n}', dpia.indexOf('function showTitle(')) + 2)}
      showTitle()`],
    'lawfirm-management': ['律所管理', 'Law Firm Management', `${firm.match(/const PAGE_TITLE = .*/)[0]}
      const tx = (s) => context.language === 'en-US' && s === '律所管理 · [[brand]]' ? 'Law Firm Management · [[brand]]' : s; ${firm.match(/document\.title = \(window[^;]+;/)[0]}`],
    'tencent-meeting': ['腾讯会议', 'Tencent Meeting', `const locale = context.language, t = () => locale === 'zh-CN' ? '腾讯会议' : 'Tencent Meeting'; ${meeting.match(/document\.title = [^;]+;/)[0]}`],
  }
  for (const [id, [zh, en, code]] of Object.entries(cases)) {
    const html = `${id}/web/index.html`
    assert.doesNotMatch(read(html), /\[\[/, `${id}: the build check refuses a token in a page`)
    assert.equal(open(html, code, { language: 'zh-CN', brand: panelBrand('zh-CN') }), `${zh} · AI WorkDeck`, id)
    assert.equal(open(html, code, { language: 'en-US', brand: panelBrand('en-US') }), `${en} · AI WorkDeck`, id)
    assert.equal(open(html, code, { language: 'zh-CN' }, packaged), `${zh} · Acme 中`, `${id}, older app`)
    assert.equal(open(html, code, { language: 'en-US' }, packaged), `${en} · Acme`, `${id}, older app`)
  }
  const text = dpia.slice(dpia.indexOf('const packedName'), dpia.indexOf('\nfunction trEn'))
  const connecting = (packed) => new Function('window', `${text}; return [CONNECTING, EN_EXACT[CONNECTING]]`)({ AWD_PACKAGED_BRAND: packed })
  assert.deepEqual(connecting(packaged), ['正在连接 Acme 中…', 'Connecting to Acme…'])
  assert.deepEqual(connecting(undefined), ['正在连接…', 'Connecting…'])
})
