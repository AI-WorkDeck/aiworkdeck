#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Tables that say nothing about their cell margins do not get the engine's own on saving (dev-board#3197). Through the
// host's own relay, in the real engine: typed in and saved three times, then opened and saved again. Margins the file
// has, or the user chose, stay as they are, and so do those of a new table. Tables with margins keep their indent, however
// often the file is opened and saved, in every mode, unless the user moved or aligned them; in the headers, none gets that of another.
//   node tests/lowa-e2e/docx-cell-margins.mjs
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { docx } from './fixtures/untouched-text-docx.mjs'

const TYPED = 'ZQX改动处', keep = process.env.LOWA_E2E_OUT
const p = text => `<w:p>${text && `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`}</w:p>`
const PRICES = [['阶段', '价款'], ['第一阶段', '人民币 32,000,000 元'], ['第二阶段', '人民币 8,000,000 元']]
const PARTIES = [['甲方（盖章）', '乙方（盖章）'], ['', '']]
const table = (rows, properties = '') => `<w:tbl><w:tblPr>${properties}<w:tblW w:w="5000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="2500"/><w:gridCol w:w="2500"/></w:tblGrid>${rows.map(row => `<w:tr>${row.map(text => `<w:tc><w:tcPr><w:tcW w:w="2500" w:type="dxa"/></w:tcPr>${p(text)}</w:tc>`).join('')}</w:tr>`).join('')}</w:tbl>${p('')}`
const margins = sides => `<w:tblCellMar>${sides.map(([side, w]) => `<w:${side} w:w="${w}" w:type="dxa"/>`).join('')}</w:tblCellMar>`
const withMargins = (rows, sides) => table(rows).replace('</w:tblPr>', margins(sides) + '</w:tblPr>')
async function contract(body, { mode = 15, styles = '' } = {}) {
  const bytes = await docx(p('价款与支付') + body + p('本合同一式两份。') + '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1800" w:bottom="1440" w:left="1800" w:header="851" w:footer="992" w:gutter="0"/></w:sectPr>', { mode })
  if (!styles) return bytes
  const zip = await JSZip.loadAsync(bytes), add = async (name, before, text) => zip.file(name, (await zip.file(name).async('string')).replace(before, text + before))
  zip.file('word/styles.xml', `<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">${styles}</w:styles>`)
  await add('[Content_Types].xml', '</Types>', '<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>')
  await add('word/_rels/document.xml.rels', '</Relationships>', '<Relationship Id="styles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>')
  return zip.generateAsync({ type: 'uint8array' })
}
/** As in files of other programs. */
async function withoutMode(bytes) {
  const zip = await JSZip.loadAsync(bytes)
  zip.file('word/settings.xml', (await zip.file('word/settings.xml').async('string')).replace(/<w:compatSetting [^>]*>/, ''))
  return zip.generateAsync({ type: 'uint8array' })
}
/** Of each table: its left and right margin (null: it has none), its indent, its side, and its words. */
async function tables(bytes, part = 'word/document.xml') {
  const xml = await (await JSZip.loadAsync(bytes)).file(part).async('string')
  return xml.split('<w:tbl>').slice(1).map(text => {
    const one = text.split('</w:tbl>')[0], own = one.match(/<w:tblCellMar>.*?<\/w:tblCellMar>/)?.[0]
    const side = names => Number(own.match(new RegExp(`<w:(?:${names}) w:w="(\\d+)"`))?.[1] ?? NaN)
    return { margins: own ? [side('left|start'), side('right|end')] : null, indent: Number(one.match(/<w:tblInd w:w="(-?\d+)"/)?.[1] ?? 0), side: one.match(/<w:jc w:val="(\w+)"/)?.[1], words: [...one.matchAll(/<w:t(?: [^>]*)?>([^<]*)/g)].map(m => m[1]).join('') }
  })
}

/** The same of the headers, in this order; Writer gives them names and an order of its own. */
const KINDS = ['default', 'even', 'first']
async function inHeaders(bytes) {
  const zip = await JSZip.loadAsync(bytes), body = await zip.file('word/document.xml').async('string'), rels = await zip.file('word/_rels/document.xml.rels').async('string')
  const found = []
  for (const kind of KINDS) {
    const id = body.match(/<w:headerReference [^>]*>/g).find(tag => tag.includes(`w:type="${kind}"`)).match(/r:id="([^"]*)"/)[1]
    found.push(...await tables(bytes, 'word/' + rels.match(/<Relationship [^>]*>/g).find(tag => tag.includes(`Id="${id}"`)).match(/Target="([^"]*)"/)[1]))
  }
  return found
}

