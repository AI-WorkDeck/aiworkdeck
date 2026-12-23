#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2363：打开 Word 时纸张四周先露一帧 LibreOffice 默认灰底，等 ready 后的
// set_app_theme 才换成主题色。修法是宿主主题在 boot 时就带进 worker（?theme= →
// zetaOfficeBoot appTheme → self.__awdAppTheme），bootDoc 开第一个文档前先写配色。
// 本测试把 ready 之后经 relay 发来的 set_app_theme 挡掉，只留 boot 时那一次，
// 再看纸张左侧工作区的像素：浅色、深色都是所选品牌的 canvas。
// 第二轮走冷开文件路径（initialDocument=1，桌面打开非空文件用的就是它），装载一份 .pptx，
// 看画布里主题色工作区的占比（PPT 的左侧可能是幻灯片窗格，不取固定竖带）。
// BOOT_THEME_REVERT=1 把 bootDoc 里的那一次也去掉，两种主题、两条路径都应转红（还原病灶）。
// 构建 wrapper 后运行；LOWA_ENGINE_DIR 选引擎；BOOT_THEME_OUT 存截图（默认临时目录）。
import { colours } from '#brand'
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

const rgb = (hex) => [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16))
const EXPECT = { light: rgb(colours.light.canvas), dark: rgb((colours.dark || colours.light).canvas) }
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
function share(png, want) {
  let hit = 0
  for (let o = 0; o < png.data.length; o += 4) if (near([png.data[o], png.data[o + 1], png.data[o + 2]], want)) hit++
  return hit / (png.width * png.height)
}
const pptxBytes = Array.from(fs.readFileSync(new URL('../../../backend/src/main/resources/new-document/blank-16x9.pptx', import.meta.url)))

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
  for (const theme of ['light', 'dark']) {
    const page = await openEditor(browser, { clipboard: false, viewport: { width: 1200, height: 800 }, query: 'theme=' + theme + '&initialDocument=1' })
    const r = await page.evaluate((bytes) => window.__loExecutor.executeCommand('load_document', { name: 'cold.pptx', bytes, authorName: 'test' }), pptxBytes)
    if (!r || r.success !== true) throw new Error('load_document: ' + JSON.stringify(r).slice(0, 300))
    await new Promise((r2) => setTimeout(r2, 3000))
    const canvas = await page.$('#qtcanvas')
    const file = path.join(out, `cold-pptx-${theme}${revert ? '-revert' : ''}.png`)
    await canvas.screenshot({ path: file })
    const got = share(PNG.sync.read(fs.readFileSync(file)), EXPECT[theme])
    check(`${theme}: cold-opened .pptx has the theme colour around the slide from boot`, got >= 0.05, { share: Number(got.toFixed(3)), min: 0.05 })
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
