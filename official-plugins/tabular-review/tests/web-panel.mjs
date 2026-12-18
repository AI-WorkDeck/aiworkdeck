// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 面板端到端（JSDOM + 假宿主，docs.* / extract.*）：首次设置、重开后续上运行、锁定格不被重跑、改问题标待重跑不清空、
// 没读到与未约定分开、筛选排序、导出带状态和出处、旧宿主提示升级、旧版数据迁移、未登录就地登录、中断后继续。
import test from 'node:test'
import assert from 'node:assert/strict'
import { M, TPL, openPanel, seededHost, runAll, makeHost, hostHash, tick, wait } from './lib/panel-env.mjs'
import { bridgeError } from './lib/fake-host.mjs'

const FILES = [
  { id: '11', path: '05-重大合同/采购/采购合同A.docx' },
  { id: '12', path: '05-重大合同/采购/采购合同B.pdf' },
  { id: '13', path: '05-重大合同/销售/销售合同C.docx' },
  { id: '14', path: '02-资质证照/排污许可证.pdf' },
  { id: '15', path: '05-重大合同/长合同D.docx' }
]
const COLS = [
  { id: 'coc', title: '控制权变更', prompt: '我方控制权变更时，对方能否解除合同？', type: 'yesno' },
  { id: 'term', title: '到期日', prompt: '合同在哪天到期？', type: 'date' },
  { id: 'law', title: '适用法律', prompt: '合同约定适用哪一法域的法律？', type: 'text' }
]
const TEXT = {
  11: '第九条 控制权变更\n乙方控股股东变更的，甲方有权解除本合同。第十二条 本合同适用中华人民共和国法律。本合同至2025年12月31日止。',
  12: '第三条 合同期限至2023年6月30日。',
  13: '第五条 本合同于2024年1月15日到期。第八条 本合同适用英国法。',
  15: '第一条 本合同至2026年1月1日到期。'
}
const q = (fid, text, page) => ({ text, locator: Object.assign({ type: fid === '12' ? 'pdf' : 'docx', quote: text, occurrence: 1 }, page ? { page } : {}), window: 1 })
function answer(fid, col) {
  if (col.id === 'coc') {
    if (fid === '11') return { basis: 'clause', verified: true, value: { type: 'yesno', bool: true, text: '是', reason: '控股股东变更，甲方可解除' }, quotes: [q(fid, '乙方控股股东变更的，甲方有权解除本合同。')] }
    if (fid === '12') return { basis: 'clause', verified: true, value: { type: 'yesno', bool: false, text: '否', reason: '前后说法不一' }, quotes: [], conflict: { kind: 'inconsistent', note: '前后不一致', quotes: [] } }
    return { basis: 'silent', verified: true, value: { type: 'yesno', reason: '全文已读，没有控制权条款' }, quotes: [] }
  }
  if (col.id === 'term') {
    const d = { 11: '2025-12-31', 12: '2023-06-30', 13: '2024-01-15', 15: '2026-01-01' }[fid]
    return { basis: 'clause', verified: true, value: { type: 'date', date: d, text: d, reason: '合同写明' }, quotes: [] }
  }
  if (fid === '11') return { basis: 'clause', verified: true, value: { type: 'text', text: '中华人民共和国法律', reason: '第十二条' }, quotes: [q(fid, '本合同适用中华人民共和国法律。')] }
  if (fid === '13') return { basis: 'clause', verified: true, value: { type: 'text', text: '<img src=x onerror="window.__pwned=1">英国法', reason: '第八条' }, quotes: [q(fid, '本合同适用英国法。')] }
  if (fid === '15') return { basis: 'silent', verified: true, value: { type: 'text' }, quotes: [] }
  return { basis: 'silent', verified: true, value: { type: 'text', reason: '全文已读，没有适用法律条款' }, quotes: [] }
}
const base = () => ({ files: FILES, cols: COLS, answer, text: (f) => TEXT[f] || '', failures: { 14: 'no_text_layer' }, partial: { 15: 0.62 } })