const DEBUG = `
  debug_cell_margins(p) { // what the user does in the table's properties
    const one = xModel.getTextTables().getByIndex(0);
    for (const name of one.getCellNames()) for (const side of ['Left', 'Right']) one.getCellByName(name).setPropertyValue(side + 'BorderDistance', p.to);
    return { success: true };
  },
  debug_move_table(p) {
    const one = xModel.getTextTables().getByIndex(0);
    one.setPropertyValue('LeftMargin', one.getPropertyValue('LeftMargin') + p.by);
    return { success: true };
  },
  debug_center_table() {
    xModel.getTextTables().getByIndex(0).setPropertyValue('HoriOrient', shortAny(2)); // HoriOrientation.CENTER
    return { success: true };
  },
`
function patchServed(urlPath, content) {
  if (urlPath === '/office_thread.js') {
    const s = content.toString('utf8')
    assert.ok(s.includes('const EXEC = {'), 'office_thread.js: anchor missing')
    return Buffer.from(s.replace('const EXEC = {', 'const EXEC = {\n' + DEBUG), 'utf8')
  }
  if (/^\/assets\/editor-.*\.js$/.test(urlPath)) return Buffer.from(content.toString('utf8').replace(/(["'])get_hyperlink_at_cursor\1/, '$&,"debug_cell_margins","debug_move_table","debug_center_table"'), 'utf8')
  return content
}

preflight()
if (keep) fs.mkdirSync(keep, { recursive: true })
const server = await startServer({ patchServed }), browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  let receive, written
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await page.evaluate(async (a, q, b64) => {
      if (b64) q.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, q) }
      for (const k of ['bytes', 'baselineBytes']) if (result[k]) result[k] = btoa(Array.from(new Uint8Array(result[k]), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    if (answer.bytes) answer.bytes = written = new Uint8Array(Buffer.from(answer.bytes, 'base64'))
    if (answer.baselineBytes) answer.baselineBytes = new Uint8Array(Buffer.from(answer.baselineBytes, 'base64'))
    return answer
  }
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params }) => { inPage(action, params).then(result => receive({ __lo, type: 'result', reqId, result })) },
  })
  const run = async (action, params) => {
    const result = await relay.executeCommand(action, params)
    assert.equal(result.success, true, action + ': ' + JSON.stringify(result).slice(0, 300))
    return result
  }
  // As the workbench opens a file: with the export of the untouched document, which the indents are learned from.
  const open = async bytes => assert.ok((await run('load_document', { name: 'a.docx', bytes, baseline: true })).baselineBytes, 'no baseline')
  /** Opens, changes and saves three times, opens the last one and saves it again: every time the tables have to be the same. */
  const check = async (name, source, expected, change = async () => {}, read = tables) => {
    try {
      await open(source)
      await change()
      await run('insert_at_cursor', { text: TYPED })
      let bytes, first
      for (const time of ['first', 'second', 'third', 'opened again']) {
        if (time === 'opened again') await open(bytes)
        bytes = (await run('export_document', { name: 'a.docx' })).bytes
        const found = await read(bytes)
        if (keep) fs.writeFileSync(path.join(keep, `${name}-${time}.docx`), bytes)
        // Opened again, the engine adds the border of a table it made itself to the margin (0 -> 15). Not ours: the file has margins there.
        const same = list => time === 'opened again' ? list.filter(one => !one.words.includes('新表')) : list
        if (!first) { first = found; expected(found, await read(written)) } else assert.deepEqual(same(found), same(first), time)
      }
      console.log('PASS', name, JSON.stringify(first.map(one => [one.margins, one.indent])))
    } catch (error) { failed++; console.log('FAIL', name, '\n' + error.message.slice(0, 1500)) }
  }
  const of = found => found.map(one => one.margins)

  for (const mode of [12, 15]) {
    await check(`none in the file, mode ${mode}`, await contract(table(PRICES) + table(PARTIES, '<w:tblInd w:w="300" w:type="dxa"/>'), { mode }), (found, raw) => {
      assert.deepEqual(of(raw), [[108, 108], [108, 108]], 'the engine still writes its own; if not, docxCellMargins.js can go')
      assert.deepEqual(of(found), [null, null])
      assert.deepEqual(found.map(one => one.indent), [0, 300])
    })
  }
  // An indent that is not in twips, which Writer reads as none: as it is, and after the table was moved by an inch.
  for (const own of ['w:w="0" w:type="nil"', 'w:w="0" w:type="auto"', 'w:w="300"', 'w:w="500" w:type="pct"']) for (const mode of [12, 15]) {
    const source = await contract(table(PRICES, `<w:tblInd ${own}/>`), { mode }), was = Number(own.match(/\d+/)[0])
    await check(`indent ${own}, mode ${mode}`.replace(/"/g, ''), source, found => {
      assert.deepEqual(of(found), [null])
      assert.equal(found[0].indent, was)
    })
    await check(`indent ${own}, moved, mode ${mode}`.replace(/"/g, ''), source, found => {
      assert.deepEqual(of(found), [null])
      assert.ok(Math.abs(found[0].indent - 1440) <= 12, JSON.stringify(found))
    }, () => inPage('debug_move_table', { by: 2540 }).then(answer => assert.equal(answer.success, true, JSON.stringify(answer))))
  }
  // The indent of tables with margins, with and without words that end in blanks (an older mode would lose these).
  const border = `<w:tblBorders>${['top', 'left', 'bottom', 'right'].map(side => `<w:${side} w:val="single" w:sz="4" w:space="0" w:color="000000"/>`).join('')}</w:tblBorders>`
  const edge = (w, jc = '') => `${jc && `<w:jc w:val="${jc}"/>`}<w:tblInd w:w="${w}" w:type="dxa"/>${border}${margins([['left', 108], ['right', 108]])}`
  for (const mode of [0, 11, 12, 14, 15]) for (const [kind, rows] of [['words', PARTIES], ['blanks', [['签字：    ', '日期'], ['', '']]]]) {
    const body = table(rows, edge(0)) + table(PRICES, edge(-159)) + table([['居中', '表']], edge(200, 'center'))
    let source = await contract(body, { mode })
    if (!mode) source = await withoutMode(source)
    const name = `indent with margins, ${kind}, mode ${mode}`, act = (action, params = {}) => () => inPage(action, params).then(answer => assert.equal(answer.success, true, JSON.stringify(answer)))
    await check(name, source, found => {
      assert.deepEqual(found.map(one => one.indent), [0, -159, 200])
      assert.equal(found[0].words, rows.flat().join(''))
    })
    await check(name + ', moved', source, found => {
      // Without a mode Writer shows the edge of the table at the indent and Word the words, 113 further right: the save has to say so.
      assert.ok(Math.abs(found[0].indent - (mode ? 1440 : 1553)) <= 2, JSON.stringify(found))
      assert.deepEqual(found.slice(1).map(one => one.indent), [-159, 200])
    }, act('debug_move_table', { by: 2540 }))
    await check(name + ', centred', source, (found, raw) => {
      assert.deepEqual(found[0], raw[0])
      assert.equal(found[0].side, 'center')
      assert.deepEqual(found.slice(1).map(one => one.indent), [-159, 200])
    }, act('debug_center_table'))
  }
  // The same words in the three headers. Which is which is not known after a save: where the indents differ, what Writer wrote stays.
  for (const mode of [0, 15]) for (const [indents, jc] of [[[0, -159, 600], ''], [[0, -159, 600], 'center'], [[300, 300, 300], '']]) {
    const refs = KINDS.map((kind, i) => `<w:headerReference w:type="${kind}" r:id="header${i + 1}"/>`).join('')
    const headers = Object.fromEntries(indents.map((w, i) => ['header' + (i + 1), table([['页眉', '同字']], edge(w, jc))]))
    let source = await docx(p('价款与支付') + `<w:sectPr>${refs}<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1800" w:bottom="1440" w:left="1800" w:header="851" w:footer="992" w:gutter="0"/><w:titlePg/></w:sectPr>`, { headers, evenAndOdd: true, mode: mode || 15 })
    if (!mode) source = await withoutMode(source)
    await check(`headers, ${indents}${jc && ' ' + jc}, mode ${mode}`, source, (found, raw) => {
      assert.equal(found.length, 3)
      const same = new Set(indents).size === 1
      assert.deepEqual(found.map(one => one.indent), same ? indents : raw.map(one => one.indent))
      if (mode && !jc) assert.deepEqual(found.map(one => one.indent), indents)
    }, undefined, inHeaders)
  }
  const style = own => `<w:style w:type="table" w:styleId="Prices"><w:name w:val="Prices"/>${own && `<w:tblPr>${own}</w:tblPr>`}</w:style>`
  await check('a style without them', await contract(table(PRICES, '<w:tblStyle w:val="Prices"/>'), { styles: style('') }), found => assert.deepEqual(of(found), [null]))
  await check('a style that has them', await contract(table(PRICES, '<w:tblStyle w:val="Prices"/>'), { styles: style(margins([['left', 108], ['right', 108]])) }), (found, raw) => assert.deepEqual(found, raw))
  for (const sides of [[['left', 108], ['right', 108]], [['left', 108]], [['right', 200]], [['left', 0], ['right', 0]]]) {
    await check('in the file, ' + sides.join(' '), await contract(withMargins(PRICES, sides)), (found, raw) => assert.deepEqual(found, raw))
  }
  await check('chosen by the user', await contract(table(PRICES)), (found, raw) => {
    assert.deepEqual(found, raw)
    assert.ok(found[0].margins.every(w => Math.abs(w - 284) <= 2), JSON.stringify(found))
  }, () => inPage('debug_cell_margins', { to: 500 }).then(answer => assert.equal(answer.success, true, JSON.stringify(answer))))
  await check('a new table', await contract(table(PRICES)), (found, raw) => {
    assert.equal(found.length, 2)
    const at = found.findIndex(one => one.words.includes('新表'))
    assert.deepEqual(found[at], raw[at])
    assert.ok(found[at].margins)
    assert.equal(found[1 - at].margins, null)
  }, () => run('insert_table', { rows: [['新表', '数量'], ['设备', '3']] }))
} finally { await browser.close(); server.close() }
if (failed) { console.error(failed + ' failed'); process.exit(1) }
console.log('all passed')
