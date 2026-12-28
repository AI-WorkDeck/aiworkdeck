// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// PR #2414 复核（film round 2 之后）：宿主 files.changed 不重算筛选、不关修改框（#1）；老宿主「打开 OCR 设置」点过一次就不再出现（#2）；
// PDF 原文段落不把标题接进正文、不漏到下一条（#3）；预估出错只在参数 / 权限错时记成没有（#4）；收起「加一列」后焦点回到按钮（#5）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { M, openPanel, seededHost, runAll, tick, wait } from './lib/panel-env.mjs'

const FILES = [
  { id: '21', path: '05-重大合同/采购/采购合同A.docx' },
  { id: '22', path: '05-重大合同/采购/采购合同B.docx' },
  { id: '23', path: '05-重大合同/销售/销售合同C.docx' },
  { id: '25', path: '05-重大合同/扫描件/扫描合同.pdf' }
]
const COLS = [
  { id: 'asg', title: '转让限制', prompt: '能否转让？', type: 'text' },
  { id: 'excl', title: '排他 / 独家', prompt: '有没有排他义务？', type: 'text' }
]
const q = (text) => ({ text, locator: { type: 'docx', quote: text, occurrence: 1 }, window: 1 })
function answer(fid, col) {
  if (col.id === 'asg' && (fid === '21' || fid === '22')) return { basis: 'clause', verified: true, value: { type: 'text', text: '须经同意', reason: '第五条', check: { note: 'n' } }, quotes: [q('未经乙方书面同意，甲方不得转让本合同。')] }
  return { basis: 'silent', verified: true, value: { type: col.type, text: '未约定', reason: '全文已读' }, quotes: [] }
}
const TEXT = { 21: '第五条 转让\n未经乙方书面同意，甲方不得转让本合同。', 22: '第五条 转让\n未经乙方书面同意，甲方不得转让本合同。' }
const base = (extra) => Object.assign({ files: FILES, cols: COLS, answer, text: (f) => TEXT[f] || '', failures: { 25: 'no_text_layer' } }, extra || {})
const rowIds = (p) => p.qa('tr[data-row]').map((tr) => tr.dataset.row)

// ---------------------------------------------------------------- #1
test('#1：筛选「需核对」时宿主发 files.changed（窗口回到前台 / 刷新文件），改过的行不消失，开着的修改框不关、草稿还在', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.ok(host.listeners.get('files.changed') && host.listeners.get('files.changed').size, '面板订阅了 files.changed')
  p.q('[data-chip="c:check"]').click(); await tick()
  assert.deepEqual(rowIds(p), ['21', '22'])
  p.cell('21', 'asg').querySelector('button').click(); await tick()
  p.q('[data-act="edit"]').click(); await tick()
  p.q('#ed-v').value = '须经乙方事先书面同意'
  p.q('[data-act="saveEdit"]').click(); await tick(30)
  assert.equal(p.state().T.rv.get('21:asg').state, 'edited')
  // 再次打开修改，写了一半去了 WPS，回来时宿主发 files.changed
  p.q('[data-act="edit"]').click(); await tick()
  const box = p.q('#ed-v')
  box.value = '写到一半'; box.dispatchEvent(new p.w.Event('input', { bubbles: true }))
  host.emit('files.changed', {}); await tick(40)
  assert.deepEqual(rowIds(p), ['21', '22'], '改过的行不消失')
  assert.equal(p.state().editing, true, '修改框还开着')
  assert.equal(p.q('#ed-v').value, '写到一半', '草稿还在')
  assert.deepEqual({ ...p.state().sel }, { row: '21', col: 'asg' })
  assert.match(p.q('.tr-count .drift').textContent, /有 1 行有变化/)
})

test('#1：没有筛选时 files.changed 照常按当前数据重画', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.deepEqual(rowIds(p), ['21', '22', '23', '25'])
  host.emit('files.changed', {}); await tick(40)
  assert.deepEqual(rowIds(p), ['21', '22', '23', '25'])
})

