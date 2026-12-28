// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真机录制第 1 轮（film round 1）发现的插件问题：列宽随答案撑开、半截列被冻结列盖住、只跑一列时计数、
// 花费只显示最近一次、扫描件重读没反应、修改框单行、待确认 / 需核对分不清、导出的位置 / 换行 / 理由 / 读不了的原因。
import test from 'node:test'
import assert from 'node:assert/strict'
import { M, openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'

const FILES = [
  { id: '11', path: '05-重大合同/采购/采购合同A.docx' },
  { id: '12', path: '05-重大合同/采购/采购合同B.pdf' },
  { id: '13', path: '05-重大合同/销售/销售合同C.docx' },
  { id: '14', path: '05-重大合同/扫描件/扫描合同.pdf' }
]
const COLS = [
  { id: 'coc', title: '控制权变更', prompt: '控制权变更时合同怎么约定？', type: 'text' },
  { id: 'asg', title: '转让限制', prompt: '能否转让？', type: 'text' },
  { id: 'term', title: '合同期限', prompt: '合同期限？', type: 'date' },
  { id: 'law', title: '适用法律', prompt: '适用哪国法律？', type: 'text' },
  { id: 'forum', title: '争议解决', prompt: '诉讼还是仲裁？', type: 'text' },
  { id: 'excl', title: '排他', prompt: '有没有排他义务？', type: 'text' }
]
const TEXT = {
  11: '第八条 期限\n本合同有效期三年。\n第九条 控制权变更\n甲方控股股东变更的，视为转让，须经乙方事先书面同意。',
  12: '第六条 转让\n未经乙方书面同意\n，甲方不得转让。',
  13: '4. TERM\nThree years.\n5. ASSIGNMENT\n5.1 Neither Party may assign this Agreement without the prior written consent of the other Party.'
}
const LONG = '甲方控股股东变更的，视为甲方转让本合同项下的权利义务，须经乙方事先书面同意；未经同意的，乙方有权解除本合同并要求赔偿损失，补充协议另有约定的从其约定。'
const quote = (fid, text, type, page) => ({ text, locator: Object.assign({ type, quote: text, occurrence: 1 }, page ? { page } : {}), window: 1 })
function answer(fid, col) {
  if (col.type === 'date') return { basis: 'clause', verified: true, value: { type: 'date', date: '2027-01-01', text: '2027-01-01', reason: '第八条' }, quotes: [] }
  if (fid === '11' && col.id === 'coc') return { basis: 'clause', verified: true, value: { type: 'text', text: LONG, reason: '第九条：控股股东变更视为转让，须经乙方同意' }, quotes: [quote(fid, '甲方控股股东变更的，视为转让，须经乙方事先书面同意。', 'docx')] }
  if (fid === '12' && col.id === 'asg') return { basis: 'clause', verified: true, value: { type: 'text', text: '须经乙方书面同意', reason: '第六条' }, quotes: [quote(fid, '未经乙方书面同意\n，甲方不得转让。', 'pdf', 2)] }
  if (fid === '13' && col.id === 'asg') return { basis: 'clause', verified: true, value: { type: 'text', text: 'Consent required', reason: 'Clause 5.1' }, quotes: [quote(fid, 'Neither Party may assign this Agreement without the prior written consent of the other Party.', 'docx')] }
  return { basis: 'clause', verified: true, value: { type: 'text', text: LONG, reason: LONG }, quotes: [] }
}
const base = (extra) => Object.assign({ files: FILES, cols: COLS, answer, text: (f) => TEXT[f] || '', failures: { 14: 'no_text_layer' } }, extra || {})
const colWidths = (p) => p.qa('table.g col').map((c) => c.style.width)
const chipNum = (p, k) => { const b = p.q('[data-chip="' + k + '"] b'); return b ? Number(b.textContent) : null }

test('film r1 #4：列宽按答案类型固定，表宽是各列之和；运行中格子填满长答案时列宽和表宽都不变', async (t) => {
  const host = await seededHost(base())
  host.opts.autoStep = false
  await host.call('extract.start', { tableId: host.tableId, files: FILES.map((f) => f.id), columns: COLS.map(M.columnSpec), language: 'zh-CN' })
  host.step()
  const p = await openPanel(host)
  t.after(() => p.close())
  const table = p.q('table.g')
  const expected = 240 + 220 * 5 + 140
  assert.equal(table.style.width, expected + 'px', 'table-layout: fixed 要有确定的表宽，否则长答案会把列撑宽')
  const before = colWidths(p)
  assert.deepEqual(before.slice(1), ['220px', '220px', '140px', '220px', '220px', '220px'])
  host.finishAll()
  await p.until(() => !M.isActiveRun(p.state().run))
  assert.match(p.cell('11', 'coc').textContent, /视为甲方转让/)
  assert.equal(p.q('table.g').style.width, expected + 'px')
  assert.deepEqual(colWidths(p), before)
})

/** JSDOM 不排版：给滚动容器装上宽度和可写的 scrollLeft */
function fakeScroller(p, view) {
  const wrap = p.q('.grid-wrap')
  let left = 0
  Object.defineProperty(wrap, 'clientWidth', { configurable: true, get: () => view })
  Object.defineProperty(wrap, 'scrollWidth', { configurable: true, get: () => parseFloat(p.q('table.g').style.width) || 0 })
  Object.defineProperty(wrap, 'scrollLeft', { configurable: true, get: () => left, set: (v) => { left = v } })
  return { get: () => left, set: (v) => { left = v } }
}

for (const [lang, sign] of [['zh-CN', 1], ['ar-SA', -1]]) {
  test('film r1 #9（' + lang + '）：选中格横向滚动时整列露出在冻结的文件列之外，不留半截空白列', async (t) => {
    const host = await seededHost(base())
    await runAll(host, COLS, FILES)
    const p = await openPanel(host, { language: lang })
    t.after(() => p.close())
    const sc = fakeScroller(p, 700)
    // 列（从行首量起）：控制权变更 240–460、转让限制 460–680、合同期限 680–820、适用法律 820–1040、争议解决 1040–1260、排他 1260–1480；
    // 冻结的文件列 0–240，可视宽 700。选适用法律：整列露出，冻结列边上落在合同期限的列首（680 − 240 = 440），不留半截列
    p.cell('11', 'law').querySelector('button').click(); await tick()
    assert.equal(sc.get(), sign * 440)
    // 已经整列可见：不动
    p.cell('12', 'law').querySelector('button').click(); await tick()
    assert.equal(sc.get(), sign * 440)
    // 往行首方向：转让限制（460–680）有一半在冻结列底下，滚回来让列首贴着冻结列
    p.cell('11', 'asg').querySelector('button').click(); await tick()
    assert.equal(sc.get(), sign * (460 - 240))
    // 最后一列：冻结列边上落在争议解决的列首（1040 − 240 = 800），比表本身能滚的 780 多 20，表尾补 20 的空白
    p.cell('11', 'excl').querySelector('button').click(); await tick()
    assert.equal(sc.get(), sign * 800)
    assert.equal(p.q('.grid-wrap > .g-pad').style.insetInlineStart, (1480 + 20 - 1) + 'px')
    // 回到前面：空白收掉
    p.cell('11', 'coc').querySelector('button').click(); await tick()
    assert.equal(sc.get(), 0)
    assert.equal(p.q('.grid-wrap > .g-pad'), null)
  })
}

test('film r1 #10：只跑一列时计数行仍说清整张表（读过的文件还是已读），本次进度在标题行', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.equal(chipNum(p, 'f:read'), 3)
  host.opts.autoStep = false
  p.q('[data-act="questions"]').click(); await tick()
  p.q('[data-act="addColOpen"]').click(); await tick()
  p.q('#nc-name').value = '违约金'
  p.q('#nc-q').value = '违约金怎么约定？'
  p.q('[data-act="addCol"]').click()
  await p.until(() => host.calls('extract.start').length === 2 && M.isActiveRun(p.state().run))
  await tick(20)
  assert.equal(chipNum(p, 'f:read'), 3, '之前读过的 3 份仍是已读')
  assert.equal(p.q('[data-chip="f:queued"]'), null, '不把整张表算成排队')
  assert.equal(chipNum(p, 'f:bad'), 1)
  assert.match(p.q('.tr-run').textContent, /正在运行“违约金” 0 \/ 3 格/)
  assert.equal(chipNum(p, 'c:pending'), 3, '新列的格子是未运行')
  host.step(); host.step()
  await p.until(() => /正在运行“违约金” 3 \/ 3 格|已完成/.test(p.q('.tr-run').textContent))
  assert.equal(chipNum(p, 'f:read'), 3)
})

