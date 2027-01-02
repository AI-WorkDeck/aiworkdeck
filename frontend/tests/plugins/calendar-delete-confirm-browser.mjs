// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real H5 workbench + real calendar plugin bundle (official-plugins/calendar/web), synthetic API.
// QA RC 0.94.0 N4: the Delete Event confirm split words mid-word ("deli very"), because plugin
// modals use uni-h5's own .uni-modal__bd { word-break: break-all }. For every UI language and two
// window widths this opens a task, presses Delete, and checks that no word in the confirm text is
// split across lines, while an unbreakable file name still wraps inside the dialog.
// Usage: CALENDAR_WORKBENCH_BASE=http://127.0.0.1:18751 CHROME=<chrome> node tests/plugins/calendar-delete-confirm-browser.mjs
import puppeteer from 'puppeteer-core'
import assert from 'node:assert/strict'
import { readFile, readdir, mkdir, writeFile } from 'node:fs/promises'
import { resolve, dirname, extname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { localDateKey } from '../../src/components/calendar/taskUtils.js'
const root = resolve(dirname(fileURLToPath(import.meta.url)), '../..')
const base = process.env.CALENDAR_WORKBENCH_BASE || 'http://127.0.0.1:5197'
const out = process.env.CALENDAR_WORKBENCH_OUT || '/tmp/calendar-delete-confirm'
await mkdir(out, { recursive: true })
const pluginDir = process.env.CALENDAR_PLUGIN_DIR || resolve(root, '../official-plugins/calendar')
const manifest = JSON.parse(await readFile(resolve(pluginDir, 'manifest.json'), 'utf8'))
const locales = (process.env.LOCALES ? process.env.LOCALES.split(',') : (await readdir(resolve(root, 'src/locales'), { withFileTypes: true })).filter(d => d.isDirectory()).map(d => d.name)).sort()
const widths = (process.env.WIDTHS || '760,1600').split(',').map(Number)
const theme = process.env.THEME || 'light'
// EXPECT_DIALOG=awd: the confirm must be the host's AwdDialog (plugin-app installs the bridge) with a red
// danger Delete button.
const expectDialog = process.env.EXPECT_DIALOG || ''
// The rail title is the host's calendar.railSchedule, or railScheduleTitle with counts.
const railName = async locale => (await import(resolve(root, 'src/locales', locale, 'calendar.js'))).default.railSchedule
const project = { id: 42, name: 'Synthetic matter', userId: 7, myRole: 'OWNER', projectType: 'BLANK' }
const title = 'Confirm delivery of the countersigned settlement agreement Settlement_Agreement_Final_v12_countersigned.docx'
const tasks = [{ id: 31, projectId: 42, projectName: project.name, title, dueDate: localDateKey(), status: 'OPEN', type: 'TODO', files: [] }]
const browser = await puppeteer.launch({ protocolTimeout: 60000, executablePath: process.env.CHROME || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, args: ['--no-sandbox'] })
const results = [], failures = []
try {
  for (const locale of locales) for (const width of widths) {
    const page = await browser.newPage(), errors = []
    page.on('pageerror', e => errors.push(e.message))
    await page.setViewport({ width, height: 900 })
    await page.evaluateOnNewDocument((lang, theme) => { if (window !== window.top) return; localStorage.setItem('app_language', lang); localStorage.setItem('awd_app_language', lang); localStorage.setItem('awd_layout_default', 'ide'); localStorage.setItem('awd_firm_nudged', '1'); localStorage.setItem('awd_theme', theme) }, locale, theme)
    await page.setRequestInterception(true)
    page.on('request', async req => {
      const url = new URL(req.url()), headers = { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': '*', 'Access-Control-Allow-Methods': 'GET,POST,PUT,DELETE,OPTIONS' }
      if (!url.pathname.startsWith('/api/')) {
        if (url.origin !== new URL(base).origin && !['data:', 'blob:'].includes(url.protocol)) return req.abort()
        return req.continue()
      }
      if (req.method() === 'OPTIONS') return req.respond({ status: 204, headers })
      const web = /^\/api\/plugin-web\/calendar\/([a-zA-Z0-9_.\/-]+)$/.exec(url.pathname)
      if (web && !web[1].includes('..')) {
        try { return req.respond({ status: 200, headers: { ...headers, 'Content-Security-Policy': "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; connect-src 'none'" }, contentType: ({ '.js': 'text/javascript', '.html': 'text/html', '.css': 'text/css', '.png': 'image/png' })[extname(web[1])], body: await readFile(resolve(pluginDir, 'web', web[1])) }) } catch { return req.respond({ status: 404, headers, body: '' }) }
      }
      let body = []
      if (url.pathname === '/api/projects/42') body = project
      else if (url.pathname === '/api/projects/my') body = [project]
      else if (url.pathname === '/api/auth/me') body = { id: 7, username: 'synthetic', role: 'USER' }
      else if (url.pathname === '/api/plugins/list') body = [{ ...manifest, enabled: true }]
      else if (url.pathname === '/api/plugins/market/list') body = { plugins: [], accountConnected: false }
      else if (url.pathname === '/api/plugins/bundled') body = { plugins: [] }
      else if (url.pathname === '/api/calendar') body = { code: 0, data: { tasks } }
      else if (url.pathname === '/api/calendar/summary' || url.pathname.endsWith('/tasks/summary')) body = { code: 0, data: { overdue: 0, today: 1, week: 1 } }
      else if (url.pathname.endsWith('/tasks')) body = { code: 0, data: { tasks } }
      else if (url.pathname.includes('/license/status')) body = { mode: 'none', accountConnected: false }
      else if (url.pathname === '/api/account/status') body = { connected: false }
      else if (url.pathname.includes('/version/status')) body = { enabled: false }
      else if (url.pathname.includes('/profile') || url.pathname.includes('/admin/config')) body = {}
      else if (url.pathname.includes('/telemetry/settings')) body = { enabled: false }
      return req.respond({ status: 200, headers, contentType: 'application/json', body: JSON.stringify(body) })
    })
    const tag = locale + '-' + width + (theme === 'light' ? '' : '-' + theme)
    try {
      await page.goto(base + '/#/pages/project-overview/project-overview?id=42', { waitUntil: 'networkidle0', timeout: 90000 })
      const rail = '.left-rail .rail-btn[title^="' + (await railName(locale)) + '"]'
      await page.waitForSelector(rail, { visible: true })
      // First visit shows a one-time host notice (activity log is on); dismiss it.
      const notice = await page.waitForSelector('.awd-dlg__confirm', { visible: true, timeout: 2500 }).catch(() => null)
      if (notice) { await notice.click(); await page.waitForSelector('.awd-dlg__confirm', { hidden: true }) }
      await page.click(rail)
      // Narrow windows show no sidebar iframe, so open the task from the month grid.
      const workspace = await (await page.waitForSelector('.workbench iframe')).contentFrame()
      await workspace.waitForSelector('.fc-event')
      let dialog = null
      for (let i = 0; i < 4 && !dialog; i++) {
        await workspace.click('.fc-event')
        dialog = await workspace.waitForSelector('.task-dialog', { visible: true, timeout: 3000 }).catch(() => null)
      }
      if (!dialog) throw new Error('task dialog did not open')
      // The dialog animates in; a click during that is lost, so retry until the confirm shows.
      let bd = null
      for (let i = 0; i < 4 && !bd; i++) {
        await new Promise(r => setTimeout(r, 400))
        await workspace.click('.task-dialog .td-btn-danger')
        bd = await workspace.waitForSelector('.awd-dlg__body, .uni-modal__bd', { visible: true, timeout: 3000 }).catch(() => null)
      }
      if (!bd) throw new Error('delete confirm did not open')
      await new Promise(r => setTimeout(r, 500)) // fade-in
      // Every run of letters/digits (one "word") must sit on one line; the dialog must not scroll sideways.
      const check = await bd.evaluate(el => {
        const text = el.textContent, split = []
        const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT)
        for (let t = walker.nextNode(); t; t = walker.nextNode()) {
          // Tokens between spaces; one longer than 30 characters (the file name) is wider than the
          // dialog and has to wrap somewhere, which is what overflow-wrap is for.
          const longTokens = [...t.data.matchAll(/\S{31,}/g)].map(x => [x.index, x.index + x[0].length])
          for (const m of t.data.matchAll(/[\p{L}\p{M}\p{N}'’]+/gu)) {
            if (longTokens.some(([a, b]) => m.index >= a && m.index < b)) continue
            // Han/kana/Thai have no spaces between words, and Hangul breaks between syllables under
            // word-break: normal (the browser default): any break there is legal.
            if (/[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Thai}\p{Script=Hangul}]/u.test(m[0])) continue
            const r = document.createRange(); r.setStart(t, m.index); r.setEnd(t, m.index + m[0].length)
            const tops = new Set([...r.getClientRects()].filter(x => x.width > 0).map(x => Math.round(x.top)))
            if (tops.size > 1) split.push(m[0])
          }
        }
        const cs = getComputedStyle(el)
        const title = (el.closest('.awd-dlg, uni-modal') || document).querySelector('.awd-dlg__title, .uni-modal__title')
        const box = el.closest('.awd-dlg, uni-modal') || document
        return { dialog: el.classList.contains('awd-dlg__body') ? 'awd' : 'uni', danger: !!box.querySelector('.awd-dlg__btn--danger'), title: title ? title.textContent.trim() : '', text, split, wordBreak: cs.wordBreak, overflowWrap: cs.overflowWrap, overflowX: el.scrollWidth - el.clientWidth }
      })
      await page.screenshot({ path: out + '/' + tag + '.png' })
      const row = { locale, width, ...check, errors }
      results.push(row)
      if (check.split.length || check.overflowX > 1 || errors.length || (expectDialog === 'awd' && (check.dialog !== 'awd' || !check.danger))) failures.push(row)
    } catch (e) {
      await page.screenshot({ path: out + '/' + tag + '-failure.png' }).catch(() => {})
      failures.push({ locale, width, error: e.message, errors })
    } finally { await page.close() }
  }
} finally { await browser.close() }
await writeFile(out + '/report.json', JSON.stringify({ results, failures }, null, 2))
for (const f of failures) console.log('FAIL', f.locale, f.width, f.error || ('split: ' + JSON.stringify(f.split) + ' word-break: ' + f.wordBreak + ' overflowX: ' + f.overflowX), f.errors && f.errors.length ? f.errors[0] : '')
console.log(`${results.length - failures.filter(f => !f.error).length}/${locales.length * widths.length} pass`)
assert.deepEqual(failures, [])
