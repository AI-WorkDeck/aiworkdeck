// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 有合并单元格的表格删行删列：要删的行列碰到合并单元格，就一格都不动，并说「这张表有合并单元格，没有删除，请手动处理」；
// 没碰到的照常删，别的格子一个字不变。工具栏上自己删的，不丢字的仍照删。
// 改之前：删一列会把横着合并的格子盖住的列全删掉，还报「没生效」；删一行会把竖着合并的格子里的字一起删掉，还报成功。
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
  // every row has as many cells: in the editor it looks like a table of that many columns without merged cells
  每行格数相同但错开: [['A1', H('B1C1', 2)], [H('A2B2', 2), 'C2'], ['A3', H('B3C3', 2)]],
  格数相同四列错开: [['A1', H('B1C1', 2), 'D1'], [H('A2B2', 2), 'C2', 'D2'], ['A3', 'B3', H('C3D3', 2)], ['A4', H('B4C4', 2), 'D4']],
  错开又有竖着合并: [[V('A1A2'), H('B1C1', 2), 'D1'], [C(), 'B2', H('C2D2', 2)], [H('A3B3', 2), 'C3', 'D3']],
  只剩两列: [['A1', 'B1'], [H('A2B2', 2)], ['A3', 'B3']],
  只剩两列竖并: [['A1', 'B1'], [V('A2A3'), 'B2'], [C(), 'B3']],
}
const cells = rows => rows.map(r => r.map(c => (typeof c === 'string' ? { t: c, s: 1 } : c)))
const gridCols = rows => cells(rows)[0].reduce((n, c) => n + c.s, 0)
const run = t => `<w:r><w:t xml:space="preserve">${t}</w:t></w:r>`
const para = inner => `<w:p>${inner}</w:p>`
function tableXml(rows, widths) {
  const cols = gridCols(rows), grid = widths || Array.from({ length: cols }, (_, i) => (cols > 4 ? 300 : WIDTHS[i]))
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
// rows: a table as in TABLES, or the body itself
// notes: how many footnotes and endnotes there are, each numbered from 1 in the body; or a table that stands in the only one of each
async function docx(rows, widths, header, notes) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/comments.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.comments+xml"/>' + (header ? '<Override PartName="/word/header1.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml"/>' : '') + (notes ? ['foot', 'end'].map(k => `<Override PartName="/word/${k}notes.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.${k}notes+xml"/>`).join('') : '') + '</Types>')
  zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  zip.file('word/_rels/document.xml.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/comments" Target="comments.xml"/>' + (header ? '<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="header1.xml"/>' : '') + (notes ? ['foot', 'end'].map(k => `<Relationship Id="rId${k}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/${k}notes" Target="${k}notes.xml"/>`).join('') : '') + '</Relationships>')
  if (notes) for (const k of ['foot', 'end']) zip.file(`word/${k}notes.xml`, `<w:${k}notes ${NS}>${Array.from({ length: notes.tbl ? 1 : notes }, (_, i) => `<w:${k}note w:id="${i + 1}"><w:p><w:r><w:${k}noteRef/></w:r>${run(` ${k}${i + 1}`)}</w:p>${notes.tbl ? notes.tbl + para('') : ''}</w:${k}note>`).join('')}</w:${k}notes>`)
  if (header) zip.file('word/header1.xml', `<w:hdr ${NS}>${header}${para('')}</w:hdr>`)
  zip.file('word/comments.xml', `<w:comments ${NS}>${[0, 1].map(i => `<w:comment w:id="${i}" ${MARK} w:initials="D">${para(run('批注 ' + i))}</w:comment>`).join('')}</w:comments>`)
  zip.file('word/document.xml', `<w:document ${NS}><w:body>${BEFORE}${typeof rows === 'string' ? rows : tableXml(rows, widths)}${AFTER}<w:sectPr>${header ? '<w:headerReference w:type="default" r:id="rId2" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"/>' : ''}<w:pgSz w:w="11906" w:h="16838"/></w:sectPr></w:body></w:document>`)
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
  const load = async (rows, { mode = 'all', recording = true, widths, header, notes } = {}) => {
    await ok('load_document', { name: 't.docx', bytes: rows.bytes || await docx(rows, widths, header, notes), authorName: '用户甲' })
    await ok('set_revision_view', { mode })
    await call('debug_set_record_changes', { on: recording })
  }
  const save = async () => {
    const r = await ok('export_document', { name: 't.docx' })
    const bytes = Object.values(r.bytes), zip = await JSZip.loadAsync(Uint8Array.from(bytes))
    const xml = await zip.file('word/document.xml').async('string'), comments = await zip.file('word/comments.xml')?.async('string')
    const noted = await Promise.all(['foot', 'end'].map(k => zip.file(`word/${k}notes.xml`)?.async('string')))
    return { bytes, xml, all: xml + noted.join(''), rows: savedTable(xml), around: xml.replace(/<w:tbl>.*<\/w:tbl>/s, '[table]').replace(/ w:id="\d+"/g, '') + comments?.replace(/<w:comment /g, '\n$&') }
  }
  return { call, ok, load, save }
}
const COLS = 'ABCDEFGH', REFUSED = '这张表有合并单元格，没有删除，请手动处理'

