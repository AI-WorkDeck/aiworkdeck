// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真机录制第 3 轮（film round 3）的插件问题及对抗复核边界：
// #1 后端返回的文件夹列表轮询穿插导致表内与导出 Excel 顺序打散（含根级文件、多层嵌套、addFiles 顺序）；
// #2 设置页运行前 extract.estimate 还在估算时先写「开始后显示预计花费」（含 A->B 竞态、取消/重进重置、unknown_method 离页不报错）；
// #3 点击「需核对」等格子状态筛选时自动选中并横向滚到首个命中列（含 S.sel 为空、侧栏关闭、编辑中保护、rowmsg 不横滚、RTL 方向）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'

const wait = (ms) => new Promise((r) => setTimeout(r, ms))
const rowIds = (p) => p.qa('tr[data-row]').map((tr) => tr.dataset.row)
const chip = (p, k) => p.q('[data-chip="' + k + '"]')

function unzip(bytes) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  const eocd = bytes.length - 22
  const count = view.getUint16(eocd + 10, true)
  let at = view.getUint32(eocd + 16, true)
  const out = {}
  for (let i = 0; i < count; i++) {
    const size = view.getUint32(at + 20, true)
    const nameLen = view.getUint16(at + 28, true)
    const offset = view.getUint32(at + 42, true)
    const name = new TextDecoder().decode(bytes.subarray(at + 46, at + 46 + nameLen))
    const localNameLen = view.getUint16(offset + 26, true)
    out[name] = new TextDecoder().decode(bytes.subarray(offset + 30 + localNameLen, offset + 30 + localNameLen + size))
    at += 46 + nameLen
  }
  return out
}
const cellsOf = (xml) => [...xml.matchAll(/<row r="(\d+)">(.*?)<\/row>/g)].map((m) => [...m[2].matchAll(/<t xml:space="preserve">(.*?)<\/t>/g)].map((x) => x[1]))

// ---------------------------------------------------------------- #1
test('film r3 #1：后端文件列表轮询穿插（含根级与嵌套）时，建表、导出与后加文件均按路径分段聚拢排序', async (t) => {
  const SCRAMBLED = [
    { id: '1', path: '01-公司治理/B-决议2.docx' },
    { id: '2', path: '02-资质证照/许可证.docx' },
    { id: '3', path: '06-人力资源/劳动合同.docx' },
    { id: '4', path: '05-重大合同/5.1-采购合同/CJ-CG-10.docx' },
    { id: '5', path: '05-重大合同/5.2-销售合同/CJ-XS-01.docx' },
    { id: '6', path: '01-公司治理/A-决议1.docx' },
    { id: '7', path: '05-重大合同/5.1-采购合同/CJ-CG-2.docx' },
    { id: '8', path: '05-重大合同/总目录.docx' },
    { id: '9', path: '说明.docx' }
  ]
  const host = await seededHost({ files: SCRAMBLED })
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('input[data-sall]').click(); await tick()
  p.q('[data-act="startRun"]').click()
  await p.until(() => p.state().phase === 'grid' && p.qa('tr[data-row]').length === 9, 2000)

  // 根级文件(9) -> 01(6,1) -> 02(2) -> 05 直属(8) -> 05/5.1(7,4) -> 05/5.2(5) -> 06(3)
  const expectedOrder = ['9', '6', '1', '2', '8', '7', '4', '5', '3']
  assert.deepEqual(rowIds(p), expectedOrder, '表内按文件夹分组 + 同级优先 + 数值序排列')

  let bytes = null
  const call = host.call
  host.call = async (m, prm) => { if (m === 'files.download') bytes = prm.data; return call(m, prm) }
  p.q('[data-act="export"]').click(); await tick()
  p.q('[data-m="ex"][data-f="xlsx"]').click()
  await p.until(() => bytes)
  const files = unzip(bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes))
  const main = cellsOf(files['xl/worksheets/sheet1.xml'])
  assert.deepEqual(
    main.slice(1).map((r) => (r[1] ? r[1] + '/' : '') + r[0]),
    [
      '说明.docx',
      '01-公司治理/A-决议1.docx',
      '01-公司治理/B-决议2.docx',
      '02-资质证照/许可证.docx',
      '05-重大合同/总目录.docx',
      '05-重大合同/5.1-采购合同/CJ-CG-2.docx',
      '05-重大合同/5.1-采购合同/CJ-CG-10.docx',
      '05-重大合同/5.2-销售合同/CJ-XS-01.docx',
      '06-人力资源/劳动合同.docx'
    ],
    '导出 Excel 文件夹同组聚拢且数值序正确'
  )

  // 后加文件（按倒序勾选 id）也按 S.fileList 路径顺序追加
  host.opts.files.push(
    { id: '10', path: '05-重大合同/5.3-技术许可/CJ-XK-10.docx' },
    { id: '11', path: '05-重大合同/5.3-技术许可/CJ-XK-2.docx' }
  )
  host.emit('files.changed', {})
  await p.until(() => p.state().fileList.length === 11, 1000)
  p.q('[data-act="files"]').click(); await tick()
  p.q('[data-act="addFiles"]').click(); await tick()
  // 故意先勾 10 再勾 11（每次勾选会重画侧栏，分开取节点）
  const cb10 = p.q('input[data-addfile="10"]')
  cb10.checked = true; cb10.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  await tick()
  const cb11 = p.q('input[data-addfile="11"]')
  cb11.checked = true; cb11.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  await tick()
  p.q('[data-act="addRun"]').click()
  await p.until(() => p.qa('tr[data-row]').length === 11, 1000)
  assert.deepEqual(rowIds(p).slice(-2), ['11', '10'], '后加文件也按数值路径顺序排列')
})

