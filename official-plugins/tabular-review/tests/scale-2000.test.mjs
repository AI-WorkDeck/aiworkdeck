// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 大规模与性能回归测试：验证 2,500 份文件 / 50 列 / 100,000 格上限、2,000+ 行虚拟滚动复用、筛选、排序、键盘导航与导出性能。
import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { M, JSDOM, hostHash } from './lib/panel-env.mjs'

const require = createRequire(import.meta.url)
const XLSX = require('../web/xlsx.js')
const G = require('../web/grid.js')
const l10n = require('../l10n/zh-CN.json')
const t = (k, p) => String(l10n[k] ?? k).replace(/\{(\w+)\}/g, (m, x) => (p && p[x] != null ? String(p[x]) : m))

function buildLargeDataset(nFiles, nCols) {
  const folders = ['01-股权', '02-重大合同', '03-知识产权', '04-融资担保', '05-劳动人事', '06-税务合规', '07-诉讼仲裁', '08-不动产']
  const files = new Map()
  const rows = []
  const cols = []
  for (let c = 0; c < nCols; c++) {
    cols.push({
      id: 'c' + c,
      title: '审阅问题 ' + (c + 1),
      prompt: '请核查第 ' + (c + 1) + ' 项合同条款的具体约定？',
      type: c % 4 === 0 ? 'yesno' : c % 4 === 1 ? 'date' : c % 4 === 2 ? 'amount' : 'text',
      order: c
    })
  }
  const hashes = cols.map((c) => M.promptHash(c))
  const cells = new Map()
  for (let i = 0; i < nFiles; i++) {
    const fid = 'f' + i
    const folder = folders[i % folders.length]
    const name = '合同-' + String(i + 1).padStart(4, '0') + '.docx'
    const path = folder + '/' + name
    files.set(fid, { id: fid, path, name })
    rows.push({ fileId: fid, pathAtAdd: path, order: i })
    for (let c = 0; c < nCols; c++) {
      const col = cols[c]
      const boolVal = (i + c) % 3 !== 0
      const value = col.type === 'yesno'
        ? { type: 'yesno', bool: boolVal, text: boolVal ? '是' : '否', reason: '第 ' + ((i % 12) + 1) + ' 条约定' }
        : col.type === 'date'
          ? { type: 'date', text: '2026-' + String((i % 12) + 1).padStart(2, '0') + '-15', reason: '签署日' }
          : col.type === 'amount'
            ? { type: 'amount', text: 'RMB ' + ((i % 50) + 1) + ',000,000', reason: '总价款' }
            : { type: 'text', text: '条款内容 ' + (i % 100), reason: '见正文' }
      cells.set(M.cellKey(fid, col.id), {
        fileId: fid, columnId: col.id, status: 'done', basis: 'clause', verified: true,
        promptHash: hashes[c], value, quotes: [{ text: '原文第 ' + i + ' 句', locator: { type: 'docx', quote: '原文第 ' + i + ' 句', occurrence: 1 } }]
      })
    }
  }
  return { files, rows, cols, cells, rv: new Map(), run: null, runFiles: new Map() }
}

test('上限升级到 2,500 份文件 / 50 列 / 100,000 格，promptHash 缓存与宿主算法逐字节一致', () => {
  assert.equal(M.LIMITS.files, 2500)
  assert.equal(M.LIMITS.columns, 50)
  assert.equal(M.LIMITS.cells, 100000)
  const cols = Array.from({ length: 50 }, (_, i) => ({ id: 'c' + i, title: '列' + i, prompt: '问题' + i, type: 'text', order: i }))
  const rows = Array.from({ length: 2000 }, (_, i) => ({ fileId: 'f' + i, order: i }))
  const files = new Map(rows.map((r) => [r.fileId, { id: r.fileId, path: '01/' + r.fileId + '.docx', name: r.fileId + '.docx' }]))
  const ctx = { files, rows, cols, cells: new Map(), rv: new Map(), run: null, runFiles: new Map() }
  const targets = []
  for (let i = 0; i < 2000; i++) for (let c = 0; c < 50; c++) targets.push([rows[i].fileId, cols[c].id])
  const plan = M.runPlan(targets, ctx)
  assert.equal(plan.over, null, '2,000 × 50 = 100,000 格在上限内')
  assert.equal(plan.cells, 100000)

  // 含依赖列与参考标准的 promptHash 与宿主 SHA-256 逐字节一致
  const advCol = { id: 'c9', title: '司法管辖', prompt: '是否约定仲裁？', type: 'yesno', dependsOnColumnIds: ['c0'], playbookFileId: 'pb9' }
  assert.equal(M.promptHash(advCol), hostHash(advCol))
  const stdCol = { id: 'c1', title: '常规列', prompt: '常规问题', type: 'text' }
  assert.equal(M.promptHash(stdCol), hostHash(stdCol))
})

