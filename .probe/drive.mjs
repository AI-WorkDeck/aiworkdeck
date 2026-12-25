// Throwaway: drives the packaged app on a hosted runner. Args: executable outDir wallDir
import fs from 'node:fs'
import path from 'node:path'
import { spawn, execFileSync, execFile } from 'node:child_process'
import { createRequire } from 'node:module'
const puppeteer = createRequire(path.resolve('frontend/package.json'))('puppeteer-core')
const [exe, out, walls] = process.argv.slice(2)
fs.mkdirSync(out, { recursive: true })
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const home = path.join(process.env.RUNNER_TEMP, 'awd-home'); fs.mkdirSync(home, { recursive: true })
const matter = path.join(process.env.RUNNER_TEMP, 'Harbour Trading v. Northline'); fs.mkdirSync(matter, { recursive: true })
const fx = 'scripts/eval/fixtures'
const put = (from, to) => { const t = path.join(matter, to); fs.mkdirSync(path.dirname(t), { recursive: true }); fs.copyFileSync(path.join(fx, from), t) }
put('contract.docx', '01 Contract drafts/Supply agreement v3.docx'); put('contract-tracked.docx', '01 Contract drafts/Supply agreement v3 – markup.docx')
put('dossier-24p.pdf', '02 Evidence/Delivery notes 2025.pdf'); fs.mkdirSync(path.join(matter, '03 Correspondence')); fs.mkdirSync(path.join(matter, '04 Court filings'))
put('case-ledger.xlsx', 'Costs.xlsx'); put('case-report.pptx', 'Hearing slides.pptx'); put('opinion.docx', 'Letter to the supplier.docx'); put('dossier-50p.pdf', 'Statement of claim.pdf'); put('contract-long.docx', 'Summary for the client.docx')
fs.writeFileSync(path.join(matter, 'Timeline.md'), '# Timeline\n\n- 3 March 2025: supply agreement signed\n- 14 June 2025: first late delivery\n- 2 September 2025: notice of defects\n- 20 October 2025: claim filed\n- 12 January 2026: first hearing\n')
const wall = (name) => { execFileSync('.probe/wall', [path.join(walls, name)]); }
const shot = (name) => { try { execFileSync('/usr/sbin/screencapture', ['-x', path.join(out, name + '.png')], { timeout: 20000 }) } catch (e) { console.log('shot', name, e.message) } }
const log = fs.openSync(path.join(out, 'app.log'), 'w')
const app = spawn(exe, ['--remote-debugging-port=19567'], { env: { ...process.env, AWD_HOME: home }, stdio: ['ignore', log, log] })
app.on('exit', (c) => console.log('app exit', c))
let browser
for (let i = 0; i < 240 && !browser; i++) { try { browser = await puppeteer.connect({ browserURL: 'http://127.0.0.1:19567', defaultViewport: null, protocolTimeout: 120000 }) } catch { await sleep(500) } }
let page
for (let i = 0; i < 240 && !page; i++) { page = (await browser.pages()).find((p) => p.url().includes('index.html')); if (!page) await sleep(500) }
console.log('page', page.url())
await sleep(4000); shot('00-first')
await page.evaluate(() => {
  const set = (k, v) => localStorage.setItem(k, v)
  set('awd_app_language', 'en-US'); set('awd_theme', 'light'); set('awd_glass', 'off')
  set('awd_work_log_recording', JSON.stringify({ type: 'boolean', data: true }))
})
await page.reload(); await sleep(5000)
execFileSync('/usr/bin/open', ['-a', exe.replace(/\/Contents\/.*/, ''), matter])
await page.waitForFunction(() => /Harbour/.test(document.querySelector('.project-name-edit, .project-name')?.textContent || ''), { timeout: 60000 }).catch((e) => console.log(e.message))
await sleep(3000); shot('01-open')
fs.writeFileSync(path.join(out, 'state.json'), JSON.stringify(await page.evaluate(() => ({ url: location.href, text: document.body.innerText.slice(0, 1500), keys: Object.keys(localStorage) })), null, 1))
const { default: run } = await import('./shots.mjs')
try { await run({ page, browser, out, sleep, wall, shot, execFileSync, execFile, spawn }) } catch (e) { console.log('FAILED', e.stack); shot('99-failed') }
if (process.env.PERF) { try { console.log(execFileSync('node', ['frontend/tests/desktop-e2e/glass-frame-cost.mjs', '19567', path.join(out, 'cost.json'), '3', 'Summary for the client'], { encoding: 'utf8', timeout: 400000 })) } catch (e) { console.log('perf', e.stdout, e.stderr) } shot('perf-end') }
app.kill(); await sleep(3000); process.exit(0)
