// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 首次花余额之前先说单价，点了「继续」才调用（dev-board#2827）。对话里的收费工具由后端停下来问，见
// AgentOrchestratorDestructiveConfirmTest / PaidServicePricesTest；这里是界面上的按钮和两张扫描识别卡。
import test from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, readFileSync, readdirSync } from 'node:fs'
import { createRequire } from 'node:module'
import { createWritingAssistanceHost } from '../../src/composables/writingAssistanceHost.js'
import { createPriceNotice, createCardPrice } from '../../src/utils/priceNotice.js'

const read = (path) => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const settle = async () => { for (let i = 0; i < 6; i++) await new Promise((r) => setImmediate(r)) }
const deferred = () => { let resolve, reject; const promise = new Promise((a, b) => { resolve = a; reject = b }); return { promise, resolve, reject } }

const ROWS = [
  { service: 'pkulaw', op: '*', cents: 60 },
  { service: 'qichacha', op: '*', cents: 30 }, { service: 'qichacha', op: 'eci_info', cents: 100 },
  { service: 'ocr', op: 'recognize', cents: 9 },
]
const priced = (ask, site = 'cn', payer = `${site}:a#1`) => ({ site, payer, ask, services: ROWS.filter((r) => ask.includes(r.service)) })

/** 一个会记住「继续」的假后端；log 是用户看到和发生的事，按先后 */
function fixture(over = {}) {
  const log = [], dialogs = [], agreed = new Set()
  const answers = [...(over.answers || [])]
  const notice = createPriceNotice({
    getNotice: over.getNotice || (async (services, always) => priced(services.filter((s) => always || !agreed.has(s)), over.site)),
    agree: over.agree || (async (site, services) => { services.forEach((s) => agreed.add(s)); return { agreed: true } }),
    showDialog: async (opts) => {
      dialogs.push(opts); log.push('dialog')
      assert.ok(dialogs.length < 10, 'the question does not come to an end')
      return { confirm: answers.length ? answers.shift() : true }
    },
    t: (key, p) => p ? `${key}(${p.price})` : key,
    timeoutMs: 30,
  })
  return { ...notice, dialogs, log, agreed }
}

test('the first use names the price of each service and asks; after Continue it does not ask again', async () => {
  const f = fixture()
  assert.deepEqual(await f.tellPrice(['law', 'company']), { payer: 'cn:a#1' })
  assert.deepEqual(f.dialogs, [{
    title: 'prices.listTitle', content: 'prices.law  prices.perCall(¥0.6)\nprices.company  prices.perCall(prices.from(¥0.3))',
    showCancel: true, confirmText: 'prices.go', cancelText: 'prices.notNow',
  }])
  assert.deepEqual([...f.agreed], ['pkulaw', 'qichacha'])
  assert.deepEqual(await f.tellPrice(['law']), { payer: 'cn:a#1' })
  assert.equal(f.dialogs.length, 1)
})

test('Not now spends nothing and is asked again next time', async () => {
  const f = fixture({ answers: [false, false] })
  assert.equal(await f.tellPrice(['ocr']), false)
  assert.equal(await f.tellPrice(['ocr']), false)
  assert.equal(f.dialogs.length, 2)
  assert.equal(f.agreed.size, 0)
})

test('nothing to ask: go on without a window', async () => {
  const f = fixture({ getNotice: async () => ({ site: '', payer: 'cn:a#1', ask: [], services: [] }) })
  assert.deepEqual(await f.tellPrice(['law']), { payer: 'cn:a#1' })
  assert.equal(await f.priceLines(['law']), '')
  assert.equal(f.dialogs.length, 0)
})

for (const [name, getNotice] of [
  ['the website gives no price', async (services) => ({ site: 'cn', ask: services, services: [] })],
  ['only one of two prices is there', async (services) => ({ site: 'cn', ask: services, services: ROWS.slice(0, 1) })],
  ['the question fails', async () => { throw new Error('offline') }],
  ['the question is never answered', () => new Promise(() => {})],
  ['the answer makes no sense', async () => null],
]) {
  test(`no price, no go-ahead: ${name}`, async () => {
    const f = fixture({ getNotice, answers: [false] })
    assert.equal(await f.tellPrice(['law', 'company']), false)
    assert.deepEqual(f.dialogs, [{ content: 'prices.unavailable', showCancel: true, confirmText: 'prices.retry', cancelText: 'prices.notNow' }])
    assert.equal(await f.priceLines(['law', 'company']), null)
    assert.equal(f.agreed.size, 0)
  })
}

