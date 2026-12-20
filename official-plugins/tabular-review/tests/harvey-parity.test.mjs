// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Track A Harvey-Parity 全功能端到端测试：
// 1) 增量同步（同步新文件）；2) 10 行试跑与跑剩余 N 份；3) 导入尽调清单生列（DRL）；
// 4) 条件依赖列（DAG 防环、dependency_skipped、查看依赖列）；5) 单列参考标准（Playbook）；
// 6) 文件组（按子文件夹自动分组、手动合并/拆分、成员级引文直跳）；
// 7) 零闪烁加入并运行这一列（Round-4 Polish #2）；8) Word 导出、打开 OCR 设置、英文全界面零中文残留。
import test from 'node:test'
import assert from 'node:assert/strict'
import { M, makeHost, seededHost, runAll, openPanel, tick } from './lib/panel-env.mjs'

const COLS_2 = [
  { id: 'law', title: '适用法律', prompt: '本合同适用哪一司法管辖区的法律？', type: 'text' },
  { id: 'coc', title: '控制权变更', prompt: '是否存在控制权变更条款？', type: 'yesno' }
]

test('增量同步（同步新文件）：检测新增文件、仅追加并运行新行、保留已确认/已修改格、记录 lastSyncedAt', async (t) => {
  const files = [
    { id: '1', path: '01-采购/合同A.docx', name: '合同A.docx' },
    { id: '2', path: '02-销售/合同B.docx', name: '合同B.docx' }
  ]
  const host = await seededHost({ files, cols: COLS_2 })
  await runAll(host, COLS_2, files)
  // 律师确认 1:law，修改 2:coc
  await host.call('docs.patch', {
    id: host.tableId,
    set: {
      'rv:1:law': { state: 'confirmed' },
      'rv:2:coc': { state: 'edited', short: 'no', note: '律师核对：实际无触发条款' }
    }
  })

  // 新增 2 份文件到项目
  host.opts.files.push(
    { id: '3', path: '01-采购/合同B-新增.docx', name: '合同B-新增.docx' },
    { id: '4', path: '03-租赁/合同C.docx', name: '合同C.docx' }
  )

  const p = await openPanel(host)
  t.after(() => p.close())
  const banner = p.q('.notice.sync')
  assert.ok(banner, '应显示增量同步提示条')
  assert.match(banner.textContent, /发现 2 份新文件/)

  p.q('[data-act="syncNew"]').click()
  await p.until(() => host.calls('extract.start').length === 2 && !M.isActiveRun(p.state().run))
  await tick(30)

  const secondRun = host.calls('extract.start')[1].params
  assert.deepEqual(secondRun.files.sort(), ['3', '4'], '同步只运行新文件，不重跑旧文件')
  assert.equal(p.state().T.rows.length, 4)
  // 顺序按项目自然文件夹顺序排列：01-采购/合同A, 01-采购/合同B-新增, 02-销售/合同B, 03-租赁/合同C
  assert.deepEqual([...p.state().T.rows.map((r) => r.fileId)], ['1', '3', '2', '4'])
  assert.ok(p.state().T.meta.lastSyncedAt, '记录 lastSyncedAt 时间戳')
  assert.equal(p.state().T.rv.get('1:law').state, 'confirmed', '已确认格不被触碰')
  assert.equal(p.state().T.rv.get('2:coc').state, 'edited', '已修改格不被触碰')
  assert.equal(p.q('.notice.sync'), null, '同步完后提示条消失')
})

