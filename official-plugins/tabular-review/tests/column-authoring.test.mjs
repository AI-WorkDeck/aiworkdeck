// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Item 410 (dev-board#2574, P1-3 / P2-2) 端到端与模型单测：
// 1. 引导式建列（AI 建议列）+ 一键优化问法（Improve Prompt + 撤销优化）
// 2. 自定义枚举（choice）芯片编辑器、日期/金额显示格式（表格与 Excel 导出一致）、人工输入列（跳过 AI + 供下游依赖列读取）
// 3. 全表审阅指令（tableInstructions 注入 + 改指令即标待重跑）与逐列输出语言（outputLanguage）
// 4. 保存、管理与安全套用团队模板（存为模板 / 新建表团队模板页签 / 已有表无损合并）
// 5. en-US 零中文残留与 ar-SA RTL 校验
import test from 'node:test'
import assert from 'node:assert/strict'
import { M, hostHash, openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'

const FILES = [
  { id: '1', path: '01-核心合同/供货协议.docx', name: '供货协议.docx', size: 12000 },
  { id: '2', path: '01-核心合同/许可协议.docx', name: '许可协议.docx', size: 9500 }
]

test('model：promptHash 与宿主逐字节一致（含 outputLanguage 与 tableInstructions），且格式不影响哈希', () => {
  const base = { id: 'coc', title: '控制权变更', prompt: '是否需要同意？', type: 'choice', choices: ['需书面同意', '仅需通知'] }
  assert.equal(M.promptHash(base), hostHash(base))
  assert.equal(M.promptHash(base, ''), hostHash(base, ''))

  const withLang = Object.assign({}, base, { outputLanguage: 'en-US' })
  assert.equal(M.promptHash(withLang), hostHash(withLang))
  assert.notEqual(M.promptHash(withLang), M.promptHash(base))

  const withInst = M.promptHash(base, '买方视角；阈值 500 万元')
  assert.equal(withInst, hostHash(base, '买方视角；阈值 500 万元'))
  assert.notEqual(withInst, M.promptHash(base))

  const dIso = { id: 'd', title: '到期日', prompt: '合同到期日', type: 'date', dateFormat: 'iso' }
  const dZh = { id: 'd', title: '到期日', prompt: '合同到期日', type: 'date', dateFormat: 'zh' }
  assert.equal(M.promptHash(dIso), M.promptHash(dZh))
})

test('model：日期与金额格式在表格显示与 Excel 导出完全一致', () => {
  const t = (k) => ({ 'panel.fmt.wanUnit': '万', 'panel.v.none': '未约定', 'panel.cc.todo': '待确认', 'panel.cc.pending': '待运行', 'panel.cc.nores': '无结果', 'panel.fc.read': '已读', 'panel.export.file': '文件', 'panel.export.folder': '文件夹', 'panel.export.fileStatus': '读取情况', 'panel.export.reason': '理由', 'panel.export.status': '状态', 'panel.export.question': '问题', 'panel.export.answer': '答案', 'panel.export.where': '位置', 'panel.export.quote': '引文' }[k] || k)
  assert.equal(M.formatDateValue('2026-03-05', '2026年3月5日', 'iso'), '2026-03-05')
  assert.equal(M.formatDateValue('2026-03-05', '', 'zh'), '2026年3月5日')
  assert.equal(M.formatDateValue('2026-03', '', 'zh'), '2026年3月')

  assert.equal(M.formatAmountValue({ value: '5000000', currency: 'CNY' }, '人民币500万元', 'original', t), '人民币500万元')
  assert.equal(M.formatAmountValue({ value: '5000000', currency: 'CNY' }, '人民币500万元', 'wan', t), 'CNY 500万')
  assert.equal(M.formatAmountValue({ value: '5000000', currency: 'CNY' }, '人民币500万元', 'currency', t), 'CNY 5,000,000')
  assert.equal(M.formatAmountValue({ value: '1250000.5', currency: 'USD' }, '$1,250,000.50', 'currency', t), 'USD 1,250,000.50')

  const cols = [
    { id: 'dt', title: '到期日', prompt: '到期日', type: 'date', dateFormat: 'zh', order: 0 },
    { id: 'amt', title: '赔偿上限', prompt: '上限', type: 'amount', amountFormat: 'wan', order: 1 }
  ]
  const rows = [{ fileId: '1', pathAtAdd: 'a.docx', order: 0 }]
  const cells = new Map([
    ['1:dt', { fileId: '1', columnId: 'dt', basis: 'clause', verified: true, value: { type: 'date', date: '2027-06-15', text: '2027-06-15' }, quotes: [] }],
    ['1:amt', { fileId: '1', columnId: 'amt', basis: 'clause', verified: true, value: { type: 'amount', amount: { value: '8000000', currency: 'CNY' }, text: '人民币800万元' }, quotes: [] }]
  ])
  const ctx = { files: new Map([['1', { id: '1', name: 'a.docx', path: 'a.docx' }]]), cells, cols, rows, rv: new Map(), run: null, runFiles: new Map() }
  assert.equal(M.cellInfo(rows[0], cols[0], ctx, t).d.text, '2027年6月15日')
  assert.equal(M.cellInfo(rows[0], cols[1], ctx, t).d.text, 'CNY 800万')
  const exp = M.exportRows(ctx, rows, t)
  assert.equal(exp.main[1][3], '2027年6月15日')
  assert.equal(exp.main[1][6], 'CNY 800万')
})

test('model：mergeTemplateColumns 保留既有列并安全重映射冲突 ID 与内部依赖', () => {
  const existing = [{ id: 'coc', title: '旧控制权列', prompt: '旧问法', type: 'text', order: 0 }]
  const tplCols = [
    { id: 'coc', title: '新控制权列', prompt: '新问法', type: 'choice', choices: ['需同意', '无限制'] },
    { id: 'follow', title: '后续后果', prompt: '违约后果', type: 'text', dependsOnColumnIds: ['coc'] }
  ]
  const merged = M.mergeTemplateColumns(existing, tplCols)
  assert.equal(merged.cols.length, 3)
  assert.equal(merged.cols[0].title, '旧控制权列')
  assert.notEqual(merged.added[0].id, 'coc')
  assert.deepEqual(merged.added[1].dependsOnColumnIds, [merged.added[0].id])
})

test('面板 E2E：引导式建列（AI 建议列）生成、勾选并插入运行，同时应用全表审阅指令', async (t) => {
  const cols = [{ id: 'law', title: '适用法律', prompt: '合同适用哪国法律？', type: 'text' }]
  const host = await seededHost({ files: FILES, cols })
  await runAll(host, cols, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())

  p.q('[data-act="questions"]').click()
  await tick()
  p.q('[data-act="openGuided"]').click()
  await tick()

  const goalEl = p.q('#guided-goal')
  assert.ok(goalEl, '引导式建列输入框存在')
  goalEl.value = '买方视角做跨境并购重大合同尽调，重点看交割风险与排他限制'
  goalEl.dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('[data-act="guidedSuggest"]').click()
  await p.until(() => p.qa('.guided-item').length === 3)

  assert.ok(p.q('.guided-inst-card'), '展示建议的全表审阅指令')
  // 取消勾选第 3 列，保留前 2 列
  const cb2 = p.q('input[data-guidedcheck="2"]')
  cb2.checked = false
  cb2.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  await tick()

  p.q('[data-act="guidedApply"]').click()
  await p.until(() => p.state().T.cols.length === 3)
  assert.equal(p.state().T.meta.tableInstructions, '买方视角审阅，重点识别交割前置障碍与排他限制。')
  const starts = host.calls('extract.start')
  const lastStart = starts[starts.length - 1].params
  assert.equal(lastStart.tableInstructions, '买方视角审阅，重点识别交割前置障碍与排他限制。')
  assert.equal(lastStart.columns.length, 2)
  assert.equal(lastStart.columns[0].type, 'choice')
  assert.deepEqual(lastStart.columns[0].choices, ['需书面同意', '仅需通知', '无限制', '未约定'])
})

test('面板 E2E：一键优化问法（Improve Prompt）+ 撤销优化（Revert）与自定义枚举芯片编辑', async (t) => {
  const cols = [{ id: 'law', title: '适用法律', prompt: '合同适用哪国法律？', type: 'text' }]
  const host = await seededHost({ files: FILES, cols })
  await runAll(host, cols, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())

  p.q('[data-act="questions"]').click()
  await tick()
  p.q('[data-act="addColOpen"]').click()
  await tick()

  // 选择自定义枚举类型
  const typeSel = p.q('#nc-type')
  typeSel.value = 'choice'
  typeSel.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  await tick()

  p.q('#nc-name').value = '控制权变更'
  p.q('#nc-name').dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('#nc-q').value = '控制权变更'
  p.q('#nc-q').dispatchEvent(new p.w.Event('input', { bubbles: true }))

  // 点击一键优化问法
  p.q('[data-act="improvePrompt"]').click()
  await p.until(() => p.q('[data-act="revertImprove"]') != null)
  assert.ok(p.q('#nc-q').value.includes('事先书面同意'), '问法已优化为精准法律指令')

  // 点击撤销优化，恢复原粗略词组
  p.q('[data-act="revertImprove"]').click()
  await tick()
  assert.equal(p.q('#nc-q').value, '控制权变更')
  assert.equal(p.q('[data-act="revertImprove"]'), null)

  // 批量输入枚举选项（斜杠分隔）
  const chIn = p.q('#nc-choice-in')
  chIn.value = '需书面同意 / 仅需通知 / 无限制 / 未约定'
  chIn.dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('[data-act="choiceAdd"]').click()
  await tick()
  assert.equal(p.qa('.choice-chip').length, 4)

  // 展开高级设置并设置输出语言为 en-US
  p.q('[data-act="toggleAdvCol"]').click()
  await tick()
  const langSel = p.q('#nc-lang')
  langSel.value = 'en-US'
  langSel.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  await tick()

  p.q('[data-act="addCol"]').click()
  await p.until(() => p.state().T.cols.length === 2)
  const added = p.state().T.cols[1]
  assert.equal(added.type, 'choice')
  assert.deepEqual([...added.choices], ['需书面同意', '仅需通知', '无限制', '未约定'])
  assert.equal(added.outputLanguage, 'en-US')
})

test('面板 E2E：人工输入列跳过 AI 抽取、律师直接录入并驱动下游依赖列', async (t) => {
  const cols = [{ id: 'law', title: '适用法律', prompt: '合同适用法律', type: 'text' }]
  const host = await seededHost({ files: FILES, cols })
  await runAll(host, cols, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())

  const beforeStarts = host.calls('extract.start').length
  p.q('[data-act="questions"]').click()
  await tick()
  p.q('[data-act="addColOpen"]').click()
  await tick()

  p.q('#nc-type').value = 'manual'
  p.q('#nc-type').dispatchEvent(new p.w.Event('change', { bubbles: true }))
  await tick()
  assert.equal(p.q('#nc-q'), null, '人工输入列不要求填写 AI 问题')
  p.q('#nc-name').value = '买方重要性评级'
  p.q('#nc-name').dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('[data-act="addCol"]').click()
  await tick(30)

  assert.equal(p.state().T.cols.length, 2)
  assert.equal(host.calls('extract.start').length, beforeStarts, '新增人工输入列不触发 AI 运行')
  const manualColId = p.state().T.cols[1].id

  // 点进第 1 行的人工输入格，直接录入上下文
  p.cell('1', manualColId).querySelector('button').click()
  await tick()
  const vEl = p.q('#ed-v')
  assert.ok(vEl, '人工列侧栏直接显示输入框')
  vEl.value = '核心合同'
  vEl.dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('[data-act="saveEdit"]').click()
  await tick(30)
  assert.ok(p.cell('1', manualColId).textContent.includes('核心合同'))

  // 新增一个依赖该人工列的 AI 列，验证 extract.start 携带 dependencyValues
  p.q('[data-act="questions"]').click()
  await tick()
  p.q('[data-act="addColOpen"]').click()
  await tick()
  p.q('#nc-name').value = '交割风险评估'
  p.q('#nc-name').dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('#nc-q').value = '结合合同重要性评级，判断是否存在交割障碍。'
  p.q('#nc-q').dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('[data-act="toggleAdvCol"]').click()
  await tick()
  const depCb = p.q('input[data-dep="nc"][value="' + manualColId + '"]')
  assert.ok(depCb, '人工输入列可作为下游依赖列勾选')
  depCb.checked = true
  depCb.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  p.q('[data-act="addCol"]').click()
  await p.until(() => host.calls('extract.start').length === beforeStarts + 1)

  const req = host.calls('extract.start')[beforeStarts].params
  assert.equal(req.dependencyValues['1'][manualColId].text, '核心合同')
  assert.equal(req.dependencyValues['1'][manualColId].title, '买方重要性评级')
})

test('面板 E2E：修改全表审阅指令使旧格标为待重跑，并可保存与套用团队模板（无损合并 + 新建表选用）', async (t) => {
  const cols = [
    { id: 'coc', title: '控制权变更', prompt: '是否需要书面同意？', type: 'choice', choices: ['需书面同意', '仅需通知'] },
    { id: 'tier', title: '重要性评级', prompt: '', type: 'manual' }
  ]
  const host = await seededHost({ files: FILES, cols })
  await runAll(host, [cols[0]], FILES)
  const p = await openPanel(host)
  t.after(() => p.close())

  // 修改全表审阅指令
  p.q('[data-act="questions"]').click()
  await tick()
  p.q('[data-act="toggleTableInst"]').click()
  await tick()
  const instEl = p.q('#tbl-tinst')
  instEl.value = '买方视角；重要性阈值 500 万元；截至 2026-12-31'
  instEl.dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('[data-act="saveTableInst"]').click()
  await tick(30)

  assert.equal(p.state().T.meta.tableInstructions, '买方视角；重要性阈值 500 万元；截至 2026-12-31')
  assert.ok(p.cell('1', 'coc').classList.contains('c-stale'), '修改全表审阅指令后已有未锁定格应标为待重跑')

  // 存为团队模板
  p.q('[data-act="tables"]').click()
  await tick()
  p.q('[data-m="saveTemplate"]').click()
  await tick(30)
  p.q('#tpl-name').value = '并购买方标准模板'
  p.q('#tpl-name').dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('#tpl-desc').value = '用于跨境重大合同尽调'
  p.q('#tpl-desc').dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('[data-act="tplSaveSubmit"]').click()
  await p.until(() => p.state().teamTemplates.length === 1)
  assert.equal(p.state().teamTemplates[0].name, '并购买方标准模板')
  assert.equal(p.state().teamTemplates[0].tableInstructions, '买方视角；重要性阈值 500 万元；截至 2026-12-31')

  // 套用到当前表：无损追加（不删除原列）
  p.q('[data-act="tplApplyToTable"]').click()
  await tick(30)
  assert.equal(p.state().T.cols.length, 4, '套用模板应保留原有 2 列并安全新增 2 列')

  // 进入新建审阅表 → 团队模板页签选用
  p.q('[data-act="tables"]').click()
  await tick()
  p.q('[data-m="newTable"]').click()
  await tick(30)
  p.q('[data-tpltab="team"]').click()
  await tick(20)
  p.q('[data-teamtpl]').click()
  await tick(20)
  assert.equal(p.state().setup.cols.length, 2)
  assert.equal(p.state().setup.tableInstructions, '买方视角；重要性阈值 500 万元；截至 2026-12-31')
})

test('国际化与 RTL：en-US 新增界面零中文残留，ar-SA 切换为 dir=rtl', async (t) => {
  const cols = [{ id: 'c1', title: 'Change of Control', prompt: 'Consent required?', type: 'choice', choices: ['Consent', 'Notice'] }]
  const host = await seededHost({ files: [{ id: '1', path: 'Contract_A.docx', name: 'Contract_A.docx', size: 1000 }], cols })
  await host.call('docs.rename', { id: host.tableId, name: 'Material Contracts' })
  await runAll(host, cols, [{ id: '1', path: 'Contract_A.docx', name: 'Contract_A.docx', size: 1000 }])
  const p = await openPanel(host, { language: 'en-US' })
  t.after(() => p.close())

  p.q('[data-act="questions"]').click()
  await tick()
  p.q('[data-act="openGuided"]').click()
  await tick()
  assert.equal(/[\u4e00-\u9fff]/.test(p.q('.side').textContent), false, 'en-US Guided Builder 不含任何中文字符')

  p.q('[data-act="closeSide"]').click()
  await tick()
  p.q('[data-act="questions"]').click()
  await tick()
  p.q('[data-act="openTemplates"]').click()
  await tick(20)
  assert.equal(/[\u4e00-\u9fff]/.test(p.q('.side').textContent), false, 'en-US Templates 侧栏不含任何中文字符')

  const pAr = await openPanel(host, { language: 'ar-SA' })
  t.after(() => pAr.close())
  assert.equal(pAr.doc.documentElement.dir, 'rtl')
})

test('回归（Round-1 复核）：金额 wan 编辑往返不缩水、按基础单位排序、yesno 按列输出语言显示与导出', async (t) => {
  const tEn = (k) => ({ 'panel.fmt.wanUnit': ' x10k', 'panel.v.yes': 'Yes', 'panel.v.no': 'No', 'panel.v.none': 'Not stated', 'panel.cc.todo': 'To confirm', 'panel.cc.edited': 'Edited', 'panel.fc.read': 'Read', 'panel.export.file': 'File', 'panel.export.folder': 'Folder', 'panel.export.fileStatus': 'Status', 'panel.export.reason': 'Reason', 'panel.export.status': 'Review', 'panel.export.question': 'Question', 'panel.export.answer': 'Answer', 'panel.export.where': 'Where', 'panel.export.quote': 'Quote' }[k] || k)
  const tZh = (k) => ({ 'panel.fmt.wanUnit': '万', 'panel.v.yes': '是', 'panel.v.no': '否', 'panel.v.none': '未约定', 'panel.cc.todo': '待确认', 'panel.cc.edited': '已修改', 'panel.fc.read': '已读', 'panel.export.file': '文件', 'panel.export.folder': '文件夹', 'panel.export.fileStatus': '读取情况', 'panel.export.reason': '理由', 'panel.export.status': '状态', 'panel.export.question': '问题', 'panel.export.answer': '答案', 'panel.export.where': '位置', 'panel.export.quote': '引文' }[k] || k)

  // 1. parseAmountParts 识别 en-US 的 x10k 与 ko-KR 的 만，防止二次格式化除以 10000
  assert.equal(M.parseAmountParts(null, 'CNY 200 x10k').num, 2000000)
  assert.equal(M.parseAmountParts(null, 'CNY 200만').num, 2000000)
  assert.equal(M.formatAmountValue(null, 'CNY 200 x10k', 'wan', tEn), 'CNY 200 x10k')

  // 2. 排序按基础单位比较：律师修改的 CNY 200万（2,000,000）应排在 AI 抽取的 100,000 之前（降序）
  const amtCol = { id: 'amt', title: 'Cap', prompt: 'Liability cap', type: 'amount', amountFormat: 'wan', order: 0 }
  const rows = [
    { fileId: '1', pathAtAdd: 'a.docx', order: 0 },
    { fileId: '2', pathAtAdd: 'b.docx', order: 1 }
  ]
  const ctxSort = {
    files: new Map([['1', { id: '1', name: 'a.docx', path: 'a.docx' }], ['2', { id: '2', name: 'b.docx', path: 'b.docx' }]]),
    cols: [amtCol],
    rows,
    cells: new Map([
      ['1:amt', { fileId: '1', columnId: 'amt', basis: 'clause', verified: true, value: { type: 'amount', amount: { value: '100000', currency: 'CNY' }, text: 'CNY 100,000' }, quotes: [] }],
      ['2:amt', { fileId: '2', columnId: 'amt', basis: 'clause', verified: true, value: { type: 'amount', amount: { value: '50000', currency: 'CNY' }, text: 'CNY 50,000' }, quotes: [] }]
    ]),
    rv: new Map([['2:amt', { state: 'edited', value: 'CNY 200万', note: '' }]]),
    run: null,
    runFiles: new Map()
  }
  const sorted = M.visibleRows(ctxSort, { sort: { col: 'amt', dir: 'desc' } }, tZh, 'zh-CN')
  assert.equal(sorted[0].fileId, '2', '已编辑的 CNY 200万（2,000,000）降序应排在 100,000 之前')

  // 3. yesno 列设置了每列输出语言 en-US 时，中文界面与 Excel 导出均展示 Yes 而非「是」
  const ynCol = { id: 'yn', title: '需同意', prompt: '是否需要同意？', type: 'yesno', outputLanguage: 'en-US', order: 0 }
  const ctxYn = {
    files: new Map([['1', { id: '1', name: 'a.docx', path: 'a.docx' }]]),
    cols: [ynCol],
    rows: [rows[0]],
    cells: new Map([['1:yn', { fileId: '1', columnId: 'yn', basis: 'clause', verified: true, value: { type: 'yesno', bool: true, text: 'Yes', reason: 'Written consent required.' }, quotes: [] }]]),
    rv: new Map(),
    run: null,
    runFiles: new Map()
  }
  const ynInfo = M.cellInfo(rows[0], ynCol, ctxYn, tZh)
  assert.equal(ynInfo.d.text, 'Yes')
  assert.equal(ynInfo.d.short, 'yes')
  const ynExp = M.exportRows(ctxYn, [rows[0]], tZh)
  assert.equal(ynExp.main[1][3], 'Yes')

  // 4. 面板端 en-US 编辑 wan 格式金额格，输入框载入原值而非缩放串，保存后不缩水
  const cols = [{ id: 'cap', title: 'Liability Cap', prompt: 'Liability cap?', type: 'amount', amountFormat: 'wan' }]
  const host = await seededHost({
    files: [FILES[0]],
    cols,
    answer: () => ({ value: { type: 'amount', amount: { value: '2000000', currency: 'CNY' }, text: 'CNY 2,000,000' }, quotes: [{ text: 'CNY 2,000,000', where: 'Clause 5' }] })
  })
  await runAll(host, cols, [FILES[0]])
  const p = await openPanel(host, { language: 'en-US' })
  t.after(() => p.close())
  p.cell('1', 'cap').querySelector('button').click()
  await tick()
  p.q('[data-act="edit"]').click()
  await tick()
  assert.equal(p.q('#ed-v').value, 'CNY 2,000,000', '金额编辑框应载入未缩放原值')
  p.q('[data-act="saveEdit"]').click()
  await tick(30)
  assert.ok(p.cell('1', 'cap').textContent.includes('CNY 200 x10k'), '保存后仍保持 CNY 200 x10k 不缩水')
})

test('回归（Round-1 复核）：清空人工列标脏下游依赖列、setup 展开高级设置、优化问法切换列丢弃旧响应', async (t) => {
  const cols = [
    { id: 'tier', title: '重要性评级', prompt: '', type: 'manual' },
    { id: 'risk', title: '交割风险', prompt: '判断交割风险', type: 'text', dependsOnColumnIds: ['tier'] },
    { id: 'law', title: '适用法律', prompt: '合同适用法律', type: 'text' }
  ]
  let resolveSlowImprove = null
  const host = await seededHost({
    files: [FILES[0]],
    cols,
    improvePrompt: () => new Promise((resolve) => {
      resolveSlowImprove = () => resolve({ prompt: '来自旧列的迟到优化问法' })
    })
  })
  // 先录入人工列，再跑下游 AI 列（携带 dependencyValues，使 risk 产出真实答案）
  await host.call('docs.patch', { id: host.tableId, set: { 'rv:1:tier': { state: 'edited', value: '核心合同', at: '2026-01-01T00:00:00.000Z', editSeq: 0 } } })
  await runAll(host, [cols[1], cols[2]], [FILES[0]], {
    dependencyValues: { '1': { tier: { basis: 'clause', title: '重要性评级', text: '核心合同' } } }
  })
  const p = await openPanel(host)
  t.after(() => p.close())

  // 1. 清空人工列后，下游依赖列 risk 应立即标为 c-stale
  assert.equal(p.cell('1', 'risk').classList.contains('c-stale'), false)
  p.cell('1', 'tier').querySelector('button').click()
  await tick()
  p.q('[data-act="clearManual"]').click()
  await tick(30)
  assert.ok(p.cell('1', 'risk').classList.contains('c-stale'), '清空人工输入列后下游依赖格应标为待重跑')

  // 2. 优化问法进行中切换到另一列，迟到响应应被丢弃，不覆盖目标列问法
  p.q('[data-act="questions"]').click()
  await tick()
  p.q('[data-act="editQ"][data-col="risk"]').click()
  await tick()
  p.q('[data-act="improvePrompt"]').click()
  await tick(10)
  p.q('[data-act="editQ"][data-col="law"]').click()
  await tick(10)
  assert.ok(resolveSlowImprove, '已触发异步优化请求')
  resolveSlowImprove()
  await tick(30)
  assert.equal(p.q('#eq-q').value, '合同适用法律', '旧列迟到的优化结果不得覆盖当前正在编辑的列')

  // 3. 新建表（setup）阶段点击高级设置应正确展开并渲染输出语言选择器
  p.q('[data-act="tables"]').click()
  await tick()
  p.q('[data-m="newTable"]').click()
  await tick(30)
  p.q('[data-act="setupAddOpen"]').click()
  await tick(20)
  assert.equal(p.q('#nc-lang'), null)
  p.q('[data-act="toggleAdvCol"]').click()
  await tick(20)
  assert.ok(p.q('#nc-lang'), 'setup 阶段点击高级设置后应展开输出语言选择器')
})

test('回归（Round-2 复核）：人工列跨行草稿隔离、复合金额保留原文、读取失败行保留人工列、已编辑日期切回 ISO', async (t) => {
  const tZh = (k) => ({ 'panel.fmt.wanUnit': '万', 'panel.v.none': '未约定', 'panel.cc.edited': '已修改', 'panel.fc.read': '已读', 'panel.export.file': '文件', 'panel.export.folder': '文件夹', 'panel.export.fileStatus': '读取情况', 'panel.export.reason': '理由', 'panel.export.status': '状态', 'panel.export.question': '问题', 'panel.export.answer': '答案', 'panel.export.where': '位置', 'panel.export.quote': '引文' }[k] || k)

  // 1. 复合金额区间 / 百分比不得截断成第一个数字
  assert.equal(M.parseAmountParts(null, 'USD 1,000–2,000'), null)
  assert.equal(M.parseAmountParts(null, 'CNY 5% of annual revenue'), null)
  assert.equal(M.formatAmountValue(null, 'USD 1,000–2,000', 'currency', tZh), 'USD 1,000–2,000')
  assert.equal(M.formatAmountValue(null, 'CNY 5% of annual revenue', 'wan', tZh), 'CNY 5% of annual revenue')

  // 2. 律师已修改的中文日期切回 ISO 格式后，表格显示与 Excel 导出均切回 YYYY-MM-DD；自由文本保持原样
  const dtCol = { id: 'dt', title: '到期日', prompt: '合同到期日', type: 'date', dateFormat: 'iso', order: 0 }
  const rows = [
    { fileId: '1', pathAtAdd: 'a.docx', order: 0 },
    { fileId: '2', pathAtAdd: 'b.docx', order: 1 }
  ]
  const ctxDt = {
    files: new Map([['1', { id: '1', name: 'a.docx', path: 'a.docx' }], ['2', { id: '2', name: 'b.docx', path: 'b.docx' }]]),
    cols: [dtCol],
    rows,
    cells: new Map(),
    rv: new Map([
      ['1:dt', { state: 'edited', value: '2027年6月15日', note: '' }],
      ['2:dt', { state: 'edited', value: '2027年6月15日前完成交割', note: '' }]
    ]),
    run: null,
    runFiles: new Map()
  }
  assert.equal(M.cellInfo(rows[0], dtCol, ctxDt, tZh).d.text, '2027-06-15')
  assert.equal(M.cellInfo(rows[1], dtCol, ctxDt, tZh).d.text, '2027年6月15日前完成交割')
  assert.equal(M.exportRows(ctxDt, rows, tZh).main[1][3], '2027-06-15')

  // 3. 人工列跨行编辑草稿隔离 + 读取失败行（no_text_layer）仍显示并允许编辑非首列人工列
  const cols = [
    { id: 'law', title: '适用法律', prompt: '合同适用法律', type: 'text' },
    { id: 'tier', title: '重要性评级', prompt: '', type: 'manual' }
  ]
  const host = await seededHost({ files: FILES, cols, failures: { '2': 'no_text_layer' } })
  await host.call('docs.patch', {
    id: host.tableId,
    set: {
      'rv:1:tier': { state: 'edited', value: 'FIRST', at: '2026-01-01T00:00:00.000Z', editSeq: 0 },
      'rv:2:tier': { state: 'edited', value: 'SECOND', at: '2026-01-01T00:00:00.000Z', editSeq: 0 }
    }
  })
  await runAll(host, [cols[0]], FILES)
  const p = await openPanel(host)
  t.after(() => p.close())

  // 第 2 行是读取失败的扫描件，但第 2 列（人工列）仍必须正常渲染并显示 SECOND
  const badRowManual = p.cell('2', 'tier')
  assert.ok(badRowManual, '读取失败行仍应渲染非首列人工列')
  assert.ok(badRowManual.textContent.includes('SECOND'), '读取失败行已保存的人工值不得消失')

  // 编辑并保存第 1 行人工值后切到第 2 行，输入框必须显示 SECOND 而非 FIRST
  p.cell('1', 'tier').querySelector('button').click()
  await tick()
  assert.equal(p.q('#ed-v').value, 'FIRST')
  p.q('#ed-v').value = 'FIRST_UPDATED'
  p.q('#ed-v').dispatchEvent(new p.w.Event('input', { bubbles: true }))
  p.q('[data-act="saveEdit"]').click()
  await tick(30)

  p.cell('2', 'tier').querySelector('button').click()
  await tick()
  assert.equal(p.q('#ed-v').value, 'SECOND', '切换到第 2 行人工列时不得残留第 1 行草稿')
})