await session(served(), async page => {
  const { call, ok, load, save } = tools(page)
  // Does the deletion meet a merged cell, and would text go that nobody asked to delete?
  function meets(rows, axis, at, n) {
    const all = cells(rows), end = at + n
    if (axis === 'row') return {
      touches: all.slice(at, end).some(row => row.some(c => c.s > 1 || c.v)),
      loses: !!(all[end] && all.slice(at, end).some((row, i) => row.some((c, k) => {
        if (c.v !== 'restart') return false
        for (let r = at + i + 1; r <= end; r++) if (all[r][starts(all[r]).indexOf(starts(row)[k])]?.v !== 'cont') return false
        return true
      }))),
    }
    return { touches: all.some(row => starts(row).some((g, i) => g < end && g + row[i].s > at && (row[i].s > 1 || row[i].v))), loses: false }
  }
  // One deletion from the table as loaded: the saved file, then undo once.
  async function deletion(rows, before, axis, at, n, agent) {
    const cut = axis === 'row' ? { rows: withoutRows(rows, at, n) } : withoutCols(rows, at, n), expected = tidy(cut.rows)
    const what = `删第 ${at + 1} ${axis === 'row' ? '行' : '列'}${n > 1 ? `起 ${n} ${axis === 'row' ? '行' : '列'}` : ''}`
    // the toolbar says in which row the cursor is (here one without cells merged across, where there is one); the AI counts by the first row
    const widest = Math.max(...rows.map(row => row.length)), unclear = agent && axis === 'col' && at + n > 1 && rows[0].length < widest
    const r = await call('table_delete_' + axis, { tableIndex: 0, position: axis === 'row' ? at + 1 : COLS[at], count: n, ...(agent ? { __agent: true } : { row: rows.findIndex(row => row.length === widest) + 1 }) })
    const after = await save(), problems = []
    const same = (a, b, name) => { if (JSON.stringify(a) !== JSON.stringify(b)) problems.push(`${name}：要 ${JSON.stringify(b)}，是 ${JSON.stringify(a)}`) }
    const { touches, loses } = meets(rows, axis, at, n), hidden = cells(rows).every((row, i, all) => row.length === all[0].length) && cells(rows).some(row => row.some(c => c.s > 1))
    // hidden: a whole row goes as asked (nothing else is lost); a column is refused also when the user deletes it
    const refuse = hidden && (axis === 'col' || !rows.slice(at, at + n).some(row => row.some(c => c.v))) ? axis === 'col' && touches : agent ? touches || unclear : loses
    if (!refuse && (r.success || !cut.mayRefuse)) {
      if (r.success !== true) problems.push('报没成：' + (r.error || JSON.stringify(r)))
      same(show(after.rows), show(expected), '文件里的表格')
      same(r[axis === 'row' ? 'removedRows' : 'removedCols'], n, '报的数量')
      same(r.rows, expected.length, '报的行数')
    } else {
      const beyond = hidden && at + n >= rows[0].length   // more columns than the editor counts, or all of them
      same([r.success, r.code], [false, beyond ? r.code : 'TABLE_MERGED_CELLS'], '应当拒绝')
      if (!beyond && !String(r.error).includes(REFUSED)) problems.push('没说清楚：' + r.error)
      if (after.xml !== before.xml) problems.push('拒绝了却动了文件，现在是 ' + JSON.stringify(show(after.rows)))
    }
    if (after.around !== before.around) problems.push('表格旁边变了')
    if (r.success || after.xml !== before.xml) {
      await call('undo', agent ? { __agent: true } : {})
      const back = await save()
      if (back.xml !== before.xml) { problems.push('撤销一次没有回到原样：' + JSON.stringify(show(back.rows))); await load(rows) }
    }
    counted[agent ? 'AI' : '用户'][r.success ? '删了' : '没删']++
    return problems.map(p => what + '：' + p)
  }
  const counted = { AI: { 删了: 0, 没删: 0 }, 用户: { 删了: 0, 没删: 0 } }
  for (const [name, rows] of Object.entries(TABLES)) {
    const cols = gridCols(rows)
    for (const axis of ['row', 'col']) {
      await check(`${name}：每一${axis === 'row' ? '行' : '列'}都删一遍`, async () => {
        await load(rows)
        const before = await save(), total = axis === 'row' ? rows.length : cols, problems = []
        assert.deepEqual(show(before.rows), show(single(cells(rows).map(r => r.map(c => ({ ...c }))))), '打开再存就不一样')
        for (const n of [1, 2]) for (let at = 0; at + n <= total && n < total; at++) for (const agent of [true, false]) problems.push(...(await deletion(rows, before, axis, at, n, agent)).map(p => (agent ? 'AI ' : '用户 ') + p))
        assert.equal(problems.join('\n'), '')
      })
    }
  }
  console.log('  ' + JSON.stringify(counted))

  for (const mode of ['all', 'final', 'balloons']) for (const recording of [true, false]) for (const agent of [true, false]) {
    await check(`${mode} 视图，修订${recording ? '开' : '关'}，${agent ? 'AI' : '用户'}：碰到合并的一格不动，没碰到的和无合并的照删`, async () => {
      const problems = []
      for (const [name, axis, at] of [['竖着合并', 'row', 2], ['竖着合并', 'row', 1], ['横着合并', 'col', 1], ['横着合并', 'col', 2], ['每行格数相同但错开', 'col', 0], ['无合并', 'row', 1], ['无合并', 'col', 1]]) {
        await load(TABLES[name], { mode, recording })
        problems.push(...(await deletion(TABLES[name], await save(), axis, at, 1, agent)).map(p => name + ' ' + p))
        const state = await ok('get_review_state').catch(() => null)
        if (state && 'recordChanges' in state && state.recordChanges !== recording) problems.push('修订开关变了')
      }
      assert.equal(problems.join('\n'), '')
    })
  }

  // The same column has another number in a row with merged cells. What the button sends is taken from the toolbar itself.
  const vue = fs.readFileSync(new URL('../../src/components/EditorToolbar.vue', import.meta.url), 'utf8')
  const method = (from, to) => vue.slice(vue.indexOf(from), vue.indexOf(to, vue.indexOf(from)))
  const { cellPos, tableOp } = Function('return ({' + method('    cellPos() {', '    // 超链接') + method('    async tableOp(op) {', '    startLink() {') + '})')()
  const deleteColumnAt = async (cellName, tableIndex = 0) => {
    let reply = null
    const bar = { call: async (action, params) => (reply = await call(action, { tableIndex, ...params })), showOpFailure() {}, after: r => r }
    bar.cellPos = cellPos.call({ state: { selection: { cellName } } })
    await tableOp.call(bar, 'delCol')
    return reply
  }
  const body = r => ['a', 'b', 'c', 'd'].map(c => c + r), titled = [[H('标的', 2), '数量', '备注'], body(1), body(2), body(3)], subtotal = [['序号', '品名', '数量', '备注'], body(1), [H('小计', 2), 'c2', 'd2'], body(3)]
  for (const [what, rows, remove] of [
    ['光标在第一行「备注」', titled, () => deleteColumnAt('C1')],
    ['光标在第三行「d2」', subtotal, () => deleteColumnAt('C3')],
    ['AI 照读到的第一行数，说第 3 列', titled, () => call('table_delete_col', { tableIndex: 0, position: 3, __agent: true })],
    ['AI 照读到的第一行数，说前 2 列', titled, () => call('table_delete_col', { tableIndex: 0, position: 1, count: 2, __agent: true })],
    ['插件说第 3 列，没说按哪一行数', titled, () => call('table_delete_col', { tableIndex: 0, position: 3 })],
  ]) await check('列号按有合并的那一行数的，认不准是哪一列：' + what + '，一格不动', async () => {
    await load(rows)
    const before = await save(), r = await remove(), after = await save()
    assert.deepEqual([r.success, r.code, show(after.rows)], [false, 'TABLE_MERGED_CELLS', show(before.rows)], JSON.stringify(r))
    assert.ok(r.error.includes(REFUSED), r.error)
    assert.equal(after.xml, before.xml)
  })
  await check('同一张表，光标在没有合并的那一行：照删光标所在的列', async () => {
    for (const [rows, cell, at] of [[titled, 'D2', 3], [titled, 'C4', 2], [subtotal, 'D1', 3], [subtotal, 'C2', 2]]) {
      await load(rows)
      const r = await deleteColumnAt(cell)
      assert.equal(r.success, true, cell + ': ' + JSON.stringify(r))
      assert.deepEqual(show((await save()).rows), show(withoutCols(rows, at, 1).rows), cell)
    }
  })

  await check('存盘再打开：没叫删的都在', async () => {
    await load(TABLES.竖着合并)
    assert.equal((await call('table_delete_row', { tableIndex: 0, position: 3, __agent: true })).code, 'TABLE_MERGED_CELLS')
    await ok('table_delete_row', { tableIndex: 0, position: 2, __agent: true })
    const saved = await save()
    await load({ bytes: saved.bytes })
    assert.deepEqual(show((await save()).rows), ['物品 | 数量 | 金额', 'v:会议设备 | 1 | 4,200', '^ | 2 | 1,200', '文件柜 | 6 | 5,400'])
  })
  await check('边线被手拖得略有不齐、没有合并的表：照删', async () => {
    const rows = [[H('A1', 2), H('B1', 2), 'C1'], [H('A2', 3), 'B2', 'C2'], ['A3', H('B3', 3), 'C3']]
    for (const at of [0, 1, 2]) {
      await load(rows, { widths: [2900, 100, 200, 1800, 2500] })
      await ok('table_delete_col', { tableIndex: 0, position: COLS[at], __agent: true })
      assert.deepEqual((await save()).rows.map(r => r.map(c => c.t)), [1, 2, 3].map(r => ['A', 'B', 'C'].filter((_, i) => i !== at).map(c => c + r)))
    }
  })
  // ---- Tables without merged cells: every deletion goes through, none is refused ----
  await check('没有合并单元格的各种表：每次都照删，一次不误拦', async () => {
    const grid = (r, c, t = 'r') => Array.from({ length: r }, (_, i) => Array.from({ length: c }, (_, j) => `${t}${i}c${j}`))
    const plain = tableXml(grid(3, 3)), cell = xml => ({ t: '', s: 1, xml })
    const PLAIN = {
      四行三列: [TABLES.无合并], 两行两列: [grid(2, 2)], 一列: [grid(3, 1)], 五十行六列: [grid(50, 6)], 三十列: [grid(2, 30)], 一列很窄: [grid(3, 3), { widths: [300, 7000, 1500] }],
      边线略不齐: [[[H('A1', 2), H('B1', 2), 'C1'], [H('A2', 3), 'B2', 'C2'], ['A3', H('B3', 3), 'C3']], { widths: [2900, 100, 200, 1800, 2500] }],
      全是空格子: [[['', '', ''], ['', '', ''], ['', '', '']]],
      格里有多段和换行: [[['A1', cell(para(run('一段')) + para('<w:r><w:t>二</w:t><w:br/><w:t>段</w:t><w:tab/><w:t>尾</w:t></w:r>')), 'C1'], ['A2', 'B2', 'C2']]],
      格里有修订: [[['A1', cell(para(`${run('原')}<w:ins w:id="95" ${MARK}>${run('加')}</w:ins><w:del w:id="96" ${MARK}><w:r><w:delText>删</w:delText></w:r></w:del>`)), 'C1'], ['A2', 'B2', 'C2']]],
      // The inner table is number 0. Opened again every time: after undoing the deletion of a row or column with a table in it
      // the engine (r17) cannot save the document any more.
      格里有表格: [[['A1', cell(para(run('前')) + tableXml(TABLES.横着合并) + para(run('后'))), 'C1'], ['A2', 'B2', 'C2']], { tableIndex: 1, reopen: true }],
      没写列宽: [plain.replace(/<w:tblW [^>]*>/, '<w:tblW w:w="0" w:type="auto"/>').replace(/<w:tblLayout[^>]*>/, '').replace(/<w:gridCol [^>]*>/g, '<w:gridCol/>').replace(/<w:tcW [^>]*>/g, '')],
      按百分比: [plain.replace(/<w:tblW [^>]*>/, '<w:tblW w:w="5000" w:type="pct"/>').replace(/<w:tcW [^>]*>/g, '<w:tcW w:w="1666" w:type="pct"/>')],
      居中带边框: [plain.replace(/<w:tblLayout[^>]*>/, '<w:jc w:val="center"/><w:tblBorders><w:insideV w:val="single" w:sz="4"/></w:tblBorders>')],
      从右到左: [plain.replace('<w:tblW', '<w:bidiVisual/><w:tblW')],
      后面还有一张合并的表: [plain + para('') + tableXml(TABLES.两种都有)],
      前面有一张合并的表: [tableXml(TABLES.两种都有) + para('') + plain, { tableIndex: 1 }],
      页眉里的表: [para(''), { header: plain }],
    }
    const count = { 删了: 0, 误拦: 0 }, problems = []
    for (const [name, [body, { tableIndex = 0, reopen, ...options } = {}]] of [...Object.entries(PLAIN), ['软件里插入的表', [null]]]) {
      await load(body || para(''), options)
      if (!body) await ok('insert_table', { rows: grid(3, 3) })
      // by name: an outer table changes its number when the inner one goes
      const tableName = (await ok('table_read', { tableIndex })).table, read = () => ok('table_read', { tableName, maxCols: 60, checkMerged: true })
      const before = await read(), { rows, cols, cells } = before
      if (before.note) problems.push(name + ' 读表说有合并：' + before.note)
      for (const axis of ['row', 'col']) {
        const total = axis === 'row' ? rows : cols
        for (const at of total > 10 ? [0, 1, total >> 1, total - 1] : Array.from({ length: total > 1 ? total : 0 }, (_, i) => i)) for (const agent of [true, false]) {
          const r = await call('table_delete_' + axis, { tableName, position: at + 1, ...(agent ? { __agent: true } : {}) })
          count[r.success ? '删了' : '误拦']++
          const want = axis === 'row' ? cells.filter((_, i) => i !== at) : cells.map(l => l.filter((_, i) => i !== at))
          if (!r.success || JSON.stringify((await read()).cells) !== JSON.stringify(want)) problems.push(`${name} 删第 ${at + 1} ${axis}，${agent ? 'AI' : '用户'}：${r.error || '别的格子变了'}`)
          if (r.success) await (reopen ? load(body, options) : ok('undo'))
        }
      }
      if (JSON.stringify((await read()).cells) !== JSON.stringify(cells)) problems.push(name + ' 撤销后不一样')
    }
    console.log('  没有合并的表 ' + JSON.stringify(count))
    assert.equal(problems.join('\n'), '')
  })

  await check('格子一开头就是另一张表，删这一列：引擎会删成里面那张的列，所以两张都不动，也不说删了', async () => {
    for (const agent of [true, false]) {
      await load([['A1', { t: '', s: 1, xml: tableXml([['i1', 'i2'], ['i3', 'i4']]) + para('') }, 'C1'], ['A2', 'B2', 'C2']])
      const before = await save(), r = await call('table_delete_col', { tableIndex: 1, position: 'B', ...(agent ? { __agent: true } : {}) })
      assert.equal(r.success, false, JSON.stringify(r)); assert.match(r.error, /没有改动/)
      assert.equal((await save()).xml, before.xml)
    }
  })

  // The engine (r17) cannot save the document any more once a column with a table in it was deleted and brought back.
  const inner = t => ({ t: '', s: 1, xml: para(run(t)) + tableXml([['i1', 'i2'], ['i3', 'i4']]) + para('') })
  const bare = { t: '', s: 1, xml: tableXml([['i1', 'i2'], ['i3', 'i4']]) + para('') }
  const bareBelow = [['项目', '金额', '说明'], [H('小计', 2), 'c1'], ['a2', bare, 'c2'], ['a3', 'b3', 'c3']]
  const threeWide = nested => [['a1', 'b1', 'c1'], [H('小计', 2), 'c2'], ['a3', nested === 'B' ? inner('b3') : 'b3', nested === 'C' ? inner('c3') : 'c3']]
  for (const [what, rows, cellName] of [
    ['第一行合并了前两格，里面的表在末列，光标在正文第 3 列', [[H('标的', 2), '数量', '备注'], body(1), ['a2', 'b2', 'c2', inner('d2')]], 'C2'],
    ['第一行合并了中间两格，里面的表在末列，光标在正文第 3 列', [['序号', H('标的', 2), '备注'], body(1), ['a2', 'b2', 'c2', inner('d2')]], 'C2'],
    ['中间一行有合并，里面的表在第 2 列，光标在第 1 列', threeWide('B'), 'A1'],
    ['中间一行有合并，里面的表在第 2 列，光标在第 2 列', threeWide('B'), 'B1'],
    ['里面的表在格子最开头，上一行有合并，光标在第 1 列', bareBelow, 'A1'],
    ['里面的表在格子最开头，上一行有合并，光标在第 2 列', bareBelow, 'B1'],
  ]) await check('格子里还有一张表：' + what + '，一格不动，照样存得了', async () => {
    await load(rows)
    const before = await save(), r = await deleteColumnAt(cellName, 1)   // the inner table is number 0
    assert.deepEqual([r.success, r.code], [false, 'TABLE_MERGED_CELLS'], JSON.stringify(r))
    assert.equal((await save()).xml, before.xml)
  })
  for (const nested of ['B', 'C']) await check(`格子里还有一张表，在第 ${nested} 列，中间一行有合并：哪一行哪一列都不删，文件不变，照样存得了`, async () => {
    await load(threeWide(nested))
    const before = await save()
    for (const agent of [true, false]) for (const [axis, position] of [['col', 1], ['col', 2], ['col', 3], ['row', 1], ['row', 2], ['row', 3]]) {
      const r = await call('table_delete_' + axis, { tableIndex: 1, position, ...(agent ? { __agent: true } : {}) })
      assert.deepEqual([r.success, r.code], [false, 'TABLE_MERGED_CELLS'], axis + position + JSON.stringify(r))
    }
    assert.equal((await save()).xml, before.xml)
  })
  await check('格子里还有一张表，每行格子一样多、合并的位置不一样：哪一行哪一列都不删，文件不变，照样存得了', async () => {
    await load([[H('a1', 2), 'b1'], ['a2', H('b2', 2)], [inner('a3'), H('b3', 2)]])
    const before = await save()
    for (const agent of [true, false]) for (const axis of ['col', 'row']) for (const position of [1, 2]) {
      const r = await call('table_delete_' + axis, { tableIndex: 1, position, ...(agent ? { __agent: true } : {}) })
      assert.deepEqual([r.success, r.code], [false, 'TABLE_MERGED_CELLS'], axis + position + JSON.stringify(r))
    }
    assert.equal((await save()).xml, before.xml)
  })
  // Without merged cells it deletes what it deletes rightly, and leaves the table alone where the engine would not.
  await check('格子里还有一张表，没有合并：删得准的照删，删不准的一格不动，都存得了', async () => {
    const problems = []
    for (const [how, cell] of [['前面有字', inner('x')], ['一开头就是表', bare]]) for (const [nr, nc] of [[0, 0], [0, 2], [1, 1], [2, 0]]) {
      const grid = [1, 2, 3].map(r => ['a', 'b', 'c'].map(c => c + r)), rows = grid.map((l, r) => l.map((t, c) => (r === nr && c === nc ? cell : t)))
      const text = l => l.map(k => (typeof k === 'string' ? k : (k === bare ? '' : 'x') + 'i1i2i3i4')).join('')
      for (const axis of ['row', 'col']) for (const [at, count] of [[0, 1], [1, 1], [2, 1], [1, 2]]) for (const agent of [true, false]) {
        await load(rows)
        const r = await call('table_delete_' + axis, { tableIndex: 1, position: at + 1, count, ...(agent ? { __agent: true } : {}) })
        const gone = i => i >= at && i < at + count
        const wrong = cell === bare && (axis === 'row' ? gone(nr) && nc === 0 : gone(nc) && nr === 0)
        const want = wrong ? rows : axis === 'row' ? rows.filter((_, i) => !gone(i)) : rows.map(l => l.filter((_, i) => !gone(i)))
        let got = 'NOT SAVED'
        try { got = textOf((await save()).xml.match(/<w:tbl>.*<\/w:tbl>/s)[0], 't') } catch { /* reported */ }
        if (r.success === wrong || (wrong && !/没有改动/.test(r.error)) || got !== want.map(text).join('')) problems.push(`${how}，在 ${nr + 1} 行 ${nc + 1} 列，删 ${axis} ${at + 1} 起 ${count}，${agent ? 'AI' : '用户'}：${r.error || '删了'} → ${got}`)
      }
    }
    assert.equal(problems.join('\n'), '')
  })
  await check('光标在格子里的那张表里，它有合并：拦下以后照样存得了', async () => {
    await load([['a1', { t: '', s: 1, xml: para(run('x')) + tableXml([[H('标的', 2), '备注'], ['i1', 'i2', 'i3'], ['j1', 'j2', 'j3']]) + para('') }], ['a2', 'b2']])
    const before = await save()
    for (const agent of [true, false]) assert.equal((await call('table_delete_col', { tableIndex: 0, position: 2, row: 2, ...(agent ? { __agent: true } : {}) })).code, 'TABLE_MERGED_CELLS')
    assert.equal((await save()).xml, before.xml)
  })
  // Deleting a row renumbers the footnotes and fields behind it: that is no damage.
  const numbered = { 脚注: [n => `<w:r><w:footnoteReference w:id="${n}"/></w:r>`, { notes: 4 }], 编号域: [n => `<w:fldSimple w:instr=" SEQ 表 \\* ARABIC ">${run(n)}</w:fldSimple>`, {}] }
  for (const [what, [number, options]] of Object.entries(numbered)) await check(`每行都有${what}，没有合并：每一行每一列都照删`, async () => {
    const rows = [1, 2, 3, 4].map(r => ['a', 'b', 'c'].map(c => ({ t: '', s: 1, xml: para(run(c + r) + (c === 'b' ? number(r) : '')) }))), problems = []
    const names = s => s.rows.map(r => r.map(c => c.t.slice(0, 2)))
    await load(rows, options)
    const before = await save()
    for (const axis of ['row', 'col']) for (let at = 0; at < (axis === 'row' ? 4 : 3); at++) for (const agent of [true, false]) {
      if (axis === 'col' && what === '编号域') await load(rows, options)   // the next check
      const r = await call('table_delete_' + axis, { tableIndex: 0, position: at + 1, ...(agent ? { __agent: true } : {}) }), after = await save()
      const want = axis === 'row' ? names(before).filter((_, i) => i !== at) : names(before).map(l => l.filter((_, i) => i !== at))
      if (!r.success || JSON.stringify(names(after)) !== JSON.stringify(want)) problems.push(`删第 ${at + 1} ${axis}，${agent ? 'AI' : '用户'}：${r.error || JSON.stringify(names(after))}`)
      if (r.success) await ok('undo')
    }
    assert.equal(problems.join('\n'), '')   // the others come after a deletion that was undone
    assert.deepEqual(names(await save()), names(before))
  })
  for (const k of ['foot', 'end']) await check(`没有合并的表，几个格子里有${k === 'foot' ? '脚注' : '尾注'}：叫删的那一行或列删掉，别的字和注都在`, async () => {
    const problems = []
    for (const [noted, axis, position] of [[['a2', 'a4'], 'row', 2], [['b1', 'c1'], 'col', 2], [['b4', 'c4'], 'col', 2], [['a2', 'b2', 'c2', 'c3'], 'col', 1]]) for (const agent of [true, false]) {
      const grid = [1, 2, 3, 4].map(r => ['a', 'b', 'c'].map(c => c + r)), left = axis === 'row' ? grid.filter((_, i) => i !== position - 1) : grid.map(l => l.filter((_, i) => i !== position - 1))
      await load(grid.map(l => l.map(text => ({ t: '', s: 1, xml: para(run(text) + (noted.includes(text) ? `<w:r><w:${k}noteReference w:id="${noted.indexOf(text) + 1}"/></w:r>` : '')) }))), { notes: 4 })
      const r = await call('table_delete_' + axis, { tableIndex: 0, position, ...(agent ? { __agent: true } : {}) }), { xml } = await save()
      const cells = [...xml.matchAll(/<w:tc>.*?<\/w:tc>/gs)].map(m => textOf(m[0], 't') + (m[0].includes(`<w:${k}noteReference `) ? '*' : '')).join(' ')
      const want = left.flat().map(text => text + (noted.includes(text) ? '*' : '')).join(' ')
      if (!r.success || cells !== want) problems.push(`注在 ${noted}，删 ${axis} ${position}，${agent ? 'AI' : '用户'}：${r.error || '删了'} → ${cells}`)
    }
    assert.equal(problems.join('\n'), '')
  })
  // The engine (r17) often cannot write its own format any more once a row with a field was deleted and brought back, and then
  // not for any table of the document. The docx it still writes has no table names.
  const field = (code, text) => `<w:fldSimple w:instr=" ${code} ">${run(text)}</w:fldSimple>`, target = `<w:bookmarkStart w:id="7" w:name="_Ref7"/>${run('目标')}<w:bookmarkEnd w:id="7"/>`
  const FIELDS = { 编号: r => field('SEQ 表 \\* ARABIC', r), 页码: () => field('PAGE', 1), 总页数: () => field('NUMPAGES', 1), 日期: () => field('DATE \\@ &quot;yyyy-MM-dd&quot;', '2026-12-01'), 交叉引用: () => field('REF _Ref7 \\h', '目标'), 求和: () => field('=SUM(ABOVE)', 6) }
  const withFields = (number, letter) => [1, 2, 3, 4].map(r => ['a', 'b', 'c'].map(c => (c === letter ? { t: '', s: 1, xml: para(run(c + r) + number(r)) } : c + r)))
  const plainTwo = [1, 2, 3, 4].map(r => ['x', 'y', 'z'].map(c => c + r))
  const tablesIn = xml => xml.split('<w:tbl>').slice(1).map(t => savedTable('<w:tbl>' + t.slice(0, t.indexOf('</w:tbl>') + 8)).map(r => r.map(c => c.t.slice(0, 2))))
  for (const [what, number] of Object.entries(FIELDS)) await check(`没有合并的表，格子里有${what}，删一行再撤销：接着在本表和别的表删行删列都照删`, async () => {
    const problems = []
    for (const [table, axis, position] of [[0, 'col', 1], [0, 'col', 2], [0, 'row', 1], [1, 'col', 1], [1, 'row', 2]]) for (const agent of [true, false]) {
      await load(para(target) + tableXml(withFields(number, 'b')) + para(run('中间')) + tableXml(plainTwo))
      await ok('table_delete_row', { tableIndex: 0, position: 3 })
      await ok('undo')
      const before = tablesIn((await save()).xml), r = await call('table_delete_' + axis, { tableIndex: table, position, ...(agent ? { __agent: true } : {}) })
      const want = before.map((t, i) => (i !== table ? t : axis === 'row' ? t.filter((_, k) => k !== position - 1) : t.map(l => l.filter((_, k) => k !== position - 1))))
      const got = tablesIn((await save()).xml)
      if (before.length !== 2 || !r.success || JSON.stringify(got) !== JSON.stringify(want)) problems.push(`第 ${table + 1} 张表删 ${axis} ${position}，${agent ? 'AI' : '用户'}：${r.error || '删了'} → ${JSON.stringify(got)}`)
    }
    assert.equal(problems.join('\n'), '')
  })
  await check('同一份文档里删过带编号的行又撤销：有合并的表照样认得出，没碰到合并的列照删', async () => {
    const problems = []
    for (const [name, position, refused] of [['横着合并', 1, true], ['横着合并', 3, false], ['每行格数相同但错开', 1, true], ['格数相同四列错开', 2, true], ['错开又有竖着合并', 2, true]]) for (const agent of [true, false]) {
      const other = TABLES[name], twin = cells(other).map(l => l.map(c => c.t + '乙'))   // as many cells a row, nothing merged
      await load(tableXml(withFields(FIELDS.编号, 'b')) + para('') + (other.every(l => l.length === other[0].length) ? tableXml(twin) + para('') : '') + tableXml(other))
      await ok('table_delete_row', { tableIndex: 0, position: 3 })
      await ok('undo')
      const before = (await save()).xml, r = await call('table_delete_col', { tableIndex: other.every(l => l.length === other[0].length) ? 2 : 1, position, ...(agent ? { __agent: true } : {}) }), after = (await save()).xml
      if (refused ? r.code !== 'TABLE_MERGED_CELLS' || after !== before : !r.success || JSON.stringify(tablesIn(after).pop()) !== JSON.stringify(savedTable(tableXml(withoutCols(other, position - 1, 1).rows)).map(l => l.map(c => c.t.slice(0, 2))))) problems.push(`${name} 删第 ${position} 列，${agent ? 'AI' : '用户'}：${r.error || '删了'} → ${JSON.stringify(tablesIn(after).pop())}`)
    }
    assert.equal(problems.join('\n'), '')
  })
  await check('同一份文档里删过带编号的行又撤销：各种没有合并的表，删列照删', async () => {
    const problems = [], ragged = [[H('A1', 2), H('B1', 2), 'C1'], [H('A2', 3), 'B2', 'C2'], ['A3', H('B3', 3), 'C3']], first = tableXml(withFields(FIELDS.编号, 'b')) + para('')
    const struck = tableXml(plainTwo).replace(/(<w:tr>)((?:(?!<w:tr>).)*x2)/s, `$1<w:trPr><w:del w:id="70" ${MARK}/></w:trPr>$2`)
    const SAMPLES = {
      边线略不齐: [first + tableXml(ragged, [2900, 100, 200, 1800, 2500])],
      里面的表: [first + tableXml([['p1', { t: '', s: 1, xml: para(run('p2')) + tableXml(plainTwo) + para('') }], ['p3', 'p4']])],
      页眉里的表: [first, tableXml(plainTwo)],
      有一行已标删: [first + struck],
      两张一样的表: [first + tableXml(plainTwo) + para('') + tableXml(plainTwo)],
    }
    for (const [name, [content, header]] of Object.entries(SAMPLES)) for (const agent of [true, false]) {
      await load(content, { header })
      const key = name === '边线略不齐' ? 'A2' : 'x2', at = []
      for (let i = 0; i < 4; i++) at.push(JSON.stringify(await call('table_read', { tableIndex: i })))
      const tableIndex = at.findIndex(t => t.includes(key) && !t.includes('p1')), numbered = at.findIndex(t => t.includes('a1'))
      await ok('table_delete_row', { tableIndex: numbered, position: 3 })
      await ok('undo')
      const r = await call('table_delete_col', { tableIndex, position: 1, ...(agent ? { __agent: true } : {}) }), left = JSON.stringify(await call('table_read', { tableIndex }))
      await save()
      if (!r.success || left.includes(key) || !left.includes(key === 'A2' ? 'B2' : 'y2')) problems.push(`${name}，${agent ? 'AI' : '用户'}：${r.error || '删了'} → ${left.slice(0, 200)}`)
    }
    assert.equal(problems.join('\n'), '')
  })
  await check('删过带编号的行又撤销，某行前面或后面少一格的表：和没撤销过时一样', async () => {
    const skip = k => tableXml([['x1', 'y1', 'z1'], k === 'gridBefore' ? ['y2', 'z2'] : ['x2', 'y2'], ['x3', 'y3', 'z3']]).replace(/(<w:tr>)((?:(?!<w:tr>).)*y2)/s, `$1<w:trPr><w:${k} w:val="1"/></w:trPr>$2`)
    const problems = []
    for (const kind of ['gridBefore', 'gridAfter']) for (const position of [1, 2, 3]) for (const agent of [true, false]) {
      const seen = []
      for (const undone of [false, true]) {
        await load(tableXml(withFields(FIELDS.编号, 'b')) + para('') + skip(kind))
        if (undone) { await ok('table_delete_row', { tableIndex: 0, position: 3 }); await ok('undo') }
        const r = await call('table_delete_col', { tableIndex: 1, position, ...(agent ? { __agent: true } : {}) })
        seen.push(JSON.stringify([r.success, r.code, tablesIn((await save()).xml)[1]]))
      }
      if (seen[0] !== seen[1]) problems.push(`${kind} 删第 ${position} 列，${agent ? 'AI' : '用户'}：${seen.join(' → ')}`)
    }
    assert.equal(problems.join('\n'), '')
  })
  await check('只在正文里删掉一段带编号、带交叉引用的字又撤销：没有合并的表删列照删', async () => {
    const problems = []
    for (const what of ['编号', '交叉引用']) for (const agent of [true, false]) {
      await load(para(target) + para(run('正文') + FIELDS[what](1)) + tableXml(plainTwo))
      await ok('set_track_changes', { on: false })
      let index = 0
      while (!(await call('get_paragraph', { index })).text.startsWith('正文')) index++
      await ok('select_paragraph', { index })
      await ok('delete_backward')
      assert.ok(!(await save()).xml.includes('正文'))
      await ok('undo')
      assert.ok((await save()).xml.includes('正文'))
      const r = await call('table_delete_col', { tableIndex: 0, position: 1, ...(agent ? { __agent: true } : {}) }), got = JSON.stringify(tablesIn((await save()).xml)[0])
      if (!r.success || got !== JSON.stringify(plainTwo.map(l => l.slice(1)))) problems.push(`${what}，${agent ? 'AI' : '用户'}：${r.error || '删了'} → ${got}`)
    }
    assert.equal(problems.join('\n'), '')
  })
  await check('删过带编号的行又撤销，两张表的字一样、只有一张合并错开：不多删', async () => {
    const merged = [['k1', H('k2', 2)], [H('m1', 2), 'm2'], ['n1', H('n2', 2)]], plain = merged.map(l => l.map(c => c.t || c))
    for (const agent of [true, false]) for (const which of [1, 2]) {
      await load(tableXml(withFields(FIELDS.编号, 'b')) + para('') + tableXml(merged) + para('') + tableXml(plain))
      await ok('table_delete_row', { tableIndex: 0, position: 3 })
      await ok('undo')
      const before = (await save()).xml, r = await call('table_delete_col', { tableIndex: which, position: 1, ...(agent ? { __agent: true } : {}) }), after = (await save()).xml
      if (r.success) { assert.equal(which, 2); assert.deepEqual(tablesIn(after)[2], plain.map(l => l.slice(1))) } else { assert.equal(r.code, 'TABLE_MERGED_CELLS'); assert.equal(after, before) }
    }
  })
  await check('两张表的字一样、都没有合并，列宽不同：哪一张的哪一列都照删', async () => {
    const blank = [1, 2, 3].map(() => ['', '', '']), sign = [['甲方（盖章）：', '乙方（盖章）：'], ['', ''], ['日期：', '日期：']]
    const problems = []
    for (const [what, rows, widths] of [['空白表', blank, [[3000, 3000, 3000], [1000, 5000, 3000]]], ['签字栏，差一点点', sign, [[4500, 4500], [4480, 4520]]], ['签字栏，差很多', sign, [[4500, 4500], [2500, 6500]]]]) {
      for (const undone of [false, true]) for (const agent of [true, false]) for (const which of [1, 2]) for (let c = 1; c <= rows[0].length; c++) {
        await load(tableXml(withFields(FIELDS.编号, 'b')) + para('') + tableXml(rows, widths[0]) + para('') + tableXml(rows, widths[1]))
        if (undone) { await ok('table_delete_row', { tableIndex: 0, position: 3 }); await ok('undo') }
        const before = tablesIn((await save()).xml), r = await call('table_delete_col', { tableIndex: which, position: c, ...(agent ? { __agent: true } : {}) }), after = tablesIn((await save()).xml)
        const expected = before.map((t, i) => (i === which ? t.map(l => l.filter((_, k) => k !== c - 1)) : t))
        if (!r.success || JSON.stringify(after) !== JSON.stringify(expected)) problems.push(`${undone ? '撤销过，' : ''}${what}，第 ${which} 张，第 ${c} 列，${agent ? 'AI' : '用户'}：${r.success ? JSON.stringify(after[which]) : r.code || r.error}`)
      }
    }
    assert.equal(problems.join('\n'), '')
  })
  await check('两张空白表，只有一张合并错开：碰到合并的列哪一张都不删，文件不变', async () => {
    const merged = [['', H('', 2)], [H('', 2), ''], ['', H('', 2)]], plain = merged.map(l => l.map(() => ''))
    for (const agent of [true, false]) for (const which of [0, 1]) for (const c of [1, 2]) {
      await load(tableXml(merged) + para('') + tableXml(plain))
      const before = (await save()).xml, r = await call('table_delete_col', { tableIndex: which, position: c, ...(agent ? { __agent: true } : {}) })
      assert.deepEqual([r.success, r.code], [false, 'TABLE_MERGED_CELLS'], `${which} ${c} ${agent}`)
      assert.equal((await save()).xml, before)
    }
  })
  // Which table of the saved file is the one in the editor? Notes, and text boxes, have tables too.
  const numberOf = async text => { for (let i = 0; ; i++) if (JSON.stringify(await ok('table_read', { tableIndex: i })).includes(text)) return i }
  const undoneRow = async () => { await ok('table_delete_row', { tableIndex: await numberOf('a1'), position: 3 }); await ok('undo') }
  const shifted = p => [[H(p + '甲', 2), p + '乙'], [p + '丙', H(p + '丁', 2)], [H(p + '戊', 2), p + '己']], twoCols = p => ['一二', '三四', '五六'].map(l => [...l].map(t => p + t))
  const noteRef = k => para(run('正文') + `<w:r><w:${k}noteReference w:id="1"/></w:r>`)
  for (const [k, where] of [['foot', '脚注'], ['end', '尾注']]) await check(`表在${where}里，正文另有一张每行格数一样的表：合并错开的拦下、文件不变，没有合并的照删`, async () => {
    const problems = []
    for (const merged of [true, false]) for (const undone of [false, true]) for (const position of [1, 2]) for (const agent of [true, false]) {
      await load(noteRef(k) + tableXml(withFields(FIELDS.编号, 'b')) + para('') + tableXml(merged ? twoCols('文') : shifted('文')), { notes: { tbl: tableXml(merged ? shifted('注') : twoCols('注')) } })
      if (undone) await undoneRow()
      const before = (await save()).all, r = await call('table_delete_col', { tableIndex: await numberOf(merged ? '注甲' : '注一'), position, ...(agent ? { __agent: true } : { row: 1 }) }), after = (await save()).all
      const gone = [...(merged ? '甲乙丙丁戊己' : '一二三四五六')].filter(t => !after.includes('注' + t)).join('')
      if (merged ? r.code !== 'TABLE_MERGED_CELLS' || after !== before : !r.success || gone !== ['一三五', '二四六'][position - 1]) problems.push(`${merged ? '有合并' : '没有合并'}${undone ? '，撤销过' : ''}，删第 ${position} 列，${agent ? 'AI' : '用户'}：${r.error || '删了'}，少了 ${gone}`)
    }
    assert.equal(problems.join('\n'), '')
  })
  const textBox = content => `<w:r><w:pict><v:shape xmlns:v="urn:schemas-microsoft-com:vml" style="width:120pt;height:60pt" type="#_x0000_t202"><v:textbox><w:txbxContent>${content}${para('')}</w:txbxContent></v:textbox></v:shape></w:pict></w:r>`
  const drawn = content => `<w:r><mc:AlternateContent xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006"><mc:Choice xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape" Requires="wps"><w:drawing><wp:inline xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" distT="0" distB="0" distL="0" distR="0"><wp:extent cx="1500000" cy="700000"/><wp:docPr id="7" name="box"/><a:graphic xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><a:graphicData uri="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"><wps:wsp><wps:cNvSpPr txBox="1"/><wps:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="1500000" cy="700000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></wps:spPr><wps:txbx><w:txbxContent>${content}${para('')}</w:txbxContent></wps:txbx><wps:bodyPr/></wps:wsp></a:graphicData></a:graphic></wp:inline></w:drawing></mc:Choice></mc:AlternateContent></w:r>`
  for (const [kind, box] of Object.entries({ VML: textBox, DrawingML: drawn })) {
    await check(kind + '：表在文本框里，正文另有一张每行格数一样的表：合并错开的拦下、文件不变，没有合并的照删', async () => {
      const problems = []
      for (const merged of [true, false]) for (const undone of [false, true]) for (const position of [1, 2]) for (const agent of [true, false]) {
        await load(tableXml(withFields(FIELDS.编号, 'b')) + para(run('框') + box(tableXml(merged ? shifted('框') : twoCols('框')))) + tableXml(merged ? twoCols('文') : shifted('文')))
        if (undone) await undoneRow()
        const before = (await save()).xml, r = await call('table_delete_col', { tableIndex: await numberOf(merged ? '框甲' : '框一'), position, ...(agent ? { __agent: true } : { row: 1 }) }), after = (await save()).xml
        const gone = [...(merged ? '甲乙丙丁戊己' : '一二三四五六')].filter(t => !after.includes('框' + t)).join('')
        if (merged ? r.code !== 'TABLE_MERGED_CELLS' || after !== before : !r.success || gone !== ['一三五', '二四六'][position - 1]) problems.push(`${merged ? '有合并' : '没有合并'}${undone ? '，撤销过' : ''}，删第 ${position} 列，${agent ? 'AI' : '用户'}：${r.error || '删了'}，少了 ${gone}`)
      }
      assert.equal(problems.join('\n'), '')
    })
    const boxed = { t: '', s: 1, xml: para(run('b3') + box(tableXml([['i1', 'i2'], ['i3', 'i4']]))) }
    await check(kind + '：格子里有文本框，文本框里有一张表，另一行有合并：哪一行哪一列都不删，文件不变，照样存得了', async () => {
      await load([['a1', 'b1', 'c1'], [H('小计', 2), 'c2'], ['a3', boxed, 'c3']])
      const tableIndex = JSON.stringify(await call('table_read', { tableIndex: 0 })).includes('"a1"') ? 0 : 1, before = await save()
      for (const agent of [true, false]) for (const [axis, position] of [['col', 1], ['col', 2], ['col', 3], ['row', 1], ['row', 2], ['row', 3]]) {
        const r = await call('table_delete_' + axis, { tableIndex, position, ...(agent ? { __agent: true } : { row: 1 }) })
        assert.deepEqual([r.success, r.code], [false, 'TABLE_MERGED_CELLS'], axis + position + JSON.stringify(r))
        assert.equal((await save()).xml, before.xml)
      }
    })
    await check(kind + '：格子里有文本框，文本框里有一张表，没有合并：行列照删，照样存得了', async () => {
      for (const agent of [true, false]) for (const [axis, position, gone] of [['col', 1, 'a'], ['col', 2, 'b'], ['row', 1, '1'], ['row', 3, '3']]) {
        await load([['a1', 'b1', 'c1'], ['a2', 'b2', 'c2'], ['a3', boxed, 'c3']])
        const tableIndex = JSON.stringify(await call('table_read', { tableIndex: 0 })).includes('"a1"') ? 0 : 1
        await ok('table_delete_' + axis, { tableIndex, position, ...(agent ? { __agent: true } : { row: 1 }) })
        const { xml } = await save(), names = ['a1', 'b1', 'c1', 'a2', 'b2', 'c2', 'a3', 'b3', 'c3']
        assert.deepEqual(names.filter(t => xml.includes('>' + t + '<')), names.filter(t => !t.includes(gone)), axis + position)
      }
    })
  }
  // Two tables with as many cells in every row are told apart by their text: nothing that a cell can hold may get in the way.
  await check('两张每行格数一样、都没有合并的表，格子里有各种东西：删列照删', async () => {
    const r = (props, inner) => `<w:r><w:rPr>${props}</w:rPr>${inner}</w:r>`, t = '<w:t>里</w:t>', sdt = (props, text) => `<w:sdt><w:sdtPr>${props}</w:sdtPr><w:sdtContent>${run(text)}</w:sdtContent></w:sdt>`
    const complex = (code, text) => ['begin', '', 'separate', text, 'end'].map((k, i) => (i === 1 ? `<w:r><w:instrText xml:space="preserve"> ${code} </w:instrText></w:r>` : i === 3 ? run(text) : `<w:r><w:fldChar w:fldCharType="${k}"/></w:r>`)).join('')
    const HELD = {
      制表符和换行: run('前') + '<w:r><w:tab/><w:t>中</w:t><w:br/><w:t>后</w:t></w:r>', 两段: run('前') + '</w:p><w:p>' + run('后'), 空格: run('前  后 　&#160;全'), 转义字符: run('&lt;a&gt; &amp;amp; &quot;b&quot; &apos;'), 表情: run('前😀后'),
      符号: `<w:r><w:sym w:font="Wingdings" w:char="F0FE"/></w:r>`, 连字符: '<w:r><w:t>前</w:t><w:noBreakHyphen/><w:t>中</w:t><w:softHyphen/><w:t>后</w:t></w:r>', 隐藏字: r('<w:vanish/>', t), 大写: r('<w:caps/>', '<w:t>abc</w:t>'),
      超链接: `<w:hyperlink w:anchor="_Ref7">${run('链接')}</w:hyperlink>`, 书签: target.replace(/^<w:p>|<\/w:p>$/g, ''), 注音: `<w:r><w:ruby><w:rubyPr><w:rubyAlign w:val="center"/><w:hps w:val="10"/><w:hpsRaise w:val="18"/><w:hpsBaseText w:val="21"/><w:lid w:val="zh-CN"/></w:rubyPr><w:rt>${run('hàn')}</w:rt><w:rubyBase>${run('韩')}</w:rubyBase></w:ruby></w:r>`,
      公式: '<m:oMath xmlns:m="http://schemas.openxmlformats.org/officeDocument/2006/math"><m:r><m:t>x+1</m:t></m:r></m:oMath>', 勾选框: sdt('<w14:checkbox xmlns:w14="http://schemas.microsoft.com/office/word/2010/wordml"><w14:checked w14:val="1"/></w14:checkbox>', '☒'), 下拉框: sdt('<w:dropDownList><w:listItem w:displayText="甲" w:value="1"/><w:listItem w:displayText="乙" w:value="2"/></w:dropDownList>', '甲'), 日期框: sdt('<w:date><w:dateFormat w:val="yyyy-MM-dd"/></w:date>', '2026-12-01'),
      新加的字: `<w:ins w:id="81" ${MARK}>${run('新')}</w:ins>`, 删掉的字: `<w:del w:id="82" ${MARK}><w:r><w:delText>旧</w:delText></w:r></w:del>`, 批注: `<w:commentRangeStart w:id="1"/>${run('批')}<w:commentRangeEnd w:id="1"/><w:r><w:commentReference w:id="1"/></w:r>`,
      域: complex('REF _Ref7 \\h', '目标') + complex('SEQ 图 \\* ARABIC', '1') + complex('PAGE', '1'), 域里有域: `<w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText xml:space="preserve"> IF </w:instrText></w:r>${complex('PAGE', '1')}<w:r><w:instrText xml:space="preserve"> = 1 "甲" "乙" </w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r>${run('甲')}<w:r><w:fldChar w:fldCharType="end"/></w:r>`,
      旧式填空: '<w:r><w:fldChar w:fldCharType="begin"><w:ffData><w:name w:val="f1"/><w:enabled/><w:textInput/></w:ffData></w:fldChar></w:r><w:r><w:instrText xml:space="preserve"> FORMTEXT </w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r>' + run('填空') + '<w:r><w:fldChar w:fldCharType="end"/></w:r>', 旧式勾选: '<w:r><w:fldChar w:fldCharType="begin"><w:ffData><w:name w:val="f2"/><w:enabled/><w:checkBox><w:sizeAuto/><w:default w:val="1"/></w:checkBox></w:ffData></w:fldChar></w:r><w:r><w:instrText xml:space="preserve"> FORMCHECKBOX </w:instrText></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r>',
      脚注: '<w:r><w:footnoteReference w:id="1"/></w:r>', 文本框: textBox(para(run('框'))),
    }
    const problems = []
    for (const [what, inner] of Object.entries(HELD)) for (const mode of ['all', 'final']) {
      await load((what === '书签' ? '' : para(target)) + tableXml(plainTwo) + para('') + tableXml(plainTwo.map((l, i) => (i === 1 ? [l[0], { t: '', s: 1, xml: para(run('y2') + inner) }, l[2]] : l.map(c => c + '乙')))), { notes: 1, mode })
      const r = await call('table_delete_col', { tableIndex: await numberOf('x1乙'), position: 1, __agent: true })
      if (!r.success) problems.push(`${what}，${mode}：${r.error}`)
      await save()
    }
    assert.equal(problems.join('\n'), '')
  })

  // ---- Reading: the confirmation card shows only the position when the reply has a note ----
  await check('读表：有合并单元格的都注明，列数按最宽的一行', async () => {
    const problems = []
    for (const [name, rows] of Object.entries(TABLES)) {
      await load(rows)
      const widest = Math.max(...rows.map(r => r.length)), merged = name !== '无合并', card = await ok('table_read', { tableIndex: 0, checkMerged: true }), plain = await ok('table_read', { tableIndex: 0 })
      if (!!card.note !== merged) problems.push(name + ' 确认卡读表：' + (card.note || '没有注明'))
      // without checkMerged: what the editor itself can see
      if (!!plain.note !== (merged && !['每行格数相同但错开', '格数相同四列错开'].includes(name))) problems.push(name + ' 读表：' + (plain.note || '没有注明'))
      if (card.cols !== widest || card.cells.some((l, r) => JSON.stringify(l) !== JSON.stringify(Array.from({ length: widest }, (_, c) => cells(rows)[r][c]?.t || '')))) problems.push(name + '：' + card.cols + ' 列 ' + JSON.stringify(card.cells))
    }
    assert.equal(problems.join('\n'), '')
  })
  await check('读表：第一行合并了前两格，第三格的字也读得到', async () => {
    await load([[H('合并标题', 2), '备注'], ['子项一', '内容一', '说明一'], ['子项二', '内容二', '说明二']])
    const r = await ok('table_read', { tableIndex: 0, maxRows: 2, maxCols: 500, checkMerged: true })
    assert.deepEqual([r.rows, r.cols, r.cells[1], !!r.note], [3, 3, ['子项一', '内容一', '说明一'], true])
  })

  // ---- Too few columns counted: nothing may be written or inserted at another place ----
  await check('写被合并盖住的格子：不写，也不说写了', async () => {
    await load(TABLES.竖着合并)
    const before = await save(), r = await call('table_set_cell', { tableIndex: 0, cell: 'A4', text: '看不见的字', __agent: true })
    assert.equal(r.success, false, JSON.stringify(r)); assert.match(r.error, /^没有写入：A4/)
    assert.equal((await save()).xml, before.xml)
    await ok('table_set_cell', { tableIndex: 0, cell: 'A3', text: '会议用品', __agent: true })
  })
  await check('第一行有合并的表，AI 插入列：认不准位置就不插；插到最左、最右照做，位置报对', async () => {
    for (const position of ['B', 'C', 'D']) {
      await load(TABLES.表头合并)
      const before = await save(), r = await call('table_add_col', { tableIndex: 0, position, __agent: true })
      assert.equal(r.success, false, JSON.stringify(r)); assert.match(r.error, /没有插入，请手动处理/)
      assert.equal((await save()).xml, before.xml)
    }
    for (const [position, at, cols] of [['A', 'A', 4], [undefined, 'D', 4]]) {
      await load(TABLES.表头合并)
      const r = await ok('table_add_col', { tableIndex: 0, ...(position ? { position } : {}), __agent: true })
      assert.deepEqual([r.insertedAt, r.cols], [at, cols])
      assert.deepEqual(show((await save()).rows)[1], position ? ' | A2 | B2 | C2' : 'A2 | B2 | C2 | ')
    }
  })
  await check('六十列的表：第 27 列往后读写的是同一列', async () => {
    const wide = [0, 1].map(r => Array.from({ length: 60 }, (_, c) => `r${r}c${c}`))
    await load(wide)
    assert.deepEqual((await ok('table_read', { tableIndex: 0, maxCols: 60 })).cells, wide)
    assert.equal((await ok('table_set_cell', { tableIndex: 0, cell: 'AA2', text: '新', __agent: true })).oldText, 'r1c26')
  })
  await check('列数多的表（30 列）照删', async () => {
    const wide = [0, 1].map(r => Array.from({ length: 30 }, (_, c) => `r${r}c${c}`))
    await load(wide)
    await ok('table_delete_col', { tableIndex: 0, position: 28 })
    assert.deepEqual((await save()).rows.map(r => r.map(c => c.t)), wide.map(r => r.filter((_, i) => i !== 27)))
  })

  // ---- Excel: the same loss when the first row (column) of a merged cell is deleted; other merged cells only get smaller ----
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
  for (const [what, merge, data, axis, at, n, left] of [   // left: the merged cells afterwards, null = refused
    ['没有合并', [], sheetCells, 'row', 2, 1, []],
    ['竖着合并两行，删第一行', ['A3:A4'], sheetCells, 'row', 2, 1, null],
    ['竖着合并三行，删第一行', ['A3:A5'], sheetCells, 'row', 2, 1, null],
    ['竖着合并三行，删中间一行', ['A3:A5'], sheetCells, 'row', 3, 1, ['A3:A4']],
    ['竖着合并三行，连上一行一起删两行', ['A3:A5'], sheetCells, 'row', 1, 2, null],
    ['删合并格上面的一行', ['A3:A4'], sheetCells, 'row', 1, 1, ['A2:A3']],
    ['整块合并都在删的行里', ['A3:A4'], sheetCells, 'row', 2, 2, []],
    ['横着合并，删第一列', ['A1:C1'], wideTitle, 'col', 0, 1, null],
    ['横着合并，删第二列', ['A1:C1'], wideTitle, 'col', 1, 1, ['A1:B1']],
  ]) await check('Excel：' + what + (left ? '，照删' : '，一格不动'), async () => {
    await ok('load_document', { name: 's.xlsx', bytes: await xlsx(merge, data), authorName: '用户甲' })
    const before = await saveSheet()
    const r = await call('sheet_edit_rows_cols', { op: axis === 'row' ? 'delete_rows' : 'delete_cols', start: axis === 'row' ? at + 1 : COLS[at], count: n, __agent: true })
    if (!left) {
      assert.deepEqual([r.success, r.code], [false, 'TABLE_MERGED_CELLS'], JSON.stringify(r))
      assert.ok(r.error.includes(REFUSED), r.error)
      assert.deepEqual(await saveSheet(), before)
      return
    }
    assert.equal(r.success, true, JSON.stringify(r))
    assert.deepEqual(await saveSheet(), { cells: shift(data, axis, at, n), merged: left })
    await ok('undo'); assert.deepEqual(await saveSheet(), before)
  })
})

