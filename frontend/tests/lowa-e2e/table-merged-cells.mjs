// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 有合并单元格的表格，删行删列、插行插列：要么只少（只多）要求的那几行几列，别的格子一个字不变；要么一格都不动，并说清楚为什么。
// 改之前：删一列会把横着合并的格子盖住的列全删掉，还报「没生效」；删一行会把竖着合并的格子里的字一起删掉。
// 期望值由本文件自己按表格的真实网格算，不用编辑器里的算法；结果一律从存出来的文件里读。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import JSZip from 'jszip'
import { preflight, startServer, launchBrowser, loadPuppeteer, ORIGIN } from './_boot.mjs'

const WIDTHS = [3000, 2000, 2500, 1500]
const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
const V = (t, s = 1) => ({ t, s, v: 'restart' }), C = (s = 1) => ({ t: '', s, v: 'cont' }), H = (t, s) => ({ t, s })
// { t text, s columns, v vertical merge, xml the cell's own paragraphs }
const TABLES = {
  无合并: [['A1', 'B1', 'C1'], ['A2', 'B2', 'C2'], ['A3', 'B3', 'C3'], ['A4', 'B4', 'C4']],
  横着合并: [['A1', 'B1', 'C1'], [H('A2B2', 2), 'C2'], ['A3', 'B3', 'C3'], [H('A4B4', 2), 'C4']],
  横着合并在右: [['A1', 'B1', 'C1', 'D1'], ['A2', 'B2', H('C2D2', 2)], ['A3', 'B3', 'C3', 'D3']],
  竖着合并: [['物品', '数量', '金额'], ['办公桌', '10', '8,000'], [V('会议设备'), '1', '4,200'], [C(), '2', '1,200'], ['文件柜', '6', '5,400']],
  竖着合并三行: [['A1', 'B1', 'C1'], ['A2', V('B2B4'), 'C2'], ['A3', C(), 'C3'], ['A4', C(), 'C4'], ['A5', 'B5', 'C5']],
  两种都有: [['A1', 'B1', 'C1', 'D1'], [V('A2A3'), H('B2C2', 2), 'D2'], [C(), 'B3', 'C3', V('D3D4')], ['A4', 'B4', 'C4', C()], ['A5', H('B5D5', 3)]],
  横竖合成一块: [['A1', 'B1', 'C1'], [V('A2B3', 2), 'C2'], [C(2), 'C3'], ['A4', 'B4', 'C4']],
  两块竖并错开: [['A1', 'B1', 'C1'], [V('A2A4'), 'B2', 'C2'], [C(), V('B3B4'), 'C3'], [C(), C(), 'C4'], ['A5', 'B5', 'C5']],
  表头合并: [[H('A1B1', 2), 'C1'], ['A2', 'B2', 'C2'], ['A3', 'B3', 'C3'], ['A4', 'B4', 'C4']],
  表头合并成一格: [[H('A1C1', 3)], ['A2', 'B2', 'C2'], ['A3', 'B3', 'C3']],
  表头竖着合并: [[V('A1A2'), H('B1C1', 2)], [C(), 'B2', 'C2'], ['A3', 'B3', 'C3'], ['A4', 'B4', 'C4']],
  整行合并: [['A1', 'B1', 'C1'], [H('A2C2', 3)], ['A3', 'B3', 'C3']],
  只剩两列: [['A1', 'B1'], [H('A2B2', 2)], ['A3', 'B3']],
  只剩两列竖并: [['A1', 'B1'], [V('A2A3'), 'B2'], [C(), 'B3']],
}
const cells = rows => rows.map(r => r.map(c => (typeof c === 'string' ? { t: c, s: 1 } : c)))
const gridCols = rows => cells(rows)[0].reduce((n, c) => n + c.s, 0)
const run = t => `<w:r><w:t xml:space="preserve">${t}</w:t></w:r>`
const para = inner => `<w:p>${inner}</w:p>`
function tableXml(rows) {
  const cols = gridCols(rows), grid = Array.from({ length: cols }, (_, i) => (cols > 4 ? 300 : WIDTHS[i]))
  return `<w:tbl><w:tblPr><w:tblW w:w="${grid.reduce((a, b) => a + b, 0)}" w:type="dxa"/><w:tblLayout w:type="fixed"/></w:tblPr><w:tblGrid>${grid.map(w => `<w:gridCol w:w="${w}"/>`).join('')}</w:tblGrid>`
    + cells(rows).map(r => {
      let g = 0
      return '<w:tr>' + r.map(c => {
        const w = grid.slice(g, g += c.s).reduce((a, b) => a + b, 0)
        return `<w:tc><w:tcPr><w:tcW w:w="${w}" w:type="dxa"/>${c.s > 1 ? `<w:gridSpan w:val="${c.s}"/>` : ''}${c.v === 'restart' ? '<w:vMerge w:val="restart"/>' : c.v ? '<w:vMerge/>' : ''}</w:tcPr>${c.xml || para(c.t ? run(c.t) : '')}</w:tc>`
      }).join('') + '</w:tr>'
    }).join('') + '</w:tbl>'
}
// The table stands between a commented paragraph with a tracked insertion and a tracked deletion.
const MARK = 'w:author="对方律师" w:date="2026-12-01T09:00:00Z"'
const BEFORE = para(`<w:commentRangeStart w:id="0"/>${run('表格前面的文字')}<w:commentRangeEnd w:id="0"/><w:r><w:commentReference w:id="0"/></w:r><w:ins w:id="90" ${MARK}>${run('新加的字')}</w:ins>`)
const AFTER = para(`${run('表格后面的文字')}<w:del w:id="91" ${MARK}><w:r><w:delText>删掉的字</w:delText></w:r></w:del>`)
async function docx(rows) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/comments.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.comments+xml"/></Types>')
  zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  zip.file('word/_rels/document.xml.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/comments" Target="comments.xml"/></Relationships>')
  zip.file('word/comments.xml', `<w:comments ${NS}>${[0, 1].map(i => `<w:comment w:id="${i}" ${MARK} w:initials="D">${para(run('批注 ' + i))}</w:comment>`).join('')}</w:comments>`)
  zip.file('word/document.xml', `<w:document ${NS}><w:body>${BEFORE}${tableXml(rows)}${AFTER}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/></w:sectPr></w:body></w:document>`)
  return Array.from(await zip.generateAsync({ type: 'uint8array' }))
}
// a table as [{ t, s, v }] rows: read from a saved file, or what is expected
const textOf = (xml, tag) => [...xml.matchAll(new RegExp(`<w:${tag}(?: [^>]*)?>([^<]*)</w:${tag}>`, 'g'))].map(m => m[1]).join('').replace(/\u200d/g, '')
const tcsOf = tr => tr.match(/<w:tc>.*?<\/w:tc>/gs) || []
function savedTable(xml) {
  return (xml.match(/<w:tbl>.*<\/w:tbl>/s)?.[0].match(/<w:tr[ >].*?<\/w:tr>/gs) || []).map(tr => tcsOf(tr).map(tc => ({
    t: textOf(tc, 't'), s: Number(/<w:gridSpan w:val="(\d+)"/.exec(tc)?.[1] || 1),
    v: /<w:vMerge w:val="restart"/.test(tc) ? 'restart' : /<w:vMerge/.test(tc) ? 'cont' : undefined,
  })))
}
const show = rows => rows.map(r => r.map(c => (c.v === 'cont' ? '^' : c.v ? 'v:' : '') + c.t + (c.s > 1 ? '×' + c.s : '')).join(' | '))
// starts of the cells of a row on the real grid
const starts = row => { let g = 0; return row.map(c => { const at = g; g += c.s; return at }) }
function withoutRows(rows, at, n) {
  const out = cells(rows).map(r => r.map(c => ({ ...c })))
  for (let r = at + n; r < Math.min(at + n + 1, out.length); r++) {
    starts(out[r]).forEach((g, i) => {
      if (out[r][i].v !== 'cont') return
      for (let up = r - 1; up >= at; up--) {   // the merged cell's first row goes: its text and the merge begin here now
        const over = out[up][starts(out[up]).indexOf(g)]
        if (over.v === 'restart') { out[r][i] = { ...over }; return }
      }
    })
  }
  out.splice(at, n)
  return single(out)
}
// a merge of one row is none
function single(rows) {
  rows.forEach((row, r) => starts(row).forEach((g, i) => {
    if (row[i].v !== 'restart') return
    const next = rows[r + 1], under = next && next[starts(next).indexOf(g)]
    if (!under || under.v !== 'cont') delete row[i].v
  }))
  return rows
}
// A merged cell that loses only some of its columns gets narrower and keeps its text. mayRefuse: one reaches over the edge of
// these columns, or a row is left with nothing but the rest of merged cells (the engine has no such row).
function withoutCols(rows, at, n) {
  let mayRefuse = false
  const out = cells(rows).map(row => {
    const g = starts(row)
    return row.flatMap((c, i) => {
      const gone = Math.max(0, Math.min(g[i] + c.s, at + n) - Math.max(g[i], at))
      if (gone && gone < c.s) mayRefuse = true
      return gone === c.s ? [] : [{ ...c, s: c.s - gone }]
    })
  })
  return { rows: out, mayRefuse: mayRefuse || out.some(row => row.every(c => c.v === 'cont')) }
}
// Word's grid has no column that no row ends at
function tidy(rows) {
  const ends = new Set(rows.flatMap(row => starts(row).map((g, i) => g + row[i].s)))
  return rows.map(row => { const g = starts(row); return row.map((c, i) => ({ ...c, s: [...ends].filter(e => e > g[i] && e <= g[i] + c.s).length })) })
}