test('film r1 #11 / #5（老宿主，没有 run.tableCost，用插件自己的账）：标题行写全表合计花费；什么也没做的重读不显示 $0.00 顶掉之前的花费；重读有结果提示', async (t) => {
  const host = await seededHost(base({ tableCost: false }))
  await runAll(host, COLS, FILES)
  const first = host.runs.get('run1').calls * host.opts.centsPerCall
  const fmt = (cents) => new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'USD', minimumFractionDigits: 2, maximumFractionDigits: cents / 100 < 0.1 ? 3 : 2 }).format(cents / 100)
  let p = await openPanel(host)
  assert.match(p.q('.tr-run').textContent, new RegExp('已完成 · 花费约 ' + fmt(first).replace(/[.*+?^${}()|[\]\\]/g, '\\$&')))
  await p.until(() => host.calls('docs.patch').some((c) => c.params.set && c.params.set['run:run1']))
  // 扫描件（OCR 没开）：行里不给没用的“重读”，只说原因和去哪里开
  const row = p.q('tr[data-row="14"] td.rowmsg')
  assert.match(row.textContent, /扫描件，没有文字层/)
  assert.match(row.textContent, /在设置里开启扫描件识别（OCR）后可以重读/)
  assert.equal(row.querySelector('[data-rowact]'), null, '不给重读（film r2 #7 起另有「打开 OCR 设置」）')
  row.click(); await tick()
  const btn = p.q('.side-foot [data-rowact="retry"]')
  assert.match(btn.textContent, /已开启 OCR，重读/)
  btn.click()
  await p.until(() => host.calls('extract.start').length === 2)
  await p.until(() => !M.isActiveRun(p.state().run) && /还是读不了/.test((p.q('#toast') || {}).textContent || ''))
  assert.match(p.q('#toast').textContent, /“扫描合同.pdf”还是读不了：fixed host sentence。/, '有宿主的原因就写宿主的原因')
  const line = p.q('.tr-run').textContent
  assert.doesNotMatch(line, /\$0\.00(?!\d)/, '什么也没做的运行不显示 $0.00')
  assert.match(line, new RegExp('全表合计约 ' + fmt(first).replace(/[.*+?^${}()|[\]\\]/g, '\\$&')))
  // 再跑一列：本次 + 全表合计
  p.q('[data-colmenu="law"]').click(); await tick()
  p.q('[data-m="rerunCol"]').click()
  await p.until(() => host.calls('extract.start').length === 3 && !M.isActiveRun(p.state().run) && p.state().run.id === 'run3')
  const third = host.runs.get('run3').calls * host.opts.centsPerCall
  assert.match(p.q('.tr-run').textContent, new RegExp('本次约 ' + fmt(third).replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + ' · 全表合计约 ' + fmt(first + third).replace(/[.*+?^${}()|[\]\\]/g, '\\$&')))
  // 重开面板：合计记在表里
  await p.until(() => host.calls('docs.patch').some((c) => c.params.set && c.params.set['run:run3']))
  p.close()
  p = await openPanel(host)
  t.after(() => p.close())
  assert.match(p.q('.tr-run').textContent, new RegExp('全表合计约 ' + fmt(first + third).replace(/[.*+?^${}()|[\]\\]/g, '\\$&')))
})