test('Try again asks once more and then shows the price', async () => {
  let asked = 0
  const f = fixture({ getNotice: async (services) => ++asked === 1 ? { site: 'cn', ask: services, services: [] } : priced(services) })
  assert.deepEqual(await f.tellPrice(['law']), { payer: 'cn:a#1' })
  assert.deepEqual(f.dialogs.map((d) => d.content), ['prices.unavailable', 'prices.law  prices.perCall(¥0.6)'])
})

test('a price seen for one site or account is no yes for another', async () => {
  for (const next of ['cn:b#2', 'cn:a#2']) {
    let payer = 'cn:a#1'
    const said = [], f = fixture({
      getNotice: async (services) => priced(services, 'cn', payer),
      agree: async (seen) => { said.push(seen); payer = next; return { agreed: seen === next } },
    })
    assert.deepEqual(await f.tellPrice(['law']), { payer: next })
    assert.deepEqual(said, ['cn:a#1', next])
    assert.equal(f.dialogs.length, 2)
  }
  let site = 'cn'
  const f = fixture({
    getNotice: async (services) => priced(services, site),
    agree: async (seen) => { site = 'intl'; return { agreed: seen === 'intl:a#1' } },
  })
  assert.deepEqual(await f.tellPrice(['law']), { payer: 'intl:a#1' })
  assert.deepEqual(f.dialogs.map((d) => d.content), ['prices.law  prices.perCall(¥0.6)', 'prices.law  prices.perCall($0.60)\nprices.rounded'])
})

test('a line for windows that already ask, also when the service was agreed to before', async () => {
  const f = fixture()
  await f.tellPrice(['ocr'])
  assert.equal(await f.priceLines(['ocr']), 'prices.ocr  prices.perPage(¥0.09)')
  assert.deepEqual(await f.knownPriceLines(['ocr']), { text: 'prices.ocr  prices.perPage(¥0.09)', payer: 'cn:a#1' })
  assert.equal(f.dialogs.length, 1)
})

test('a window that already asks does not open without its price', async () => {
  let asked = 0
  const getNotice = async (services) => ++asked < 3 ? { site: 'cn', ask: services, services: [] } : priced(services)
  assert.equal(await fixture({ getNotice, answers: [false] }).knownPriceLines(['ocr']), null)
  const f = fixture({ getNotice })
  assert.deepEqual(await f.knownPriceLines(['ocr']), { text: 'prices.ocr  prices.perPage(¥0.09)', payer: 'cn:a#1' })
  assert.deepEqual(f.dialogs.map((d) => d.confirmText), ['prices.retry'])
})

// —————— 真的按钮：先看到价格，再调用 ——————

/** 源文件的方法，换掉它的 import */
function methodsOf(path, deps, pick) {
  const source = read(path)
  const script = path.endsWith('.vue') ? source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>')) : source
  const names = [...script.matchAll(/^import \{([\s\S]*?)\} from .*$/gm)].flatMap((m) => m[1].split(',').map((n) => n.trim()).filter(Boolean))
    .concat([...script.matchAll(/^import (\w+) from .*$/gm)].map((m) => m[1]))
  const body = script.replace(/^import [\s\S]*?from .*$/gm, '').replace(/^export default/m, 'return').replace(/^export /gm, '')
  return new Function(...names, 'uni', body + (pick ? `\nreturn ${pick}` : ''))(...names.map((n) => deps[n]), deps.uni)
}
const editorHost = (f) => createWritingAssistanceHost({ projectId: 1, fileId: 2, userId: 3, execute: async () => ({}), send() {}, writable: true, language: 'zh-CN',
  storage: { getItem: () => null, setItem() {} }, translate: (k) => k, tellPrice: f.tellPrice,
  api: { list: async () => ({ items: [] }), lookup: async (id, data) => { f.log.push('call'); f.payer = data.payer; return {} } } })
const uni = { showLoading() {}, hideLoading() {}, showToast() {} }

