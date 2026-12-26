// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Unit, security-hygiene, and real Vue component tests for "Which AI to use" (dev-board#2863,
// INTERFACE.md §§1–4). Run with: cd frontend && node --test tests/account/own-ai-accounts.test.mjs

import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { JSDOM } from 'jsdom'
import { compileTemplate, parse as parseSfc } from 'vue/compiler-sfc'

// Initialize JSDOM before importing Vue so @vue/runtime-dom captures a live document.
const sharedDom = new JSDOM('<!doctype html><html><body><div id="app"></div></body></html>')
globalThis.window = sharedDom.window
globalThis.document = sharedDom.window.document
globalThis.SVGElement = sharedDom.window.SVGElement
globalThis.Element = sharedDom.window.Element
globalThis.Node = sharedDom.window.Node
const Vue = await import('vue')
import {
  OWN_AI_PROVIDERS,
  OWN_AI_ERROR_SPEC,
  OWN_AI_ERROR_KEYS,
  isLoopbackBaseUrl,
  normalizeBaseUrl,
  validateOwnAiDraft,
  buildOwnAiRows,
  removalReplacementTargets,
  redactOwnAiSecrets,
  parseOwnAiError,
  desktopCodeToErrorKey,
  backendReasonToErrorKey,
} from '../../src/utils/ownAiAccounts.js'
import { requiresAiAccount } from '../../src/utils/requireAccountCore.js'
import { toUserMessage, ERROR_KEYS } from '../../src/utils/userMessage.js'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const SRC = path.resolve(HERE, '../../src')
const readSrc = (rel) => fs.readFileSync(path.join(SRC, rel), 'utf8')

// ---- 1. Pure validation, URL rules, and row modeling ----

test('custom baseUrl accepts https and loopback http only, rejecting credentials/query/hash', () => {
  assert.equal(normalizeBaseUrl('https://api.example.com/v1/'), 'https://api.example.com/v1')
  assert.equal(normalizeBaseUrl('http://127.0.0.1:11434/'), 'http://127.0.0.1:11434')
  assert.equal(normalizeBaseUrl('http://localhost:11434'), 'http://localhost:11434')
  assert.equal(normalizeBaseUrl('http://[::1]:11434'), 'http://[::1]:11434')
  assert.equal(isLoopbackBaseUrl('http://127.0.0.1:11434'), true)
  assert.equal(isLoopbackBaseUrl('https://127.0.0.1:11434'), false)

  for (const bad of [
    '',
    'http://api.example.com/v1',
    'https://user:pass@api.example.com/v1',
    'https://api.example.com/v1?foo=1',
    'https://api.example.com/v1#frag',
    'ftp://api.example.com',
    'not a url',
  ]) {
    assert.equal(normalizeBaseUrl(bad), null, `expected rejected URL: ${bad}`)
  }
})

test('validateOwnAiDraft enforces key rules, allows blank key on loopback only, and never echoes key', () => {
  const fakeKey = 'sk-test-never-echo-9999999'
  assert.deepEqual(validateOwnAiDraft('deepseek', { apiKey: `  ${fakeKey}  ` }), { ok: true, apiKey: fakeKey })
  assert.deepEqual(validateOwnAiDraft('deepseek', { apiKey: '' }), { ok: false, errorKey: 'admin.ownAi.errKeyRequired' })

  const badKeyRes = validateOwnAiDraft('claude', { apiKey: `${fakeKey}\nsecond-line` })
  assert.equal(badKeyRes.ok, false)
  assert.equal(badKeyRes.errorKey, 'admin.ownAi.errInvalidKey')
  assert.ok(!JSON.stringify(badKeyRes).includes(fakeKey), 'validation error must never include the key')

  // Custom remote requires key + https + model
  assert.equal(validateOwnAiDraft('custom', { baseUrl: 'https://api.example.com/v1', apiKey: '', model: 'm1' }).ok, false)
  assert.equal(validateOwnAiDraft('custom', { baseUrl: 'https://api.example.com/v1', apiKey: fakeKey, model: '' }).errorKey, 'admin.ownAi.errModelRequired')
  assert.equal(validateOwnAiDraft('custom', { baseUrl: 'https://api.example.com/v1', apiKey: fakeKey, model: 'm1' }).ok, true)

  // Local loopback (Ollama) allows blank apiKey, still requires model name
  const localOk = validateOwnAiDraft('custom', { baseUrl: 'http://127.0.0.1:11434', apiKey: '', model: 'qwen3:8b' })
  assert.deepEqual(localOk, {
    ok: true,
    apiKey: '',
    baseUrl: 'http://127.0.0.1:11434',
    model: 'qwen3:8b',
    auxModel: '',
    askOnly: true,
  })
  assert.equal(validateOwnAiDraft('custom', { baseUrl: 'http://127.0.0.1:11434', apiKey: '', model: '' }).errorKey, 'admin.ownAi.errModelRequired')
})

