// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The snapshot reads the locale files through the plugin's hook; this builds one lazily loaded file with Vite itself.
import test from 'node:test'
import assert from 'node:assert/strict'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { build } from 'vite'
import brand from '../../../brand/tools/vite-plugin-brand.mjs'

const src = fileURLToPath(new URL('../../src/', import.meta.url))
const ENTRY = path.join(src, 'i18n/entry-for-test.js')

test('a lazily loaded language is a chunk of its own with the names filled in (review 14)', async () => {
  for (const [dir, name] of [['', "AI WorkDeck'i"], ['brand/fixtures/acme', "Acme Desk'i"]]) {
    const { output } = await build({
      configFile: false, logLevel: 'silent', root: src,
      plugins: [brand({ env: dir ? { AWD_BRAND_DIR: path.resolve(src, '../..', dir) } : {} }), {
        name: 'entry',
        resolveId: (id) => (id === ENTRY ? id : undefined),
        load: (id) => (id === ENTRY ? "export default import.meta.glob('../locales/tr-TR/account.js')" : undefined),
      }],
      build: { write: false, minify: false, rollupOptions: { input: ENTRY, preserveEntrySignatures: 'strict' } },
    })
    const chunk = output.find((o) => o.type === 'chunk' && o.isDynamicEntry)
    assert.ok(chunk, 'the language is its own chunk')
    assert.ok(chunk.code.includes(name), name)
    assert.doesNotMatch(chunk.code, /\[\[brand/)
  }
})
