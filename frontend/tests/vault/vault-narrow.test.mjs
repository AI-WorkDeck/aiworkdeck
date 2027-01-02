// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 知识库开在窄列里（并排几条对话、分屏）时，清单让位，正文不被挤成一条。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const sfc = readFileSync(new URL('../../src/components/vault/VaultWorkspace.vue', import.meta.url), 'utf8')
const limit = (name) => Number(sfc.match(new RegExp(`const ${name} = (\\d+)`))[1])
const SIDE = Number(sfc.match(/\.vault-side \{ width: (\d+)px/)[1])
const ASIDE = Number(sfc.match(/\.vault-aside \{ width: (\d+)px/)[1])

test('每一档都给正文留出至少 320 像素', () => {
  assert.ok(limit('STACK_BELOW') - SIDE - ASIDE >= 320, '三列并排的最窄处')
  assert.ok(limit('LIST_BELOW') - SIDE >= 320, '清单常驻的最窄处')
})

test('还没量到宽度时不收清单；选了笔记就把清单收回去', () => {
  const script = sfc.slice(sfc.indexOf('<script>') + 8, sfc.lastIndexOf('</script>'))
  const narrow = script.match(/narrow\(\) \{\s*return ([^\n]+)/)[1]
  const isNarrow = new Function('LIST_BELOW', `return ${narrow}`)
  assert.equal(isNarrow.call({ width: 0 }, 600), false)
  assert.equal(isNarrow.call({ width: 400 }, 600), true)
  assert.equal(isNarrow.call({ width: 600 }, 600), false)
  assert.match(script, /showNote\(path\) \{\s*this\.listOpen = false/)
  assert.match(script, /_sizeObserver\.disconnect\(\)/)
})
