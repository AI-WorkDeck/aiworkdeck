// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A brand with features.darkMode false stays light, also on a dark system and with an old saved choice.
import test from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const REPO = fileURLToPath(new URL('../../../', import.meta.url))
const run = (brand, stored) => {
  const code = `
    globalThis.uni = { getStorageSync: (k) => (k === 'awd_theme' ? '${stored}' : ''), setStorageSync() {}, $emit() {} }
    const attrs = {}
    globalThis.document = { documentElement: { setAttribute: (k, v) => { attrs[k] = v }, style: { setProperty() {}, removeProperty() {} } } }
    globalThis.window = { matchMedia: () => ({ matches: true, addEventListener() {} }) }
    const { initAppTheme, getThemeMode, getResolvedTheme } = await import('./frontend/src/utils/appTheme.js')
    initAppTheme()
    console.log(JSON.stringify([getThemeMode(), getResolvedTheme(), attrs['data-theme']]))`
  const out = spawnSync(process.execPath, ['--input-type=module', '-e', code], { cwd: REPO, encoding: 'utf8', env: { ...process.env, AWD_BRAND_DIR: brand ? REPO + brand : '' } })
  assert.equal(out.status, 0, out.stderr)
  return JSON.parse(out.stdout)
}

test('light only: a saved dark or follow-system choice has no effect', () => {
  assert.deepEqual(run('brand/fixtures/onesite', 'system'), ['light', 'light', 'light'])
  assert.deepEqual(run('brand/fixtures/onesite', 'dark'), ['light', 'light', 'light'])
})

test('a brand with dark colours follows the choice', () => {
  assert.deepEqual(run('', 'dark'), ['dark', 'dark', 'dark'])
  assert.deepEqual(run('brand/fixtures/acme', 'system'), ['system', 'dark', 'dark'])
})