const ENTRIES = {
  'look up a selection in the editor': { price: /prices\.law .*¥0\.6/, async start(f) {
    const host = editorHost(f)
    await host.handle({ type: 'writing-request', id: 1, session: host.session, action: 'lookup', data: { kind: 'LAW', text: '民法典' } })
    host.destroy()
  } },
  'check online': { price: /prices\.law .*¥0\.6[\s\S]*prices\.company .*¥0\.3/, start(f) {
    const { methods } = methodsOf('components/InsightPane.vue', { tellPrice: f.tellPrice, parseDocInsight: async (...args) => { f.log.push('call'); f.payer = args[2] } })
    return methods[Object.keys(methods).find((name) => String(methods[name]).includes('parseDocInsight('))]
      .call({ pid: 1, did: 2, canWrite: true, canParse: true, prepareDocument: async () => true, load: async () => {}, $t: (k) => k, $emit() {} })
  } },
  'look up one law again': { price: /prices\.law .*¥0\.6/, start: (f) => refresh(f, 'LAW') },
  'look up one company again': { price: /prices\.company .*¥0\.3/, start: (f) => refresh(f, 'COMPANY') },
  'recognise a screenshot': { price: /prices\.ocr .*¥0\.09/, start(f) {
    const methods = methodsOf('pages/project-overview/ocrActions.js', { tellPrice: f.tellPrice, ocrRecognize: async (...args) => { f.log.push('call'); f.payer = args[1]; return {} }, uni }, 'ocrActionMethods')
    return methods.ocrDoRecognize.call({ ocrImageDataUrl: 'data:x', closeOcrOverlay() {}, $t: (k) => k })
  } },
}
const pane = (over) => ({ pid: 1, did: 2, canWrite: true, entities: [], details: {}, detailLoading: {}, detailErr: {}, $t: (k) => k, ...over })
function refresh(f, kind, vm = pane()) {
  const { methods } = methodsOf('components/InsightPane.vue', { tellPrice: f.tellPrice, unwrap: (v) => v, refreshDocInsightEntity: async (...args) => { f.log.push('call'); f.payer = args[2]; return {} } })
  return methods.refreshEntity.call(vm, { id: 5, kind })
}

for (const [name, entry] of Object.entries(ENTRIES)) {
  test(`${name}: the price is on screen before the service is called`, async () => {
    const f = fixture()
    await entry.start(f)
    assert.deepEqual(f.log, ['dialog', 'call'])
    assert.match(f.dialogs[0].content, entry.price)
    assert.equal(f.payer, 'cn:a#1', 'the call names the account that saw the price')
  })
  test(`${name}: Not now, no price or a slow price means no call`, async () => {
    for (const over of [
      { answers: [false] },
      { answers: [false], getNotice: async (services) => ({ site: 'cn', ask: services, services: [] }) },
      { answers: [false], getNotice: () => new Promise(() => {}) },
    ]) {
      const f = fixture(over)
      await entry.start(f)
      assert.deepEqual(f.log, ['dialog'])
    }
  })
}

test('a slow price: the service waits for it', async () => {
  const wait = deferred()
  const f = fixture({ getNotice: async (services) => { await wait.promise; return priced(services) } })
  const done = ENTRIES['look up one law again'].start(f)
  await settle()
  assert.deepEqual(f.log, [])
  wait.resolve()
  await done
  assert.deepEqual(f.log, ['dialog', 'call'])
})

test('another document was opened while the price was on screen: no call for the one before', async () => {
  const vm = pane()
  const f = fixture()
  const tellPrice = async (services) => { const ok = await f.tellPrice(services); vm.did = 3; return ok }
  await refresh({ ...f, tellPrice }, 'LAW', vm)
  assert.deepEqual(f.log, ['dialog'])
})

// —————— 扫描识别的两张卡 ——————

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse, compileScript } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')