test('film r1 #5：扫描件识别失败（OCR 开着）才给“重读”；重读时行显示正在读', async (t) => {
  const host = await seededHost(base({ failureDetails: { 14: '扫描件识别失败' } }))
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const btn = p.q('tr[data-row="14"] td.rowmsg button[data-rowact="retry"]')
  assert.ok(btn, '识别失败可以再试')
  assert.match(btn.textContent, /重读/)
  host.opts.autoStep = false
  btn.click()
  await p.until(() => host.calls('extract.start').length === 2 && M.isActiveRun(p.state().run))
  await tick(20)
  assert.equal(p.q('tr[data-row="14"] td.rowmsg'), null, '重读时整行不再是“读不了”')
  assert.match(p.q('.tr-run').textContent, /正在读 0 \/ 1 份/)
})

test('film r1 #3：老宿主运行前预估写钱（用记下的单价）；新宿主先写正在估算；运行中显示宿主的预计花费', async (t) => {
  const old = await seededHost({ files: FILES, answer, text: (f) => TEXT[f] || '', unknown: ['extract.estimate'], kv: { rate: { centsPerCall: 0.07, currency: 'USD' } } })
  const p = await openPanel(old)
  t.after(() => p.close())
  const all = p.q('input[data-sall]'); all.checked = true; all.dispatchEvent(new p.w.Event('change', { bubbles: true })); await tick()
  await p.until(() => /4 份 · 6 列 · 约 \d+ 次 AI 调用，约 US\$0\.00\d，约 \d+ 分钟/.test(p.q('.setup-foot .est').textContent), 2000)
  const host = await seededHost({ files: FILES, answer, text: (f) => TEXT[f] || '' })
  const p2 = await openPanel(host)
  t.after(() => p2.close())
  const all2 = p2.q('input[data-sall]'); all2.checked = true; all2.dispatchEvent(new p2.w.Event('change', { bubbles: true })); await tick()
  assert.match(p2.q('.setup-foot .est').textContent, /正在估算花费/)
  host.opts.autoStep = false
  p2.q('[data-act="startRun"]').click()
  await p2.until(() => host.calls('extract.start').length === 1 && p2.q('.tr-run'))
  await p2.until(() => /预计约 US\$/.test(p2.q('.tr-run').textContent))
})