test('10 行试跑（先试跑前 10 行）→ 律师微调 → 跑剩余 N 份，不重跑已完成的 10 行', async (t) => {
  const files = Array.from({ length: 15 }, (_, i) => ({
    id: String(i + 1),
    path: '01-合同/合同-' + String(i + 1).padStart(2, '0') + '.docx',
    name: '合同-' + String(i + 1).padStart(2, '0') + '.docx'
  }))
  const host = makeHost({ files, filesPerStep: 5 })
  const p = await openPanel(host)
  t.after(() => p.close())

  // 在设置页全选 15 份文件：应出现「先试跑前 10 行」
  p.q('input[data-sall="1"]').click()
  await tick(20)
  const dryBtn = p.q('[data-act="startDryRun"]')
  assert.ok(dryBtn, '超过 10 份文件时设置页应显示先试跑前 10 行')
  dryBtn.click()

  await p.until(() => p.state().phase === 'grid' && host.calls('extract.start').length === 1 && !M.isActiveRun(p.state().run))
  await tick(30)

  const firstStart = host.calls('extract.start')[0].params
  assert.equal(firstStart.files.length, 10, '试跑只运行前 10 行')

  // 律师确认第 1 行第 1 列
  const firstColId = p.state().T.cols[0].id
  p.cell('1', firstColId).querySelector('button').click()
  await tick(15)
  p.q('[data-act="confirm"]').click()
  await tick(25)

  // 顶部按钮应显示「跑剩余 5 份」
  const remBtn = p.q('[data-act="runPending"]')
  assert.ok(remBtn, '试跑结束后应显示运行剩余按钮')
  assert.match(remBtn.textContent, /跑剩余 5 份/)

  remBtn.click()
  await p.until(() => host.calls('extract.start').length === 2 && !M.isActiveRun(p.state().run))
  await tick(30)

  const secondStart = host.calls('extract.start')[1].params
  assert.equal(secondStart.files.length, 5, '只跑剩余 5 份，不重跑前 10 行')
  assert.deepEqual(secondStart.files.sort((a, b) => +a - +b), ['11', '12', '13', '14', '15'])
  assert.equal(p.state().T.rv.get('1:' + firstColId).state, 'confirmed', '前 10 行的律师确认保留')
  assert.equal(p.q('[data-act="runPending"]'), null, '全部跑完后按钮消失')
})

test('导入尽调清单生列（DRL）：解析清单、勾选/编辑/删除建议列后批量加入表格并运行', async (t) => {
  const files = [
    { id: '1', path: '01-合同/主合同.docx', name: '主合同.docx' },
    { id: '99', path: '00-清单/并购尽调清单.docx', name: '并购尽调清单.docx' }
  ]
  const host = await seededHost({
    files,
    cols: [COLS_2[0]],
    parseDrl: async (params) => {
      assert.equal(params.fileId, '99')
      return {
        sourceName: '并购尽调清单.docx',
        columns: [
          { title: '违约金上限', prompt: '违约金是否有上限比例？', type: 'amount' },
          { title: '保密期限', prompt: '保密义务期限为多久？', type: 'text' },
          { title: '不要这一列', prompt: '冗余问题', type: 'yesno' }
        ]
      }
    }
  })
  await runAll(host, [COLS_2[0]], files)

  const p = await openPanel(host)
  t.after(() => p.close())

  p.q('[data-act="questions"]').click(); await tick(15)
  p.q('[data-act="openDrl"]').click(); await tick(15)
  p.q('#drl-file').value = '99'
  p.q('[data-act="drlParseFile"]').click()
  await p.until(() => p.qa('.drl-item').length === 3)

  // 取消勾选第 3 项，修改第 1 项标题
  const cb2 = p.q('input[data-drlcheck="2"]')
  cb2.checked = false
  cb2.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  await tick(10)
  const title0 = p.q('input[data-drltitle="0"]')
  title0.value = '违约金比例'
  title0.dispatchEvent(new p.w.Event('input', { bubbles: true }))
  await tick(10)

  assert.match(p.q('[data-act="drlApply"]').textContent, /加入所选 2 列/)
  p.q('[data-act="drlApply"]').click()
  await p.until(() => host.calls('extract.start').length === 2 && !M.isActiveRun(p.state().run))
  await tick(20)

  const colTitles = [...p.state().T.cols.map((c) => c.title)]
  assert.deepEqual(colTitles, ['适用法律', '违约金比例', '保密期限'])
})