preflight()
const only = process.env.ONLY || ''
let failed = 0, passed = 0
const check = async (name, fn) => {
  if (only && !name.includes(only)) return
  try { await fn(); passed++; console.log('PASS ' + name) } catch (e) { failed++; console.log('FAIL ' + name + ': ' + String(e.message).split('\n').slice(0, 14).join(' ').slice(0, 900)) }
}
const browser = await launchBrowser(await loadPuppeteer())
async function session(patchServed, body) {
  const server = await startServer({ patchServed })
  const page = await browser.newPage()
  try {
    await page.setViewport({ width: 1280, height: 900, deviceScaleFactor: 1 })
    await page.goto(ORIGIN + '/editor.html?verify=1&lowa=/lowa/', { waitUntil: 'domcontentloaded' })
    await page.waitForFunction('!!window.__loExecutor', { timeout: 240000 })
    await body(page)
  } finally { await page.close(); server.close() }
}
// SOURCE=1 tests the worker as it is in src, without a build
const worker = new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url)
const served = change => (url, bytes) => {
  if (!url.endsWith('/office_thread.js')) return bytes
  const src = process.env.SOURCE ? fs.readFileSync(worker) : bytes
  return change ? Buffer.from(change(src.toString('utf8'))) : src
}
const tools = page => {
  const call = (action, params = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), action, params)
  const ok = async (action, params) => { const r = await call(action, params); assert.equal(r.success, true, action + ': ' + JSON.stringify(r)); return r }
  const load = async (rows, { mode = 'all', recording = true } = {}) => {
    await ok('load_document', { name: 't.docx', bytes: Array.isArray(rows) ? await docx(rows) : rows.bytes, authorName: '用户甲' })
    await ok('set_revision_view', { mode })
    await call('debug_set_record_changes', { on: recording })
  }
  const save = async () => {
    const r = await ok('export_document', { name: 't.docx' })
    const bytes = Object.values(r.bytes), zip = await JSZip.loadAsync(Uint8Array.from(bytes))
    const xml = await zip.file('word/document.xml').async('string'), comments = await zip.file('word/comments.xml')?.async('string')
    return { bytes, xml, rows: savedTable(xml), around: xml.replace(/<w:tbl>.*<\/w:tbl>/s, '[table]').replace(/ w:id="\d+"/g, '') + comments?.replace(/<w:comment /g, '\n$&') }
  }
  return { call, ok, load, save }
}
const COLS = 'ABCDEFGH'

