// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// C45 (D2 audit 11-29): the client portal renders the desktop's client workspace, so a client on the web read
// 「您仍可使用 AI WorkDeck 的其他功能」 and 「不影响当前工作台账号与本地资料」, which are about the desktop workbench.
// In the portal those two desktop-only lines are not shown.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = (p) => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')

test('C45: the portal hides the desktop-only lines of the client workspace', () => {
  assert.match(read('pages/client-portal/client-portal.vue'), /<DdClientWorkspace portal \/>/)
  const ws = read('components/dd/DdClientWorkspace.vue')
  assert.match(ws, /<p v-if="!portal" class="join-subtitle">\{\{ \$t\('ddWorkflow\.client\.personalWorkspaceHint'\) \}\}<\/p>/)
  assert.match(ws, /<p v-if="!portal" class="step-desc">\{\{ \$t\('ddWorkflow\.client\.stepConnectDesc'\) \}\}<\/p>/)
  assert.match(ws, /portal: \{ type: Boolean, default: false \}/)
})

// C45 follow-up (CEO 11-29): with the desktop line hidden, step 1 had no description while steps 2–3 did. The portal
// shows its own step-1 line.
test('C45 follow-up: portal step 1 has its own description, in every locale', async () => {
  const ws = read('components/dd/DdClientWorkspace.vue')
  assert.match(ws, /<p v-else class="step-desc">\{\{ \$t\('ddWorkflow\.client\.stepConnectDescPortal'\) \}\}<\/p>/)
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  for (const l of locales) {
    const mod = (await import(new URL(l + '/ddWorkflow.js', dir))).default
    const v = mod.client && mod.client.stepConnectDescPortal
    assert.ok(typeof v === 'string' && v.length > 10, l)
    assert.doesNotMatch(v, /workbench|工作台|工作檯|local files|本地/i, l + ': no desktop wording')
  }
})