test('buildOwnAiRows merges desktop and backend state without secrets and respects ready/problem flags', () => {
  const rows = buildOwnAiRows({
    desktopAccounts: {
      deepseek: { saved: true },
      claude: { saved: true, problem: 'undecryptable' },
      custom: { saved: true, baseUrl: 'http://127.0.0.1:11434' },
    },
    backendAccounts: {
      deepseek: { model: 'deepseek-v4-pro', auxModel: 'deepseek-flash', askOnly: false, models: [{ id: 'deepseek-v4-pro', name: 'DeepSeek V4 Pro', vision: false }] },
      custom: { model: 'qwen3:8b', auxModel: '', askOnly: true, models: [] },
    },
    activeProvider: 'deepseek',
    ready: true,
  })
  assert.deepEqual(rows.map((r) => r.id), ['official', ...OWN_AI_PROVIDERS])
  assert.equal(rows[0].active, false)
  assert.equal(rows[0].canSwitch, true)
  const ds = rows.find((r) => r.id === 'deepseek')
  assert.equal(ds.active, true)
  assert.equal(ds.canSwitch, false)
  assert.equal(ds.saved, true)
  assert.equal(ds.regionRestricted, false)
  const claude = rows.find((r) => r.id === 'claude')
  assert.equal(claude.problem, 'undecryptable')
  assert.equal(claude.canSwitch, false)
  assert.equal(claude.regionRestricted, true)
  const openai = rows.find((r) => r.id === 'openai')
  assert.equal(openai.regionRestricted, true)
  const custom = rows.find((r) => r.id === 'custom')
  assert.equal(custom.askOnly, true)
  assert.equal(custom.canSwitch, true)

  // When ready=false, no own provider can be switched yet
  const notReadyRows = buildOwnAiRows({
    desktopAccounts: { deepseek: { saved: true } },
    activeProvider: null,
    ready: false,
  })
  assert.equal(notReadyRows.find((r) => r.id === 'deepseek').canSwitch, false)
})

test('removalReplacementTargets always offers official AI plus other readable saved accounts', () => {
  const targets = removalReplacementTargets({
    desktopAccounts: {
      deepseek: { saved: true },
      claude: { saved: true },
      openai: { saved: true, problem: 'undecryptable' },
      openrouter: { saved: false },
    },
    removingProvider: 'deepseek',
  })
  assert.deepEqual(targets, [
    { provider: null, id: 'official' },
    { provider: 'claude', id: 'claude' },
  ])
})

test('desktop IPC error codes and backend PUT reasons map to localized keys', () => {
  for (const code of ['invalid-key', 'invalid-url', 'unknown-provider', 'encryption-unavailable', 'undecryptable', 'unreadable', 'denied', 'write-failed']) {
    assert.match(desktopCodeToErrorKey(code), /^admin\.ownAi\.err/)
  }
  for (const reason of ['unknown_provider', 'no_key', 'not_ready', 'invalid_model', 'model_required']) {
    assert.match(backendReasonToErrorKey(reason), /^admin\.ownAi\.err/)
  }
})

// ---- 2. Account gate (INTERFACE.md §2) ----

