#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 渲染安装器美术（build/dmg-background.html、build/win/installer-*.html），用当前品牌（AWD_BRAND_DIR）的名称与配色。
 * 品牌目录里没有这些图时 electron-builder.config.cjs 自动调用；维护者改了默认品牌的美术源文件时手动跑，
 * --out 指向默认品牌目录的 art/。
 * Usage: node render-installer-art.mjs --out <folder> [--only dmg|win]
 */
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { writePage, screenshot, toBmp } from './installer-art.mjs'

const args = process.argv.slice(2)
const argOf = (name) => (args.includes(name) ? args[args.indexOf(name) + 1] : '')
const out = argOf('--out')
const only = argOf('--only')
if (!out || !['', 'dmg', 'win'].includes(only)) {
  console.error('Usage: node render-installer-art.mjs --out <folder> [--only dmg|win]')
  process.exit(1)
}
fs.mkdirSync(out, { recursive: true })

if (only !== 'win') {
  // Much larger than the 660x420 window: Finder does not stretch the picture (dev-board#580)
  for (const [scale, file] of [[1, 'dmg-background.png'], [2, 'dmg-background@2x.png']]) {
    screenshot(writePage('dmg-background.html', 'zh'), { w: 3840, h: 2160, scale }, path.resolve(out, file))
  }
}
if (only !== 'dmg') {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-installer-art-'))
  for (const [name, w, h] of [['installer-sidebar', 164, 314], ['installer-header', 150, 57]]) {
    const png = path.join(tmp, `${name}.png`)
    screenshot(writePage(`win/${name}.html`, 'zh'), { w, h }, png)
    toBmp(png, path.join(out, `${name}.bmp`), w, h)
  }
  fs.rmSync(tmp, { recursive: true, force: true })
}
console.log(`[installer-art] ${fs.readdirSync(out).join(', ')} → ${out}`)