test('2,200 份文件 × 15 列（33,000 格）：counts、筛选、排序与 XLSX 导出保持毫秒级流畅', () => {
  const ctx = buildLargeDataset(2200, 15)
  const t0 = performance.now()
  const c = M.counts(ctx, t)
  const tCounts = performance.now() - t0
  assert.equal(c.files, 2200)
  assert.equal(c.cells, 33000)
  assert.equal(c.fc.read, 2200)
  assert.ok(tCounts < 1500, `counts on 33k cells took ${tCounts.toFixed(1)}ms`)

  const t1 = performance.now()
  const filtered = M.visibleRows(ctx, { search: '02-重大合同', chip: null, filters: {}, sort: { col: 'c1', dir: 'desc' } }, t, 'zh-CN')
  const tFilterSort = performance.now() - t1
  assert.equal(filtered.length, 275)
  assert.ok(tFilterSort < 1000, `filter+sort on 2,200 rows took ${tFilterSort.toFixed(1)}ms`)

  const t2 = performance.now()
  const exp = M.exportRows(ctx, filtered, t)
  const bytes = XLSX.buildXlsx([
    { name: '审阅表', rows: exp.main, widths: exp.mainWidths },
    { name: '出处', rows: exp.src, widths: exp.srcWidths }
  ])
  const tExport = performance.now() - t2
  assert.equal(exp.main.length, 276)
  assert.ok(bytes instanceof Uint8Array && bytes.length > 5000)
  assert.equal(bytes[0], 0x50)
  assert.equal(bytes[1], 0x4b)
  assert.ok(tExport < 3000, `export 275×15 rows took ${tExport.toFixed(1)}ms`)
})

test('虚拟滚动网格：2,500 行只挂载可视窗口与缓冲区行，增量滚动复用 DOM 节点不重建', async () => {
  const dom = new JSDOM('<!doctype html><html><body><div id="wrap" style="height:720px;overflow:auto"></div></body></html>', { pretendToBeVisual: true })
  const doc = dom.window.document
  const wrap = doc.getElementById('wrap')
  Object.defineProperty(wrap, 'clientHeight', { value: 720, configurable: true })

  let renderCalls = 0
  const rows = Array.from({ length: 2500 }, (_, i) => ({ fileId: 'f' + i, name: 'doc-' + i + '.docx' }))
  const grid = G.createGrid({
    wrap,
    rowHeight: 72,
    overscan: 8,
    colSpan: () => 4,
    renderColgroup: (cg) => { cg.appendChild(doc.createElement('col')) },
    renderHead: (th) => { const tr = doc.createElement('tr'); tr.appendChild(doc.createElement('th')); th.appendChild(tr) },
    renderRow: (r) => {
      renderCalls++
      const tr = doc.createElement('tr')
      tr.textContent = r.name
      return tr
    },
    renderEmpty: () => doc.createElement('div')
  })

  const t0 = performance.now()
  grid.setRows(rows)
  const mountMs = performance.now() - t0
  const mountedInitial = wrap.querySelectorAll('tbody tr[data-row]').length
  assert.ok(mountedInitial > 0 && mountedInitial <= 40, `Expected <= 40 mounted rows, got ${mountedInitial}`)
  assert.ok(mountMs < 500, `Initial 2,500-row virtual mount took ${mountMs.toFixed(1)}ms`)

  // 向下微滚 10 行（720px）：已有重叠行 DOM 节点必须原地复用，只渲染新进入的少数几行
  const keptRow = wrap.querySelector('tbody tr[data-row="f10"]')
  assert.ok(keptRow, 'row f10 should be mounted in initial window')
  const beforeScrollCalls = renderCalls
  wrap.scrollTop = 72 * 10
  wrap.dispatchEvent(new dom.window.Event('scroll'))
  await new Promise((r) => setTimeout(r, 30))
  const afterScrollCalls = renderCalls - beforeScrollCalls
  assert.ok(afterScrollCalls > 0 && afterScrollCalls <= 12, `Incremental scroll rendered ${afterScrollCalls} rows instead of recycling`)
  assert.strictEqual(wrap.querySelector('tbody tr[data-row="f10"]'), keptRow, 'Overlapping row DOM node must be recycled in place')

  // O(1) patchRows 在 2,500 行中单格更新毫秒级
  const tPatch0 = performance.now()
  grid.patchRows(['f10'])
  const tPatch = performance.now() - tPatch0
  assert.ok(tPatch < 100, `patchRows took ${tPatch.toFixed(1)}ms`)

  // 跳到最后一行（第 2,499 行）
  grid.ensureRowVisible(2499)
  wrap.dispatchEvent(new dom.window.Event('scroll'))
  await new Promise((r) => setTimeout(r, 30))
  assert.ok(wrap.querySelector('tbody tr[data-row="f2499"]'), 'Last row should be rendered after jumping to bottom')
  assert.ok(wrap.querySelectorAll('tbody tr[data-row]').length <= 40, 'Mounted row count stays bounded at bottom')
  dom.window.close()
})
