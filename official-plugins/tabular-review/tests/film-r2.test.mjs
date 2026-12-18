// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真机录制第 2 轮（film round 2）的插件问题：加一列的表单被截在窗口外（#14）、保存按钮在失焦时跳走（#12）、
// 筛选后右侧栏停在表外的行（#9）、筛选中改完的行立刻消失 / 运行中行不停插入（#13 / #15）、引文停在半句（#16）、
// 导出菜单的行与格子计数混在一起（#17）、导出的位置像数字、表头与界面不同、列宽（#19），以及设置页标题（#4）、
// 运行前写钱（#5）、OCR 设置按钮（#7）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { M, TPL, openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'

const FILES = [
  { id: '21', path: '05-重大合同/采购/采购合同A.docx' },
  { id: '22', path: '05-重大合同/采购/采购合同B.pdf' },
  { id: '23', path: '05-重大合同/销售/销售合同C.docx' },
  { id: '24', path: '05-重大合同/销售/销售合同D.docx' },
  { id: '25', path: '05-重大合同/扫描件/扫描合同.pdf' }
]
const COLS = [
  { id: 'asg', title: '转让限制', prompt: '能否转让？', type: 'text' },
  { id: 'excl', title: '排他 / 独家', prompt: '有没有排他义务？', type: 'text' },
  { id: 'term', title: '合同期限', prompt: '合同期限？', type: 'date' }
]
const PDF_QUOTE = '甲方逾期付款的，应按日万分之三支付违约金，但违约金总额不超'
const TEXT = {
  21: '第五条 转让\n未经乙方书面同意，甲方不得转让本合同。\n第六条 排他\n乙方为甲方在华东区的独家供应商。',
  22: '第七条 违约责任\n' + PDF_QUOTE + '\n过逾期金额的百分之十。\n第八条 其他',
  23: '4. TERM\nThree years.\n10. ASSIGNMENT\n10.1 Neither Party may assign this Agreement without consent.',
  24: '第三条 转让\n任何一方均可转让。'
}
const q = (text, type, page) => ({ text, locator: Object.assign({ type, quote: text, occurrence: 1 }, page ? { page } : {}), window: 1 })
// 需核对：21 的转让限制、22 的转让限制（value.check）；其余正常
function answer(fid, col) {
  if (col.type === 'date') return { basis: 'clause', verified: true, value: { type: 'date', date: '2027-01-01', text: '2027-01-01', reason: '期限条款' }, quotes: [] }
  if (col.id === 'asg' && fid === '21') return { basis: 'clause', verified: true, value: { type: 'text', text: '须经乙方书面同意', reason: '第五条', check: { note: 'n' } }, quotes: [q('未经乙方书面同意，甲方不得转让本合同。', 'docx')] }
  if (col.id === 'asg' && fid === '22') return { basis: 'clause', verified: true, value: { type: 'text', text: '违约金上限百分之十', reason: '第七条', check: { note: 'n' } }, quotes: [q(PDF_QUOTE, 'pdf', 2)] }
  if (col.id === 'asg' && fid === '23') return { basis: 'clause', verified: true, value: { type: 'text', text: 'Consent required', reason: 'Clause 10.1' }, quotes: [q('Neither Party may assign this Agreement without consent.', 'docx')] }
  if (col.id === 'excl' && fid === '21') return { basis: 'clause', verified: true, value: { type: 'text', text: '乙方独家供应', reason: '第六条' }, quotes: [q('乙方为甲方在华东区的独家供应商。', 'docx')] }
  return { basis: 'silent', verified: true, value: { type: col.type, text: '未约定', reason: '全文已读' }, quotes: [] }
}
const base = (extra) => Object.assign({ files: FILES, cols: COLS, answer, text: (f) => TEXT[f] || '', failures: { 25: 'no_text_layer' } }, extra || {})
const rowIds = (p) => p.qa('tr[data-row]').map((tr) => tr.dataset.row)
const chip = (p, k) => p.q('[data-chip="' + k + '"]')