function card(t, name, price) {
  const compiled = compileScript(parse(read(`components/${name}.vue`)).descriptor, { id: name, inlineTemplate: true }).content
    .replace(/^import \{([^}]*)\} from ['"]vue['"]$/gm, (_, names) => `const {${names.replace(/ as /g, ': ')}} = Vue`)
    .replace(/^import .*$/gm, '').replace('export default', 'return')
  const Card = new Function('Vue', 't', compiled)(Vue, (key) => key)
  const events = [], host = document.createElement('div')
  const app = Vue.createApp({ render: () => Vue.h(Card, {
    state: { phase: 'choose', localAvailable: true, files: [{ id: 1, name: 'a.pdf' }], notice: 'n', reason: 'r' }, price: price.value,
    onChoose: (...args) => events.push(args[0]), onCancel: () => events.push('cancel'), onRetryPrice: () => events.push('retry'),
  }) })
  app.config.warnHandler = () => {}
  app.mount(host)
  t.after(() => app.unmount())
  const button = (label) => [...host.querySelectorAll('button')].find((b) => b.textContent.trim() === label)
  return { events, button, text: () => host.textContent }
}
for (const [name, paid, free] of [
  ['OcrRoutingCard', { 'admin.ocrChoiceCloudBtn': 'cloud' }, { 'admin.ocrChoiceLocalBtn': 'local', 'admin.ocrChoiceCancel': 'cancel' }],
  ['OcrConsentCard', { 'chat.ocrConsentAllowOnce': 'once', 'chat.ocrConsentAlways': 'always' }, { 'chat.ocrConsentSkip': 'skip', '✕': 'cancel' }],
]) {
  test(`${name}: the paid button waits for the price, the others do not`, async (t) => {
    const price = Vue.ref({ state: 'loading', text: '' })
    const c = card(t, name, price)
    const paidDisabled = () => Object.keys(paid).map((label) => c.button(label).disabled)
    assert.ok(paidDisabled().every(Boolean))
    for (const label of Object.keys(free)) c.button(label).click()
    assert.deepEqual(c.events, Object.values(free))

    price.value = { state: 'unknown', text: '' }; await Vue.nextTick()
    assert.ok(paidDisabled().every(Boolean))
    assert.match(c.text(), /prices\.unavailable/)
    c.button('prices.retry').click()
    assert.equal(c.events.at(-1), 'retry')

    price.value = { state: 'ready', text: 'one page ¥0.09' }; await Vue.nextTick()
    assert.match(c.text(), /one page ¥0\.09/)
    assert.doesNotMatch(c.text(), /prices\.unavailable/)
    for (const label of Object.keys(paid)) c.button(label).click()
    assert.deepEqual(c.events.slice(-Object.keys(paid).length), Object.values(paid))
  })
}

test('the price of a card: loading, then the answer; an answer for the card before is dropped', async () => {
  const asked = [], seen = []
  const price = createCardPrice(() => { const d = deferred(); asked.push(d); return d.promise }, (value) => seen.push(value))
  price.load(); price.load()
  asked[1].resolve(null); await settle()
  asked[0].resolve('old'); await settle()
  price.load(); asked[2].resolve('new'); await settle()
  price.load(); price.stop(); asked[3].resolve('late'); await settle()
  const loading = { state: 'loading', text: '' }
  assert.deepEqual(seen, [loading, loading, { state: 'unknown', text: '' }, loading, { state: 'ready', text: 'new' }, loading])
})

test('another account came while a card was open: the click does not count, the price is asked again', async () => {
  let account = 1, asked = 0
  const price = createCardPrice(async () => { asked++; return '¥0.09' }, () => {}, () => account)
  await price.load()
  assert.equal(price.current(), true)
  account = 2
  assert.equal(price.current(), false)
  await settle()
  assert.equal(asked, 2)
  assert.equal(price.current(), true)
})

test('the chat gives both cards their price and asks again on Try again', () => {
  const chat = read('components/ChatInterface.vue')
  assert.equal(chat.split(':price="ocrPrice" @retry-price="cardPrice.load"').length - 1, 2)
  assert.match(chat, /createCardPrice\(\(\) => priceLines\(\['ocr'\]\)/)
  assert.match(chat, /createCardPrice\([^\n]*getCloudAccountGeneration\)/)
  assert.equal(chat.split('cardPrice.current()').length - 1, 2, 'both cards check the account on a click')
  assert.doesNotMatch(chat, /tool_started/, 'the price of a tool is asked by the backend, before the call')
})

test('the words the backend asks with are the words of the app', async () => {
  const file = new URL('../../../backend/src/main/resources/i18n/price-notice.json', import.meta.url)
  assert.ok(existsSync(file))
  const backend = JSON.parse(readFileSync(file, 'utf8'))
  const locales = readdirSync(new URL('../../src/locales/', import.meta.url)).filter((name) => /^[a-z]{2}-[A-Z]{2}$/.test(name))
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    const app = (await import(`../../src/locales/${locale}/prices.js`)).default
    for (const [key, texts] of Object.entries(backend)) if (key in app) assert.equal(texts[locale], app[key], `${locale} ${key}`)
    for (const key of ['listTitle', 'unavailable', 'go', 'retry', 'notNow']) assert.ok(key in backend && app[key], `${locale} ${key}`)
  }
})
