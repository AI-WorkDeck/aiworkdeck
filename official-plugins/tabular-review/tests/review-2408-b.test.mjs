// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// PR #2408 第二轮复核（review-2408-b）：推断的“是”可直接确认、在原文中打开的 occurrence 与拼合引文、重读原因按失败类与运行语言、
// value.check 的说法按界面语言、宿主合计跳过别的币种时不叫全表合计、模板补充说明不超过宿主 1,000 字上限。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { M, TPL, openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'

const FILES = [
  { id: '11', path: '05-重大合同/采购合同A.docx' },
  { id: '12', path: '05-重大合同/采购合同B.docx' }
]
const COLS = [
  { id: 'coc', title: '控制权变更', prompt: '控制权变更时合同怎么约定？', type: 'text' },
  { id: 'yn', title: '可否解除', prompt: '对方能否解除？', type: 'yesno' }
]
const HOST_NOTE_EN = 'The quote does not state this answer directly; please check'
const q = (text, quote, occurrence) => ({ text, locator: { type: 'docx', quote: quote || text, occurrence: occurrence || 1 }, window: 1 })
const dict = (p, lang) => (k, prm) => p.w.AWD_TR_L10N[lang][k].replace(/\{(\w+)\}/g, (m, x) => (prm && prm[x] != null ? prm[x] : m))
const ctxOf = (S) => ({ files: S.files, cells: S.cells, cols: S.T.cols, rows: S.T.rows, rv: S.T.rv, run: S.run, runFiles: S.runFiles })

function inferred(fid, col) {
  if (col.type === 'yesno') {
    return fid === '12'
      ? { basis: 'clause', verified: true, value: { type: 'yesno', bool: true, text: '是', reason: '第十条', check: { note: HOST_NOTE_EN } }, quotes: [q('乙方可以采取措施。')] }
      : { basis: 'clause', verified: true, value: { type: 'yesno', bool: false, text: '否', reason: '第十条' }, quotes: [q('不得解除。')] }
  }
  return { basis: 'clause', verified: true, value: { type: 'text', text: '须经乙方同意', reason: '第九条', check: fid === '11' ? { note: HOST_NOTE_EN } : undefined }, quotes: [q('须经乙方事先书面同意。')] }
}

// ------------------------------------------------------------------ 1
test('#1：推断出的“是”仍写“是”并带需核对标签；不修改就能确认，确认后导出答案“是”、状态“已确认”', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS, answer: inferred })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const td = p.cell('12', 'yn')
  assert.ok(td.classList.contains('c-check'))
  assert.equal(td.querySelector('.t').textContent, '是', '格子写“是”')
  assert.equal(td.querySelector('.tag.warn').textContent, '需核对')
  td.querySelector('button').click(); await tick()
  assert.equal(p.q('.side .ans .big').textContent, '是', '右侧栏大字是“是”')
  assert.equal(p.q('.side .ans .tag.warn').textContent, '需核对', '右侧栏带需核对标签')
  const zh = dict(p, 'zh-CN')
  let S = p.state()
  assert.equal(M.filterVal(S.T.rows[1], S.T.cols[1], ctxOf(S), zh), 'yes')
  assert.ok(p.q('.side-foot [data-act="confirm"]'), '有“确认”按钮')
  p.q('.side-foot [data-act="confirm"]').click(); await tick(20)
  S = p.state()
  const ci = M.cellInfo(S.T.rows[1], S.T.cols[1], ctxOf(S), zh)
  assert.equal(ci.cat, 'confirmed')
  assert.equal(ci.d.text, '是')
  assert.equal(p.cell('12', 'yn').querySelector('.t').textContent, '是')
  assert.equal(p.cell('12', 'yn').querySelector('.tag.warn'), null, '确认后不再标需核对')
  const r12 = M.exportRows(ctxOf(S), S.T.rows, zh, {}).main.find((r) => r[0] === '采购合同B.docx')
  assert.equal(r12[6], '是')
  assert.equal(r12[8], '已确认')
})

// ------------------------------------------------------------------ 2
test('#2：引文出现第 2 处、或由几段用“…”拼成时，在原文中打开发定位句（loc.quote）', async (t) => {
  const SENT = '未经乙方书面同意，甲方不得转让本合同项下的权利。'
  const JOINED = '第九条 甲方不得转让。…第十二条 违反第九条的，乙方可以解除合同。'
  const answer = (fid, col) => (col.type === 'yesno' ? inferred('13', col)
    : fid === '11' ? { basis: 'clause', verified: true, value: { type: 'text', text: '须经同意', reason: '9' }, quotes: [q(SENT, SENT.slice(0, 12), 2)] }
      : { basis: 'clause', verified: true, value: { type: 'text', text: '须经同意', reason: '9' }, quotes: [q(JOINED, '第十二条 违反第九条的，乙方可以解除合同。')] })
  const host = await seededHost({ files: FILES, cols: COLS, answer })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  p.q('.src-where .open').click(); await tick()
  assert.deepEqual(host.calls('ui.openFile')[0].params.locator, { type: 'docx', quote: SENT.slice(0, 12), occurrence: 2 })
  p.cell('12', 'coc').querySelector('button').click(); await tick()
  p.q('.src-where .open').click(); await tick()
  assert.equal(host.calls('ui.openFile')[1].params.locator.quote, '第十二条 违反第九条的，乙方可以解除合同。')
})

