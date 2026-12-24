// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// What the app says about plans, prices and top-up comes from pricing.json; a brand without it sells nothing.
import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { cpSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { offeredComponents } from '../../src/composables/useOptionalComponents.js'

const FRONTEND = fileURLToPath(new URL('../../', import.meta.url))
const LOCALES = readdirSync(`${FRONTEND}src/locales`).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))

/** What offers.js returns in a build of this brand: every site in every language, as shown on screen. */
function shown(brand) {
  const script = `import { createRequire } from 'node:module'
    import * as o from './src/utils/offers.js'
    import { panelBrand, UPSTREAM_NOTICE } from './src/config/brand.js'
    const { createI18n } = createRequire(process.cwd() + '/')('vue-i18n/dist/vue-i18n.prod.cjs')
    const plans = { cn: {}, intl: {} }, panel = {}
    for (const l of ${JSON.stringify(LOCALES)}) {
      const message = Object.fromEntries(await Promise.all(['admin', 'onboarding'].map(async (f) => [f, (await import('./src/locales/' + l + '/' + f + '.js')).default])))
      const { t } = createI18n({ legacy: false, locale: l, messages: { [l]: message } }).global
      for (const site of ['cn', 'intl']) { plans[site][l] = o.planOf(site, t, l); if (l === 'en-US') panel[site] = panelBrand(l, site).offers }
    }
    const of = (site) => ({ topUp: o.topUpAmounts(site), canTopUp: o.canTopUp(site), clipboard: o.canUnlock(site, 'feature:clipboard.unlimited'), stage: o.canUnlock(site, 'feature:stage.unlimited'),
      plans: plans[site], panel: panel[site], prices: o.planPrices(site), notice: UPSTREAM_NOTICE })
    console.log(JSON.stringify({ cn: of('cn'), intl: of('intl') }))`
  const env = { ...process.env, AWD_BRAND_DIR: resolve(FRONTEND, '../brand', brand) }
  return JSON.parse(execFileSync(process.execPath, ['--input-type=module', '-e', script], { cwd: FRONTEND, env, stdio: ['ignore', 'pipe', 'ignore'] }))
}

test('our own brand: prices, amounts and texts as they were', () => {
  const { cn, intl } = shown('aiworkdeck')
  assert.equal(cn.notice, '', 'our own legal texts, no line about an original project')
  assert.deepEqual(cn.topUp, [5000, 10000, 30000])
  assert.deepEqual(intl.topUp, [1000, 2000, 5000])
  assert.ok(cn.clipboard && cn.stage && intl.clipboard && intl.stage)
  assert.equal(cn.panel, undefined, 'the clipboard panel keeps its own texts')
  const zh = cn.plans['zh-CN'], en = cn.plans['en-US']
  assert.equal(zh.name, '个人 Pro')
  assert.equal(zh.button, '个人 Pro ¥9.9')
  assert.equal(zh.banner, '注册即享免费体验额度 · 个人 Pro 前 3 个月特惠 ¥9.9/月')
  assert.equal(zh.introNote, '体验价前 3 个月仅 ¥9.9/30 天（原价 ¥149），单次开通不自动扣款；第 4 个周期起按 ¥149/30 天。')
  assert.equal(en.credits, '· 745 AI Credits per 30-day cycle (weekly cap 200 Credits)')
  assert.equal(cn.plans['ko-KR'].title, '개인 Pro 구독')
  for (const plan of Object.values(cn.plans)) for (const [k, text] of Object.entries(plan)) assert.doesNotMatch(text, /[{}]|undefined|NaN/, k)
})

