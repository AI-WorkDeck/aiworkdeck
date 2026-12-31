// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3030 / #2682 / #2670: the top bar measured in a real browser. Real uni-app workbench, synthetic HTTP only;
// platform classes exercise the CSS (safe areas, two-row Windows bar), not a packaged Electron window.
//   cd frontend && npx uni --port 5199 --host 127.0.0.1
//   TOPBAR_BASE=http://127.0.0.1:5199 node tests/project-home/topbar-switch-steady-ui.mjs
// TOPBAR_OUT=<dir>: also write screenshots and report.json. TOPBAR_LANGS / TOPBAR_WIDTHS / TOPBAR_WORKERS narrow a run.
import assert from 'node:assert/strict'
import { mkdir, writeFile, readdir } from 'node:fs/promises'
import puppeteer from 'puppeteer-core'

const base = process.env.TOPBAR_BASE || 'http://127.0.0.1:5199'
const out = process.env.TOPBAR_OUT || ''
if (out) await mkdir(out, { recursive: true })
const list = (name, fallback) => (process.env[name] ? process.env[name].split(',') : fallback)
const locales = (await readdir(new URL('../../src/locales/', import.meta.url), { withFileTypes: true })).filter(d => d.isDirectory()).map(d => d.name)
const LANGS = list('TOPBAR_LANGS', locales)
// 760 = main.js minWidth; 1361 / 1360 = the two sides of the compact step
const WIDTHS = list('TOPBAR_WIDTHS', ['760', '880', '1024', '1200', '1361', '1920']).map(Number)
const SHOT_LANGS = ['zh-CN', 'en-US', 'ar-SA'], SHOT_WIDTHS = [760, 1361]
const NAME = '示范-2026 年度采购合同审查与往来函件汇总'
// team: signed in, case shared with the team; scratch: temporary project (two extra buttons), signed out;
// busy: everything at once (sign-in expired, update ready, team case offline)
const SCENARIOS = ['team', 'scratch', 'busy'], PLATFORMS = ['web', 'mac', 'win']

const jobs = SCENARIOS.flatMap(scenario => PLATFORMS.map(platform => ({ scenario, platform })))
const results = [], failures = [], errors = []
const browser = await puppeteer.launch({
  executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  headless: true, args: ['--use-mock-keychain', '--password-store=basic'],
})

