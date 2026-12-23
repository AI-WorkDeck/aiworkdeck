// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2139 (send-back type 5): Settings › Memory showed the backend's English reasons
// ("Please select a project", "Not connected to an AI WorkDeck account") in ja-JP and ar-SA,
// because the backend only words things in zh/en. Unavailable tabs now carry a code and the
// workbench words it. This test keeps the two sides in step: every reason the backend can put
// on an unavailable tab is a code, every code has a key, and every key exists in all 20 locales.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { REASON_KEYS, memoryReasonText } from '../../src/composables/memoryBrowserState.mjs'

const DOC = new URL('../../../backend/src/main/java/com/checkba/service/ai/memory/document/', import.meta.url)
const SOURCES = ['MemoryDocumentService.java', 'RemoteMemoryOrganizationGateway.java']
  .map((f) => readFileSync(new URL(f, DOC), 'utf8'))
const LOCALES = readdirSync(new URL('../../src/locales/', import.meta.url)).filter((d) => d.includes('-'))

/** Last argument of every call that builds an unavailable tab. */
function reasonArgs(src) {
  const out = []
  const re = /(?:MemorySpaceView\.unavailable|findOrg|unavailableSpaces)\(([^;]*)\);/g
  for (const m of src.matchAll(re)) {
    if (/\b(?:private|static)\b/.test(src.slice(src.lastIndexOf('\n', m.index), m.index))) continue // declaration
    // last argument, without the closing parens of this call and its enclosing result.add(...)
    out.push(m[1].slice(m[1].lastIndexOf(',') + 1).trim().replace(/\)+$/, ''))
  }
  return out
}

function backendCodes() {
  const codes = new Set()
  for (const src of SOURCES) {
    for (const arg of reasonArgs(src)) {
      if (arg === 'reason' || arg === 'unavailableCode(') continue // parameter / codes collected below
      const m = /^"([a-z0-9_]+)"$/.exec(arg)
      assert.ok(m, `unavailable tab reason must be a code the workbench words, not text: ${arg}`)
      codes.add(m[1])
    }
    const body = /String unavailableCode\(\) \{([\s\S]*?)\n {4}\}/.exec(src)
    if (body) for (const m of body[1].matchAll(/return "([a-z0-9_]+)"/g)) codes.add(m[1])
  }
  return codes
}

async function messages(locale, ns) {
  return (await import(`../../src/locales/${locale}/${ns}.js`)).default
}

test('every backend reason on an unavailable memory tab is a code with a workbench key', () => {
  const codes = backendCodes()
  for (const c of ['no_project', 'project_forbidden', 'team_unavailable', 'firm_unavailable',
    'not_connected', 'shared_unconfigured', 'not_bound', 'shared_unavailable']) {
    assert.ok(codes.has(c), `parser lost ${c}`)
  }
  for (const c of codes) assert.ok(REASON_KEYS[c], `no workbench key for backend reason code ${c}`)
})

test('every reason key exists in all 20 locales', async () => {
  assert.equal(LOCALES.length, 20)
  for (const locale of LOCALES) {
    for (const key of new Set(Object.values(REASON_KEYS))) {
      const [ns, name] = key.split('.')
      const value = (await messages(locale, ns))[name]
      assert.ok(typeof value === 'string' && value.trim(), `${locale} is missing ${key}`)
    }
  }
})

test('ja-JP, ar-SA and hi-IN word every reason without Latin text apart from the product name', async () => {
  for (const locale of ['ja-JP', 'ar-SA', 'hi-IN']) {
    const ns = { chat: await messages(locale, 'chat'), team: await messages(locale, 'team') }
    const t = (key) => { const [n, k] = key.split('.'); return ns[n][k] }
    for (const code of Object.keys(REASON_KEYS)) {
      const text = memoryReasonText(t, code, 'chat.memoryUnavailable')
      assert.doesNotMatch(text.replace(/\[\[brand\]\]/g, ''), /[A-Za-z]/, `${locale} ${code}: ${text}`)
    }
  }
})