// ---------------------------------------------------------------- #14
test('film r2 #14：问题栏的「加一列」在栏底，不随问题清单滚动；展开后列名、问题、类型和「加入并运行这一列」都在栏底', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="questions"]').click(); await tick()
  const open = p.q('[data-act="addColOpen"]')
  assert.ok(open && open.closest('.side-foot'), '「加一列」按钮在栏底（.side-foot，flex:none，不在滚动区里）')
  assert.equal(p.q('.side-body #nc-name'), null, '表单不在会被截掉的滚动区里')
  open.click(); await tick()
  for (const sel of ['#nc-name', '#nc-q', '#nc-type', '[data-act="addCol"]']) {
    const el = p.q(sel)
    assert.ok(el, sel)
    assert.ok(el.closest('.side-foot'), sel + ' 在栏底')
    assert.equal(el.closest('.side-body'), null, sel + ' 不在滚动区里')
  }
  assert.equal(p.doc.activeElement, p.q('#nc-name'), '展开后光标在列名框')
  // 轮询重画时输入不丢、表单不收起
  p.q('#nc-name').value = '违约金'; p.q('#nc-name').dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('[data-act="questions"]').click(); p.q('[data-act="questions"]').click(); await tick()
  p.q('[data-act="addColOpen"]').click(); await tick()
  assert.equal(p.q('#nc-name').value, '违约金')
  p.key('Escape'); await tick()
  assert.equal(p.q('#nc-name'), null, 'Esc 收起表单')
  assert.ok(p.q('.side'), '右侧栏还开着')
})

// ---------------------------------------------------------------- #12
test('film r2 #12：修改框里按下「保存」时焦点留在说明框里（不失焦、版面不变）；重画右侧栏不换掉修改框', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('21', 'asg').querySelector('button').click()
  // 原文上下文还在路上时就进入修改：上下文回来会重画右侧栏
  p.q('[data-act="edit"]').click()
  const note = p.q('#ed-note')
  const ans = p.q('#ed-v')
  note.focus()
  note.value = '已核原文第五条'; note.dispatchEvent(new p.w.Event('input', { bubbles: true }))
  note.style.height = '140px' // 用户拉高的说明框
  await tick(40)
  assert.ok(p.state().passages.size > 0)
  assert.equal(p.q('#ed-note'), note, '同一个说明框（大小、光标都不变）')
  assert.equal(p.q('#ed-v'), ans)
  assert.equal(note.style.height, '140px')
  assert.equal(p.doc.activeElement, note)
  const save = p.q('[data-act="saveEdit"]')
  const down = new p.w.MouseEvent('mousedown', { bubbles: true, cancelable: true, button: 0 })
  save.dispatchEvent(down)
  assert.equal(down.defaultPrevented, true, '按下保存不夺走焦点：说明框不失焦，按钮不跳')
  save.click(); await tick(20)
  const rv = p.state().T.rv.get('21:asg')
  assert.equal(rv.state, 'edited')
  assert.equal(rv.note, '已核原文第五条')
})

// ---------------------------------------------------------------- #9
test('film r2 #9：换了筛选，右侧栏不停在表外的行：移到第一行的同一列；一行都没有时关掉', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('23', 'asg').querySelector('button').click(); await tick()
  assert.equal(p.state().panel, 'cell')
  chip(p, 'c:check').click(); await tick()
  assert.deepEqual(rowIds(p), ['21', '22'])
  assert.deepEqual({ ...p.state().sel }, { row: '21', col: 'asg' }, '选中移到筛选后的第一行、同一列')
  assert.match(p.q('.side-head p').textContent, /采购合同A/)
  const s = p.q('#search'); s.value = '不存在'; s.dispatchEvent(new p.w.Event('input', { bubbles: true })); await tick()
  assert.equal(p.state().sel, null)
  assert.equal(p.q('.side'), null, '一行都没有时右侧栏关掉')
})

// ---------------------------------------------------------------- #13 / #15
test('film r2 #13：筛选「需核对」时改完的行留在表里，计数行写「有 1 行有变化」，点「刷新筛选」才拿掉', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  chip(p, 'c:check').click(); await tick()
  assert.deepEqual(rowIds(p), ['21', '22'])
  assert.ok(!/null/.test(p.q('.tr-count').textContent), '没有变化时计数行不多出字')
  p.cell('21', 'asg').querySelector('button').click(); await tick()
  p.q('[data-act="edit"]').click(); await tick()
  p.q('#ed-v').value = '须经乙方事先书面同意'
  p.q('[data-act="saveEdit"]').click(); await tick(30)
  assert.equal(p.state().T.rv.get('21:asg').state, 'edited')
  assert.deepEqual(rowIds(p), ['21', '22'], '刚改的行不消失')
  assert.match(p.q('.tr-count .drift').textContent, /有 1 行有变化/)
  assert.match(p.q('.side-head p').textContent, /采购合同A/, '右侧栏还是这一行')
  p.q('[data-act="refreshView"]').click(); await tick()
  assert.deepEqual(rowIds(p), ['22'])
  assert.equal(p.q('.tr-count .drift'), null)
})