async function openWorkbench({ scenario, platform }) {
  const full = scenario === 'busy' || scenario === 'client', role = scenario === 'client' ? 'CLIENT' : 'USER'
  const page = await (await browser.createBrowserContext()).newPage()
  page.on('pageerror', error => errors.push(`${scenario}-${platform}: ${error.message}`))
  await page.setRequestInterception(true)
  page.on('request', req => {
    const url = new URL(req.url())
    if (!url.pathname.startsWith('/api/')) {
      if (url.origin !== new URL(base).origin && !['data:', 'blob:'].includes(url.protocol)) return req.abort()
      return req.continue()
    }
    const headers = { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': '*', 'Access-Control-Allow-Methods': 'GET,POST,PUT,DELETE,OPTIONS' }
    if (req.method() === 'OPTIONS') return req.respond({ status: 204, headers })
    const project = { id: 42, name: NAME, userId: 7, myRole: 'OWNER', projectType: scenario === 'scratch' ? 'SCRATCH' : 'BLANK', createdAt: '2026-10-27T12:00:00', manager: 'Synthetic Owner' }
    let body = []
    if (url.pathname === '/api/projects/42') body = project
    else if (url.pathname === '/api/projects/my') body = [project]
    else if (url.pathname === '/api/auth/me') body = { id: 7, username: 'synthetic', role }
    else if (url.pathname === '/api/plugins/market/list') body = { plugins: [], accountConnected: false }
    else if (url.pathname === '/api/plugins/bundled') body = { plugins: [] }
    else if (url.pathname.includes('/license/status')) body = { mode: 'none', accountConnected: false }
    else if (url.pathname === '/api/account/status') body = { connected: false }
    else if (/\/cloud\/projects\/\d+\/(status|check)$/.test(url.pathname)) body = { code: 200, data: { linked: scenario !== 'scratch', offline: full } }
    else if (url.pathname.includes('/version/status')) body = { enabled: false }
    else if (url.pathname.includes('/profile') || url.pathname.includes('/admin/config')) body = {}
    else if (url.pathname.includes('/telemetry/settings')) body = { enabled: false }
    return req.respond({ status: 200, headers, contentType: 'application/json', body: JSON.stringify(body) })
  })
  await page.evaluateOnNewDocument(role => {
    if (window !== window.top) return // sandboxed preview frames have no storage
    localStorage.setItem('checkba_user', JSON.stringify({ type: 'object', data: { id: 7, username: 'synthetic', role } }))
    localStorage.setItem('app_language', 'zh-CN')
    localStorage.setItem('awd_app_language', 'zh-CN')
    localStorage.setItem('awd_layout_default', 'ide'); localStorage.setItem('awd_firm_nudged', '1')
    localStorage.setItem('awd_theme', 'light')
    localStorage.setItem('awd_work_log_recording', JSON.stringify({ type: 'boolean', data: true }))
  }, role)
  await page.setViewport({ width: 1920, height: 700 })
  await page.goto(base + '/#/pages/project-overview/project-overview?id=42', { waitUntil: 'networkidle2', timeout: 90000 })
  await page.waitForSelector('.project-header .project-name', { visible: true, timeout: 60000 })
  // Final layout only: transitions are not what is measured here
  await page.addStyleTag({ content: '*,*::before,*::after{transition:none!important;animation:none!important}' })
  await page.evaluate((scenario, platform, full) => {
    if (platform !== 'web') document.documentElement.classList.add('is-desktop', 'is-' + platform)
    let node = document.querySelector('.page-project-overview').__vueParentComponent
    while (!node.proxy.openBrowserTab) node = node.parent
    const root = node.proxy
    window.__root = root
    root.openBrowserTab() // a real non-welcome tab: the chat view gets its extra canvas button
    if (scenario === 'scratch') uni.$emit('awd:account-changed', { connected: false })
    if (full) {
      uni.$emit('awd:account-changed', { connected: false, authExpired: true })
      const find = node => {
        if (!node) return null
        if (node.component) { const p = node.component.proxy; if (p && 'restarting' in p && 'update' in p) return p; const hit = find(node.component.subTree); if (hit) return hit }
        for (const child of Array.isArray(node.children) ? node.children : []) { const hit = find(child); if (hit) return hit }
        return null
      }
      const updater = find(root.$.subTree)
      updater.desktop = true
      updater.update = { phase: 'ready', available: { version: '9.9.9' } }
    }
  }, scenario, platform, full)
  await page.waitForFunction(() => window.__root.chatHasCanvasTabs)
  if (['team', 'busy'].includes(scenario)) await page.waitForSelector('.project-header .collab-chip', { timeout: 20000 })
  return page
}

const setLanguage = (page, lang) => page.evaluate(async lang => {
  const picker = document.querySelector('.project-header .awd-lang-picker')
  picker.__vueParentComponent.proxy.selectOption(lang)
  // Lazily loaded words arrive after <html lang>: measuring before that would measure the previous language
  for (let i = 0; i < 1000 && !(window.__root.$i18n.locale === lang && Object.keys(window.__root.$i18n.messages[lang] || {}).length); i++) await new Promise(r => setTimeout(r, 10))
  if (window.__root.$i18n.locale !== lang || !window.__root.$i18n.messages[lang].workbench) throw new Error(`${lang} did not load`)
  await window.__root.$nextTick()
  await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)))
}, lang)

const settle = page => page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))))

