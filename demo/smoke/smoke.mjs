// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Headless smoke test of the three demo steps against a running demo (docs/demo.md):
//   1. the AI redline proposal: three pending tracked changes, accept / reject them in the review panel
//   2. evidence jump: click a source in the report's Sources tab, land on the quoted passage
//   3. Git merge: adopt the alternative draft, get the two-sided conflict dialog, keep both versions
// Usage: DEMO_URL=http://localhost:8080 SMOKE_OUT=./out node smoke.mjs
// Writes numbered screenshots and timings.json into SMOKE_OUT. Exit code 1 on the first failed step.
import { chromium } from 'playwright'
import fs from 'node:fs'
import path from 'node:path'

const BASE = (process.env.DEMO_URL || 'http://localhost:8080').replace(/\/$/, '')
const OUT = path.resolve(process.env.SMOKE_OUT || 'out')
const LANG = process.env.DEMO_LANG || 'en'
const story = JSON.parse(fs.readFileSync(new URL(`../seed/${LANG}/story.json`, import.meta.url), 'utf8'))
const PROJECT = story.project
const FILES = story.files
const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
fs.mkdirSync(OUT, { recursive: true })
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const timings = {}
const t0 = Date.now()

const browser = await chromium.launch({ headless: true })
const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, locale: 'en-US' })
const page = await ctx.newPage()
const pageErrors = []
// written as it happens, so it survives a page that hangs (dev-board#1940: arm64 run 48940585981 failed with no screenshot)
const CONSOLE_LOG = path.join(OUT, 'browser-console.log')
fs.writeFileSync(CONSOLE_LOG, '')
const logLine = (kind, text) => fs.appendFileSync(CONSOLE_LOG, `${((Date.now() - t0) / 1000).toFixed(1)}s ${kind} ${text}\n`)
page.on('console', (m) => logLine(m.type(), m.text().slice(0, 500)))
page.on('pageerror', (e) => { pageErrors.push(e.message.slice(0, 200)); logLine('pageerror', e.message.slice(0, 500)) })
page.on('crash', () => logLine('crash', 'page crashed'))

async function step(name, fn) {
  const s = Date.now()
  try {
    await fn()
    timings[name] = +((Date.now() - s) / 1000).toFixed(1)
    console.log(`PASS ${name} (${timings[name]}s)`)
  } catch (e) {
    console.log(`FAIL ${name}: ${e.message}`)
    // a screenshot that times out means the page itself is unresponsive: record that instead of dropping it
    await page.screenshot({ path: path.join(OUT, `FAIL-${name.replace(/\W+/g, '-')}.png`), timeout: 30000 })
      .catch((err) => logLine('smoke', `failure screenshot failed: ${err.message.split('\n')[0]}`))
    fs.writeFileSync(path.join(OUT, 'timings.json'), JSON.stringify({ ...timings, failed: name }, null, 2))
    await browser.close()
    process.exit(1)
  }
}
const shot = (name) => page.screenshot({ path: path.join(OUT, name + '.png') })
const reviewCount = (label) => page.evaluate((l) => {
  const m = ([...document.querySelectorAll('.rp')].find((e) => e.getClientRects().length)?.innerText || '').match(new RegExp(l + '\\s*(\\d+)'))
  return m ? Number(m[1]) : -1
}, label)
const waitCount = (label, n) => page.waitForFunction(([l, want]) => {
  const m = ([...document.querySelectorAll('.rp')].find((e) => e.getClientRects().length)?.innerText || '').match(new RegExp(l + '\\s*(\\d+)'))
  return !!m && Number(m[1]) === want
}, [label, n], { timeout: 30000 })
async function openFile(name) {
  await page.getByText(name, { exact: false }).first().click()
  await page.getByText('Not now', { exact: true }).click({ timeout: 4000 }).catch(() => {}) // author-name prompt, first time only
}
// the editor engine is a ~50 MB WASM bundle: the first document needs a long budget
const openReview = async () => {
  // each open document keeps its own toolbar in the DOM: only the visible one counts
  await page.getByText('Review', { exact: true }).locator('visible=true').first().click({ timeout: 120000 })
  // a narrow Writer toolbar folds the review tools into a "Review" dropdown (dev-board#1973):
  // the panel is then its "Review panel" item; a wide toolbar opens the panel directly
  const panel = page.locator('.rp:visible').first()
  const item = page.getByText('Review panel', { exact: true }).locator('visible=true').first()
  await panel.or(item).first().waitFor({ timeout: 30000 })
  if (await item.isVisible()) await item.click()
  await panel.waitFor({ timeout: 30000 })
}