test('film r2 #15：筛选中运行填进新结果时不插入行、不挪动行；只写有几行变化', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  chip(p, 'c:check').click(); await tick()
  assert.deepEqual(rowIds(p), ['21', '22'])
  // 重跑「合同期限」这一列：这次 23、24 的答案没核验上，变成需核对
  host.opts.answer = (fid, col) => (col.id === 'term' && (fid === '23' || fid === '24') ? { basis: 'clause', verified: false, value: { type: 'date', date: '2028-01-01', text: '2028-01-01', reason: 'x' }, quotes: [] } : answer(fid, col))
  host.opts.autoStep = false
  host.opts.filesPerStep = 1
  p.q('[data-colmenu="term"]').click(); await tick()
  p.q('[data-m="rerunCol"]').click()
  await p.until(() => host.calls('extract.start').length === 2)
  for (let i = 0; i < 6; i++) {
    host.step(); await tick(15)
    assert.deepEqual(rowIds(p), ['21', '22'], '运行中每一步都不插入行（第 ' + (i + 1) + ' 步）')
  }
  host.finishAll()
  await p.until(() => !M.isActiveRun(p.state().run))
  await tick(20)
  assert.deepEqual(rowIds(p), ['21', '22'], '运行中不插入行')
  assert.match(p.q('.tr-count .drift').textContent, /有 2 行有变化/)
  p.q('[data-act="refreshView"]').click(); await tick()
  assert.deepEqual(rowIds(p), ['21', '22', '23', '24'])
})

// ---------------------------------------------------------------- #16
test('film r2 #16：PDF 引文停在半句时，右侧栏的原文段落接上硬换行、接到句末', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('22', 'asg').querySelector('button').click()
  await p.until(() => /百分之十/.test((p.q('.passage') || {}).textContent || ''))
  const para = p.q('.passage').textContent
  assert.match(para, /但违约金总额不超过逾期金额的百分之十。/, '整句可见、没有被换行截掉')
  assert.equal(p.q('.passage mark').textContent, PDF_QUOTE, '高亮的仍是引文')
  assert.ok(!/\n/.test(para), 'PDF 的硬换行接上')
})

// ---------------------------------------------------------------- #17
test('film r2 #17：筛选「需核对」时计数写「N 格」，导出菜单写「N 份文件」并带出格子数', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  chip(p, 'c:check').click(); await tick()
  assert.match(chip(p, 'c:check').textContent, /需核对 2 格/)
  p.q('[data-act="export"]').click(); await tick()
  assert.equal(p.q('#menu .mh').textContent, '只导出筛选出的 2 份文件（其中需核对 2 格）')
  p.key('Escape'); chip(p, 'c:check').click(); await tick()
  const s = p.q('#search'); s.value = '销售'; s.dispatchEvent(new p.w.Event('input', { bubbles: true })); await tick()
  p.q('[data-act="export"]').click(); await tick()
  assert.equal(p.q('#menu .mh').textContent, '只导出筛选出的 2 份文件')
})

// ---------------------------------------------------------------- #19
function unzip(bytes) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  const eocd = bytes.length - 22
  const count = view.getUint16(eocd + 10, true)
  let at = view.getUint32(eocd + 16, true)
  const out = {}
  for (let i = 0; i < count; i++) {
    const size = view.getUint32(at + 20, true); const nameLen = view.getUint16(at + 28, true); const offset = view.getUint32(at + 42, true)
    const name = new TextDecoder().decode(bytes.subarray(at + 46, at + 46 + nameLen))
    const localNameLen = view.getUint16(offset + 26, true)
    out[name] = new TextDecoder().decode(bytes.subarray(offset + 30 + localNameLen, offset + 30 + localNameLen + size))
    at += 46 + nameLen
  }
  return out
}
const cellsOf = (xml) => [...xml.matchAll(/<row r="(\d+)">(.*?)<\/row>/g)].map((m) => [...m[2].matchAll(/<t xml:space="preserve">(.*?)<\/t>/g)].map((x) => x[1]))
const widthsOf = (xml) => [...xml.matchAll(/<col min="\d+" max="\d+" width="([\d.]+)"/g)].map((m) => +m[1])

