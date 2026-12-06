// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1969：Chromium 内置 PDF 查看器的「批注/签名」墨迹工具（PdfInk2）画的线只活在
// 当前标签里，从不写回项目文件，关标签不提示就丢。在宿主把它的保存接通之前，启动期关掉这项
// Chromium 特性，工具栏上不再出现批注按钮。真 Electron 核对见 pdf-viewer-no-ink.electron.cjs。
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')

test('启动开关：disable-features 里带 PdfInk2，且一次追加（重复 appendSwitch 只有最后一次生效）', () => {
  const { applyChromiumSwitches, DISABLED_FEATURES } = require('../main/chromium-features')
  const calls = []
  applyChromiumSwitches({ commandLine: { appendSwitch: (k, v) => calls.push([k, v]) } })
  assert.ok(DISABLED_FEATURES.includes('PdfInk2'))
  const disable = calls.filter(([k]) => k === 'disable-features')
  assert.equal(disable.length, 1)
  assert.ok(disable[0][1].split(',').includes('PdfInk2'))
})

test('main.js 在 app ready 之前调用它（特性开关 ready 之后再设无效）', () => {
  const src = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
  const call = src.indexOf("require('./chromium-features').applyChromiumSwitches(app)")
  assert.ok(call > 0, 'main.js 没有应用 chromium-features')
  const ready = src.search(/^app\.whenReady\(\)|^app\.on\('ready'/m)
  assert.ok(ready < 0 || call < ready, '必须在 ready 之前')
})