test('首次设置：选模板与文件、运行，表格按格填入，宿主收到原值列与语言', async (t) => {
  const host = makeHost({ files: FILES, answer, text: (f) => TEXT[f] || '', failures: { 14: 'no_text_layer' } })
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.ok(p.q('.setup'), '没有表时先出设置页')
  assert.equal(p.q('[data-tpl="ma"]').getAttribute('aria-pressed'), 'true', '默认选并购尽调模板')
  assert.equal(p.qa('.qlist .q').length, TPL.TEMPLATES[0].cols.length)
  assert.ok(p.q('[data-act="startRun"]').disabled, '没选文件不能运行')
  p.q('[data-tpl="loan"]').click(); await tick()
  assert.equal(p.qa('.qlist .q').length, 8)
  assert.match(p.q('.qlist').textContent, /借款本金/)
  const all = p.q('input[data-sall]'); all.checked = true; all.dispatchEvent(new p.w.Event('change', { bubbles: true })); await tick()
  assert.match(p.q('.setup-foot .est').textContent, /5 份 · 8 列 · 约 \d+ 次 AI 调用/)
  p.q('[data-act="startRun"]').click()
  await p.until(() => p.q('.grid-wrap') && host.calls('extract.start').length === 1)
  const start = host.calls('extract.start')[0].params
  assert.equal(start.language, 'zh-CN')
  assert.equal(start.files.length, 5)
  const principal = start.columns.find((c) => c.id === 'principal')
  assert.equal(principal.type, 'amount')
  assert.match(principal.guidance, /大写金额与小写金额不一致/, '模板的补充说明随列发给宿主')
  assert.equal(host.calls('docs.list').length >= 1, true)
  assert.equal([...host.docs.values()][0].name, '借款合同')
  await p.until(() => !M.isActiveRun(p.state().run))
  assert.match(p.q('.tr-run').textContent, /已完成/)
  assert.match(p.q('.tr-run').textContent, /花费约 (US)?\$/)
  assert.match(p.q('.tr-count').textContent, /5 份/)
  assert.match(p.q('.tr-count').textContent, /40 格/)
  assert.match(p.q('tr[data-row="14"] td.rowmsg').textContent, /扫描件，没有文字层/)
})

test('重开面板续上进行中的运行；中断后显示“已中断，还剩 N 份”并能继续', async (t) => {
  const host = await seededHost(base())
  host.opts.autoStep = false
  await host.call('extract.start', { tableId: host.tableId, files: FILES.map((f) => f.id), columns: COLS.map(M.columnSpec), language: 'zh-CN' })
  host.step()
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.equal(p.state().run.status, 'running', '打开时从 extract.status({tableId}) 接上')
  assert.match(p.q('.tr-run').textContent, /正在读 \d \/ 5 份/)
  assert.ok(p.q('[data-act="stop"]'), '运行中显示停止')
  assert.ok(p.q('.tr-prog'), '进度细线')
  assert.ok(p.qa('td.c-running, td.c-queued').length > 0, '排队与读取中的格子')
  host.interrupt()
  await p.until(() => p.state().run.status === 'interrupted')
  assert.match(p.q('.tr-run').textContent, /已中断，还剩 \d+ 份/)
  assert.ok(p.q('[data-act="resume"]'))
  host.opts.autoStep = true
  p.q('[data-act="resume"]').click()
  await p.until(() => host.calls('extract.resume').length === 1)
  await p.until(() => ['done', 'partial'].includes(p.state().run.status))
  assert.ok(p.cell('11', 'coc'))
})

test('确认与修改写进律师层；重跑一列时锁定格进 skip，答案不被覆盖', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  assert.equal(p.q('.side-head h3').textContent, '控制权变更')
  assert.equal(p.q('.ans .big').textContent, '是')
  p.q('[data-act="confirm"]').click()
  await p.until(() => host.calls('docs.patch').some((c) => c.params.set && c.params.set['rv:11:coc']))
  const patch = host.calls('docs.patch').find((c) => c.params.set && c.params.set['rv:11:coc']).params
  assert.equal(patch.set['rv:11:coc'].state, 'confirmed')
  assert.deepEqual(patch.ifVersions, { 'rv:11:coc': 0 }, '新写入要求条目还不存在')
  assert.ok(p.cell('11', 'coc').querySelector('.mk.ok'), '已确认的格子带对勾')
  // 确认后下移到下一份；修改 13 的适用法律
  p.cell('13', 'law').querySelector('button').click(); await tick()
  p.key('e'); await tick()
  p.q('#ed-v').value = '英格兰及威尔士法律'
  p.q('#ed-note').value = '以补充协议为准'
  p.key('Enter', { metaKey: true }); await tick(20)
  assert.match(p.cell('13', 'law').textContent, /英格兰及威尔士法律/)
  assert.ok(p.cell('13', 'law').querySelector('.mk.ed'))
  assert.match(p.q('.ans-edit-was').textContent, /AI 原答案：/)
  // 重跑这一列：锁定格放进 skip
  p.q('[data-colmenu="law"]').click(); await tick()
  p.q('[data-m="rerunCol"]').click()
  await p.until(() => host.calls('extract.start').length === 2)
  const start = host.calls('extract.start')[1].params
  assert.deepEqual(start.columns.map((c) => c.id), ['law'])
  assert.ok(!start.files.includes('14'), '读不了的文件不重跑')
  assert.ok(!start.files.includes('13'), '已修改的格子不重付费（这一列只剩它时整份文件不进运行）')
  await p.until(() => !M.isActiveRun(p.state().run))
  assert.match(p.cell('13', 'law').textContent, /英格兰及威尔士法律/, '律师改过的答案保留')
  const stored = await host.call('docs.get', { id: host.tableId, keys: ['rv:13:law'] })
  assert.equal(stored.entries[0].value.state, 'edited')
})