// Everything a user can press in the bar, with what is wrong about where it sits
const measure = (page, platform) => page.evaluate(platform => {
  const header = document.querySelector('.project-header')
  const seen = el => el.checkVisibility({ visibilityProperty: true }) && el.getBoundingClientRect().width > 0
  const label = el => (el.getAttribute('aria-label') || el.getAttribute('title') || el.innerText || el.className).trim()
  const controls = [...header.querySelectorAll('.project-name, .project-switcher, .scratch-promote-btn, .collab-chip, .mode-switch-item, .update-trigger, .awd-lang-trigger, .top-bar-btn, .icon-btn, .signed-out-settings, .account-entry-btn')].filter(seen)
  const problems = [], w = innerWidth
  const boxes = controls.map(el => ({ el, r: el.getBoundingClientRect(), name: label(el) }))
  for (const { el, r, name } of boxes) {
    const start = platform === 'mac' ? 70 : 0, end = platform === 'win' && r.top < 42 ? w - 148 : w
    if (r.left < start - 0.5 || r.right > end + 0.5) problems.push(`"${name}" leaves the bar (${r.left.toFixed(0)}–${r.right.toFixed(0)} of ${start}–${end})`)
    for (const x of [r.left + 2, r.left + r.width / 2, r.right - 2]) {
      const hit = document.elementFromPoint(x, r.top + r.height / 2)
      if (!el.contains(hit)) { problems.push(`"${name}" is covered`); break }
    }
    // Cut text: only the project name, the team status and the sign-in-expired notice (capped at 260 px, whole text in
    // its tooltip) may end in …
    if (el.matches('.is-expired')) continue
    if (!el.matches('.project-name, .collab-chip')) {
      const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT)
      for (let node; (node = walker.nextNode());) {
        if (!node.data.trim() || !seen(node.parentElement)) continue
        const range = document.createRange(); range.selectNodeContents(node)
        const t = range.getBoundingClientRect()
        if (t.left < r.left - 0.5 || t.right > r.right + 0.5) problems.push(`"${name}" text is cut (${t.width.toFixed(0)} in ${r.width.toFixed(0)})`)
      }
    } else if (el.matches('.collab-chip')) {
      const text = el.querySelector('.collab-chip-text')
      if (seen(text) && text.getBoundingClientRect().width < 60) problems.push(`team status shows only ${text.getBoundingClientRect().width.toFixed(0)}px of text`)
    }
  }
  for (let i = 0; i < boxes.length; i++) for (let j = i + 1; j < boxes.length; j++) {
    const a = boxes[i].r, b = boxes[j].r
    if (Math.min(a.right, b.right) - Math.max(a.left, b.left) > 0.5 && Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top) > 0.5) problems.push(`"${boxes[i].name}" overlaps "${boxes[j].name}"`)
  }
  // The case facts beside the team status: their first letters must not slide under it
  const chip = header.querySelector('.collab-chip'), lead = header.querySelector('.meta-lead-label')
  if (chip && lead && seen(chip) && seen(lead)) {
    const c = chip.getBoundingClientRect(), l = lead.getBoundingClientRect(), meta = header.querySelector('.project-meta').getBoundingClientRect()
    if (Math.min(c.right, meta.right) - Math.max(c.left, meta.left) > 0.5) problems.push(`team status covers the case facts by ${(Math.min(c.right, meta.right) - Math.max(c.left, meta.left)).toFixed(1)}px`)
    if (l.left < meta.left - 0.5 || l.right > meta.right + 0.5) problems.push('the case lead label is cut')
  }
  const nameEl = header.querySelector('.project-name'), capsule = header.querySelector('.mode-switch-capsule'), nameBox = nameEl.getBoundingClientRect()
  if (nameBox.width < 120) problems.push(`project name has ${nameBox.width.toFixed(0)}px`)
  const at = el => { const r = el.getBoundingClientRect(); return { x: r.x, w: r.width, cx: r.x + r.width / 2, cy: r.y + r.height / 2 } }
  return {
    problems, name: nameBox.width,
    switch: [...(capsule ? [capsule] : []), ...header.querySelectorAll('.mode-switch-item')].map(at),
    visible: controls.map(label),
    all: [...header.querySelectorAll('.scratch-promote-btn, .awd-lang-trigger, .top-bar-btn:not(.header-more-btn), .icon-btn, .signed-out-settings, .account-entry-btn')].map(label),
  }
}, platform)

const inChat = page => page.$eval('.page-project-overview', el => el.classList.contains('chat-mode'))
const itemAt = (page, p) => page.evaluate(({ cx, cy }) => {
  const hit = document.elementFromPoint(cx, cy)
  return [...document.querySelectorAll('.project-header .mode-switch-item')].findIndex(el => el.contains(hit))
}, p)

