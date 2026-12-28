// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 宿主录屏第 1 轮的改动（contract-changes 23-28、PLUGIN_SPEC §8.4）插件跟上：value.check 算需核对、run.tableCost 是全表花费、
// 重读还是读不了时写宿主的原因、另存为存好 / 取消时插件不再提示、修改过的格子只显示真正的原条款、在原文中打开发整句引文。
import test from 'node:test'
import assert from 'node:assert/strict'
import { M, openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'

const FILES = [
  { id: '11', path: '05-重大合同/采购合同A.docx' },
  { id: '12', path: '05-重大合同/采购合同B.docx' },
  { id: '13', path: '05-重大合同/销售合同C.docx' }
]
const COLS = [
  { id: 'coc', title: '控制权变更', prompt: '控制权变更时合同怎么约定？', type: 'text' },
  { id: 'yn', title: '可否解除', prompt: '对方能否解除？', type: 'yesno' }
]
const NOTE = '引文没有直接写明这个答案，请核对原文。'
const q = (text, quote) => ({ text, locator: { type: 'docx', quote: quote || text, occurrence: 1 }, window: 1 })
const fmt = (cents) => new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'USD', minimumFractionDigits: 2, maximumFractionDigits: cents / 100 < 0.1 ? 3 : 2 }).format(cents / 100)
const esc = (s) => s.replace(/[.*+?^${}()|[\]\\/-]/g, '\\$&')

// ------------------------------------------------------------------ 1. value.check
function checkAnswer(fid, col) {
  if (fid === '11' && col.id === 'coc') return { basis: 'clause', verified: true, value: { type: 'text', text: '隐含须经乙方同意', reason: '第九条', check: { note: NOTE } }, quotes: [q('甲方控股股东变更的，应通知乙方。')] }
  if (fid === '12' && col.id === 'yn') return { basis: 'clause', verified: true, value: { type: 'yesno', bool: true, text: '是', reason: '第十条', check: { note: NOTE } }, quotes: [q('乙方可以采取措施。')] }
  if (col.type === 'yesno') return { basis: 'clause', verified: true, value: { type: 'yesno', bool: false, text: '否', reason: '第十条' }, quotes: [q('不得解除。')] }
  return { basis: 'clause', verified: true, value: { type: 'text', text: '须经乙方同意', reason: '第九条' }, quotes: [q('须经乙方事先书面同意。')] }
}

test('#24：value.check 的格子算需核对（计数、是 / 否、筛选、右侧栏写宿主的说法、导出状态与理由）', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS, answer: checkAnswer })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.equal(Number(p.q('[data-chip="c:check"] b').textContent), 2, '计数行：两格需核对')
  assert.ok(p.cell('11', 'coc').classList.contains('c-check'))
  assert.match(p.cell('11', 'coc').textContent, /需核对/)
  assert.equal(p.cell('11', 'coc').querySelector('.tag.warn').title, NOTE, '悬停看到宿主的说法')
  assert.match(p.cell('12', 'yn').textContent, /需核对/, '是 / 否列带需核对标签')
  assert.match(p.cell('12', 'yn').textContent, /^是/, '推断的“是”仍写“是”（review-2408-b #1）')
  assert.doesNotMatch(p.cell('13', 'coc').textContent, /需核对/)
  // 筛选：需核对只留这两行；是 / 否列的筛选值仍是 yes（review-2408-b #1）
  p.q('[data-chip="c:check"]').click(); await tick()
  assert.deepEqual([...p.state().rows.map((r) => r.fileId)], ['11', '12'])
  p.q('[data-chip="c:check"]').click(); await tick()
  const S = p.state()
  const ctx = { files: S.files, cells: S.cells, cols: S.T.cols, rows: S.T.rows, rv: S.T.rv, run: S.run, runFiles: S.runFiles }
  const zh = (k, prm) => p.w.AWD_TR_L10N['zh-CN'][k].replace(/\{(\w+)\}/g, (m, x) => (prm && prm[x] != null ? prm[x] : m))
  assert.equal(M.filterVal(S.T.rows[1], S.T.cols[1], ctx, zh), 'yes')
  // 右侧栏：答案下写宿主的说法
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  assert.equal(p.q('.side .ans-check').textContent, NOTE)
  assert.match(p.q('.side .ans').textContent, /需核对/)
  // 导出：状态列是需核对，理由列带上宿主的说法
  const data = M.exportRows(ctx, S.T.rows, zh, {})
  const r11 = data.main.find((r) => r[0] === '采购合同A.docx')
  assert.equal(r11[5], '需核对')
  assert.equal(r11[4], '第九条\n' + NOTE)
  const r12 = data.main.find((r) => r[0] === '采购合同B.docx')
  assert.equal(r12[8], '需核对')
  // 律师确认后不再是需核对
  p.key('Enter'); await tick(20)
  assert.equal(Number(p.q('[data-chip="c:check"] b').textContent), 1)
})