test('改问题：旧答案保留并标“待重跑”，计数与“运行 N 格”只跑这些格子', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.equal(p.q('[data-act="runPending"]'), null, '全部跑过时没有运行按钮')
  p.q('[data-act="questions"]').click(); await tick()
  p.q('[data-act="editQ"][data-col="term"]').click(); await tick()
  p.q('#eq-q').value = '合同在哪天到期？补充协议改过的以补充协议为准。'
  p.q('[data-act="saveQ"]').click()
  await p.until(() => host.calls('docs.patch').some((c) => c.params.set && c.params.set['col:term']))
  await tick()
  const cell = p.cell('11', 'term')
  assert.ok(cell.classList.contains('c-stale'))
  assert.match(cell.textContent, /2025-12-31/, '旧答案不清空')
  assert.match(cell.textContent, /待重跑/)
  assert.match(p.q('[data-chip="c:stale"]').textContent, /待重跑 4/)
  assert.match(p.q('th[data-col="term"]').textContent, /待重跑/)
  assert.match(p.q('[data-act="runPending"]').textContent, /运行 4 格/)
  p.q('[data-act="runPending"]').click()
  await p.until(() => host.calls('extract.start').length === 2)
  const start = host.calls('extract.start')[1].params
  assert.deepEqual(start.columns.map((c) => c.id), ['term'])
  assert.equal(start.columns[0].prompt, '合同在哪天到期？补充协议改过的以补充协议为准。')
  await p.until(() => !M.isActiveRun(p.state().run))
  assert.ok(!p.cell('11', 'term').classList.contains('c-stale'))
})

test('没读到（只读了一部分）与未约定（读完全文）分开显示，读不了的文件整行说明原因', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.match(p.cell('13', 'coc').textContent, /未约定/)
  assert.ok(p.cell('13', 'coc').classList.contains('c-none'))
  assert.match(p.cell('15', 'coc').textContent, /没读到/, '没读全不能说未约定')
  assert.ok(p.cell('15', 'coc').classList.contains('c-partial'))
  assert.match(p.q('tr[data-row="15"] .fmeta').textContent, /只读到 62%/)
  assert.match(p.q('tr[data-row="14"] td.rowmsg').textContent, /扫描件，没有文字层/)
  const counts = p.q('.tr-count').textContent
  assert.match(counts, /读不了 1/)
  assert.match(counts, /未读完 1/)
  assert.match(counts, /需核对 1/)
  // 计数相加等于总数
  const nums = p.qa('.tr-count .cg')[1].querySelectorAll('.chip b')
  const sum = [...nums].reduce((n, b) => n + Number(b.textContent), 0)
  assert.equal(sum, 15)
  p.cell('15', 'coc').querySelector('button').click(); await tick()
  assert.match(p.q('.side-body').textContent, /只读到 62%，这一格可能在没读到的部分/)
  // 文本只走 textContent
  assert.match(p.cell('13', 'law').textContent, /<img src=x/)
  assert.equal(p.doc.querySelector('img'), null)
  assert.equal(p.w.__pwned, undefined)
})

test('计数筛选、按答案筛选、排序（没有结果的永远在最后）', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const rows = () => p.qa('tbody tr.r').map((tr) => tr.dataset.row)
  assert.deepEqual(rows(), ['11', '12', '13', '14', '15'])
  p.q('[data-chip="c:check"]').click(); await tick()
  assert.deepEqual(rows(), ['12'])
  assert.ok(p.cell('12', 'term').classList.contains('c-dim'), '同一行别的类淡化')
  p.q('[data-chip="c:check"]').click(); await tick()
  p.q('[data-chip="f:bad"]').click(); await tick()
  assert.deepEqual(rows(), ['14'])
  p.q('[data-chip="f:bad"]').click(); await tick()
  // 日期升序 → 降序
  p.q('[data-sort="term"]').click(); await tick()
  assert.deepEqual(rows(), ['12', '13', '11', '15', '14'])
  p.q('[data-sort="term"]').click(); await tick()
  assert.deepEqual(rows(), ['15', '11', '13', '12', '14'], '读不了的文件在降序时也排最后')
  // 是/否列按答案筛选
  p.q('[data-colmenu="coc"]').click(); await tick()
  const yes = p.q('#menu input[data-fv="yes"]'); yes.checked = true; yes.dispatchEvent(new p.w.Event('change', { bubbles: true })); await tick()
  assert.deepEqual(rows(), ['11'])
  assert.ok(p.q('[data-colmenu="coc"]').classList.contains('filtered'))
  // 查找文件
  p.key('Escape'); await tick()
  p.q('[data-colmenu="coc"]').click(); await tick(); p.q('[data-m="clearVf"]').click(); await tick()
  const s = p.q('#search'); s.value = '销售'; s.dispatchEvent(new p.w.Event('input', { bubbles: true })); await tick()
  assert.deepEqual(rows(), ['13'])
})

