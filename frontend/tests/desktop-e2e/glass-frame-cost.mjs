// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// What frosted glass costs per frame (dev-board#2764). Attaches to a running app that was started with
// --remote-debugging-port and has a folder with files open; changes only the glass setting and puts it back.
//
//   node tests/desktop-e2e/glass-frame-cost.mjs <port> <out.json> [rounds] [document name]
//
// Three actions, each with Off, Frosted and Clear in turn, several rounds: typing in the open document, scrolling the
// file tree, opening and closing a menu. Per frame: busy time of the page, the compositor and the graphics process
// from a trace, and the gap between frames that reached the screen. Typing starts only when the document is drawn
// completely: in a long document the editor can be seconds behind the keys, with or without glass.
import fs from 'node:fs'
import { createHash } from 'node:crypto'
import puppeteer from 'puppeteer-core'

const [port = '19567', out = 'glass-frame-cost.json', rounds = '3', documentName = ''] = process.argv.slice(2)
const sleep = (ms) => new Promise((done) => setTimeout(done, ms))
const browser = await puppeteer.connect({ browserURL: `http://127.0.0.1:${port}`, defaultViewport: null, protocolTimeout: 120000 })
const page = (await browser.pages()).find((p) => p.url().includes('index.html'))
const before = await page.evaluate(() => localStorage.getItem('awd_glass'))

const setGlass = async (mode) => {
  await page.click('.theme-btn')
  await page.waitForSelector('.theme-menu')
  const n = ['off', 'frosted', 'clear'].indexOf(mode)
  await page.evaluate((n) => {
    const items = [...document.querySelectorAll('.theme-menu .theme-menu-item:not(.theme-skin-item)')]
    items[items.length - 3 + n].click()
    document.querySelector('.theme-menu-mask').click()
  }, n)
  await sleep(700)
  return page.evaluate(() => `${document.documentElement.getAttribute('data-glass')}${document.documentElement.hasAttribute('data-glass-window') ? '+window' : ''}`)
}

if (documentName) {
  await page.evaluate((name) => [...document.querySelectorAll('.sidebar-left .tree-item')].find((e) => e.textContent.includes(name))?.click(), documentName)
  await sleep(15000)
}

// Waits until the document stops changing: at most two pictures (caret on and off) for 2.5 s. Returns when the last
// new picture came, in ms, or -1.
async function drawn(max = 45000) {
  const clip = await page.evaluate(() => { const r = document.querySelector('.content-area').getBoundingClientRect(); return { x: Math.round(r.x + 60), y: Math.round(r.y + 150), width: Math.round(r.width - 160), height: Math.round(r.height - 230) } })
  const from = Date.now(), seen = new Map()
  let last = from
  while (Date.now() - from < max) {
    const picture = createHash('sha256').update(await page.screenshot({ clip, encoding: 'base64' })).digest('hex')
    const now = Date.now()
    if (!seen.has(picture)) last = now
    seen.set(picture, now)
    for (const [key, at] of seen) if (now - at > 2500) seen.delete(key)
    if (now - last > 2500 && seen.size <= 2) return last - from
    await sleep(120)
  }
  return -1
}

const actions = {
  async typing() {
    if (!documentName) return false
    const box = await page.evaluate(() => { const r = document.querySelector('.content-area').getBoundingClientRect(); return [r.x + r.width / 2, r.y + r.height / 2] })
    await page.mouse.click(...box)
    for (const key of 'the parties agree as follows ') { await page.keyboard.press(key === ' ' ? 'Space' : `Key${key.toUpperCase()}`); await sleep(60) }
    return true
  },
  async scrolling() {
    const box = await page.evaluate(() => { const r = document.querySelector('.sidebar-left .tree-content').getBoundingClientRect(); return [r.x + r.width / 2, r.y + 120] })
    await page.mouse.move(...box)
    for (let i = 0; i < 60; i++) { await page.mouse.wheel({ deltaY: i < 30 ? 40 : -40 }); await sleep(16) }
    return true
  },
  async menu() {
    for (let i = 0; i < 6; i++) {
      await page.click('.project-switcher'); await sleep(260)
      await page.evaluate(() => document.querySelector('.switcher-mask')?.click()); await sleep(160)
    }
    return true
  },
}

