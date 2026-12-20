// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'
import { mkdirSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import puppeteer from 'puppeteer-core'
const root = fileURLToPath(new URL('../../', import.meta.url))
const fixture = fileURLToPath(new URL('./', import.meta.url))
const output = process.env.COURTLISTENER_SHOTS || '/tmp/courtlistener-shots-2564'
mkdirSync(output, { recursive: true })
const app = readFileSync(`${root}src/App.vue`, 'utf8')
const start = app.indexOf("html,\nhtml[data-theme='light']")
assert.ok(start >= 0)
const fontStart = app.indexOf(':root {')
const fonts = app.slice(fontStart, app.indexOf('}', fontStart) + 1)
const tokens = fonts + app.slice(start, app.indexOf('</style>', start))
const server = await createServer({ configFile: false, root: fixture, plugins: [vue()], resolve: {
  alias: [{ find: '@/services/api.js', replacement: `${fixture}mock-api.js` }, { find: '@/utils/auth.js', replacement: `${fixture}mock-api.js` }, { find: '@/utils/chatClipboard.js', replacement: `${fixture}mock-api.js` }, { find: '@', replacement: `${root}src` }], dedupe: ['vue'],
}, server: { host: '127.0.0.1', port: 0, fs: { allow: [root] } } })
await server.listen()
let browser
try {
  browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, args: ['--use-mock-keychain', '--password-store=basic'] })
  const page = await browser.newPage()
  const errors = [], outbound = []
  page.on('pageerror', e => errors.push(e.message))
  await page.setRequestInterception(true)
  page.on('request', req => {
    if (!req.url().startsWith(server.resolvedUrls.local[0]) && !req.url().startsWith('data:')) { outbound.push(req.url()); req.abort() }
    else req.continue()
  })
  await page.setViewport({ width: 1440, height: 1000 })
  await page.goto(server.resolvedUrls.local[0])
  await page.waitForFunction(() => window.ready && !document.querySelector('#courtlistener-token').disabled)
  await page.addStyleTag({ content: `${tokens}\nhtml,body,#app{margin:0;min-height:100%;font-family:var(--awd-font-sans)}*{box-sizing:border-box}.fixture{display:grid;grid-template-columns:minmax(0,1fr) 330px minmax(0,1fr);gap:20px;padding:24px;background:var(--awd-bg);min-height:100vh}.settings,.references,.reader{min-width:0}.reader{height:900px}.reference-paper{box-shadow:none}.panel-view .fixture{display:block}.panel-view .settings{max-width:800px;margin:auto}.panel-view .references,.panel-view .reader{display:none}@media(max-width:700px){.fixture{display:block;padding:16px}.reader{height:800px}}` })
  const action = n => `.connector-actions button:nth-child(${n})`
  assert.equal(await page.$eval(action(3), el => el.disabled), true)
  assert.deepEqual(await page.evaluate(() => window.mock.calls), [])
  await page.screenshot({ path: `${output}/unconfigured-en-US-light.png`, fullPage: true })
  await page.type('#courtlistener-token', 'synthetic-token-2564')
  assert.equal(await page.$eval('#courtlistener-token', el => el.type), 'password')
  await page.click(action(1))
  await page.waitForFunction(() => window.mock.state.configured && document.querySelector('#courtlistener-token').value === '')
  assert.equal(await page.$eval(action(3), el => el.disabled), true, 'saved but disabled does not allow outbound probes')
  await page.click(action(2))
  await page.waitForFunction(() => !document.querySelector('.connector-actions button:nth-child(3)').disabled)
  await page.evaluate(() => { window.mock.pauseTest = true })
  await page.click(action(3))
  await page.waitForFunction(() => !!window.finishProbe)
  await page.screenshot({ path: `${output}/testing-en-US-light.png`, fullPage: true })
  await page.evaluate(() => { window.mock.pauseTest = false; window.finishProbe() })
  await page.waitForFunction(() => document.querySelector('.courtlistener-connector [role=status]')?.textContent === 'Connection tested')
  for (const code of ['unauthorized', 'rate_limited', 'network_error']) {
    await page.evaluate(code => { window.mock.error = code }, code)
    await page.click(action(3))
    await page.waitForSelector('[role=alert]')
    const message = await page.$eval('[role=alert]', el => el.textContent)
    assert.match(message, { unauthorized: /token/, rate_limited: /limit/, network_error: /connection/ }[code])
    await page.screenshot({ path: `${output}/${code}-en-US-light.png`, fullPage: true })
  }
  await page.evaluate(() => { window.mock.error = '' })
  await page.click(action(3))
  await page.waitForFunction(() => !document.querySelector('[role=alert]'))
  for (const locale of ['en-US', 'zh-CN']) for (const theme of ['light', 'dark']) {
    await page.evaluate(({ locale, theme }) => { window.setLocale(locale); document.documentElement.dataset.theme = theme }, { locale, theme })
    await page.screenshot({ path: `${output}/enabled-${locale}-${theme}.png`, fullPage: true })
    await page.evaluate(() => document.body.classList.add('panel-view'))
    await page.screenshot({ path: `${output}/mcp-panel-${locale}-${theme}.png`, fullPage: true })
    const surfaces = await page.evaluate(() => ['.courtlistener-connector', '.local-mcp', '.mcp-card'].map(selector => {
      const card = document.querySelector(selector), style = getComputedStyle(card)
      return [style.backgroundColor, style.border, style.borderRadius, style.padding, getComputedStyle(card.querySelector('h3')).fontSize]
    }))
    assert.deepEqual(surfaces[0], surfaces[1], 'CourtListener and local MCP share the same card surface and heading')
    assert.deepEqual(surfaces[0], surfaces[2], 'CourtListener and connection cards share the same card surface and heading')
    await page.evaluate(() => document.body.classList.remove('panel-view'))
  }
  await page.click('.reference-open')
  await page.click('.reference-source-button')
  assert.equal(await page.evaluate(() => window.openedUrls[0]), 'https://www.courtlistener.com/opinion/42/acme/')
  await page.setViewport({ width: 360, height: 900 })
  for (const locale of ['en-US', 'zh-CN', 'ar-SA']) {
    await page.evaluate(locale => window.setLocale(locale), locale)
    assert.ok(await page.evaluate(() => document.body.scrollWidth <= innerWidth), `${locale} must fit narrow viewport`)
  }
  await page.click(action(4))
  await page.waitForFunction(() => !window.mock.state.configured && document.querySelector('.connector-actions button:nth-child(3)').disabled)
  await page.type('#courtlistener-token', 'unsaved-synthetic-token')
  await page.evaluate(() => { window.mock.generation++; window.mock.state = { scopeToken: 'other-fixture', configured: false, enabled: false } })
  await page.waitForFunction(() => document.querySelector('#courtlistener-token').value === '')
  assert.deepEqual(errors, [])
  assert.deepEqual(outbound, [])
  // The actual entry remains wired to these components and the trusted receipt parser.
  assert.match(readFileSync(`${root}src/components/admin/McpConnectionsPanel.vue`, 'utf8'), /<CourtListenerConnectorCard\s*\/>/)
  assert.match(readFileSync(`${root}src/components/AgentMessage/RootBubble.vue`, 'utf8'), /referencesFromTools\(props.bubble.processes/)
  console.log('PASS: real McpConnectionsPanel and sibling surface parity, masked token, save/enable/test/clear, 401/429/network feedback, account switch, official source, EN/ZH light/dark, RTL/narrow layout, zero outbound calls. Synthetic HTTP data; real provider account unverified.')
} finally { await browser?.close(); await server.close() }
