// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// P1-6 回归与无头浏览器测试：Column View（单列审阅）与 Show Verification（核验热图视图）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { readFileSync, readdirSync, mkdirSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { M, seededHost, runAll, openPanel, tick } from './lib/panel-env.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const pluginRoot = path.resolve(here, '..')
const repoRoot = path.resolve(pluginRoot, '../..')
const require = createRequire(import.meta.url)
const CV = require('../web/column-view.js')
const CHROME = process.env.CHROME_PATH

const REQUIRED_KEYS = [
  'panel.view.grid',
  'panel.view.column',
  'panel.view.switcher',
  'panel.verify.toggle',
  'panel.verify.toggleTip',
  'panel.colView.menuOpen',
  'panel.colView.selectCol',
  'panel.colView.filterAll',
  'panel.colView.filterUnverified',
  'panel.colView.filterCheck',
  'panel.colView.progress',
  'panel.colView.nextUnverified',
  'panel.colView.nextUnverifiedN',
  'panel.colView.allDone',
  'panel.colView.confirmNext',
  'panel.colView.emptyFilter',
  'panel.colView.showAll',
  'panel.colView.backGrid',
  'panel.colView.memberSource',
  'panel.colView.pos'
]

test('P1-6 l10n：全部 20 语种均包含 Column View 与 Show Verification 完整词条且占位符一致', () => {
  const dir = path.join(pluginRoot, 'l10n')
  const files = readdirSync(dir).filter((f) => f.endsWith('.json')).sort()
  assert.equal(files.length, 20, '应为 20 种语种')
  const zh = JSON.parse(readFileSync(path.join(dir, 'zh-CN.json'), 'utf8'))
  const ph = (s) => [...String(s).matchAll(/\{(\w+)\}/g)].map((m) => m[1]).sort()
  for (const file of files) {
    const dict = JSON.parse(readFileSync(path.join(dir, file), 'utf8'))
    for (const key of REQUIRED_KEYS) {
      assert.ok(typeof dict[key] === 'string' && dict[key].trim().length > 0, `${file} 缺少或为空：${key}`)
      assert.deepEqual(ph(dict[key]), ph(zh[key]), `${file} 占位符与 zh-CN 不一致：${key}`)
    }
  }
})

test('P1-6 model：verifyClass 与 isUnverified 语义正确', () => {
  assert.equal(CV.verifyClass({ kind: 'answer', cat: 'confirmed' }), 'vh-verified')
  assert.equal(CV.verifyClass({ kind: 'answer', cat: 'edited' }), 'vh-edited')
  assert.equal(CV.verifyClass({ kind: 'answer', cat: 'check' }), 'vh-check')
  assert.equal(CV.verifyClass({ kind: 'answer', cat: 'todo' }), 'vh-unverified')
  assert.equal(CV.verifyClass({ kind: 'answer', cat: 'none' }), 'vh-unverified')
  assert.equal(CV.verifyClass({ kind: 'answer', cat: 'stale' }), 'vh-unverified')
  assert.equal(CV.verifyClass({ kind: 'rowmsg', cat: 'nores' }), '')
  assert.equal(CV.verifyClass({ kind: 'manualEmpty', cat: 'pending' }), '')
  assert.equal(CV.isUnverified({ kind: 'answer', cat: 'todo', locked: false }), true)
  assert.equal(CV.isUnverified({ kind: 'answer', cat: 'confirmed', locked: true }), false)
  assert.equal(CV.isUnverified({ kind: 'answer', cat: 'todo', locked: true }), false)
  assert.equal(CV.isUnverified({ kind: 'manualEmpty', cat: 'pending', locked: false }), true)
  assert.equal(CV.isUnverified({ kind: 'manualEmpty', cat: 'pending', locked: true }), false)
  assert.deepEqual(CV.statusBadge({ kind: 'manualEmpty', cat: 'pending' }), { key: 'panel.type.manual', cls: 'mute' })
})