let projectId
await step('00-open-workbench', async () => {
  for (let i = 0; i < 120; i++) { // /healthz is 503 while the demo project is being seeded
    const r = await fetch(BASE + '/healthz').catch(() => null)
    if (r && r.ok) break
    if (i === 119) throw new Error('demo did not become healthy')
    await sleep(2000)
  }
  const list = await (await fetch(BASE + '/api/projects/my')).json()
  projectId = (Array.isArray(list) ? list : list.data).find((p) => p.name === PROJECT)?.id
  if (!projectId) throw new Error('demo project not found')
  await page.goto(`${BASE}/#/pages/project-overview/project-overview?id=${projectId}`)
  await page.getByText(FILES.redline).first().waitFor({ timeout: 60000 })
  await page.getByText('OK', { exact: true }).click({ timeout: 5000 }).catch(() => {}) // first-run notice
  if (!(await page.evaluate(() => crossOriginIsolated))) throw new Error('page is not cross-origin isolated (editor engine cannot start)')
  await shot('00-workbench')
})

// ---- 1. AI redline proposal -------------------------------------------------------------------
await step('01-redline-pending', async () => {
  await openFile(FILES.redline)
  await openReview()
  await waitCount('Changes', 3)
  const ai = await page.evaluate(() => ([...document.querySelectorAll('.rp')].find((e) => e.getClientRects().length)?.innerText || '').match(/AI\s*(\d+)/)?.[1])
  if (ai !== '3') throw new Error('expected 3 changes authored by the AI, got ' + ai)
  await shot('01-redline-pending')
})
await step('02-redline-accept-reject', async () => {
  await page.getByRole('button', { name: 'Accept', exact: true }).or(page.getByText('Accept', { exact: true })).first().click()
  await waitCount('Changes', 2)
  await page.getByText('Reject', { exact: true }).first().click()
  await waitCount('Changes', 1)
  await shot('02-redline-one-left')
  await page.getByText('Accept All', { exact: true }).click()
  await waitCount('Changes', 0)
  await shot('03-redline-resolved')
})

// ---- 2. evidence jump -------------------------------------------------------------------------
await step('03-evidence-jump', async () => {
  await openFile(FILES.report)
  await openReview()
  await page.getByText(/^Sources/).locator('visible=true').first().click()
  await page.locator('.ep-card:visible').first().waitFor({ timeout: 30000 })
  if ((await page.locator('.ep-card:visible').count()) !== 3) throw new Error('expected 3 evidence links')
  await shot('04-evidence-sources')
  await page.locator('.ep-target:visible', { hasText: FILES.receipt }).first().click()
  // landed: the receipt opens next to the report and the quoted sentence is selected in it
  await page.getByText(new RegExp('Selected\\s*["“]' + esc(story.receiptQuote.slice(0, 12)))).waitFor({ timeout: 60000 })
  await shot('05-evidence-landed')
})

// ---- 3. Git merge of two versions -------------------------------------------------------------
await step('04-merge-adopt-draft', async () => {
  await page.getByText('Versions', { exact: true }).first().click()
  await page.getByText('Switch to This Draft').waitFor({ timeout: 30000 }) // the panel has loaded
  await page.waitForFunction(() => /\d+ files? changed|No changes/i.test(document.body.innerText), null, { timeout: 30000 })
  if (await page.getByText(/\d+ files? changed/).first().isVisible().catch(() => false)) {
    // editing files started a work session; a draft can only be adopted when it is saved
    await page.getByText('Save Version…').click()
    const input = page.locator('.awd-dialog .uni-input-input')
    await input.click(); await input.type('Reviewed the AI redlines', { delay: 10 }); await sleep(400)
    await page.locator('.session-bar .awd-dialog .awd-btn-primary').click()
    await page.getByText('Reviewed the AI redlines').first().waitFor({ timeout: 30000 })
  }
  await shot('06-versions-with-draft')
  await page.getByText('Switch to This Draft').click()
  await page.getByText('Adopt This Draft').waitFor({ timeout: 30000 })
  await page.getByText(/Adopt This Draft/).first().click()
  const dlg = page.locator('.adopt-dialog')
  await dlg.waitFor({ timeout: 30000 })
  if (!(await dlg.innerText()).includes(FILES.contract)) throw new Error('conflict dialog does not list the contract')
  await shot('07-merge-conflict')
  // the read-only comparison of the two versions (tracked-change view of the clashing clause)
  await dlg.getByText('See the Difference').click()
  await page.getByText(/Version Comparison/).first().waitFor({ timeout: 60000 })
  await sleep(4000) // let the engine draw the comparison
  await shot('07b-merge-compare')
  await page.getByText('Resume', { exact: true }).click({ timeout: 30000 })
  await dlg.waitFor({ timeout: 30000 })
  await dlg.getByText('Keep Both', { exact: false }).first().click()
  await dlg.getByText('Go with My Choices').click()
  await page.waitForFunction(() => !document.querySelector('.adopt-dialog'), null, { timeout: 30000 })
  await page.getByText('Files', { exact: true }).first().click()
  await page.getByText(new RegExp(esc(FILES.contract.replace(/\.docx$/, '')) + '.*(\\(from|（来自)')).first().waitFor({ timeout: 30000 })
  await sleep(2000)
  await shot('08-merge-both-kept')
})

timings.total = +((Date.now() - t0) / 1000).toFixed(1)
timings.pageErrors = pageErrors.length
fs.writeFileSync(path.join(OUT, 'timings.json'), JSON.stringify(timings, null, 2))
console.log('SMOKE OK', JSON.stringify(timings))
await browser.close()
