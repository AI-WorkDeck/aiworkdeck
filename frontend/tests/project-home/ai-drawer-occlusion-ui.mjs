// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 交办 / 历史下拉盖在对话上（dev-board#2509 走查 P4 / final P-01）：下拉打开时，它整块之内命中的都必须是下拉自己——
// 对话里的任何元素（问题卡的选项、消息）都不能从里面或上面透出来；下拉上沿紧贴面板头，中间没有缝。
// 真实 uni 工作台 + 合成 HTTP（不连后端、不登录），无头 Chrome。先起 `npx uni --port 5391`，再：
//   AI_DRAWER_BASE=http://127.0.0.1:5391 node tests/project-home/ai-drawer-occlusion-ui.mjs
import assert from 'node:assert/strict'
import { mkdir } from 'node:fs/promises'
import puppeteer from 'puppeteer-core'
const base = process.env.AI_DRAWER_BASE || 'http://127.0.0.1:5391'
const out = process.env.AI_DRAWER_OUT || '/tmp/ai-drawer-occlusion'
await mkdir(out, { recursive: true })
const browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, args: ['--use-mock-keychain', '--password-store=basic'] })
try {
  const page = await browser.newPage()
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  await page.setRequestInterception(true)
  const project = { id: 42, name: '合成诉讼项目', userId: 7, myRole: 'OWNER', projectType: 'BLANK', createdAt: '2026-12-18T09:00:00', manager: 'Synthetic' }
  const row = (id, title) => ({ id, projectId: 42, title, instruction: '先出摘要和风险清单', trigger: { type: 'NEW_FILE' }, state: 'ACTIVE', pausedReason: null, capCents: 500, capCurrency: 'USD', spentMonth: { cents: 10, currency: 'USD' }, lastRun: { id: id * 10, status: 'SUCCEEDED', finishedAt: '2026-12-18T10:58:00' } })
  page.on('request', req => {
    const url = new URL(req.url())
    if (!url.pathname.startsWith('/api/')) {
      if (url.origin !== new URL(base).origin && !['data:', 'blob:'].includes(url.protocol)) return req.abort()
      return req.continue()
    }
    const headers = { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': '*', 'Access-Control-Allow-Methods': 'GET,POST,PUT,DELETE,OPTIONS' }
    if (req.method() === 'OPTIONS') return req.respond({ status: 204, headers })
    let body = {}
    if (url.pathname === '/api/projects/42') body = project
    else if (url.pathname === '/api/projects/my') body = [project]
    else if (url.pathname === '/api/auth/me') body = { id: 7, username: 'synthetic', role: 'USER' }
    else if (url.pathname === '/api/projects/42/assignments') body = [row(1, '每日进展简报'), row(2, '新文件摘要与风险')]
    else if (url.pathname === '/api/plugins/market/list') body = { plugins: [], accountConnected: false }
    else if (url.pathname === '/api/plugins/bundled') body = { plugins: [] }
    else if (url.pathname.includes('/license/status')) body = { mode: 'none', accountConnected: false }
    else if (url.pathname === '/api/account/status') body = { connected: false }
    else if (url.pathname.includes('/version/status')) body = { enabled: false }
    else if (url.pathname.includes('/files') || url.pathname.includes('/conversations') || url.pathname.includes('/history')) body = []
    return req.respond({ status: 200, headers, contentType: 'application/json', body: JSON.stringify({ code: 0, data: body }) })
  })
  await page.setViewport({ width: 1440, height: 900 })
  await page.evaluateOnNewDocument(() => {
    localStorage.setItem('checkba_user', JSON.stringify({ type: 'object', data: { id: 7, username: 'synthetic', role: 'USER' } }))
    localStorage.setItem('app_language', 'zh-CN')
    localStorage.setItem('awd_app_language', 'zh-CN')
    localStorage.setItem('awd_layout_default', 'ide'); localStorage.setItem('awd_firm_nudged', '1')
    // assignmentsAvailable 只在桌面壳下为真：给一个空壳，不提供任何能力
    window.checkbaDesktop = {}
  })
  await page.goto(base + '/#/pages/project-overview/project-overview?id=42', { waitUntil: 'networkidle0', timeout: 90000 })
  await page.waitForSelector('.memory-header-btn', { visible: true, timeout: 60000 })
  await page.evaluate(() => {
    let instance = document.querySelector('.page-project-overview').__vueParentComponent
    while (instance && !instance.proxy.openSettingsTab) instance = instance.parent
    window.qaWorkbench = instance.proxy
    window.qaChat = instance.proxy.$refs.chatInterface
    // A long conversation that ends in a 交办 confirmation card (确认 / 取消) right under the drawer's bottom edge.
    const filler = Array.from({ length: 6 }, (_, i) => ({ id: 'u' + i, role: 'USER', content: '合成问题 ' + i }))
      .flatMap((m, i) => [m, { id: 'a' + i, role: 'ASSISTANT', content: '合成回答 '.repeat(40) + i }])
    const card = { id: 'q', role: 'ASSISTANT', content: '\n<question kind="ask_user" id="ask-1" header="交办" other="false">每天 10:39：出一份本案进展简报。\n结果存成新文件。<option>确认</option>\n<option>取消</option>\n</question>\n' }
    // more conversation after the card, so it can be scrolled up under the drawer
    const after = Array.from({ length: 4 }, (_, i) => [{ id: 'v' + i, role: 'USER', content: '后续问题 ' + i }, { id: 'b' + i, role: 'ASSISTANT', content: '后续回答 '.repeat(40) }]).flat()
    window.qaChat.loadMessages('synthetic-drawer', [...filler, card, ...after])
  })
  await new Promise(resolve => setTimeout(resolve, 800))

  // Paint order over the drawer's whole box: every sampled point must hit the drawer itself.
  const sample = () => page.evaluate(() => {
    const drawer = document.querySelector('.ai-dropdown-panel')
    if (!drawer) return { missing: true }
    const r = drawer.getBoundingClientRect()
    const header = document.querySelector('.chat-header').getBoundingClientRect()
    const leaks = []
    for (let x = r.left + 2; x < r.right - 1; x += 12) {
      for (let y = r.top + 1; y < r.bottom - 1; y += 6) {
        const hit = document.elementFromPoint(x, y)
        if (!hit || !drawer.contains(hit)) leaks.push({ x: Math.round(x), y: Math.round(y), cls: hit && hit.className && String(hit.className).slice(0, 60) })
      }
    }
    // the chat's own boxes that lie under the drawer, for the record
    const under = [...document.querySelectorAll('.question-card, .q-choice')].filter(el => { const b = el.getBoundingClientRect(); return b.bottom > r.top && b.top < r.bottom && b.right > r.left && b.left < r.right }).length
    return { rect: { top: r.top, bottom: r.bottom, left: r.left, right: r.right, height: r.height }, gapToHeader: Math.round(r.top - header.bottom), leaks: leaks.slice(0, 8), leakCount: leaks.length, under, scroll: drawer.scrollHeight > drawer.clientHeight }
  })

  for (const which of ['assignments', 'history']) {
    // put the card's options right under where the drawer's bottom edge will be
    await page.evaluate(which => {
      window.qaWorkbench.showHistoryDrawer = which === 'history'
      window.qaWorkbench.showAssignmentsDrawer = which === 'assignments'
    }, which)
    await page.waitForSelector('.ai-dropdown-panel', { visible: true })
    await new Promise(resolve => setTimeout(resolve, 500))
    await page.evaluate(() => {
      const drawer = document.querySelector('.ai-dropdown-panel').getBoundingClientRect()
      const list = document.querySelector('.message-list')
      const option = [...document.querySelectorAll('.q-choice')].pop()
      // straddle the edge, as in the walk screenshot: the 取消 option half under the drawer
      if (list && option) list.scrollTop += option.getBoundingClientRect().top - (drawer.bottom - 14)
    })
    await new Promise(resolve => setTimeout(resolve, 300))
    const result = await sample()
    await page.screenshot({ path: `${out}/${which}.png` })
    console.log(which, JSON.stringify(result))
    assert.ok(!result.missing, which + ' drawer rendered')
    assert.ok(result.under > 0, which + ': the confirmation card really lies under the drawer edge')
    assert.equal(result.leakCount, 0, which + ': chat painted inside the drawer box: ' + JSON.stringify(result.leaks))
    assert.ok(result.gapToHeader <= 0, which + ': gap between the panel header and the drawer: ' + result.gapToHeader)
    await page.evaluate(() => { window.qaWorkbench.showHistoryDrawer = false; window.qaWorkbench.showAssignmentsDrawer = false })
  }
  // the empty desktop stub has no plugin-update API; that page error is the stub's, not the drawers'
  assert.deepEqual(errors.filter(e => !/ResizeObserver|pluginUpdates/.test(e)), [])
  console.log('ai-drawer-occlusion: ok; screenshots in ' + out)
} finally {
  await browser.close()
}