test('film r2 #19：Excel 的位置写「第 10.1 条」不写成像数字的文本；表头与界面列名逐字相同；文件列不占半屏、答案列读得下', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  let bytes = null
  const call = host.call
  host.call = async (m, prm) => { if (m === 'files.download') bytes = prm.data; return call(m, prm) }
  p.q('[data-act="export"]').click(); await tick()
  p.q('[data-m="ex"][data-f="xlsx"]').click()
  await p.until(() => bytes)
  const files = unzip(bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes))
  const main = cellsOf(files['xl/worksheets/sheet1.xml'])
  const src = cellsOf(files['xl/worksheets/sheet2.xml'])
  const shown = p.qa('th[data-col] .th-btn span').map((s) => s.textContent)
  assert.deepEqual([main[0][3], main[0][6], main[0][9]], shown, '表头与界面列名逐字相同')
  assert.equal(main[0][6], '排他 / 独家')
  const where = src.slice(1).map((r) => r[4])
  assert.ok(where.includes('第 10.1 条'), '英文编号段落写成条款标签：' + where.join(','))
  assert.ok(where.includes('第五条'))
  assert.ok(!where.some((w) => /^\d+(\.\d+)*$/.test(w)), '没有像数字的位置')
  const w1 = widthsOf(files['xl/worksheets/sheet1.xml'])
  assert.ok(w1[0] <= 32, '文件列 ' + w1[0])
  assert.ok(w1[3] >= 30, '文字答案列 ' + w1[3])
  // 英文界面：Clause 10.1
  const en = (k, prm) => p.w.AWD_TR_L10N['en-US'][k].replace(/\{(\w+)\}/g, (m, x) => (prm && prm[x] != null ? prm[x] : m))
  assert.equal(M.whereText({ clause: '10.1' }, en), 'Clause 10.1')
  assert.equal(M.whereText({ clause: 'Section 9.1' }, en), 'Section 9.1')
  assert.equal(M.whereText({ page: 3 }, en), 'Page 3')
})

test('film r2 #19：模板列名不用全角斜杠（界面与 Excel 里看上去一样）', () => {
  for (const f of ['zh-CN', 'zh-TW', 'ja-JP']) {
    const d = JSON.parse(readFileSync(new URL('../l10n/' + f + '.json', import.meta.url), 'utf8'))
    Object.keys(d).filter((k) => /^panel\.tpl\..+\.title$/.test(k)).forEach((k) => assert.ok(!/／/.test(d[k]), f + ' ' + k + ' = ' + d[k]))
  }
  assert.ok(TPL.TEMPLATES.length > 0)
})

// ---------------------------------------------------------------- #4 / #5 / #7
test('film r2 #4 / #5：设置页有标题和一句说明；宿主有 extract.estimate 时运行前就写钱', async (t) => {
  const host = await seededHost(base({ cols: undefined }))
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.equal(p.q('.setup-h h1').textContent, '新建审阅表')
  assert.match(p.q('.setup-h p').textContent, /AI 逐份读完/)
  p.q('input[data-sall]').click(); await tick()
  assert.match(p.q('.setup-foot .est').textContent, /开始后显示预计花费/, '宿主回复前先用插件自己的估算')
  await p.until(() => /US\$/.test(p.q('.setup-foot .est').textContent), 2000)
  const est = host.calls('extract.estimate').pop()
  assert.equal(est.params.fileIds.length, 5)
  assert.ok(est.params.columns.length > 0)
  assert.match(p.q('.setup-foot .est').textContent, /5 份 · \d+ 列 · 约 5 次 AI 调用，约 US\$0\.\d+，约 1 分钟/)
})

test('film r2 #5：老宿主没有 extract.estimate 时保持原来的说法，不再问', async (t) => {
  const host = await seededHost(base({ cols: undefined, unknown: ['extract.estimate'] }))
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('input[data-sall]').click(); await tick()
  await new Promise((r) => setTimeout(r, 400)); await tick()
  assert.match(p.q('.setup-foot .est').textContent, /开始后显示预计花费/)
  p.q('[data-tpl="loan"]') && p.q('[data-tpl="loan"]').click(); await tick()
  await new Promise((r) => setTimeout(r, 400)); await tick()
  assert.equal(host.calls('extract.estimate').length, 1, 'unknown_method 之后不再问')
})

test('film r2 #7：扫描件 OCR 没开时给「打开 OCR 设置」，调 ui.openSettings {section:"ocr"}；老宿主收起按钮只留说明', async (t) => {
  const host = await seededHost(base())
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const row = p.q('tr[data-row="25"] td.rowmsg')
  const btn = row.querySelector('[data-act="openOcr"]')
  assert.equal(btn.textContent, '打开 OCR 设置')
  btn.click(); await tick()
  assert.deepEqual(host.calls('ui.openSettings').map((c) => c.params), [{ section: 'ocr' }])
  row.click(); await tick()
  assert.ok(p.q('.side-foot [data-act="openOcr"]'), '右侧栏也有')

  const old = await seededHost(base({ unknown: ['ui.openSettings'] }))
  await runAll(old, COLS, FILES)
  const p2 = await openPanel(old)
  t.after(() => p2.close())
  p2.q('tr[data-row="25"] [data-act="openOcr"]').click(); await tick(20)
  assert.equal(p2.q('[data-act="openOcr"]'), null, '老宿主：按钮收起')
  assert.match(p2.q('tr[data-row="25"] td.rowmsg').textContent, /在设置里开启扫描件识别（OCR）后可以重读/)
  assert.match(p2.q('#toast').textContent, /在设置里开启扫描件识别（OCR）/)
})