test('requiresAiAccount allows OWN_ACCOUNT without official sign-in, while AWD_CLOUD still requires it', () => {
  assert.equal(requiresAiAccount('OWN_ACCOUNT'), false)
  assert.equal(requiresAiAccount('own_account'), false)
  assert.equal(requiresAiAccount('OLLAMA'), false)
  assert.equal(requiresAiAccount('AWD_CLOUD'), true)
  assert.equal(requiresAiAccount(''), true)
})

// ---- 3. Chat stream error classification & priority (INTERFACE.md §4) ----

test('AI_OWN_ACCOUNT errors beat official balanceLow / 401 / 429 and never open official Top Up', () => {
  const key = 'sk-ant-secretvalue1234567890'
  const cases = [
    ['Stream Error: AI_OWN_ACCOUNT:deepseek:invalid_key: DeepSeek rejected key ' + key, 'ownAiKeyInvalid', 'DeepSeek', 'openAiSettings', 'switchAccount'],
    ['Stream Error: AI_OWN_ACCOUNT:deepseek:no_balance: 余额不足 [AI_NOTICE:balanceLow]', 'ownAiBalanceLow', 'DeepSeek', 'retry', 'switchAccount'],
    ['Stream Error: AI_OWN_ACCOUNT:claude:rate_limited: Too many requests 429', 'ownAiRateLimited', 'Claude', 'retry', 'switchAccount'],
    ['Stream Error: AI_OWN_ACCOUNT:openai:unreachable: Network unreachable', 'ownAiNetworkError', 'OpenAI', 'retry', 'switchAccount'],
    ['Stream Error: AI_OWN_ACCOUNT:openrouter:no_key: Missing key', 'ownAiNoKey', 'OpenRouter', 'openAiSettings', 'switchAccount'],
    ['Stream Error: AI_OWN_ACCOUNT:deepseek:not_ready: Starting up', 'ownAiNotReady', 'DeepSeek', 'retry', 'openAiSettings'],
    ['Stream Error: AI_OWN_ACCOUNT:claude:region: Region unsupported', 'ownAiRegionBlocked', 'Claude', 'openAiSettings', 'switchAccount'],
    ['Stream Error: AI_OWN_ACCOUNT:openai:no_access: Forbidden', 'ownAiNoAccess', 'OpenAI', 'openAiSettings', 'switchAccount'],
    ['Stream Error: AI_OWN_ACCOUNT:deepseek:busy: Overloaded', 'ownAiBusy', 'DeepSeek', 'retry', 'switchAccount'],
    ['Stream Error: AI_OWN_ACCOUNT:claude:context: Too long', 'ownAiContextTooLong', 'Claude', 'switchModel', ''],
    ['Stream Error: AI_OWN_ACCOUNT:openai:model_unavailable: Model gone', 'ownAiModelUnavailable', 'OpenAI', 'switchModel', ''],
    ['Stream Error: AI_OWN_ACCOUNT:claude:refused: Refused', 'ownAiRefused', 'Claude', 'retry', 'switchAccount'],
    ['Stream Error: AI_OWN_ACCOUNT:custom:other: Unknown issue', 'ownAiOther', '其他服务', 'retry', 'switchAccount'],
  ]

  const tr = (k) => (k === 'admin.ownAi.providerCustomShort' ? '其他服务' : k)
  for (const [raw, expectedKey, expectedProvider, expectedAction, expectedSecondary] of cases) {
    const parsed = parseOwnAiError(raw)
    assert.ok(parsed, raw)
    const msg = toUserMessage(raw, { translate: tr })
    assert.equal(msg.key, expectedKey, raw)
    assert.ok(ERROR_KEYS.includes(msg.key))
    assert.equal(msg.params.provider, expectedProvider, raw)
    assert.equal(msg.action, expectedAction, raw)
    assert.equal(msg.secondaryAction, expectedSecondary, raw)
    assert.notEqual(msg.action, 'topUp', 'own-AI failure must never trigger official Top Up')
    assert.ok(!msg.detail.includes(key), 'secret key must be redacted from detail')
  }
})

