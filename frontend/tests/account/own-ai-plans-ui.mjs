// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Real headless Chromium UI verification + Light / Dark / Frosted screenshots for
// ChatGPT Plan & Claude Plan in AdminPane Settings (dev-board#2863, INTERFACE-PLANS.md §6).
// Launches headless Chrome with --use-mock-keychain --password-store=basic; uses synthetic
// desktop bridge (window.checkbaDesktop.ownAi) and synthetic API responses.

import puppeteer from 'puppeteer-core'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import os from 'node:os'
import { spawn } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const FRONTEND = path.resolve(HERE, '../..')
const REPO = path.resolve(FRONTEND, '..')
const OUT = process.env.OWN_AI_PLANS_UI_OUT || path.join(os.tmpdir(), 'own-ai-plans-ui')
const PORT = Number(process.env.OWN_AI_PLANS_UI_PORT || 5291)
const BASE = process.env.OWN_AI_PLANS_UI_BASE || `http://127.0.0.1:${PORT}`

fs.mkdirSync(OUT, { recursive: true })

const auroraSkin = JSON.parse(
  fs.readFileSync(path.join(REPO, 'official-plugins/theme-aurora-glass/themes/aurora-glass.json'), 'utf8')
)

async function waitForServer(url, timeoutMs = 45000) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    try {
      const res = await fetch(url)
      if (res.ok) return
    } catch (_) { /* retry */ }
    await new Promise((r) => setTimeout(r, 300))
  }
  throw new Error(`Dev server at ${url} did not become ready within ${timeoutMs}ms`)
}

let devServer = null
if (!process.env.OWN_AI_PLANS_UI_BASE) {
  devServer = spawn(
    path.join(FRONTEND, 'node_modules/.bin/uni'),
    ['--port', String(PORT), '--host', '127.0.0.1'],
    { cwd: FRONTEND, stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, BROWSER: 'none' } }
  )
}

