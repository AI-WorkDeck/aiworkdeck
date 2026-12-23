#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 渲染一键安装器（awd-oneclick-ui.nsh）的位图资产：
 *   desktop/build/win/oneclick-*.html → <out>/oneclick-*-{zh|en}-{100|125|150|200}.bmp
 * 与render-installer-art.mjs（MUI 侧栏/页眉，产物入库）不同，本脚本产物
 * **不入库**（24 张 BMP 共几十 MB），在构建现场生成：
 *   - 桌面端：desktop-build.yml 的 Windows 打包步骤先跑本脚本再跑 electron-builder；
 *   - 插件端：office-addin/installer/build-installers.mjs 在 makensis 前调用。
 * 多 DPI 靠 --force-device-scale-factor 放大渲染，NSIS 侧按系统 DPI 选文件。
 * 依赖：Google Chrome（mac 自装 / GitHub runner 自带）、ImageMagick（同上）。
 *
 * 用法：node render-oneclick-art.mjs --product desktop|addin --out <目录> [--version x.y.z]
 *（--version 烧进进度小卡右侧的版本号，空则不显示）
 */
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { artStamp, desktopDir, iconFile, nativeColours, screenshot, toBmp, writePage } from './installer-art.mjs'

const srcDir = path.join(desktopDir, 'build', 'win')

const args = process.argv.slice(2)
function argOf(name) {
  const i = args.indexOf(name)
  return i >= 0 ? args[i + 1] : ''
}
const product = argOf('--product')
const outDir = argOf('--out')
const version = argOf('--version')
if (!['desktop', 'addin'].includes(product) || !outDir) {
  console.error('用法：node render-oneclick-art.mjs --product desktop|addin --out <目录>')
  process.exit(1)
}

// 尺寸契约与 awd-oneclick-ui.nsh 的 AWDUI_* 常量一致：
// 桌面端 hero 含「自定义安装」展开行（568），插件端没有（500）
const heroH = product === 'desktop' ? 568 : 500
const assets = [
  { html: 'oneclick-hero.html', w: 760, h: heroH, base: 'oneclick-hero' },
  { html: 'oneclick-mini-install.html', w: 360, h: 132, base: 'oneclick-mini-install' },
  { html: 'oneclick-mini-done.html', w: 360, h: 132, base: 'oneclick-mini-done' },
]
const langs = ['zh', 'en']
const scales = [[1, 100], [1.25, 125], [1.5, 150], [2, 200]]

fs.mkdirSync(outDir, { recursive: true })

// 新鲜检查：全部产物都比源（html + 本脚本 + 图标）新、且版本戳一致就跳过，别拖慢每次构建
const stampFile = path.join(outDir, '.stamp')
const stamp = `${product}|${version}|${artStamp}`
const stampFresh = fs.existsSync(stampFile) && fs.readFileSync(stampFile, 'utf8') === stamp
const srcMtime = Math.max(
  ...assets.map(a => fs.statSync(path.join(srcDir, a.html)).mtimeMs),
  fs.statSync(fileURLToPath(import.meta.url)).mtimeMs,
  fs.statSync(iconFile).mtimeMs,
  ...['build/win/brand-art.js', 'scripts/installer-art.mjs'].map(f => fs.statSync(path.join(desktopDir, f)).mtimeMs),
)
fs.writeFileSync(path.join(outDir, 'native-colours.nsh'), nativeColours())
const wanted = []
for (const a of assets) for (const lang of langs) for (const [, tag] of scales)
  wanted.push(`${a.base}-${lang}-${tag}.bmp`)
if (stampFresh && wanted.every(f => {
  const p = path.join(outDir, f)
  return fs.existsSync(p) && fs.statSync(p).mtimeMs > srcMtime
})) {
  console.log(`[oneclick-art] ${product}: ${wanted.length} 张位图均为最新，跳过渲染`)
  process.exit(0)
}

const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-oneclick-art-'))
let n = 0
for (const a of assets) {
  for (const lang of langs) {
    for (const [factor, tag] of scales) {
      const png = path.join(tmpDir, `${a.base}-${lang}-${tag}.png`)
      screenshot(writePage(`win/${a.html}`, lang, { product, ver: version }), { w: a.w, h: a.h, scale: factor }, png)
      // 宽高必须是基准 × 倍率，错位面会让热区全部对不上
      toBmp(png, path.join(outDir, `${a.base}-${lang}-${tag}.bmp`), Math.round(a.w * factor), Math.round(a.h * factor))
      n++
    }
  }
}
fs.rmSync(tmpDir, { recursive: true, force: true })
fs.writeFileSync(stampFile, stamp)
console.log(`[oneclick-art] ${product}: 渲染 ${n} 张位图 → ${outDir}`)