// ---------------------------------------------------------------- #2
test('#2：老宿主点一次「打开 OCR 设置」回 unknown_method 后记下来，重开面板也不再出现这个按钮', async (t) => {
  const host = await seededHost(base({ unknown: ['ui.openSettings'] }))
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  p.q('tr[data-row="25"] [data-act="openOcr"]').click(); await tick(20)
  assert.equal(p.q('[data-act="openOcr"]'), null, '这次收起')
  p.close()
  const p2 = await openPanel(host)
  t.after(() => p2.close())
  assert.equal(p2.q('[data-act="openOcr"]'), null, '重开面板：表格行里没有')
  p2.q('tr[data-row="25"] td.rowmsg').click(); await tick()
  assert.ok(p2.q('.side'), '右侧栏开着')
  assert.equal(p2.q('.side [data-act="openOcr"]'), null, '重开面板：右侧栏也没有')
  assert.match(p2.q('tr[data-row="25"] td.rowmsg').textContent, /在设置里开启扫描件识别（OCR）后可以重读/, '说明还在')
  assert.equal(host.calls('ui.openSettings').length, 1, '只问过一次')
})

test('#2：宿主的 capabilities 变了（升级过）就重新给按钮', async (t) => {
  const host = await seededHost(base({ unknown: ['ui.openSettings'] }))
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  p.q('tr[data-row="25"] [data-act="openOcr"]').click(); await tick(20)
  p.close()
  host.opts.unknown = []
  const saved = host.opts.kv.noOpenSettings
  assert.ok(saved, '记在插件 KV 里')
  host.opts.kv.noOpenSettings = Object.assign({}, saved, { caps: JSON.stringify(['view.openProjectId', 'ui.openSettings']) })
  const p2 = await openPanel(host)
  t.after(() => p2.close())
  assert.ok(p2.q('tr[data-row="25"] [data-act="openOcr"]'), '换了宿主能力：按钮回来')
})

// ---------------------------------------------------------------- #3
test('#3：PDF 原文段落：标题留在自己那一行（不接进正文），后文不漏进下一条，引文的句子仍接到句末', () => {
  const quote = '甲方逾期付款的，应按日万分之三支付违约金，但违约金总额不超'
  const c = M.passageParts({ before: '前一条的最后一句话。\n第七条 违约责任\n', match: quote, after: '\n过逾期金额的百分之十。乙方逾期交货的，\n应按日支付违约金。\n第八条 其他\n本合同一式两份。' }, true)
  const all = c.before + c.match + c.after
  assert.ok(!/违约责任甲方/.test(all), '标题不接进正文：' + all)
  assert.ok(!/前一条/.test(all), '不带上一条')
  assert.equal(c.match, quote)
  assert.equal(c.after, '过逾期金额的百分之十。', '接到引文的句末为止')
  assert.ok(!/第八条|乙方逾期/.test(all), '不漏到下一句 / 下一条')
  assert.equal(c.cutAfter, true, '同一行后面还有字：省略号')

  // 引文前面的半句跨了硬换行：接上，不接标题
  const d = M.passageParts({ before: '第五条 付款\n甲方应当在收到乙方开具的\n发票后', match: '十日内付清', after: '全部价款。\n第六条 其他' }, true)
  assert.equal(d.before, '甲方应当在收到乙方开具的发票后')
  assert.equal(d.after, '全部价款。')
  assert.equal(d.cutBefore, false)
  assert.equal(d.cutAfter, false, '行末正好句末：不加省略号')

  // 英文：编号段落标题行不接进正文；正文里的“10.1 …”那一行是正文，接上
  const e = M.passageParts({ before: 'end of clause nine.\n10. ASSIGNMENT\n10.1 Neither Party may\n', match: 'assign this Agreement', after: ' without\nconsent. Any attempt\n11. NOTICES\nAll notices shall be in writing.' }, true)
  assert.equal(e.before, '10.1 Neither Party may ')
  assert.equal(e.after, ' without consent.')
  assert.ok(!/ASSIGNMENT|NOTICES|nine/.test(e.before + e.match + e.after))

  // 引文已到句末：后文不跨行去拼下一段
  const f = M.passageParts({ before: '第九条 保密\n', match: '双方应对本合同内容保密。', after: '\n第十条 争议解决\n提交仲裁。' }, true)
  assert.equal(f.after, '')
  assert.ok(!/第十条/.test(f.before + f.match + f.after))

  // 引文停在半句、下一行就是新条款：不拼进下一条
  const g = M.passageParts({ before: '', match: '违约金总额不超过', after: '\n第八条 其他\n本合同一式两份。' }, true)
  assert.ok(!/第八条/.test(g.after), g.after)
})