test('P1-6 Column View：键盘确认保留 batchValue、跳过已核验行、跳转下一条待核验、Esc 回表格、文件组成员徽章', async () => {
  const files = [
    { id: '1', path: '01-主合同/A-采购合同.docx', name: 'A-采购合同.docx' },
    { id: '2', path: '01-主合同/B-销售合同.docx', name: 'B-销售合同.docx' },
    { id: '3', path: '01-主合同/C-许可合同.docx', name: 'C-许可合同.docx' },
    { id: '4', path: '02-补充/D-主协议.docx', name: 'D-主协议.docx' },
    { id: '4b', path: '02-补充/D-补充协议.docx', name: 'D-补充协议.docx' },
    { id: '5', path: '02-补充/E-扫描件.pdf', name: 'E-扫描件.pdf' }
  ]
  const cols = [
    { id: 'coc', title: '控制权变更', prompt: '是否触发控制权变更解除权？', type: 'text' },
    { id: 'law', title: '适用法律', prompt: '适用哪国法律？', type: 'text' }
  ]
  const texts = {
    '1': '第一条 实际控制人变更不影响本合同效力。',
    '2': '第二条 若乙方发生控制权变更，甲方可提前三十日通知解除。',
    '3': '第三条 控股股东变更须取得对方书面同意。',
    '4': '第四条 主协议原未约定控制权条款。',
    '4b': '补充条款：自签署日起，目标公司控制权变更需提前获得甲方书面认可。',
    '5': ''
  }
  const answer = (fid, col) => {
    if (col.id === 'law') return { basis: 'clause', verified: true, value: { type: 'text', text: '中国法', reason: '第十二条' }, quotes: [] }
    if (fid === '1') return { basis: 'clause', verified: true, value: { type: 'text', text: '不影响效力', reason: '第一条' }, quotes: [{ text: '实际控制人变更不影响本合同效力。', locator: { type: 'docx', quote: '实际控制人变更不影响本合同效力。', occurrence: 1 } }] }
    if (fid === '2') return { basis: 'clause', verified: true, value: { type: 'text', text: '原始AI答案：可解除', reason: '第二条' }, quotes: [{ text: '若乙方发生控制权变更，甲方可提前三十日通知解除。', locator: { type: 'docx', quote: '若乙方发生控制权变更，甲方可提前三十日通知解除。', occurrence: 1 } }] }
    if (fid === '3') return { basis: 'clause', verified: true, value: { type: 'text', text: '需书面同意', reason: '第三条' }, quotes: [{ text: '控股股东变更须取得对方书面同意。', locator: { type: 'docx', quote: '控股股东变更须取得对方书面同意。', occurrence: 1 } }] }
    if (fid === '4') return {
      basis: 'clause', verified: false,
      value: { type: 'text', text: '补充协议要求书面认可', reason: '以补充协议为准' },
      quotes: [{ text: '目标公司控制权变更需提前获得甲方书面认可。', fileId: '4b', fileName: 'D-补充协议.docx', locator: { type: 'docx', fileId: '4b', fileName: 'D-补充协议.docx', quote: '目标公司控制权变更需提前获得甲方书面认可。', occurrence: 1 } }]
    }
    return { basis: 'silent', verified: true, value: { type: 'text', reason: '未提及' }, quotes: [] }
  }
  const host = await seededHost({
    files, cols, answer,
    text: (id) => texts[id] || '',
    failures: { '5': 'no_text_layer' },
    collab: {
      currentUserId: 1,
      canWrite: true,
      members: [{ userId: 1, displayName: '张律师' }, { userId: 2, displayName: '李律师' }]
    }
  })
  // 把 4 与 4b 合为一个文件组行（保留 row:4，移除 row:4b）
  await host.call('docs.patch', {
    id: host.tableId,
    set: {
      'row:4': { fileId: '4', pathAtAdd: '02-补充/D-主协议.docx', order: 3, groupFileIds: ['4', '4b'], groupName: 'D-主协议等' }
    },
    remove: ['row:4b']
  })
  await runAll(host, cols, files.filter((f) => f.id !== '4b'))
  // 预设：行 1 已确认；行 2 有批量归类值 batchValue + 红色风险旗标；行 3 已确认；行 4 为需核对；行 2 指派给张律师
  await host.call('docs.patch', {
    id: host.tableId,
    set: {
      'rv:1:coc': { state: 'confirmed', at: '2026-12-20T00:00:00Z' },
      'rv:2:coc': { batchValue: '高风险：30日单方解除权', batchNote: '按统一口径归类', flag: 'red', flagReason: '交割风险' },
      'rv:3:coc': { state: 'confirmed', at: '2026-12-20T00:00:00Z' }
    }
  })
  await host.call('tabular.assignments.set', { tableId: host.tableId, fileIds: ['2'], assigneeUserId: 1 })

  const p = await openPanel(host, { language: 'zh-CN' })
  try {
    // 1. 通过列头菜单「单列连续审阅此列」进入 Column View
    p.q('[data-colmenu="coc"]').click()
    await tick()
    const menuOpenBtn = p.q('#menu [data-m="colView"]')
    assert.ok(menuOpenBtn, '列头菜单应有「单列连续审阅此列」')
    menuOpenBtn.click()
    await tick(30)

    assert.equal(p.state().viewMode, 'column')
    assert.equal(p.state().colViewColId, 'coc')
    assert.equal(p.q('.grid-wrap').hidden, true)
    assert.equal(p.q('.cv-slot').hidden, false)

    // 进入时自动落在第一条待核验行（行 2，跳过已确认的行 1）
    assert.equal(p.state().sel.row, '2')
    const item2 = p.q('.cv-item[data-cvrow="2"]')
    assert.ok(item2.classList.contains('active'))
    assert.ok(item2.querySelector('.fdot.red'), '左栏行项应显示风险点')
    assert.equal(item2.querySelector('.cv-item-assign').textContent, '张律师', '左栏行项应显示负责人徽章')
    assert.match(p.q('.cv-detail-pane .ans .big').textContent, /高风险：30日单方解除权/)

    // 2. 按 Enter 确认当前格：必须保留 batchValue 绝不回退，并跳过已确认的行 3 直达行 4！
    p.key('Enter')
    await tick(40)
    const rv2 = p.state().T.rv.get('2:coc')
    assert.equal(rv2.state, 'confirmed', '行 2 应被标记为已确认')
    assert.equal(rv2.batchValue, '高风险：30日单方解除权', '确认绝不能清空 batchValue (P0-6)')
    assert.equal(rv2.batchNote, '按统一口径归类', '确认绝不能清空 batchNote')
    assert.match(p.q('.cv-item[data-cvrow="2"] .cv-item-ans').textContent, /高风险：30日单方解除权/, '左栏确认后仍展示批量归类有效值')
    assert.equal(p.state().sel.row, '4', 'Enter 确认后应跳过已确认的行 3 直接前进到行 4')

    // 3. 验证文件组成员徽章与「在原文中打开」跳转到具体成员文件 4b
    const badge = p.q('.cv-detail-pane .cv-member-badge')
    assert.ok(badge, '文件组引文应显示成员文件徽章')
    assert.match(badge.textContent, /D-补充协议\.docx/)
    p.q('.cv-detail-pane .src .open').click()
    await tick(20)
    const openCall = host.log.find((x) => x.method === 'ui.openFile')
    assert.ok(openCall, '应调用 ui.openFile')
    assert.equal(openCall.params.fileId, '4b', '文件组引文应打开具体成员文件 4b')

    // 4. 方向键上下切行 + 快捷筛选「需核对」+「下一条待核验」跳转
    p.key('ArrowUp')
    await tick(10)
    assert.equal(p.state().sel.row, '3')
    p.q('[data-cvfilter="check"]').click()
    await tick(10)
    assert.equal(p.qa('.cv-item').length, 1, '「需核对」筛选应只留行 4')
    assert.equal(p.state().sel.row, '4')
    p.q('[data-cvfilter="all"]').click()
    await tick(10)
    p.q('.cv-item[data-cvrow="1"]').click()
    await tick(10)
    assert.equal(p.state().sel.row, '1')
    p.q('[data-act="cvNextUnverified"]').click()
    await tick(10)
    assert.equal(p.state().sel.row, '4', '点击「下一条待核验」应直达行 4')

    // 5. E 原地修改并保存
    p.key('e')
    await tick(10)
    assert.equal(p.state().editing, true)
    const ed = p.q('#ed-v')
    assert.ok(ed, 'E 应打开原地编辑框')
    ed.value = '律师定稿：需提前书面同意'
    ed.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    p.q('[data-act="saveEdit"]').click()
    await tick(30)
    assert.equal(p.state().T.rv.get('4:coc').state, 'edited')
    assert.equal(p.state().T.rv.get('4:coc').value, '律师定稿：需提前书面同意')
    assert.equal(p.q('[data-act="cvNextUnverified"]').disabled, true, '所有可核验行均已核验后按钮应显示已全部核验并禁用')

    // 6. 锁定与解锁保护
    p.q('.cv-detail-foot [data-act="toggleLock"]').click()
    await tick(30)
    assert.equal(p.state().T.rv.get('4:coc').locked, true)
    p.key('e')
    await tick(10)
    assert.equal(p.state().editing, false, '显式锁定后按 E 不应进入编辑态')

    // 7. Escape 返回表格视图并保留当前选中格
    p.key('Escape')
    await tick(15)
    assert.equal(p.state().viewMode, 'grid', 'Escape 应返回表格视图')
    assert.equal(p.q('.grid-wrap').hidden, false)
    assert.equal(p.state().sel.row, '4')
    assert.equal(p.state().sel.col, 'coc')
  } finally {
    p.close()
  }
})