// ---------------------------------------------------------------- #2
test('film r3 #2：设置页估算进行中显示「正在估算花费…」，并防 A->B 竞态、离页异常与取消后重进', async (t) => {
  const FILES = [
    { id: '1', path: '05-重大合同/合同1.docx' },
    { id: '2', path: '05-重大合同/合同2.docx' }
  ]
  // 1) A->B 竞态：先发出的慢请求 A 后返回时，不得覆盖已返回的新选择 B 的结果
  const resolvers = []
  const host = await seededHost({ files: FILES })
  const orig = host.call
  host.call = (m, params) => {
    if (m === 'extract.estimate') {
      host.log.push({ method: m, params })
      return new Promise((resolve, reject) => resolvers.push({ params, resolve, reject }))
    }
    return orig(m, params)
  }
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('input[data-sall]').click(); await tick()
  assert.match(p.q('.setup-foot .est').textContent, /正在估算花费…/)
  await p.until(() => resolvers.length === 1, 1000)
  // 切到「借款合同」模板（选择 B），不等 A 返回
  p.q('[data-tpl="loan"]').click(); await tick()
  assert.match(p.q('.setup-foot .est').textContent, /正在估算花费…/)
  await p.until(() => resolvers.length === 2, 1000)
  // B 先返回 ($0.12)，A 后返回 ($0.99)：界面保持 B 的 $0.12，不被 A 覆盖
  resolvers[1].resolve({ calls: 2, cents: 12, currency: 'USD', approximate: true })
  await tick(20)
  assert.match(p.q('.setup-foot .est').textContent, /约 US\$0\.12/)
  resolvers[0].resolve({ calls: 2, cents: 99, currency: 'USD', approximate: true })
  await tick(20)
  assert.match(p.q('.setup-foot .est').textContent, /约 US\$0\.12/, '过期的旧估算不能覆盖当前选择')

  // 2) 英文界面：estimating cost…
  const hEn = await seededHost({ files: FILES })
  let releaseEn
  const origEn = hEn.call
  hEn.call = (m, params) => {
    if (m === 'extract.estimate') {
      hEn.log.push({ method: m, params })
      return new Promise((resolve) => {
        releaseEn = () => resolve({ calls: 2, cents: 20, currency: 'USD', approximate: true })
      })
    }
    return origEn(m, params)
  }
  const pEn = await openPanel(hEn, { language: 'en-US' })
  t.after(() => pEn.close())
  pEn.q('input[data-sall]').click(); await tick()
  assert.match(pEn.q('.setup-foot .est').textContent, /estimating cost…/)
  await pEn.until(() => typeof releaseEn === 'function', 1000)
  releaseEn(); await tick(20)
  assert.match(pEn.q('.setup-foot .est').textContent, /about \$0\.20/)

  // 3) 临时错误后回退「开始后显示预计花费」、不死循环；点运行前取消 300ms 计时器；离页中 unknown_method 不抛 TypeError
  const hErr = await seededHost({ files: FILES })
  let errMode = 'timeout'
  const origErr = hErr.call
  hErr.call = (m, params) => {
    if (m === 'extract.estimate') {
      hErr.log.push({ method: m, params })
      if (errMode === 'timeout') return Promise.reject(Object.assign(new Error('timeout'), { code: 'timeout' }))
      if (errMode === 'hang-unknown') {
        return new Promise((_, reject) => setTimeout(() => reject(Object.assign(new Error('u'), { code: 'unknown_method' })), 50))
      }
      return Promise.resolve({ calls: 2, cents: 15, currency: 'USD', approximate: true })
    }
    return origErr(m, params)
  }
  const pErr = await openPanel(hErr)
  t.after(() => pErr.close())
  pErr.q('input[data-sall]').click(); await tick()
  assert.match(pErr.q('.setup-foot .est').textContent, /正在估算花费…/)
  await wait(450); await tick()
  assert.match(pErr.q('.setup-foot .est').textContent, /开始后显示预计花费/)
  await wait(450); await tick()
  assert.equal(hErr.calls('extract.estimate').length, 1, '临时失败后不陷入死循环')

  // 点「运行」：离页途中即使有延迟 unknown_method 也不抛错；且 300ms 内点运行不再重挂估算计时器
  errMode = 'hang-unknown'
  pErr.q('[data-tpl="loan"]').click(); await tick()
  await wait(350) // 让 hang-unknown 发出
  pErr.q('[data-act="startRun"]').click()
  await pErr.until(() => pErr.state().phase === 'grid', 2000)
  await wait(100) // 等延迟的 unknown_method 返回，不抛 TypeError

  // 4) 300ms 防抖内点运行且 docs.create 耗时 >350ms：不发出多余的 extract.estimate
  const hRun = await seededHost({ files: FILES })
  const origRun = hRun.call
  hRun.call = async (m, params) => {
    if (m === 'docs.create') await wait(380)
    return origRun(m, params)
  }
  const pRun = await openPanel(hRun)
  t.after(() => pRun.close())
  pRun.q('input[data-sall]').click(); await tick()
  pRun.q('[data-act="startRun"]').click()
  await pRun.until(() => pRun.state().phase === 'grid', 2000)
  assert.equal(hRun.calls('extract.estimate').length, 0, '点运行后即使建表超过 300ms 也不再触发预估')
})

