// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// PR #2408（0.2.1）独立复核的问题：导出取上下文吃光每分钟文档调用额度、PDF 换行粘连英文单词、最后一列的表尾空白被收掉、
// 取消的运行把单价算高、花费账写失败就再也不记、行首日期 / 金额被当成条款号、运行外的空格子显示排队、全表合计不全却叫合计。
import test from 'node:test'
import assert from 'node:assert/strict'
import { M, openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'
import { bridgeError } from './lib/fake-host.mjs'

/** 宿主的频控（PLUGIN_SPEC §8.4）：docs.* 与 extract.passage 合用每（插件，用户）每分钟 300 次。测试在一分钟内跑完，计数即窗口 */
function withQuota(host, limit) {
  const orig = host.call
  let used = 0
  host.call = async (m, p) => {
    if (/^docs\./.test(m) || m === 'extract.passage') {
      if (used >= limit) throw bridgeError('quota_exceeded', 'Too many document calls per minute')
      used++
    }
    return orig(m, p)
  }
  return { set: (n) => { used = n }, get: () => used }
}

const BIG_COLS = Array.from({ length: 7 }, (_, i) => ({ id: 'q' + i, title: 'Q' + i, prompt: 'Question ' + i + '?', type: 'text' }))
const BIG_FILES = Array.from({ length: 75 }, (_, i) => ({ id: String(100 + i), path: 'dataroom/contract-' + i + '.docx' }))
const bigQuote = (fid, col) => 'Quote ' + fid + ' ' + col
const bigText = (fid) => BIG_COLS.map((c) => '\n' + (BIG_COLS.indexOf(c) + 1) + '.1 ' + bigQuote(fid, c.id) + ' and more words.').join('')
const bigAnswer = (fid, col) => ({ basis: 'clause', verified: true, value: { type: 'text', text: 'A ' + fid + col.id, reason: 'r' }, quotes: [{ text: bigQuote(fid, col.id), locator: { type: 'docx', quote: bigQuote(fid, col.id), occurrence: 1 }, window: 1 }] })

async function bigTable() {
  const host = await seededHost({ files: BIG_FILES, cols: BIG_COLS, answer: bigAnswer, text: bigText })
  await runAll(host, BIG_COLS, BIG_FILES)
  return host
}
async function exportXlsx(p, host, n) {
  p.q('[data-act="export"]').click(); await tick()
  p.q('[data-m="ex"][data-f="xlsx"]').click()
  await p.until(() => host.calls('files.download').length === n, 10000)
}

test('#1：大表导出取上下文不吃光每分钟额度，之后的确认照常写进去；告诉用户位置填了几处', async (t) => {
  const host = await bigTable()
  const p = await openPanel(host)
  t.after(() => p.close())
  const quota = withQuota(host, 300)
  await exportXlsx(p, host, 1)
  const fetched = host.calls('extract.passage').length
  assert.ok(fetched <= 150, '一次导出最多取 150 处上下文，给律师的写入留出一半以上的额度：' + fetched)
  assert.match(p.q('#toast').textContent, new RegExp('已查 ' + fetched + ' / 525 处引文的条款位置'))
  // 确认一格：写得进去
  p.cell('100', 'q0').querySelector('button').click(); await tick()
  p.q('[data-act="confirm"]').click()
  await p.until(() => host.docs.get(host.tableId).entries.has('rv:100:q0'))
  assert.ok(quota.get() < 300)
})

test('#1：额度用完的那几处不记成“取不到”，过一会儿再导出会补上', async (t) => {
  const host = await bigTable()
  const p = await openPanel(host)
  t.after(() => p.close())
  const quota = withQuota(host, 300)
  quota.set(280) // 别处已经用掉 280 次
  await exportXlsx(p, host, 1)
  const S = p.state()
  const errs = [...S.passages.values()].filter((x) => x.state === 'err').length
  assert.equal(errs, 0, '额度错误不缓存成 err')
  const ok1 = [...S.passages.values()].filter((x) => x.state === 'ok').length
  assert.equal(ok1, 20)
  assert.match(p.q('#toast').textContent, /已查 20 \/ 525 处引文的条款位置/)
  quota.set(0) // 一分钟过去
  await exportXlsx(p, host, 2)
  const ok2 = [...p.state().passages.values()].filter((x) => x.state === 'ok').length
  assert.ok(ok2 > ok1, '第二次导出补上了：' + ok1 + ' → ' + ok2)
})

test('#2：PDF 硬换行只在两边都是中日文时直接接上，英文句末、引号、括号之后补一个空格', () => {
  assert.equal(M.joinBreaks('payment is said.\nThe Buyer'), 'payment is said. The Buyer')
  assert.equal(M.joinBreaks('(the "Buyer")\nshall pay'), '(the "Buyer") shall pay')
  assert.equal(M.joinBreaks('total of\n$5,000'), 'total of $5,000')
  assert.equal(M.joinBreaks('未经乙方书面同意\n，甲方不得转让。'), '未经乙方书面同意，甲方不得转让。')
  assert.equal(M.joinBreaks('甲方\n乙方'), '甲方乙方')
  assert.equal(M.joinBreaks('words\nwords'), 'words words')
})

test('#3：最后一列露出后（表尾补了空白）在同一列上下移动、Enter、空格不收掉空白', () => {
  // 列同 film r1 #9：最后一列（排他 1260–1480）露出后 pos = 800，表本身只能滚到 780
  const o = { pos: 800, fileW: 240, view: 700, starts: [240, 460, 680, 820, 1040, 1260], ends: [460, 680, 820, 1040, 1260, 1480], index: 5, max: 780 }
  assert.deepEqual(M.scrollForColumn(o), { pos: 800, over: 20 })
  assert.deepEqual(M.scrollForColumn(Object.assign({}, o, { index: 4 })), { pos: 800, over: 20 }, '前一列也整列可见：不动，空白留着')
  assert.deepEqual(M.scrollForColumn(Object.assign({}, o, { pos: 440, index: 3 })), { pos: 440, over: 0 })
})

test('#3（面板）：最后一列露出后按下方向键，滚动位置和表尾空白都不变', async (t) => {
  const FILES = [{ id: '11', path: 'a/A.docx' }, { id: '12', path: 'a/B.docx' }]
  const COLS = [
    { id: 'coc', title: 'C1', prompt: 'p1', type: 'text' }, { id: 'asg', title: 'C2', prompt: 'p2', type: 'text' },
    { id: 'term', title: 'C3', prompt: 'p3', type: 'date' }, { id: 'law', title: 'C4', prompt: 'p4', type: 'text' },
    { id: 'forum', title: 'C5', prompt: 'p5', type: 'text' }, { id: 'excl', title: 'C6', prompt: 'p6', type: 'text' }
  ]
  const host = await seededHost({ files: FILES, cols: COLS })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const wrap = p.q('.grid-wrap')
  let left = 0
  Object.defineProperty(wrap, 'clientWidth', { configurable: true, get: () => 700 })
  Object.defineProperty(wrap, 'scrollLeft', { configurable: true, get: () => left, set: (v) => { left = v } })
  p.cell('11', 'excl').querySelector('button').click(); await tick()
  assert.equal(left, 800)
  assert.ok(p.q('.grid-wrap > .g-pad'))
  p.key('ArrowDown'); await tick()
  assert.equal(p.state().sel.row, '12')
  assert.ok(p.q('.grid-wrap > .g-pad'), '空白还在，否则浏览器把 scrollLeft 拉回 780，最后一列又露半截')
  assert.equal(left, 800)
})

test('#4：取消的运行按已发出的调用折算单价，不用整次估算除以已发调用数', async (t) => {
  const FILES = Array.from({ length: 20 }, (_, i) => ({ id: String(200 + i), path: 'f/' + i + '.docx' }))
  const COLS = [{ id: 'a', title: 'A', prompt: 'pa', type: 'text' }]
  // 只有老宿主（没有 extract.estimate）才用记下的单价预估（dev-board#2837）
  const host = await seededHost({ files: FILES, cols: COLS, unknown: ['extract.estimate'] })
  host.opts.autoStep = false
  const { runId } = await host.call('extract.start', { tableId: host.tableId, files: FILES.map((f) => f.id), columns: COLS.map(M.columnSpec), language: 'zh-CN' })
  host.step(); host.step() // 3 份读完 = 3 次调用，估算 20 次
  await host.call('extract.cancel', { runId })
  assert.equal(host.runs.get(runId).calls, 3)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="tables"]').click(); await tick()
  p.q('[data-m="newTable"]').click(); await tick()
  const all = p.q('input[data-sall]'); all.checked = true; all.dispatchEvent(new p.w.Event('change', { bubbles: true })); await tick()
  await p.until(() => /US\$/.test(p.q('.setup-foot .est').textContent), 2000)
  const est = p.q('.setup-foot .est').textContent
  const m = /约 (\d+) 次 AI 调用，约 US\$([\d.]+)/.exec(est)
  assert.ok(m, est)
  const perCall = Number(m[2]) * 100 / Number(m[1])
  assert.ok(Math.abs(perCall - host.opts.centsPerCall) < 0.01, '每次调用约 ' + host.opts.centsPerCall + ' 分，不是 ' + perCall + '：' + est)
})

