#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#2023，巡检 20261206-0330）：PPT 工具栏「上移 / 下移」幻灯片后，编辑器里露出
// LibreOffice 原生的「幻灯片」窗格与属性侧栏（宿主把菜单栏、状态栏、工具栏全藏时整个 LayoutManager
// 不可见）。根因：.uno:MovePage* 在 LayoutManager 不可见时静默失效，重试路径靠「显示状态栏再藏回」
// 把 LayoutManager 永久打开了。现在移页仍要成功、页序正确，LayoutManager 移完必须还是藏着的。
//
// Run:  npm run test:lowa-ppt-move-hidden-chrome   (from frontend/)
//       默认测当前源码的 office_thread.js；PPT_MOVE_WORKER=dist 用构建产物里的旧 worker 做负对照。
import fs from 'node:fs'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const useSource = process.env.PPT_MOVE_WORKER !== 'dist'
preflight()
const server = await startServer({ patchServed(url, bytes) {
  if (useSource && url === '/office_thread.js') return fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => {
  console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  — ' + detail : ''))
  if (!ok) failures++
}
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); if (!r || r.success !== true) throw new Error(a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  // 新建演示文稿的随包模板（dev-board#2022）：1 页标题版式（版式 0）。插两页（空白版式 20）、
  // 宿主藏好 chrome、紧接着移页——巡检现场同款：引擎还没处理完插页，首次派发被忽略，走 slideMoveRetry。
  const bytes = Array.from(fs.readFileSync(new URL('../../../backend/src/main/resources/new-document/blank-16x9.pptx', import.meta.url)))
  await ok('load_document', { name: 'move.pptx', bytes, authorName: '测试用户' })
  await ok('slide_add_page', {})
  await ok('slide_add_page', {})
  // 宿主装载后的 chrome（LibreOfficeEditor.prepareInitialChrome）
  await ok('set_chrome', { menubar: false, statusbar: false, toolbars: false })
  const layoutVisible = async () => (await ok('set_chrome', {})).visible.all
  const layouts = async () => {
    const out = []
    for (let n = 1; n <= 3; n++) out.push((await ok('slide_get_page', { slideNumber: n })).layout)
    return out.join(',')
  }
  check('起点：LayoutManager 藏着', (await layoutVisible()) === false)
  const first = await exec('slide_move_page', { slideNumber: 1, toPosition: 2 })
  const visibleAfterFirst = await layoutVisible()
  check('插页后立即下移（重试路径）：移页成功、标题页到第 2 页', first && first.success === true && (await layouts()) === '20,0,20',
    JSON.stringify({ success: first && first.success, layouts: await layouts(), message: first && first.message }))
  check('插页后立即下移：之后原生界面仍藏着（LayoutManager 不可见）', visibleAfterFirst === false)
  await page.screenshot({ path: (process.env.PPT_MOVE_SHOT_DIR || '/tmp') + '/ppt-move-hidden-chrome.png' })

  // 常规上移/下移/最前/最后：页序对、界面仍藏着
  for (const [n, t] of [[1, '甲'], [2, '乙'], [3, '丙']]) await ok('slide_add_text_box', { slideNumber: n, text: t })
  const order = async () => {
    const out = []
    for (let n = 1; n <= 3; n++) {
      const s = await ok('slide_get_page', { slideNumber: n })
      out.push((s.shapes || []).map((x) => x.text).find((t) => ['甲', '乙', '丙'].includes(t)) || '-')
    }
    return out.join('')
  }
  const steps = [
    [{ slideNumber: 2, toPosition: 1 }, '乙甲丙', '上移'],
    [{ slideNumber: 1, toPosition: 3 }, '甲丙乙', '移到最后'],
    [{ slideNumber: 3, toPosition: 1 }, '乙甲丙', '移到最前'],
    [{ slideNumber: 1, toPosition: 2 }, '甲乙丙', '下移'],
  ]
  for (const [params, expected, label] of steps) {
    const r = await exec('slide_move_page', params)
    const visibleAfter = await layoutVisible()
    const got = await order()
    check(label + '：移页成功且页序正确', r && r.success === true && got === expected, JSON.stringify({ success: r && r.success, got, expected, message: r && r.message }))
    check(label + '：之后原生界面仍藏着', visibleAfter === false)
  }
} finally {
  await browser.close()
  server.close()
}
console.log(failures ? `\n${failures} FAILED` : '\nALL PASS')
process.exit(failures ? 1 : 0)