// ---------------------------------------------------------------- #4
test('#4：预估临时出错（超时等）不记成「没有」，同一选择下次再问；参数错才记下不再问', async (t) => {
  const host = await seededHost(base({ cols: undefined }))
  const orig = host.call
  let fail = 'timeout'
  host.call = (m, params) => {
    if (m === 'extract.estimate' && fail) { host.log.push({ method: m, params }); return Promise.reject(Object.assign(new Error(fail), { code: fail })) }
    return orig(m, params)
  }
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('input[data-sall]').click(); await tick()
  await wait(400); await tick()
  assert.equal(host.calls('extract.estimate').length, 1)
  assert.match(p.q('.setup-foot .est').textContent, /开始后显示预计花费/)
  fail = null
  // 同一选择再画一次（取消全选又全选）：再问一次，这次写钱
  p.q('input[data-sall]').click(); await tick(); p.q('input[data-sall]').click(); await tick()
  await p.until(() => /US\$/.test(p.q('.setup-foot .est').textContent), 2000)
  assert.ok(host.calls('extract.estimate').length >= 2, '超时之后同一选择又问了')

  // invalid_params：记下这组选择，不再问
  const h2 = await seededHost(base({ cols: undefined }))
  const o2 = h2.call
  h2.call = (m, params) => (m === 'extract.estimate' ? (h2.log.push({ method: m, params }), Promise.reject(Object.assign(new Error('x'), { code: 'invalid_params' }))) : o2(m, params))
  const p2 = await openPanel(h2)
  t.after(() => p2.close())
  p2.q('input[data-sall]').click(); await tick()
  await wait(400); await tick()
  p2.q('input[data-sall]').click(); await tick(); p2.q('input[data-sall]').click(); await tick()
  await wait(400); await tick()
  assert.equal(h2.calls('extract.estimate').length, 1, 'invalid_params 的同一选择不再问')
})

// ---------------------------------------------------------------- #5
test('#5：收起「加一列」（取消或 Esc）后焦点回到「加一列」按钮，不掉到 body', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="questions"]').click(); await tick()
  p.q('[data-act="addColOpen"]').click(); await tick()
  assert.equal(p.doc.activeElement, p.q('#nc-name'))
  p.q('[data-act="addColClose"]').click(); await tick()
  assert.equal(p.q('#nc-name'), null)
  assert.equal(p.doc.activeElement, p.q('[data-act="addColOpen"]'), '取消后焦点在「加一列」')
  p.q('[data-act="addColOpen"]').click(); await tick()
  assert.equal(p.doc.activeElement, p.q('#nc-name'))
  p.key('Escape'); await tick()
  assert.equal(p.q('#nc-name'), null)
  assert.equal(p.doc.activeElement, p.q('[data-act="addColOpen"]'), 'Esc 后焦点在「加一列」')
})

// ---------------------------------------------------------------- dev-board#2837
test('#2837：宿主不知道价格（cents 为 null）时运行前明说无法估算，不用上次的单价凑数，也不说「开始后显示」', async (t) => {
  const host = await seededHost(base({ cols: undefined }))
  const orig = host.call
  host.call = (m, params) => (m === 'extract.estimate'
    ? Promise.resolve({ calls: 5, windows: 5, cents: null, currency: 'CNY', channel: 'platform', needsConfirmation: false })
    : m === 'storage.get' && params && params.key === 'rate' ? Promise.resolve({ value: { centsPerCall: 0.2, currency: 'CNY' } }) : orig(m, params))
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('input[data-sall]').click(); await tick()
  await p.until(() => /暂时无法估算花费/.test(p.q('.setup-foot .est').textContent), 2000)
  const text = p.q('.setup-foot .est').textContent
  assert.match(text, /约 5 次 AI 调用/)
  assert.doesNotMatch(text, /¥|￥|CNY|开始后显示/)
})