// The way back fails: the reply says what is different and never claims that nothing was changed.
await session(served(src => {
  const at = src.indexOf('function changeTable('), cut = "undoStep(um, 'undo', function () { um.undo(); });"
  const i = at < 0 ? -1 : src.indexOf(cut, at)
  // and the merge is not noticed beforehand
  return i < 0 ? src : (src.slice(0, i) + src.slice(i + cut.length)).replace('if (!columnsLineUp(edges, before, c, count)) return', 'if (false) return')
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
// The engine (r17) breaks off in the middle of writing its own format once a row with a field was deleted and brought back, and leaves
// the document with "modified" and change tracking switched off: what is typed after that is not saved by itself, and not tracked.
await session(served(src => {
  const posts = [["if (modifiedNow) { editGen++; post('modified'); }", "if (modifiedNow) { editGen++; self.POSTS++; post('modified'); }"], ["if (!exportInFlight && xModel.isModified()) post('modified');", "if (!exportInFlight && xModel.isModified()) { self.POSTS++; post('modified'); }"],
    ['  get_doc_kind(p) {', `  get_doc_kind(p) { if (p && p.test) {
      if (p.test === 'saved') { xModel.setModified(false); self.POSTS = 0; }
      return { success: true, state: [self.POSTS > 0, !!xModel.isModified(), xModel.isSetModifiedEnabled(), !!xModel.getPropertyValue('RecordChanges')] }; }`]]
  for (const [from, to] of posts) { assert.ok(src.includes(from), from); src = src.replace(from, () => to) }
  return src
}), async page => {
  const { call, ok, load, save } = tools(page)
  const number = r => `<w:fldSimple w:instr=" SEQ 表 \\* ARABIC ">${run(r)}</w:fldSimple>`, rest = () => new Promise(r => setTimeout(r, 300))
  await check('删过带编号的行又撤销，再删列、再读表，之后改字照样会自动存盘、照样留修订', async () => {
    const problems = []
    for (const undone of [false, true]) for (const [what, action, params] of [['拦下的删列', 'table_delete_col', { tableIndex: 1, position: 1, __agent: true }], ['删成的删列', 'table_delete_col', { tableIndex: 2, position: 1, __agent: true }], ['自己删列', 'table_delete_col', { tableIndex: 2, position: 1, row: 1 }], ['删行', 'table_delete_row', { tableIndex: 0, position: 2, __agent: true }], ['读表', 'table_read', { tableIndex: 1, checkMerged: true }]]) {
      await load(tableXml([1, 2, 3, 4].map(r => ['a' + r, { t: '', s: 1, xml: para(run('b' + r) + number(r)) }])) + para('') + tableXml(TABLES.每行格数相同但错开) + para('') + tableXml([['x1', 'y1', 'z1'], ['x2', 'y2', 'z2']]))
      if (undone) { await ok('table_delete_row', { tableIndex: 0, position: 3 }); await ok('undo') }
      await call(action, params)
      await rest()
      await ok('get_doc_kind', { test: 'saved' })
      await ok('table_set_cell', { tableIndex: 2, cell: 'A1', text: '改一格' })
      await rest()
      const { state } = await ok('get_doc_kind', { test: 'now' }), { xml } = await save()
      if (JSON.stringify(state) !== JSON.stringify([true, true, true, true]) || !/<w:ins (?:(?!<\/w:ins>).)*改一格/s.test(xml)) problems.push(`${undone ? '撤销过，' : ''}${what}：${JSON.stringify(state)}`)
    }
    assert.equal(problems.join('\n'), '')
  })
})
// Where the cells are cannot be found out.
await session(served(src => src.replace(/(function cellEdges\(before\) \{)/, '$1 return [];')), async page => {
  const { call, load, save } = tools(page)
  await check('认不准有没有合并：AI 删列一格不动并提示，读表注明', async () => {
    await load(TABLES.无合并)
    const before = await save(), r = await call('table_delete_col', { tableIndex: 0, position: 'B', __agent: true })
    assert.deepEqual([r.success, r.code], [false, 'TABLE_MERGED_CELLS'], JSON.stringify(r))
    assert.ok(r.error.includes(REFUSED), r.error)
    assert.equal((await save()).xml, before.xml)
    assert.ok((await call('table_read', { tableIndex: 0, checkMerged: true })).note)
  })
})
await browser.close()
console.log(`${passed} passed, ${failed} failed`)
process.exit(failed ? 1 : 0)
