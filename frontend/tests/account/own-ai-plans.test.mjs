// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Unit, security-hygiene, and real Vue component tests for ChatGPT Plan & Claude Plan
// UI, error handling, and plan-scoped Autocomplete preference (dev-board#2863,
// INTERFACE-PLANS.md §§4, 6, PLANS-DECISIONS.md #1–#2).
// Run with: cd frontend && node --test tests/account/own-ai-plans.test.mjs

import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { JSDOM } from 'jsdom'
import { compileScript, compileTemplate, parse as parseSfc } from 'vue/compiler-sfc'

const sharedDom = new JSDOM('<!doctype html><html><body><div id="app"></div></body></html>')
globalThis.window = sharedDom.window
globalThis.document = sharedDom.window.document
globalThis.SVGElement = sharedDom.window.SVGElement
globalThis.Element = sharedDom.window.Element
globalThis.Node = sharedDom.window.Node
const Vue = await import('vue')
const { buildAgentStreamFactory } = await import('../_lib/agent-stream-factory.mjs')

import {
  ALL_OWN_AI_PROVIDERS,
  OWN_AI_PLAN_PROVIDERS,
  OWN_AI_PROVIDERS,
  OWN_AI_ERROR_KEYS,
  isPlanProvider,
  ownAiPlanMeta,
  formatPlanResetTime,
  buildOwnAiRows,
  removalReplacementTargets,
  parseOwnAiError,
  ownAiProviderDisplayName,
  desktopCodeToErrorKey,
  backendReasonToErrorKey,
  isLoopbackBaseUrl,
  normalizeBaseUrl,
  validateOwnAiDraft,
} from '../../src/utils/ownAiAccounts.js'
import {
  readWritingPreferences,
  writeWritingPreferences,
  isOwnAiPlanProvider,
} from '../../src/utils/planAutocompletePreference.js'
import { toUserMessage, ERROR_KEYS } from '../../src/utils/userMessage.js'
import { normalizePriceDisplay } from '../../src/utils/modelPricing.js'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const SRC = path.resolve(HERE, '../../src')
const readSrc = (rel) => fs.readFileSync(path.join(SRC, rel), 'utf8')
const tick = (ms = 0) => new Promise((r) => setTimeout(r, ms))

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
  const scriptSrc = descriptor.script.content
    .replace(/^\s*import[\s\S]*?from\s+['"][^'"]+['"]\s*;?\s*$/gm, '')
    .replace(/export\s+default\s+/, 'return ')
  const comp = new Function(...Object.keys(deps), scriptSrc)(...Object.values(deps))
  comp.render = render
  return comp
}

// Load real zh-CN translations so UI assertions check actual plain-language copy
const zhAdmin = new Function(readSrc('locales/zh-CN/admin.js').replace(/^\s*export\s+default\s*/m, 'return '))()
const zhErrors = new Function(readSrc('locales/zh-CN/errors.js').replace(/^\s*export\s+default\s*/m, 'return '))()
const zhChat = new Function(readSrc('locales/zh-CN/chat.js').replace(/^\s*export\s+default\s*/m, 'return '))()
const zhCommon = new Function(readSrc('locales/zh-CN/common.js').replace(/^\s*export\s+default\s*/m, 'return '))()
const enAdmin = new Function(readSrc('locales/en-US/admin.js').replace(/^\s*export\s+default\s*/m, 'return '))()
const enChat = new Function(readSrc('locales/en-US/chat.js').replace(/^\s*export\s+default\s*/m, 'return '))()

function translateZh(key, params = {}) {
  const parts = String(key).split('.')
  let cur = parts[0] === 'admin' ? zhAdmin : parts[0] === 'errors' ? zhErrors : parts[0] === 'chat' ? zhChat : parts[0] === 'common' ? zhCommon : null
  for (let i = 1; cur && i < parts.length; i++) cur = cur[parts[i]]
  if (typeof cur !== 'string') return key
  return cur.replace(/\{(\w+)\}/g, (_, k) => (params && params[k] != null ? String(params[k]) : `{${k}}`))
}

function translateEn(key, params = {}) {
  const parts = String(key).split('.')
  let cur = parts[0] === 'admin' ? enAdmin : parts[0] === 'chat' ? enChat : null
  for (let i = 1; cur && i < parts.length; i++) cur = cur[parts[i]]
  if (typeof cur !== 'string') return key
  return cur.replace(/\{(\w+)\}/g, (_, k) => (params && params[k] != null ? String(params[k]) : `{${k}}`))
}