test('#5：花费账写入遇到额度 / 网络错误不当成只读，下次运行一并补记', async (t) => {
  const FILES = [{ id: '11', path: 'a/A.docx' }, { id: '12', path: 'a/B.docx' }]
  const COLS = [{ id: 'a', title: 'A', prompt: 'pa', type: 'text' }, { id: 'b', title: 'B', prompt: 'pb', type: 'text' }]
  const host = await seededHost({ files: FILES, cols: COLS })
  await runAll(host, [COLS[0]], FILES)
  const orig = host.call
  let failed = 0
  host.call = async (m, prm) => {
    if (m === 'docs.patch' && prm.set && prm.set['run:run1'] && !failed) { failed++; throw bridgeError('quota_exceeded', 'Too many document calls per minute') }
    return orig(m, prm)
  }
  const p = await openPanel(host)
  t.after(() => p.close())
  await p.until(() => failed === 1)
  await tick(20)
  assert.equal(p.state().T.ledgerReadOnly, undefined, '额度错误不是只读')
  p.q('[data-colmenu="b"]').click(); await tick()
  p.q('[data-m="rerunCol"]').click()
  await p.until(() => host.calls('extract.start').length === 2 && !M.isActiveRun(p.state().run))
  const entries = host.docs.get(host.tableId).entries
  await p.until(() => entries.has('run:run2'))
  assert.ok(entries.has('run:run1'), '上次没写进去的那次运行一并补记')
})

