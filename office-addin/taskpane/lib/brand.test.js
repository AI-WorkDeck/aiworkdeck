// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The consent notice names the AI provider of our own site only in our own build.
import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const PROVIDER = /Alibaba|Bailian|阿里|百[炼鍊煉]|OpenRouter/

/** The brand is fixed when the module loads, so each brand gets its own process. */
function notices(brandDir) {
  const script = `
    import { brandDictionary, BRAND_LOCALES, brandNameIn } from './brand.js'
    const out = {}
    for (const code of BRAND_LOCALES) {
      const mod = await import('../locales/' + code + '.js')
      out[code] = { name: brandNameIn(code), text: brandDictionary(code, mod.default || mod.ZH || mod.EN).consentNoticeBody }
    }
    console.log(JSON.stringify(out))`
  const env = { ...process.env }
  delete env.AWD_BRAND_DIR
  if (brandDir) env.AWD_BRAND_DIR = fileURLToPath(new URL(brandDir, import.meta.url))
  return Object.entries(JSON.parse(execFileSync(process.execPath, ['--input-type=module', '-e', script], { cwd: fileURLToPath(new URL('.', import.meta.url)), env, encoding: 'utf8' })))
}

test('another brand names no AI provider of ours in the consent notice', () => {
  const all = notices('../../../brand/fixtures/acme')
  assert.ok(all.length > 0)
  for (const [code, { name, text }] of all) {
    assert.ok(text.includes(name), code)
    assert.doesNotMatch(text, PROVIDER, code)
  }
})

test('our own build still says which provider it uses', () => {
  const all = notices()
  assert.equal(all.length, 20)
  for (const [code, { text }] of all) assert.match(text, PROVIDER, code)
})
