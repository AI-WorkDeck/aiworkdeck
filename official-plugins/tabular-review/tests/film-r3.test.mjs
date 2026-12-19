// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真机录制第 3 轮（film round 3）的插件问题：
// #1 后端返回的文件夹列表轮询穿插导致表内与导出 Excel 顺序打散；
// #2 设置页运行前 extract.estimate 还在估算时先写「开始后显示预计花费」，误导用户不等估算回来就点运行；
// #3 点击「需核对」等格子状态筛选时，右侧栏停在首行未命中的「未约定」列，未自动选到并横向滚到首个命中列。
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
test('film r3 #1：后端文件列表轮询穿插时，建表与导出按路径分段自然聚拢排序', async (t) => {
  // 模拟真机第 3 轮后端返回的轮询穿插顺序：01、02、06、05/5.1、05/5.2、01(2)、05/5.1(2)...
  const SCRAMBLED = [
    { id: '1', path: '01-公司治理/B-决议2.docx' },
    { id: '2', path: '02-资质证照/许可证.docx' },
    { id: '3', path: '06-人力资源/劳动合同.docx' },
    { id: '4', path: '05-重大合同/5.1-采购合同/CJ-CG-10.docx' },
    { id: '5', path: '05-重大合同/5.2-销售合同/CJ-XS-01.docx' },
    { id: '6', path: '01-公司治理/A-决议1.docx' },
    { id: '7', path: '05-重大合同/5.1-采购合同/CJ-CG-2.docx' }
  ]
  const host = await seededHost({ files: SCRAMBLED })
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('input[data-sall]').click(); await tick()
  p.q('[data-act="startRun"]').click()
  await p.until(() => p.state().phase === 'grid' && p.qa('tr[data-row]').length === 7, 2000)

  const expectedOrder = ['6', '1', '2', '7', '4', '5', '3']
  assert.deepEqual(rowIds(p), expectedOrder, '表内按文件夹分组 + 数值序排列')

  // 导出 Excel 审阅表顺序一致
  let bytes = null
  const call = host.call
  host.call = async (m, prm) => { if (m === 'files.download') bytes = prm.data; return call(m, prm) }
  p.q('[data-act="export"]').click(); await tick()
  p.q('[data-m="ex"][data-f="xlsx"]').click()
  await p.until(() => bytes)
  const files = unzip(bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes))
  const main = cellsOf(files['xl/worksheets/sheet1.xml'])
  assert.deepEqual(
    main.slice(1).map((r) => r[1] + '/' + r[0]),
    [
      '01-公司治理/A-决议1.docx',
      '01-公司治理/B-决议2.docx',
      '02-资质证照/许可证.docx',
      '05-重大合同/5.1-采购合同/CJ-CG-2.docx',
      '05-重大合同/5.1-采购合同/CJ-CG-10.docx',
      '05-重大合同/5.2-销售合同/CJ-XS-01.docx',
      '06-人力资源/劳动合同.docx'
    ],
    '导出 Excel 文件夹同组聚拢且数值序正确'
  )
})