test('redactOwnAiSecrets strips sk-* keys, Bearer tokens, and awdk_ tokens', () => {
  const s = 'Authorization: Bearer secret-tok-123 failed for sk-proj-abcdef12345678 and awdk_987654321'
  const out = redactOwnAiSecrets(s)
  assert.ok(!out.includes('secret-tok-123'))
  assert.ok(!out.includes('sk-proj-abcdef12345678'))
  assert.ok(!out.includes('awdk_987654321'))
  assert.match(out, /\[redacted\]/)
})

test('useAgentStream checks parseOwnAiError before official balanceLow / account checks', () => {
  const stream = readSrc('composables/useAgentStream.js')
  const ownIdx = stream.indexOf('if (parseOwnAiError(errMsg))')
  const creditsIdx = stream.indexOf('isCreditsRequired(accountPayload)')
  const quotaIdx = stream.indexOf("errMsg.includes('AI_QUOTA_EXHAUSTED')")
  assert.ok(ownIdx > 0, 'useAgentStream must handle parseOwnAiError')
  assert.ok(ownIdx < creditsIdx, 'AI_OWN_ACCOUNT must be matched before isCreditsRequired')
  assert.ok(ownIdx < quotaIdx, 'AI_OWN_ACCOUNT must be matched before AI_QUOTA_EXHAUSTED')
})

// ---- 4. Real Vue component tests: key hygiene, no auto-switch, active removal order ----

function compileSfcComponent(relPath, deps = {}) {
  const source = readSrc(relPath)
  const { descriptor } = parseSfc(source, { filename: relPath })
  const tpl = compileTemplate({ source: descriptor.template.content, filename: relPath, id: relPath })
  assert.deepEqual(tpl.errors, [], `template compile errors in ${relPath}`)
  const renderBody = tpl.code
    .replace(/^import \{([\s\S]*?)\} from "vue"$/m, 'const {$1} = Vue')
    .replace(/import \{([\s\S]*?)\} from "vue"/g, 'const {$1} = Vue')
    .replace(/\bas\b/g, ':')
    .replace('export function render', 'function render')
  const render = new Function('Vue', renderBody + '\nreturn render')(Vue)

  // Strip import statements from <script> and inject provided deps
  const scriptSrc = descriptor.script.content
    .replace(/^\s*import[\s\S]*?from\s+['"][^'"]+['"]\s*;?\s*$/gm, '')
    .replace(/export\s+default\s+/, 'return ')
  const comp = new Function(...Object.keys(deps), scriptSrc)(...Object.values(deps))
  comp.render = render
  return comp
}

test('OwnAiAccountRow clears draft key immediately on save/cancel/unmount and never leaks key in DOM or storage', async () => {
  const dom = sharedDom
  const root = dom.window.document.createElement('div')
  dom.window.document.body.appendChild(root)
  const storageWrites = []
  globalThis.localStorage = {
    setItem: (...a) => storageWrites.push(a),
    getItem: () => null,
    removeItem: () => {},
  }

  const RowComp = compileSfcComponent('components/admin/OwnAiAccountRow.vue', {
    DEFAULT_OLLAMA_BASE_URL: 'http://127.0.0.1:11434',
    PROVIDER_FIXED_NAMES: { deepseek: 'DeepSeek', claude: 'Claude', openai: 'OpenAI', openrouter: 'OpenRouter' },
    desktopCodeToErrorKey,
    isLoopbackBaseUrl,
    validateOwnAiDraft,
  })

  const secret = 'sk-live-super-secret-key-987654'
  const savedPayloads = []
  const rowState = Vue.reactive({
    row: { id: 'deepseek', provider: 'deepseek', isOfficial: false, saved: false, active: false, canSwitch: false, problem: '', baseUrl: '', askOnly: false, regionRestricted: false, model: '', auxModel: '', models: [] },
    expanded: true,
  })

  const app = Vue.createApp({
    render() {
      return Vue.h(RowComp, {
        ref: 'rowComp',
        row: rowState.row,
        expanded: rowState.expanded,
        onSave: (p) => {
          savedPayloads.push(p)
          p.clearDraft()
          rowState.row.saved = true
          rowState.expanded = false
        },
      })
    },
  })
  app.config.globalProperties.$t = (k) => (k === 'admin.ownAi.statusSaved' ? 'API 密钥 · 已保存' : k)
  app.config.warnHandler = () => {}

  const vm = app.mount(root)
  const rowVm = vm.$refs.rowComp

  // Enter secret into password input
  rowVm.onKeyInput({ target: { value: secret } })
  assert.equal(rowVm.draftKey, secret)
  await Vue.nextTick()

  // Submit save -> parent persists and calls clearDraft()
  rowVm.submitSave()
  await Vue.nextTick()
  assert.equal(savedPayloads.length, 1)
  assert.equal(savedPayloads[0].apiKey, secret)
  assert.equal(rowVm.draftKey, '', 'draftKey must be cleared immediately after save')
  assert.equal(storageWrites.length, 0, 'key must never be written to localStorage')

  // Collapsed row shows only "已保存", never the key
  assert.match(root.textContent, /已保存/)
  assert.ok(!root.innerHTML.includes(secret), 'rendered DOM must never contain the saved key')

  // Opening again and canceling clears any typed secret
  rowState.expanded = true
  await Vue.nextTick()
  rowVm.onKeyInput({ target: { value: 'sk-cancelled-draft-111111' } })
  rowVm.closeEditor()
  assert.equal(rowVm.draftKey, '', 'draftKey must be cleared on cancel')

  app.unmount()
  root.remove()
})

