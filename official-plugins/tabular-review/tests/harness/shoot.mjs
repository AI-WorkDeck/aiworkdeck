// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 无头 Chrome 截图：假宿主 + 真插件（sandbox iframe）。不弹窗口，不访问外网。
// 用法：CHROME_PATH=<Chrome for Testing> [TR_DEMO_DATA=<data.json>] node shoot.mjs <输出目录> [名字片段]
// TR_LANGS=zh,en,ar 选语言（ar 用于检查从右往左）。puppeteer-core 取自 frontend/node_modules。
import { createRequire } from 'node:module'
import path from 'node:path'
import fs from 'node:fs'
import { fileURLToPath } from 'node:url'
import { start } from './serve.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const repo = path.resolve(here, '../../../..')
const puppeteer = createRequire(path.join(repo, 'frontend/package.json'))('puppeteer-core')
const CHROME = process.env.CHROME_PATH
if (!CHROME) { console.error('set CHROME_PATH'); process.exit(2) }
const OUT = path.resolve(process.argv[2] || path.join(here, 'shots'))
const only = process.argv[3]
fs.mkdirSync(OUT, { recursive: true })

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
// 每个场景：宿主场景名 + 进入后在插件里做的事
const SCENES = {
  firstrun: { scene: 'firstrun' },
  choosing: { scene: 'choosing', act: async (f) => { await f.click('input[data-sall]') } },
  running: { scene: 'running', act: async (f) => { await scrollTo(f, 'td.c-running') } },
  interrupted: { scene: 'interrupted' },
  done: { scene: 'done' },
  side: { scene: 'done', act: async (f, focus) => { await openCell(f, focus, 0) } },
  // 右侧栏打开修改框并输入（轮询期间不会被冲掉，review-2407 #1）
  edit: { scene: 'done', act: async (f, focus) => {
    await openCell(f, focus, 2)
    await f.click('[data-act="edit"]')
    await sleep(200)
    const box = (await f.$('#ed-v')) ? '#ed-v' : '#ed-note'
    await f.evaluate((sel) => { const el = document.querySelector(sel); el.value = '' }, box)
    await f.type(box, (await f.evaluate(() => document.documentElement.lang)).startsWith('zh') ? '以第二号补充协议为准' : 'Per amendment No. 2')
  } },
  // 文字列的修改框：多行（film r1 #7）；右侧栏开着时选靠右的列，整列滚进视野、不留半截空白列（film r1 #9）
  edittext: { scene: 'done', act: async (f, focus) => {
    const col = await f.evaluate(() => { const th = [...document.querySelectorAll('th[data-col]')].reverse().find((x) => x.querySelector('.th-btn').title && x.dataset.col); return th && th.dataset.col })
    await openCellById(f, focus, col)
    await f.click('[data-act="edit"]')
  } },
  budget: { scene: 'budget' },
  check: { scene: 'done', act: async (f) => { await f.click('[data-chip="c:check"]') } },
  // AI 一格也没标需核对时点“需核对”：空表要说清为什么（film r1 #12）
  checkempty: { scene: 'done', params: { nocheck: '1' }, act: async (f) => { await f.click('[data-chip="c:check"]') } },
  exportmenu: { scene: 'done', act: async (f) => { await f.click('[data-act="export"]') } },
  // film r2：问题栏展开「加一列」（表单在栏底，任何窗口高度下都看得见，#14）；筛选「需核对」时的导出菜单（行与格子的单位，#17）
  questions: { scene: 'done', act: async (f) => {
    await f.click('[data-act="questions"]'); await sleep(200)
    await f.click('[data-act="addColOpen"]'); await sleep(200)
    await f.type('#nc-name', (await f.evaluate(() => document.documentElement.lang)).startsWith('zh') ? '违约金' : 'Liquidated damages')
  } },
  exportfiltered: { scene: 'done', act: async (f) => { await f.click('[data-chip="c:check"]'); await sleep(200); await f.click('[data-act="export"]') } },
  signedout: { scene: 'signedout' },
  partial: { scene: 'done', act: async (f) => {
    const id = await f.evaluate(() => { const m = document.querySelector('.fmeta.warn'); return m && m.closest('tr').dataset.row })
    if (!id) return
    const col = await f.evaluate((rid) => { const td = document.querySelector('tr[data-row="' + rid + '"] td.c-partial'); return td ? td.dataset.cell.split('|')[1] : null }, id)
    await openCellById(f, id, col)
  } },
  scan: { scene: 'done', act: async (f) => {
    await scrollTo(f, 'td.rowmsg.err')
    await f.evaluate(() => { const td = [...document.querySelectorAll('td.rowmsg')].find((x) => /扫描|Scanned/.test(x.textContent)); if (td) td.click() })
  } }
}
async function scrollTo(f, sel) {
  // 行是虚拟化的：一页一页往下滚，直到目标行挂上
  for (let i = 0; i < 40; i++) {
    const hit = await f.evaluate((s) => { const el = document.querySelector(s); if (!el) return false; const w = document.querySelector('.grid-wrap'); w.scrollTop = Math.max(0, el.closest('tr').offsetTop - 37 - 72 * 3); return true }, sel)
    if (hit) { await sleep(150); return true }
    await f.evaluate(() => { const w = document.querySelector('.grid-wrap'); w.scrollTop += w.clientHeight })
    await sleep(80)
  }
  return false
}
async function openCellById(f, id, col) {
  await scrollTo(f, 'tr[data-row="' + id + '"]')
  await f.evaluate((rid, c) => {
    const btn = c ? document.querySelector('td[data-cell="' + rid + '|' + c + '"] .cell') : document.querySelector('tr[data-row="' + rid + '"] .cell')
    if (btn) btn.click()
  }, id, col)
  await sleep(500)
}
async function openCell(f, focus, colIndex) {
  const col = await f.evaluate((i) => { const th = document.querySelectorAll('th[data-col]')[i]; return th && th.dataset.col }, colIndex)
  await openCellById(f, focus, col)
}

