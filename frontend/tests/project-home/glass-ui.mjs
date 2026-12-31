// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Frosted glass (dev-board#2764) on the built workbench with made-up data, headless.
// A blurred picture behind the page stands in for the window effect of the operating system, which only a real
// window has; what is checked here is the page: which surfaces are glass, which stay solid, the setting, the system
// settings that switch glass off, and the contrast of text on glass.
//
// Build first:  npx uni build --outDir <dir>
// Run:          GLASS_DIST=<dir> GLASS_OUT=<dir for pictures> node tests/project-home/glass-ui.mjs
import assert from 'node:assert/strict'
import fs from 'node:fs'
import http from 'node:http'
import path from 'node:path'
import puppeteer from 'puppeteer-core'

const dist = process.env.GLASS_DIST || path.resolve('dist/build/h5')
const out = process.env.GLASS_OUT || path.resolve('dist/glass-ui')
fs.mkdirSync(out, { recursive: true })
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json' }
const server = http.createServer((req, res) => {
  const rel = path.normalize(decodeURIComponent(new URL(req.url, 'http://x').pathname)).replace(/^[/\\]+/, '')
  const file = path.join(dist, rel || 'index.html')
  if (!file.startsWith(dist) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) return res.writeHead(404).end()
  res.writeHead(200, { 'Content-Type': types[path.extname(file)] || 'application/octet-stream' })
  fs.createReadStream(file).pipe(res)
}).listen(0, '127.0.0.1')
await new Promise((done) => server.once('listening', done))
const base = `http://127.0.0.1:${server.address().port}`

export const FILES = [
  [1, '01 Contract drafts', null], [2, '02 Evidence', null], [3, '03 Correspondence', null], [4, '04 Court filings', null],
  [11, 'Supply agreement v3.docx', 1], [12, 'Supply agreement v3 – markup.docx', 1], [13, 'Price schedule.xlsx', 1], [14, 'Closing checklist.docx', 1],
  [21, 'Delivery notes 2025.pdf', 2], [22, 'Photos of the warehouse.png', 2], [31, 'Letter to the supplier.docx', null], [32, 'Timeline.md', null],
  [33, 'Summary for the client.docx', null], [34, 'Hearing slides.pptx', null], [35, 'Costs.xlsx', null], [36, 'Statement of claim.pdf', null],
].map(([id, name, parentId]) => ({ id, name, parentId, isFolder: id < 10, fileType: id < 10 ? null : name.split('.').pop(), projectId: 42, fileSize: 24000, updatedAt: '2026-12-20T09:00:00' }))
const NOTE = '# Timeline\n\n- 3 March 2025: supply agreement signed\n- 14 June 2025: first late delivery\n- 2 September 2025: notice of defects\n- 20 October 2025: claim filed\n'
const PROJECTS = ['Harbour Trading v. Northline', 'Lease review, Riverside 12', 'Orchid Capital, Series A', 'Data protection audit'].map((name, i) => ({ id: 42 + i, name, userId: 7, myRole: 'OWNER', projectType: 'BLANK', createdAt: '2026-10-27T12:00:00', localRoot: `/made-up/${i}` }))

const browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, args: ['--use-mock-keychain', '--password-store=basic'] })