test('条件依赖列 + 单列参考标准（Playbook）：防环校验、dependency_skipped 清晰呈现、查看依赖列与打开参考标准', async (t) => {
  // DAG 防环纯逻辑测试
  const dagCols = [
    { id: 'a', title: 'A', prompt: 'pa', type: 'text' },
    { id: 'b', title: 'B', prompt: 'pb', type: 'text', dependsOnColumnIds: ['a'] }
  ]
  assert.equal(M.wouldCreateCycle(dagCols, 'a', 'b'), true, 'a 依赖 b 会形成环')
  assert.equal(M.wouldCreateCycle(dagCols, 'c', 'b'), false, 'c 依赖 b 合法')

  const files = [
    { id: '1', path: '01-合同/合同甲.docx', name: '合同甲.docx' },
    { id: '2', path: '01-合同/合同乙.docx', name: '合同乙.docx' },
    { id: 'pb1', path: '00-标准/标准审查手册.docx', name: '标准审查手册.docx' }
  ]
  const host = await seededHost({
    files,
    cols: [COLS_2[0]],
    answer: (fid, col) => {
      if (col.id === 'law') {
        if (fid === '2') return { basis: 'silent', verified: true, value: { type: 'text', text: '' }, quotes: [] }
        return { basis: 'clause', verified: true, value: { type: 'text', text: '中华人民共和国法律', reason: '第10条' }, quotes: [{ text: '适用中国法', locator: { type: 'docx', quote: '适用中国法', occurrence: 1 } }] }
      }
      return { basis: 'clause', verified: true, value: { type: 'text', text: '符合标准审查手册', reason: '与参考标准一致' }, quotes: [{ text: '仲裁条款', locator: { type: 'docx', quote: '仲裁条款', occurrence: 1 } }] }
    }
  })
  await runAll(host, [COLS_2[0]], files)

  const p = await openPanel(host)
  t.after(() => p.close())

  // 打开「问题」→「加一列」→ 展开高级设置，勾选依赖「适用法律」并挂载「标准审查手册.docx」
  p.q('[data-act="questions"]').click(); await tick(15)
  p.q('[data-act="addColOpen"]').click(); await tick(15)
  p.q('[data-act="toggleAdvCol"]').click(); await tick(15)
  p.q('#nc-name').value = '争议解决合规性'
  p.q('#nc-q').value = '基于适用法律，争议解决机制是否偏离标准？'
  const depBox = p.q('input[data-dep="nc"][value="law"]')
  assert.ok(depBox, '应列出可依赖的列')
  depBox.checked = true
  p.q('#nc-pb').value = 'pb1'

  p.q('[data-act="addCol"]').click()
  await p.until(() => host.calls('extract.start').length === 2 && !M.isActiveRun(p.state().run))
  await tick(30)

  const startCall = host.calls('extract.start')[1].params
  const addedColSpec = startCall.columns.find((c) => c.title === '争议解决合规性')
  assert.deepEqual(addedColSpec.dependsOnColumnIds, ['law'])
  assert.equal(addedColSpec.playbookFileId, 'pb1')

  // 文件 2 的「适用法律」是未约定 -> 依赖列自动跳过，且不是整行报错
  const addedColId = addedColSpec.id
  const skipCell = p.cell('2', addedColId)
  assert.ok(skipCell.classList.contains('c-skipped'), '跳过格带 c-skipped 样式')
  assert.match(skipCell.textContent, /已跳过/)

  // 点开跳过格：右侧栏显示参考标准条与「查看依赖列」按钮
  skipCell.querySelector('button').click()
  await tick(20)
  assert.ok(p.q('.pb-bar'), '右侧栏显示挂载的参考标准')
  assert.match(p.q('.pb-bar').textContent, /标准审查手册\.docx/)
  p.q('[data-act="openPlaybook"]').click()
  await tick(10)
  assert.equal(host.calls('ui.openFile').at(-1).params.fileId, 'pb1', '点击打开标准跳转到 playbook 文件')

  p.q('[data-act="jumpDep"]').click()
  await tick(15)
  assert.equal(p.state().sel.col, 'law', '点击查看依赖列直达依赖格')
})

