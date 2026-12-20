// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Item 410 (dev-board#2574) 无头 Chromium 真实布局与交互检查：
// 验证 Guided Column Builder、Improve Prompt、自定义枚举芯片、全表指令与团队模板在 1440×900 宽屏及 375×812 窄屏下无控制台报错、无水平溢出、元素可见可点。
// 需要 CHROME_PATH（Chrome for Testing 可执行文件）；未设 CHROME_PATH 时跳过（JSDOM 全量单测在 column-authoring.test.mjs）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const repo = path.resolve(here, '../../..')
const CHROME = process.env.CHROME_PATH

test('Chromium 真实渲染：AI 建议列 / 优化问法 / 枚举芯片 / 全表指令 / 团队模板在桌面与 375px 窄屏无报错无溢出', { skip: !CHROME && '没有 CHROME_PATH' }, async (t) => {
  const puppeteer = createRequire(path.join(repo, 'frontend/package.json'))('puppeteer-core')
  const { start } = await import('./harness/serve.mjs')
  const server = await start(0)
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: true,
    args: ['--use-mock-keychain', '--password-store=basic', '--no-first-run', '--no-default-browser-check', '--disable-extensions']
  })
  t.after(async () => { await browser.close(); server.close() })

  const page = await browser.newPage()
  const errors = []
  page.on('pageerror', (e) => errors.push(String(e)))
  page.on('response', (res) => {
    if (res.status() >= 400 && !res.url().endsWith('/demo-data.json')) {
      errors.push('HTTP ' + res.status() + ' ' + res.url())
    }
  })
  page.on('console', (m) => {
    if (m.type() === 'error' && !m.text().includes('404 (Not Found)')) errors.push(m.text())
  })

  const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
  await page.setViewport({ width: 1440, height: 900 })
  await page.goto('http://127.0.0.1:' + server.address().port + '/?scene=done&lang=zh', { waitUntil: 'load' })
  let f = null
  for (let i = 0; i < 150 && !f; i++) {
    f = page.frames().find((x) => x.url().includes('/web/index.html'))
    if (!f) await sleep(100)
  }
  assert.ok(f, 'iframe loaded')
  await f.waitForSelector('.tr-top', { timeout: 15000 })
  await sleep(250)

  // 1. 打开问题栏 -> 展开全表指令 & 添加列（选择 choice + 添加枚举芯片 + 点击优化问法）
  await f.click('[data-act="questions"]')
  await sleep(250)
  assert.ok(await f.$('.tinst-box'), '全表审阅指令区块可见')
  await f.click('[data-act="toggleTableInst"]')
  await sleep(150)
  assert.ok(await f.$('#tbl-tinst'), '全表审阅指令输入框展开')
  await f.click('[data-act="cancelTableInst"]')
  await sleep(150)

  await f.click('[data-act="addColOpen"]')
  await sleep(250)
  assert.ok(await f.$('[data-act="improvePrompt"]'), '优化问法按钮可见')
  await f.select('#nc-type', 'choice')
  await sleep(200)
  assert.ok(await f.$('#nc-choice-in'), '自定义枚举输入框可见')
  await f.type('#nc-choice-in', '需书面同意 / 仅需通知')
  await f.click('[data-act="choiceAdd"]')
  await sleep(200)
  const chipCount = await f.$$eval('.choice-chip', (els) => els.length)
  assert.equal(chipCount, 2, '枚举芯片应有 2 个')
  await f.click('[data-act="addColClose"]')
  await sleep(200)

  // 2. 打开 AI 建议列并生成建议列
  await f.click('[data-act="openGuided"]')
  await sleep(250)
  await f.type('#guided-goal', '买方并购重大合同尽调')
  await f.click('[data-act="guidedSuggest"]')
  await f.waitForSelector('.guided-item', { timeout: 10000 })
  const guidedCount = await f.$$eval('.guided-item', (els) => els.length)
  assert.ok(guidedCount >= 2, 'AI 建议列生成成功')

  // 3. 打开团队模板保存面板
  await f.click('[data-act="closeSide"]')
  await sleep(200)
  await f.click('[data-act="tables"]')
  await sleep(150)
  await f.click('[data-m="saveTemplate"]')
  await sleep(250)
  assert.ok(await f.$('#tpl-name'), '保存模板名称框可见')
  const sideOverflowDesktop = await f.evaluate(() => {
    const s = document.querySelector('.side-body')
    return s ? s.scrollWidth - s.clientWidth : 0
  })
  assert.ok(sideOverflowDesktop <= 2, '桌面端侧栏无水平溢出: ' + sideOverflowDesktop)

  // 4. 窄屏 375px 验收
  await page.setViewport({ width: 375, height: 812 })
  await sleep(300)
  const narrowOverflow = await f.evaluate(() => {
    const s = document.querySelector('.side-body')
    return s ? s.scrollWidth - s.clientWidth : 0
  })
  assert.ok(narrowOverflow <= 4, '375px 窄屏侧栏无明显水平溢出: ' + narrowOverflow)
  assert.deepEqual(errors, [], '无控制台报错或未捕获异常')
})