async function open({ theme = 'light', glass = 'off', window: see = true, wallpaper, features = [], language = 'en-US', scale = 2 } = {}) {
  const page = await (await browser.createBrowserContext()).newPage() // storage of its own
  page.errors = []
  page.on('pageerror', (e) => page.errors.push(e.message))
  await page.setViewport({ width: 1400, height: 900, deviceScaleFactor: scale })
  await page.emulateMediaFeatures(features)
  await page.evaluateOnNewDocument((theme, glass, language, see) => {
    localStorage.setItem('checkba_user', JSON.stringify({ type: 'object', data: { id: 7, username: 'synthetic', role: 'USER' } }))
    localStorage.setItem('awd_app_language', language)
    localStorage.setItem('awd_layout_default', 'ide'); localStorage.setItem('awd_firm_nudged', '1')
    localStorage.setItem('awd_theme', theme)
    localStorage.setItem('awd_glass', glass)
    localStorage.setItem('awd_work_log_recording', JSON.stringify({ type: 'boolean', data: true }))
    window.checkbaDesktop = { ocr: {}, shell: { openExternal() {} }, chrome: { platform: 'darwin', onState() {} }, glass: { set: async (mode) => ({ window: see && mode !== 'off', blocked: '' }), onState() {} } }
  }, theme, glass, language, see)
  await page.setRequestInterception(true)
  page.on('request', (req) => {
    const url = new URL(req.url())
    if (!url.pathname.startsWith('/api/')) return url.origin === base || ['data:', 'blob:'].includes(url.protocol) ? req.continue() : req.abort()
    const headers = { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': '*', 'Access-Control-Allow-Methods': '*' }
    if (req.method() === 'OPTIONS') return req.respond({ status: 204, headers })
    let body = []
    const p = url.pathname
    if (/\/(content|raw|download|preview)$/.test(p)) return req.respond({ status: 200, headers, contentType: 'text/markdown', body: NOTE })
    if (p === '/api/projects/42/files') body = url.searchParams.get('tree') === 'true' ? FILES : FILES.filter((f) => String(f.parentId ?? '') === (url.searchParams.get('parentId') || ''))
    else if (p === '/api/projects/42') body = PROJECTS[0]
    else if (p === '/api/projects/my') body = PROJECTS
    else if (p === '/api/auth/me') body = { id: 7, username: 'synthetic', role: 'USER' }
    else if (p === '/api/plugins/market/list') body = { plugins: [], accountConnected: false }
    else if (p === '/api/plugins/bundled') body = { plugins: [] }
    else if (p === '/api/mobile-receive/status') body = { active: false, items: [] }
    else if (p.includes('/license/status')) body = { mode: 'none', accountConnected: false }
    else if (p === '/api/account/status') body = { connected: false }
    else if (p.includes('/version/status')) body = { enabled: false }
    else if (p.includes('/profile') || p.includes('/admin/config')) body = {}
    else if (p.includes('/telemetry/settings')) body = { enabled: false }
    return req.respond({ status: 200, headers, contentType: 'application/json', body: JSON.stringify(body) })
  })
  await page.goto(`${base}/#/pages/project-overview/project-overview?id=42`, { waitUntil: 'networkidle2', timeout: 60000 })
  await page.waitForSelector('.project-switcher', { visible: true })
  await page.evaluate((src) => {
    const ground = document.createElement('div')
    ground.id = 'stand-in'
    ground.style.cssText = `position:fixed;inset:-80px;z-index:-1;background:${src.startsWith('data:') ? `url(${src}) center/cover` : src};filter:blur(40px)`
    document.body.appendChild(ground)
  }, wallpaper || '#888')
  await new Promise((done) => setTimeout(done, 700))
  return page
}

const picture = (file) => `data:image/jpeg;base64,${fs.readFileSync(file, 'base64')}`
const walls = (process.env.GLASS_WALLS || '').split(',').filter(Boolean)
const shots = []
for (const theme of ['light', 'dark']) for (const glass of process.env.GLASS_ONLY_OFF ? ['off'] : ['off', 'frosted', 'clear']) for (const [i, wall] of (walls.length ? walls : ['']).entries()) shots.push({ theme, glass, wall, i })

await Promise.all([0, 1, 2].map(async (lane) => {
  for (const shot of shots.filter((_, n) => n % 3 === lane)) {
    const page = await open({ ...shot, wallpaper: shot.wall && picture(shot.wall) })
    assert.equal(await page.evaluate(() => document.documentElement.getAttribute('data-glass')), shot.glass === 'off' ? null : shot.glass)
    assert.equal(await page.evaluate(() => document.documentElement.hasAttribute('data-glass-window')), shot.glass !== 'off')
    const name = `${shot.theme}-${shot.glass}-${shot.i}`
    await page.screenshot({ path: `${out}/${name}.png` })
    const row = await page.$$('.sidebar-left .tree-item')
    assert.ok(row.length > 4, 'the file tree is there')
    await row[9].click()
    await new Promise((done) => setTimeout(done, 300))
    await page.screenshot({ path: `${out}/${name}-row.png` })
    if (shot.i === 0) {
      await page.click('.theme-btn')
      await new Promise((done) => setTimeout(done, 400))
      await page.screenshot({ path: `${out}/${name}-appearance.png` })
      await page.click('.theme-menu-mask')
      await row[5].click({ button: 'right' })
      await new Promise((done) => setTimeout(done, 400))
      await page.screenshot({ path: `${out}/${name}-context.png` })
      await page.keyboard.press('Escape')
      await page.mouse.click(1000, 450)
      await new Promise((done) => setTimeout(done, 200))
    }
    await page.click('.project-switcher')
    const height = () => page.evaluate(() => new Promise((done) => requestAnimationFrame(() => done(document.querySelector('.switcher-menu').offsetHeight))))
    const first = await height()
    await new Promise((done) => setTimeout(done, 400))
    assert.equal(await height(), first, 'the menu does not grow after it opened')
    await page.screenshot({ path: `${out}/${name}-menu.png` })
    const opening = await page.evaluate(() => { const m = document.querySelector('.switcher-menu').getBoundingClientRect(); const p = document.querySelector('.sidebar-left'); return { cut: p.style.clipPath.startsWith('path'), inside: m.right <= p.getBoundingClientRect().right } })
    assert.deepEqual(opening, shot.glass === 'off' ? { cut: false, inside: false } : { cut: true, inside: true })
    if (opening.cut) {
      const off = await page.evaluate(() => {
        const m = document.querySelector('.switcher-menu').getBoundingClientRect()
        const p = document.querySelector('.sidebar-left')
        const [, x, y] = p.style.clipPath.match(/Z ?M ?([\d.-]+)[ ,]([\d.-]+)/).map(Number)
        const r = parseFloat(getComputedStyle(document.querySelector('.switcher-menu')).borderTopLeftRadius)
        const box = p.getBoundingClientRect()
        return { x: box.left + x - r - m.left, y: box.top + y - m.top }
      })
      assert.ok(Math.abs(off.x) < 1 && Math.abs(off.y) < 1, `the opening lies exactly below the menu: ${JSON.stringify(off)}`)
    }
    await page.evaluate(() => document.querySelector('.switcher-mask').click())
    await new Promise((done) => setTimeout(done, 100))
    assert.equal(await page.evaluate(() => document.querySelector('.sidebar-left').style.clipPath), '', 'closed again')
    assert.deepEqual(page.errors, [])
    await page.close()
  }
}))

// The system asks for solid surfaces.
for (const feature of process.env.GLASS_ONLY_OFF ? [] : [{ name: 'prefers-reduced-transparency', value: 'reduce' }, { name: 'prefers-contrast', value: 'more' }]) {
  const page = await open({ glass: 'frosted' })
  const cdp = await page.createCDPSession()
  await cdp.send('Emulation.setEmulatedMedia', { features: [feature] })
  await page.waitForFunction(() => !document.documentElement.hasAttribute('data-glass'), { timeout: 5000 })
  await cdp.send('Emulation.setEmulatedMedia', { features: [] })
  await page.waitForFunction(() => document.documentElement.getAttribute('data-glass') === 'frosted', { timeout: 5000 })
  await page.close()
}

await browser.close()
server.close()
console.log(`glass-ui: ok, pictures in ${out}`)