const server = await start(0)
const base = 'http://127.0.0.1:' + server.address().port + '/'
const browser = await puppeteer.launch({ executablePath: CHROME, headless: true, args: ['--use-mock-keychain', '--password-store=basic', '--no-first-run', '--no-default-browser-check', '--hide-scrollbars', '--disable-extensions'] })
const page = await browser.newPage()
const problems = []
page.on('pageerror', (e) => problems.push('page: ' + e.message))
page.on('console', (m) => { if (m.type() === 'error') problems.push('console: ' + m.text()) })
page.on('requestfailed', (r) => problems.push('request failed: ' + r.url()))
const names = []
// TR_HEIGHTS=900,700 另拍矮窗口（文件名带 -700）；TR_PAIRS=light-zh,dark-en 只拍这几种主题 × 语言
const pairs = process.env.TR_PAIRS ? new Set(process.env.TR_PAIRS.split(',')) : null
for (const [name, spec] of Object.entries(SCENES)) {
  for (const theme of ['light', 'dark']) {
    for (const lang of (process.env.TR_LANGS || 'zh,en').split(',')) {
     for (const height of (process.env.TR_HEIGHTS || '900').split(',').map(Number)) {
      const file = name + '-' + theme + '-' + lang + (height !== 900 ? '-' + height : '') + '.png'
      if (only && !file.includes(only)) continue
      if (pairs && !pairs.has(theme + '-' + lang)) continue
      await page.setViewport({ width: 1440, height, deviceScaleFactor: 1 })
      await page.goto(base + '?' + new URLSearchParams(Object.assign({ scene: spec.scene, theme, lang }, spec.params || {})), { waitUntil: 'load' })
      let frame = null
      for (let i = 0; i < 150 && !frame; i++) { frame = page.frames().find((f) => f.url().includes('/web/index.html')); if (!frame) await sleep(100) }
      if (!frame) throw new Error('plugin frame did not load for ' + file)
      await frame.waitForSelector('.tr, .tr-msg', { timeout: 15000 })
      await sleep(400)
      const focus = await page.evaluate(() => window.__focus)
      if (spec.act) await spec.act(frame, focus)
      await sleep(600)
      await page.screenshot({ path: path.join(OUT, file) })
      names.push(file)
     }
    }
  }
}
await browser.close()
server.close()
console.log('shots:', names.length, OUT)
if (problems.length) console.log('PROBLEMS\n' + [...new Set(problems)].join('\n'))