// ---------------------------------------------------------------- #3
test('film r3 #3：点「需核对」自动选中并滚到命中列（含侧栏关/编辑中/rowmsg/RTL）', async (t) => {
  const FILES = [
    { id: '11', path: '05-重大合同/合同A.docx' },
    { id: '12', path: '05-重大合同/合同B.docx' },
    { id: '13', path: '05-重大合同/扫描件.pdf' }
  ]
  const COLS = [
    { id: 'coc', title: '控制权变更', prompt: '控制权变更？', type: 'text' },
    { id: 'asg', title: '转让限制', prompt: '转让限制？', type: 'text' },
    { id: 'excl', title: '排他 / 独家', prompt: '排他？', type: 'text' },
    { id: 'term', title: '合同期限', prompt: '合同期限？', type: 'text' }
  ]
  const answer = (fid, col) => {
    if (fid === '11' && col.id === 'coc') return { basis: 'clause', verified: true, value: { type: 'text', text: '须经乙方书面同意', reason: '第六条' }, quotes: [] }
    if (fid === '12' && col.id === 'term') return { basis: 'clause', verified: true, value: { type: 'text', text: '仅约定生效日，未约定期限', reason: '第十八条', check: { note: 'n' } }, quotes: [] }
    return { basis: 'silent', verified: true, value: { type: 'text', text: '未约定', reason: '全文已读' }, quotes: [] }
  }
  const host = await seededHost({ files: FILES, cols: COLS, answer, failures: { 13: 'no_text_layer' } })
  await runAll(host, COLS, FILES)

  // 场景 A（全新面板，S.sel === null，侧栏关闭）：直接点「需核对」→ 不擅自开侧栏，自动横向滚到 term 列
  const pFresh = await openPanel(host)
  t.after(() => pFresh.close())
  const wrapFresh = pFresh.q('.grid-wrap')
  Object.defineProperty(wrapFresh, 'clientWidth', { configurable: true, value: 640 })
  assert.equal(pFresh.state().sel, null)
  assert.equal(pFresh.state().panel, null)
  chip(pFresh, 'c:check').click(); await tick()
  assert.equal(pFresh.state().panel, null, '侧栏原本关闭时不擅自打开')
  assert.ok(wrapFresh.scrollLeft > 0, 'S.sel 为空时也横向滚到需核对列')

  // 场景 B：点「无结果」（rowmsg 扫描件行）→ 不横滚，保留左侧出错说明可见
  chip(pFresh, 'c:check').click(); await tick()
  wrapFresh.scrollLeft = 0
  pFresh.cell('12', 'term').querySelector('button').click(); await tick()
  wrapFresh.scrollLeft = 0
  chip(pFresh, 'c:nores').click(); await tick()
  assert.deepEqual(rowIds(pFresh), ['13'])
  assert.equal(wrapFresh.scrollLeft, 0, 'rowmsg 整行消息不触发横向滚动')

  // 场景 C：侧栏开在 11 的 coc 列，点击「需核对」→ 切到 12 的 term 列并横向滚出
  const p = await openPanel(host)
  t.after(() => p.close())
  const wrap = p.q('.grid-wrap')
  Object.defineProperty(wrap, 'clientWidth', { configurable: true, value: 640 })
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  chip(p, 'c:check').click(); await tick()
  assert.deepEqual(rowIds(p), ['12'])
  assert.deepEqual({ ...p.state().sel }, { row: '12', col: 'term' }, '自动选中首行的需核对列')
  assert.match(p.q('.side-body .ans').textContent, /仅约定生效日/)
  assert.ok(wrap.scrollLeft > 0)

  // 场景 D：取消筛选，在 12 的 coc 列上开启编辑框后再点「需核对」→ 保护编辑框，不切列、不横滚
  chip(p, 'c:check').click(); await tick()
  wrap.scrollLeft = 0
  p.cell('12', 'coc').querySelector('button').click(); await tick()
  p.q('[data-act="edit"]').click(); await tick()
  assert.equal(p.state().editing, true)
  wrap.scrollLeft = 0
  chip(p, 'c:check').click(); await tick()
  assert.deepEqual({ ...p.state().sel }, { row: '12', col: 'coc' }, '编辑中不被筛选切走选中格')
  assert.equal(p.state().editing, true, '编辑框不被关掉')
  assert.equal(wrap.scrollLeft, 0, '编辑中不横滚离开正在改的格子')

  // 场景 E：非编辑态，用户手动切到非命中列后在搜索框输入 → 不把用户手动选的列拉回 term
  p.q('[data-act="cancelEdit"]').click(); await tick()
  p.cell('12', 'coc').querySelector('button').click(); await tick()
  const s = p.q('#search'); s.value = '合同B'; s.dispatchEvent(new p.w.Event('input', { bubbles: true })); await tick()
  assert.deepEqual({ ...p.state().sel }, { row: '12', col: 'coc' }, '搜索时不擅自把手动选中的列拉走')

  // 场景 F：RTL（ar-SA）点「需核对」→ 往负方向滚出命中列
  const pRtl = await openPanel(host, { language: 'ar-SA' })
  t.after(() => pRtl.close())
  const wrapRtl = pRtl.q('.grid-wrap')
  Object.defineProperty(wrapRtl, 'clientWidth', { configurable: true, value: 640 })
  pRtl.cell('11', 'coc').querySelector('button').click(); await tick()
  chip(pRtl, 'c:check').click(); await tick()
  assert.deepEqual({ ...pRtl.state().sel }, { row: '12', col: 'term' })
  assert.ok(wrapRtl.scrollLeft < 0, 'RTL 横向滚动为负值：scrollLeft=' + wrapRtl.scrollLeft)
})