// ------------------------------------------------------------------ 3
const SCAN = [{ id: '14', path: '扫描件/扫描合同.pdf' }]
async function rereadScan(failureDetail, language) {
  const host = await seededHost({ files: SCAN, cols: [COLS[0]], failures: { 14: 'no_text_layer' }, failureDetails: { 14: failureDetail } })
  await runAll(host, [COLS[0]], SCAN)
  const p = await openPanel(host, { language })
  p.q('tr[data-row="14"] td.rowmsg').click(); await tick()
  p.q('.side-foot [data-rowact="retry"]').click()
  await p.until(() => host.calls('extract.start').length === 2)
  await p.until(() => !M.isActiveRun(p.state().run) && p.state().toast && p.state().toast.text.includes('扫描合同.pdf'))
  return p
}

test('#3：宿主只有 OCR 没开那一句按运行语言写；别的原因（识别失败等）按失败类用插件的词条，繁体界面不出简体', async (t) => {
  const a = await rereadScan('扫描件识别失败', 'zh-TW')
  t.after(() => a.close())
  const tw = dict(a, 'zh-TW')
  assert.equal(a.state().toast.text, tw('panel.toast.rereadStill', { f: '扫描合同.pdf', why: tw('panel.file.no_text_layer') }))
  const b = await rereadScan('scanned file could not be recognised', 'en-US')
  t.after(() => b.close())
  const en = dict(b, 'en-US')
  assert.equal(b.state().toast.text, en('panel.toast.rereadStill', { f: '扫描合同.pdf', why: en('panel.file.no_text_layer') }))
  // OCR 没开、运行语言与界面一致：仍写宿主这句（写明去设置里哪里改）
  const OFF_TW = '掃描件沒有文字層；「掃描件識別」沒有設為允許雲端識別，所以沒有讀。'
  const c = await rereadScan(OFF_TW, 'zh-TW')
  t.after(() => c.close())
  assert.equal(c.state().toast.text, tw('panel.toast.rereadStill', { f: '扫描合同.pdf', why: OFF_TW.replace(/。$/, '') }))
})

// ------------------------------------------------------------------ 4
test('#4：value.check 的说法按界面语言显示（宿主只写中文或英文）：格子悬停、右侧栏、导出理由', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS, answer: inferred })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host, { language: 'zh-TW' })
  t.after(() => p.close())
  const tw = dict(p, 'zh-TW')
  const NOTE = tw('panel.side.checkNote')
  assert.ok(NOTE && NOTE !== HOST_NOTE_EN)
  assert.equal(p.cell('11', 'coc').querySelector('.tag.warn').title, NOTE)
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  assert.equal(p.q('.side .ans-check').textContent, NOTE)
  const S = p.state()
  const r11 = M.exportRows(ctxOf(S), S.T.rows, tw, {}).main.find((r) => r[0] === '采购合同A.docx')
  assert.equal(r11[4], '第九条\n' + NOTE)
  assert.doesNotMatch(JSON.stringify(M.exportRows(ctxOf(S), S.T.rows, tw, {}).main), /does not state/)
})

// ------------------------------------------------------------------ 5
test('#5：宿主 tableCost 只加同币种；插件账上有别的币种的运行时不叫全表合计', () => {
  const run = { id: 'r2', tableCost: { cents: 30, currency: 'USD', runs: 2, settled: true } }
  const same = M.tableCost(new Map([['r1', { cents: 10, currency: 'USD', settled: true }]]), run)
  assert.equal(same.whole, true)
  assert.equal(same.skipped, 0)
  const mixed = M.tableCost(new Map([['r0', { cents: 70, currency: 'CNY', settled: true }], ['r1', { cents: 10, currency: 'USD', settled: true }]]), run)
  assert.equal(mixed.whole, false)
  assert.equal(mixed.skipped, 1)
  assert.equal(mixed.cents, 30)
})

// ------------------------------------------------------------------ X
test('X：每个语种每个模板的补充说明都不超过宿主的 1,000 字上限（ExtractionColumn.MAX_GUIDANCE）', () => {
  const dir = new URL('../l10n/', import.meta.url)
  const over = []
  readdirSync(dir).filter((n) => n.endsWith('.json')).forEach((n) => {
    const d = JSON.parse(readFileSync(new URL(n, dir), 'utf8'))
    TPL.TEMPLATES.forEach((tpl) => TPL.columnsOf(tpl.id, (k) => d[k]).forEach((c) => {
      if (!('guidance' in c)) return
      assert.equal(typeof c.guidance, 'string', n + ' ' + tpl.id + '.' + c.id)
      if (c.guidance.trim().length > M.LIMITS.guidance) over.push(n + ' ' + tpl.id + '.' + c.id + ' ' + c.guidance.trim().length)
    }))
  })
  assert.equal(M.LIMITS.guidance, 1000)
  assert.deepEqual(over, [])
})