test('文件组（多份合并为一行）：按子文件夹分组、成员级引文标注与精确跳转、手动合并与拆分', async (t) => {
  const files = [
    { id: '10', path: '01-并购协议/01-主合同.docx', name: '01-主合同.docx' },
    { id: '11', path: '01-并购协议/02-补充协议一.docx', name: '02-补充协议一.docx' },
    { id: '20', path: '02-独立协议.docx', name: '02-独立协议.docx' }
  ]
  const host = await seededHost({
    files,
    cols: [COLS_2[0]],
    text: (fid) => fid === '11' ? '第一条 经双方协商，本合同变更为适用新加坡法律。' : '主合同正文适用中国法律。',
    answer: (fid, col, meta) => {
      if (meta && meta.groupFileIds && meta.groupFileIds.includes('11')) {
        return {
          basis: 'clause', verified: true,
          value: { type: 'text', text: '新加坡法律（补充协议修改）', reason: '补充协议一第1条变更了适用法律' },
          quotes: [{
            text: '本合同变更为适用新加坡法律。',
            fileId: '11',
            fileName: '02-补充协议一.docx',
            locator: { type: 'docx', fileId: '11', fileName: '02-补充协议一.docx', quote: '本合同变更为适用新加坡法律。', occurrence: 1 }
          }]
        }
      }
      return { basis: 'clause', verified: true, value: { type: 'text', text: '中国法律', reason: '主文' }, quotes: [{ text: '主合同正文', locator: { type: 'docx', quote: '主合同正文', occurrence: 1 } }] }
    }
  })
  await runAll(host, [COLS_2[0]], files)

  const p = await openPanel(host)
  t.after(() => p.close())

  // 在「文件」抽屉点「按子文件夹分组」
  p.q('[data-act="files"]').click(); await tick(15)
  p.q('[data-act="autoGroup"]').click()
  await p.until(() => host.calls('extract.start').length === 2 && !M.isActiveRun(p.state().run))
  await tick(30)

  const grpRun = host.calls('extract.start')[1].params
  assert.deepEqual(grpRun.fileGroups['10'], ['10', '11'], 'extract.start 传递文件组成员列表')
  assert.equal(p.state().T.rows.length, 2, '3 份文件合并成 1 个文件组 + 1 份独立文件 = 2 行')

  // 网格行显示「2 份」文件组徽标
  const grpBadge = p.q('tr[data-row="10"] .ft.grp')
  assert.ok(grpBadge)
  assert.match(grpBadge.textContent, /2 份/)

  // 点开文件组格子：出处注明来自「02-补充协议一.docx」，点「在原文中打开」直跳 fileId='11'
  p.cell('10', 'law').querySelector('button').click()
  await tick(30)
  const where = p.q('.src-where')
  assert.match(where.textContent, /02-补充协议一\.docx/)
  p.q('.src-where .open').click()
  await tick(15)
  assert.equal(host.calls('ui.openFile').at(-1).params.fileId, '11', '点击在原文中打开直接跳到具体成员文件')

  // 拆分文件组恢复为独立行
  p.q('[data-act="files"]').click(); await tick(15)
  p.q('[data-act="ungroup"]').click()
  await tick(30)
  assert.equal(p.state().T.rows.length, 3, '拆分后恢复为 3 个独立文件行')
})

test('Round-4 Polish #2：点击「加入并运行这一列」立即切为运行中/停止态，不闪烁「运行 N 格」', async (t) => {
  const files = [
    { id: '1', path: '01/A.docx', name: 'A.docx' },
    { id: '2', path: '01/B.docx', name: 'B.docx' },
    { id: '3', path: '01/C.docx', name: 'C.docx' }
  ]
  const host = await seededHost({ files, cols: [COLS_2[0]] })
  await runAll(host, [COLS_2[0]], files)
  host.opts.autoStep = false

  // 延迟 docs.patch 返回以放大过渡态窗口
  const origCall = host.call
  let releasePatch
  host.call = async (method, params) => {
    if (method === 'docs.patch' && params.set && Object.keys(params.set).some((k) => k.startsWith('col:'))) {
      await new Promise((r) => { releasePatch = r })
    }
    return origCall(method, params)
  }

  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="questions"]').click(); await tick(15)
  p.q('[data-act="addColOpen"]').click(); await tick(15)
  p.q('#nc-name').value = '违约金'
  p.q('#nc-q').value = '违约金条款怎么约定？'
  p.q('[data-act="addCol"]').click()

  // 立刻检查（甚至在 docs.patch 还没返回之前！）
  assert.equal(p.q('[data-act="runPending"]'), null, '过渡态绝不闪出「运行 N 格」按钮')
  assert.ok(p.q('[data-act="stop"]'), '过渡态立即显示「停止」按钮')
  assert.match(p.q('.tr-run').textContent, /正在运行“违约金” 0 \/ 3 格/)

  releasePatch()
  await p.until(() => host.calls('extract.start').length === 2)
  host.finishAll()
  await p.until(() => !M.isActiveRun(p.state().run))
})