let browser = null
try {
  await waitForServer(BASE)

  browser = await puppeteer.launch({
    executablePath: process.env.PUPPETEER_EXECUTABLE_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    headless: true,
    userDataDir: path.join(OUT, 'chrome-profile'),
    args: ['--use-mock-keychain', '--password-store=basic', '--no-sandbox', '--disable-gpu-sandbox'],
  })

  const page = await browser.newPage()
  const pageErrors = []
  page.on('pageerror', (e) => pageErrors.push(e.message))
  await page.setViewport({ width: 1360, height: 1020, deviceScaleFactor: 2 })

  let activeProvider = null
  const ownModels = {
    'chatgpt-plan': {
      model: 'gpt-5.4',
      auxModel: 'gpt-5.4-mini',
      askOnly: false,
      usageLimited: false,
      usageLimitResetAt: 0,
      models: [
        { id: 'gpt-5.4', name: 'GPT-5.4', vision: true },
        { id: 'gpt-5.4-mini', name: 'GPT-5.4 Mini', vision: true },
      ],
    },
    'claude-plan': {
      model: 'claude-sonnet-4-6',
      auxModel: 'claude-haiku-4-5',
      askOnly: false,
      usageLimited: false,
      usageLimitResetAt: 0,
      models: [
        { id: 'claude-opus-4-6', name: 'Claude Opus 4.6', vision: true },
        { id: 'claude-sonnet-4-6', name: 'Claude Sonnet 4.6', vision: true },
        { id: 'claude-haiku-4-5', name: 'Claude Haiku 4.5', vision: true },
      ],
    },
    deepseek: {
      model: 'deepseek-v4-pro',
      auxModel: 'deepseek-flash',
      askOnly: false,
      models: [
        { id: 'deepseek-v4-pro', name: 'DeepSeek V4 Pro', vision: false },
        { id: 'deepseek-flash', name: 'DeepSeek Flash', vision: true },
      ],
    },
    claude: { model: 'claude-opus-5-6', auxModel: 'claude-haiku-5-5', askOnly: false, models: [] },
    openai: { model: 'gpt-6.2-sol', auxModel: 'gpt-6-luna', askOnly: false, models: [] },
    openrouter: { model: 'deepseek/deepseek-v4-pro', auxModel: 'qwen/qwen3.7-flash', askOnly: false, models: [] },
    custom: { model: '', auxModel: '', askOnly: false, models: [] },
  }

  await page.evaluateOnNewDocument(() => {
    localStorage.setItem('app_language', 'zh-CN')
    localStorage.setItem('app_language_manual', '1')
    localStorage.setItem('awd_theme', 'light')
    localStorage.removeItem('awd_skin_cache')
    localStorage.removeItem('awd_writing_preferences_7')
    localStorage.setItem('checkba_user', JSON.stringify({
      type: 'object',
      data: { id: 7, username: 'synthetic', displayName: '张律师', isAdmin: true },
    }))
    const deskAccounts = {
      deepseek: { saved: true },
      claude: { saved: false },
      openai: { saved: false },
      openrouter: { saved: false },
      custom: { saved: false },
    }
    const defaultDeskPlans = {
      'chatgpt-plan': {
        program: 'not_installed',
        version: '',
        programPath: '',
        signedIn: false,
        signingIn: false,
        email: '',
        planName: '',
        lastError: '',
      },
      'claude-plan': {
        program: 'outdated',
        version: '1.4.2',
        programPath: '/opt/homebrew/bin/claude',
        signedIn: false,
        signingIn: false,
        email: '',
        planName: '',
        lastError: '',
      },
    }
    try {
      const saved = sessionStorage.getItem('__synthetic_desk_plans')
      window.__deskPlans = saved ? JSON.parse(saved) : defaultDeskPlans
    } catch (_) {
      window.__deskPlans = defaultDeskPlans
    }
    window.__planCalls = []
    window.checkbaDesktop = {
      platform: 'darwin',
      shell: { openExternal: (u) => window.__planCalls.push({ op: 'openExternal', url: u }) },
      model: { status: async () => ({ components: [] }) },
      update: { status: async () => ({ phase: 'idle', appVersion: '0.101.0' }), onEvent: () => () => {} },
      theme: { set: async () => ({ systemDark: false }) },
      ownAi: {
        status: async () => ({
          ok: true,
          accounts: JSON.parse(JSON.stringify(deskAccounts)),
          plans: JSON.parse(JSON.stringify(window.__deskPlans)),
          legacy: 'none',
          delivered: true,
        }),
        save: async (provider) => ({
          ok: true,
          accounts: JSON.parse(JSON.stringify(deskAccounts)),
          plans: JSON.parse(JSON.stringify(window.__deskPlans)),
          legacy: 'none',
          delivered: true,
        }),
        clear: async (provider) => ({
          ok: true,
          accounts: JSON.parse(JSON.stringify(deskAccounts)),
          plans: JSON.parse(JSON.stringify(window.__deskPlans)),
          legacy: 'none',
          delivered: true,
        }),
        planRecheck: async (provider) => {
          window.__planCalls.push({ op: 'planRecheck', provider })
          return { ok: true, plans: JSON.parse(JSON.stringify(window.__deskPlans)) }
        },
        planSignIn: async (provider) => {
          window.__planCalls.push({ op: 'planSignIn', provider })
          window.__deskPlans[provider].signingIn = true
          return { ok: true, plans: JSON.parse(JSON.stringify(window.__deskPlans)) }
        },
        planCancelSignIn: async (provider) => {
          window.__planCalls.push({ op: 'planCancelSignIn', provider })
          window.__deskPlans[provider].signingIn = false
          return { ok: true, plans: JSON.parse(JSON.stringify(window.__deskPlans)) }
        },
        planSignOut: async (provider) => {
          window.__planCalls.push({ op: 'planSignOut', provider })
          window.__deskPlans[provider].signedIn = false
          window.__deskPlans[provider].email = ''
          window.__deskPlans[provider].planName = ''
          return { ok: true, plans: JSON.parse(JSON.stringify(window.__deskPlans)) }
        },
      },
    }
  })

  await page.setRequestInterception(true)
  page.on('request', async (request) => {
    const url = new URL(request.url())
    if (!url.pathname.startsWith('/api/')) {
      return url.origin === new URL(BASE).origin || ['data:', 'blob:'].includes(url.protocol)
        ? request.continue()
        : request.abort()
    }
    const headers = { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': '*', 'Access-Control-Allow-Methods': '*' }
    if (request.method() === 'OPTIONS') return request.respond({ status: 204, headers })

    let body = { code: 0, data: {} }
    if (url.pathname === '/api/auth/me') {
      body = { code: 0, data: { id: 7, username: 'synthetic', displayName: '张律师', isAdmin: true } }
    } else if (url.pathname === '/api/account/status') {
      body = { code: 0, data: { connected: true, displayName: '张律师', platformAiAvailable: true } }
    } else if (url.pathname === '/api/account/profile') {
      body = { code: 0, data: { source: 'ACCOUNT', accountId: 'acc-1', displayNameIsDefault: false } }
    } else if (url.pathname === '/api/account/usage') {
      body = { code: 0, data: { local: { recent: [] }, platform: { available: true, plan: 'paid' } } }
    } else if (url.pathname === '/api/admin/config') {
      body = {
        code: 0,
        data: {
          ai: {
            activeProvider: 'AWD_CLOUD',
            defaultModel: '',
            auxModel: '',
            subagentModel: '',
            networkRegion: 'auto',
            crossBorderConsentAt: '2026-12-26T00:00:00Z',
            crossBorderConsentApplies: true,
          },
        },
      }
    } else if (url.pathname === '/api/ai/models') {
      body = {
        defaultModel: activeProvider ? ownModels[activeProvider].model : 'deepseek/deepseek-v4-pro',
        priceDisplay: { channel: activeProvider ? (activeProvider.endsWith('-plan') ? 'plan' : 'byok') : 'platform', basis: activeProvider ? 'list' : 'charged', currency: 'CNY', factor: 1 },
        models: activeProvider
          ? ownModels[activeProvider].models
          : [
              { id: 'deepseek/deepseek-v4-pro', name: 'DeepSeek V4 Pro', vendor: 'DeepSeek', vision: false },
              { id: 'qwen/qwen3.7-flash', name: 'Qwen 3.7 Flash', vendor: 'Qwen', vision: true },
            ],
      }
    } else if (url.pathname === '/api/ai/own-account') {
      body = { code: 0, data: { active: activeProvider, ready: true, accounts: ownModels } }
    } else if (url.pathname === '/api/ai/own-account/active' && request.method() === 'PUT') {
      const payload = JSON.parse(request.postData() || '{}')
      activeProvider = payload.provider || null
      body = { code: 0, data: { active: activeProvider, ready: true, accounts: ownModels } }
    } else if (url.pathname.startsWith('/api/ai/own-account/') && url.pathname.endsWith('/models') && request.method() === 'PUT') {
      const provider = url.pathname.split('/')[4]
      const payload = JSON.parse(request.postData() || '{}')
      if (ownModels[provider]) {
        ownModels[provider].model = payload.model || ''
        ownModels[provider].auxModel = payload.auxModel || ''
      }
      body = { code: 0, data: { active: activeProvider, ready: true, accounts: ownModels } }
    } else if (url.pathname === '/api/telemetry/settings') {
      body = { code: 0, data: { rollupEnabled: true, eventsEnabled: false } }
    } else if (url.pathname === '/api/ocr/routing') {
      body = { code: 0, data: { mode: 'auto' } }
    }
    return request.respond({ status: 200, headers, contentType: 'application/json', body: JSON.stringify(body) })
  })

  const clearToasts = async () => {
    await page.evaluate(() => {
      document.querySelectorAll('.awd-toast-item, .awd-toast-container, .awd-toast, uni-toast').forEach((el) => el.remove())
    })
    await new Promise((r) => setTimeout(r, 120))
  }

  const assertNoJargon = async (label) => {
    const txt = await page.$eval('.own-ai-root', (el) => el.textContent || '')
    assert.doesNotMatch(txt, /\b(CLI|PATH|app-server)\b/, `jargon found in ${label}`)
  }

  // ---- State 1: Not installed (ChatGPT Plan) + Outdated (Claude Plan), Light ----
  await page.goto(`${BASE}/#/pages/admin/admin?nav=ai`, { waitUntil: 'domcontentloaded' })
  await page.waitForSelector('.own-ai-root', { timeout: 25000 })
  await page.waitForFunction(() => document.body.textContent.includes('ChatGPT 套餐') && document.body.textContent.includes('未安装官方程序'))
  await clearToasts()
  await assertNoJargon('01-not-installed-light')
  await page.screenshot({ path: path.join(OUT, '01-not-installed-light.png'), fullPage: false })

  // ---- State 2: Not signed in + disclosure expanded, Light ----
  await page.evaluate(() => {
    window.__deskPlans['chatgpt-plan'] = { program: 'ok', version: '0.120.0', signedIn: false, signingIn: false, email: '', planName: '', lastError: '' }
    window.__deskPlans['claude-plan'] = { program: 'ok', version: '2.1.4', signedIn: false, signingIn: false, email: '', planName: '', lastError: '' }
  })
  await page.click('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="plan-recheck"]')
  await page.waitForSelector('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="plan-open-signin"]')
  await page.click('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="plan-open-signin"]')
  await page.waitForSelector('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="plan-start-signin"]')
  await clearToasts()
  await assertNoJargon('02-signed-out-light')
  await page.screenshot({ path: path.join(OUT, '02-signed-out-light.png'), fullPage: false })

  // ---- State 3: Signing in, Light ----
  await page.click('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="plan-start-signin"]')
  await page.waitForSelector('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="plan-cancel-signin"]')
  await clearToasts()
  await assertNoJargon('03-signing-in-light')
  await page.screenshot({ path: path.join(OUT, '03-signing-in-light.png'), fullPage: false })

  // ---- State 4: Signed in (NOT active yet — verifies no auto-switch), Light ----
  await page.evaluate(() => {
    window.__deskPlans['chatgpt-plan'] = {
      program: 'ok',
      version: '0.120.0',
      signedIn: true,
      signingIn: false,
      email: 'zhang.lawyer@firm.example',
      planName: 'plus',
      lastError: '',
    }
  })
  // 1s polling picks up signed-in state automatically
  await page.waitForFunction(() => document.querySelector('[data-own-ai-provider="chatgpt-plan"]').textContent.includes('zhang.lawyer@firm.example'), { timeout: 5000 })
  const officialStillActive = await page.$eval('[data-own-ai-provider="official"]', (el) => el.textContent.includes('当前使用'))
  assert.equal(officialStillActive, true, 'sign-in must not auto-switch away from Official AI')
  await clearToasts()
  await assertNoJargon('04-signed-in-light')
  await page.screenshot({ path: path.join(OUT, '04-signed-in-light.png'), fullPage: false })

  // ---- State 5: Active (In use) + Models + Autocomplete switch (default OFF), Light ----
  await page.click('[data-own-ai-provider="chatgpt-plan"] [data-own-ai-action="switch"]')
  await page.waitForFunction(() => document.querySelector('[data-own-ai-provider="chatgpt-plan"]').textContent.includes('当前使用'))
  await page.waitForSelector('[data-own-ai-plan-autocomplete]')
  await clearToasts()
  await assertNoJargon('05-active-light')
  await page.screenshot({ path: path.join(OUT, '05-active-light.png'), fullPage: false })

  // ---- State 7: Active, Dark theme ----
  await page.evaluate(() => {
    document.documentElement.setAttribute('data-theme', 'dark')
    document.documentElement.removeAttribute('data-skin')
    document.documentElement.removeAttribute('data-skin-texture')
  })
  await new Promise((r) => setTimeout(r, 250))
  await page.screenshot({ path: path.join(OUT, '07-active-dark.png'), fullPage: false })

  // ---- State 8: Active, Frosted glass theme (Aurora Glass) ----
  await page.evaluate((skin) => {
    const el = document.documentElement
    el.setAttribute('data-theme', 'light')
    el.setAttribute('data-skin', 'theme-aurora-glass:aurora-glass')
    el.setAttribute('data-skin-texture', skin.effects.surfaceTexture)
    for (const [k, v] of Object.entries(skin.roles.light)) {
      el.style.setProperty('--awd-' + k, v)
    }
  }, auroraSkin)
  await new Promise((r) => setTimeout(r, 250))
  await page.screenshot({ path: path.join(OUT, '08-active-frosted.png'), fullPage: false })

  // Return to Light theme for State 6: Usage limit reached
  await page.evaluate((skin) => {
    const el = document.documentElement
    el.setAttribute('data-theme', 'light')
    el.removeAttribute('data-skin')
    el.removeAttribute('data-skin-texture')
    for (const k of Object.keys(skin.roles.light)) el.style.removeProperty('--awd-' + k)
    sessionStorage.setItem('__synthetic_desk_plans', JSON.stringify(window.__deskPlans))
  }, auroraSkin)
  ownModels['chatgpt-plan'].usageLimited = true
  ownModels['chatgpt-plan'].usageLimitResetAt = 4102444800
  // Trigger reload of backend state via reload
  await page.reload({ waitUntil: 'domcontentloaded' })
  await page.waitForSelector('.own-ai-root', { timeout: 25000 })
  await page.waitForFunction(() => document.querySelector('[data-own-ai-provider="chatgpt-plan"]').textContent.includes('套餐用量已到上限'))
  await clearToasts()
  await assertNoJargon('06-usage-limit-light')
  await page.screenshot({ path: path.join(OUT, '06-usage-limit-light.png'), fullPage: false })

  assert.deepEqual(pageErrors, [], `unexpected pageerrors: ${pageErrors.join('; ')}`)
  console.log('ALL 8 SCREENSHOTS + INTERACTIVE PLAN UI CHECKS PASSED:', OUT)
} finally {
  if (browser) await browser.close().catch(() => {})
  if (devServer) {
    devServer.kill('SIGTERM')
    await new Promise((r) => setTimeout(r, 400))
  }
}