test('OwnAiAccountsSection: save never auto-switches; removing active switches first then clears; 404 hides section', async () => {
  const dom = sharedDom
  const root = dom.window.document.createElement('div')
  dom.window.document.body.appendChild(root)

  const events = []
  const callOrder = []
  globalThis.uni = {
    showToast: () => {},
    $emit: (ev) => events.push(ev),
  }

  const fakeDesktopAccounts = { deepseek: { saved: false }, claude: { saved: true } }
  const host = {
    ownAi: {
      status: async () => ({ ok: true, accounts: structuredClone(fakeDesktopAccounts), legacy: 'none' }),
      save: async (provider) => {
        callOrder.push(`ipc:save:${provider}`)
        fakeDesktopAccounts[provider] = { saved: true }
        return { ok: true, accounts: structuredClone(fakeDesktopAccounts), legacy: 'none', delivered: true }
      },
      clear: async (provider) => {
        callOrder.push(`ipc:clear:${provider}`)
        fakeDesktopAccounts[provider] = { saved: false }
        return { ok: true, accounts: structuredClone(fakeDesktopAccounts), legacy: 'none', delivered: true }
      },
    },
  }

  let backendActive = 'claude'
  const getOwnAiAccount = async () => ({
    active: backendActive,
    ready: true,
    accounts: {
      deepseek: { model: 'deepseek-v4-pro', auxModel: 'deepseek-flash', askOnly: false, models: [{ id: 'deepseek-v4-pro', name: 'DeepSeek V4 Pro', vision: false }] },
      claude: { model: 'claude-opus-5-6', auxModel: 'claude-haiku-5-5', askOnly: false, models: [{ id: 'claude-opus-5-6', name: 'Claude Opus', vision: true }] },
      openai: { model: 'gpt-6.2-sol', auxModel: 'gpt-6-luna', askOnly: false, models: [] },
      openrouter: { model: 'deepseek/deepseek-v4-pro', auxModel: 'qwen/qwen3.7-flash', askOnly: false, models: [] },
      custom: { model: '', auxModel: '', askOnly: false, models: [] },
    },
  })
  const setOwnAiActive = async (provider) => {
    callOrder.push(`http:active:${provider ?? 'official'}`)
    backendActive = provider || null
    return getOwnAiAccount()
  }
  const saveOwnAiModels = async (provider, payload) => {
    callOrder.push(`http:models:${provider}:${payload.model}`)
    return getOwnAiAccount()
  }

  const RowComp = compileSfcComponent('components/admin/OwnAiAccountRow.vue', {
    DEFAULT_OLLAMA_BASE_URL: 'http://127.0.0.1:11434',
    PROVIDER_FIXED_NAMES: { deepseek: 'DeepSeek', claude: 'Claude', openai: 'OpenAI', openrouter: 'OpenRouter' },
    desktopCodeToErrorKey,
    isLoopbackBaseUrl,
    validateOwnAiDraft,
  })
  const AwdSelectStub = { name: 'AwdSelect', props: ['range', 'value', 'disabled'], template: '<div />' }
  const SectionComp = compileSfcComponent('components/admin/OwnAiAccountsSection.vue', {
    host,
    getOwnAiAccount,
    setOwnAiActive,
    saveOwnAiModels,
    AwdSelect: AwdSelectStub,
    OwnAiAccountRow: RowComp,
    OWN_AI_PROVIDERS,
    backendReasonToErrorKey,
    buildOwnAiRows,
    desktopCodeToErrorKey,
    removalReplacementTargets,
  })

  const app = Vue.createApp({
    render() {
      return Vue.h(SectionComp, { ref: 'sec' }, {
        'official-models': () => Vue.h('div', { class: 'official-slot' }, 'OFFICIAL'),
      })
    },
  })
  app.config.globalProperties.$t = (k) => k
  app.config.warnHandler = () => {}
  const vm = app.mount(root)
  const sec = vm.$refs.sec
  await new Promise((r) => setTimeout(r, 10))
  await Vue.nextTick()

  // 1. Saving DeepSeek registers it without auto-switching away from Claude
  let cleared = false
  await sec.onSaveProvider({ provider: 'deepseek', apiKey: 'sk-fake-deepseek-1234', clearDraft: () => { cleared = true } })
  assert.equal(cleared, true, 'onSaveProvider must invoke clearDraft immediately')
  assert.equal(sec.activeProvider, 'claude', 'saving must NOT auto-switch active account')
  assert.deepEqual(callOrder, ['ipc:save:deepseek'])

  // 2. Removing the ACTIVE account (claude) switches active first, then clears key
  callOrder.length = 0
  await sec.onRemoveProvider({ provider: 'claude', switchTo: 'deepseek' })
  assert.deepEqual(callOrder, ['http:active:deepseek', 'ipc:clear:claude'])
  assert.equal(sec.activeProvider, 'deepseek')
  assert.ok(events.includes('awd:ai-config-changed'))

  app.unmount()

  // 3. Backend 404 hides own-AI section and keeps official-models slot visible
  const Section404 = compileSfcComponent('components/admin/OwnAiAccountsSection.vue', {
    host,
    getOwnAiAccount: async () => { throw Object.assign(new Error('Not Found'), { status: 404 }) },
    setOwnAiActive,
    saveOwnAiModels,
    AwdSelect: AwdSelectStub,
    OwnAiAccountRow: RowComp,
    OWN_AI_PROVIDERS,
    backendReasonToErrorKey,
    buildOwnAiRows,
    desktopCodeToErrorKey,
    removalReplacementTargets,
  })
  const app2 = Vue.createApp({
    render() {
      return Vue.h(Section404, {}, { 'official-models': () => Vue.h('div', { class: 'official-slot' }, 'OFFICIAL') })
    },
  })
  app2.config.globalProperties.$t = (k) => k
  app2.config.warnHandler = () => {}
  const root2 = dom.window.document.createElement('div')
  dom.window.document.body.appendChild(root2)
  app2.mount(root2)
  await new Promise((r) => setTimeout(r, 10))
  await Vue.nextTick()
  assert.equal(root2.querySelector('.own-ai-root'), null, '404 must hide the own-AI section')
  assert.ok(root2.querySelector('.official-slot'), '404 must still render the official models slot')
  app2.unmount()
  root.remove()
  root2.remove()
  delete globalThis.uni
})

