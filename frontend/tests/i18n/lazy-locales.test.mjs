// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2141: zh-CN / en-US are bundled, the other locales load on first use. Live switching waits for the chunk,
// the last request wins a race, a failed load keeps the current language, and startup waits (capped) for the saved one.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'

const delay = (ms, v) => new Promise(r => setTimeout(() => r(v), ms))
const calls = []
let frFails = true
globalThis.__AWD_LOCALE_GLOB__ = {
  '../locales/zh-CN/common.js': { default: { hi: '你好' } },
  '../locales/en-US/common.js': { default: { hi: 'Hello' } },
}
globalThis.__AWD_LOCALE_LAZY__ = {
  '../locales/fr-FR/common.js': () => { calls.push('fr'); return frFails ? Promise.reject(new Error('offline')) : delay(20, { default: { hi: 'Bonjour' } }) },
  '../locales/ja-JP/common.js': () => { calls.push('ja'); return delay(80, { default: { hi: 'こんにちは' } }) },
  '../locales/de-DE/common.js': () => { calls.push('de'); return delay(10, { default: { hi: 'Hallo' } }) },
  '../locales/de-DE/extra.js': () => delay(5, { default: { bye: 'Tschüss' } }),
  '../locales/ko-KR/common.js': () => new Promise(() => {}),
}
const { i18n, t, applyI18nLocale, ensureLocaleMessages, initialLocaleReady } = await import('../../src/i18n/index.js')
const current = () => (typeof i18n.global.locale === 'object' ? i18n.global.locale.value : i18n.global.locale)

test('a lazy locale is switched to only once its chunk is in; all its namespaces load together', async () => {
  applyI18nLocale('en-US')
  assert.equal(t('common.hi'), 'Hello')
  applyI18nLocale('de-DE')
  assert.equal(current(), 'en-US', 'no switch before the messages exist (would flash the fallback)')
  await ensureLocaleMessages('de-DE')
  await delay(0)
  assert.equal(current(), 'de-DE')
  assert.equal(t('common.hi'), 'Hallo')
  assert.equal(t('extra.bye'), 'Tschüss')
  applyI18nLocale('en-US'); applyI18nLocale('de-DE')
  assert.equal(current(), 'de-DE', 'an already loaded locale switches at once')
  assert.equal(calls.filter(c => c === 'de').length, 1, 'loaded once')
})

test('the last requested language wins when an earlier chunk arrives later', async () => {
  applyI18nLocale('ja-JP') // 80 ms
  applyI18nLocale('en-US') // eager: immediate
  await delay(150)
  assert.equal(current(), 'en-US')
})

test('a failed chunk keeps the current language, and a later attempt retries', async () => {
  applyI18nLocale('en-US')
  applyI18nLocale('fr-FR')
  await delay(30)
  assert.equal(current(), 'en-US')
  frFails = false
  applyI18nLocale('fr-FR')
  await delay(60)
  assert.equal(current(), 'fr-FR')
  assert.equal(t('common.hi'), 'Bonjour')
})

test('startup readiness never rejects and is capped for a hanging chunk', async () => {
  i18n.global.locale = 'ko-KR'
  const t0 = Date.now()
  await initialLocaleReady(50)
  assert.ok(Date.now() - t0 < 1000)
})

test('the build splits one chunk per lazy locale and the first mount waits for the saved one', () => {
  const vite = fs.readFileSync(new URL('../../vite.config.js', import.meta.url), 'utf8')
  assert.match(vite, /manualChunks\(id\)[\s\S]*\/src\\\/locales\\\/\(\[a-z\]\{2\}-\[A-Z\]\{2\}\)/)
  assert.match(vite, /return `locale-\$\{m\[1\]\}`/)
  const main = fs.readFileSync(new URL('../../src/main.js', import.meta.url), 'utf8')
  assert.match(main, /const localeReady = initialLocaleReady\(\);\n\tapp\.mount = \(\.\.\.args\) => \{ localeReady\.then\(\(\) => mountNow\(\.\.\.args\)\); \};/)
  const index = fs.readFileSync(new URL('../../src/i18n/index.js', import.meta.url), 'utf8')
  assert.match(index, /import\.meta\.glob\(\['\.\.\/locales\/zh-CN\/\*\.js', '\.\.\/locales\/en-US\/\*\.js'\], \{ eager: true \}\)/)
})
