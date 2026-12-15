#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2363：打开 Word 时纸张四周先露一帧 LibreOffice 默认灰底，等 ready 后的
// set_app_theme 才换成主题色。修法是宿主主题在 boot 时就带进 worker（?theme= →
// zetaOfficeBoot appTheme → self.__awdAppTheme），bootDoc 开第一个文档前先写配色。
// 本测试把 ready 之后经 relay 发来的 set_app_theme 挡掉，只留 boot 时那一次，
// 再看纸张左侧工作区的像素：浅色 = #DEE6E1，深色 = #101413。
// BOOT_THEME_REVERT=1 把 bootDoc 里的那一次也去掉，两种主题都应转红（还原病灶）。
// 构建 wrapper 后运行；LOWA_ENGINE_DIR 选引擎；BOOT_THEME_OUT 存截图（默认临时目录）。
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { PNG } from 'pngjs'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const out = process.env.BOOT_THEME_OUT || fs.mkdtempSync(path.join(os.tmpdir(), 'awd-boot-theme-'))
fs.mkdirSync(out, { recursive: true })
const revert = process.env.BOOT_THEME_REVERT === '1'
const BOOT_CALL = 'EXEC.set_app_theme({ mode: self.__awdAppTheme })'
const HANDLER = '  set_app_theme(p) {\n'

function patchServed(urlPath, content) {
  if (!urlPath.endsWith('/office_thread.js')) return content
  let s = content.toString('utf8')
  if (!s.includes(BOOT_CALL) || !s.includes(HANDLER)) throw new Error('worker patch anchors not found')
  s = s.replace(BOOT_CALL, revert ? '({ success: true })' : 'EXEC.set_app_theme({ mode: self.__awdAppTheme, boot: true })')
  s = s.replace(HANDLER, HANDLER + '    if (!(p && p.boot)) return { success: true, skipped: true };\n')
  return Buffer.from(s, 'utf8')
}

const EXPECT = { light: [0xDE, 0xE6, 0xE1], dark: [0x10, 0x14, 0x13] }
const results = []
function check(name, ok, detail) { results.push(!!ok); console.log(`${ok ? 'PASS' : 'FAIL'} ${name}${detail === undefined ? '' : ' ' + JSON.stringify(detail)}`) }

// 纸张左侧的工作区：画布左缘（竖排标尺之外）到纸张之间的一条竖带，取众数颜色。
function workspaceColour(png) {
  const counts = new Map()
  for (let y = Math.floor(png.height * 0.3); y < Math.floor(png.height * 0.6); y++) {
    for (let x = 24; x < 40; x++) {
      const o = (y * png.width + x) * 4
      const k = (png.data[o] << 16) | (png.data[o + 1] << 8) | png.data[o + 2]
      counts.set(k, (counts.get(k) || 0) + 1)
    }
  }
  const [k] = [...counts.entries()].sort((a, b) => b[1] - a[1])[0]
  return [(k >> 16) & 255, (k >> 8) & 255, k & 255]
}
const near = (a, b) => a.every((v, i) => Math.abs(v - b[i]) <= 3)

preflight()
const puppeteer = await loadPuppeteer()
const server = await startServer({ patchServed })
const browser = await launchBrowser(puppeteer)
try {
  for (const theme of ['light', 'dark']) {
    const page = await openEditor(browser, { clipboard: false, viewport: { width: 1200, height: 800 }, query: 'theme=' + theme })
    await page.waitForFunction(() => document.body.innerText.includes('ui_ready') || !!window.__loExecutor, { timeout: 240000 })
    await new Promise((r) => setTimeout(r, 3000))
    const canvas = await page.$('#qtcanvas')
    const file = path.join(out, `boot-${theme}${revert ? '-revert' : ''}.png`)
    await canvas.screenshot({ path: file })
    const got = workspaceColour(PNG.sync.read(fs.readFileSync(file)))
    check(`${theme}: workspace beside the page is the theme colour from boot`, near(got, EXPECT[theme]), { got, want: EXPECT[theme] })
    await page.close()
  }
} finally {
  await browser.close()
  server.close()
}
console.log('screenshots: ' + out)
const ok = results.every(Boolean)
console.log(ok ? 'ALL PASS' : 'FAILED')
process.exit(ok ? 0 : 1)