await session(served(), async page => {
  const { call, ok, load, save } = tools(page)
  // One deletion from the table as loaded: the saved file, then undo once.
  async function deletion(rows, before, axis, at, n, agent) {
    const cut = axis === 'row' ? { rows: withoutRows(rows, at, n) } : withoutCols(rows, at, n), expected = tidy(cut.rows)
    const what = `删第 ${at + 1} ${axis === 'row' ? '行' : '列'}${n > 1 ? `起 ${n} ${axis === 'row' ? '行' : '列'}` : ''}`
    const r = await call('table_delete_' + axis, { tableIndex: 0, position: axis === 'row' ? at + 1 : COLS[at], count: n, ...(agent ? { __agent: true } : {}) })
    const after = await save(), problems = []
    const same = (a, b, name) => { if (JSON.stringify(a) !== JSON.stringify(b)) problems.push(`${name}：要 ${JSON.stringify(b)}，是 ${JSON.stringify(a)}`) }
    if (r.success || !cut.mayRefuse) {
      if (r.success !== true) problems.push('报没成：' + (r.error || JSON.stringify(r)))
      same(show(after.rows), show(expected), '文件里的表格')
      same(r[axis === 'row' ? 'removedRows' : 'removedCols'], n, '报的数量')
      same(r.rows, expected.length, '报的行数')
    } else {
      same([r.success, r.code], [false, 'TABLE_COL_MERGED'], '应当拒绝')
      if (after.xml !== before.xml) problems.push('拒绝了却动了文件，现在是 ' + JSON.stringify(show(after.rows)))
    }
    if (after.around !== before.around) problems.push('表格旁边变了')
    if (r.success || after.xml !== before.xml) {
      await call('undo', agent ? { __agent: true } : {})
      const back = await save()
      if (back.xml !== before.xml) { problems.push('撤销一次没有回到原样：' + JSON.stringify(show(back.rows))); await load(rows) }
    }
    return problems.map(p => what + '：' + p)
  }
  for (const [name, rows] of Object.entries(TABLES)) {
    const cols = gridCols(rows)
    for (const axis of ['row', 'col']) {
      await check(`${name}：每一${axis === 'row' ? '行' : '列'}都删一遍`, async () => {
        await load(rows)
        const before = await save(), total = axis === 'row' ? rows.length : cols, problems = []
        assert.deepEqual(show(before.rows), show(single(cells(rows).map(r => r.map(c => ({ ...c }))))), '打开再存就不一样')
        for (const n of [1, 2]) for (let at = 0; at + n <= total && n < total; at++) problems.push(...await deletion(rows, before, axis, at, n, at % 2 === 0))
        assert.equal(problems.join('\n'), '')
      })
    }
    await check(`${name}：每个位置都插一行、插一列`, async () => {
      await load(rows)
      const before = await save(), problems = [], texts = rs => rs.map(r => r.map(c => c.t).filter(Boolean))
      for (const [axis, total] of [['row', rows.length], ['col', cols]]) for (let at = 0; at <= total; at++) {
        const what = `在第 ${at + 1} ${axis === 'row' ? '行' : '列'}前插：`
        const r = await call('table_add_' + axis, { tableIndex: 0, ...(at < total ? { position: axis === 'row' ? at + 1 : COLS[at] } : {}), __agent: true })
        const after = await save()
        if (r.success !== true) {
          // the engine counts columns by the first row: a place inside one of its merged cells cannot be reached
          const head = cells(rows)[0], g = starts(head), inside = axis === 'col' && head.some((c, i) => g[i] < at && at < g[i] + c.s)
          if (!inside || r.code !== 'TABLE_NOT_CHANGED' || !/没有改动/.test(r.error)) problems.push(what + JSON.stringify(r))
          if (after.xml === before.xml) continue
          problems.push(what + '说没改，文件却变了 ' + JSON.stringify(show(after.rows)))
        }
        const want = texts(cells(rows)); if (axis === 'row') want.splice(at, 0, [])
        if (JSON.stringify(texts(after.rows)) !== JSON.stringify(want)) problems.push(what + '原来的字变了 ' + JSON.stringify(show(after.rows)))
        if (axis === 'col' && !after.rows.every((row, i) => cells(rows)[i].length < cols || (row.length === cols + 1 && row[at].t === ''))) problems.push(what + '插错了地方 ' + JSON.stringify(show(after.rows)))
        if (r[axis + 's'] !== total + 1) problems.push(what + '报的数量是 ' + r[axis + 's'])
        await call('undo', { __agent: true })
        if ((await save()).xml !== before.xml) { problems.push(what + '撤销一次没有回到原样'); await load(rows) }
      }
      assert.equal(problems.join('\n'), '')
    })
  }

  for (const mode of ['all', 'final', 'balloons']) for (const recording of [true, false]) for (const agent of [true, false]) {
    await check(`${mode} 视图，修订${recording ? '开' : '关'}，${agent ? 'AI' : '用户'}：竖并首行删掉字还在，横并的列不动，无合并照删`, async () => {
      const problems = []
      for (const [name, axis, at] of [['竖着合并', 'row', 2], ['横着合并', 'col', 1], ['无合并', 'row', 1], ['无合并', 'col', 1]]) {
        await load(TABLES[name], { mode, recording })
        problems.push(...(await deletion(TABLES[name], await save(), axis, at, 1, agent)).map(p => name + ' ' + p))
        const state = await ok('get_review_state').catch(() => null)
        if (state && 'recordChanges' in state && state.recordChanges !== recording) problems.push('修订开关变了')
      }
      assert.equal(problems.join('\n'), '')
    })
  }

  await check('存盘再打开：字还在，再读一遍对得上', async () => {
    await load(TABLES.竖着合并)
    await ok('table_delete_row', { tableIndex: 0, position: 3, __agent: true })
    const saved = await save()
    await load({ bytes: saved.bytes })
    const r = await ok('table_read', { tableIndex: 0 })
    assert.deepEqual(r.cells, [['物品', '数量', '金额'], ['办公桌', '10', '8,000'], ['会议设备', '2', '1,200'], ['文件柜', '6', '5,400']])
    assert.deepEqual(show((await save()).rows), show(saved.rows))
  })

  const RICH = '<w:p><w:pPr><w:jc w:val="center"/></w:pPr><w:r><w:rPr><w:b/><w:color w:val="FF0000"/></w:rPr><w:t>会议设备</w:t></w:r><w:r><w:t xml:space="preserve">（含投影）</w:t></w:r></w:p><w:p><w:r><w:rPr><w:i/><w:sz w:val="18"/></w:rPr><w:t>详见附件</w:t></w:r></w:p>'
  const withCell = xml => [['A1', 'B1'], [{ t: '', s: 1, v: 'restart', xml }, 'B2'], [C(), 'B3'], [C(), 'B4']]
  const parasOf = (saved, r) => tcsOf(saved.xml.match(/<w:tr[ >].*?<\/w:tr>/gs)[r])[0].replace(/.*?<\/w:tcPr>/s, '')
  await check('竖并格里的字连同段落和格式一起留下', async () => {
    await load(withCell(RICH))
    const before = await save()
    await ok('table_delete_row', { tableIndex: 0, position: 2, __agent: true })
    const after = await save()
    assert.equal(parasOf(after, 1), parasOf(before, 1))
    await ok('undo'); assert.equal((await save()).xml, before.xml)
  })
  await check('AI 刚在竖并格里查找过，照样能删', async () => {
    await load(TABLES.竖着合并)
    await ok('find_text_locations', { keyword: '会议设备', __agent: true })
    await ok('table_delete_row', { tableIndex: 0, position: 3, __agent: true })
    assert.equal((await save()).rows[2][0].t, '会议设备')
  })
  const BOOKMARK = para(`<w:bookmarkStart w:id="7" w:name="Equipment"/>${run('会议设备')}<w:bookmarkEnd w:id="7"/>`)
  await check('竖并格里有书签：跟着字走，或者一格都不动', async () => {
    await load(withCell(BOOKMARK))
    const before = await save(), r = await call('table_delete_row', { tableIndex: 0, position: 2, __agent: true }), after = await save()
    if (r.success) assert.equal(parasOf(after, 1), parasOf(before, 1)); else { assert.equal(r.code, 'TABLE_ROW_MERGED'); assert.equal(after.xml, before.xml) }
    console.log('  ' + (r.success ? '书签跟着走' : '没有删'))
  })
  for (const [what, xml] of Object.entries({
    批注: para(`<w:commentRangeStart w:id="1"/>${run('会议设备')}<w:commentRangeEnd w:id="1"/><w:r><w:commentReference w:id="1"/></w:r>`),
    新增修订: para(`${run('会议')}<w:ins w:id="92" ${MARK}>${run('设备')}</w:ins>`),
    删除修订: para(`${run('会议设备')}<w:del w:id="93" ${MARK}><w:r><w:delText>两套</w:delText></w:r></w:del>`),
    域: para(`${run('第 ')}<w:fldSimple w:instr=" PAGE ">${run('1')}</w:fldSimple>${run(' 页')}`),
    嵌套表: `${para(run('会议设备'))}<w:tbl><w:tblPr><w:tblW w:w="1000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="1000"/></w:tblGrid><w:tr><w:tc><w:tcPr><w:tcW w:w="1000" w:type="dxa"/></w:tcPr>${para(run('内'))}</w:tc></w:tr></w:tbl>${para('')}`,
  })) for (const mode of ['all', 'final', 'balloons']) await check(`${mode}：竖并格里有${what}，搬不完整就一格都不动`, async () => {
    await load(withCell(xml), { mode })
    const tableIndex = what === '嵌套表' ? 1 : 0   // the inner table counts first
    const before = await save(), r = await call('table_delete_row', { tableIndex, position: 2, __agent: true })
    assert.deepEqual([r.success, r.code], [false, 'TABLE_ROW_MERGED'], JSON.stringify(r))
    assert.match(r.error, /没有改动/)
    assert.equal((await save()).xml, before.xml)
    await ok('table_delete_row', { tableIndex, position: 3, __agent: true })   // the middle row takes nothing along
  })

  await check('读表说出哪里有合并，表头合并时不少报列', async () => {
    const read = async name => { await load(TABLES[name]); return ok('table_read', { tableIndex: 0, __agent: true }) }
    const plain = await read('无合并')
    assert.ok(!('mergedAcross' in plain) && !('mergedDown' in plain) && !('note' in plain), JSON.stringify(plain))
    assert.deepEqual((await read('竖着合并')).mergedDown, [{ cell: 'A3', row: 3, rows: 2 }])
    const head = await read('表头合并')
    assert.deepEqual([head.cols, head.cells[1], head.mergedAcross], [3, ['A2', 'B2', 'C2'], [1]])
  })
  await check('列数多的表（30 列）照删照插', async () => {
    const wide = [0, 1].map(r => Array.from({ length: 30 }, (_, c) => `r${r}c${c}`))
    await load(wide)
    await ok('table_delete_col', { tableIndex: 0, position: 28 })
    assert.deepEqual((await save()).rows.map(r => r.map(c => c.t)), wide.map(r => r.filter((_, i) => i !== 27)))
    await ok('table_add_col', { tableIndex: 0, position: 29 })
  })

  // ---- Excel: the same loss when the first row (column) of a merged cell is deleted ----
  const sheetCells = { A1: '物品', B1: '数量', C1: '金额', A2: '办公桌', B2: '10', C2: '8000', A3: '会议设备', B3: '1', C3: '4200', B4: '2', C4: '1200', B5: '3', C5: '900', A6: '文件柜', B6: '6', C6: '5400' }
  async function xlsx(merge, data = sheetCells) {
    const zip = new JSZip(), byRow = {}
    for (const [ref, v] of Object.entries(data)) (byRow[ref.slice(1)] ||= []).push([ref, v])
    zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>')
    zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>')
    zip.file('xl/_rels/workbook.xml.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>')
    zip.file('xl/workbook.xml', '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="S" sheetId="1" r:id="rId1"/></sheets></workbook>')
    zip.file('xl/worksheets/sheet1.xml', `<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>${Object.keys(byRow).sort((a, b) => a - b).map(r => `<row r="${r}">${byRow[r].map(([ref, v]) => `<c r="${ref}" t="inlineStr"><is><t>${v}</t></is></c>`).join('')}</row>`).join('')}</sheetData>${merge.length ? `<mergeCells count="${merge.length}">${merge.map(m => `<mergeCell ref="${m}"/>`).join('')}</mergeCells>` : ''}</worksheet>`)
    return Array.from(await zip.generateAsync({ type: 'uint8array' }))
  }
  const saveSheet = async () => {
    const zip = await JSZip.loadAsync(Uint8Array.from(Object.values((await ok('export_document', { name: 's.xlsx' })).bytes)))
    const shared = [...(await zip.file('xl/sharedStrings.xml').async('string')).matchAll(/<si>(.*?)<\/si>/gs)].map(m => [...m[1].matchAll(/<t[^>]*>([^<]*)<\/t>/g)].map(x => x[1]).join(''))
    const xml = await zip.file('xl/worksheets/sheet1.xml').async('string'), out = {}
    for (const m of xml.matchAll(/<c r="([A-Z]+\d+)"([^>]*?)(?:\/>|>(.*?)<\/c>)/gs)) {
      const v = /<v>([^<]*)<\/v>/.exec(m[3] || '')?.[1]
      if (v != null) out[m[1]] = /t="s"/.test(m[2]) ? shared[v] : v
    }
    return { cells: out, merged: [...xml.matchAll(/<mergeCell ref="([^"]+)"/g)].map(m => m[1]).sort() }
  }
  const shift = (data, axis, at, n) => Object.fromEntries(Object.entries(data).flatMap(([ref, v]) => {
    const c = COLS.indexOf(ref[0]), r = Number(ref.slice(1)) - 1, k = axis === 'row' ? r : c
    if (k >= at && k < at + n) return []
    const d = k >= at + n ? n : 0
    return [[axis === 'row' ? COLS[c] + (r + 1 - d) : COLS[c - d] + (r + 1), v]]
  }))
  const wideTitle = { ...sheetCells, A1: '设备清单', B1: undefined, C1: undefined }
  delete wideTitle.B1; delete wideTitle.C1
  for (const [what, merge, data, axis, at, n, kept, left] of [
    ['没有合并', [], sheetCells, 'row', 2, 1, {}, []],
    ['竖着合并两行，删第一行', ['A3:A4'], sheetCells, 'row', 2, 1, { A3: '会议设备' }, []],
    ['竖着合并三行，删第一行', ['A3:A5'], sheetCells, 'row', 2, 1, { A3: '会议设备' }, ['A3:A4']],
    ['竖着合并三行，删中间一行', ['A3:A5'], sheetCells, 'row', 3, 1, {}, ['A3:A4']],
    ['竖着合并三行，连上一行一起删两行', ['A3:A5'], sheetCells, 'row', 1, 2, { A2: '会议设备' }, ['A2:A3']],
    ['整块合并都在删的行里', ['A3:A4'], sheetCells, 'row', 2, 2, {}, []],
    ['横着合并，删第一列', ['A1:C1'], wideTitle, 'col', 0, 1, { A1: '设备清单' }, ['A1:B1']],
    ['横着合并，删第二列', ['A1:C1'], wideTitle, 'col', 1, 1, {}, ['A1:B1']],
  ]) await check('Excel：' + what, async () => {
    await ok('load_document', { name: 's.xlsx', bytes: await xlsx(merge, data), authorName: '用户甲' })
    const before = await saveSheet()
    const r = await call('sheet_edit_rows_cols', { op: axis === 'row' ? 'delete_rows' : 'delete_cols', start: axis === 'row' ? at + 1 : COLS[at], count: n, __agent: true })
    assert.equal(r.success, true, JSON.stringify(r))
    assert.deepEqual(await saveSheet(), { cells: { ...shift(data, axis, at, n), ...kept }, merged: left })
    await ok('undo'); assert.deepEqual(await saveSheet(), before)
  })
})

// The way back fails: the reply says what is different and never claims that nothing was changed.
await session(served(src => {
  const at = src.indexOf('function changeTable('), cut = "undoStep(um, 'undo', function () { um.undo(); });"
  const i = at < 0 ? -1 : src.indexOf(cut, at)
  return i < 0 ? src : src.slice(0, i) + src.slice(i + cut.length)
}), async page => {
  const { call, load, save } = tools(page)
  for (const agent of [true, false]) await check(`放不回原样，${agent ? 'AI' : '用户'}：如实说少了什么`, async () => {
    await load([['A1', 'B1', 'C1'], [H('A2B2', 2), 'C2'], ['A3', 'B3', 'C3']])
    const r = await call('table_delete_col', { tableIndex: 0, position: 'A', ...(agent ? { __agent: true } : {}) })
    assert.deepEqual([r.success, r.code, r.incomplete], [agent, 'TABLE_CHANGE_PARTIAL', true], JSON.stringify(r))
    for (const t of ['A1', 'B1', 'A2B2']) assert.ok(r.detail.lost.includes(t), r.detail.lost)
    assert.match(r.error, /已经被改动/)
    const undone = await call('undo')
    assert.equal(undone.success, true)
    assert.deepEqual(show((await save()).rows), ['A1 | B1 | C1', 'A2B2×2 | C2', 'A3 | B3 | C3'])
  })
})
await browser.close()
console.log(`${passed} passed, ${failed} failed`)
process.exit(failed ? 1 : 0)