test('P1-6 Show Verification：开关持久化、已核验与绿旗标严格区分', async () => {
  const files = [
    { id: '10', path: '01/A.docx', name: 'A.docx' },
    { id: '11', path: '01/B.docx', name: 'B.docx' },
    { id: '12', path: '01/C.docx', name: 'C.docx' }
  ]
  const cols = [
    { id: 'c1', title: '赔偿上限', prompt: '赔偿上限是多少？', type: 'text' }
  ]
  const answer = (fid) => ({
    basis: 'clause',
    verified: fid !== '12',
    value: { type: 'text', text: '合同总价 100%', reason: '第八条' },
    quotes: []
  })
  const host = await seededHost({ files, cols, answer })
  await runAll(host, cols, files)
  await host.call('docs.patch', {
    id: host.tableId,
    set: {
      'rv:10:c1': { state: 'confirmed', at: '2026-12-20T00:00:00Z' },
      // 行 11：有绿色低风险旗标（f-green），但尚未律师核验！绝不能误标为已核验
      'rv:11:c1': { flag: 'green', flagReason: '常规低风险条款' }
    }
  })

  const p1 = await openPanel(host, { language: 'zh-CN' })
  try {
    const toggle = p1.q('[data-act="toggleVerification"]')
    assert.ok(toggle, '主工具栏应有「显示核验状态」开关')
    assert.equal(toggle.getAttribute('aria-pressed'), 'false')
    assert.equal(p1.q('.grid-wrap').classList.contains('tr-verify-heat'), false)

    toggle.click()
    await tick(20)
    assert.equal(p1.q('[data-act="toggleVerification"]').getAttribute('aria-pressed'), 'true')
    assert.equal(p1.q('.grid-wrap').classList.contains('tr-verify-heat'), true)

    const tdVerified = p1.cell('10', 'c1')
    const tdGreenUnverified = p1.cell('11', 'c1')
    const tdNeedsCheck = p1.cell('12', 'c1')
    assert.ok(tdVerified.classList.contains('vh-verified'), '已确认格应带 vh-verified')
    assert.ok(tdGreenUnverified.classList.contains('f-green'), '低风险格应保留 f-green')
    assert.ok(tdGreenUnverified.classList.contains('vh-unverified'), '未核验的绿旗格必须带 vh-unverified')
    assert.ok(!tdGreenUnverified.classList.contains('vh-verified'), '绿风险旗标绝不能被当成已核验')
    assert.ok(tdNeedsCheck.classList.contains('vh-check'), '需核对格应带 vh-check')
  } finally {
    p1.close()
  }

  // 重新打开面板：持久化偏好应自动恢复开启状态
  const p2 = await openPanel(host, { language: 'zh-CN' })
  try {
    assert.equal(p2.state().showVerification, true, '重新打开后应恢复 Show Verification 开关')
    assert.equal(p2.q('.grid-wrap').classList.contains('tr-verify-heat'), true)
    assert.equal(p2.q('[data-act="toggleVerification"]').getAttribute('aria-pressed'), 'true')
  } finally {
    p2.close()
  }
})