test('AwdInlineError renders both Retry and Switch account buttons for own-AI failures and emits both events', async () => {
  const dom = sharedDom
  const root = dom.window.document.createElement('div')
  dom.window.document.body.appendChild(root)

  const InlineErr = compileSfcComponent('components/AwdInlineError.vue', { toUserMessage })
  const emitted = []
  const errObj = toUserMessage('Stream Error: AI_OWN_ACCOUNT:deepseek:no_balance: 余额不足')

  const app = Vue.createApp({
    render() {
      return Vue.h(InlineErr, {
        error: errObj,
        onRetry: () => emitted.push('retry'),
        onSwitchAccount: (p) => emitted.push(`switch:${p}`),
      })
    },
  })
  app.config.globalProperties.$t = (k) => k
  app.config.warnHandler = () => {}
  app.mount(root)
  await Vue.nextTick()

  const btns = [...root.querySelectorAll('.awd-inline-error-btn')]
  const labels = btns.map((b) => b.textContent.trim())
  assert.ok(labels.includes('errors.actions.retry'), 'must render Retry button')
  assert.ok(labels.includes('errors.actions.switchAccount'), 'must render Switch account button')
  btns[0].dispatchEvent(new dom.window.Event('tap', { bubbles: true }))
  btns[1].dispatchEvent(new dom.window.Event('tap', { bubbles: true }))
  assert.deepEqual(emitted, ['retry', 'switch:deepseek'])

  app.unmount()
  root.remove()
})