test('导出 Excel 带核对状态列与出处表；Word 是合法 docx；全部走 files.download', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="export"]').click(); await tick()
  p.q('[data-m="ex"][data-f="xlsx"]').click(); await tick(20)
  const dl = host.calls('files.download')
  assert.equal(dl.length, 1)
  assert.match(dl[0].params.name, /^重大合同审阅-\d{8}-\d{4}\.xlsx$/)
  // 导出内容：直接用模型核对
  const ctx = p.w.__TR_STATE__
  const data = M.exportRows({ files: ctx.files, cells: ctx.cells, cols: ctx.T.cols, rows: ctx.T.rows, rv: ctx.T.rv, run: ctx.run, runFiles: ctx.runFiles }, ctx.T.rows, (k, prm) => k + (prm ? JSON.stringify(prm) : ''))
  assert.deepEqual(data.main[0].slice(0, 6), ['panel.export.file', 'panel.export.folder', 'panel.export.fileStatus', '控制权变更', '控制权变更 · panel.export.reason', '控制权变更 · panel.export.status'])
  const r12 = data.main.find((r) => r[0] === '采购合同B.pdf')
  assert.equal(r12[5], 'panel.cc.check')
  assert.ok(data.src.some((r) => r[5] === '乙方控股股东变更的，甲方有权解除本合同。'), '出处表带原文')
  p.q('[data-act="export"]').click(); await tick()
  p.q('[data-m="ex"][data-f="docx"]').click(); await tick(20)
  const d2 = host.calls('files.download')[1]
  assert.match(d2.params.name, /\.docx$/)
})

test('旧宿主没有 docs.*：显示升级提示，不出空白', async (t) => {
  const host = makeHost({ files: FILES, unknown: ['docs.*', 'extract.*', 'ai.status'] })
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.match(p.q('.tr-msg').textContent, /版本.*太旧.*升级/)
  const en = await openPanel(host, { language: 'en-US' })
  t.after(() => en.close())
  assert.match(en.q('.tr-msg').textContent, /too old.*update/i)
})

test('0.1.2 的 KV 数据一次性导入“审阅表（旧版迁移）”，律师确认的格子保留，KV 清掉', async (t) => {
  const saved = { version: 1, columns: [{ id: 'parties', title: '合同主体', prompt: '合同双方是谁？', type: 'text' }, { id: 'coc', title: '控制权变更', prompt: '有无控制权变更条款？', type: 'yesno' }],
    rows: [{ path: FILES[0].path, status: 'done' }, { path: '已删除/不在了.docx', status: 'done' }],
    cells: { [FILES[0].path]: { parties: { status: 'confirmed', answer: '甲公司；乙公司' }, coc: { status: 'ai_draft', answer: '是' } } } }
  const host = makeHost({ files: FILES, kv: { 'review:5': saved } })
  const p = await openPanel(host)
  t.after(() => p.close())
  const docs = [...host.docs.values()]
  assert.equal(docs.length, 1)
  assert.equal(docs[0].name, '审阅表（旧版迁移）')
  assert.equal(host.opts.kv['review:5'], null)
  assert.match(p.cell('11', 'parties').textContent, /甲公司；乙公司/)
  assert.ok(p.cell('11', 'parties').querySelector('.mk.ok'))
  assert.match(p.cell('11', 'coc').textContent, /—/, '旧 AI 草稿不迁，等重新运行')
  assert.match(p.q('#toast').textContent, /旧版/)
  const again = await openPanel(host)
  t.after(() => again.close())
  assert.equal([...host.docs.values()].length, 1, '只导入一次')
})

test('未登录：提示条就地登录，登录后可运行；表里结果照常显示', async (t) => {
  const host = await seededHost(Object.assign(base(), { ai: { ready: false, reason: 'sign_in', channel: 'platform' } }))
  await runAll(host, COLS, FILES).catch(() => {})
  host.opts.ai = { ready: true, channel: 'platform' }
  await runAll(host, COLS, FILES)
  host.opts.ai = { ready: false, reason: 'sign_in', channel: 'platform' }
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.match(p.q('.notice').textContent, /登录后才能运行。表里已有的结果都在。/)
  assert.match(p.cell('11', 'coc').textContent, /是/)
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  assert.ok(p.q('[data-act="rerunCell"]').disabled, '未登录不能重跑')
  p.q('[data-act="signin"]').click()
  await p.until(() => !p.q('.notice'))
  assert.equal(host.calls('ai.signIn').length, 1)
})

