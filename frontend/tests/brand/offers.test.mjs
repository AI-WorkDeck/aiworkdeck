// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Which plan and top-up amounts the app offers comes from pricing.json; a brand without it sells nothing. The prices are the website's.
import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { readFileSync, readdirSync } from 'node:fs'
import { resolve } from 'node:path'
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
      const message = Object.fromEntries(await Promise.all(['admin', 'prices'].map(async (f) => [f, (await import('./src/locales/' + l + '/' + f + '.js')).default])))
      const { t } = createI18n({ legacy: false, locale: l, messages: { [l]: message } }).global
      for (const site of ['cn', 'intl']) { plans[site][l] = o.planOf(site, t, l); if (l === 'en-US') panel[site] = panelBrand(l, site).offers }
    }
    const of = (site) => ({ topUp: o.topUpAmounts(site), canTopUp: o.canTopUp(site), sellsPlan: o.sellsPlan(site),
      plans: plans[site], panel: panel[site], notice: UPSTREAM_NOTICE })
    console.log(JSON.stringify({ cn: of('cn'), intl: of('intl') }))`
  const env = { ...process.env, AWD_BRAND_DIR: resolve(FRONTEND, '../brand', brand) }
  return JSON.parse(execFileSync(process.execPath, ['--input-type=module', '-e', script], { cwd: FRONTEND, env, stdio: ['ignore', 'pipe', 'ignore'] }))
}

test('our own brand: amounts and texts as they were', () => {
  const { cn, intl } = shown('aiworkdeck')
  assert.equal(cn.notice, '', 'our own legal texts, no line about an original project')
  assert.deepEqual(cn.topUp, [1000, 5000, 10000, 30000])
  assert.deepEqual(intl.topUp, [1000, 2000, 5000])
  assert.ok(cn.sellsPlan && intl.sellsPlan)
  assert.equal(cn.panel, undefined, 'the panels keep their own texts')
  const zh = cn.plans['zh-CN']
  assert.equal(zh.name, '个人 Pro')
  assert.equal(zh.cta, '看看个人 Pro')
  assert.equal(cn.plans['en-US'].cta, 'See Personal Pro')
  assert.equal(cn.plans['ko-KR'].title, '개인 Pro 구독')
  for (const plan of Object.values(cn.plans)) for (const [k, text] of Object.entries(plan)) assert.doesNotMatch(text, /[{}]|undefined|NaN/, k)
})

test('Acme: its own plan and amounts, and nothing of ours', () => {
  const { cn, intl } = shown('fixtures/acme')
  const pricing = JSON.parse(readFileSync(`${FRONTEND}../brand/fixtures/acme/pricing.json`, 'utf8'))
  assert.deepEqual(cn.topUp, pricing.cn.topUp.amounts)
  assert.equal(cn.plans['zh-CN'].name, pricing.cn.pro.name.zh)
  assert.equal(cn.plans['tr-TR'].name, pricing.cn.pro.name.en)
  assert.equal(cn.plans['en-US'].cta, pricing.cn.pro.name.en)
  assert.deepEqual(cn.panel, { topUp: true })
  assert.match(cn.notice, /^Based on AI WorkDeck\. Copyright 2026 /)
  for (const site of [cn, intl]) for (const plan of Object.values(site.plans)) for (const [k, text] of Object.entries(plan)) assert.doesNotMatch(text, /Personal Pro|[个個]人 ?Pro|[{}]|undefined|NaN/, `${k}: ${text}`)
})

test('a brand without pricing.json sells nothing', () => {
  for (const site of Object.values(shown('fixtures/onesite'))) {
    const { notice, ...rest } = site
    assert.match(notice, /^Based on AI WorkDeck\./)
    assert.deepEqual({ ...rest, plans: Object.values(site.plans).filter(Boolean) },
      { topUp: [], canTopUp: false, sellsPlan: false, plans: [], panel: { topUp: false } })
  }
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