test('film r1 #7：修改框的答案是多行框，行数跟着答案长短走', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  p.q('[data-act="edit"]').click(); await tick()
  const box = p.q('#ed-v')
  assert.equal(box.tagName, 'TEXTAREA')
  assert.equal(box.value, LONG)
  assert.ok(box.rows >= 3, '一整句答案不止一行：' + box.rows)
  box.value = '短'; box.dispatchEvent(new p.w.Event('input', { bubbles: true }))
  assert.equal(box.rows, 2)
})

test('film r1 #12：待确认与需核对用字分开、悬停说明区别；筛出空表时说清为什么', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const todo = p.q('[data-chip="c:todo"]'); const check = p.q('[data-chip="c:check"]')
  assert.match(todo.textContent, /待确认/)
  assert.match(check.textContent, /需核对 0/)
  assert.match(todo.title, /还没有确认或修改/)
  assert.match(check.title, /AI 自己标出没把握/)
  check.click(); await tick()
  assert.match(p.q('.g-empty').textContent, /没有符合筛选的行/)
  assert.match(p.q('.g-empty').textContent, /AI 没有标出需核对的格子。其余答案在“待确认”里。/)
  p.q('[data-chip="c:check"]').click(); await tick()
  const s = p.q('#search'); s.value = '不存在'; s.dispatchEvent(new p.w.Event('input', { bubbles: true })); await tick()
  assert.match(p.q('.g-empty').textContent, /没有文件名或文件夹包含“不存在”/)
})