async function moreMenu(page) {
  const more = await page.$('.project-header .header-more-btn')
  if (!more || !(await more.isVisible())) return { items: [], problems: [] }
  await more.click()
  await settle(page)
  if (!(await page.$('.header-more-menu'))) return { items: [], problems: ['pressing ⋯ does not open it'] }
  const menu = await page.$eval('.header-more-menu', el => {
    const r = el.getBoundingClientRect(), items = [...el.querySelectorAll('.theme-menu-item')]
    const problems = []
    if (r.left < 0 || r.right > innerWidth) problems.push(`⋯ menu leaves the window (${r.left.toFixed(0)}–${r.right.toFixed(0)})`)
    for (const item of items) { const b = item.getBoundingClientRect(); if (!item.contains(document.elementFromPoint(b.x + b.width / 2, b.y + b.height / 2))) problems.push(`menu item "${item.innerText}" cannot be pressed`) }
    return { items: items.map(i => i.innerText.trim()), problems }
  })
  await page.evaluate(() => { window.__root.headerMoreOpen = false })
  await page.waitForSelector('.header-more-menu', { hidden: true })
  return menu
}

async function runJob(job) {
  const page = await openWorkbench(job)
  for (const width of WIDTHS) {
    await page.setViewport({ width, height: 700 })
    for (const lang of LANGS) {
      const id = `${job.scenario}-${job.platform}-${lang}-${width}`
      const fail = text => failures.push(`${id}: ${text}`)
      await setLanguage(page, lang)
      const ide = await measure(page, job.platform)
      ide.problems.forEach(p => fail(`workbench: ${p}`))
      const menu = await moreMenu(page)
      menu.problems.forEach(fail)
      // Tooltips end with the shortcut: "Split view ⌘\"
      for (const name of ide.all) if (!ide.visible.includes(name) && !menu.items.some(item => name.startsWith(item))) fail(`"${name}" is neither in the bar nor in ⋯`)
      const shot = async mode => { if (out && SHOT_LANGS.includes(lang) && SHOT_WIDTHS.includes(width)) await page.screenshot({ path: `${out}/${id}-${mode}.png`, clip: { x: 0, y: 0, width, height: 84 } }) }
      await shot('workbench')
      // Press Chat twice in one spot, then Workbench twice in one spot
      let chat = null
      for (const [index, wantChat] of [[0, true], [1, false]]) {
        const spot = ide.switch[index + 1]
        // Never press what is not the switch: it could open a dialog over the following cases
        if ((await itemAt(page, spot)) === index) await page.mouse.click(spot.cx, spot.cy)
        await settle(page)
        if ((await inChat(page)) !== wantChat) { fail(`pressing ${wantChat ? 'Chat' : 'Workbench'} did nothing`); await page.evaluate(m => window.__root.switchViewMode(m), wantChat ? 'chat' : 'ide'); await settle(page) }
        if ((await itemAt(page, spot)) !== index) fail(`a second press in the same spot misses ${wantChat ? 'Chat' : 'Workbench'}`)
        else await page.mouse.click(spot.cx, spot.cy)
        await settle(page)
        if ((await inChat(page)) !== wantChat) fail('the second press changed the view')
        const now = await measure(page, job.platform)
        if (wantChat) {
          chat = now; now.problems.forEach(p => fail(`chat: ${p}`)); await shot('chat')
          const items = (await moreMenu(page)).items
          for (const name of now.all) if (!now.visible.includes(name) && !items.some(item => name.startsWith(item))) fail(`chat: "${name}" is neither in the bar nor in ⋯`)
        }
        const moved = Math.max(...now.switch.map((s, i) => Math.max(Math.abs(s.x - ide.switch[i].x), Math.abs(s.w - ide.switch[i].w))))
        if (moved > 0.5) fail(`the switch moves ${moved.toFixed(1)}px after pressing ${wantChat ? 'Chat' : 'Workbench'}`)
      }
      results.push({ id, switch: ide.switch[0], switchInChat: chat.switch[0], name: ide.name, visible: ide.visible, menu: menu.items })
    }
  }
  await page.browserContext().close()
}

