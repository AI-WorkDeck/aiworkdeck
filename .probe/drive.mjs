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
const matter = path.join(process.env.RUNNER_TEMP, '海港贸易诉北岸设备'); fs.mkdirSync(matter, { recursive: true })
const fx = 'scripts/eval/fixtures'
const put = (from, to) => { const t = path.join(matter, to); fs.mkdirSync(path.dirname(t), { recursive: true }); fs.copyFileSync(path.join(fx, from), t) }
put('contract.docx', '01 合同草稿/供货合同 第三稿.docx'); put('contract-tracked.docx', '01 合同草稿/供货合同 第三稿（修订）.docx')
put('dossier-24p.pdf', '02 证据材料/送货单 2025.pdf'); fs.mkdirSync(path.join(matter, '03 往来函件')); fs.mkdirSync(path.join(matter, '04 诉讼文书'))
put('case-ledger.xlsx', '费用明细.xlsx'); put('case-report.pptx', '庭审演示.pptx'); put('opinion.docx', '违约金法律意见.docx'); put('dossier-50p.pdf', '起诉状.pdf'); put('contract-long.docx', '客户摘要.docx')
fs.writeFileSync(path.join(matter, '时间线.md'), '# 时间线\n\n- 2025-03-03 签订供货合同\n- 2025-06-14 首次迟延交货\n- 2025-09-02 发出质量异议通知\n- 2025-10-20 提起诉讼\n- 2026-01-12 第一次开庭\n')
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
await sleep(4000); shot('00-first'); console.log('first start =>', JSON.stringify(await page.evaluate(() => ({ glass: localStorage.getItem('awd_glass'), hint: localStorage.getItem('awd_glass_hint'), shown: document.documentElement.getAttribute('data-glass'), window: document.documentElement.hasAttribute('data-glass-window'), keys: Object.keys(localStorage) }))))
await page.evaluate(() => {
  const set = (k, v) => localStorage.setItem(k, v)
  set('app_language', 'zh-CN'); set('app_language_manual', '1'); set('awd_theme', 'light'); set('awd_glass', 'off')
  set('awd_work_log_recording', JSON.stringify({ type: 'boolean', data: true }))
})
await page.reload(); await sleep(5000)
execFileSync('/usr/bin/open', ['-a', exe.replace(/\/Contents\/.*/, ''), matter])
await page.waitForFunction(() => /海港/.test(document.querySelector('.project-name-edit, .project-name')?.textContent || ''), { timeout: 60000 }).catch((e) => console.log(e.message))
await sleep(3000); shot('01-open')
fs.writeFileSync(path.join(out, 'state.json'), JSON.stringify(await page.evaluate(() => ({ url: location.href, text: document.body.innerText.slice(0, 1500), keys: Object.keys(localStorage) })), null, 1))
const { default: run } = await import('./shots.mjs')
try { await run({ page, browser, out, sleep, wall, shot, execFileSync, execFile, spawn }) } catch (e) { console.log('FAILED', e.stack); shot('99-failed') }
if (process.env.PERF) { try { console.log(execFileSync('node', ['frontend/tests/desktop-e2e/glass-frame-cost.mjs', '19567', path.join(out, 'cost.json'), '7', '客户摘要'], { encoding: 'utf8', timeout: 400000 })) } catch (e) { console.log('perf', e.stdout, e.stderr) } shot('perf-end') }
app.kill(); await sleep(3000); process.exit(0)
