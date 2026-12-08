// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2044: business-plugin bundles must be rebuilt whenever their frontend source changes.
import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { BUSINESS_PLUGINS, REPO, checkBundle, collectInputs } from '../../scripts/business-plugin-stamp.mjs'

for (const id of BUSINESS_PLUGINS) {
  test(`${id}: committed web bundle matches its sources`, () => {
    assert.deepEqual(checkBundle(id), [])
  })
}

test('calendar bundle sends expectedUpdatedAt when saving a task (#1972 conflict guard)', () => {
  assert.match(readFileSync(resolve(REPO, 'frontend/src/components/calendar/TaskDialog.vue'), 'utf8'), /expectedUpdatedAt/)
  const dir = resolve(REPO, 'official-plugins/calendar/web/assets')
  const js = readdirSync(dir).filter(f => f.endsWith('.js')).map(f => readFileSync(resolve(dir, f), 'utf8')).join('\n')
  assert.match(js, /expectedUpdatedAt/)
})

test('the stamp refuses node_modules that differ from package-lock.json (incl. a symlinked checkout)', () => {
  const lock = JSON.parse(readFileSync(resolve(REPO, 'frontend/package-lock.json'), 'utf8')).packages
  const dir = mkdtempSync(join(tmpdir(), 'awd-stamp-'))
  try {
    const pkg = join(dir, 'other-checkout/frontend/node_modules/vue-i18n')
    mkdirSync(join(pkg, 'dist'), { recursive: true })
    writeFileSync(join(pkg, 'dist/vue-i18n.js'), '')
    writeFileSync(join(pkg, 'package.json'), JSON.stringify({ version: lock['node_modules/vue-i18n'].version }))
    assert.deepEqual(collectInputs([join(pkg, 'dist/vue-i18n.js')]).deps, { 'node_modules/vue-i18n': lock['node_modules/vue-i18n'].version })
    writeFileSync(join(pkg, 'package.json'), JSON.stringify({ version: '0.0.1-drift' }))
    assert.throws(() => collectInputs([join(pkg, 'dist/vue-i18n.js')]), /0\.0\.1-drift installed.*npm ci/)
  } finally { rmSync(dir, { recursive: true, force: true }) }
})
