// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { mkdirSync } from 'node:fs'
import { start } from './harness/serve.mjs'
const CHROME = process.env.CHROME_PATH
test('notification popover stays visible and navigates in English and RTL Arabic', { skip: !CHROME }, async t => {
  const puppeteer = createRequire(new URL('../../../frontend/package.json', import.meta.url))('puppeteer-core')
  const server = await start(0)
  const browser = await puppeteer.launch({ executablePath: CHROME, headless: true,
    args: ['--use-mock-keychain', '--password-store=basic', '--no-first-run', '--no-default-browser-check', '--disable-extensions'] })
  t.after(async () => { await browser.close(); server.close() })
  const page = await browser.newPage()
  await page.emulateMediaFeatures([{name: 'prefers-reduced-motion', value: 'reduce'}])
  const errors = []
  page.on('pageerror', e => errors.push(e.message))
  for (const [lang, width] of [['en', 1440], ['ar', 900], ['en', 600]]) {
    await page.setViewport({ width, height: 900 })
    await page.goto(`http://127.0.0.1:${server.address().port}/?scene=done&lang=${lang}&collab=1&bare=1`, { waitUntil: 'networkidle0' })
    const frame = page.frames().find(f => f.url().includes('/web/index.html'))
    await frame.waitForSelector('[data-act="notifications"]')
    await frame.click('[data-act="notifications"]')
    await frame.waitForSelector('[data-m="notifyOpen"]')
    await frame.evaluate(async () => { await Promise.all(document.getAnimations().map(a => a.finished.catch(() => {}))) })
    const box = await frame.evaluate(() => { const b = document.getElementById('menu').getBoundingClientRect(); return { x: b.x, right: b.right, top: b.top, bottom: b.bottom, width: innerWidth, height: innerHeight } })
    assert.ok(box.x >= -1 && box.right <= box.width + 1 && box.top >= 0 && box.bottom <= box.height, JSON.stringify(box))
    if (process.env.TABULAR_SCREENSHOTS) {
      mkdirSync(process.env.TABULAR_SCREENSHOTS, { recursive: true })
      await page.screenshot({ path: `${process.env.TABULAR_SCREENSHOTS}/notifications-${lang}-${width}.png` })
    }
    await frame.click('[data-m="notifyOpen"]')
    await frame.waitForSelector('#cm-body')
    assert.equal(await frame.$('.notification-badge'), null)
    await frame.click('[data-act="export"]')
    await frame.waitForSelector('[data-m="auditExport"]')
    await frame.evaluate(async () => { await Promise.all(document.getAnimations().map(a => a.finished.catch(() => {}))) })
    if (process.env.TABULAR_SCREENSHOTS) await page.screenshot({ path: `${process.env.TABULAR_SCREENSHOTS}/audit-export-${lang}-${width}.png` })
  }
  assert.deepEqual(errors, [])
})