test('Acme: its own plan, prices and amounts, and nothing of ours', () => {
  const { cn, intl } = shown('fixtures/acme')
  const pricing = JSON.parse(readFileSync(`${FRONTEND}../brand/fixtures/acme/pricing.json`, 'utf8'))
  assert.deepEqual(cn.topUp, pricing.cn.topUp.amounts)
  assert.equal(cn.stage, false)
  assert.equal(cn.plans['zh-CN'].name, pricing.cn.pro.name.zh)
  assert.equal(cn.plans['tr-TR'].name, pricing.cn.pro.name.en)
  assert.equal(cn.plans['en-US'].button, `${pricing.cn.pro.name.en} ¥${pricing.cn.pro.intro / 100}`)
  assert.equal(intl.plans['en-US'].banner, '', 'no introductory price, no line about it')
  assert.ok(intl.plans['en-US'].offer.includes(`$${pricing.intl.pro.monthly / 100}`))
  assert.deepEqual(cn.panel, { plan: pricing.cn.pro.name.en, topUp: true, unlock: true })
  assert.match(cn.notice, /^Based on AI WorkDeck\. Copyright 2026 /)
  for (const site of [cn, intl]) for (const plan of Object.values(site.plans)) for (const [k, text] of Object.entries(plan)) assert.doesNotMatch(text, /Personal Pro|[个個]人 ?Pro|[^\d]9\.9|149|745|[{}]|undefined|NaN/, `${k}: ${text}`)
})

test('a brand without pricing.json sells nothing', () => {
  for (const site of Object.values(shown('fixtures/onesite'))) {
    const { notice, ...rest } = site
    assert.match(notice, /^Based on AI WorkDeck\./)
    assert.deepEqual({ ...rest, plans: Object.values(site.plans).filter(Boolean) },
      { topUp: [], canTopUp: false, clipboard: false, stage: false, plans: [], panel: { plan: '', topUp: false, unlock: false }, prices: null })
  }
})

test('a plan of a brand without these limits does not promise to lift them', () => {
  const dir = mkdtempSync(join(tmpdir(), 'awd-offers-'))
  try {
    cpSync(`${FRONTEND}../brand/fixtures/acme`, dir, { recursive: true })
    const file = join(dir, 'pricing.json'), pricing = JSON.parse(readFileSync(file, 'utf8'))
    delete pricing.cn.unlocks
    writeFileSync(file, JSON.stringify(pricing))
    const { cn, intl } = shown(dir)
    assert.equal(cn.plans['en-US'].unlocks + cn.plans['en-US'].subtitle, '')
    assert.doesNotMatch(cn.plans['en-US'].inactiveOffer, /unlimited/)
    assert.match(intl.plans['en-US'].unlocks, /unlimited/i)
  } finally { rmSync(dir, { recursive: true, force: true }) }
})

test('our own limits stay when the prices do not reach the app', () => {
  const source = readFileSync(`${FRONTEND}src/utils/offers.js`, 'utf8')
  const rule = source.match(/export const canUnlock = (.*)/)[1]
  const canUnlock = (isDefault, unlocks) => new Function('IS_DEFAULT_BRAND', 'offers', `return ${rule}`)(isDefault, () => ({ unlocks }))('cn', 'feature:stage.unlimited')
  assert.equal(canUnlock(true, undefined), true)
  assert.equal(canUnlock(true, {}), true)
  assert.equal(canUnlock(false, undefined), false)
  assert.equal(canUnlock(false, { 'stage.unlimited': 450 }), true)
})

test('no price or plan of ours stands in the code or the texts', () => {
  const files = execFileSync('git', ['ls-files', 'src'], { cwd: FRONTEND, encoding: 'utf8' }).split('\n').filter((f) => /\.(vue|js)$/.test(f))
  const found = files.flatMap((f) => readFileSync(FRONTEND + f, 'utf8').split('\n').filter((line) => !/^\s*(\/\/|\*|\/\*)/.test(line) && /¥ ?(9\.9|149|99\.99)|\$9\.90|\b745 /.test(line)).map((line) => `${f}: ${line.trim()}`))
  assert.deepEqual(found, [])
})

test('components are offered only when the server has them', async () => {
  const items = [{ packId: 'a', installed: true }, { packId: 'b', installed: false }, { packId: 'c', installed: false }]
  const asked = []
  const packInfo = async (id) => { asked.push(id); if (id === 'b') throw new Error('404'); return { totalSize: 5 } }
  assert.deepEqual(await offeredComponents(items, { hasPacks: false, packInfo }), [])
  assert.deepEqual(asked, [])
  assert.deepEqual((await offeredComponents(items, { hasPacks: true, packInfo })).map((i) => i.packId), ['a', 'c'])
  assert.deepEqual(asked, ['b', 'c'])
})