// ---------------------------------------------------------------- #2
test('film r3 #2：设置页估算进行中显示「正在估算花费…」，回来后更新为美元；老宿主与临时失败回退不死循环', async (t) => {
  const FILES = [
    { id: '1', path: '05-重大合同/合同1.docx' },
    { id: '2', path: '05-重大合同/合同2.docx' }
  ]
  // 1) 慢响应宿主：估算中显示「正在估算花费…」，完成后显示金额
  let releaseEstimate
  const host = await seededHost({ files: FILES })
  const orig = host.call
  host.call = (m, params) => {
    if (m === 'extract.estimate') {
      host.log.push({ method: m, params })
      return new Promise((resolve) => {
        releaseEstimate = () => resolve({ calls: 2, cents: 20, currency: 'USD', approximate: true })
      })
    }
    return orig(m, params)
  }
  const p = await openPanel(host)
  t.after(() => p.close())
  p.q('input[data-sall]').click(); await tick()
  assert.match(p.q('.setup-foot .est').textContent, /正在估算花费…/, '防抖期内显示正在估算花费')
  await p.until(() => typeof releaseEstimate === 'function', 1000)
  assert.match(p.q('.setup-foot .est').textContent, /正在估算花费…/, '请求在途时仍显示正在估算花费')
  releaseEstimate(); await tick(20)
  assert.match(p.q('.setup-foot .est').textContent, /约 US\$0\.20/, '宿主返回后显示实际预估花费')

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

  // 3) 临时错误后回退「开始后显示预计花费」，且不会自己无限重试
  const hErr = await seededHost({ files: FILES })
  const origErr = hErr.call
  hErr.call = (m, params) => {
    if (m === 'extract.estimate') {
      hErr.log.push({ method: m, params })
      return Promise.reject(Object.assign(new Error('timeout'), { code: 'timeout' }))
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
})

// ---------------------------------------------------------------- #3
test('film r3 #3：点击「需核对」筛选时自动选中该行命中列并横向滚到可见，不再停在「未约定」列', async (t) => {
  const FILES = [
    { id: '11', path: '05-重大合同/合同A.docx' },
    { id: '12', path: '05-重大合同/合同B.docx' },
    { id: '13', path: '05-重大合同/合同C.docx' }
  ]
  const COLS = [
    { id: 'coc', title: '控制权变更', prompt: '控制权变更？', type: 'text' },
    { id: 'asg', title: '转让限制', prompt: '转让限制？', type: 'text' },
    { id: 'excl', title: '排他 / 独家', prompt: '排他？', type: 'text' },
    { id: 'term', title: '合同期限', prompt: '合同期限？', type: 'text' }
  ]
  const answer = (fid, col) => {
    // 11：控制权变更正常有答案，无需核对
    if (fid === '11' && col.id === 'coc') return { basis: 'clause', verified: true, value: { type: 'text', text: '须经乙方书面同意', reason: '第六条' }, quotes: [] }
    // 12：前 3 列都是未约定，只有第 4 列 term 是需核对（复现真机 r3 t2q.png）
    if (fid === '12' && col.id === 'term') return { basis: 'clause', verified: true, value: { type: 'text', text: '仅约定生效日，未约定期限', reason: '第十八条', check: { note: 'n' } }, quotes: [] }
    return { basis: 'silent', verified: true, value: { type: 'text', text: '未约定', reason: '全文已读' }, quotes: [] }
  }
  const host = await seededHost({ files: FILES, cols: COLS, answer })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())

  // 给容器一个较窄宽度，确保第 4 列 term 初始在视口右侧外
  const wrap = p.q('.grid-wrap')
  Object.defineProperty(wrap, 'clientWidth', { configurable: true, value: 640 })

  // 场景 A：侧栏开在 11 的 coc 列，点击「需核对」筛选 → 切到 12 的 term 列并横向滚出
  p.cell('11', 'coc').querySelector('button').click(); await tick()
  assert.deepEqual({ ...p.state().sel }, { row: '11', col: 'coc' })
  chip(p, 'c:check').click(); await tick()
  assert.deepEqual(rowIds(p), ['12'])
  assert.deepEqual({ ...p.state().sel }, { row: '12', col: 'term' }, '自动选中首行的需核对列，而非停在未约定的 coc 列')
  assert.match(p.q('.side-body .ans').textContent, /仅约定生效日/, '右侧栏直接展示需核对格子的答案')
  assert.ok(wrap.scrollLeft > 0, '表格自动横向滚动，使需核对列露出：scrollLeft=' + wrap.scrollLeft)

  // 场景 B：取消筛选后点 12 的 coc（未约定），再点「需核对」→ 同行内也自动切到 term 列
  chip(p, 'c:check').click(); await tick()
  wrap.scrollLeft = 0
  p.cell('12', 'coc').querySelector('button').click(); await tick()
  assert.match(p.q('.side-body .ans').textContent, /未约定/)
  chip(p, 'c:check').click(); await tick()
  assert.deepEqual({ ...p.state().sel }, { row: '12', col: 'term' }, '同行切换筛选也跳到命中列')
  assert.match(p.q('.side-body .ans').textContent, /仅约定生效日/)
  assert.ok(wrap.scrollLeft > 0, '同行切换后横向滚到 term 列')

  // 场景 C：右侧栏关闭时点「需核对」→ 不擅自打开侧栏，仍自动横向滚到 term 列
  chip(p, 'c:check').click(); await tick()
  p.q('[data-act="closeSide"]').click(); await tick()
  assert.equal(p.state().panel, null)
  wrap.scrollLeft = 0
  chip(p, 'c:check').click(); await tick()
  assert.equal(p.state().panel, null, '侧栏原本关闭时不擅自打开')
  assert.ok(wrap.scrollLeft > 0, '侧栏关闭时也横向滚到需核对列')
})