test('P1-6 review regressions：退出清理编辑DOM、顶部芯片筛选不偏离单列、快捷筛选清草稿、唯一待核验不误报已完成', async () => {
  const files = [
    { id: '1', path: '01/A.docx', name: 'A.docx' },
    { id: '2', path: '01/B.docx', name: 'B.docx' }
  ]
  const cols = [
    { id: 'a', title: '列A', prompt: '问题A', type: 'text' },
    { id: 'b', title: '列B', prompt: '问题B', type: 'text' }
  ]
  const answer = (fid, col) => {
    if (col.id === 'a') return { basis: 'clause', verified: fid !== '2', value: { type: 'text', text: 'A-' + fid, reason: 'rA' }, quotes: [] }
    return { basis: 'clause', verified: fid !== '1', value: { type: 'text', text: 'B-' + fid, reason: 'rB' }, quotes: [] }
  }
  const host = await seededHost({ files, cols, answer })
  await runAll(host, cols, files)
  await host.call('docs.patch', { id: host.tableId, set: { 'rv:1:a': { state: 'confirmed', at: '2026-12-20T00:00:00Z' } } })

  const p = await openPanel(host, { language: 'zh-CN' })
  try {
    // 1. 进入列 A 单列审阅：仅行 2 待核验（共 1 条），此时停在行 2，“下一条待核验（1）”应禁用且不误报“本列已全部核验”
    p.q('[data-colmenu="a"]').click(); await tick()
    p.q('#menu [data-m="colView"]').click(); await tick(20)
    assert.equal(p.state().sel.row, '2')
    assert.equal(p.state().sel.col, 'a')
    const nextBtn = p.q('[data-act="cvNextUnverified"]')
    assert.match(nextBtn.textContent, /1/, '仍显示剩余 1 条待核验')
    assert.equal(nextBtn.disabled, true, '无其他待核验行时按钮应禁用')
    assert.equal(p.q('#toast'), null, '不应误报全部核验完成')

    // 2. 在列 A 单列审阅中，选中行 1（列A非需核对、列B需核对），点顶部“需核对”芯片 -> S.sel.col 仍必须保持列 A！
    p.q('.cv-item[data-cvrow="1"]').click(); await tick(10)
    p.q('[data-chip="c:check"]').click(); await tick(20)
    assert.equal(p.state().colViewColId, 'a')
    assert.equal(p.state().sel.col, 'a', '顶部芯片筛选不得让 S.sel.col 偏离当前单列视图列 A')
    p.q('.cv-detail-pane .flag-btn.red').click(); await tick(20)
    assert.equal(p.state().T.rv.get(p.state().sel.row + ':a')?.flag, 'red', '打红旗应写入列 A')
    assert.equal(p.state().T.rv.get(p.state().sel.row + ':b')?.flag, undefined, '绝不能误写入列 B')
    p.q('[data-chip="c:check"]').click(); await tick(20)

    // 3. 在行 1 打开编辑并输入草稿，点快捷筛选「需核对」切到行 2 -> 原草稿与编辑态必须清干净
    p.q('.cv-item[data-cvrow="1"]').click(); await tick(10)
    p.key('e'); await tick(10)
    const ed1 = p.q('#ed-v')
    ed1.value = '行1临时草稿'
    ed1.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    p.q('[data-cvfilter="check"]').click(); await tick(20)
    assert.equal(p.state().sel.row, '2')
    assert.equal(p.state().editing, false, '筛选切到其他文件时应结束原编辑态')
    assert.equal(p.state().drafts['ed-v'], undefined, '筛选切到其他文件时应清理旧草稿')

    // 4. 在行 2 打开编辑并输入草稿后直接点「表格视图」退出 -> 隐藏的 .cv-slot 不得残留 #ed-v 影响表格侧栏保存
    p.key('e'); await tick(10)
    const ed2 = p.q('#ed-v')
    ed2.value = '单列废弃草稿'
    ed2.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    p.q('[data-viewmode="grid"]').click(); await tick(20)
    assert.equal(p.q('.cv-slot #ed-v'), null, '退出单列视图后 .cv-slot 不得残留旧编辑框')
    p.cell('1', 'b').querySelector('button.cell').click(); await tick(20)
    p.q('[data-act="edit"]').click(); await tick(10)
    const gridEd = p.q('.side #ed-v')
    gridEd.value = '表格正常修改值'
    gridEd.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    p.q('.side [data-act="saveEdit"]').click(); await tick(30)
    assert.equal(p.state().T.rv.get('1:b').value, '表格正常修改值', '表格侧栏保存绝不能被隐藏单列草稿覆盖')

    // 5. 单列视图按空格不打开旧单元格侧栏；在空筛选结果下按 Enter 绝不确认不可见的旧单元格
    p.q('[data-viewmode="column"]').click(); await tick(20)
    p.q('[data-cvcol="1"]').value = 'a'
    p.q('[data-cvcol="1"]').dispatchEvent(new p.w.Event('change', { bubbles: true }))
    await tick(20)
    p.key(' ')
    await tick(10)
    assert.equal(p.state().panel, null, '单列视图按空格不应打开重复的单元格侧栏')
    // 确认行 2 后，需核对筛选为空；切到需核对筛选再按 Enter 不应改动任何格
    p.q('.cv-item[data-cvrow="2"]').click(); await tick(10)
    p.q('[data-cvfilter="check"]').click(); await tick(10)
    p.q('[data-act="cvConfirmNext"]').click(); await tick(25)
    assert.equal(p.qa('.cv-item').length, 0, '确认唯一需核对项后，需核对筛选应为空')
    const rvBeforeEmptyEnter = JSON.stringify([...p.state().T.rv.entries()])
    p.key('Enter')
    await tick(20)
    assert.equal(JSON.stringify([...p.state().T.rv.entries()]), rvBeforeEmptyEnter, '空筛选态按 Enter 绝不能修改任何不可见单元格')
  } finally {
    p.close()
  }
})

test('P1-6 scale：2,500 份文件下单列列表虚拟化只挂载可视窗口且方向键切换毫秒级', async () => {
  const N = 2500
  const files = Array.from({ length: N }, (_, i) => ({ id: String(i + 1), path: '01/Doc-' + String(i + 1).padStart(4, '0') + '.docx', name: 'Doc-' + String(i + 1).padStart(4, '0') + '.docx' }))
  const cols = [{ id: 'coc', title: '控制权变更', prompt: '是否触发？', type: 'yesno' }]
  const host = await seededHost({
    files,
    answer: () => ({ basis: 'clause', verified: true, value: { type: 'yesno', bool: true, reason: '条款约定' }, quotes: [] })
  })
  const { doc } = await host.call('docs.create', { name: '2500 规模单列测试', kind: M.KIND })
  host.tableId = doc.id
  await host.call('docs.patch', { id: doc.id, set: { meta: { schema: 1 }, view: {}, 'col:coc': M.colEntry(Object.assign({ order: 0 }, cols[0])) } })
  for (let i = 0; i < N; i += 400) {
    const set = {}
    for (let j = i; j < Math.min(N, i + 400); j++) {
      set['row:' + files[j].id] = { fileId: files[j].id, pathAtAdd: files[j].path, order: j }
    }
    await host.call('docs.patch', { id: doc.id, set })
  }
  await host.call('extract.start', { tableId: doc.id, files: [files[0].id], columns: [M.columnSpec(cols[0])], language: 'zh-CN' })
  host.finishAll()
  const tbl = host.tables.get(host.tableId)
  const h0 = M.promptHash(cols[0])
  for (let i = 0; i < N; i++) {
    tbl.cells.set((i + 1) + ':coc', {
      fileId: String(i + 1), columnId: 'coc', status: 'done', seq: i + 1, promptHash: h0,
      basis: 'clause', verified: true, value: { type: 'yesno', bool: true, reason: '条款约定' }, quotes: []
    })
  }
  const p = await openPanel(host, { language: 'zh-CN' })
  try {
    p.q('[data-viewmode="column"]').click()
    await tick(20)
    const mounted = p.qa('.cv-item').length
    assert.ok(mounted > 0 && mounted < 60, `2,500 行应虚拟化只挂载可视窗口（实际挂载 ${mounted} 项）`)
    const t0 = performance.now()
    p.key('ArrowDown')
    p.key('ArrowDown')
    p.key('ArrowDown')
    const dt = performance.now() - t0
    assert.equal(p.state().sel.row, '4')
    assert.ok(dt < 250, `2,500 行下连续方向键切换应保持流畅（实际 ${Math.round(dt)}ms）`)
  } finally {
    p.close()
  }
})