const session = await browser.target().createCDPSession()
async function traced(action) {
  const events = []
  const collect = ({ value }) => events.push(...value)
  session.on('Tracing.dataCollected', collect)
  const complete = new Promise((done) => session.once('Tracing.tracingComplete', done))
  await session.send('Tracing.start', { transferMode: 'ReportEvents', traceConfig: { includedCategories: ['toplevel', 'viz', 'cc', 'gpu', 'benchmark', '__metadata'] } })
  const ran = await action()
  await session.send('Tracing.end'); await complete
  session.off('Tracing.dataCollected', collect)
  if (!ran) return null
  const threads = new Map(), processes = new Map()
  for (const e of events) {
    if (e.name === 'thread_name') threads.set(`${e.pid}:${e.tid}`, e.args.name)
    if (e.name === 'process_name') processes.set(e.pid, e.args.name)
  }
  const swaps = events.filter((e) => /Display::DrawAndSwap|DirectRenderer::DrawFrame|SkiaRenderer::SwapBuffers/.test(e.name) && e.ph === 'X' && e.name === 'Display::DrawAndSwap').map((e) => e.ts).sort((a, b) => a - b)
  const busy = {}
  // top-level tasks only: they contain everything below them
  const lanes = {}
  for (const e of events) if (e.ph === 'X' && e.dur) (lanes[`${e.pid}:${e.tid}`] ||= []).push(e)
  for (const [lane, list] of Object.entries(lanes)) {
    list.sort((a, b) => a.ts - b.ts || b.dur - a.dur)
    let end = 0, sum = 0
    for (const e of list) { const stop = e.ts + e.dur; if (stop > end) { sum += stop - Math.max(e.ts, end); end = stop } }
    const name = `${processes.get(Number(lane.split(':')[0])) || '?'} / ${threads.get(lane) || '?'}`
    busy[name] = (busy[name] || 0) + sum / 1000
  }
  const gaps = swaps.slice(1).map((t, i) => (t - swaps[i]) / 1000).filter((g) => g < 200).sort((a, b) => a - b)
  const frames = Math.max(1, swaps.length)
  const pick = (re) => Object.entries(busy).filter(([n]) => re.test(n)).reduce((s, [, v]) => s + v, 0) / frames
  return { frames: swaps.length, page: pick(/Renderer \/ CrRendererMain/), compositor: pick(/Renderer \/ Compositor|VizCompositor/), graphics: pick(/GPU Process \/ (CrGpuMain|.*Skia|.*GPU)/), gapMedian: gaps[gaps.length >> 1], gap95: gaps[Math.floor(gaps.length * 0.95)] }
}

const results = []
for (let round = 0; round < Number(rounds); round++) {
  for (const mode of ['off', 'frosted', 'clear']) {
    const shown = await setGlass(mode)
    for (const [name, action] of Object.entries(actions)) {
      const typing = name === 'typing' && documentName
      if (typing) await drawn()
      const r = await traced(action)
      if (typing) r.textCompleteAfterMs = await drawn()
      if (r) results.push({ round, mode, shown, name, ...r, total: r.page + r.compositor + r.graphics })
    }
  }
}
await setGlass(['off', 'frosted', 'clear'].includes(before) ? before : 'off')

const median = (list) => list.sort((a, b) => a - b)[list.length >> 1]
const table = {}
for (const name of Object.keys(actions)) for (const mode of ['off', 'frosted', 'clear']) {
  const rows = results.filter((r) => r.name === name && r.mode === mode)
  if (rows.length) table[`${name} ${mode}`] = Object.fromEntries(['frames', 'page', 'compositor', 'graphics', 'total', 'gapMedian', 'gap95'].map((k) => [k, Math.round(median(rows.map((r) => r[k] ?? 0)) * 100) / 100]))
}
console.table(table)
fs.writeFileSync(out, JSON.stringify({ when: new Date().toISOString(), table, results }, null, 1))
browser.disconnect()
