#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真编辑器页（patrol 1205-1610）：外观皮肤进到文档编辑器。宿主的 set-theme 带上皮肤的 --awd-* 覆盖值，
// 编辑器页把它们挂到自己的令牌表之上；默认皮肤（{}）还原；非法键值不落。还原病灶（页里不认 tokens）即转红。
//
// Run:  npm run test:lowa-editor-skin   (from frontend/)
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => { console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  — ' + detail : '')); if (!ok) failures++ }
const settle = (ms = 300) => new Promise(r => setTimeout(r, ms))
try {
  const page = await openEditor(browser, { clipboard: false })
  const token = name => page.evaluate(n => getComputedStyle(document.documentElement).getPropertyValue(n).trim(), name)
  const send = msg => page.evaluate(m => window.postMessage({ __lo: 'lo-relay', ...m }, location.origin), msg)
  const base = await token('--awd-accent')
  check('防空断言：编辑器页自带令牌表', !!base, base)
  // Twilight (light) accent pair, as measured in the patrol.
  await send({ type: 'set-theme', theme: 'light', tokens: { '--awd-accent': '#7668C9', '--awd-accent-text': '#5A4BB0', 'color': 'red', '--awd-bg': 'red;}body{display:none' } })
  await settle()
  check('皮肤强调色进到编辑器页', (await token('--awd-accent')).toUpperCase() === '#7668C9', await token('--awd-accent'))
  check('皮肤文字强调色同步', (await token('--awd-accent-text')).toUpperCase() === '#5A4BB0')
  check('非 --awd-* 键与带注入的值不落', !(await page.evaluate(() => document.documentElement.style.getPropertyValue('color'))) && !(await page.evaluate(() => document.documentElement.style.getPropertyValue('--awd-bg'))))
  await send({ type: 'set-theme', theme: 'dark', tokens: { '--awd-accent': '#B5AAFA' } })
  await settle()
  check('切深色：换成皮肤深色值，浅色那批残留清掉', (await token('--awd-accent')).toUpperCase() === '#B5AAFA' && !(await page.evaluate(() => document.documentElement.style.getPropertyValue('--awd-accent-text'))))
  await send({ type: 'set-theme', theme: 'light', tokens: {} })
  await settle()
  check('换回默认皮肤：还原编辑器页自己的令牌', (await token('--awd-accent')) === base, await token('--awd-accent'))
} catch (e) {
  console.log('FAIL  unexpected error  — ' + (e && e.stack || e)); failures++
} finally {
  await browser.close()
  server.close()
}
console.log(failures ? `\n${failures} check(s) failed` : '\nall checks passed')
process.exit(failures ? 1 : 0)
