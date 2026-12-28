// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { existsSync } from 'node:fs'
import { createRequire } from 'node:module'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { protectDirectory, readSession, stateDir } from './auth.mjs'

export function browserPath() {
  const candidates = process.platform === 'darwin' ? [
    '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge',
  ] : process.platform === 'win32' ? [
    path.join(process.env.PROGRAMFILES || '', 'Google/Chrome/Application/chrome.exe'),
    path.join(process.env['PROGRAMFILES(X86)'] || '', 'Microsoft/Edge/Application/msedge.exe'),
  ] : ['/usr/bin/google-chrome', '/usr/bin/google-chrome-stable', '/usr/bin/chromium', '/usr/bin/chromium-browser', '/usr/bin/microsoft-edge']
  const executable = candidates.find(existsSync)
  if (!executable) throw new Error('Quickstart requires installed Chrome, Edge, or Chromium; install a supported browser before running quickstart')
  return executable
}
export async function openDemo(url, { headless = process.env.AWD_HEADLESS === '1' } = {}) {
  let stage = 'preflight', browser
  try {
    const executablePath = browserPath()
    const require = createRequire(new URL('../../frontend/package.json', import.meta.url))
    const puppeteer = require('puppeteer-core')
    const userDataDir = path.join(stateDir, 'browser')
    await protectDirectory(userDataDir)
    const session = await readSession()
    stage = 'browser-launch'
    browser = await puppeteer.launch({ executablePath, userDataDir, pipe: true, headless, defaultViewport: { width: 1440, height: 1000 }, args: ['--window-size=1440,1000', '--use-mock-keychain', '--password-store=basic'] })
    stage = 'session-setup'
    const [page] = await browser.pages()
    // Only the ordinary H5 session enters the renderer; no desktop launch credential exists in this flow.
    await page.evaluateOnNewDocument((origin, session) => {
      if (location.origin !== origin || window !== window.top) return
      localStorage.setItem('checkba_session_id', JSON.stringify({ type: 'string', data: session.sessionId }))
      localStorage.setItem('checkba_user', JSON.stringify({ type: 'object', data: session.user }))
    }, new URL(url).origin, session)
    stage = 'navigation'
    await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 120000 })
    stage = 'rendered-demo'
    await page.waitForFunction(() => ['01-购销合同', '02-补充协议', '03-签收单', '04-沟通记录'].every(name => document.body.innerText.includes(name)), { timeout: 120000 })
    return browser
  } catch {
    await browser?.close().catch(() => {})
    // Never print browser errors: they can contain URLs, profile paths or session values.
    throw new Error(stage)
  }
}
if (process.argv[1] === fileURLToPath(import.meta.url)) {
  try {
    if (process.argv.includes('--preflight')) browserPath()
    else {
      const browser = await openDemo(process.argv[2])
      console.log('[quickstart] demo-ready (authenticated browser, four synthetic documents)')
      for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => browser.close().finally(() => process.exit(0)))
      if (process.env.AWD_ACCEPTANCE === '1') await browser.close()
      else await new Promise(resolve => browser.once('disconnected', resolve))
    }
  } catch (error) {
    const stage = ['preflight', 'browser-launch', 'session-setup', 'navigation', 'rendered-demo'].includes(error.message) ? error.message : 'preflight'
    console.error(`[quickstart] Browser startup failed at ${stage}; no browser/session details logged`)
    process.exitCode = 1
  }
}