test('#6：条款号只认换行后的 5.1 这类小数编号或“5.”加全大写标题；行首的日期、天数、金额不算', () => {
  assert.equal(M.clauseLabel({ before: '30 Business Days after the Closing, the ', match: 'Seller' }), '')
  assert.equal(M.clauseLabel({ before: 'signed on\n12 March 2021 between the ', match: 'Parties' }), '')
  assert.equal(M.clauseLabel({ before: 'x\n5 Million Shares are ', match: 'issued' }), '')
  assert.deepEqual(M.clauseLabel({ before: 'x\n5.1 Neither Party may ', match: 'assign' }), { clause: '5.1' })
  assert.deepEqual(M.clauseLabel({ before: '4. TERM\nThree years.\n5. ASSIGNMENT\nThe ', match: 'Buyer' }), { clause: '5' })
  assert.deepEqual(M.clauseLabel({ before: 'x\n12.3.4 The ', match: 'Buyer' }), { clause: '12.3.4' })
  assert.equal(M.clauseLabel({ before: '5.1 Neither Party may ', match: 'assign' }), '', '窗口开头不知道是不是行首')
})

test('#6（面板）：右侧栏与导出取上下文用同一个前文长度，位置不随谁先取而变', async (t) => {
  const FILES = [{ id: '11', path: 'a/A.docx' }]
  const COLS = [{ id: 'a', title: 'A', prompt: 'pa', type: 'text' }]
  const host = await seededHost({ files: FILES, cols: COLS, text: () => '1.2 Foo bar.\nbaz quux qux quote 11 tail' })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('11', 'a').querySelector('button').click(); await tick()
  await p.until(() => host.calls('extract.passage').length === 1)
  const side = host.calls('extract.passage')[0].params.before
  p.state().passages.clear()
  await exportXlsx(p, host, 1)
  const exp = host.calls('extract.passage').slice(1).map((c) => c.params.before)
  assert.ok(exp.length >= 1)
  exp.forEach((b) => assert.equal(b, side))
})

test('S2：运行中只跑一列时，同一行里从没运行过的另一列不显示排队（宿主开跑就给范围内的格子建 pending）', () => {
  const cols = [{ id: 'a', title: 'A', prompt: 'pa', type: 'text' }, { id: 'b', title: 'B', prompt: 'pb', type: 'text' }, { id: 'c', title: 'C', prompt: 'pc', type: 'text' }]
  const rows = [{ fileId: '1', order: 0 }]
  const doneA = { fileId: '1', columnId: 'a', status: 'done', basis: 'clause', verified: true, value: { type: 'text', text: 'v' }, quotes: [], promptHash: M.promptHash(cols[0]) }
  const pendB = { fileId: '1', columnId: 'b', status: 'pending', basis: null, value: { type: 'text' }, quotes: [] }
  const ctx = {
    rows, cols, cells: new Map([['1:a', doneA], ['1:b', pendB]]), rv: new Map(),
    files: new Map([['1', { id: '1', path: 'a/1.docx', name: '1.docx' }]]), runFiles: new Map([['1', { status: 'queued' }]]), run: { status: 'running' }
  }
  const t = (k) => k
  assert.equal(M.cellInfo(rows[0], cols[1], ctx, t).kind, 'queued')
  assert.equal(M.cellInfo(rows[0], cols[2], ctx, t).kind, 'notRun', '不在这次运行里的格子是未运行，不是排队')
})

test('S1（老宿主，没有 run.tableCost）：表里有没记进花费账的运行时，不把记下的几次叫“全表合计”', async (t) => {
  const FILES = [{ id: '11', path: 'a/A.docx' }]
  const COLS = [{ id: 'a', title: 'A', prompt: 'pa', type: 'text' }, { id: 'b', title: 'B', prompt: 'pb', type: 'text' }, { id: 'c', title: 'C', prompt: 'pc', type: 'text' }]
  const host = await seededHost({ files: FILES, cols: COLS, tableCost: false })
  await runAll(host, [COLS[0]], FILES)
  let p = await openPanel(host)
  await p.until(() => host.docs.get(host.tableId).entries.has('run:run1'))
  p.close()
  await runAll(host, [COLS[1]], FILES) // 面板关着时跑完：没记进账
  await runAll(host, [COLS[2]], FILES)
  p = await openPanel(host)
  t.after(() => p.close())
  await p.until(() => host.docs.get(host.tableId).entries.has('run:run3'))
  const line = p.q('.tr-run').textContent
  assert.doesNotMatch(line, /全表合计/, line)
  assert.match(line, /已记下的 2 次运行合计约/)
})