function mountPlansSection({ host, getOwnAiAccount, setOwnAiActive, saveOwnAiModels, saveOwnAiPlanAutocomplete = async (enabled) => ({ ...await getOwnAiAccount(), planAutocompleteEnabled: enabled }), props = {}, t = translateZh, cnPlans = true }) {
  const dom = sharedDom
  const root = dom.window.document.createElement('div')
  dom.window.document.body.appendChild(root)
  const RowComp = compileSfcComponent('components/admin/OwnAiAccountRow.vue', {
    DEFAULT_OLLAMA_BASE_URL: 'http://127.0.0.1:11434',
    PROVIDER_FIXED_NAMES: { deepseek: 'DeepSeek', claude: 'Claude', openai: 'OpenAI', openrouter: 'OpenRouter' },
    desktopCodeToErrorKey,
    formatPlanResetTime,
    isLoopbackBaseUrl,
    normalizeBaseUrl,
    validateOwnAiDraft,
  })
  const AwdSelectStub = { name: 'AwdSelect', props: ['range', 'value', 'disabled'], template: '<div />' }
  const AwdSwitchStub = {
    name: 'AwdSwitch',
    props: ['checked'],
    emits: ['change'],
    template: '<button type="button" class="stub-switch" :aria-checked="String(!!checked)" @click="$emit(\'change\', !checked)">{{ checked ? "ON" : "OFF" }}</button>',
  }
  const SectionComp = compileSfcComponent('components/admin/OwnAiAccountsSection.vue', {
    CN_PLAN_ACCOUNTS: cnPlans,
    host,
    getOwnAiAccount,
    setOwnAiActive,
    saveOwnAiModels,
    saveOwnAiPlanAutocomplete,
    getCurrentUser: () => ({ id: 'lawyer-42' }),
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
  app.config.globalProperties.$t = t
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

// ---- 1. Pure plan row modeling, metadata, and replacement targets ----

test('buildOwnAiRows places chatgpt-plan and claude-plan right after Official when desktopPlans is present', () => {
  const rows = buildOwnAiRows({
    desktopAccounts: { deepseek: { saved: true } },
    desktopPlans: {
      'chatgpt-plan': {
        program: 'ok',
        version: '0.120.0',
        signedIn: true,
        signingIn: false,
        email: 'lawyer@firm.example',
        planName: 'plus',
        lastError: '',
      },
      'claude-plan': {
        program: 'outdated',
        version: '1.0.5',
        programPath: '/opt/homebrew/bin/claude',
        signedIn: false,
        signingIn: false,
        lastError: '',
      },
    },
    backendAccounts: {
      'chatgpt-plan': {
        model: 'gpt-5.4',
        auxModel: '',
        askOnly: false,
        models: [{ id: 'gpt-5.4', name: 'GPT-5.4', vision: true }],
        usageLimited: true,
        usageLimitResetAt: 4102444800,
      },
      'claude-plan': { model: 'claude-sonnet-4-6', auxModel: '', askOnly: false, models: [] },
      deepseek: { model: 'deepseek-v4-pro', auxModel: '', askOnly: false, models: [] },
    },
    activeProvider: 'chatgpt-plan',
    ready: true,
    activeKnown: true,
  })

  assert.deepEqual(rows.map((r) => r.id), ['official', 'chatgpt-plan', 'claude-plan', ...OWN_AI_PROVIDERS])
  const gpt = rows.find((r) => r.id === 'chatgpt-plan')
  assert.equal(gpt.isPlan, true)
  assert.equal(gpt.active, true)
  assert.equal(gpt.signedIn, true)
  assert.equal(gpt.email, 'lawyer@firm.example')
  assert.equal(gpt.planName, 'plus')
  assert.equal(gpt.programName, 'Codex')
  assert.equal(gpt.installUrl, 'https://developers.openai.com/codex/cli')
  assert.equal(gpt.regionRestricted, true)
  assert.equal(gpt.usageLimited, true)
  assert.equal(gpt.usageLimitResetAt, 4102444800)

  const claude = rows.find((r) => r.id === 'claude-plan')
  assert.equal(claude.isPlan, true)
  assert.equal(claude.program, 'outdated')
  assert.equal(claude.programPath, '/opt/homebrew/bin/claude')
  assert.equal(claude.minVersion, '2.1.355')
  assert.equal(claude.canSwitch, false)
  assert.equal(claude.installUrl, 'https://code.claude.com/docs/en/setup')

  // Signed-in ready plans are offered as replacement targets when removing another active provider
  const targets = removalReplacementTargets({
    desktopAccounts: { deepseek: { saved: true } },
    desktopPlans: {
      'chatgpt-plan': { program: 'ok', signedIn: true, signingIn: false },
      'claude-plan': { program: 'not_installed', signedIn: false, signingIn: false },
    },
    backendAccounts: {},
    removingProvider: 'deepseek',
  })
  assert.deepEqual(targets, [
    { provider: null, id: 'official' },
    { provider: 'chatgpt-plan', id: 'chatgpt-plan' },
  ])
})

test('isPlanProvider, ownAiPlanMeta, and desktopCodeToErrorKey cover all plan states', () => {
  assert.equal(isPlanProvider('chatgpt-plan'), true)
  assert.equal(isPlanProvider('claude-plan'), true)
  assert.equal(isPlanProvider('openai'), false)
  assert.equal(ownAiPlanMeta('chatgpt-plan').programName, 'Codex')
  assert.equal(ownAiPlanMeta('claude-plan').programName, 'Claude Code')
  assert.equal(ownAiPlanMeta('deepseek'), null)

  for (const code of ['not_installed', 'outdated', 'broken', 'signed_out', 'sign_in_failed', 'sign_in_timeout', 'status_check_failed', 'busy']) {
    assert.match(desktopCodeToErrorKey(code), /^admin\.ownAi\.errPlan/)
  }
  for (const reason of ['signed_out', 'not_installed', 'outdated', 'broken']) {
    assert.match(backendReasonToErrorKey(reason), /^admin\.ownAi\.errPlan/)
  }
})

// ---- 2. Settings UI: all plan states, plain copy, sign-in polling, no auto-switch, active sign-out ----

test('Settings keeps the original plan on add and sends the chosen profile only after a separate click', async () => {
  const calls = []
  const toasts = []
  globalThis.uni = { showToast: item => toasts.push(item.title), $emit: () => {} }
  const provider = 'chatgpt-plan'
  const plan = { program: 'ok', signedIn: true, email: 'first@example.test' }
  const snapshot = () => ({ ok: true, delivered: true, plans: { [provider]: structuredClone(plan) } })
  const m = mountPlansSection({
    host: { ownAi: {
      status: async () => snapshot(),
      planSignIn: async (p, add) => {
        calls.push([p, add])
        plan.signingIn = true
        return snapshot()
      },
      planRecheck: async () => assert.fail('unexpected recheck'),
      planSwitchProfile: async (p, id) => {
        calls.push([p, id])
        plan.email = 'second@example.test'
        plan.profiles.forEach(profile => { profile.selected = profile.id === id })
        return snapshot()
      },
    } },
    getOwnAiAccount: async () => ({ active: null, ready: true, accounts: {} }),
  })
  const tap = async action => {
    m.root.querySelector(`[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="${action}"]`)
      .dispatchEvent(new sharedDom.window.Event('tap', { bubbles: true }))
    await tick(15)
  }
  try {
    await tick(15)
    await tap('plan-add')
    assert.equal(calls.length, 0)
    await tap('plan-start-signin')
    plan.signingIn = false
    m.sec.applyDesktopSnapshot(snapshot())
    assert.equal(toasts.length, 0, 'cancelling an addition is not a successful sign-in')
    plan.profiles = [{ id: 'default', selected: true, number: 1 }, { id: 'next', number: 2, email: 'second@example.test' }]
    m.sec.applyDesktopSnapshot(snapshot())
    await Vue.nextTick()
    assert.deepEqual(calls, [[provider, true]])
    await tap('plan-switch-profile')
    assert.deepEqual(calls, [[provider, true], [provider, 'next']])
    assert.equal(m.sec.desktopPlans[provider].email, 'second@example.test')
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('Plan rows render plain zh-CN copy with zero banned jargon across not_installed, outdated, broken, signingIn, signedIn, usageLimited', async () => {
  const openedUrls = []
  let recheckCalls = 0
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  const planState = {
    'chatgpt-plan': { program: 'not_installed', signedIn: false, signingIn: false, lastError: '' },
    'claude-plan': { program: 'outdated', version: '1.2.3', programPath: '/usr/local/bin/claude', signedIn: false, signingIn: false, lastError: '' },
  }
  const m = mountPlansSection({
    host: {
      shell: { openExternal: (u) => openedUrls.push(u) },
      ownAi: {
        status: async () => ({ ok: true, accounts: {}, plans: structuredClone(planState), legacy: 'none', delivered: true }),
        planRecheck: async (p) => { recheckCalls++; return { ok: true, plans: structuredClone(planState) } },
      },
    },
    getOwnAiAccount: async () => ({ active: null, ready: true, accounts: {} }),
    setOwnAiActive: async (p) => ({ active: p, ready: true, accounts: {} }),
    saveOwnAiModels: async () => ({ active: null, ready: true, accounts: {} }),
  })
  try {
    await tick(15)
    await Vue.nextTick()

    const fullText = m.root.textContent
    assert.ok(fullText.includes('ChatGPT 套餐'))
    assert.ok(fullText.includes('Claude 套餐'))
    assert.ok(fullText.includes('未安装官方程序'))
    assert.ok(fullText.includes('官方安装页'))
    assert.ok(fullText.includes('重新检查'))
    assert.ok(fullText.includes('/usr/local/bin/claude'), 'outdated guide must show found path')
    assert.doesNotMatch(fullText, /\b(CLI|PATH|app-server)\b/, 'Settings UI must never contain jargon CLI/PATH/app-server')

    // Click official install page link -> allowlisted URL opened
    const installBtn = m.root.querySelector('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="plan-install-link"]')
    installBtn.dispatchEvent(new sharedDom.window.Event('tap', { bubbles: true }))
    await Vue.nextTick()
    assert.deepEqual(openedUrls, ['https://developers.openai.com/codex/cli'])

    // Click recheck -> invokes host.ownAi.planRecheck
    const recheckBtn = m.root.querySelector('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="plan-recheck"]')
    recheckBtn.dispatchEvent(new sharedDom.window.Event('tap', { bubbles: true }))
    await tick(15)
    assert.equal(recheckCalls, 1)
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('Plan sign-in opens disclosure, polls every planPollIntervalMs, stops when signed in, and NEVER auto-switches', async () => {
  const events = []
  let statusCalls = 0
  let signInCalls = 0
  globalThis.uni = { showToast: () => {}, $emit: (ev) => events.push(ev) }

  const planState = {
    'chatgpt-plan': { program: 'ok', version: '0.120.0', signedIn: false, signingIn: false, lastError: '' },
    'claude-plan': { program: 'not_installed', signedIn: false, signingIn: false, lastError: '' },
  }

  const m = mountPlansSection({
    host: {
      ownAi: {
        status: async () => {
          statusCalls++
          if (planState['chatgpt-plan'].signingIn && statusCalls >= 4) {
            planState['chatgpt-plan'] = {
              program: 'ok',
              version: '0.120.0',
              signedIn: true,
              signingIn: false,
              email: 'test-lawyer@example.com',
              planName: 'pro',
              lastError: '',
            }
          }
          return { ok: true, accounts: {}, plans: structuredClone(planState), legacy: 'none', delivered: true }
        },
        planSignIn: async (p) => {
          signInCalls++
          planState[p].signingIn = true
          return { ok: true, plans: structuredClone(planState) }
        },
        planCancelSignIn: async (p) => {
          planState[p].signingIn = false
          return { ok: true, plans: structuredClone(planState) }
        },
      },
    },
    getOwnAiAccount: async () => ({ active: null, ready: true, accounts: {} }),
    setOwnAiActive: async (p) => ({ active: p, ready: true, accounts: {} }),
    saveOwnAiModels: async () => ({ active: null, ready: true, accounts: {} }),
    props: { planPollIntervalMs: 15, pollIntervalMs: 60000 },
  })
  try {
    await tick(15)
    await Vue.nextTick()

    // Click Sign In -> opens disclosure panel first (does NOT start browser sign-in yet)
    const openBtn = m.root.querySelector('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="plan-open-signin"]')
    openBtn.dispatchEvent(new sharedDom.window.Event('tap', { bubbles: true }))
    await Vue.nextTick()
    assert.equal(signInCalls, 0)
    const editorText = m.root.querySelector('[data-own-ai-provider="chatgpt-plan"] .own-ai-editor').textContent
    assert.match(editorText, /中国大陆/)
    assert.match(editorText, /OpenAI/)
    assert.match(editorText, /不收取模型费用/)

    // Click "Sign in in browser" -> calls planSignIn and polls until signedIn=true
    const startBtn = m.root.querySelector('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="plan-start-signin"]')
    startBtn.dispatchEvent(new sharedDom.window.Event('tap', { bubbles: true }))
    await tick(15)
    await Vue.nextTick()
    assert.equal(signInCalls, 1)
    assert.equal(m.sec.anyPlanSigningIn, true)

    // Wait for polling to observe signedIn=true
    await tick(120)
    await Vue.nextTick()
    assert.equal(m.sec.anyPlanSigningIn, false)
    assert.equal(m.sec.activeProvider, null, 'completing sign-in must NEVER auto-switch active account')
    const gptRowText = m.root.querySelector('[data-own-ai-provider="chatgpt-plan"]').textContent
    assert.ok(gptRowText.includes('test-lawyer@example.com'))
    assert.ok(gptRowText.includes('Pro'))

    // Confirm polling stopped after sign-in finished
    const callsAfterDone = statusCalls
    await tick(60)
    assert.equal(statusCalls, callsAfterDone, 'plan sign-in polling must stop once signedIn=true')
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('Active plan sign-out switches active first, emits awd:ai-config-changed, then calls planSignOut; partial failure explains both accounts', async () => {
  const calls = []
  const events = []
  globalThis.uni = { showToast: () => {}, $emit: (ev) => events.push(ev) }
  let active = 'chatgpt-plan'
  let failSignOut = false
  const planState = {
    'chatgpt-plan': { program: 'ok', version: '0.120.0', signedIn: true, signingIn: false, email: 'a@b.example', planName: 'plus', lastError: '' },
    'claude-plan': { program: 'ok', version: '2.1.0', signedIn: false, signingIn: false, lastError: '' },
  }

  const m = mountPlansSection({
    host: {
      ownAi: {
        status: async () => ({ ok: true, accounts: { deepseek: { saved: true } }, plans: structuredClone(planState), legacy: 'none', delivered: true }),
        planSignOut: async (p) => {
          calls.push(`ipc:planSignOut:${p}`)
          if (failSignOut) return { ok: false, code: 'sign_in_failed' }
          planState[p].signedIn = false
          return { ok: true, plans: structuredClone(planState) }
        },
      },
    },
    getOwnAiAccount: async () => ({
      active,
      ready: true,
      accounts: {
        'chatgpt-plan': { model: 'gpt-5.4', auxModel: '', models: [{ id: 'gpt-5.4', name: 'GPT-5.4', vision: true }] },
        deepseek: { model: 'deepseek-v4-pro', auxModel: '', models: [] },
      },
    }),
    setOwnAiActive: async (p) => {
      calls.push(`http:active:${p ?? 'official'}`)
      active = p || null
      return { active, ready: true, accounts: {} }
    },
    saveOwnAiModels: async () => ({ active, ready: true, accounts: {} }),
  })
  try {
    await tick(15)
    await Vue.nextTick()

    // Happy path: active plan sign-out switches first, then signs out
    await m.sec.onRemoveProvider({ provider: 'chatgpt-plan', switchTo: 'deepseek' })
    assert.deepEqual(calls, ['http:active:deepseek', 'ipc:planSignOut:chatgpt-plan'])
    assert.ok(events.includes('awd:ai-config-changed'))

    // Partial failure: switch succeeds, planSignOut fails -> errPlanSignOutPartial naming both accounts
    calls.length = 0
    active = 'chatgpt-plan'
    planState['chatgpt-plan'].signedIn = true
    failSignOut = true
    await m.sec.onRemoveProvider({ provider: 'chatgpt-plan', switchTo: null })
    assert.deepEqual(calls, ['http:active:official', 'ipc:planSignOut:chatgpt-plan'])
    assert.ok(m.sec.sectionError.includes('官方 AI') && m.sec.sectionError.includes('ChatGPT 套餐'))
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

// ---- 3. PLANS-DECISIONS #1: Plan-scoped Autocomplete switch (default OFF, isolated from Official/API-key) ----

test('planAutocompletePreference defaults planEnabled=false while keeping Official/API-key enabled=true and separate', () => {
  const store = new Map()
  const storage = {
    get: (k) => (store.has(k) ? store.get(k) : null),
    set: (k, v) => store.set(k, v),
  }

  assert.equal(isOwnAiPlanProvider('chatgpt-plan'), true)
  assert.equal(isOwnAiPlanProvider('claude-plan'), true)
  assert.equal(isOwnAiPlanProvider('deepseek'), false)
  assert.equal(isOwnAiPlanProvider(null), false)

  // Fresh user: Official/API-key ON, Plan OFF
  const initialStd = readWritingPreferences(storage, 'u-100', { isPlan: false })
  const initialPlan = readWritingPreferences(storage, 'u-100', { isPlan: true })
  assert.equal(initialStd.enabled, true)
  assert.equal(initialPlan.enabled, false)
  assert.equal(initialPlan.planEnabled, false)
  assert.equal(initialPlan.standardEnabled, true)

  // Turn ON plan autocomplete -> Official preference stays untouched
  writeWritingPreferences(storage, 'u-100', { planEnabled: true }, { isPlan: true })
  const afterPlanOn = readWritingPreferences(storage, 'u-100', { isPlan: true })
  assert.equal(afterPlanOn.enabled, true)
  assert.equal(afterPlanOn.planEnabled, true)
  assert.equal(afterPlanOn.standardEnabled, true)

  // Turn OFF Official autocomplete -> Plan preference stays untouched
  writeWritingPreferences(storage, 'u-100', { enabled: false }, { isPlan: false })
  const stdAfter = readWritingPreferences(storage, 'u-100', { isPlan: false })
  const planAfter = readWritingPreferences(storage, 'u-100', { isPlan: true })
  assert.equal(stdAfter.enabled, false)
  assert.equal(planAfter.enabled, true)
  assert.equal(planAfter.planEnabled, true)
})

test('OwnAiAccountsSection shows Autocomplete switch in Models card ONLY when a plan is active, default OFF, persists planEnabled', async () => {
  const store = new Map()
  const events = []
  globalThis.uni = {
    showToast: () => {},
    $emit: (ev) => events.push(ev),
    getStorageSync: (k) => (store.has(k) ? store.get(k) : null),
    setStorageSync: (k, v) => store.set(k, v),
  }

  let active = 'chatgpt-plan'
  const m = mountPlansSection({
    host: {
      ownAi: {
        status: async () => ({
          ok: true,
          accounts: { deepseek: { saved: true } },
          plans: {
            'chatgpt-plan': { program: 'ok', version: '0.120.0', signedIn: true, signingIn: false },
            'claude-plan': { program: 'not_installed', signedIn: false, signingIn: false },
          },
          legacy: 'none',
          delivered: true,
        }),
      },
    },
    getOwnAiAccount: async () => ({
      active,
      ready: true,
      accounts: {
        'chatgpt-plan': { model: 'gpt-5.4', auxModel: '', models: [{ id: 'gpt-5.4', name: 'GPT-5.4', vision: true }] },
        deepseek: { model: 'deepseek-v4-pro', auxModel: '', models: [{ id: 'deepseek-v4-pro', name: 'DeepSeek V4 Pro', vision: false }] },
      },
    }),
    setOwnAiActive: async (p) => { active = p || null; return { active, ready: true, accounts: {
      'chatgpt-plan': { model: 'gpt-5.4', auxModel: '', models: [{ id: 'gpt-5.4', name: 'GPT-5.4', vision: true }] },
      deepseek: { model: 'deepseek-v4-pro', auxModel: '', models: [{ id: 'deepseek-v4-pro', name: 'DeepSeek V4 Pro', vision: false }] },
    } } },
    saveOwnAiModels: async () => ({ active, ready: true, accounts: {} }),
  })
  try {
    await tick(15)
    await Vue.nextTick()

    const autoRow = m.root.querySelector('[data-own-ai-plan-autocomplete]')
    assert.ok(autoRow, 'Autocomplete switch row must appear when a plan is active')
    assert.match(autoRow.textContent, /自动补全/)
    assert.match(autoRow.textContent, /每次停笔都会占用套餐用量/)
    const sw = autoRow.querySelector('.stub-switch')
    assert.equal(sw.getAttribute('aria-checked'), 'false', 'plan autocomplete must default to OFF')

    // Toggle ON -> persists planEnabled=true and broadcasts awd:writing-preferences-changed
    sw.click()
    await tick(5)
    assert.equal(sw.getAttribute('aria-checked'), 'true')
    const memStorage = { get: (k) => store.get(k), set: (k, v) => store.set(k, v) }
    assert.equal(readWritingPreferences(memStorage, 'lawyer-42', { isPlan: true }).planEnabled, true)
    assert.equal(readWritingPreferences(memStorage, 'lawyer-42', { isPlan: false }).enabled, true)
    assert.ok(events.includes('awd:writing-preferences-changed'))

    // Switch to DeepSeek (API key) -> plan autocomplete switch disappears
    await m.sec.onSwitchProvider('deepseek')
    await Vue.nextTick()
    assert.equal(m.root.querySelector('[data-own-ai-plan-autocomplete]'), null)
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

// ---- 4. Item 5: Plan error parsing, SSE priority, AwdInlineError install link, modelPricing & Chat UI ----

test('Plan errors (signed_out, usage_limit[@unixSec], not_installed, outdated, broken) beat official balanceLow/402/429 and never trigger Top Up or leak secrets/emails', () => {
  const secretEmail = 'confidential-lawyer@firm.example'
  const secretToken = 'eyJhbGciOiJSUzI1NiJ9.secret-jwt-payload.signature'
  const cases = [
    ['chatgpt-plan', 'signed_out', 'ownAiPlanSignedOut', 'ChatGPT 套餐', 'openAiSettings', 'switchAccount', ''],
    ['claude-plan', 'signed_out', 'ownAiPlanSignedOut', 'Claude 套餐', 'openAiSettings', 'switchAccount', ''],
    ['chatgpt-plan', 'usage_limit', 'ownAiPlanUsageLimit', 'ChatGPT 套餐', 'retry', 'switchAccount', ''],
    ['claude-plan', 'usage_limit@1798650000', 'ownAiPlanUsageLimitUntil', 'Claude 套餐', 'retry', 'switchAccount', ''],
    ['chatgpt-plan', 'not_installed', 'ownAiPlanNotInstalled', 'ChatGPT 套餐', 'openAiSettings', 'switchAccount', 'https://developers.openai.com/codex/cli'],
    ['claude-plan', 'outdated', 'ownAiPlanOutdated', 'Claude 套餐', 'openAiSettings', 'switchAccount', 'https://code.claude.com/docs/en/setup'],
    ['chatgpt-plan', 'broken', 'ownAiPlanBroken', 'ChatGPT 套餐', 'openAiSettings', 'switchAccount', 'https://developers.openai.com/codex/cli'],
  ]

  for (const [provider, reasonRaw, expectedKey, expectedProvider, expectedAction, expectedSecondary, expectedUrl] of cases) {
    const raw = `Stream Error: AI_OWN_ACCOUNT:${provider}:${reasonRaw}: ${secretEmail} Bearer ${secretToken} [AI_NOTICE:balanceLow]`
    const parsed = parseOwnAiError(raw)
    assert.ok(parsed, raw)
    const msg = toUserMessage(raw, { translate: translateZh })
    assert.equal(msg.key, expectedKey, raw)
    assert.ok(ERROR_KEYS.includes(msg.key))
    assert.ok(OWN_AI_ERROR_KEYS.includes(msg.key))
    assert.equal(msg.params.provider, expectedProvider, raw)
    assert.equal(msg.action, expectedAction, raw)
    assert.equal(msg.secondaryAction, expectedSecondary, raw)
    assert.notEqual(msg.action, 'topUp', 'plan error must NEVER trigger official Top Up')
    assert.equal(msg.installUrl || '', expectedUrl)
    assert.ok(!msg.detail.includes(secretToken), 'JWT/Bearer token must be redacted from detail')
    if (reasonRaw.includes('@')) {
      assert.ok(msg.params.resetAt && !msg.params.resetAt.includes('1798650000'), 'resetAt must be formatted human time')
    }
    const rendered = translateZh('errors.' + msg.key, msg.params)
    assert.doesNotMatch(rendered, /\b(CLI|PATH|app-server)\b/, `rendered error must avoid jargon: ${rendered}`)
    assert.ok(!rendered.includes(secretEmail), 'user-facing error message must never include email')
  }
})

test('useAgentStream handles SSE error for AI_OWN_ACCOUNT:chatgpt-plan:usage_limit@1798650000 before official quota/402/429', () => {
  const stream = buildAgentStreamFactory({
    expose: 'handleEvent, currentAssistantBubble, bubbles',
    t: translateZh,
  })
  const bubble = Vue.reactive({ id: 'p1', role: 'assistant', content: '', status: 'streaming', thinking: { status: 'idle', content: '' }, processes: [], errorNotice: null })
  stream.bubbles.value.push(bubble)
  stream.currentAssistantBubble.value = bubble

  stream.handleEvent('error', JSON.stringify({
    code: 429,
    reason: 'no_credits',
    message: 'Stream Error: AI_OWN_ACCOUNT:chatgpt-plan:usage_limit@1798650000: quota exceeded [AI_NOTICE:balanceLow]',
  }))
  assert.ok(bubble.errorNotice)
  assert.equal(bubble.errorNotice.key, 'ownAiPlanUsageLimitUntil')
  assert.equal(bubble.errorNotice.params.provider, 'ChatGPT 套餐')
  assert.ok(bubble.errorNotice.params.resetAt)
  assert.equal(bubble.errorNotice.action, 'retry')
  assert.equal(bubble.errorNotice.secondaryAction, 'switchAccount')
  assert.notEqual(bubble.errorNotice.action, 'topUp')
})

test('AwdInlineError renders official install link ONLY for allowlisted URLs and opens via host.shell.openExternal', async () => {
  const root = sharedDom.window.document.createElement('div')
  sharedDom.window.document.body.appendChild(root)
  const opened = []
  const InlineErr = compileSfcComponent('components/AwdInlineError.vue', {
    toUserMessage,
    host: { shell: { openExternal: (u) => opened.push(u) } },
  })
  const errObj = toUserMessage('Stream Error: AI_OWN_ACCOUNT:claude-plan:not_installed: missing', { translate: translateZh })
  const app = Vue.createApp({ render() { return Vue.h(InlineErr, { error: errObj }) } })
  app.config.globalProperties.$t = translateZh
  app.config.warnHandler = () => {}
  app.mount(root)
  await Vue.nextTick()

  const linkBtn = root.querySelector('[role="link"]')
  assert.ok(linkBtn, 'must render Official install page link button')
  assert.equal(linkBtn.textContent.trim(), '官方安装页')
  linkBtn.dispatchEvent(new sharedDom.window.Event('tap', { bubbles: true }))
  assert.deepEqual(opened, ['https://code.claude.com/docs/en/setup'])
  app.unmount()

  // Untrusted URL must NOT render a link button
  const badApp = Vue.createApp({
    render() {
      return Vue.h(InlineErr, {
        error: { key: 'ownAiPlanNotInstalled', action: 'openAiSettings', secondaryAction: 'switchAccount', detail: '', params: {}, installUrl: 'https://evil.example/phish' },
      })
    },
  })
  badApp.config.globalProperties.$t = translateZh
  badApp.config.warnHandler = () => {}
  badApp.mount(root)
  await Vue.nextTick()
  assert.equal(root.querySelector('[role="link"]'), null, 'non-allowlisted installUrl must never render a link')
  badApp.unmount()
  root.remove()
})

test('modelPricing normalizes channel=plan and ChatInterface/ChatMoreMenu hide DecisionAssist & show user-plan cost copy', () => {
  const norm = normalizePriceDisplay({ channel: 'byok', plan: true, basis: 'list', currency: 'USD', factor: 1 })
  assert.equal(norm.channel, 'plan')
  assert.equal(norm.basis, 'list')

  const chatSrc = readSrc('components/ChatInterface.vue')
  assert.match(chatSrc, /isOwnPlanAccount/)
  assert.match(chatSrc, /hideDecisionAssist/)
  assert.match(chatSrc, /turnCostUserPlan/)
  assert.match(chatSrc, /channel === 'byok' \|\| [^;\n]*channel === 'plan'/)

  const moreSrc = readSrc('components/chat/ChatMoreMenu.vue')
  assert.match(moreSrc, /hideDecisionAssist/)
})

// ---- Second review (dev-board#2863) ----
const PLAN_MODELS = { 'chatgpt-plan': { model: 'gpt-5.4', auxModel: '', models: [{ id: 'gpt-5.4', name: 'GPT-5.4', vision: true }] } }
const SIGNED_IN = { program: 'ok', version: '0.177.4', signedIn: true, signingIn: false }
const NOT_INSTALLED = { program: 'not_installed', signedIn: false, signingIn: false }
const desktopStatus = (plans) => ({ ok: true, accounts: {}, plans, legacy: 'none', delivered: true })

function fakeUni() {
  const store = new Map(), events = []
  globalThis.uni = {
    showToast: () => {},
    $emit: (ev) => events.push(ev),
    getStorageSync: (k) => (store.has(k) ? store.get(k) : null),
    setStorageSync: (k, v) => store.set(k, v),
  }
  return { events, planEnabled: () => readWritingPreferences({ get: (k) => store.get(k) }, 'lawyer-42', { isPlan: true }).planEnabled }
}

test('R2: the plan autocomplete switch is saved by the backend first, and stays off with a reason when that fails', async () => {
  const u = fakeUni()
  const sent = []
  let refuse = true
  const m = mountPlansSection({
    host: { ownAi: { status: async () => desktopStatus({ 'chatgpt-plan': SIGNED_IN, 'claude-plan': NOT_INSTALLED }) } },
    getOwnAiAccount: async () => ({ active: 'chatgpt-plan', ready: true, planAutocompleteEnabled: false, accounts: PLAN_MODELS }),
    saveOwnAiPlanAutocomplete: async (enabled) => {
      sent.push(enabled)
      if (refuse) throw new Error('offline')
      return { active: 'chatgpt-plan', ready: true, planAutocompleteEnabled: enabled, accounts: PLAN_MODELS }
    },
  })
  try {
    await tick(15)
    const sw = m.root.querySelector('[data-own-ai-plan-autocomplete] .stub-switch')
    sw.click(); await tick(5)
    assert.equal(sw.getAttribute('aria-checked'), 'false')
    assert.equal(u.planEnabled(), false)
    assert.ok(m.root.textContent.includes(zhAdmin.ownAi.errSwitchFailed))
    refuse = false
    sw.click(); await tick(5)
    assert.deepEqual(sent, [true, true])
    assert.equal(sw.getAttribute('aria-checked'), 'true')
    assert.equal(u.planEnabled(), true)
    assert.ok(!m.root.textContent.includes(zhAdmin.ownAi.errSwitchFailed))
  } finally { m.cleanup(); delete globalThis.uni }
})

test('R2: the backend\'s stored autocomplete choice wins over what this page remembered', async () => {
  const u = fakeUni()
  const m = mountPlansSection({
    host: { ownAi: { status: async () => desktopStatus({ 'chatgpt-plan': SIGNED_IN, 'claude-plan': NOT_INSTALLED }) } },
    getOwnAiAccount: async () => ({ active: 'chatgpt-plan', ready: true, planAutocompleteEnabled: true, accounts: PLAN_MODELS }),
  })
  try {
    await tick(15)
    assert.equal(m.root.querySelector('[data-own-ai-plan-autocomplete] .stub-switch').getAttribute('aria-checked'), 'true')
    assert.equal(u.planEnabled(), true)
    assert.equal(u.events.filter((e) => e === 'awd:writing-preferences-changed').length, 1)
  } finally { m.cleanup(); delete globalThis.uni }
})

test('R2: a plan still being checked says so, offers no install page, and refreshes by itself', async () => {
  fakeUni()
  let checking = true
  const m = mountPlansSection({
    host: { ownAi: { status: async () => desktopStatus({
      'chatgpt-plan': checking ? { ...NOT_INSTALLED, checking: true } : SIGNED_IN,
      'claude-plan': { ...SIGNED_IN, checking: true },
    }) } },
    getOwnAiAccount: async () => ({ active: null, ready: true, accounts: PLAN_MODELS }),
    props: { planPollIntervalMs: 10 },
  })
  const row = () => m.root.querySelector('[data-own-ai-provider="chatgpt-plan"]')
  try {
    await tick(8)
    assert.ok(row().textContent.includes(zhAdmin.ownAi.planRechecking))
    assert.ok(!row().textContent.includes(zhAdmin.ownAi.planNotInstalled))
    assert.equal(row().querySelectorAll('button').length, 0)
    // A known good plan keeps its state while it is looked at again.
    assert.ok(m.root.querySelector('[data-own-ai-provider="claude-plan"]').textContent.includes(zhAdmin.ownAi.planSignedIn))
    checking = false
    await tick(40)
    assert.ok(row().textContent.includes(zhAdmin.ownAi.planSignedIn))
  } finally { m.cleanup(); delete globalThis.uni }
})

test('R2: a failed sign-out is not reported as a failed sign-in', async () => {
  for (const code of ['sign_in_failed', 'sign_in_timeout']) {
    fakeUni()
    const m = mountPlansSection({
      host: { ownAi: {
        status: async () => desktopStatus({ 'chatgpt-plan': SIGNED_IN, 'claude-plan': NOT_INSTALLED }),
        planSignOut: async () => ({ ok: false, code }),
      } },
      getOwnAiAccount: async () => ({ active: null, ready: true, accounts: PLAN_MODELS }),
    })
    try {
      await tick(15)
      await m.sec.onRemoveProvider({ provider: 'chatgpt-plan' })
      assert.equal(m.sec.sectionError, zhAdmin.ownAi.errPlanSignOutFailed)
    } finally { m.cleanup(); delete globalThis.uni }
  }
})

test('R2: a usage limit ends when its recovery time has passed', () => {
  const row = (back) => buildOwnAiRows({ desktopPlans: { 'chatgpt-plan': SIGNED_IN }, backendAccounts: { 'chatgpt-plan': back } })
    .find((r) => r.id === 'chatgpt-plan')
  const past = Math.floor(Date.now() / 1000) - 60
  assert.equal(row({ usageLimited: true, usageLimitResetAt: past }).usageLimited, false)
  assert.equal(row({ usageLimited: true, usageLimitResetAt: past }).usageLimitResetAt, 0)
  assert.equal(row({ usageLimitResetAt: past + 3600 }).usageLimited, true)
  assert.equal(row({ usageLimited: true }).usageLimited, true)
})

test('Screenshot-review copy rules: API-key disambiguation, no duplicate status/usage-limit text, no extra CJK spaces, short region notice', () => {
  assert.equal(zhAdmin.ownAi.providerApiKeyName, '{provider}（API 密钥）')
  assert.equal(zhAdmin.ownAi.statusSaved, '已保存')
  assert.doesNotMatch(zhAdmin.ownAi.statusSaved, /API/)
  assert.equal(zhAdmin.ownAi.regionRestrictedNote, '{provider}不支持在中国大陆、香港和澳门使用。')
  assert.doesNotMatch(zhAdmin.ownAi.regionRestrictedNote, /网络/)
  assert.equal(zhAdmin.ownAi.planUsageLimitDetail, '官方 AI 不会自动接手。请稍后再试，或换一个账户。')
  assert.equal(zhAdmin.ownAi.planUsageLimitDetailUntil, undefined)

  // Chinese + English name: 1 space before {provider} (starts with English); no space after {provider} (ends with Chinese)
  for (const loc of ['zh-CN', 'zh-TW']) {
    const a = new Function(readSrc(`locales/${loc}/admin.js`).replace(/^\s*export\s+default\s*/m, 'return '))()
    assert.match(a.ownAi.planInstallGuide, /使用 \{provider\}需/, `${loc} planInstallGuide must keep space before English name and none after Chinese`)
    assert.match(a.ownAi.privacyNotePlan, /您自己的 \{provider\}用量/, `${loc} privacyNotePlan must keep space before English name and none after Chinese`)
  }

  // No space after {provider} before CJK/kana in zh-CN, zh-TW, ja-JP
  for (const loc of ['zh-CN', 'zh-TW', 'ja-JP']) {
    const a = new Function(readSrc(`locales/${loc}/admin.js`).replace(/^\s*export\s+default\s*/m, 'return '))()
    const e = new Function(readSrc(`locales/${loc}/errors.js`).replace(/^\s*export\s+default\s*/m, 'return '))()
    assert.doesNotMatch(a.ownAi.regionRestrictedNote, /\{provider\}\s+[\u3040-\u9fff]/, `${loc} regionRestrictedNote has extra space`)
    assert.doesNotMatch(e.ownAiPlanUsageLimit, /\{provider\}\s+[\u3040-\u9fff]/, `${loc} ownAiPlanUsageLimit has extra space`)
    assert.doesNotMatch(e.ownAiPlanSignedOut, /\{provider\}\s+[\u3040-\u9fff]/, `${loc} ownAiPlanSignedOut has extra space`)
  }
})

// ---- 5. Item 7 (INTERFACE.md §7): ChatGPT Plan & Claude Plan names in official_image card and retry modal ----

function compileQuestionCardForPlans() {
  const relPath = 'components/AgentMessage/QuestionCard.vue'
  const source = readSrc(relPath)
  const { descriptor } = parseSfc(source, { filename: relPath })
  const compiledScript = compileScript(descriptor, { id: 'qcard-plans-test', inlineTemplate: false })
  const tpl = compileTemplate({
    source: descriptor.template.content,
    filename: relPath,
    id: 'qcard-plans-test',
    compilerOptions: { bindingMetadata: compiledScript.bindings },
  })
  assert.deepEqual(tpl.errors, [], 'QuestionCard template compile errors')
  const renderBody = tpl.code
    .replace(/^import \{([\s\S]*?)\} from "vue"$/m, 'const {$1} = Vue')
    .replace(/import \{([\s\S]*?)\} from "vue"/g, 'const {$1} = Vue')
    .replace(/\bas\b/g, ':')
    .replace('export function render', 'function render')
  const render = new Function('Vue', renderBody + '\nreturn render')(Vue)
  const scriptBody = compiledScript.content
    .replace(/^\s*import[\s\S]*?from\s+['"][^'"]+['"]\s*;?\s*$/gm, '')
    .replace(/export\s+default\s+/, 'return ')
  const MarkdownPreview = { name: 'MarkdownPreview', props: ['content'], template: '<div class="md-stub">{{ content }}</div>' }
  const comp = new Function(
    'computed', 'nextTick', 'ref', 'watch', 'MarkdownPreview', 'humanizeToolNames',
    scriptBody
  )(Vue.computed, Vue.nextTick, Vue.ref, Vue.watch, MarkdownPreview, (s) => s)
  comp.render = render
  return comp
}

test('Item 7 (Card): official_image QuestionCard displays ChatGPT 套餐 and Claude 套餐 accurately for 2-button and 3-button flows', async () => {
  const QCard = compileQuestionCardForPlans()
  const cases = [
    {
      provider: 'chatgpt-plan',
      expectedName: 'ChatGPT 套餐',
      options: ['用官方 AI 做这一次（从余额扣费）', '换账户'],
      descriptions: ['这次的内容会发给官方 AI；只对这一次有效', '打开设置，由你来选；现在什么都不会改'],
    },
    {
      provider: 'claude-plan',
      expectedName: 'Claude 套餐',
      options: ['用官方 AI 做这一次（从余额扣费）', '换账户', '让 AI 在打开的 PPT 里逐页写'],
      descriptions: ['这次的内容会发给官方 AI；只对这一次有效', '打开设置，由你来选；现在什么都不会改', '用你自己的账户，没有 AI 配图'],
    },
  ]

  for (const c of cases) {
    const planLabel = ownAiProviderDisplayName(c.provider, translateZh)
    assert.equal(planLabel, c.expectedName)
    const root = sharedDom.window.document.createElement('div')
    sharedDom.window.document.body.appendChild(root)
    const answers = []
    const app = Vue.createApp({
      render() {
        return Vue.h(QCard, {
          kind: 'ask_user',
          questionId: `ask-${c.provider}`,
          header: '图片生成',
          text: `用你自己的 ${planLabel} 账户，暂时不能在这里生成图片。要怎么做？`,
          options: c.options,
          descriptions: c.descriptions,
          allowOther: false,
          multiSelect: false,
          confirmKind: 'official_image',
          actionable: true,
          answered: false,
          answer: null,
          onAnswer: (payload) => answers.push(payload),
        })
      },
    })
    app.config.globalProperties.$t = (k) => (k === 'assignments.confirmCard.cancelled' ? '已取消' : k)
    app.config.warnHandler = () => {}
    app.mount(root)
    await Vue.nextTick()

    assert.equal(root.querySelector('.q-confirm-actions'), null, `${c.provider} card must use normal option layout`)
    assert.ok(root.textContent.includes(c.expectedName), `card must display ${c.expectedName}`)
    assert.ok(!root.textContent.includes(c.provider), `card must not leak raw provider id ${c.provider}`)
    const choices = [...root.querySelectorAll('.q-choice')]
    assert.equal(choices.length, c.options.length)
    choices[1].click()
    await Vue.nextTick()
    assert.equal(answers.length, 1)
    assert.equal(answers[0].confirmKind, 'official_image')
    assert.deepEqual(answers[0].selected, ['换账户'])

    app.unmount()
    root.remove()
  }
})

test('Item 7 (Modal): retryMissingPages 409 official_image_required resolves ChatGPT 套餐 and Claude 套餐 in zh-CN and en-US', async () => {
  const { extractOfficialImageRetryRequired, isOfficialPermitInvalid } = await import('../../src/utils/officialImageConfirm.js')
  const chat = readSrc('components/ChatInterface.vue')
  const start = chat.indexOf('    const officialImageRetryDialog = ref(null)')
  const end = chat.indexOf('    // --- Rollback Functions ---', start)
  assert.ok(start > 0 && end > start, 'must locate retryMissingPages block')
  const blockSrc = chat.slice(start, end)

  const planCases = [
    { provider: 'chatgpt-plan', zhName: 'ChatGPT 套餐', enName: 'ChatGPT Plan', permit: 'permit-gpt-plan-1' },
    { provider: 'claude-plan', zhName: 'Claude 套餐', enName: 'Claude Plan', permit: 'permit-claude-plan-1' },
  ]

  for (const pc of planCases) {
    // zh-CN modal resolution + one-shot permit delivery
    const retryCalls = []
    const openedSettings = []
    let nextHandler = async () => {
      throw Object.assign(new Error('official image required'), {
        status: 409,
        reason: 'official_image_required',
        officialPermit: pc.permit,
        provider: pc.provider,
      })
    }
    const hZh = new Function(
      'ref', 'reactive', 'watch', 'nextTick', 'uni', 't', 'retryMissingPptPages', 'openAiAccountSettings',
      'extractOfficialImageRetryRequired', 'isOfficialPermitInvalid', 'ownAiProviderDisplayName',
      `${blockSrc}\nreturn { retryMissingPages, officialImageRetryDialog, confirmOfficialImageRetry, switchAccountFromOfficialImageRetry, cancelOfficialImageRetry }`
    )(
      Vue.ref, Vue.reactive, Vue.watch, Vue.nextTick,
      { showModal: (o) => o.success({ confirm: true }), showToast: () => {} },
      translateZh,
      async (body) => { retryCalls.push(JSON.parse(JSON.stringify(body))); return nextHandler(body) },
      (p) => openedSettings.push(p ?? ''),
      extractOfficialImageRetryRequired,
      isOfficialPermitInvalid,
      ownAiProviderDisplayName
    )

    const bubble = Vue.reactive({
      pptRetry: { state: 'idle', error: '', body: { conversationId: 'c-plan', projectId: 'p1', fileId: 99, exportEditable: false } },
    })
    await hZh.retryMissingPages(bubble)
    assert.ok(hZh.officialImageRetryDialog.value, `409 must open modal for ${pc.provider}`)
    assert.equal(hZh.officialImageRetryDialog.value.providerName, pc.zhName)
    const renderedZh = translateZh('chat.officialImageRetryBody', { provider: hZh.officialImageRetryDialog.value.providerName })
    assert.ok(renderedZh.includes(pc.zhName), `zh-CN modal body must include ${pc.zhName}, got: ${renderedZh}`)
    assert.ok(!renderedZh.includes(pc.provider), `zh-CN modal body must not leak raw id ${pc.provider}`)

    // Confirm once -> sends permit at most once
    retryCalls.length = 0
    nextHandler = async () => ({ status: 'started' })
    await Promise.all([hZh.confirmOfficialImageRetry(), hZh.confirmOfficialImageRetry()])
    assert.equal(retryCalls.length, 1)
    assert.equal(retryCalls[0].officialPermit, pc.permit)
    assert.equal(hZh.officialImageRetryDialog.value, null)

    // en-US modal resolution + Switch account does not POST
    const hEn = new Function(
      'ref', 'reactive', 'watch', 'nextTick', 'uni', 't', 'retryMissingPptPages', 'openAiAccountSettings',
      'extractOfficialImageRetryRequired', 'isOfficialPermitInvalid', 'ownAiProviderDisplayName',
      `${blockSrc}\nreturn { retryMissingPages, officialImageRetryDialog, confirmOfficialImageRetry, switchAccountFromOfficialImageRetry, cancelOfficialImageRetry }`
    )(
      Vue.ref, Vue.reactive, Vue.watch, Vue.nextTick,
      { showModal: (o) => o.success({ confirm: true }), showToast: () => {} },
      translateEn,
      async () => {
        throw Object.assign(new Error('official image required'), {
          status: 409,
          reason: 'official_image_required',
          officialPermit: pc.permit,
          provider: pc.provider,
        })
      },
      (p) => openedSettings.push(p ?? ''),
      extractOfficialImageRetryRequired,
      isOfficialPermitInvalid,
      ownAiProviderDisplayName
    )
    const bubbleEn = Vue.reactive({
      pptRetry: { state: 'idle', error: '', body: { conversationId: 'c-plan', projectId: 'p1', fileId: 99, exportEditable: false } },
    })
    await hEn.retryMissingPages(bubbleEn)
    assert.equal(hEn.officialImageRetryDialog.value.providerName, pc.enName)
    const renderedEn = translateEn('chat.officialImageRetryBody', { provider: hEn.officialImageRetryDialog.value.providerName })
    assert.ok(renderedEn.includes(pc.enName), `en-US modal body must include ${pc.enName}, got: ${renderedEn}`)
    hEn.switchAccountFromOfficialImageRetry()
    assert.equal(hEn.officialImageRetryDialog.value, null)
    assert.deepEqual(openedSettings, [''])
  }
})

test('Usage-limited plan row shows Recheck button; clicking it calls planRecheck then reloads backend so limit banner disappears', async () => {
  const calls = []
  globalThis.uni = { showToast: () => {}, $emit: () => {} }
  let usageLimited = true
  const planState = {
    'chatgpt-plan': { program: 'ok', version: '0.177.4', signedIn: true, signingIn: false, email: 'a@b.example', planName: 'plus', lastError: '' },
    'claude-plan': { program: 'not_installed', signedIn: false, signingIn: false, lastError: '' },
  }

  const m = mountPlansSection({
    host: {
      ownAi: {
        status: async () => ({ ok: true, accounts: {}, plans: structuredClone(planState), legacy: 'none', delivered: true }),
        planRecheck: async (p) => {
          calls.push(`ipc:planRecheck:${p}`)
          // Backend clears usageLimited when desktop sends PUT /api/desktop/own-ai/plans with rechecked:[p]
          usageLimited = false
          return { ok: true, plans: structuredClone(planState), delivered: true }
        },
      },
    },
    getOwnAiAccount: async () => {
      calls.push(`http:getOwnAiAccount:limited=${usageLimited}`)
      return {
        active: 'chatgpt-plan',
        ready: true,
        accounts: {
          'chatgpt-plan': { model: 'gpt-5.4', auxModel: '', models: [{ id: 'gpt-5.4', name: 'GPT-5.4', vision: true }], usageLimited },
        },
      }
    },
    setOwnAiActive: async (p) => ({ active: p, ready: true, accounts: {} }),
    saveOwnAiModels: async () => ({ active: 'chatgpt-plan', ready: true, accounts: {} }),
  })
  try {
    await tick(15)
    await Vue.nextTick()

    const rowEl = m.root.querySelector('[data-own-ai-provider="chatgpt-plan"]')
    assert.ok(rowEl.textContent.includes('套餐用量已到上限'), 'usage limit notice must be visible initially')
    const recheckBtn = rowEl.querySelector('[data-own-ai-action="plan-recheck"]')
    assert.ok(recheckBtn, 'usage-limited plan row must render a Recheck button')

    calls.length = 0
    recheckBtn.dispatchEvent(new sharedDom.window.Event('tap', { bubbles: true }))
    await tick(25)
    await Vue.nextTick()

    assert.deepEqual(calls, ['ipc:planRecheck:chatgpt-plan', 'http:getOwnAiAccount:limited=false'])
    assert.ok(!rowEl.textContent.includes('套餐用量已到上限'), 'usage limit notice must disappear after backend clears it')
  } finally {
    m.cleanup()
    delete globalThis.uni
  }
})

test('the Chinese site lists the plans below the API keys, or not at all; one in use or signed in always stays', async () => {
  const none = { program: 'not_installed', signedIn: false }
  const shown = async ({ site, cnPlans, plans = { 'chatgpt-plan': none, 'claude-plan': none }, active = null }) => {
    const m = mountPlansSection({
      host: { ownAi: { status: async () => ({ ok: true, accounts: {}, legacy: 'none', delivered: true, plans }) } },
      getOwnAiAccount: async () => ({ active, ready: true, accounts: {} }),
      setOwnAiActive: async () => ({}), saveOwnAiModels: async () => ({}), props: { site }, cnPlans,
    })
    try {
      await tick(15)
      return [...m.root.querySelectorAll('[data-own-ai-provider]')].map((e) => e.getAttribute('data-own-ai-provider'))
    } finally { m.cleanup() }
  }
  const keys = ['deepseek', 'claude', 'openai', 'openrouter', 'custom'], plans = ['chatgpt-plan', 'claude-plan']
  for (const cnPlans of [true, false]) assert.deepEqual(await shown({ site: 'intl', cnPlans }), ['official', ...plans, ...keys])
  for (const site of ['cn', '']) {
    assert.deepEqual(await shown({ site, cnPlans: true }), ['official', ...keys, ...plans])
    assert.deepEqual(await shown({ site, cnPlans: false }), ['official', ...keys])
  }
  assert.deepEqual(await shown({ site: 'cn', cnPlans: false, plans: { 'chatgpt-plan': SIGNED_IN, 'claude-plan': none } }), ['official', ...keys, 'chatgpt-plan'])
  assert.deepEqual(await shown({ site: 'cn', cnPlans: false, active: 'claude-plan' }), ['official', ...keys, 'claude-plan'])
})

test('a plan whose program is missing or outdated says where it cannot be used, before anything is installed', async () => {
  for (const program of ['not_installed', 'outdated']) {
    const m = mountPlansSection({
      host: { ownAi: { status: async () => ({ ok: true, accounts: {}, legacy: 'none', delivered: true, plans: { 'chatgpt-plan': { program, version: '0.1.0' }, 'claude-plan': { program, version: '0.1.0' } } }) } },
      getOwnAiAccount: async () => ({ active: null, ready: true, accounts: {} }),
      setOwnAiActive: async () => ({}), saveOwnAiModels: async () => ({}), props: { site: 'intl' },
    })
    try {
      await tick(15)
      for (const id of ['chatgpt-plan', 'claude-plan']) {
        assert.match(m.root.querySelector(`[data-own-ai-provider="${id}"]`).textContent, /不支持在中国大陆、香港和澳门使用/, `${id} ${program}`)
      }
    } finally { m.cleanup() }
  }
})
