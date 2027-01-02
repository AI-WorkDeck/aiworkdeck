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
const { buildAgentStreamFactory } = await import('../_lib/agent-stream-factory.mjs')
import {
  OWN_AI_PROVIDERS,
  OWN_AI_PLAN_PROVIDERS,
  ALL_OWN_AI_PROVIDERS,
  OWN_AI_ERROR_SPEC,
  OWN_AI_ERROR_KEYS,
  DEFAULT_OLLAMA_BASE_URL,
  completeOllamaBaseUrl,
  isLoopbackBaseUrl,
  isPlanProvider,
  formatPlanResetTime,
  normalizeBaseUrl,
  validateOwnAiDraft,
  buildOwnAiRows,
  removalReplacementTargets,
  redactOwnAiSecrets,
  parseOwnAiError,
  desktopCodeToErrorKey,
  backendReasonToErrorKey,
} from '../../src/utils/ownAiAccounts.js'
import { readWritingPreferences, writeWritingPreferences } from '../../src/utils/planAutocompletePreference.js'
import { requiresAiAccount } from '../../src/utils/requireAccountCore.js'
import { toUserMessage, ERROR_KEYS } from '../../src/utils/userMessage.js'
import { showRegionNotice, announceSavedModelFallback } from '../../src/utils/modelRegion.js'
import { modelsSignedOut } from '../../src/utils/modelsEmptyState.js'
import { mayLeaveMainland } from '../../src/utils/modelProcessing.js'
import { DEFAULT_CONTEXT_LIMITS, normalizeContextLimits } from '../../src/utils/chatContextLimits.js'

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
  assert.equal(isLoopbackBaseUrl('https://127.0.0.1:11434'), true)
  assert.equal(isLoopbackBaseUrl('https://localhost:8443'), true)
  assert.equal(isLoopbackBaseUrl('https://[::1]:11434'), true)
  assert.equal(isLoopbackBaseUrl('https://api.example.com/v1'), false)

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
    baseUrl: 'http://127.0.0.1:11434/v1',
    model: 'qwen3:8b',
    auxModel: '',
    askOnly: true,
    keyUnchanged: false,
  })
  assert.equal(validateOwnAiDraft('custom', { baseUrl: 'http://127.0.0.1:11434', apiKey: '', model: '' }).errorKey, 'admin.ownAi.errModelRequired')

  // Item 4: saved custom remote with unchanged baseUrl allows blank apiKey (only saving model name)
  const reuseOk = validateOwnAiDraft(
    'custom',
    { baseUrl: 'https://api.example.com/v1/', apiKey: '', model: 'deepseek-chat' },
    { existingSaved: true, existingBaseUrl: 'https://api.example.com/v1', hasProblem: false }
  )
  assert.equal(reuseOk.ok, true)
  assert.equal(reuseOk.keyUnchanged, true)
  // Changing baseUrl to a different remote URL still requires a key
  const changedUrl = validateOwnAiDraft(
    'custom',
    { baseUrl: 'https://other.example.com/v1', apiKey: '', model: 'deepseek-chat' },
    { existingSaved: true, existingBaseUrl: 'https://api.example.com/v1', hasProblem: false }
  )
  assert.equal(changedUrl.ok, false)
  assert.equal(changedUrl.errorKey, 'admin.ownAi.errKeyRequired')
})

test('local Ollama addresses are saved with /v1; every other custom address is left alone', () => {
  assert.equal(DEFAULT_OLLAMA_BASE_URL, 'http://127.0.0.1:11434/v1')
  const saved = (baseUrl, options) => validateOwnAiDraft('custom', { baseUrl, apiKey: 'fake-key', model: 'm' }, options).baseUrl
  const inOllamaTab = { ollama: true }
  assert.equal(saved(DEFAULT_OLLAMA_BASE_URL, inOllamaTab), 'http://127.0.0.1:11434/v1')
  assert.equal(saved('http://127.0.0.1:11434', inOllamaTab), 'http://127.0.0.1:11434/v1')
  assert.equal(saved('http://127.0.0.1:11434/', inOllamaTab), 'http://127.0.0.1:11434/v1')
  assert.equal(saved('http://127.0.0.1:11434/v1/', inOllamaTab), 'http://127.0.0.1:11434/v1')
  assert.equal(saved('http://[::1]:11434/', inOllamaTab), 'http://[::1]:11434/v1')
  assert.equal(saved('http://localhost:11500/', inOllamaTab), 'http://localhost:11500/v1', 'Ollama on another port')

  assert.equal(saved('http://127.0.0.1:1234'), 'http://127.0.0.1:1234', 'another local service on the other tab')
  assert.equal(saved('https://api.example.com'), 'https://api.example.com')
  assert.equal(saved('https://api.example.com', inOllamaTab), 'https://api.example.com')
  assert.equal(saved('http://127.0.0.1:11434/openai', inOllamaTab), 'http://127.0.0.1:11434/openai')
  // dev-board#3113: saving on the Ollama tab adds /v1 to an older address too, edited or not. The other tab keeps it.
  const savedBefore = { existingSaved: true, existingBaseUrl: 'http://127.0.0.1:1234' }
  assert.equal(saved('http://127.0.0.1:1234', { ...savedBefore, ollama: true }), 'http://127.0.0.1:1234/v1')
  assert.equal(saved('http://127.0.0.1:1234', { ...savedBefore, ollama: false }), 'http://127.0.0.1:1234')
})

test('an Ollama address saved without /v1 still counts as the same address, so its key is kept', () => {
  const kept = validateOwnAiDraft('custom', { baseUrl: 'http://127.0.0.1:11434/v1', apiKey: '', model: 'm' },
    { ollama: true, existingSaved: true, existingBaseUrl: 'http://127.0.0.1:11434' })
  assert.equal(kept.keyUnchanged, true)
})