test('Word 表格导出、打开 OCR 设置、英文全界面（en-US）零中文残留', async (t) => {
  const files = [
    { id: '1', path: '01/Contract-A.docx', name: 'Contract-A.docx' },
    { id: '2', path: '01/Scan-B.pdf', name: 'Scan-B.pdf' }
  ]
  const host = await seededHost({
    files,
    cols: [{ id: 'law', title: 'Governing law', prompt: 'Which jurisdiction law governs this agreement?', type: 'text' }],
    failures: { '2': 'ocr_not_allowed' },
    answer: () => ({ basis: 'clause', verified: true, value: { type: 'text', text: 'New York law', reason: 'Section 12' }, quotes: [{ text: 'governed by New York law', locator: { type: 'docx', quote: 'governed by New York law', occurrence: 1 } }] })
  })
  // 重命名表为英文以检验整个界面无中文残留
  await host.call('docs.rename', { id: host.tableId, name: 'Material Contracts Review' })
  await runAll(host, [{ id: 'law', title: 'Governing law', prompt: 'Which jurisdiction law governs this agreement?', type: 'text' }], files)

  // 新增 1 份文件触发增量同步提示条（一并测英文同步提示条）
  host.opts.files.push({ id: '3', path: '01/Contract-C.docx', name: 'Contract-C.docx' })

  const p = await openPanel(host, { language: 'en-US' })
  t.after(() => p.close())

  // 1) 检查英文主网格 + 同步提示条 + OCR 按钮：零汉字残留
  assert.ok(!/[\u4e00-\u9fff]/.test(p.doc.body.textContent), 'English grid UI must have zero Chinese characters: ' + p.doc.body.textContent)
  assert.match(p.q('.notice.sync').textContent, /1 new files found/)

  // 2) 点击「Open OCR settings」调用 ui.openSettings({ section: 'ocr' })
  const ocrBtn = p.q('[data-act="openOcr"]')
  assert.ok(ocrBtn, 'Scan row shows Open OCR settings button')
  ocrBtn.click()
  await tick(15)
  assert.deepEqual(host.calls('ui.openSettings').at(-1).params, { section: 'ocr' })

  // 3) 检查各个英文抽屉（Questions / DRL / Files）：全部零汉字残留
  for (const act of ['questions', 'openDrl', 'files']) {
    p.q('[data-act="' + act + '"]').click()
    await tick(15)
    assert.ok(!/[\u4e00-\u9fff]/.test(p.doc.body.textContent), 'English panel ' + act + ' must have zero Chinese characters')
  }

  // 4) Word (.docx) 导出通过 files.download 写出合法 docx ZIP 包
  let downloadedBytes = null
  const origCall = host.call
  host.call = async (method, params) => {
    if (method === 'files.download') downloadedBytes = params
    return origCall(method, params)
  }
  p.q('[data-act="export"]').click(); await tick(10)
  p.q('[data-m="ex"][data-f="docx"]').click()
  await p.until(() => downloadedBytes !== null)
  assert.ok(downloadedBytes.name.endsWith('.docx'))
  assert.ok(ArrayBuffer.isView(downloadedBytes.data) && downloadedBytes.data.length > 1000)
  assert.equal(downloadedBytes.data[0], 0x50)
  assert.equal(downloadedBytes.data[1], 0x4b)
})