// ------------------------------------------------------------------ 2. run.tableCost 与 failureDetail
test('#26：标题行用宿主的 run.tableCost 写全表合计（面板关着时跑的运行插件账上没有，也算进去）', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS })
  await runAll(host, [COLS[0]], FILES) // 面板没开：插件自己的账上没有这次
  await runAll(host, [COLS[1]], FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const cpc = host.opts.centsPerCall
  const first = host.runs.get('run1').calls * cpc
  const second = host.runs.get('run2').calls * cpc
  const st = await host.call('extract.status', { tableId: host.tableId })
  assert.deepEqual(st.run.tableCost, { cents: Math.round((first + second) * 100) / 100, unknownRuns: 0, settled: false, currency: 'USD', runs: 2, ownRuns: 0, excludedRuns: 0, ocr: 'billed_separately' }, '假宿主照 contract-changes 26 / 29 / 30 给 tableCost')
  const line = p.q('.tr-run').textContent
  assert.match(line, new RegExp('本次约 ' + esc(fmt(second)) + ' · 全表合计约 ' + esc(fmt(first + second))), line)
})

test('#26：老宿主没有 tableCost 时仍用插件自己的账', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS, tableCost: false })
  await runAll(host, [COLS[0]], FILES)
  await runAll(host, [COLS[1]], FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const second = host.runs.get('run2').calls * host.opts.centsPerCall
  assert.equal((await host.call('extract.status', { tableId: host.tableId })).run.tableCost, undefined)
  const line = p.q('.tr-run').textContent
  assert.match(line, new RegExp('花费约 ' + esc(fmt(second))), line)
  assert.doesNotMatch(line, /全表合计/)
})

const SCAN = [{ id: '14', path: '扫描件/扫描合同.pdf' }]
const OCR_OFF = '扫描件没有文字层；「扫描件识别」没有设为允许云端识别，所以没有读。可在 设置 → AI 功能设置 → 扫描件识别 中改为「允许云端识别并计费」后重读。'
async function rereadScan(failureDetail, language) {
  const host = await seededHost({ files: SCAN, cols: [COLS[0]], failures: { 14: 'no_text_layer' }, failureDetails: { 14: failureDetail } })
  await runAll(host, [COLS[0]], SCAN)
  const p = await openPanel(host, language ? { language } : undefined)
  p.q('tr[data-row="14"] td.rowmsg').click(); await tick()
  p.q('.side-foot [data-rowact="retry"]').click()
  await p.until(() => host.calls('extract.start').length === 2)
  await p.until(() => !M.isActiveRun(p.state().run) && p.state().toast && p.state().toast.text.includes('扫描合同.pdf'))
  return { host, p }
}

test('#27：重读后还是同样读不了，提示写宿主这次给的原因（写明去设置哪里改）', async (t) => {
  const { p } = await rereadScan(OCR_OFF)
  t.after(() => p.close())
  assert.equal(p.state().toast.text, '“扫描合同.pdf”还是读不了：' + OCR_OFF)
})

test('#27：宿主没给原因、或界面不是中英文时，用插件自己的原因与提示', async (t) => {
  const a = await rereadScan('')
  t.after(() => a.p.close())
  assert.equal(a.p.state().toast.text, '“扫描合同.pdf”还是读不了：扫描件，没有文字层。在设置里开启扫描件识别（OCR）后可以重读。')
  const b = await rereadScan('Scanned file with no text layer. Change it in Settings → AI → Scanned Document Recognition, then reread.', 'de-DE')
  t.after(() => b.p.close())
  assert.doesNotMatch(b.p.state().toast.text, /Settings → AI/, '德语界面不混英文句子')
  assert.equal(b.p.state().toast.text, b.p.w.AWD_TR_L10N['de-DE']['panel.toast.rereadStill'].replace('{f}', '扫描合同.pdf').replace('{why}', b.p.w.AWD_TR_L10N['de-DE']['panel.file.no_text_layer']) + ' ' + b.p.w.AWD_TR_L10N['de-DE']['panel.file.ocrHint'])
})

// ------------------------------------------------------------------ 3. files.download
async function exportWith(download) {
  const host = await seededHost({ files: FILES, cols: COLS, download })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  p.q('[data-act="export"]').click(); await tick()
  p.q('[data-m="ex"][data-f="xlsx"]').click()
  await p.until(() => host.calls('files.download').length === 1)
  await tick(20)
  return p
}

test('files.download：宿主存好了（saved:true）不再说“已开始下载”；关掉另存为对话框（cancelled）什么也不说', async (t) => {
  const saved = await exportWith('saved')
  t.after(() => saved.close())
  assert.ok(!saved.state().toast || !/已开始下载/.test(saved.state().toast.text), JSON.stringify(saved.state().toast))
  const cancelled = await exportWith('cancelled')
  t.after(() => cancelled.close())
  assert.equal(cancelled.state().toast, null, JSON.stringify(cancelled.state().toast))
  // 网页版（不带 saved）照旧；存盘失败照旧报错
  const web = await exportWith('started')
  t.after(() => web.close())
  assert.match(web.state().toast.text, /已开始下载/)
  const failed = await exportWith('failed')
  t.after(() => failed.close())
  assert.ok(failed.state().toast && !/已开始下载/.test(failed.state().toast.text))
})

