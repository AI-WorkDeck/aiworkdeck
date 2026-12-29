// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// What a user reads: the messages the Vite plugin emits, shown by the production build of vue-i18n. There @ | { } in a
// name, an address or a sign-in text used to cut the message (review 13).
import test from 'node:test'
import assert from 'node:assert/strict'
import { cpSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import brandPlugin from '../../../brand/tools/vite-plugin-brand.mjs'
import { listTokens, loadBrand, resolveTokens, tokenValues } from '../../../brand/tools/lib/brand.mjs'

const { createI18n } = createRequire(import.meta.url)('vue-i18n/dist/vue-i18n.prod.cjs')
const LOCALES = fileURLToPath(new URL('../../src/locales', import.meta.url))
const BRANDS = fileURLToPath(new URL('../../../brand/', import.meta.url))
const NAMED = { n: 3, count: 3 }
const show = (message) => createI18n({ legacy: false, locale: 'x', messages: { x: { message } }, missingWarn: false }).global.t('message', NAMED)
const emitted = async (env, locale, file) => JSON.parse((await brandPlugin({ env })[0].load(join(LOCALES, locale, file).replaceAll('\\', '/'))).replace(/^export default /, ''))
const strings = (value, prefix = '') => Object.entries(value).flatMap(([k, v]) => (v && typeof v === 'object' ? strings(v, `${prefix}${k}.`) : [[prefix + k, v]]))

async function edited(change, run) {
  const dir = mkdtempSync(join(tmpdir(), 'awd-messages-'))
  try {
    cpSync(join(BRANDS, 'fixtures/acme'), dir, { recursive: true })
    for (const [name, edit] of Object.entries(change)) {
      const file = join(dir, `${name}.json`), data = JSON.parse(readFileSync(file, 'utf8'))
      edit(data); writeFileSync(file, JSON.stringify(data))
    }
    await run({ AWD_BRAND_DIR: dir })
  } finally { rmSync(dir, { recursive: true, force: true }) }
}

test('every text of every language shows its inserted values whole, in the default brand and in Acme', async () => {
  for (const dir of ['aiworkdeck', 'fixtures/acme']) {
    const env = { AWD_BRAND_DIR: join(BRANDS, dir) }, loaded = loadBrand({ env })
    let seen = 0
    for (const locale of loaded.brand.features.locales) {
      const values = tokenValues(loaded, locale)
      for (const file of readdirSync(join(LOCALES, locale)).filter((f) => f.endsWith('.js'))) {
        const source = strings((await import(`${LOCALES}/${locale}/${file}`)).default).filter(([, v]) => typeof v === 'string' && listTokens(v).length)
        if (!source.length) continue
        const out = Object.fromEntries(strings(await emitted(env, locale, file)))
        for (const [key, text] of source) {
          if (!loaded.isDefault && /^unlock\.crossBorderNoticeBody(Domestic)?$/.test(key)) continue // has a neutral text, see below
          seen++; assert.equal(show(out[key]), resolveTokens(show(text), values), `${dir} ${locale}/${file} ${key}`) }
      }
    }
    assert.ok(seen > 60 * loaded.brand.features.locales.length, String(seen))
  }
})

test('names, addresses and sign-in texts with @ | { } are shown as written', async () => {
  for (const text of ['Desk@Home', '南山 | 北海', 'A {n}', 'Desk @:Home', '100% {ok}']) {
    await edited({ brand: (b) => { b.name.locales = { ...b.name.locales, 'zh-CN': { full: text } } } }, async (env) => {
      const values = tokenValues(loadBrand({ env }), 'zh-CN')
      const [[key, source]] = strings((await import(`${LOCALES}/zh-CN/account.js`)).default).filter(([, v]) => typeof v === 'string' && v.includes('[[brand]]'))
      assert.equal(show(Object.fromEntries(strings(await emitted(env, 'zh-CN', 'account.js')))[key]), resolveTokens(show(source), values))
      assert.equal(show((await emitted(env, 'zh-CN', 'onboarding.js')).unlock.brand.brand), text)
    })
  }
  await edited({ copy: (c) => { c.copy.lead.en = 'Write to hello@example.test for help.'; c.copy.sources[0].en = 'Word | Pages' } }, async (env) => {
    const { brand } = (await emitted(env, 'en-US', 'onboarding.js')).unlock
    assert.equal(show(brand.lead), 'Write to hello@example.test for help.')
    assert.equal(show(Object.values(brand.sources)[0]), 'Word | Pages')
  })
})

test('the line under the sign-in form is the brand\'s own, in every language', async () => {
  const line = async (dir, locale) => show((await emitted({ AWD_BRAND_DIR: join(BRANDS, dir) }, locale, 'account.js')).footerTagline)
  const { valueStatement } = JSON.parse(readFileSync(join(BRANDS, 'fixtures/acme/copy.json'), 'utf8')).copy
  assert.equal(await line('fixtures/acme', 'zh-CN'), valueStatement.zh)
  for (const locale of ['en-US', 'tr-TR']) assert.equal(await line('fixtures/acme', locale), valueStatement.en)
  assert.equal(await line('aiworkdeck', 'zh-CN'), '让法律人聚焦专业判断')
})

test('the browser sign-in shows the tagline and the edition of the brand', async () => {
  const { tagline, edition } = JSON.parse(readFileSync(join(BRANDS, 'fixtures/acme/copy.json'), 'utf8')).copy
  for (const [locale, lang] of [['zh-CN', 'zh'], ['tr-TR', 'en']]) {
    const env = { AWD_BRAND_DIR: join(BRANDS, 'fixtures/acme') }
    assert.equal(show((await emitted(env, locale, 'account.js')).productSubtitle), tagline[lang])
    assert.equal(show((await emitted(env, locale, 'onboarding.js')).unlock.brand.edition), edition[lang])
  }
  assert.equal(show((await emitted({}, 'zh-CN', 'account.js')).productSubtitle), '一站式AI文档工作台')
})

test('another brand names no AI provider of ours in the consent notice, and no code of our partner program', async () => {
  const env = { AWD_BRAND_DIR: join(BRANDS, 'fixtures/acme') }, loaded = loadBrand({ env })
  for (const locale of loaded.brand.features.locales) {
    const { unlock } = await emitted(env, locale, 'onboarding.js'), admin = await emitted(env, locale, 'admin.js')
    const name = tokenValues(loaded, locale).brand
    for (const key of ['crossBorderNoticeBody', 'crossBorderNoticeBodyDomestic']) {
      assert.ok(show(unlock[key]).includes(name), `${locale} ${key}`)
      assert.doesNotMatch(show(unlock[key]), /Alibaba|Bailian|百炼|百煉|阿里|OpenRouter/, `${locale} ${key}`)
    }
    for (const key of ['walletRedeemTitle', 'walletRedeemPlaceholder', 'walletRedeemBtn']) assert.doesNotMatch(admin[key], /KW-|Circle|联盟|聯盟|\//, `${locale} ${key}`)
  }
  const { unlock } = await emitted({}, 'zh-CN', 'onboarding.js')
  assert.equal(show(unlock.crossBorderNoticeBodyDomestic), '国内站通过 AI WorkDeck 服务器接入阿里云百炼。使用可能离开中国内地的模型时，你的提问和用到的文件内容可能在中国内地以外处理，用于生成回答和计费。由哪家公司、在哪里处理，见模型名单。你可以在设置中撤回同意，撤回后这些模型停用，其他模型照常使用。')
  assert.equal((await emitted({}, 'zh-CN', 'admin.js')).walletRedeemPlaceholder, '输入兑换码或联盟所邀请码（如 KW-XXXX-2026）')
})

test('a panel gets its context only when the site in use is known (review 8)', async () => {
  const source = readFileSync(new URL('../../src/components/PluginPane.vue', import.meta.url), 'utf8')
  const method = source.match(/\n    (async )?onFrameLoad\(\) \{[\s\S]*?\n    \},/)[0].trim().replace(/,$/, '')
  let answer
  const site = { current: 'cn' }, loaded = new Promise((r) => { answer = r })
  const { onFrameLoad } = new Function('PROTOCOL', 'loadSiteLinks', `return {${method}}`)(1, () => loaded)
  const pane = () => { const sent = []; const frame = { contentWindow: { postMessage: (m) => sent.push(m.context.site) } }; return { sent, isWebPlugin: true, authorizationReady: true, $refs: { pluginFrame: frame }, buildContext: () => ({ site: site.current }) } }
  const open = pane(), closed = pane(), replaced = pane()
  const done = [open, closed, replaced].map((p) => onFrameLoad.call(p))
  closed.$refs.pluginFrame = null; replaced.$refs.pluginFrame = { contentWindow: {} }
  assert.deepEqual(open.sent, [])
  site.current = 'intl'; answer(); await Promise.all(done)
  assert.deepEqual([open.sent, closed.sent, replaced.sent], [['intl'], [], []])
})