test('X1 跨 PR 集成回归（#2463 × #2466）：空/已填人工输入列在 Column View 内联录入、重载保留与下游依赖、视图切换及 Enter 确认溯源一致性', async () => {
  const files = [
    { id: '101', name: 'Synthetic-A.docx', path: '01/Synthetic-A.docx' },
    { id: '102', name: 'Synthetic-B.docx', path: '01/Synthetic-B.docx' }
  ]
  const cols = [
    { id: 'manual', title: 'Materiality', prompt: '', type: 'manual', order: 0 },
    { id: 'ai', title: 'Consent', prompt: 'Consent required?', type: 'text', order: 1 },
    { id: 'yn', title: 'Material Flag', prompt: 'Is material?', type: 'yesno', order: 2 }
  ]
  const host = await seededHost({
    files,
    cols,
    answer: (_fid, col) => col.type === 'yesno'
      ? { basis: 'clause', verified: true, value: { type: 'yesno', bool: false, reason: 'Original AI no' }, quotes: [] }
      : { basis: 'clause', verified: true, value: { type: 'text', text: 'Consent required', reason: 'Clause 3' }, quotes: [] },
    collab: {
      currentUserId: 1,
      canWrite: true,
      members: [{ userId: 1, displayName: '张律师' }]
    }
  })
  await runAll(host, cols, files)
  await host.call('docs.patch', {
    id: host.tableId,
    set: {
      'rv:101:ai': { batchValue: 'Reclassified value', batchNote: 'Batch rule', batch: { batchId: 'batch-42' } },
      'rv:102:ai': { batchValue: 'Reclassified value', batchNote: 'Batch rule', batch: { batchId: 'batch-42' } },
      'rv:101:yn': { batchShort: 'yes', batchNote: 'Batch yes', batch: { batchId: 'batch-yn' } }
    }
  })

  // Phase 1: 精确复现 manual-column-integration-probe.mjs 场景（空人工列直接切入 Column View）
  const p = await openPanel(host, { language: 'zh-CN' })
  const errors = []
  p.w.addEventListener('error', (e) => { errors.push(String(e.error?.stack || e.message)); e.preventDefault() })
  try {
    p.q('[data-viewmode="column"]').click()
    await tick(30)
    assert.deepEqual(errors, [], '打开空人工列的 Column View 不应抛出任何异常')
    assert.equal(p.state().viewMode, 'column')
    assert.equal(p.state().colViewColId, 'manual')
    assert.ok(p.q('.cv-detail-pane'), '右侧详情面板应正常渲染')
    assert.ok(p.q('.cv-detail-pane #ed-v'), '空人工列应直接显示行内输入框 #ed-v')
    assert.ok(p.q('.cv-detail-pane #ed-note'), '空人工列应显示说明框 #ed-note')
    assert.equal(p.q('.cv-detail-pane [data-act="clearManual"]'), null, '空人工列不应显示清空按钮')
    assert.equal(p.q('.cv-detail-pane .src-none'), null, '人工列不应显示旧版无出处提示')
    assert.match(p.q('.cv-progress').textContent, /0\s*\/\s*2/)

    // 空人工列上按 Enter 聚焦输入框，绝不写入 confirmed 或误报全部完成
    p.key('Enter')
    await tick(15)
    assert.equal(p.state().T.rv.get('101:manual'), undefined, '空人工列按 Enter 不应写入确认状态')
    assert.equal(p.q('#toast'), null, '空人工列按 Enter 不应误报已完成')

    // 在 Column View 内联录入第 1 行的值与说明，并验证后台 files.changed 重绘不替换 .manual-editor 节点（保存按钮保持挂载可点击）
    const edV = p.q('.cv-detail-pane #ed-v')
    const edNote = p.q('.cv-detail-pane #ed-note')
    const saveBtn = p.q('.cv-detail-pane [data-act="saveEdit"]')
    edV.focus()
    edV.value = '核心合同（重大）'
    edV.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    edNote.value = '买方重点关注'
    edNote.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    const downEv = new p.w.MouseEvent('mousedown', { button: 0, bubbles: true, cancelable: true })
    saveBtn.dispatchEvent(downEv)
    assert.equal(downEv.defaultPrevented, true, '按下人工列保存按钮不应夺走输入框焦点')
    host.emit('files.changed', {})
    await tick(30)
    assert.equal(p.q('.cv-detail-pane #ed-v'), edV, '后台刷新时同一格的人工编辑器节点应原地复用')
    assert.equal(saveBtn.isConnected, true, '后台刷新不应断开正在点击的保存按钮')
    saveBtn.click()
    await tick(30)

    const saved101 = p.state().T.rv.get('101:manual')
    assert.equal(saved101?.state, 'edited')
    assert.equal(saved101?.value, '核心合同（重大）')
    assert.equal(saved101?.note, '买方重点关注')
    assert.match(p.q('.cv-detail-pane .ans .big').textContent, /核心合同（重大）/)
    assert.ok(p.q('.cv-detail-pane [data-act="clearManual"]'), '已填人工列应显示清空按钮')
    assert.match(p.q('.cv-progress').textContent, /1\s*\/\s*2/)

    // 在已填行 101 修改草稿不保存 -> 按 Escape 失焦 -> 再按 Enter 推进到空行 102 -> 102 绝不能带上 101 的未保存草稿
    const ed101Draft = p.q('.cv-detail-pane #ed-v')
    ed101Draft.focus()
    ed101Draft.value = '101未保存草稿'
    ed101Draft.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    ed101Draft.dispatchEvent(new p.w.KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await tick(15)
    assert.equal(p.state().viewMode, 'column', '人工列输入框内按 Escape 应留在 Column View')
    p.key('Enter')
    await tick(20)
    assert.equal(p.state().sel.row, '102', '已填行按 Enter 应推进到下一条空人工行 102')
    assert.equal(p.q('.cv-detail-pane #ed-v').value, '', '推进到空行 102 时必须清空前一行未保存草稿，绝不串写')
    assert.equal(p.state().drafts['ed-v'], undefined)

    // 往 102 输入未保存草稿并按 Escape 失焦，再切回 Grid View 后无残留 DOM 且值完好
    const ed102 = p.q('.cv-detail-pane #ed-v')
    ed102.focus()
    ed102.value = '未保存草稿'
    ed102.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    ed102.dispatchEvent(new p.w.KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await tick(15)
    assert.equal(p.state().viewMode, 'column', '人工列输入框内按 Escape 应留在 Column View')

    p.q('[data-viewmode="grid"]').click()
    await tick(20)
    assert.equal(p.state().viewMode, 'grid')
    assert.equal(p.q('.cv-slot #ed-v'), null, '切回表格视图应清空 .cv-slot 内输入框')
    assert.ok(p.cell('101', 'manual').textContent.includes('核心合同（重大）'))
    assert.ok(p.cell('102', 'manual').classList.contains('c-manual-empty'))
    assert.deepEqual(errors, [], '全流程视图切换不应产生任何异常')
  } finally {
    p.close()
  }

  // Phase 2: 完全重载面板，验证持久化、下游依赖列输入、已填人工列锁/清/快捷保存、以及 Column View 与 Grid 确认溯源严格一致
  const p2 = await openPanel(host, { language: 'zh-CN' })
  const errors2 = []
  p2.w.addEventListener('error', (e) => { errors2.push(String(e.error?.stack || e.message)); e.preventDefault() })
  try {
    assert.ok(p2.cell('101', 'manual').textContent.includes('核心合同（重大）'), '重载后应保留人工列已保存值')

    // 新增一个依赖 manual 列的下游 AI 列，验证 extract.start 正确收到 Column View 录入并重载保留的值
    const startsBefore = host.calls('extract.start').length
    p2.q('[data-act="questions"]').click(); await tick()
    p2.q('[data-act="addColOpen"]').click(); await tick()
    p2.q('#nc-name').value = 'Downstream Risk'
    p2.q('#nc-name').dispatchEvent(new p2.w.Event('input', { bubbles: true }))
    p2.q('#nc-q').value = 'Assess risk based on materiality.'
    p2.q('#nc-q').dispatchEvent(new p2.w.Event('input', { bubbles: true }))
    p2.q('[data-act="toggleAdvCol"]').click(); await tick()
    const depCb = p2.q('input[data-dep="nc"][value="manual"]')
    assert.ok(depCb, '人工列应可作为下游依赖列')
    depCb.checked = true
    depCb.dispatchEvent(new p2.w.Event('change', { bubbles: true }))
    p2.q('[data-act="addCol"]').click()
    await p2.until(() => host.calls('extract.start').length === startsBefore + 1)
    const depReq = host.calls('extract.start')[startsBefore].params
    assert.equal(depReq.dependencyValues['101'].manual.text, '核心合同（重大）', '下游依赖列应读取到 Column View 保存并重载的人工列值')
    assert.equal(depReq.dependencyValues['101'].manual.title, 'Materiality')
    host.finishAll()
    await tick(30)

    // 再次进入 Column View，检验已填人工列的锁定、解锁、清空与 Ctrl+Enter 快捷保存
    p2.q('[data-viewmode="column"]').click(); await tick(25)
    p2.q('[data-cvcol="1"]').value = 'manual'
    p2.q('[data-cvcol="1"]').dispatchEvent(new p2.w.Event('change', { bubbles: true }))
    await tick(25)
    p2.q('.cv-item[data-cvrow="101"]').click(); await tick(20)
    assert.match(p2.q('.cv-detail-pane .ans .big').textContent, /核心合同（重大）/)
    assert.equal(p2.q('.cv-detail-pane .src-none'), null, '已填人工列不应显示旧版无出处提示')

    p2.q('.cv-detail-foot [data-act="toggleLock"]').click(); await tick(25)
    assert.equal(p2.q('.cv-detail-pane #ed-v').disabled, true, '锁定后人工列输入框应禁用')
    p2.q('.cv-detail-foot [data-act="toggleLock"]').click(); await tick(25)
    assert.equal(p2.q('.cv-detail-pane #ed-v').disabled, false, '解锁后人工列输入框应恢复可编辑')

    p2.q('.cv-detail-pane [data-act="clearManual"]').click(); await tick(25)
    assert.equal(p2.state().T.rv.get('101:manual')?.state, 'cleared')
    assert.equal(p2.q('.cv-detail-pane .ans .big').textContent, '—')

    const edRe = p2.q('.cv-detail-pane #ed-v')
    edRe.value = '快捷键保存值'
    edRe.dispatchEvent(new p2.w.Event('input', { bubbles: true }))
    edRe.dispatchEvent(new p2.w.KeyboardEvent('keydown', { key: 'Enter', ctrlKey: true, bubbles: true }))
    await tick(30)
    assert.equal(p2.state().T.rv.get('101:manual')?.value, '快捷键保存值', '人工列应支持 Ctrl/Cmd+Enter 保存')

    // 验证 Column View Enter 确认与 Grid confirmCell 对批量归类格的溯源元字段完全一致
    // 1) 在 Column View 对 101:ai 按 Enter 确认
    p2.q('[data-cvcol="1"]').value = 'ai'
    p2.q('[data-cvcol="1"]').dispatchEvent(new p2.w.Event('change', { bubbles: true }))
    await tick(20)
    p2.q('.cv-item[data-cvrow="101"]').click(); await tick(15)
    p2.key('Enter')
    await tick(35)

    // 2) 在 Column View 对 yesno 批量归类格 101:yn 按 Enter 确认
    p2.q('[data-cvcol="1"]').value = 'yn'
    p2.q('[data-cvcol="1"]').dispatchEvent(new p2.w.Event('change', { bubbles: true }))
    await tick(20)
    p2.q('.cv-item[data-cvrow="101"]').click(); await tick(15)
    p2.key('Enter')
    await tick(35)

    // 3) 切回 Grid View，用 panel.js confirmCell 确认 102:ai 以便逐字段比对
    p2.q('[data-viewmode="grid"]').click(); await tick(20)
    p2.cell('102', 'ai').querySelector('button.cell').click(); await tick(20)
    p2.q('[data-act="confirm"]').click(); await tick(35)

    const cvRv = p2.state().T.rv.get('101:ai')
    const gridRv = p2.state().T.rv.get('102:ai')
    const cvYnRv = p2.state().T.rv.get('101:yn')
    assert.equal(cvRv.state, 'confirmed')
    assert.equal(cvRv.batchValue, 'Reclassified value')
    assert.equal(cvRv.confirmedValue, 'Reclassified value', 'Column View 确认应写入 confirmedValue')
    assert.equal(cvRv.confirmedFrom, 'batch', 'Column View 确认应写入 confirmedFrom=batch')
    assert.equal(cvRv.confirmedBatchId, 'batch-42', 'Column View 确认应写入 confirmedBatchId')
    assert.deepEqual(
      { state: cvRv.state, batchValue: cvRv.batchValue, confirmedValue: cvRv.confirmedValue, confirmedFrom: cvRv.confirmedFrom, confirmedBatchId: cvRv.confirmedBatchId },
      { state: gridRv.state, batchValue: gridRv.batchValue, confirmedValue: gridRv.confirmedValue, confirmedFrom: gridRv.confirmedFrom, confirmedBatchId: gridRv.confirmedBatchId },
      'Column View 与 Grid 确认批量归类格的持久化溯源字段必须完全一致'
    )
    assert.equal(cvYnRv.state, 'confirmed')
    assert.equal(cvYnRv.batchShort, 'yes')
    assert.equal(cvYnRv.confirmedShort, 'yes', 'yesno 批量归类格确认应写入 confirmedShort')
    assert.equal(cvYnRv.confirmedFrom, 'batch')
    assert.equal(cvYnRv.confirmedBatchId, 'batch-yn')

    // 确认审计日志也记录了精确的展示值，且与表格视图确认保持一致
    const auditCalls = host.calls('tabular.audit.record').filter((x) => x.params.eventType === 'LAWYER_CONFIRMED')
    const cvAiAudit = auditCalls.find((x) => x.params.fileId === '101' && x.params.columnId === 'ai')
    const gridAiAudit = auditCalls.find((x) => x.params.fileId === '102' && x.params.columnId === 'ai')
    const cvYnAudit = auditCalls.find((x) => x.params.fileId === '101' && x.params.columnId === 'yn')
    assert.equal(cvAiAudit?.params.newValue, 'Reclassified value')
    assert.equal(cvAiAudit?.params.newValue, gridAiAudit?.params.newValue, 'Column View 与 Grid 确认写入的审计 newValue 应完全一致')
    assert.equal(cvYnAudit?.params.newValue, '是')
    assert.deepEqual(errors2, [], '重载后所有操作均不应产生未捕获异常')
  } finally {
    p2.close()
  }
})

test('P1-6 Headless Chromium：真机样式分离、键盘审阅流、桌面/窄屏/RTL 零重叠零溢出', { skip: !CHROME && '没有 CHROME_PATH' }, async (t) => {
  const puppeteer = createRequire(path.join(repoRoot, 'frontend/package.json'))('puppeteer-core')
  const { start } = await import('./harness/serve.mjs')
  const server = await start(0)
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: true,
    args: ['--use-mock-keychain', '--password-store=basic', '--no-first-run', '--no-default-browser-check', '--disable-extensions']
  })
  t.after(async () => { await browser.close(); server.close() })
  const page = await browser.newPage()
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
  const shotDir = process.env.CV_SCREENSHOT_DIR || ''
  if (shotDir) mkdirSync(shotDir, { recursive: true })

  async function openHarness(query, viewport) {
    await page.setViewport(viewport)
    await page.goto('http://127.0.0.1:' + server.address().port + '/?' + query, { waitUntil: 'load' })
    let f = null
    for (let i = 0; i < 150 && !f; i++) {
      f = page.frames().find((x) => x.url().includes('/web/index.html'))
      if (!f) await sleep(80)
    }
    assert.ok(f, '应加载插件 iframe')
    await f.waitForSelector('.tr-top', { timeout: 15000 })
    await f.waitForSelector('td[data-cell]', { timeout: 15000 })
    await sleep(250)
    return f
  }

  // 1. 桌面端 1440x900：Show Verification 热图 + 绿旗标与已核验色值严格不同
  const f1 = await openHarness('scene=done&lang=zh&data=synthetic', { width: 1440, height: 900 })
  // 给第一条未核验格打绿旗标，确保页面同时存在 vh-verified 与 f-green.vh-unverified
  const unvCellKey = await f1.evaluate(() => {
    const td = document.querySelector('td.vh-unverified')
    return td ? td.dataset.cell : null
  })
  assert.ok(unvCellKey, '应存在未核验格')
  await f1.click('td[data-cell="' + unvCellKey + '"] button.cell')
  await sleep(200)
  await f1.click('.flag-btn.green')
  await sleep(250)
  await f1.click('[data-act="closeSide"]')
  await sleep(150)

  // 打开 Show Verification
  await f1.click('[data-act="toggleVerification"]')
  await sleep(250)
  const styles = await f1.evaluate((key) => {
    const verifiedCell = document.querySelector('td.vh-verified .cell')
    const greenUnvCell = document.querySelector('td[data-cell="' + key + '"] .cell')
    const checkCell = document.querySelector('td.vh-check .cell')
    const cs = (el) => {
      if (!el) return null
      const s = getComputedStyle(el)
      return {
        bg: s.backgroundColor,
        startBorder: s.borderInlineStartColor || s.borderLeftColor,
        endBorder: s.borderInlineEndColor || s.borderRightColor,
        endWidth: s.borderInlineEndWidth || s.borderRightWidth
      }
    }
    return {
      heatOn: document.querySelector('.grid-wrap').classList.contains('tr-verify-heat'),
      verified: cs(verifiedCell),
      greenUnverified: cs(greenUnvCell),
      check: cs(checkCell)
    }
  }, unvCellKey)
  assert.equal(styles.heatOn, true)
  assert.ok(styles.verified && styles.greenUnverified, '应同时找到已核验格与绿旗未核验格')
  assert.notEqual(styles.verified.bg, styles.greenUnverified.bg, '已核验底色必须与未核验绿旗格底色明显区分')
  assert.notEqual(styles.verified.startBorder, styles.greenUnverified.startBorder, '已核验左竖条必须与未核验绿旗格左竖条不同')
  assert.equal(styles.greenUnverified.endWidth, '3px', '风险旗标在核验视图下应通过行尾 3px 竖条独立呈现')
  if (shotDir) await page.screenshot({ path: path.join(shotDir, '01-grid-verify-heat-1440.png') })

  // 2. 切入 Column View，验证分栏布局无重叠、无横向溢出 + 键盘流（ArrowDown / Enter / E / Escape）
  await f1.click('[data-viewmode="column"]')
  await sleep(300)
  const cvDesktop = await f1.evaluate(() => {
    const lp = document.querySelector('.cv-list-pane').getBoundingClientRect()
    const dp = document.querySelector('.cv-detail-pane').getBoundingClientRect()
    const bar = document.querySelector('.cv-bar').getBoundingClientRect()
    const foot = document.querySelector('.cv-detail-foot').getBoundingClientRect()
    return {
      vw: innerWidth, vh: innerHeight,
      overflowX: document.documentElement.scrollWidth > innerWidth + 1,
      sideBySide: lp.right <= dp.left + 1,
      barAbove: bar.bottom <= lp.top + 1,
      footVisible: foot.bottom <= innerHeight + 1 && foot.top >= dp.top,
      activeRow: window.__TR_STATE__.sel && window.__TR_STATE__.sel.row
    }
  })
  assert.equal(cvDesktop.overflowX, false, '桌面端单列审阅不应横向溢出')
  assert.equal(cvDesktop.sideBySide, true, '桌面端左右分栏不应重叠')
  assert.equal(cvDesktop.barAbove, true, '顶部列栏与分栏不应重叠')
  assert.equal(cvDesktop.footVisible, true, '底部操作栏应在视口内完整可见')
  if (shotDir) await page.screenshot({ path: path.join(shotDir, '02-column-view-desktop-1440.png') })

  // 键盘 Enter 确认并前进到下一条待核验
  const beforeRow = cvDesktop.activeRow
  await f1.focus('.cv-slot')
  await page.keyboard.press('Enter')
  await sleep(250)
  const afterEnter = await f1.evaluate((prev) => ({
    nowRow: window.__TR_STATE__.sel && window.__TR_STATE__.sel.row,
    prevState: window.__TR_STATE__.T.rv.get(prev + ':' + window.__TR_STATE__.colViewColId)?.state
  }), beforeRow)
  assert.equal(afterEnter.prevState, 'confirmed', '真实键盘 Enter 应确认原格')
  assert.notEqual(afterEnter.nowRow, beforeRow, '真实键盘 Enter 应自动推进到下一条待核验文档')

  // E 打开编辑 → Escape 仅退出编辑仍留单列 → 再按 Escape 返回表格视图
  await page.keyboard.press('e')
  await sleep(150)
  assert.equal(await f1.evaluate(() => window.__TR_STATE__.editing), true)
  await page.keyboard.press('Escape')
  await sleep(150)
  assert.deepEqual(await f1.evaluate(() => ({ ed: window.__TR_STATE__.editing, vm: window.__TR_STATE__.viewMode })), { ed: false, vm: 'column' })
  await page.keyboard.press('Escape')
  await sleep(200)
  assert.equal(await f1.evaluate(() => window.__TR_STATE__.viewMode), 'grid')

  // 3. 窄屏 640x800：单列审阅自动上下堆叠、零重叠零横向溢出
  const f2 = await openHarness('scene=done&lang=zh&data=synthetic', { width: 640, height: 800 })
  await f2.click('[data-viewmode="column"]')
  await sleep(300)
  const cvNarrow = await f2.evaluate(() => {
    const lp = document.querySelector('.cv-list-pane').getBoundingClientRect()
    const dp = document.querySelector('.cv-detail-pane').getBoundingClientRect()
    return {
      overflowX: document.documentElement.scrollWidth > innerWidth + 1,
      stacked: lp.bottom <= dp.top + 1,
      listVisible: lp.height >= 120,
      detailVisible: dp.height >= 180
    }
  })
  assert.equal(cvNarrow.overflowX, false, '窄屏 640px 下单列审阅不应横向溢出')
  assert.equal(cvNarrow.stacked, true, '窄屏 640px 下应垂直上下排布且无重叠')
  assert.equal(cvNarrow.listVisible, true)
  assert.equal(cvNarrow.detailVisible, true)
  if (shotDir) await page.screenshot({ path: path.join(shotDir, '03-column-view-narrow-640.png') })

  // 4. RTL 阿拉伯语 ar-SA 1280x800：方向与逻辑边框正确、无溢出
  const f3 = await openHarness('scene=done&lang=ar&data=synthetic', { width: 1280, height: 800 })
  await f3.click('[data-viewmode="column"]')
  await sleep(300)
  const cvRtl = await f3.evaluate(() => {
    const lp = document.querySelector('.cv-list-pane').getBoundingClientRect()
    const dp = document.querySelector('.cv-detail-pane').getBoundingClientRect()
    return {
      dir: document.documentElement.dir,
      overflowX: document.documentElement.scrollWidth > innerWidth + 1,
      rtlOrdered: dp.right <= lp.left + 1
    }
  })
  assert.equal(cvRtl.dir, 'rtl')
  assert.equal(cvRtl.overflowX, false, 'RTL 下单列审阅不应横向溢出')
  assert.equal(cvRtl.rtlOrdered, true, 'RTL 下文档列表应在逻辑起始侧（右侧），详情在左侧且无重叠')
  if (shotDir) await page.screenshot({ path: path.join(shotDir, '04-column-view-rtl-1280.png') })
})