test('右侧栏：取原文上下文并高亮引文；在原文中打开带 fileId 与 occurrence；方向键与回车核对', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('11', 'coc').querySelector('button').click()
  await p.until(() => host.calls('extract.passage').length === 1 && p.q('.src-where b'))
  assert.equal(p.q('.passage mark').textContent, '乙方控股股东变更的，甲方有权解除本合同。')
  assert.match(p.q('.passage').textContent, /本合同适用中华人民共和国法律/, '后文给到下一个换行或第二个句末')
  assert.doesNotMatch(p.q('.passage').textContent, /控制权变更\n/, '前文只留引文所在段落')
  assert.equal(p.q('.src-where b').textContent, '第九条', '没有条款标题字段时从前文找条款号')
  p.q('.src-where .open').click(); await tick()
  const open = host.calls('ui.openFile')[0].params
  assert.equal(open.fileId, '11')
  assert.deepEqual(open.locator, { type: 'docx', quote: '乙方控股股东变更的，甲方有权解除本合同。', occurrence: 1 })
  // 键盘：Enter 在栏已开时确认并下移
  p.key('Enter'); await tick(20)
  assert.equal(p.state().sel.row, '12')
  assert.equal(p.state().T.rv.get('11:coc').state, 'confirmed')
  p.key('ArrowRight'); await tick()
  assert.equal(p.state().sel.col, 'term')
  p.key('Escape'); await tick()
  assert.equal(p.q('.side'), null, 'Esc 关掉右侧栏')
  p.key(' '); await tick()
  assert.ok(p.q('.side'))
})

test('删除一列可撤销；运行进行中再点运行提示等待（run_in_progress 时改用 extract.status 接上）', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-colmenu="law"]').click(); await tick()
  p.q('[data-m="del"]').click(); await tick()
  assert.equal(p.q('th[data-col="law"]'), null)
  assert.match(p.q('#toast').textContent, /已删除“适用法律”/)
  p.q('#toast [data-toastact]').click(); await tick()
  assert.ok(p.q('th[data-col="law"]'), '撤销后列回来')
  // 别人刚开始的运行
  host.opts.autoStep = false
  await host.call('extract.start', { tableId: host.tableId, files: ['11'], columns: [M.columnSpec(COLS[0])], language: 'zh-CN' })
  p.cell('12', 'term').querySelector('button').click(); await tick()
  p.key('r'); await tick(20)
  assert.equal(host.calls('extract.start').length, 3)
  await p.until(() => p.state().run && p.state().run.status !== 'done' && M.isActiveRun(p.state().run))
  assert.ok(host.calls('extract.status').some((c) => c.params.tableId === host.tableId))
})

test('promptHash 与宿主算法逐字节一致（含中文、缺 guidance）', () => {
  const cols = [COLS[0], Object.assign({ guidance: '补充说明 “引号” ✓' }, COLS[1]), { id: 'x', title: 'Name', prompt: 'P', type: 'text' }]
  cols.forEach((c) => assert.equal(M.promptHash(c), hostHash(M.columnSpec(c))))
  TPL.TEMPLATES.forEach((tpl) => TPL.columnsOf(tpl.id, (k) => k).forEach((c) => assert.equal(M.promptHash(c), hostHash(M.columnSpec(c)))))
})

test('超过门槛时由宿主确认花费：同意继续，拒绝则取消且不花钱', async (t) => {
  const host = await seededHost(Object.assign(base(), { confirmAbove: 2 }))
  const p = await openPanel(host)
  t.after(() => p.close())
  host.opts.onConfirm = async () => false
  p.q('[data-act="runPending"]').click()
  await p.until(() => host.calls('extract.cancel').length === 1)
  assert.equal(host.calls('extract.confirm').length, 1, '自己发起的运行自动请宿主弹确认框')
  await p.until(() => /已取消运行，没有花费/.test((p.q('#toast') || {}).textContent || ''))
  await p.until(() => p.state().run.status === 'cancelled' && p.q('[data-act="resume"]'))
  assert.equal(host.runs.get(p.state().run.id).calls, 0, '拒绝后没有模型调用')
  p.q('[data-act="resume"]').click()
  await p.until(() => ['done', 'partial'].includes(p.state().run.status))
})

test('表名菜单：重命名、新建表走设置页、取消回到原表；文件栏取消勾选文件夹只是暂时不在表中', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="tables"]').click(); await tick()
  assert.match(p.q('#menu').textContent, /重大合同审阅/)
  assert.match(p.q('#menu').textContent, /5 份 · 3 列/)
  p.q('[data-m="rename"]').click(); await tick()
  const inp = p.q('#rename'); inp.value = '采购合同核对'
  inp.dispatchEvent(new p.w.KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))
  await p.until(() => host.calls('docs.rename').length === 1)
  assert.equal([...host.docs.values()][0].name, '采购合同核对')
  p.q('[data-act="tables"]').click(); await tick()
  p.q('[data-m="newTable"]').click(); await tick()
  assert.ok(p.q('.setup'))
  p.q('[data-act="setupCancel"]').click()
  await p.until(() => p.q('.grid-wrap'))
  // 文件栏：取消勾选“05-重大合同”
  p.q('[data-act="files"]').click(); await tick()
  const box = p.q('input[data-folder="05-重大合同"]')
  box.checked = false; box.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  await p.until(() => p.qa('tbody tr.r').length === 1)
  assert.match(p.q('.tr-count').textContent, /1 份/)
  const rows = await host.call('docs.get', { id: host.tableId, prefix: 'row:' })
  assert.equal(rows.entries.filter((e) => e.value.off).length, 4, '数据保留，只标暂不在表中')
})