test('#2837：等确认时宿主给不出预计花费，状态行写无法估算，不留空', async (t) => {
  const host = await seededHost(base({ confirmAbove: 2 }))
  const orig = host.call
  host.call = async (m, params) => {
    const r = await orig(m, params)
    if (r && r.run) {
      if (r.run.estimate) r.run.estimate.cents = null
      if (r.run.cost) r.run.cost.estimateCents = null
    }
    return r
  }
  host.opts.onConfirm = async () => { throw new Error('offline') }
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="runPending"]').click()
  await p.until(() => p.state().run && p.state().run.status === 'awaiting_confirmation' && /暂时无法估算花费/.test(p.doc.body.textContent), 3000)
})

test('#2837 复核 2：有一次运行花费未知时不写全表合计（宿主 unknownRuns），本次自己已知的金额照写', async (t) => {
  const host = await seededHost(base())
  host.opts.unknownPrice = ['run1']
  await runAll(host, [COLS[0]], FILES)
  await runAll(host, [COLS[1]], FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const st = (await host.call('extract.status', { tableId: host.tableId })).run
  assert.deepEqual([st.tableCost.cents, st.tableCost.unknownRuns, st.tableCost.runs], [null, 1, 2])
  const line = p.q('.tr-run').textContent
  assert.match(line, /本次约 US\$[\d.]+ · 暂时无法估算花费/)
  assert.doesNotMatch(line, /合计/)
})

test('#2837 复核 2：老宿主用插件自己的账时，花费未知的运行也不当 0（当前这次、之后已知的一次都不写合计）', async (t) => {
  const ledger = new Map([['r1', { cents: 10, currency: 'CNY', settled: true }], ['r2', { cents: 20, currency: 'CNY', settled: true }]])
  const unknownRun = { id: 'r3', counts: { calls: 4 }, estimate: { calls: 4, cents: null, currency: 'CNY' }, cost: { estimateCents: null, settledCents: null, settled: false, currency: 'CNY' } }
  const tot = M.tableCost(ledger, unknownRun)
  assert.deepEqual([tot.cents, tot.unknown, tot.runs], [null, 1, 3])
  const none = M.tableCost(ledger, Object.assign({}, unknownRun, { counts: { calls: 0 } }))
  assert.deepEqual([none.cents, none.unknown, none.runs], [30, 0, 2], '没有调用的运行不算未知')

  const host = await seededHost(base({ tableCost: false }))
  host.opts.unknownPrice = ['run1']
  await runAll(host, COLS, FILES)
  let p = await openPanel(host)
  t.after(() => p.close())
  await p.until(() => host.docs.get(host.tableId).entries.has('run:run1'), 2000)
  assert.match(p.q('.tr-run').textContent, /暂时无法估算花费/)
  p.close()
  await runAll(host, COLS, FILES) // 重读全部：格子上只剩这次的运行
  p = await openPanel(host)
  await p.until(() => host.docs.get(host.tableId).entries.has('run:run2'), 2000)
  assert.match(p.q('.tr-run').textContent, /本次约 US\$[\d.]+ · 暂时无法估算花费/)
  assert.doesNotMatch(p.q('.tr-run').textContent, /合计/)
})

for (const [state, reply, want] of [
  ['进行中', () => new Promise(() => {}), /正在估算花费/],
  ['失败', () => Promise.reject(Object.assign(new Error('timeout'), { code: 'timeout' })), /开始后显示预计花费/],
  ['参数错', () => Promise.reject(Object.assign(new Error('x'), { code: 'invalid_params' })), /开始后显示预计花费/]
]) {
  test('#2837 复核 3：宿主有 extract.estimate，预估' + state + '时不显示上次记下的单价', async (t) => {
    const host = await seededHost(base({ cols: undefined, kv: { rate: { centsPerCall: 20, currency: 'CNY' } } }))
    const orig = host.call
    let asked = 0
    host.call = (m, params) => { if (m !== 'extract.estimate') return orig(m, params); asked++; return reply() }
    const p = await openPanel(host)
    t.after(() => p.close())
    p.q('input[data-sall]').click(); await tick()
    assert.doesNotMatch(p.q('.setup-foot .est').textContent, /¥|￥|CNY/)
    await p.until(() => asked === 1, 2000); await tick(20)
    const text = p.q('.setup-foot .est').textContent
    assert.doesNotMatch(text, /¥|￥|CNY/)
    assert.match(text, want)
  })
}

test('#2837 复核 4：价格未知时运行中和跑完后状态行都写无法估算；没有调用、中断的运行不写', async (t) => {
  const host = await seededHost(base())
  host.opts.unknownPrice = ['run1', 'run2']
  host.opts.autoStep = false
  await host.call('extract.start', { tableId: host.tableId, files: FILES.map((f) => f.id), columns: COLS.map((c) => M.columnSpec(c)), language: 'zh-CN' })
  let p = await openPanel(host)
  t.after(() => p.close())
  assert.match(p.q('.tr-run').textContent, /正在读.*暂时无法估算花费/)
  p.close()
  host.finishAll()
  p = await openPanel(host)
  assert.match(p.q('.tr-run').textContent, /暂时无法估算花费/, '跑完、还没结算')
  p.close()
  host.runs.get('run1').status = 'interrupted'
  p = await openPanel(host)
  assert.doesNotMatch(p.q('.tr-run').textContent, /无法估算/, '中断的运行不写')
  p.close()

  const scan = await seededHost(base())
  scan.opts.unknownPrice = ['run1']
  await runAll(scan, COLS, [FILES[3]]) // 读不了的扫描件：0 次调用
  assert.equal(scan.runs.get('run1').calls, 0)
  p = await openPanel(scan)
  assert.doesNotMatch(p.q('.tr-run').textContent, /无法估算/, '没有调用的运行不写')
})

const OWN_FEES = /模型费用由你自己的 AI 账户收取/
const MONEY = /US\$|¥|￥|CNY|无法估算|开始后显示/

test('#2863 走自己的 AI 账户：开跑前、运行中、跑完都写费用由自己的账户收，没有金额，也不写无法估算', async (t) => {
  const fresh = await seededHost(base({ cols: undefined, ai: { ready: true, channel: 'own' } }))
  let p = await openPanel(fresh)
  t.after(() => p.close())
  p.q('input[data-sall]').click(); await tick()
  await p.until(() => OWN_FEES.test(p.q('.setup-foot .est').textContent), 2000)
  assert.match(p.q('.setup-foot .est').textContent, /约 \d+ 次 AI 调用/)
  assert.doesNotMatch(p.q('.setup-foot .est').textContent, MONEY)
  p.close()

  const host = await seededHost(base({ ai: { ready: true, channel: 'own' } }))
  host.opts.autoStep = false
  await host.call('extract.start', { tableId: host.tableId, files: FILES.map((f) => f.id), columns: COLS.map((c) => M.columnSpec(c)), language: 'zh-CN' })
  p = await openPanel(host)
  assert.match(p.q('.tr-run').textContent, /正在读/)
  assert.match(p.q('.tr-run').textContent, OWN_FEES)
  assert.doesNotMatch(p.q('.tr-run').textContent, MONEY)
  p.close()
  host.finishAll()
  p = await openPanel(host)
  assert.match(p.q('.tr-run').textContent, OWN_FEES)
  assert.doesNotMatch(p.q('.tr-run').textContent, MONEY)
})

test('#2863 同一张表先用自己的账户、后用官方 AI：官方的金额照写，不叫全表合计；账户换回来，跑过的不变', async (t) => {
  const host = await seededHost(base({ ai: { ready: true, channel: 'own' } }))
  await runAll(host, [COLS[0]], FILES)
  host.opts.ai = { ready: true, channel: 'platform' }
  await runAll(host, [COLS[1]], FILES)
  await runAll(host, [COLS[1]], FILES)
  const st = (await host.call('extract.status', { tableId: host.tableId })).run
  assert.deepEqual([st.tableCost.runs, st.tableCost.ownRuns, st.tableCost.unknownRuns], [2, 1, 0])
  host.opts.ai = { ready: true, channel: 'own' }
  const p = await openPanel(host)
  t.after(() => p.close())
  const line = p.q('.tr-run').textContent
  assert.match(line, /US\$/)
  assert.doesNotMatch(line, /全表合计/)
  assert.doesNotMatch(line, OWN_FEES)
})