// ------------------------------------------------------------------ 6. amended 的原条款
const AMEND = '补充协议第二条：第九条修改为“甲方控股股东变更的，须经乙方书面同意”。'
const ORIG = '第九条 甲方控股股东变更的，应通知乙方。'
function amendAnswer(fid, col) {
  const base = { basis: 'clause', verified: true, value: { type: 'text', text: '须经乙方书面同意', reason: '补充协议修改了第九条' }, quotes: [q(AMEND)] }
  if (col.id !== 'coc') return checkAnswer('13', col)
  if (fid === '11') return Object.assign(base, { conflict: { kind: 'amended', note: '补充协议修改', quotes: [q(AMEND)] } }) // 老宿主：把答案引文抄了一份
  if (fid === '12') return Object.assign(base, { conflict: { kind: 'amended', note: '补充协议新增', quotes: [] } }) // 原文没有这一条
  return Object.assign(base, { conflict: { kind: 'amended', note: '补充协议修改', quotes: [q(ORIG)] } })
}

test('#23：修改过的格子只在真有原条款时显示“原条款 · 已被补充协议修改”，不把修改条款再显示一遍', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS, answer: amendAnswer, text: () => ORIG + '\n' + AMEND })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const side = async (fid) => { p.cell(fid, 'coc').querySelector('button').click(); await tick(); return p.q('.side') }
  let s = await side('11')
  assert.equal(s.querySelectorAll('.src').length, 1, '答案引文只出现一次')
  assert.equal(s.querySelectorAll('.src.old').length, 0)
  assert.doesNotMatch(s.textContent, /原条款 · 已被补充协议修改/)
  s = await side('12')
  assert.equal(s.querySelectorAll('.src.old').length, 0, '空的原条款列表不显示')
  assert.doesNotMatch(s.textContent, /原条款/)
  s = await side('13')
  assert.equal(s.querySelectorAll('.src.old').length, 1)
  assert.match(s.querySelector('.src.old').textContent, /原条款 · 已被补充协议修改/)
  assert.match(s.querySelector('.src.old').textContent, /应通知乙方/)
  assert.equal(s.querySelectorAll('.src').length, 2)
  // 导出的出处表同一口径
  const S = p.state()
  const ctx = { files: S.files, cells: S.cells, cols: S.T.cols, rows: S.T.rows, rv: S.T.rv, run: S.run, runFiles: S.runFiles }
  const zh = (k, prm) => p.w.AWD_TR_L10N['zh-CN'][k].replace(/\{(\w+)\}/g, (m, x) => (prm && prm[x] != null ? prm[x] : m))
  const src = M.exportRows(ctx, S.T.rows, zh, {}).src.filter((r) => r[1] === '控制权变更')
  assert.deepEqual(src.map((r) => [r[0].split('/').pop(), String(r[4]).startsWith('原条款') ? 'old' : 'new']),
    [['采购合同A.docx', 'new'], ['采购合同B.docx', 'new'], ['销售合同C.docx', 'new'], ['销售合同C.docx', 'old']])
})

// ------------------------------------------------------------------ 5. 在原文中打开
test('#28：在原文中打开发一段之内引文的全文（宿主按词边界自己截）；跨段的仍发定位句', async (t) => {
  const LONG_EN = 'Neither Party may assign or transfer any of its rights or obligations under this Agreement to any third party without the prior written consent of the other Party, which consent shall not be unreasonably withheld.'
  const MULTI = '第九条 转让\n未经乙方书面同意，甲方不得转让。'
  const answer = (fid, col) => (col.id !== 'coc' ? checkAnswer('13', col)
    : fid === '11' ? { basis: 'clause', verified: true, value: { type: 'text', text: 'Consent', reason: '9' }, quotes: [q(LONG_EN, LONG_EN.slice(0, 117))] }
      : { basis: 'clause', verified: true, value: { type: 'text', text: '须经同意', reason: '9' }, quotes: [q(MULTI, '第九条 转让 未经乙方书面同意，甲方不得转让。')] })
  const host = await seededHost({ files: FILES, cols: COLS, answer })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  p.q('.src-where .open').click(); await tick()
  assert.deepEqual(host.calls('ui.openFile')[0].params.locator, { type: 'docx', quote: LONG_EN, occurrence: 1 })
  p.cell('12', 'coc').querySelector('button').click(); await tick()
  p.q('.src-where .open').click(); await tick()
  assert.equal(host.calls('ui.openFile')[1].params.locator.quote, '第九条 转让 未经乙方书面同意，甲方不得转让。')
})