test('从项目添加文件：只跑新行', async (t) => {
  const extra = { id: '16', path: '05-重大合同/新增/补充协议E.docx' }
  const host = await seededHost(base())
  host.opts.files.push(extra)
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="files"]').click(); await tick()
  p.q('[data-act="addFiles"]').click(); await tick()
  const box = p.q('input[data-addfile="16"]')
  box.checked = true; box.dispatchEvent(new p.w.Event('change', { bubbles: true })); await tick()
  p.q('[data-act="addRun"]').click()
  await p.until(() => host.calls('extract.start').length === 2)
  assert.deepEqual(host.calls('extract.start')[1].params.files, ['16'])
  await p.until(() => !M.isActiveRun(p.state().run) && p.cell('16', 'coc'))
})

// ---------------------------------------------------------------- review-2407 回归
/** 另开一张同列同行的表，返回 id；rv 可带律师层 */
async function addTable(host, name, rv) {
  const { doc } = await host.call('docs.create', { name, kind: M.KIND })
  const set = Object.assign({ meta: { schema: 1, template: 'ma' }, view: {} }, rv || {})
  COLS.forEach((c, i) => { set['col:' + c.id] = M.colEntry(Object.assign({ order: i }, c)) })
  FILES.forEach((f, i) => { set['row:' + f.id] = { fileId: f.id, pathAtAdd: f.path, order: i } })
  await host.call('docs.patch', { id: doc.id, set })
  return doc.id
}
const typeInto = (p, sel, text, caret) => {
  const el = p.q(sel); el.focus(); el.value = text
  el.dispatchEvent(new p.w.Event('input', { bubbles: true }))
  if (caret != null) el.setSelectionRange(caret, caret)
  return el
}
/** 等面板再轮询 n 次（每次轮询都会重画标题行和右侧栏） */
async function polls(p, host, n) {
  const k = host.calls('extract.status').length
  await p.until(() => host.calls('extract.status').length >= k + n)
  await tick(20)
}

test('review-2407 #1：运行中每次轮询都不冲掉正在输入的修改框、问题框与表名（文字、焦点、光标都在）', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  host.opts.autoStep = false
  await host.call('extract.start', { tableId: host.tableId, files: ['12'], columns: [M.columnSpec(COLS[1])], language: 'zh-CN' })
  host.step()
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.ok(M.isActiveRun(p.state().run), '别的标签页的运行进行中，面板在轮询')
  p.cell('11', 'law').querySelector('button').click(); await tick()
  p.key('e'); await tick()
  typeInto(p, '#ed-v', '英格兰法', 2)
  await polls(p, host, 2)
  assert.equal(p.q('#ed-v').value, '英格兰法', '修改框里的字还在')
  assert.equal(p.doc.activeElement && p.doc.activeElement.id, 'ed-v', '焦点还在修改框')
  assert.equal(p.q('#ed-v').selectionStart, 2, '光标位置不变')
  typeInto(p, '#ed-note', '见补充协议', 1)
  await polls(p, host, 2)
  assert.equal(p.q('#ed-v').value, '英格兰法')
  assert.equal(p.q('#ed-note').value, '见补充协议')
  assert.equal(p.doc.activeElement && p.doc.activeElement.id, 'ed-note')
  assert.equal(p.q('#ed-note').selectionStart, 1)
  p.key('Enter', { metaKey: true }); await tick(20)
  assert.match(p.cell('11', 'law').textContent, /英格兰法/, '保存的是输入的文字')
  // 改问题
  p.q('[data-act="questions"]').click(); await tick()
  p.q('[data-act="editQ"][data-col="law"]').click(); await tick()
  typeInto(p, '#eq-q', '适用哪国法律？', 3)
  await polls(p, host, 2)
  assert.equal(p.q('#eq-q').value, '适用哪国法律？')
  assert.equal(p.doc.activeElement && p.doc.activeElement.id, 'eq-q')
  assert.equal(p.q('#eq-q').selectionStart, 3)
  p.q('[data-act="cancelQ"]').click(); await tick()
  // 改表名
  p.q('[data-act="tables"]').click(); await tick()
  p.q('[data-m="rename"]').click(); await tick(20)
  typeInto(p, '#rename', '采购', 1)
  await polls(p, host, 2)
  assert.equal(p.q('#rename').value, '采购')
  assert.equal(p.doc.activeElement && p.doc.activeElement.id, 'rename')
  assert.equal(p.q('#rename').selectionStart, 1, '不会每次轮询都全选')
  assert.equal(host.calls('docs.rename').length, 0, '没按回车不提交')
})

