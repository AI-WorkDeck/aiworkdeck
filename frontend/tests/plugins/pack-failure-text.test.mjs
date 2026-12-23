// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2137 (Q row 6, send-back type 5): a failed resource-pack install showed the backend's
// exception text ("Component download failed: litviz (Connection refused)"), English outside zh,
// on the Components block, the Charts pack bar, the plugin detail page and optional-component cards.
// Failures now carry PackStatus.errorCode and the workbench words it. This keeps both sides in step.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { PACK_FAILURE_KEYS, packFailureText } from '../../src/utils/packFailureText.js'

const root = new URL('../../', import.meta.url)
const read = (rel) => readFileSync(new URL(rel, root), 'utf8')
const LOCALES = readdirSync(new URL('src/locales/', root)).filter((d) => d.includes('-'))
// Codes that intentionally use the generic text (configuration / internal errors the user can't act on).
const GENERIC = new Set(['no_source', 'internal', 'other'])

test('every backend PackFailure code is worded or deliberately generic', () => {
  const src = read('../backend/src/main/java/com/checkba/service/pack/PackFailure.java')
  const codes = [...src.matchAll(/public static final String [A-Z_]+ = "([a-z_]+)";/g)].map((m) => m[1])
  assert.ok(codes.includes('network') && codes.includes('interrupted'), 'parser lost the backend codes')
  for (const c of codes) assert.ok(PACK_FAILURE_KEYS[c] || GENERIC.has(c), `backend code ${c} has no workbench wording`)
})

test('every pack failure key exists in all 20 locales', async () => {
  assert.equal(LOCALES.length, 20)
  const keys = [...new Set(Object.values(PACK_FAILURE_KEYS)), 'errors.packFailOther']
  for (const locale of LOCALES) {
    const errors = (await import(`../../src/locales/${locale}/errors.js`)).default
    for (const key of keys) {
      const v = errors[key.slice('errors.'.length)]
      assert.ok(typeof v === 'string' && v.trim(), `${locale} is missing ${key}`)
    }
  }
})

test('ja-JP, ar-SA and hi-IN word every failure without Latin text apart from the product name', async () => {
  for (const locale of ['ja-JP', 'ar-SA', 'hi-IN']) {
    const errors = (await import(`../../src/locales/${locale}/errors.js`)).default
    const t = (key) => errors[key.slice('errors.'.length)]
    for (const code of [...Object.keys(PACK_FAILURE_KEYS), 'other', undefined]) {
      const text = packFailureText(t, { errorCode: code, error: 'Component download failed: litviz (Connection refused)' })
      assert.doesNotMatch(text.replace(/\[\[brand\]\]/g, ''), /[A-Za-z]/, `${locale} ${code}: ${text}`)
    }
  }
})

test('the four pack surfaces word failures by code, never the raw error', () => {
  const surfaces = {
    'src/components/admin/PluginPacksPanel.vue': /pack\.error/,
    'src/components/LitigationVisualPanel.vue': /s\.error\s*\|\|/,
    'src/components/MarketDetailPane.vue': /packStatusInfo\.error/,
    'src/composables/useOptionalComponents.js': /item\.error = st\.error \|\| st\.state/,
  }
  for (const [file, raw] of Object.entries(surfaces)) {
    const src = read(file)
    assert.match(src, /packFailureText\(/, `${file} must use packFailureText`)
    assert.doesNotMatch(src, raw, `${file} still shows the raw backend error`)
  }
})

// Found on the Neo while running Q rows: the Marketplace sidebar labelled the Charts skill
// "Downloading" on a fresh install although nothing was downloading (pack not_installed).
// The label must follow the real pack state from /api/skills/list (packState), not just packReady.
test('Marketplace sidebar says Downloading only while the pack really downloads', () => {
  const src = read('src/components/MarketSidebarPanel.vue')
  const pending = src.match(/const packPending = ([^\n]+)/)
  assert.ok(pending, 'packPending definition not found')
  assert.match(pending[1], /packState/, 'packPending must check the real packState')
  assert.match(src, /packFailed \? this\.\$t\('errors\.packFailShort'\)/, 'failed pack needs its own label')
  const view = read('../backend/src/main/java/com/checkba/controller/ai/SkillController.java')
  assert.match(view, /setPackState\(nativePackService\.status\(packId\)\.getState\(\)\)/)
})
