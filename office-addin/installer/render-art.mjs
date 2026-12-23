#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 渲染 Office 插件安装器美术资产（维护者改美术时手动跑，产物入库；构建/CI 不需要本脚本）：
 *   art/installer-sidebar.html → win/installerSidebar.bmp   （164x314，24 位 BMP3）
 *   art/installer-header.html  → win/installerHeader.bmp    （150x57，24 位 BMP3）
 *   art/dmg-background.html    → mac/dmg-background{,@2x}.png（660x420，hidpi TIFF 由构建时 tiffutil 合成）
 *   品牌的 appIcon.desktop     → win/installer.ico          （16/32/48/256 PNG 条目）
 * 依赖：Google Chrome、ImageMagick（brew install imagemagick）、sips。
 */
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { assetPath, loadBrand, resolveTokens, tokenValues } from '../../brand/tools/lib/brand.mjs'
import { icoOf } from './ico.mjs'

const installerDir = path.dirname(fileURLToPath(import.meta.url))
const chrome = '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
// 入库的只有默认品牌的美术
const loaded = loadBrand({ env: {} })
const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-addin-art-'))

function shoot(html, w, h, scale, outPng) {
  const page = path.join(tmpDir, html)
  fs.writeFileSync(page, resolveTokens(fs.readFileSync(path.join(installerDir, 'art', html), 'utf8'), tokenValues(loaded, 'zh-CN')))
  execFileSync(chrome, [
    '--headless=new', '--disable-gpu', '--hide-scrollbars',
    // 直接起 Chrome 不带 Puppeteer/Playwright 的默认参数：不加这两项，macOS 上每次启动都会弹
    // 「Chrome Safe Storage」钥匙串授权框，无人应答时会把系统钥匙串服务堵死（2026-12-17 事故）
    '--use-mock-keychain', '--password-store=basic',
    `--force-device-scale-factor=${scale}`, `--window-size=${w},${h}`,
    `--screenshot=${outPng}`, `file://${page}`,
  ], { stdio: 'ignore' })
}

// 1) Windows MUI2 位图（必须 24 位无 alpha，sips 做不到，走 magick）
for (const job of [
  { html: 'installer-sidebar.html', w: 164, h: 314, out: 'installerSidebar.bmp' },
  { html: 'installer-header.html', w: 150, h: 57, out: 'installerHeader.bmp' },
]) {
  const png = path.join(tmpDir, job.out + '.png')
  shoot(job.html, job.w, job.h, 1, png)
  const bmp = path.join(installerDir, 'win', job.out)
  execFileSync('magick', [png, '-alpha', 'off', '-type', 'TrueColor', `BMP3:${bmp}`], { stdio: 'inherit' })
  const buf = fs.readFileSync(bmp)
  if (buf.toString('ascii', 0, 2) !== 'BM' || buf.readUInt16LE(28) !== 24) {
    console.error(`[render-art] ${job.out} 不是 24 位 BMP`)
    process.exit(1)
  }
  console.log(`[render-art] ${job.out} ok`)
}

// 2) DMG 背景 1x/2x。画布远大于 660x420 的窗口（dev-board#580）：Finder 不拉伸背景，
//    窗口拉大后图外露白，所以向右下画足延展区，覆盖 4K「更多空间」3840x2160 这一级屏幕。
//    延展区是平滑渐变，LZW TIFF 与 UDZO 压得动，DMG 实测只多约 1.5MB
const DMG_CANVAS = [3840, 2160]
shoot('dmg-background.html', ...DMG_CANVAS, 1, path.join(installerDir, 'mac', 'dmg-background.png'))
shoot('dmg-background.html', ...DMG_CANVAS, 2, path.join(installerDir, 'mac', 'dmg-background@2x.png'))
console.log('[render-art] dmg-background{,@2x}.png ok')

// 3) Windows 安装器 .ico（PNG 条目，Win Vista+ 均支持；NSIS 3 可直接嵌入）
const icoSizes = [16, 32, 48, 256]
const images = icoSizes.map(size => {
  const p = path.join(tmpDir, `ico-${size}.png`)
  execFileSync('sips', ['-z', String(size), String(size), assetPath(loaded, 'appIcon.desktop'), '--out', p], { stdio: 'ignore' })
  return { size, png: fs.readFileSync(p) }
})
fs.writeFileSync(path.join(installerDir, 'win', 'installer.ico'), icoOf(images))
console.log('[render-art] installer.ico ok')

fs.rmSync(tmpDir, { recursive: true, force: true })