test('review-2407 #2：删除列后马上换表，6 秒后提交删的是原来那张表，另一张表的同名列和律师层不动', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const a = host.tableId
  const b = await addTable(host, '另一张表', { 'rv:11:law': { state: 'confirmed', at: '2026-12-18T10:00:00Z', aiSeq: 0 } })
  host.opts.kv['last:5'] = a
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.equal(p.state().T.id, a)
  p.q('[data-colmenu="law"]').click(); await tick()
  p.q('[data-m="del"]').click(); await tick()
  p.q('[data-act="tables"]').click(); await tick()
  p.q('[data-m="table"][data-id="' + b + '"]').click()
  await p.until(() => p.state().T && p.state().T.id === b && p.q('.grid-wrap'))
  await wait(6300); await tick(20)
  const keysOf = async (id) => (await host.call('docs.get', { id })).entries.map((e) => e.key)
  assert.ok((await keysOf(b)).includes('col:law'), 'B 的列还在')
  assert.ok((await keysOf(b)).includes('rv:11:law'), 'B 的律师确认还在')
  assert.ok(!(await keysOf(a)).includes('col:law'), 'A 的列删掉了')
  assert.ok(p.q('th[data-col="law"]'), '屏幕上的 B 仍有这一列')
})

test('review-2407 #3：调用额度用完停下的运行（partial + run.error）显示原因与“继续运行”，不显示“已完成”', async (t) => {
  const host = await seededHost(base())
  host.opts.autoStep = false
  await host.call('extract.start', { tableId: host.tableId, files: FILES.map((f) => f.id), columns: COLS.map(M.columnSpec), language: 'zh-CN' })
  host.step()
  host.budgetStop('本次运行已达到调用上限，已停止。')
  host.opts.autoStep = true
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.equal(p.state().run.status, 'partial')
  const st = p.q('.tr-run').textContent
  assert.doesNotMatch(st, /已完成/)
  assert.match(st, /本次运行已达到调用上限/, '原因直接显示，不只在悬停提示里')
  assert.ok(p.q('[data-act="resume"]'), '有继续运行')
  p.q('[data-act="resume"]').click()
  await p.until(() => host.calls('extract.resume').length === 1)
  await p.until(() => !M.isActiveRun(p.state().run))
})

test('review-2407 #4：确认后 AI 答案被别的运行改了，不再显示已确认，标需核对并能重新确认', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  p.q('[data-act="confirm"]').click()
  await p.until(() => host.calls('docs.patch').some((c) => c.params.set && c.params.set['rv:11:coc']))
  await tick(20)
  assert.ok(p.cell('11', 'coc').querySelector('.mk.ok'))
  // 另一个标签页在确认之前发起的运行（范围里有这一格）现在写回了新答案
  const was = host.opts.answer
  host.opts.answer = (fid, col, x) => (fid === '11' && col.id === 'coc' ? { basis: 'clause', verified: true, value: { type: 'yesno', bool: false, text: '否', reason: '新读法' }, quotes: [] } : was(fid, col, x))
  await runAll(host, [COLS[0]], [FILES[0]])
  const p2 = await openPanel(host)
  t.after(() => p2.close())
  const td = p2.cell('11', 'coc')
  assert.match(td.textContent, /否/)
  assert.equal(td.querySelector('.mk.ok'), null, '律师没看过的答案不带对勾')
  assert.match(td.textContent, /需核对/)
  td.querySelector('button').click(); await tick()
  assert.ok(p2.q('[data-act="confirm"]'), '可以重新确认')
  assert.match(p2.q('.side-body').textContent, /确认之后 AI 答案变了/)
  // 同一答案再轮询 / 重开不会误判
  const p3 = await openPanel(host)
  t.after(() => p3.close())
  p3.cell('12', 'term').querySelector('button').click(); await tick()
  p3.q('[data-act="confirm"]').click()
  await p3.until(() => host.calls('docs.patch').some((c) => c.params.set && c.params.set['rv:12:term']))
  const p4 = await openPanel(host)
  t.after(() => p4.close())
  assert.ok(p4.cell('12', 'term').querySelector('.mk.ok'), '答案没变时对勾保留')
})