test('Codex R1 回归：文件组合并/拆分重验答案范围（含已确认格）、排除 off 行、成员名展示、乐观停止、DRL 防竞态、高级设置草稿、大项目完整列表与依赖跳过多语言', async (t) => {
  // 1) 文件组变更：已确认的单文件主合同并入文件组后必须重跑并要求重新复核；拆分后主文件标为待重跑，且 off 行不被自动分组
  const files = [
    { id: '1', path: '01-并购/主合同.docx', name: '主合同.docx' },
    { id: '2', path: '01-并购/补充协议.docx', name: '补充协议.docx' },
    { id: '3', path: '02-已排除/合同X.docx', name: '合同X.docx' },
    { id: '4', path: '02-已排除/合同Y.docx', name: '合同Y.docx' }
  ]
  const host = await seededHost({
    files,
    cols: [COLS_2[0]],
    answer: (f, c, meta) => ({
      basis: 'clause', verified: true,
      value: { type: 'text', text: meta && meta.groupFileIds ? 'GROUP ANSWER' : 'SINGLE ANSWER', reason: 'clause' },
      quotes: []
    })
  })
  await runAll(host, [COLS_2[0]], files)
  await host.call('docs.patch', {
    id: host.tableId,
    set: {
      'rv:1:law': { state: 'confirmed', aiHash: 'h' },
      'row:3': { fileId: '3', pathAtAdd: '02-已排除/合同X.docx', order: 2, off: true },
      'row:4': { fileId: '4', pathAtAdd: '02-已排除/合同Y.docx', order: 3, off: true }
    }
  })

  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('[data-act="files"]').click(); await tick(15)
  p.q('[data-act="autoGroup"]').click()
  await p.until(() => host.calls('extract.start').length === 2 && !M.isActiveRun(p.state().run))
  await tick(30)

  // 已排除的 02-已排除 目录保持 off、不被自动合并
  assert.equal(p.state().T.rows.filter((r) => r.off).length, 2, 'off 行不被自动分组')
  // 已确认的主文件并入文件组后，必须重跑出 GROUP ANSWER 并标记需重新核对（不再沿用旧单文件答案）
  assert.match(p.cell('1', 'law').textContent, /GROUP ANSWER/)
  assert.ok(p.cell('1', 'law').classList.contains('c-check'), '原单文件确认在组变更后转为需重新核对')
  // 网格行 meta 与文件抽屉都展示成员文件名（memberNames）
  assert.match(p.q('tr[data-row="1"] .fmeta').textContent, /主合同\.docx.*补充协议\.docx/)

  // 拆分文件组：原主文件上的整组答案标为待重跑（stale），不会直接充当主合同单文件答案
  if (!p.q('.grp-members')) { p.q('[data-act="files"]').click(); await tick(15) }
  assert.match(p.q('.grp-members').textContent, /主合同\.docx.*补充协议\.docx/)
  p.q('[data-act="ungroup"]').click()
  await tick(30)
  assert.ok(p.cell('1', 'law').classList.contains('c-stale'), '拆分后原整组答案标为待重跑')
  assert.ok(p.q('[data-act="runPending"]'), '拆分后顶部给出运行待重跑格按钮')

  // 2) 乐观启动阶段点击停止：阻止后续 extract.start 发起
  const origCall = host.call
  let releaseColPatch
  host.call = async (method, params) => {
    if (method === 'docs.patch' && params.set && Object.keys(params.set).some((k) => k.startsWith('col:'))) {
      await new Promise((r) => { releaseColPatch = r })
    }
    return origCall(method, params)
  }
  const startsBefore = host.calls('extract.start').length
  p.q('[data-act="questions"]').click(); await tick(15)
  p.q('[data-act="addColOpen"]').click(); await tick(15)
  p.q('#nc-name').value = '取消测试列'
  p.q('#nc-q').value = '会被取消吗？'
  p.q('[data-act="addCol"]').click()
  assert.ok(p.q('[data-act="stop"]'), '乐观启动显示停止按钮')
  p.q('[data-act="stop"]').click()
  await tick(10)
  releaseColPatch()
  await tick(40)
  assert.equal(host.calls('extract.start').length, startsBefore, '乐观阶段点停止后不再发起 extract.start')
  host.call = origCall

  // 3) 高级设置草稿在侧栏重绘期间保留不丢失
  p.q('[data-act="questions"]').click(); await tick(15)
  p.q('[data-act="editQ"][data-col="law"]').click(); await tick(15)
  p.q('[data-act="toggleAdvCol"]').click(); await tick(15)
  const pbSel = p.q('#eq-pb')
  pbSel.value = '2'
  pbSel.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  // 模拟运行期间轮询触发的侧栏重绘
  p.q('[data-act="toggleAdvCol"]').click(); await tick(10)
  p.q('[data-act="toggleAdvCol"]').click(); await tick(10)
  assert.equal(p.q('#eq-pb').value, '2', '高级设置参考标准草稿跨折叠/重绘保留')

  // 4) DRL 解析过程中关闭侧栏：旧请求返回不报错、不污染状态
  let resolveDrl
  host.opts.parseDrl = () => new Promise((r) => { resolveDrl = r })
  p.q('[data-act="openDrl"]').click(); await tick(10)
  p.q('#drl-file').value = '1'
  p.q('[data-act="drlParseFile"]').click(); await tick(10)
  p.q('[data-act="drlClose"]').click(); await tick(10)
  resolveDrl({ sourceName: '主合同.docx', columns: [{ title: '迟到列', prompt: 'x', type: 'text' }] })
  await tick(20)
  assert.equal(p.state().drl, null, '关闭 DRL 后的迟到响应被丢弃')

  // 5) 依赖跳过原因按当前界面语言本地化（中文宿主原因在英文界面不漏汉字）
  const enHost = await seededHost({
    files: [{ id: '1', path: '01/A.docx', name: 'A.docx' }],
    cols: [
      { id: 'law', title: 'Governing law', prompt: 'Law?', type: 'text' },
      { id: 'arb', title: 'Arbitration', prompt: 'Arbitration?', type: 'text', dependsOnColumnIds: ['law'] }
    ],
    answer: (f, col) => col.id === 'law'
      ? { basis: 'silent', verified: true, value: { type: 'text', text: '' }, quotes: [] }
      : { basis: 'clause', verified: true, value: { type: 'text', text: 'ICC' }, quotes: [] }
  })
  await enHost.call('docs.rename', { id: enHost.tableId, name: 'Review' })
  await runAll(enHost, [
    { id: 'law', title: 'Governing law', prompt: 'Law?', type: 'text' },
    { id: 'arb', title: 'Arbitration', prompt: 'Arbitration?', type: 'text', dependsOnColumnIds: ['law'] }
  ], [{ id: '1', path: '01/A.docx', name: 'A.docx' }])
  // 强行注入中文宿主 detail 模拟跨语言重开
  enHost.tables.get(enHost.tableId).cells.get('1:arb').failure.detail = '依赖列「适用法律」未约定，已跳过'
  const enP = await openPanel(enHost, { language: 'en-US' })
  t.after(() => enP.close())
  assert.ok(!/[\u4e00-\u9fff]/.test(enP.doc.body.textContent), '英文界面依赖跳过提示不泄露中文宿主 detail')
  assert.match(enP.cell('1', 'arb').textContent, /Dependency "Governing law" not stated or unread/)
})

