// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// D5: signed out, the model list is empty. The user must get a way forward (Sign in),
// not a pointer to "AI provider settings" / "paste your account key", which no longer exist.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'

const read = (rel) => fs.readFileSync(new URL(rel, import.meta.url), 'utf8')
const dropdown = read('../../src/components/ModelSelectorDropdown.vue')

test('the empty model list offers Sign in through the account gate', () => {
  const empty = dropdown.slice(dropdown.indexOf('v-if="!groups.length" class="model-empty"'), dropdown.indexOf('class="model-footnote"'))
  assert.match(empty, /'chat\.noModels'/)   // signed out: still the Sign in text (D38 picks it via emptyState)
  assert.match(empty, /@tap\.stop="signIn"/)
  assert.match(empty, /\$t\('welcome\.signIn'\)/)
  assert.match(dropdown, /signIn\(\) \{\s*return requireAccount\(\{ reason: 'ai' \}\)/)
})

test('no locale sends the user to provider settings or an API key from the empty model list', () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  for (const locale of fs.readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))) {
    const src = fs.readFileSync(new URL(locale + '/chat.js', dir), 'utf8').replace(/^\s*export\s+default\s*/m, 'return ')
    const text = new Function(src)().noModels
    assert.ok(text && /\[\[brand[\]:]/.test(text), `${locale}: noModels should name the product account: ${text}`)
    assert.doesNotMatch(text, /provider|供应商|供應商|API Key|Anbieter|fournisseur|proveedor/i, `${locale}: ${text}`)
  }
})

test('backend "not connected" messages point at Sign in, not a removed settings page', () => {
  for (const rel of ['../../../backend/src/main/java/com/checkba/service/ai/PlatformAiChannel.java',
    '../../../backend/src/main/java/com/checkba/service/account/AccountService.java']) {
    const java = read(rel)
    assert.doesNotMatch(java, /paste your account key|Account & Usage|粘贴账户 Key/, rel)
  }
})

// D38 (lane D D23 pass, 11-29): signed in, the menu said "No models yet. Sign in…" while the list was loading
// (intl first catalogue fetch ~11 s) or after a failed load, and the Welcome list never reloaded on sign-in.
import { modelsSignedOut } from '../../src/utils/modelsEmptyState.js'

test('D38: only an account failure means "sign in"; loading and other failures say so, with Retry', () => {
  assert.equal(modelsSignedOut({ accountRequired: true }), true)
  assert.equal(modelsSignedOut({ code: 4011 }), true)
  assert.equal(modelsSignedOut({ statusCode: 401 }), true)
  assert.equal(modelsSignedOut(new Error('Failed to fetch')), false)
  assert.equal(modelsSignedOut({ code: 1, kind: 'NETWORK' }), false)
  assert.equal(modelsSignedOut(null), false)
  const empty = dropdown.slice(dropdown.indexOf('v-if="!groups.length" class="model-empty"'), dropdown.indexOf('class="model-footnote"'))
  assert.match(empty, /emptyState === 'failed' \? failedText\(\) : \$t\(emptyState === 'loading' \? 'chat\.modelsLoading' : 'chat\.noModels'\)/)
  assert.match(dropdown, /failedText\(\) \{ return unreachableText\(this\.\$t\('chat\.modelsLoadFailed'\)\) \}/)
  assert.match(empty, /v-if="emptyState === 'signin'"[^>]*@tap\.stop="signIn"/)
  assert.match(empty, /v-else-if="emptyState === 'failed'"[^>]*\$emit\('retry'\)/)
})

test('D38: the Welcome list reloads on sign-in/out and both menus pass their state', () => {
  const welcome = read('../../src/components/welcome/WelcomePane.vue')
  assert.match(welcome, /uni\.\$on\(ACCOUNT_CHANGED_EVENT, this\._onAccountChanged\)/)
  assert.match(welcome, /uni\.\$off\(ACCOUNT_CHANGED_EVENT, this\._onAccountChanged\)/)
  assert.match(welcome, /this\.modelsState = modelsSignedOut\(error\) \? 'signin' : 'failed'/)
  assert.match(welcome, /:empty-state="modelsState"[^>]*@retry="loadModels\(false\)"/)
  const chat = read('../../src/components/ChatInterface.vue')
  // 模型列表在右上角「⋯」菜单里（dev-board#2460）：一处传入，菜单转给共享下拉
  const menuUse = chat.slice(chat.indexOf('<ChatMoreMenu '), chat.indexOf('/>', chat.indexOf('<ChatMoreMenu ')))
  for (const attr of [':models-state="modelsState"', '@select-model="selectModel"', '@retry-models="refreshChangedAiState"']) assert.ok(menuUse.includes(attr), attr)
  assert.match(read('../../src/components/chat/ChatMoreMenu.vue'), /:empty-state="modelsState"[\s\S]{0,200}@retry="\$emit\('retry-models'\)"/)
  assert.match(chat, /modelsState\.value = modelsSignedOut\(e\) \? 'signin' : 'failed'/)
})

test('D38: every locale has the loading and load-failed texts, and neither asks to sign in', () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  for (const locale of fs.readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))) {
    const src = fs.readFileSync(new URL(locale + '/chat.js', dir), 'utf8').replace(/^\s*export\s+default\s*/m, 'return ')
    const t = new Function(src)()
    assert.ok(t.modelsLoading && t.modelsLoadFailed, locale)
    assert.doesNotMatch(t.modelsLoading + t.modelsLoadFailed, /AI WorkDeck|sign in|登录|登入/i, locale)
  }
})