// ---- 5. Locale, copy, and scope guardrails ----

test('all 20 locales include every ownAi error key and action, and zh-CN states required disclosures', () => {
  const localesRoot = path.join(SRC, 'locales')
  const locales = fs.readdirSync(localesRoot).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  for (const loc of locales) {
    const errSrc = fs.readFileSync(path.join(localesRoot, loc, 'errors.js'), 'utf8').replace(/^\s*export\s+default\s*/m, 'return ')
    const errs = new Function(errSrc)()
    for (const k of OWN_AI_ERROR_KEYS) {
      assert.ok(errs[k], `${loc}/errors.js missing ${k}`)
    }
    for (const a of ['openAiSettings', 'switchAccount', 'switchModel']) {
      assert.ok(errs.actions && errs.actions[a], `${loc}/errors.js missing actions.${a}`)
    }
  }

  const zhAdminSrc = fs.readFileSync(path.join(localesRoot, 'zh-CN/admin.js'), 'utf8').replace(/^\s*export\s+default\s*/m, 'return ')
  const zhAdmin = new Function(zhAdminSrc)()
  assert.equal(zhAdmin.followBuiltIn, '自动')
  assert.equal(zhAdmin.inheritAux, '自动')
  assert.equal(zhAdmin.effectiveDefaultModel, '现在用 {model}')
  assert.equal(zhAdmin.ownAi.regionTag, '服务地区不含中国大陆')
  assert.match(zhAdmin.ownAi.ollamaAskOnlyNote, /只能问答.*不能.*改文件/)
  assert.match(zhAdmin.ownAi.regionRestrictedNote, /中国大陆/)
  assert.match(zhAdmin.ownAi.officialBillingFooter, /联网搜索.*扫描识别.*语音听写.*手机助理.*沟通助手.*客户问答助手/)

  // Region pill stays visible on Claude even after saving a key
  const rowSrc = readSrc('components/admin/OwnAiAccountRow.vue')
  assert.match(rowSrc, /v-if="row\.regionRestricted" class="own-ai-region-pill"/)

  // Official models card shows only 2 rows (defaultModel + auxTask), while keeping subagentModel persisted in form.ai
  const adminSrc = readSrc('components/admin/AdminPane.vue')
  const officialSlot = adminSrc.slice(adminSrc.indexOf('<template #official-models>'), adminSrc.indexOf('</template>', adminSrc.indexOf('<template #official-models>')))
  assert.equal((officialSlot.match(/<SettingsRow /g) || []).length, 2, 'Models section must have exactly 2 rows')
  assert.ok(!officialSlot.includes('subagentModelLabel'), 'subagentModel row must not be shown separately')
  assert.ok(adminSrc.includes('this.form.ai.subagentModel = data.ai.subagentModel'), 'existing subagentModel must be preserved')

  // Scope guardrail: no ChatGPT plan or Claude plan sign-in entry in our new UI
  const secSrc = readSrc('components/admin/OwnAiAccountsSection.vue')
  for (const src of [secSrc, rowSrc]) {
    assert.doesNotMatch(src, /ChatGPT\s*套餐|Claude\s*套餐|Sign in with ChatGPT/i)
  }
})
