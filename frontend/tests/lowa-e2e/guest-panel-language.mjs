#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真编辑器页（patrol 1202-1950，dev-board#2124；patrol 1205-1150）：有据续写面板与审阅侧栏跟随应用语言。编辑器页自己是 <html lang="zh">、
// 引擎只认 zh-CN / zh-TW / en-US 三种 ?uilang=；面板按宿主带来的 ?applang= 取 20 语种之一的词表，
// 没带时按 ?uilang=。还原病灶（面板只看 <html lang>）即两项都读成「有据续写」。
//
// Run:  npm run test:lowa-guest-panel-language   (from frontend/)
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import ja from '../../src/locales/ja-JP/editor.js'
import en from '../../src/locales/en-US/editor.js'
import zhTW from '../../src/locales/zh-TW/editor.js'

preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => { console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  — ' + detail : '')); if (!ok) failures++ }
try {
  for (const [query, dict, label] of [
    ['uilang=en-US&applang=ja-JP', ja, '日本語 UI'],
    ['uilang=zh-TW&applang=zh-TW', zhTW, '繁體中文 UI'],
    ['uilang=en-US', en, 'English UI without applang'],
  ]) {
    const want = dict.semanticWriting
    const page = await openEditor(browser, { clipboard: false, query })
    await page.evaluate(() => {
      window.postMessage({ __lo: 'lo-relay', type: 'writing-config', config: { session: 'lang-fixture', writable: true, enabled: false, learning: false, items: [] } }, location.origin)
      window.postMessage({ __lo: 'lo-relay', type: 'semantic-writing-panel', open: true }, location.origin)
    })
    await page.waitForSelector('.awd-semantic-sheet:not([hidden]) strong', { timeout: 30000 })
    const seen = await page.evaluate(() => ({ title: document.querySelector('.awd-semantic-sheet strong').textContent,
      buttons: [...document.querySelectorAll('.awd-semantic-sheet button')].map(b => b.textContent), lang: document.documentElement.lang }))
    check(`${label}: sheet title`, seen.title === want.panelTitle, JSON.stringify({ title: seen.title, pageLang: seen.lang }))
    check(`${label}: action buttons`, seen.buttons.includes(want.modeSentence) && seen.buttons.includes(want.modeRewrite), seen.buttons.join(' | '))
    // Review margin (patrol 1205-1150): its list label and refresh button exist from attach on.
    const rb = await page.evaluate(() => ({ list: document.querySelector('.awd-rb-list')?.getAttribute('aria-label'),
      buttons: [...document.querySelectorAll('.awd-review-balloons button')].map(b => b.textContent) }))
    check(`${label}: review margin labels`, rb.list === dict.reviewBalloons.title && rb.buttons.includes(dict.reviewBalloons.refresh), JSON.stringify(rb))
    // AI review ball (dev-board#2129): built at attach, hidden until a review session starts; its labels follow applang too.
    const ball = await page.evaluate(() => ({ icon: document.querySelector('.awd-ir-ball-i')?.textContent,
      menu: document.querySelector('.awd-ir-ball [aria-label]')?.getAttribute('aria-label') }))
    check(`${label}: AI review ball labels`, ball.icon === dict.reviewBall.icon && ball.menu === dict.reviewBall.menu, JSON.stringify(ball))
    await page.close()
  }
} catch (e) {
  console.log('FAIL  unexpected error  — ' + (e && e.stack || e)); failures++
} finally {
  await browser.close()
  server.close()
}
console.log(failures ? `\n${failures} check(s) failed` : '\nall checks passed')
process.exit(failures ? 1 : 0)