test('Codex R2 回归：上游修改/重跑使下游依赖列标待重跑、跳过格改问题后可重跑、删依赖列自动清理引用、超上限 DRL 拒绝不丢弃、手动分组搜索保焦点、DRL 160s 超时', async (t) => {
  const files = Array.from({ length: 25 }, (_, i) => ({
    id: String(i + 1), path: '01-合同/文件-' + String(i + 1).padStart(2, '0') + '.docx', name: '文件-' + String(i + 1).padStart(2, '0') + '.docx'
  }))
  const cols = [
    { id: 'law', title: '适用法律', prompt: '适用哪国法？', type: 'text' },
    { id: 'arb', title: '合规性', prompt: '是否符合适用法律？', type: 'text', dependsOnColumnIds: ['law'] }
  ]
  const host = await seededHost({
    files,
    cols,
    answer: (fid, col) => {
      if (col.id === 'law') {
        if (fid === '2') return { basis: 'silent', verified: true, value: { type: 'text', text: '' }, quotes: [] }
        return { basis: 'clause', verified: true, value: { type: 'text', text: '英国法', reason: '第1条' }, quotes: [] }
      }
      return { basis: 'clause', verified: true, value: { type: 'text', text: '符合英国法', reason: '依据适用法律' }, quotes: [] }
    }
  })
  await runAll(host, cols, files.slice(0, 2))

  const p = await openPanel(host)
  t.after(() => p.close())

  // 1) 上游列「适用法律」被律师修改后，下游「合规性」立刻标待重跑（stale）并进 pendingTargets
  p.cell('1', 'law').querySelector('button').click(); await tick(15)
  p.q('[data-act="edit"]').click(); await tick(15)
  p.q('#ed-v').value = '新加坡法'
  p.q('[data-act="saveEdit"]').click(); await tick(25)
  assert.ok(p.cell('1', 'arb').classList.contains('c-stale'), '上游被修改后下游依赖格标为待重跑')
  assert.ok(M.pendingTargets({
    files: p.state().files, cells: p.state().cells, cols: p.state().T.cols, rows: p.state().T.rows,
    rv: p.state().T.rv, run: p.state().run, runFiles: p.state().runFiles
  }, (k) => k).some(([f, c]) => f === '1' && c === 'arb'), '下游待重跑格进入 pendingTargets')

  // 2) 跳过格所在列移除依赖后，原跳过格不再停留在已跳过，立刻变为可运行
  assert.ok(p.cell('2', 'arb').classList.contains('c-skipped'))
  p.q('[data-act="questions"]').click(); await tick(15)
  p.q('[data-act="editQ"][data-col="arb"]').click(); await tick(15)
  const depCb = p.q('input[data-dep="eq"][value="law"]')
  depCb.checked = false
  depCb.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  p.q('[data-act="saveQ"][data-col="arb"]').click(); await tick(25)
  assert.ok(!p.cell('2', 'arb').classList.contains('c-skipped'), '移除依赖后跳过格不再保持已跳过')

  // 3) 删除上游列：自动清理下游列的 dependsOnColumnIds，撤销时恢复
  p.state().T.cols.find((c) => c.id === 'arb').dependsOnColumnIds = ['law']
  if (p.state().panel !== 'questions') { p.q('[data-act="questions"]').click(); await tick(15) }
  p.q('[data-act="delCol"][data-col="law"]').click(); await tick(15)
  assert.equal(p.state().T.cols.find((c) => c.id === 'arb').dependsOnColumnIds, undefined, '删上游列后清理悬空依赖引用')
  p.q('[data-toastact="1"]').click(); await tick(15)
  assert.deepEqual([...p.state().T.cols.find((c) => c.id === 'arb').dependsOnColumnIds], ['law'], '撤销删除后恢复依赖引用')

  // 4) 手动分组搜索输入框（>20 独立行）：键入字符重绘后焦点不丢失
  p.q('[data-act="files"]').click(); await tick(15)
  p.q('[data-act="toggleGrpManual"]').click(); await tick(15)
  const gs = p.q('#grp-search')
  assert.ok(gs, '超过 20 行显示手动分组搜索框')
  gs.focus()
  gs.value = '25'
  gs.dispatchEvent(new p.w.Event('input', { bubbles: true }))
  await tick(10)
  assert.equal(p.doc.activeElement && p.doc.activeElement.id, 'grp-search', '搜索过滤重绘后焦点保留在 #grp-search')

  // 5) 超上限 DRL 导入拒绝并保留选择不悄悄截断；且 parseDrl 传递 160s 超时选项
  let seenDrlOpts = null
  const origAwdCall = p.w.awd.call
  p.w.awd.call = (method, params, opts) => {
    if (method === 'extract.parseDrl') seenDrlOpts = opts
    return origAwdCall(method, params, opts)
  }
  while (p.state().T.cols.length < 49) {
    const id = 'pad' + p.state().T.cols.length
    p.state().T.cols.push({ id, title: id, prompt: 'p', type: 'text', order: p.state().T.cols.length })
  }
  p.q('[data-act="questions"]').click(); await tick(15)
  p.q('[data-act="openDrl"]').click(); await tick(15)
  p.q('#drl-file').value = '1'
  p.q('[data-act="drlParseFile"]').click()
  await p.until(() => p.qa('.drl-item').length === 2)
  assert.ok(seenDrlOpts && seenDrlOpts.timeoutMs >= 150000, 'parseDrl 使用长超时避免 60s 误超时')
  p.q('[data-act="drlApply"]').click(); await tick(15)
  assert.equal(p.state().T.cols.length, 49, '超 50 列上限时拒绝导入、不悄悄截断')
  assert.ok(p.state().drl && p.state().drl.items.length === 2, '超上限时保留用户的 DRL 勾选清单')
})
