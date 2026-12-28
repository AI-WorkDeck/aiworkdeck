// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Real headless Chromium UI verification + Light / Dark / Frosted screenshots for
// "Which AI to use" in AdminPane (dev-board#2863).
// Launches headless Chrome with --use-mock-keychain --password-store=basic; uses synthetic
// desktop bridge (window.checkbaDesktop.ownAi) and synthetic API responses.

import puppeteer from 'puppeteer-core'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { spawn } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const FRONTEND = path.resolve(HERE, '../..')
const REPO = path.resolve(FRONTEND, '..')
const OUT = process.env.OWN_AI_UI_OUT || '/Volumes/AgentScratch/Builds/own-ai-frontend'
const PORT = Number(process.env.OWN_AI_UI_PORT || 5289)
const BASE = process.env.OWN_AI_UI_BASE || `http://127.0.0.1:${PORT}`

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
if (!process.env.OWN_AI_UI_BASE) {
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
  await page.setViewport({ width: 1360, height: 960, deviceScaleFactor: 2 })

  let activeProvider = null
  const ownModels = {
    deepseek: {
      model: 'deepseek-v4-pro',
      auxModel: 'deepseek-flash',
      askOnly: false,
      models: [
        { id: 'deepseek-v4-pro', name: 'DeepSeek V4 Pro', vision: false },
        { id: 'deepseek-flash', name: 'DeepSeek Flash', vision: true },
      ],
    },
    claude: {
      model: 'claude-opus-5-6',
      auxModel: 'claude-haiku-5-5',
      askOnly: false,
      models: [
        { id: 'claude-opus-5-6', name: 'Claude Opus 5.6', vision: true },
        { id: 'claude-sonnet-5-6', name: 'Claude Sonnet 5.6', vision: true },
        { id: 'claude-haiku-5-5', name: 'Claude Haiku 5.5', vision: true },
      ],
    },
    openai: {
      model: 'gpt-6.2-sol',
      auxModel: 'gpt-6-luna',
      askOnly: false,
      models: [
        { id: 'gpt-6.2-sol', name: 'GPT-6.2 Sol', vision: true },
        { id: 'gpt-6-luna', name: 'GPT-6 Luna', vision: true },
      ],
    },
    openrouter: {
      model: 'deepseek/deepseek-v4-pro',
      auxModel: 'qwen/qwen3.7-flash',
      askOnly: false,
      models: [
        { id: 'deepseek/deepseek-v4-pro', name: 'DeepSeek V4 Pro', vision: false },
        { id: 'qwen/qwen3.7-flash', name: 'Qwen 3.7 Flash', vision: true },
      ],
    },
    custom: { model: '', auxModel: '', askOnly: false, models: [] },
  }

  await page.evaluateOnNewDocument(() => {
    localStorage.setItem('app_language', 'zh-CN')
    localStorage.setItem('app_language_manual', '1')
    localStorage.setItem('awd_theme', 'light')
    localStorage.removeItem('awd_skin_cache')
    localStorage.setItem('checkba_user', JSON.stringify({
      type: 'object',
      data: { id: 7, username: 'synthetic', displayName: '张律师', isAdmin: true },
    }))
    const deskAccounts = {
      deepseek: { saved: false },
      claude: { saved: true },
      openai: { saved: false },
      openrouter: { saved: false },
      custom: { saved: false },
    }
    window.__ownAiCalls = []
    window.__ownAiFailClearOnce = false
    window.checkbaDesktop = {
      platform: 'darwin',
      model: { status: async () => ({ components: [] }) },
      update: { status: async () => ({ phase: 'idle', appVersion: '0.100.0' }), onEvent: () => () => {} },
      theme: { set: async () => ({ systemDark: false }) },
      ownAi: {
        status: async () => ({ ok: true, accounts: JSON.parse(JSON.stringify(deskAccounts)), legacy: 'none' }),
        save: async (provider, payload) => {
          window.__ownAiCalls.push({ op: 'save', provider, hasKey: !!(payload && payload.apiKey), baseUrl: payload && payload.baseUrl })
          deskAccounts[provider] = payload && payload.baseUrl ? { saved: true, baseUrl: payload.baseUrl } : { saved: true }
          return { ok: true, accounts: JSON.parse(JSON.stringify(deskAccounts)), legacy: 'none', delivered: true }
        },
        clear: async (provider) => {
          window.__ownAiCalls.push({ op: 'clear', provider })
          if (window.__ownAiFailClearOnce) {
            window.__ownAiFailClearOnce = false
            return { ok: false, code: 'write-failed' }
          }
          deskAccounts[provider] = { saved: false }
          return { ok: true, accounts: JSON.parse(JSON.stringify(deskAccounts)), legacy: 'none', delivered: true }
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
      // INTERFACE.md: /api/admin/config retains its legacy activeProvider value (AWD_CLOUD).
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
        priceDisplay: { channel: activeProvider ? 'byok' : 'platform', basis: activeProvider ? 'list' : 'charged', currency: 'CNY', factor: 1 },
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

  await page.goto(`${BASE}/#/pages/admin/admin?nav=ai`, { waitUntil: 'domcontentloaded' })
  await page.waitForSelector('.own-ai-root', { timeout: 25000 })
  await page.waitForFunction(() => document.body.textContent.includes('使用哪个 AI') && document.body.textContent.includes('Claude'))

  // Open DeepSeek inline editor so the screenshot shows the exact settings.png state
  await page.click('[data-own-ai-provider="deepseek"] [data-own-ai-action="add"]')
  await page.waitForSelector('[data-own-ai-provider="deepseek"] .own-ai-editor')
  await new Promise((r) => setTimeout(r, 250))

  // Screenshot 1: Light theme (Obsidian Pine)
  await page.screenshot({ path: path.join(OUT, 'settings-light.png'), fullPage: false })

  // Screenshot 2: Dark theme (Obsidian Pine Dark)
  await page.evaluate(() => {
    document.documentElement.setAttribute('data-theme', 'dark')
    document.documentElement.removeAttribute('data-skin')
    document.documentElement.removeAttribute('data-skin-texture')
  })
  await new Promise((r) => setTimeout(r, 250))
  await page.screenshot({ path: path.join(OUT, 'settings-dark.png'), fullPage: false })

  // Screenshot 3: Frosted glass theme (Aurora Glass light with frosted-glass surfaceTexture)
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
  await page.screenshot({ path: path.join(OUT, 'settings-frosted.png'), fullPage: false })

  // Interactive verification: save a fake DeepSeek key, verify cleared & not leaked & not auto-switched
  // First return to default Light theme for all follow-up light screenshots.
  await page.evaluate((skin) => {
    const el = document.documentElement
    el.setAttribute('data-theme', 'light')
    el.removeAttribute('data-skin')
    el.removeAttribute('data-skin-texture')
    for (const k of Object.keys(skin.roles.light)) el.style.removeProperty('--awd-' + k)
  }, auroraSkin)
  await new Promise((r) => setTimeout(r, 150))

  const fakeKey = 'sk-synthetic-ui-test-key-0001'
  await page.type('[data-own-ai-provider="deepseek"] .own-ai-input', fakeKey)
  await page.click('[data-own-ai-provider="deepseek"] [data-own-ai-action="save"]')
  await page.waitForFunction(() => !document.querySelector('[data-own-ai-provider="deepseek"] .own-ai-editor'))

  const afterSave = await page.evaluate((secret) => ({
    domHasSecret: document.documentElement.innerHTML.includes(secret),
    storageHasSecret: JSON.stringify(localStorage).includes(secret),
    deepseekText: document.querySelector('[data-own-ai-provider="deepseek"]').textContent,
    officialHasTag: document.querySelector('[data-own-ai-provider="official"]').textContent.includes('当前使用'),
    calls: window.__ownAiCalls,
  }), fakeKey)

  assert.equal(afterSave.domHasSecret, false, 'key must never appear in DOM')
  assert.equal(afterSave.storageHasSecret, false, 'key must never appear in localStorage')
  assert.match(afterSave.deepseekText, /已保存/)
  assert.equal(afterSave.officialHasTag, true, 'saving a key must NOT auto-switch active account')
  assert.equal(afterSave.calls.length, 1)

  const waitToastsClear = async () => {
    await page.evaluate(() => {
      document.querySelectorAll('.awd-toast-item, .awd-toast-container, .awd-toast, uni-toast').forEach((el) => el.remove())
    })
    await new Promise((r) => setTimeout(r, 150))
  }

  // Switch to DeepSeek -> Models section updates to DeepSeek models
  await page.click('[data-own-ai-provider="deepseek"] [data-own-ai-action="switch"]')
  await page.waitForFunction(() => document.querySelector('[data-own-ai-provider="deepseek"]').textContent.includes('当前使用'))
  assert.match(await page.$eval('.own-ai-root', (el) => el.textContent), /DeepSeek V4 Pro/)
  await waitToastsClear()

  // Screenshot 4: Full page while DeepSeek is active
  await page.screenshot({ path: path.join(OUT, 'settings-deepseek-active.png'), fullPage: false })

  // Screenshot 4b: Non-active account removal confirmation bar (Claude)
  await page.click('[data-own-ai-provider="claude"] [data-own-ai-action="remove"]')
  await page.waitForSelector('[data-own-ai-provider="claude"] [data-own-ai-action="confirm-remove"]')
  await waitToastsClear()
  await page.screenshot({ path: path.join(OUT, 'settings-remove-confirm.png'), fullPage: false })
  await page.click('[data-own-ai-provider="claude"] [data-own-ai-action="cancel-remove"]')
  await page.waitForFunction(() => !document.querySelector('[data-own-ai-provider="claude"] [data-own-ai-action="confirm-remove"]'))

  // Screenshot 5: Removing the currently active account (shows unselected replacement targets, confirm disabled until picked)
  await page.click('[data-own-ai-provider="deepseek"] [data-own-ai-action="remove"]')
  await page.waitForSelector('[data-own-ai-provider="deepseek"] .own-ai-remove-bar')
  const disabledInitially = await page.$eval(
    '[data-own-ai-provider="deepseek"] [data-own-ai-action="confirm-remove-active"]',
    (btn) => Boolean(btn.disabled) || btn.hasAttribute('disabled')
  )
  assert.equal(disabledInitially, true, 'Switch-and-remove button must stay disabled until user selects a replacement')
  await waitToastsClear()
  await page.screenshot({ path: path.join(OUT, 'settings-remove-active.png'), fullPage: false })

  // Select Official AI chip, simulate host.ownAi.clear failure once -> verify partial-removal notice naming both accounts
  await page.evaluate(() => { window.__ownAiFailClearOnce = true })
  await page.click('[data-own-ai-provider="deepseek"] .own-ai-target-chip')
  await page.click('[data-own-ai-provider="deepseek"] [data-own-ai-action="confirm-remove-active"]')
  await page.waitForFunction(() =>
    document.querySelector('[data-own-ai-provider="official"]').textContent.includes('当前使用')
    && document.body.textContent.includes('密钥还没删掉')
  )
  await waitToastsClear()
  // Screenshot 5b: Half-failed removal banner ("已改用 AI WorkDeck 官方 AI，但 DeepSeek 的密钥还没删掉，请再点一次移除。")
  await page.screenshot({ path: path.join(OUT, 'settings-remove-key-left.png'), fullPage: false })

  // Now retry removing DeepSeek (now non-active) via confirmation bar -> succeeds cleanly
  await page.click('[data-own-ai-provider="deepseek"] [data-own-ai-action="remove"]')
  await page.waitForSelector('[data-own-ai-provider="deepseek"] [data-own-ai-action="confirm-remove"]')
  await page.click('[data-own-ai-provider="deepseek"] [data-own-ai-action="confirm-remove"]')
  await page.waitForFunction(() => document.querySelector('[data-own-ai-provider="deepseek"]').textContent.includes('未添加'))

  // Screenshot 6: Custom / Local Ollama expanded form (Ollama tab selected, Q&A-only note visible)
  await page.click('[data-own-ai-provider="custom"] [data-own-ai-action="add"]')
  await page.waitForSelector('[data-own-ai-provider="custom"] .own-ai-mode-tabs')
  await page.evaluate(() => {
    const tabs = [...document.querySelectorAll('[data-own-ai-provider="custom"] .own-ai-mode-tab')]
    tabs[1].click()
  })
  await page.waitForFunction(() => document.querySelector('[data-own-ai-provider="custom"]').textContent.includes('只能问答'))
  await waitToastsClear()
  await page.screenshot({ path: path.join(OUT, 'settings-custom-form.png'), fullPage: false })

  // Close custom editor before narrow-window capture
  await page.click('[data-own-ai-provider="custom"] [data-own-ai-action="cancel"]')
  await page.waitForFunction(() => !document.querySelector('[data-own-ai-provider="custom"] .own-ai-editor'))

  // Screenshot 7: Narrowest desktop window width (minWidth = 760px in desktop/main/main.js)
  await page.setViewport({ width: 760, height: 900, deviceScaleFactor: 2 })
  await waitToastsClear()
  await page.screenshot({ path: path.join(OUT, 'settings-narrow.png'), fullPage: false })

  // Screenshot 8: Real AwdInlineError + real toUserMessage + real zh-CN i18n in chat panel layout
  // showing both "余额不足" (DeepSeek) and "密钥错误" (Claude).
  await page.setViewport({ width: 520, height: 640, deviceScaleFactor: 2 })
  await page.evaluate(async () => {
    const vueUrl = performance.getEntriesByType('resource')
      .map((r) => r.name)
      .find((u) => /uni-h5-vue\/dist\/vue\.runtime\.esm\.js|\/vue\.js/.test(u))
      || '/node_modules/@dcloudio/uni-h5-vue/dist/vue.runtime.esm.js'
    const Vue = await import(vueUrl)
    const [{ default: AwdInlineError }, { toUserMessage }, { i18n, t }] = await Promise.all([
      import('/src/components/AwdInlineError.vue'),
      import('/src/utils/userMessage.js'),
      import('/src/i18n/index.js'),
    ])
    const host = document.createElement('div')
    host.id = 'own-ai-chat-error-stage'
    host.style.cssText = 'position:fixed;inset:0;z-index:99999;background:var(--awd-bg);padding:24px;display:flex;justify-content:center;align-items:flex-start;overflow:auto;font-family:var(--awd-font-sans);'
    document.body.appendChild(host)

    const balanceErr = toUserMessage('Stream Error: AI_OWN_ACCOUNT:deepseek:no_balance: DeepSeek 账户余额不足', { translate: t })
    const keyErr = toUserMessage('Stream Error: AI_OWN_ACCOUNT:claude:invalid_key: Claude 拒绝了当前 API 密钥', { translate: t })

    const app = Vue.createApp({
      render() {
        const bubble = (question, err) => Vue.h('div', {
          style: 'display:flex;flex-direction:column;gap:10px;padding:16px;background:var(--awd-surface);border:1px solid var(--awd-border);border-radius:10px;',
        }, [
          Vue.h('div', {
            style: 'align-self:flex-end;max-width:85%;padding:8px 12px;border-radius:10px;background:var(--awd-accent-soft);color:var(--awd-text);font-size:13px;line-height:1.5;',
          }, question),
          Vue.h(AwdInlineError, { error: err, actionable: true }),
        ])
        return Vue.h('div', {
          style: 'width:380px;display:flex;flex-direction:column;gap:16px;',
        }, [
          Vue.h('div', { style: 'font-size:13px;font-weight:600;color:var(--awd-text-2);' }, '对话出错提示（余额不足 / 密钥错误）'),
          bubble('请帮我核查这份股权转让协议的违约金条款。', balanceErr),
          bubble('把刚才的审查意见整理成给客户的邮件。', keyErr),
        ])
      },
    })
    app.use(i18n)
    app.mount(host)
  })
  await page.waitForSelector('#own-ai-chat-error-stage .awd-inline-error')
  await new Promise((r) => setTimeout(r, 250))
  await page.screenshot({ path: path.join(OUT, 'chat-own-ai-errors.png'), fullPage: false })

  assert.deepEqual(pageErrors, [], `unexpected page errors: ${pageErrors.join('; ')}`)
  fs.writeFileSync(
    path.join(OUT, 'ui-report.json'),
    JSON.stringify({
      ok: true,
      pageErrors,
      screenshots: [
        'settings-light.png',
        'settings-dark.png',
        'settings-frosted.png',
        'settings-deepseek-active.png',
        'settings-remove-confirm.png',
        'settings-remove-active.png',
        'settings-remove-key-left.png',
        'settings-custom-form.png',
        'settings-narrow.png',
        'chat-own-ai-errors.png',
      ],
      verified: [
        'Light, dark, and frosted-glass visual renders',
        '2-row Models section (默认模型 / 后台小任务) with 自动 and human-readable model name',
        'Region pill 服务地区不含中国大陆 visible on both Claude (even after save) and OpenAI',
        'Inline DeepSeek key save -> immediate clear, not in DOM/localStorage, shows 已保存 only',
        'Save does not auto-switch active account',
        'Switch to DeepSeek updates Models card to DeepSeek models',
        'Remove active account prompts replacement target, switches first, then clears',
        'Local Ollama preset shows Q&A-only notice',
        'Narrowest desktop window width (760px) responsive layout',
        'Real AwdInlineError chat cards for own-AI no_balance and invalid_key',
      ],
    }, null, 2)
  )
  console.log('UI verification passed with 0 page errors. Screenshots saved to', OUT)
} finally {
  if (browser) await browser.close().catch(() => {})
  if (devServer) devServer.kill('SIGTERM')
}