test('the Ollama tab fills in, shows and saves the address with /v1', () => {
  const RowComp = compileSfcComponent('components/admin/OwnAiAccountRow.vue', {
    DEFAULT_OLLAMA_BASE_URL,
    completeOllamaBaseUrl,
    PROVIDER_FIXED_NAMES: {},
    desktopCodeToErrorKey,
    isLoopbackBaseUrl,
    normalizeBaseUrl,
    validateOwnAiDraft,
  })
  const open = (row) => {
    const saves = []
    const root = document.createElement('div')
    document.body.appendChild(root)
    const app = Vue.createApp({
      render: () => Vue.h(RowComp, { ref: 'rowComp', row: { provider: 'custom', problem: '', baseUrl: '', model: '', ...row }, expanded: true, onSave: (p) => saves.push(p) }),
    })
    app.config.globalProperties.$t = (k) => k
    app.config.warnHandler = () => {}
    const vm = app.mount(root).$refs.rowComp
    vm.initDraft()
    return { vm, saves, close: () => { app.unmount(); root.remove() } }
  }

  const fresh = open({ saved: false })
  fresh.vm.setCustomMode('ollama')
  assert.equal(fresh.vm.draftBaseUrl, 'http://127.0.0.1:11434/v1')
  fresh.vm.draftBaseUrl = 'http://localhost:11500/'
  fresh.vm.draftModel = 'qwen3:8b'
  fresh.vm.submitSave()
  assert.equal(fresh.saves[0].baseUrl, 'http://localhost:11500/v1')
  fresh.close()

  const old = open({ saved: true, baseUrl: 'http://127.0.0.1:11434', model: 'qwen3:8b' })
  assert.equal(old.vm.customMode, 'ollama')
  assert.equal(old.vm.draftBaseUrl, 'http://127.0.0.1:11434/v1')
  assert.equal(old.vm.canReuseCustomKey, true)
  old.close()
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

test('removalReplacementTargets always offers official AI plus other readable saved accounts, excluding custom without model', () => {
  const targets = removalReplacementTargets({
    desktopAccounts: {
      deepseek: { saved: true },
      claude: { saved: true },
      openai: { saved: true, problem: 'undecryptable' },
      openrouter: { saved: false },
      custom: { saved: true, baseUrl: 'https://api.example.com/v1' },
    },
    backendAccounts: {
      custom: { model: '', auxModel: '', askOnly: false, models: [] },
    },
    removingProvider: 'deepseek',
  })
  assert.deepEqual(targets, [
    { provider: null, id: 'official' },
    { provider: 'claude', id: 'claude' },
  ])

  const targetsWithCustomModel = removalReplacementTargets({
    desktopAccounts: {
      deepseek: { saved: true },
      custom: { saved: true, baseUrl: 'https://api.example.com/v1' },
    },
    backendAccounts: {
      custom: { model: 'deepseek-chat', auxModel: '', askOnly: false, models: [] },
    },
    removingProvider: 'deepseek',
  })
  assert.deepEqual(targetsWithCustomModel, [
    { provider: null, id: 'official' },
    { provider: 'custom', id: 'custom' },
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

test('an unreachable local Ollama names the /v1 ending; an unreachable remote service keeps its wording', () => {
  const load = (loc) => new Function(fs.readFileSync(path.join(SRC, 'locales', loc, 'errors.js'), 'utf8').replace(/^\s*export\s+default\s*/m, 'return '))()
  const local = toUserMessage('Stream Error: AI_OWN_ACCOUNT:ollama:unreachable: x', { translate: (k) => k })
  assert.equal(local.key, 'ownAiOllamaUnreachable')
  assert.equal(local.params.provider, 'admin.ownAi.providerOllamaName')
  assert.deepEqual([local.action, local.secondaryAction], ['retry', 'switchAccount'])
  assert.match(load('zh-CN')[local.key], /地址结尾要有 \/v1/)
  assert.match(load('en-US')[local.key], /address must end with \/v1/)
  for (const loc of fs.readdirSync(path.join(SRC, 'locales')).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))) {
    assert.ok(load(loc)[local.key]?.includes('/v1'), loc)
  }
  assert.equal(toUserMessage('Stream Error: AI_OWN_ACCOUNT:custom:unreachable: x').key, 'ownAiNetworkError')
  assert.equal(toUserMessage('Stream Error: AI_OWN_ACCOUNT:ollama:busy: x').key, 'ownAiBusy')
})

test('redactOwnAiSecrets strips sk-* keys, Bearer tokens, and awdk_ tokens', () => {
  const s = 'Authorization: Bearer secret-tok-123 failed for sk-proj-abcdef12345678 and awdk_987654321'
  const out = redactOwnAiSecrets(s)
  assert.ok(!out.includes('secret-tok-123'))
  assert.ok(!out.includes('sk-proj-abcdef12345678'))
  assert.ok(!out.includes('awdk_987654321'))
  assert.match(out, /\[redacted\]/)
})

test('useAgentStream handles real SSE error event for AI_OWN_ACCOUNT before official balance/credits handlers', () => {
  const promptCalls = []
  const stream = buildAgentStreamFactory({
    expose: 'handleEvent, currentAssistantBubble, bubbles',
    t: (k) => (k === 'admin.ownAi.providerCustomShort' ? '其他服务' : k),
  })
  // Seed an active assistant bubble as send/connect would
  const bubble = Vue.reactive({ id: 'b1', role: 'assistant', content: '', status: 'streaming', thinking: { status: 'idle', content: '' }, processes: [], errorNotice: null })
  stream.bubbles.value.push(bubble)
  stream.currentAssistantBubble.value = bubble

  // Feed a real SSE `error` event containing AI_OWN_ACCOUNT:deepseek:no_balance (plus misleading balanceLow/no_credits fields)
  stream.handleEvent('error', JSON.stringify({
    code: 402,
    reason: 'no_credits',
    message: 'Stream Error: AI_OWN_ACCOUNT:deepseek:no_balance: DeepSeek 余额不足 [AI_NOTICE:balanceLow]',
  }))
  assert.ok(bubble.errorNotice, 'SSE error must populate bubble.errorNotice')
  assert.equal(bubble.errorNotice.key, 'ownAiBalanceLow')
  assert.equal(bubble.errorNotice.params.provider, 'DeepSeek')
  assert.equal(bubble.errorNotice.action, 'retry')
  assert.equal(bubble.errorNotice.secondaryAction, 'switchAccount')
  assert.notEqual(bubble.errorNotice.action, 'topUp', 'must NEVER offer official Top Up for own-account balance error')
  assert.equal(promptCalls.length, 0)

  // Also test plain-text SSE error event for invalid_key
  const bubble2 = Vue.reactive({ id: 'b2', role: 'assistant', content: '', status: 'streaming', thinking: { status: 'idle', content: '' }, processes: [], errorNotice: null })
  stream.bubbles.value.push(bubble2)
  stream.currentAssistantBubble.value = bubble2
  stream.handleEvent('error', 'Stream Error: AI_OWN_ACCOUNT:claude:invalid_key: Claude rejected sk-ant-secret1234567890')
  assert.equal(bubble2.errorNotice.key, 'ownAiKeyInvalid')
  assert.equal(bubble2.errorNotice.params.provider, 'Claude')
  assert.equal(bubble2.errorNotice.action, 'openAiSettings')
  assert.equal(bubble2.errorNotice.secondaryAction, 'switchAccount')
  assert.ok(!bubble2.errorNotice.detail.includes('sk-ant-secret1234567890'))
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
    DEFAULT_OLLAMA_BASE_URL,
    completeOllamaBaseUrl,
    PROVIDER_FIXED_NAMES: { deepseek: 'DeepSeek', claude: 'Claude', openai: 'OpenAI', openrouter: 'OpenRouter' },
    desktopCodeToErrorKey,
    formatPlanResetTime,
    isLoopbackBaseUrl,
    normalizeBaseUrl,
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
    DEFAULT_OLLAMA_BASE_URL,
    completeOllamaBaseUrl,
    PROVIDER_FIXED_NAMES: { deepseek: 'DeepSeek', claude: 'Claude', openai: 'OpenAI', openrouter: 'OpenRouter' },
    desktopCodeToErrorKey,
    formatPlanResetTime,
    isLoopbackBaseUrl,
    normalizeBaseUrl,
    validateOwnAiDraft,
  })
  const AwdSelectStub = { name: 'AwdSelect', props: ['range', 'value', 'disabled'], template: '<div />' }
  const AwdSwitchStub = { name: 'AwdSwitch', props: ['checked'], template: '<div />' }
  const SectionComp = compileSfcComponent('components/admin/OwnAiAccountsSection.vue', {
    CN_PLAN_ACCOUNTS: true,
    host,
    getOwnAiAccount,
    setOwnAiActive,
    saveOwnAiModels,
    saveOwnAiPlanAutocomplete: async () => ({}),
    getCurrentUser: () => ({ id: 'u1' }),
    AwdSelect: AwdSelectStub,
    AwdSwitch: AwdSwitchStub,
    OwnAiAccountRow: RowComp,
    ALL_OWN_AI_PROVIDERS,
    OWN_AI_PLAN_PROVIDERS,
    OWN_AI_PROVIDERS,
    PROVIDER_FIXED_NAMES: { deepseek: 'DeepSeek', claude: 'Claude', openai: 'OpenAI', openrouter: 'OpenRouter' },
    backendReasonToErrorKey,
    buildOwnAiRows,
    desktopCodeToErrorKey,
    isPlanProvider,
    removalReplacementTargets,
    readWritingPreferences,
    writeWritingPreferences,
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
    CN_PLAN_ACCOUNTS: true,
    host,
    getOwnAiAccount: async () => { throw Object.assign(new Error('Not Found'), { status: 404 }) },
    setOwnAiActive,
    saveOwnAiModels,
    getCurrentUser: () => ({ id: 'u1' }),
    AwdSelect: AwdSelectStub,
    AwdSwitch: AwdSwitchStub,
    OwnAiAccountRow: RowComp,
    ALL_OWN_AI_PROVIDERS,
    OWN_AI_PLAN_PROVIDERS,
    OWN_AI_PROVIDERS,
    PROVIDER_FIXED_NAMES: { deepseek: 'DeepSeek', claude: 'Claude', openai: 'OpenAI', openrouter: 'OpenRouter' },
    backendReasonToErrorKey,
    buildOwnAiRows,
    desktopCodeToErrorKey,
    isPlanProvider,
    removalReplacementTargets,
    readWritingPreferences,
    writeWritingPreferences,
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

  const InlineErr = compileSfcComponent('components/AwdInlineError.vue', { toUserMessage, host: {} })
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

// ---- 4b. Round-1 review regressions (REVIEW-FRONTEND-1.md Must-Fix #1–#6 & Extras #1–#4) ----

function mountOwnAiSection({ host, getOwnAiAccount, setOwnAiActive, saveOwnAiModels, props = {} }) {
  const dom = sharedDom
  const root = dom.window.document.createElement('div')
  dom.window.document.body.appendChild(root)
  const RowComp = compileSfcComponent('components/admin/OwnAiAccountRow.vue', {
    DEFAULT_OLLAMA_BASE_URL,
    completeOllamaBaseUrl,
    PROVIDER_FIXED_NAMES: { deepseek: 'DeepSeek', claude: 'Claude', openai: 'OpenAI', openrouter: 'OpenRouter' },
    desktopCodeToErrorKey,
    formatPlanResetTime,
    isLoopbackBaseUrl,
    normalizeBaseUrl,
    validateOwnAiDraft,
  })
  const AwdSelectStub = { name: 'AwdSelect', props: ['range', 'value', 'disabled'], template: '<div />' }
  const AwdSwitchStub = { name: 'AwdSwitch', props: ['checked'], template: '<div />' }
  const SectionComp = compileSfcComponent('components/admin/OwnAiAccountsSection.vue', {
    CN_PLAN_ACCOUNTS: true,
    host,
    getOwnAiAccount,
    setOwnAiActive,
    saveOwnAiModels,
    getCurrentUser: () => ({ id: 'u1' }),
    AwdSelect: AwdSelectStub,
    AwdSwitch: AwdSwitchStub,
    OwnAiAccountRow: RowComp,
    ALL_OWN_AI_PROVIDERS,
    OWN_AI_PLAN_PROVIDERS,
    OWN_AI_PROVIDERS,
    PROVIDER_FIXED_NAMES: { deepseek: 'DeepSeek', claude: 'Claude', openai: 'OpenAI', openrouter: 'OpenRouter' },
    backendReasonToErrorKey,
    buildOwnAiRows,
    desktopCodeToErrorKey,
    isPlanProvider,
    removalReplacementTargets,
    readWritingPreferences,
    writeWritingPreferences,
  })
  const app = Vue.createApp({
    render() {
      return Vue.h(SectionComp, { ref: 'sec', ...props }, {
        'official-models': () => Vue.h('div', { class: 'official-slot' }, 'OFFICIAL'),
      })
    },
  })
  app.config.globalProperties.$t = (k, params) => {
    if (!params) return k
    return `${k}:${JSON.stringify(params)}`
  }
  app.config.warnHandler = () => {}
  const vm = app.mount(root)
  return {
    app,
    root,
    sec: vm.$refs.sec,
    cleanup() {
      app.unmount()
      root.remove()
    },
  }
}

test('Review #1: backend 500 on load keeps desktop saved accounts, never marks Official active, and refuses blind clear', async () => {
  const cleared = []
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  let backendCalls = 0
  const m = mountOwnAiSection({
    host: {
      ownAi: {
        status: async () => ({ ok: true, accounts: { claude: { saved: true } }, legacy: 'none' }),
        save: async () => ({ ok: true, accounts: { claude: { saved: true }, deepseek: { saved: true } }, legacy: 'none', delivered: true }),
        clear: async (p) => { cleared.push(p); return { ok: true, accounts: {}, legacy: 'none', delivered: true } },
      },
    },
    getOwnAiAccount: async () => {
      backendCalls++
      throw Object.assign(new Error('500'), { status: 500 })
    },
    setOwnAiActive: async () => ({ active: null, ready: true, accounts: {} }),
    saveOwnAiModels: async () => ({ active: null, ready: true, accounts: {} }),
    props: { pollIntervalMs: 60000 },
  })
  try {
    await new Promise((r) => setTimeout(r, 15))
    await Vue.nextTick()
    // Desktop status must NOT be discarded when backend fails
    assert.equal(m.sec.desktopAccounts.claude?.saved, true, 'desktop saved accounts must be kept when backend fails')
    // Neither Official nor any own row may be marked active while activeKnown is false
    assert.equal(m.sec.rows.some((r) => r.active), false, 'no row may show as active when backend state is unknown')
    const beforeCalls = backendCalls
    // Attempting to remove Claude while backend state is unknown must re-GET first and refuse to clear
    await m.sec.onRemoveProvider({ provider: 'claude' })
    assert.ok(backendCalls > beforeCalls, 'remove must re-check GET /api/ai/own-account when active state is unknown')
    assert.deepEqual(cleared, [], 'must NOT call host.ownAi.clear when active account cannot be verified')
    assert.ok(m.sec.sectionError, 'must display an error explaining removal was blocked')
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('Review #2: ready=false auto-polls until ready, stops on unmount, and keeps Official switch enabled', async () => {
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  let polls = 0
  const m = mountOwnAiSection({
    host: {
      ownAi: {
        status: async () => ({ ok: true, accounts: { claude: { saved: true } }, legacy: 'none' }),
        save: async () => ({ ok: true, accounts: { claude: { saved: true } }, legacy: 'none', delivered: false }),
        clear: async () => ({ ok: true, accounts: {}, legacy: 'none', delivered: true }),
      },
    },
    getOwnAiAccount: async () => {
      polls++
      return { active: 'claude', ready: polls >= 3, accounts: { claude: { model: 'm1', auxModel: '', askOnly: false, models: [] } } }
    },
    setOwnAiActive: async () => ({ active: null, ready: false, accounts: {} }),
    saveOwnAiModels: async () => ({ active: 'claude', ready: true, accounts: {} }),
    props: { pollIntervalMs: 15 },
  })
  try {
    await new Promise((r) => setTimeout(r, 10))
    await Vue.nextTick()
    assert.equal(m.sec.backendReady, false)
    // Official switch button MUST NOT be disabled while ready=false
    const officialBtn = m.root.querySelector('[data-own-ai-provider="official"] [data-own-ai-action="switch"]')
    assert.ok(officialBtn, 'official switch button must render when Claude is active')
    assert.equal(officialBtn.disabled, false, 'official switch button must stay enabled when ready=false')

    // Wait for auto-poll to reach polls >= 3
    await new Promise((r) => setTimeout(r, 120))
    await Vue.nextTick()
    assert.equal(m.sec.backendReady, true, 'ready=false must auto-recover via polling without reopening settings')
    const pollsAtReady = polls
    await new Promise((r) => setTimeout(r, 60))
    assert.equal(polls, pollsAtReady, 'polling must stop once ready=true')
  } finally {
    m.cleanup()
    delete globalThis.uni
  }

  // Also verify unmount stops polling immediately while still not ready
  let unmountPolls = 0
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  const m2 = mountOwnAiSection({
    host: { ownAi: { status: async () => ({ ok: true, accounts: {}, legacy: 'none' }) } },
    getOwnAiAccount: async () => { unmountPolls++; return { active: null, ready: false, accounts: {} } },
    setOwnAiActive: async () => ({ active: null, ready: false, accounts: {} }),
    saveOwnAiModels: async () => ({ active: null, ready: false, accounts: {} }),
    props: { pollIntervalMs: 15 },
  })
  await new Promise((r) => setTimeout(r, 25))
  m2.cleanup()
  const countAtUnmount = unmountPolls
  await new Promise((r) => setTimeout(r, 60))
  assert.equal(unmountPolls, countAtUnmount, 'polling must stop on unmount')
  delete globalThis.uni
})

test('Review #3: half-failed active removal explains both accounts; unmount mid-switch still emits event and clears key', async () => {
  const events = []
  globalThis.uni = { showToast: () => {}, $emit: (ev) => events.push(ev) }
  // Part A: switch succeeds, clear returns write-failed -> dedicated partial message naming both accounts
  const m1 = mountOwnAiSection({
    host: {
      ownAi: {
        status: async () => ({ ok: true, accounts: { claude: { saved: true }, deepseek: { saved: true } }, legacy: 'none' }),
        clear: async () => ({ ok: false, code: 'write-failed' }),
      },
    },
    getOwnAiAccount: async () => ({ active: 'claude', ready: true, accounts: { claude: { model: 'm1', auxModel: '', models: [] }, deepseek: { model: 'd1', auxModel: '', models: [] } } }),
    setOwnAiActive: async (p) => ({ active: p, ready: true, accounts: { claude: { model: 'm1', auxModel: '', models: [] }, deepseek: { model: 'd1', auxModel: '', models: [] } } }),
    saveOwnAiModels: async () => ({ active: 'claude', ready: true, accounts: {} }),
  })
  try {
    await new Promise((r) => setTimeout(r, 15))
    await m1.sec.onRemoveProvider({ provider: 'claude', switchTo: 'deepseek' })
    assert.match(m1.sec.sectionError, /admin\.ownAi\.errRemovedPartial/)
    assert.match(m1.sec.sectionError, /DeepSeek/)
    assert.match(m1.sec.sectionError, /Claude/)
  } finally {
    m1.cleanup()
  }

  // Part B: unmount while setOwnAiActive is in flight -> still emits awd:ai-config-changed and still calls clear
  events.length = 0
  let resolveSwitch
  const cleared = []
  const m2 = mountOwnAiSection({
    host: {
      ownAi: {
        status: async () => ({ ok: true, accounts: { claude: { saved: true } }, legacy: 'none' }),
        clear: async (p) => { cleared.push(p); return { ok: true, accounts: { claude: { saved: false } }, legacy: 'none', delivered: true } },
      },
    },
    getOwnAiAccount: async () => ({ active: 'claude', ready: true, accounts: { claude: { model: 'm1', auxModel: '', models: [] } } }),
    setOwnAiActive: () => new Promise((r) => { resolveSwitch = () => r({ active: null, ready: true, accounts: {} }) }),
    saveOwnAiModels: async () => ({ active: null, ready: true, accounts: {} }),
  })
  await new Promise((r) => setTimeout(r, 15))
  const pendingRemove = m2.sec.onRemoveProvider({ provider: 'claude', switchTo: null })
  for (let i = 0; i < 50 && !resolveSwitch; i++) await new Promise((r) => setTimeout(r, 1))
  // User navigates away before switch resolves
  m2.cleanup()
  resolveSwitch()
  await pendingRemove
  assert.ok(events.includes('awd:ai-config-changed'), 'must emit awd:ai-config-changed even after unmount once switch succeeded')
  assert.deepEqual(cleared, ['claude'], 'must still clear the confirmed key even after unmount once switch succeeded')
  delete globalThis.uni
})

test('Review #4 & #5: custom unchanged URL saves model without re-entering key, preserves auxModel, and emits config-changed when active', async () => {
  const events = []
  const calls = []
  globalThis.uni = { showToast: () => {}, $emit: (ev) => events.push(ev) }
  const m = mountOwnAiSection({
    host: {
      ownAi: {
        status: async () => ({ ok: true, accounts: { custom: { saved: true, baseUrl: 'https://api.example.com/v1' } }, legacy: 'none' }),
        save: async (p, payload) => {
          calls.push(['ipc:save', p, payload.baseUrl])
          return { ok: true, accounts: { custom: { saved: true, baseUrl: payload.baseUrl } }, legacy: 'none', delivered: true }
        },
        clear: async () => ({ ok: true, accounts: {}, legacy: 'none', delivered: true }),
      },
    },
    getOwnAiAccount: async () => ({
      active: 'custom',
      ready: true,
      accounts: {
        custom: { model: 'old-model', auxModel: 'keep-this-aux', askOnly: false, models: [] },
      },
    }),
    setOwnAiActive: async () => ({ active: 'custom', ready: true, accounts: {} }),
    saveOwnAiModels: async (p, payload) => {
      calls.push(['http:models', p, payload.model, payload.auxModel])
      return {
        active: 'custom',
        ready: true,
        accounts: { custom: { model: payload.model, auxModel: payload.auxModel, askOnly: false, models: [] } },
      }
    },
  })
  try {
    await new Promise((r) => setTimeout(r, 15))
    // #4: key already saved with same URL -> blank key + keyUnchanged=true skips host.ownAi.save and only calls saveOwnAiModels
    await m.sec.onSaveProvider({
      provider: 'custom',
      apiKey: '',
      baseUrl: 'https://api.example.com/v1',
      model: 'new-model',
      keyUnchanged: true,
      clearDraft: () => {},
    })
    assert.deepEqual(calls, [['http:models', 'custom', 'new-model', 'keep-this-aux']], 'must skip ipc:save and preserve existing auxModel')
    assert.ok(events.includes('awd:ai-config-changed'), 'saving active custom provider must emit awd:ai-config-changed')

    // #5: replacing active custom provider with new URL/key still preserves auxModel and emits awd:ai-config-changed
    calls.length = 0
    events.length = 0
    await m.sec.onSaveProvider({
      provider: 'custom',
      apiKey: '',
      baseUrl: 'http://127.0.0.1:11434',
      model: 'qwen3:8b',
      keyUnchanged: false,
      clearDraft: () => {},
    })
    assert.deepEqual(calls, [
      ['ipc:save', 'custom', 'http://127.0.0.1:11434'],
      ['http:models', 'custom', 'qwen3:8b', 'keep-this-aux'],
    ])
    assert.ok(events.includes('awd:ai-config-changed'), 'replacing active custom provider must broadcast awd:ai-config-changed')
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('Extra #1 & #2: non-active removal requires confirmation; active removal starts unselected and disables confirm until picked', async () => {
  const dom = sharedDom
  const root = dom.window.document.createElement('div')
  dom.window.document.body.appendChild(root)
  const RowComp = compileSfcComponent('components/admin/OwnAiAccountRow.vue', {
    DEFAULT_OLLAMA_BASE_URL,
    completeOllamaBaseUrl,
    PROVIDER_FIXED_NAMES: { deepseek: 'DeepSeek', claude: 'Claude', openai: 'OpenAI', openrouter: 'OpenRouter' },
    desktopCodeToErrorKey,
    formatPlanResetTime,
    isLoopbackBaseUrl,
    normalizeBaseUrl,
    validateOwnAiDraft,
  })
  const removed = []
  const rowState = Vue.reactive({
    row: { id: 'claude', provider: 'claude', isOfficial: false, saved: true, active: false, canSwitch: true, problem: '', baseUrl: '', askOnly: false, regionRestricted: true, model: '', auxModel: '', models: [] },
  })
  const app = Vue.createApp({
    render() {
      return Vue.h(RowComp, {
        ref: 'rowComp',
        row: rowState.row,
        replacementTargets: [{ provider: null, id: 'official' }, { provider: 'deepseek', id: 'deepseek' }],
        onRemove: (p) => removed.push(p),
      })
    },
  })
  app.config.globalProperties.$t = (k) => k
  app.config.warnHandler = () => {}
  const vm = app.mount(root)
  const rowVm = vm.$refs.rowComp

  // Extra #1: clicking remove on non-active account must NOT emit immediately — shows confirmation bar first
  rowVm.onRemoveTap()
  await Vue.nextTick()
  assert.equal(removed.length, 0, 'non-active remove must require confirmation step')
  const confirmBtn = root.querySelector('[data-own-ai-action="confirm-remove"]')
  assert.ok(confirmBtn, 'confirmation button must appear for non-active account removal')
  rowVm.confirmRemoveInactive()
  assert.equal(removed.length, 1)
  assert.equal(removed[0].provider, 'claude')

  // Extra #2: clicking remove on active account must NOT pre-select a target, and confirm stays disabled until picked
  removed.length = 0
  rowState.row.active = true
  await Vue.nextTick()
  rowVm.onRemoveTap()
  await Vue.nextTick()
  assert.equal(rowVm.selectedReplacement, undefined, 'active removal must start with no replacement selected')
  const activeConfirmBtn = root.querySelector('[data-own-ai-action="confirm-remove-active"]')
  assert.ok(activeConfirmBtn, 'active remove confirm button must render')
  assert.equal(activeConfirmBtn.disabled, true, 'confirm button must be disabled until user selects a replacement')
  rowVm.confirmRemoveActive()
  assert.equal(removed.length, 0, 'confirmRemoveActive must no-op when no target selected')
  // Now user explicitly selects Official AI (null)
  rowVm.selectedReplacement = null
  await Vue.nextTick()
  assert.equal(activeConfirmBtn.disabled, false, 'confirm button must enable once a target is picked')
  rowVm.confirmRemoveActive()
  assert.equal(removed.length, 1)
  assert.equal(removed[0].switchTo, null)

  app.unmount()
  root.remove()
})

test('Review #6 & Extra #4: own-account auto-model never overwrites official ai_selected_model, follows Settings changes, and loadAiProvider failure keeps previous state', async () => {
  const chat = readSrc('components/ChatInterface.vue')
  const persistSrc = chat.slice(chat.indexOf("    const MODEL_STORAGE_KEY = 'ai_selected_model'"), chat.indexOf('    // 按厂商分组'))
  const selectSrc = chat.slice(chat.indexOf('    const pendingModel = ref(null)'), chat.indexOf('    let aiRefreshGeneration = 0'))
  const loadCatalogSrc = chat.slice(chat.indexOf('    const loadModelCatalog ='), chat.indexOf('    // Agent Mode Selection'))
  const loadProviderSrc = chat.slice(chat.indexOf('    const loadAiProvider ='), chat.indexOf('    // Persistent chats survive'))

  const storage = new Map([['ai_selected_model', 'auto']])
  const emitted = []
  const uniStub = {
    getStorageSync: (k) => (storage.has(k) ? storage.get(k) : ''),
    setStorageSync: (k, v) => { storage.set(k, v) },
    removeStorageSync: (k) => { storage.delete(k) },
    showToast: () => {},
    $emit: (ev, val) => emitted.push([ev, val]),
  }

  let nextModelsResponse = null
  let nextConfigResponse = null
  const currentModelId = Vue.ref('')
  const availableModels = Vue.ref([])
  const defaultModelId = Vue.ref('')
  const networkRegionBasis = Vue.ref('')
  const modelPriceDisplay = Vue.ref(null)
  const modelsState = Vue.ref('loading')
  const modelsRegionLimited = Vue.ref(false)
  const currentModelName = Vue.computed(() => currentModelId.value)
  const activeProvider = Vue.ref('')
  const ownAccountProvider = Vue.ref('')
  const ownAccountAskOnly = Vue.ref(false)
  const decisionAssistAvailable = Vue.ref(true)
  const contextLimits = Vue.ref({ ...DEFAULT_CONTEXT_LIMITS })
  const currentModeId = Vue.ref('AGENT')
  const isLocalOnlyProvider = Vue.computed(() => activeProvider.value === 'OLLAMA' || ownAccountAskOnly.value)
  const ALL_MODES = [{ id: 'AGENT', name: 'Agent' }, { id: 'ASK', name: 'Ask' }]

  const harnessFn = new Function(
    'uni', 'console', 't', 'fetchAiModels', 'getAiConfig',
    'aiRefreshGeneration', 'aiRefreshDisposed',
    'currentModelId', 'availableModels', 'defaultModelId', 'networkRegionBasis',
    'modelPriceDisplay', 'modelsState', 'modelsRegionLimited', 'currentModelName',
    'modelsSignedOut', 'showRegionNotice', 'announceSavedModelFallback', 'noticeIfNoVision',
    'applyModelSelection', 'activeProvider', 'ownAccountProvider', 'ownAccountAskOnly',
    'decisionAssistAvailable', 'contextLimits', 'DEFAULT_CONTEXT_LIMITS', 'normalizeContextLimits',
    'isLocalOnlyProvider', 'currentModeId', 'selectMode', 'ALL_MODES',
    'ref', 'mayLeaveMainland', 'getCrossBorderConsent',
    `${persistSrc}\n${selectSrc}\n${loadCatalogSrc}\n${loadProviderSrc}\nreturn { loadModelCatalog, selectModel, switchToMainland, pendingModel, loadAiProvider, readPersistedModelId, persistModelId, clearPersistedOwnModelId: typeof clearPersistedOwnModelId === 'function' ? clearPersistedOwnModelId : null }`
  )

  const h = harnessFn(
    uniStub, { log() {}, warn() {}, error() {} }, (k) => k,
    async () => nextModelsResponse,
    async () => {
      if (nextConfigResponse instanceof Error) throw nextConfigResponse
      return nextConfigResponse
    },
    0, false,
    currentModelId, availableModels, defaultModelId, networkRegionBasis,
    modelPriceDisplay, modelsState, modelsRegionLimited, currentModelName,
    modelsSignedOut, showRegionNotice, announceSavedModelFallback, () => {},
    (id) => { currentModelId.value = id },
    activeProvider, ownAccountProvider, ownAccountAskOnly,
    decisionAssistAvailable, contextLimits, DEFAULT_CONTEXT_LIMITS, normalizeContextLimits,
    isLocalOnlyProvider, currentModeId, (m) => { currentModeId.value = m.id }, ALL_MODES,
    Vue.ref, mayLeaveMainland, async () => { throw new Error('an own account never asks for the official consent') }
  )

  // Trigger 1: Official 'auto' -> switch to OpenRouter (shares model id with Official) -> switch back to Official
  nextModelsResponse = {
    defaultModel: 'deepseek/deepseek-v4-pro',
    priceDisplay: { channel: 'byok', basis: 'list', currency: 'USD', factor: 1 },
    models: [
      { id: 'deepseek/deepseek-v4-pro', name: 'DeepSeek V4 Pro', vision: false },
      { id: 'qwen/qwen3.7-flash', name: 'Qwen 3.7 Flash', vision: true },
    ],
  }
  await h.loadModelCatalog(0)
  assert.equal(currentModelId.value, 'deepseek/deepseek-v4-pro')
  assert.equal(storage.get('ai_selected_model'), 'auto', 'byok auto-selection must NOT overwrite official ai_selected_model')

  // Trigger 2: Settings changes own account default model -> open chat updates immediately when user never manually picked one
  nextModelsResponse = {
    defaultModel: 'qwen/qwen3.7-flash',
    priceDisplay: { channel: 'byok', basis: 'list', currency: 'USD', factor: 1 },
    models: [
      { id: 'deepseek/deepseek-v4-pro', name: 'DeepSeek V4 Pro', vision: false },
      { id: 'qwen/qwen3.7-flash', name: 'Qwen 3.7 Flash', vision: true },
    ],
  }
  await h.loadModelCatalog(0)
  assert.equal(currentModelId.value, 'qwen/qwen3.7-flash', 'changing Settings default model must take effect in open chats')

  // Manual pick on byok persists separately from official ai_selected_model
  await h.selectModel({ id: 'deepseek/deepseek-v4-pro', name: 'DeepSeek V4 Pro' })
  assert.equal(storage.get('ai_selected_model'), 'auto', 'manual byok pick must NOT overwrite official ai_selected_model')
  await h.loadModelCatalog(0)
  assert.equal(currentModelId.value, 'deepseek/deepseek-v4-pro', 'manual byok pick survives passive catalog refresh')
  assert.equal(h.pendingModel.value, null)
  // An official consent card left open from before the switch must not put its model into the own account
  h.switchToMainland({ id: 'official/mainland', name: 'Official' })
  assert.equal(currentModelId.value, 'deepseek/deepseek-v4-pro')
  assert.notEqual(storage.get('ai_selected_model'), 'official/mainland')

  // Switch back to Official AI (which also offers deepseek/deepseek-v4-pro) -> restores Official 'auto'!
  nextModelsResponse = {
    defaultModel: 'deepseek/deepseek-v4-pro',
    priceDisplay: { channel: 'platform', basis: 'charged', currency: 'CNY', factor: 1 },
    models: [
      { id: 'deepseek/deepseek-v4-pro', name: 'DeepSeek V4 Pro', vision: false },
    ],
  }
  await h.loadModelCatalog(0)
  assert.equal(currentModelId.value, 'auto', 'switching back to Official AI must restore Official auto choice')

  // Extra #4: loadAiProvider failure keeps previous OWN_ACCOUNT + askOnly state instead of resetting to official
  nextConfigResponse = { activeProvider: 'OWN_ACCOUNT', ownAccountProvider: 'custom', ownAccountAskOnly: true }
  await h.loadAiProvider(0)
  assert.equal(activeProvider.value, 'OWN_ACCOUNT')
  assert.equal(ownAccountProvider.value, 'custom')
  assert.equal(ownAccountAskOnly.value, true)
  assert.equal(currentModeId.value, 'ASK')

  nextConfigResponse = new Error('transient network error')
  await h.loadAiProvider(0)
  assert.equal(activeProvider.value, 'OWN_ACCOUNT', 'loadAiProvider error must keep previous activeProvider')
  assert.equal(ownAccountProvider.value, 'custom', 'loadAiProvider error must keep previous ownAccountProvider')
  assert.equal(ownAccountAskOnly.value, true, 'loadAiProvider error must keep previous ownAccountAskOnly')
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
  assert.equal(zhAdmin.inheritAux, '继承“后台小任务”')
  assert.equal(zhAdmin.subagentModelNote, '留空即继承上面的“后台小任务”。')
  assert.equal(zhAdmin.effectiveDefaultModel, '现在用 {model}')
  assert.equal(zhAdmin.ownAi.regionTag, '服务地区不含中国大陆')
  assert.match(zhAdmin.ownAi.ollamaAskOnlyNote, /只能问答.*不能.*改文件/)
  assert.match(zhAdmin.ownAi.regionRestrictedNote, /中国大陆/)
  assert.match(zhAdmin.ownAi.officialBillingFooter, /联网搜索.*扫描识别.*语音听写.*手机助理.*沟通助手.*客户问答助手/)

  // Region pill stays visible on Claude even after saving a key
  const rowSrc = readSrc('components/admin/OwnAiAccountRow.vue')
  assert.match(rowSrc, /v-if="row\.regionRestricted" class="own-ai-region-pill"/)

  // Rows of the official models card are rendered in admin-official-models.test.mjs
  const adminSrc = readSrc('components/admin/AdminPane.vue')
  assert.ok(adminSrc.includes('this.form.ai.subagentModel = data.ai.subagentModel'), 'existing subagentModel must be preserved')

  // Scope guardrail: no ChatGPT plan or Claude plan sign-in entry in our new UI
  const secSrc = readSrc('components/admin/OwnAiAccountsSection.vue')
  for (const src of [secSrc, rowSrc]) {
    assert.doesNotMatch(src, /ChatGPT\s*套餐|Claude\s*套餐|Sign in with ChatGPT/i)
  }
})

// ---- 4c. Round-2 review regressions (REVIEW-FRONTEND-2.md A–E) ----

const tick = (ms = 0) => new Promise((r) => setTimeout(r, ms))
const snapshot = (active, ready = true) => ({
  active,
  ready,
  accounts: {
    claude: { model: 'm1', auxModel: '', models: [{ id: 'm1', name: 'M1' }, { id: 'm2', name: 'M2' }] },
    deepseek: { model: 'd1', auxModel: '', models: [] },
  },
})
const bothSaved = { claude: { saved: true }, deepseek: { saved: true } }

test('Round 2 A: the backend answers a refused PUT with HTTP 400 + reason; the reason reaches the page', async () => {
  const source = readSrc('services/api.js')
  const start = source.indexOf('export function getOwnAiAccount()')
  const helperStart = source.indexOf('function ownAiReason(')
  const end = source.indexOf('\n}', source.indexOf('export function saveOwnAiModels')) + 2
  assert.ok(start > 0 && helperStart > 0, 'api.js must lift the reason out of the rejected response')
  const body = source.slice(Math.min(start, helperStart), end).replace(/export function/g, 'function')
  // Exactly what request() rejects with on a non-200 answer.
  const request = async () => {
    throw Object.assign(new Error('x'), { status: 400, data: { code: 1, message: 'x', reason: 'not_ready' } })
  }
  const api = new Function('request', 'unwrapEnvelope', `${body}; return { getOwnAiAccount, setOwnAiActive, saveOwnAiModels }`)(request, (r) => r.data)
  for (const call of [() => api.getOwnAiAccount(), () => api.setOwnAiActive('claude'), () => api.saveOwnAiModels('custom', { model: 'm' })]) {
    await assert.rejects(call, (err) => err.reason === 'not_ready' && err.status === 400
      && backendReasonToErrorKey(err.reason) === 'admin.ownAi.errNotReady')
  }
})

test('Round 2 B: an account that became active after "confirm removal" opened is never removed without a chosen replacement', async () => {
  const calls = []
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  let active = 'deepseek'
  const m = mountOwnAiSection({
    host: { ownAi: {
      status: async () => ({ ok: true, accounts: bothSaved, legacy: 'none' }),
      clear: async (p) => { calls.push(`clear:${p}`); return { ok: true, accounts: {}, legacy: 'none', delivered: true } },
    } },
    getOwnAiAccount: async () => snapshot(active),
    setOwnAiActive: async (p) => { calls.push(`active:${p}`); active = p; return snapshot(p) },
    saveOwnAiModels: async () => snapshot(active),
  })
  try {
    await tick(15)
    // Changed elsewhere (another window): the page still believes DeepSeek is active.
    active = 'claude'
    let asked = 0
    await m.sec.onRemoveProvider({ provider: 'claude', switchTo: undefined, onNeedsSwitch: () => { asked++ } })
    assert.equal(asked, 1, 'must ask which account to switch to')
    assert.deepEqual(calls, [], 'must neither switch to Official nor delete the key')
    // Already known as active: same answer.
    await m.sec.onRemoveProvider({ provider: 'claude', switchTo: undefined, onNeedsSwitch: () => { asked++ } })
    assert.equal(asked, 2)
    assert.deepEqual(calls, [])
    // An explicit choice of Official (null) still works.
    await m.sec.onRemoveProvider({ provider: 'claude', switchTo: null })
    assert.deepEqual(calls, ['active:null', 'clear:claude'])
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('Round 2 C: a refresh answered after the user switched does not bring the old account back', async () => {
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  let answerPoll
  let gets = 0
  const m = mountOwnAiSection({
    host: { ownAi: { status: async () => ({ ok: true, accounts: bothSaved, legacy: 'none', delivered: true }) } },
    getOwnAiAccount: () => {
      gets++
      if (gets === 2) return new Promise((r) => { answerPoll = () => r(snapshot('claude', false)) })
      return Promise.resolve(gets === 1 ? snapshot('claude', false) : snapshot(null, true))
    },
    setOwnAiActive: async (p) => snapshot(p, false),
    saveOwnAiModels: async () => snapshot('claude'),
    props: { pollIntervalMs: 10 },
  })
  try {
    for (let i = 0; i < 50 && !answerPoll; i++) await tick(5)
    assert.ok(answerPoll, 'a refresh must be in flight')
    await m.sec.onSwitchProvider(null)
    assert.equal(m.sec.activeProvider, null)
    answerPoll()
    await tick(1)
    assert.equal(m.sec.activeProvider, null, 'the stale answer must be dropped')
    await tick(60)
    assert.equal(m.sec.backendReady, true, 'refreshing continues after a dropped answer')
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('Round 2 C: changing the model and switching account do not run at the same time', async () => {
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  const calls = []
  let finishModel
  const m = mountOwnAiSection({
    host: { ownAi: { status: async () => ({ ok: true, accounts: bothSaved, legacy: 'none' }) } },
    getOwnAiAccount: async () => snapshot('claude'),
    setOwnAiActive: async (p) => { calls.push('active'); return snapshot(p) },
    saveOwnAiModels: () => { calls.push('models'); return new Promise((r) => { finishModel = () => r(snapshot('claude')) }) },
  })
  try {
    await tick(15)
    const saving = m.sec.onPickOwnModel('model', 1)
    await m.sec.onSwitchProvider(null)
    assert.deepEqual(calls, ['models'])
    finishModel()
    await saving
    await m.sec.onSwitchProvider(null)
    assert.deepEqual(calls, ['models', 'active'])
    assert.equal(m.sec.activeProvider, null)
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('Round 2 D: an active account this version does not know is not shown as Official', async () => {
  const rows = buildOwnAiRows({ desktopAccounts: bothSaved, activeProvider: 'chatgpt-plan' })
  assert.equal(rows.some((r) => r.active), false)
  assert.equal(rows[0].canSwitch, true, 'the user can still switch to Official')
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  const m = mountOwnAiSection({
    host: { ownAi: { status: async () => ({ ok: true, accounts: bothSaved, legacy: 'none' }) } },
    getOwnAiAccount: async () => ({ ...snapshot('chatgpt-plan'), activeProblem: 'unknown_provider' }),
    setOwnAiActive: async (p) => snapshot(p),
    saveOwnAiModels: async () => snapshot(null),
  })
  try {
    await tick(15)
    await Vue.nextTick()
    assert.equal(m.sec.rows.some((r) => r.active), false)
    assert.equal(m.root.querySelector('.official-slot'), null, 'Official model pickers belong to Official only')
    assert.match(m.root.textContent, /activeUnsupportedNotice/, 'the page says this account cannot be used here')
    await m.sec.onSwitchProvider(null)
    await Vue.nextTick()
    assert.doesNotMatch(m.root.textContent, /activeUnsupportedNotice/, 'gone once an account is chosen')
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('Round 2 E: "not handed over yet" stays until the desktop says the key arrived', async () => {
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  let delivered = true
  const m = mountOwnAiSection({
    host: { ownAi: {
      status: async () => ({ ok: true, accounts: bothSaved, legacy: 'none', delivered }),
      save: async () => { delivered = false; return { ok: true, accounts: bothSaved, legacy: 'none', delivered } },
    } },
    getOwnAiAccount: async () => snapshot('claude', true),
    setOwnAiActive: async (p) => snapshot(p),
    saveOwnAiModels: async () => snapshot('claude'),
    props: { pollIntervalMs: 10 },
  })
  try {
    await tick(15)
    await m.sec.onSaveProvider({ provider: 'claude', apiKey: 'new-key' })
    await tick(60)
    assert.equal(m.sec.pendingDelivery, true, 'ready=true speaks of the earlier key, not this one')
    delivered = true
    await tick(60)
    assert.equal(m.sec.pendingDelivery, false)
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('Round 2 F: a background refresh does not wipe the model name being typed', async () => {
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  let gets = 0
  const m = mountOwnAiSection({
    host: { ownAi: { status: async () => ({ ok: true, accounts: { custom: { saved: true, baseUrl: 'https://api.example.com/v1' } }, legacy: 'none' }) } },
    getOwnAiAccount: async () => { gets++; return { active: 'custom', ready: false, accounts: { custom: { model: 'old', auxModel: '', models: [] } } } },
    setOwnAiActive: async (p) => snapshot(p),
    saveOwnAiModels: async () => snapshot('custom'),
    props: { pollIntervalMs: 10 },
  })
  try {
    await tick(8)
    assert.equal(m.sec.customModelDraft, 'old')
    m.sec.customModelDraft = 'half-typed'
    const before = gets
    await tick(60)
    assert.ok(gets > before)
    assert.equal(m.sec.customModelDraft, 'half-typed')
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})
