// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3097：「删掉采购清单里第 5 项这一行」，AI 只清空了品名那一格，却说整行已删。
// 清空一格时，编辑器的回执必须说明这是表格里的哪一格（整行还在）；要删整行走 table_delete_row。
// 结果一律存成 docx 再读回来核。
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, startServer, launchBrowser, loadPuppeteer, ORIGIN } from './_boot.mjs'

const ROWS = [['序号', '品名', '数量', '小计'], ['1', '办公桌', '10', '8,000'], ['2', '饮水机', '2', '1,200'], ['3', '白板', '3', '900']]
const run = t => `<w:p><w:r><w:t>${t}</w:t></w:r></w:p>`
const table = rows => '<w:tbl><w:tblPr><w:tblW w:w="8000" w:type="dxa"/></w:tblPr>'
  + rows.map(r => '<w:tr>' + r.map(c => `<w:tc><w:tcPr><w:tcW w:w="2000" w:type="dxa"/></w:tcPr>${run(c)}</w:tc>`).join('') + '</w:tr>').join('') + '</w:tbl>'
async function documentBytes() {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
  zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  // two tables: the receipt must name the second one
  zip.file('word/document.xml', `<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>${run('第一条 甲方采购办公家具。')}${table([['甲方', '某某公司'], ['乙方', '某某家具厂']])}${run('附件一 采购清单')}${table(ROWS)}${run('第二条 本条整段删除。')}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/></w:sectPr></w:body></w:document>`)
  return Array.from(await zip.generateAsync({ type: 'uint8array' }))
}

preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
let failed = 0
const check = (name, fn) => { try { fn(); console.log('PASS ' + name) } catch (e) { failed++; console.log('FAIL ' + name + ': ' + e.message.split('\n').slice(0, 12).join(' ')) } }
try {
  const page = await browser.newPage()
  await page.setViewport({ width: 1280, height: 900, deviceScaleFactor: 1 })
  await page.goto(ORIGIN + '/editor.html?verify=1&lowa=/lowa/', { waitUntil: 'domcontentloaded' })
  await page.waitForFunction('!!window.__loExecutor', { timeout: 240000 })
  const ok = async (action, params = {}) => {
    const r = await page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), action, params)
    assert.equal(r.success, true, action + ': ' + JSON.stringify(r))
    return r
  }
  const load = async (mode) => {
    await ok('load_document', { name: 'purchase.docx', bytes: await documentBytes(), authorName: '用户甲' })
    await ok('set_revision_view', { mode })
  }
  // rows of the second table as saved: [kept text, deleted text] of every cell
  const savedRows = async () => {
    const r = await ok('export_document', { name: 'purchase.docx' })
    const xml = await (await JSZip.loadAsync(Uint8Array.from(Object.values(r.bytes)))).file('word/document.xml').async('string')
    const text = (s, tag) => [...s.matchAll(new RegExp(`<w:${tag}(?: [^>]*)?>([^<]*)</w:${tag}>`, 'g'))].map(m => m[1]).join('')
    return [...xml.matchAll(/<w:tbl>.*?<\/w:tbl>/gs)][1][0].match(/<w:tr[ >].*?<\/w:tr>/gs)
      .map(tr => tr.match(/<w:tc>.*?<\/w:tc>/gs).map(tc => [text(tc, 't'), text(tc, 'delText')]))
  }
  const find = async keyword => (await ok('find_text_locations', { keyword })).matches[0]
  const AT = { tableIndex: 1, row: 3, cell: 'B3' }
  const pick = c => c && { tableIndex: c.tableIndex, row: c.row, cell: c.cell }

  for (const mode of ['all', 'final', 'balloons']) {
    await load(mode)
    const hit = await find('饮水机')
    check(mode + '：查找命中说明在表格的哪一格', () => assert.deepEqual(pick(hit.tableCell), AT))
    const r = await ok('replace_at_position', { anchor: hit.anchorId, newText: '', __agent: true })
    const saved = await savedRows()
    check(mode + '：清空一格的回执说明是哪一格', () => { assert.equal(r.paragraphAfterEdit, ''); assert.deepEqual(pick(r.tableCell), AT) })
    check(mode + '：文件里这一行还在，只标删了品名', () => assert.deepEqual(saved[2], [['2', ''], ['', '饮水机'], ['2', ''], ['1,200', '']]))
    check(mode + '：其他行没动', () => assert.deepEqual(saved.filter((_, i) => i !== 2).map(x => x.map(c => c[0])), ROWS.filter((_, i) => i !== 2)))

    await load(mode)
    const sel = await find('饮水机')
    await ok('set_selection', { anchor: sel.anchorId })
    const d = await ok('delete_selection', { __agent: true })
    check(mode + '：删除选中的一格，回执同样说明', () => assert.deepEqual(pick(d.tableCell), AT))

    await load(mode)
    const body = await find('第二条 本条整段删除。')
    const b = await ok('replace_at_position', { anchor: body.anchorId, newText: '', __agent: true })
    check(mode + '：正文整段删除不带表格信息', () => { assert.equal(b.paragraphAfterEdit, ''); assert.equal(body.tableCell, undefined); assert.equal(b.tableCell, undefined) })

    await load(mode)
    const at = (await find('饮水机')).tableCell || AT
    await ok('table_delete_row', { tableIndex: at.tableIndex, position: at.row, __agent: true })
    const left = await savedRows()
    check(mode + '：按回执给的行号删行，文件里整行没了、其他行不动', () => assert.deepEqual(left.map(x => x.map(c => c[0])), ROWS.filter((_, i) => i !== 2)))
  }
} finally {
  await browser.close()
  server.close()
}
console.log(failed ? failed + ' FAILED' : 'all passed')
process.exit(failed ? 1 : 0)
