// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// film r2 #14 的真排版检查：无头 Chrome（带 --use-mock-keychain --password-store=basic，只访问 127.0.0.1）里打开问题栏、展开「加一列」，
// 1440×900 与 1440×700 下列名、问题、类型和「加入并运行这一列」都整个落在插件可见区域里，不用滚动。
// 需要 CHROME_PATH（Chrome for Testing 可执行文件）；没有时跳过（JSDOM 的结构检查在 film-r2.test.mjs）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const repo = path.resolve(here, '../../..')
const CHROME = process.env.CHROME_PATH

test('film r2 #14：问题栏「加一列」整张表单在 900 与 700 高的窗口里都看得见、点得到', { skip: !CHROME && '没有 CHROME_PATH' }, async (t) => {
  const puppeteer = createRequire(path.join(repo, 'frontend/package.json'))('puppeteer-core')
  const { start } = await import('./harness/serve.mjs')
  const server = await start(0)
  const browser = await puppeteer.launch({ executablePath: CHROME, headless: true, args: ['--use-mock-keychain', '--password-store=basic', '--no-first-run', '--no-default-browser-check', '--disable-extensions'] })
  t.after(async () => { await browser.close(); server.close() })
  const page = await browser.newPage()
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
  for (const height of [900, 700]) {
    await page.setViewport({ width: 1440, height })
    await page.goto('http://127.0.0.1:' + server.address().port + '/?scene=done&lang=zh', { waitUntil: 'load' })
    let f = null
    for (let i = 0; i < 150 && !f; i++) { f = page.frames().find((x) => x.url().includes('/web/index.html')); if (!f) await sleep(100) }
    await f.waitForSelector('.tr-top', { timeout: 15000 })
    await sleep(300)
    await f.click('[data-act="questions"]')
    await sleep(300)
    if (await f.$('[data-act="addColOpen"]')) { await f.click('[data-act="addColOpen"]'); await sleep(300) }
    const r = await f.evaluate(() => {
      const box = (sel) => { const el = document.querySelector(sel); if (!el) return null; const b = el.getBoundingClientRect(); return { top: b.top, bottom: b.bottom } }
      return { vh: innerHeight, items: ['#nc-name', '#nc-q', '#nc-type', '[data-act="addCol"]'].map((s) => [s, box(s)]) }
    })
    for (const [sel, b] of r.items) {
      assert.ok(b, sel + ' 存在（' + height + '）')
      assert.ok(b.top >= 0 && b.bottom <= r.vh, sel + ' 在可见区域里（窗口 ' + height + '，插件高 ' + r.vh + '，元素 ' + Math.round(b.top) + '–' + Math.round(b.bottom) + '）')
    }
  }
})