// What moved into ⋯ still works from there (narrowest window, temporary project, signed out)
async function runMenuActions(lang) {
  const page = await openWorkbench({ scenario: 'scratch', platform: 'win' })
  await page.setViewport({ width: 760, height: 700 })
  await setLanguage(page, lang)
  const press = async index => {
    await page.click('.project-header .header-more-btn')
    await settle(page)
    const item = await page.$(`.header-more-menu [data-item="${index}"]`)
    if (!item) { if (!(await page.evaluate(sel => document.querySelector(sel).checkVisibility(), index === 'language' ? '.awd-lang-trigger' : '.theme-btn'))) failures.push(`menu ${lang}: "${index}" is nowhere`); await page.evaluate(() => { window.__root.headerMoreOpen = false }); return false }
    await item.click()
    await settle(page)
    return true
  }
  for (const [index, popup] of [['language', '.awd-lang-dropdown'], ['appearance', '.theme-btn .theme-menu']]) {
    if (!(await press(index))) continue
    const ok = await page.evaluate(sel => {
      const el = document.querySelector('.project-header ' + sel)
      if (!el || !el.checkVisibility({ visibilityProperty: true })) return 'not shown'
      const r = el.getBoundingClientRect()
      if (r.left < 0 || r.right > innerWidth) return `leaves the window (${r.left.toFixed(0)}–${r.right.toFixed(0)})`
      return el.contains(document.elementFromPoint(r.x + r.width / 2, r.y + 20)) ? '' : 'covered'
    }, popup)
    if (ok) failures.push(`menu ${lang}: ${index} ${ok}`)
    if (out) await page.screenshot({ path: `${out}/menu-${lang}-${index}.png` })
    await page.keyboard.press('Escape')
    await settle(page)
    if (await page.$('.project-header ' + popup)) failures.push(`menu ${lang}: Esc leaves ${index} open`)
  }
  await page.close()
}

// A client has no switch and no ⋯: whatever the width, everything stays in the bar. Sign-in expired + update ready = fullest
async function runClientView(platform) {
  const page = await openWorkbench({ scenario: 'client', platform })
  assert.equal(await page.$('.project-header .mode-switch-capsule'), null, 'this must be the client view')
  for (const width of WIDTHS) {
    await page.setViewport({ width, height: 700 })
    for (const lang of LANGS) {
      await setLanguage(page, lang)
      const now = await measure(page, platform)
      now.problems.forEach(p => failures.push(`client-${platform}-${lang}-${width}: ${p}`))
      for (const name of now.all) if (!now.visible.includes(name)) failures.push(`client-${platform}-${lang}-${width}: "${name}" is gone`)
      clientCases++
    }
  }
  await page.browserContext().close()
}

// The window narrows while the keyboard is on a button that then moves into ⋯
async function runFocusFollows() {
  const page = await openWorkbench({ scenario: 'scratch', platform: 'win' })
  await setLanguage(page, 'de-DE')
  await page.setViewport({ width: 1920, height: 700 })
  await settle(page)
  await page.focus('.project-header .awd-lang-trigger')
  await page.setViewport({ width: 760, height: 700 })
  await settle(page)
  const got = await page.evaluate(() => ({ folded: !document.querySelector('.awd-lang-trigger').checkVisibility(), onMore: document.activeElement.matches('.header-more-btn') }))
  if (!got.folded) failures.push('focus: the language button is expected to fold here')
  if (!got.onMore) failures.push('focus: lost when the focused button moved into ⋯')
  await page.browserContext().close()
}

let clientCases = 0
try {
  const queue = [...jobs.map(job => () => runJob(job)), ...PLATFORMS.map(platform => () => runClientView(platform)), runFocusFollows, ...LANGS.filter(l => SHOT_LANGS.includes(l)).map(lang => () => runMenuActions(lang))]
  await Promise.all(Array.from({ length: Number(process.env.TOPBAR_WORKERS || 9) }, async () => { for (let next; (next = queue.shift());) await next() }))
} finally { await browser.close() }
if (out) await writeFile(`${out}/report.json`, JSON.stringify({ results, failures, errors }, null, 1))
const kinds = {}
for (const f of failures) { const k = f.replace(/^[^:]*: /, '').replace(/"[^"]*"/g, '"…"').replace(/[\d.]+/g, 'N'); kinds[k] = (kinds[k] || 0) + 1 }
console.log(JSON.stringify({ cases: results.length, clientCases, failures: failures.length, kinds, errors: errors.slice(0, 5) }, null, 1))
if (failures.length) console.log(failures.slice(0, 40).join('\n'))
assert.deepEqual(errors, [], 'the workbench must render without page errors')
assert.equal(failures.length, 0, 'the top bar must hold still and nothing in it may be cut or covered')