test('review-2407 #5：本机有 0.1.2 旧数据时即使项目已有表也导入；写入失败删掉半成品、保留旧数据，下次重试', async (t) => {
  const saved = { version: 1, columns: [{ id: 'coc', title: '控制权变更', prompt: '有无控制权变更条款？', type: 'yesno' }],
    rows: [{ path: FILES[0].path, status: 'done' }], cells: { [FILES[0].path]: { coc: { status: 'confirmed', answer: '是' } } } }
  const host = await seededHost(Object.assign(base(), { kv: { 'review:5': saved } }))
  const p = await openPanel(host)
  t.after(() => p.close())
  const names = [...host.docs.values()].map((d) => d.name)
  assert.deepEqual(names.sort(), ['审阅表（旧版迁移）', '重大合同审阅'].sort(), '项目已有表（别人建的）也导入本机旧数据')
  assert.equal(host.opts.kv['review:5'], null)
  // 写入失败
  const h2 = makeHost({ files: FILES, kv: { 'review:5': saved } })
  const call = h2.call
  let fail = true
  h2.call = async (m, prm) => { if (m === 'docs.patch' && fail) { fail = false; throw bridgeError('network_error', 'offline') } return call(m, prm) }
  const q1 = await openPanel(h2)
  t.after(() => q1.close())
  assert.equal(h2.docs.size, 0, '半成品表删掉')
  assert.ok(h2.opts.kv['review:5'], '旧数据还在')
  const q2 = await openPanel(h2)
  t.after(() => q2.close())
  assert.deepEqual([...h2.docs.values()].map((d) => d.name), ['审阅表（旧版迁移）'], '下次打开重试成功')
  assert.ok(q2.cell('11', 'coc').querySelector('.mk.ok'))
})

test('review-2407 #6：打开的表已被删除时提示并恢复，之后仍能运行', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const b = await addTable(host, '另一张表')
  host.opts.kv['last:5'] = host.tableId
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="tables"]').click(); await tick()
  host.docs.delete(b)
  p.q('[data-m="table"][data-id="' + b + '"]').click()
  await p.until(() => /没找到/.test((p.q('#toast') || {}).textContent || ''))
  assert.equal(p.state().busy, false)
  assert.ok(!p.state().tables.some((d) => d.id === b), '表清单已刷新')
  p.cell('12', 'term').querySelector('button').click(); await tick()
  p.key('r')
  await p.until(() => host.calls('extract.start').length === 2)
})

test('review-2407 #7：自己发起的运行请宿主确认花费失败（非拒绝）时，显示按钮可以再确认', async (t) => {
  const host = await seededHost(Object.assign(base(), { confirmAbove: 2 }))
  const p = await openPanel(host)
  t.after(() => p.close())
  host.opts.onConfirm = async () => { throw bridgeError('network_error', 'offline') }
  p.q('[data-act="runPending"]').click()
  await p.until(() => host.calls('extract.confirm').length === 1)
  await p.until(() => p.q('[data-act="resume"]'))
  assert.equal(p.state().run.status, 'awaiting_confirmation')
  host.opts.onConfirm = async () => true
  p.q('[data-act="resume"]').click()
  await p.until(() => host.calls('extract.confirm').length === 2)
  await p.until(() => ['done', 'partial'].includes(p.state().run.status))
})

test('review-2407 #8：同一时间只有一个轮询在路上；旧的（seq 更小的）格子不会覆盖新的', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  host.opts.autoStep = false
  await host.call('extract.start', { tableId: host.tableId, files: ['12'], columns: [M.columnSpec(COLS[1])], language: 'zh-CN' })
  host.step()
  const call = host.call
  let inFlight = 0; let maxInFlight = 0
  host.call = async (m, prm) => {
    if (m !== 'extract.status' && m !== 'extract.results') return call(m, prm)
    inFlight++; maxInFlight = Math.max(maxInFlight, inFlight)
    try { await wait(15); return await call(m, prm) } finally { inFlight-- }
  }
  const p = await openPanel(host)
  t.after(() => p.close())
  await polls(p, host, 1)
  maxInFlight = 0
  // 轮询在路上时点停止：停止后的立即刷新不能再开第二条轮询
  await p.until(() => inFlight > 0)
  p.q('[data-act="stop"]').click()
  await p.until(() => !M.isActiveRun(p.state().run))
  await wait(60)
  assert.equal(maxInFlight, 1, '轮询不并发')
  // 旧响应：把 11:coc 的旧版本（seq 更小）塞进后面的增量结果
  const old = JSON.parse(JSON.stringify(p.state().cells.get('11:coc')))
  const was = host.opts.answer
  host.opts.answer = (fid, col, x) => (fid === '11' && col.id === 'coc' ? { basis: 'clause', verified: true, value: { type: 'yesno', bool: false, text: '否', reason: '新读法' }, quotes: [] } : was(fid, col, x))
  host.opts.autoStep = true
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  p.key('r')
  await p.until(() => host.calls('extract.start').length === 3 && p.state().startedRunId == null && !M.isActiveRun(p.state().run) && /否/.test(p.cell('11', 'coc').textContent))
  let replay = true
  const call2 = host.call
  host.call = async (m, prm) => {
    const res = await call2(m, prm)
    if (m === 'extract.results' && prm.sinceSeq && replay) { replay = false; return Object.assign({}, res, { cells: [old].concat(res.cells) }) }
    return res
  }
  p.cell('12', 'term').querySelector('button').click(); await tick()
  p.key('r')
  await p.until(() => host.calls('extract.start').length === 4 && !replay && p.state().startedRunId == null && !M.isActiveRun(p.state().run))
  await tick(20)
  assert.match(p.cell('11', 'coc').textContent, /否/, '旧响应没有把格子滚回去')
})