test('film r1 #15：导出的位置写条款号、PDF 引文接上硬换行、答案与理由分列、读不了的原因只写一次', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="export"]').click(); await tick()
  p.q('[data-m="ex"][data-f="xlsx"]').click()
  await p.until(() => host.calls('files.download').length === 1)
  const S = p.state()
  const ctx = { files: S.files, cells: S.cells, cols: S.T.cols, rows: S.T.rows, rv: S.T.rv, run: S.run, runFiles: S.runFiles }
  const passageOf = (fid, q) => { const loc = q.locator || {}; const x = S.passages.get(fid + '|' + (loc.quote || q.text) + '|' + (loc.occurrence || 1)); return x && x.state === 'ok' ? x.data : null }
  const zh = (k, prm) => p.w.AWD_TR_L10N['zh-CN'][k].replace(/\{(\w+)\}/g, (m, x) => (prm && prm[x] != null ? prm[x] : m))
  const data = M.exportRows(ctx, S.T.rows, zh, { passageOf })
  assert.deepEqual(data.main[0].slice(0, 6), ['文件', '文件夹', '读取情况', '控制权变更', '控制权变更 · 理由', '控制权变更 · 核对状态'])
  const r11 = data.main.find((r) => r[0] === '采购合同A.docx')
  assert.equal(r11[2], '已读')
  assert.equal(r11[3], LONG, '答案单独一列')
  assert.equal(r11[4], '第九条：控股股东变更视为转让，须经乙方同意', '理由单独一列')
  const r14 = data.main.find((r) => r[0] === '扫描合同.pdf')
  assert.equal(r14[2], '扫描件，没有文字层', '读不了的原因写在读取情况里')
  assert.equal(r14.filter((x) => x === '扫描件，没有文字层').length, 1, '不在每个问题列里重复')
  const src = (file, q) => data.src.find((r) => r[0].endsWith(file) && r[1] === q)
  assert.equal(src('采购合同A.docx', '控制权变更')[4], '第九条', 'Word 引文的位置是前文里最近的条款号')
  assert.equal(src('销售合同C.docx', '转让限制')[4], '第 5.1 条', '英文编号段落写成条款标签，不是像数字的文本（film r2 #19）')
  const pdf = src('采购合同B.pdf', '转让限制')
  assert.equal(pdf[4], '第 2 页')
  assert.equal(pdf[5], '未经乙方书面同意，甲方不得转让。', 'PDF 的硬换行接上')
})

test('film r1 #2：插件名、视图名与面板标题在 20 个语种里一致，中文是“表格审阅”', async () => {
  const { readFileSync, readdirSync } = await import('node:fs')
  const dir = new URL('../l10n/', import.meta.url)
  for (const f of readdirSync(dir)) {
    const d = JSON.parse(readFileSync(new URL(f, dir), 'utf8'))
    assert.equal(d['plugin.name'], d['view.main.name'], f)
    assert.equal(d['plugin.name'], d['panel.title'], f)
    if (f === 'zh-CN.json') assert.equal(d['plugin.name'], '表格审阅')
    if (f === 'en-US.json') assert.equal(d['plugin.name'], 'Tabular review')
    assert.ok(!Object.values(d).some((v) => /表格化/.test(v)), f + ' 里还有旧名')
  }
  const man = JSON.parse(readFileSync(new URL('../manifest.json', import.meta.url), 'utf8'))
  assert.equal(man.name, '表格审阅')
  assert.equal(man.contributes.views[0].name, '表格审阅')
  assert.equal(man.version, '0.3.6')
})
