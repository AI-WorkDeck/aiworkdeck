// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A table nobody touched keeps its left indent, however often it is saved (dev-board#3197). `engine` below does to it
// what Writer does on reading and writing; tests/lowa-e2e/docx-cell-margins.mjs runs the engine itself.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { withEngineShape } from '../../src/utils/docxEngineShape.js'
import { endsInBlank, indentsOf, keepIndents, learnIndents, outdent } from '../../src/utils/docxTableIndent.js'
import { docx as written } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const p = (text = '') => `<w:p>${text && `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`}</w:p>`
const ind = (w, type = 'dxa') => `<w:tblInd w:w="${w}" w:type="${type}"/>`
const jc = side => `<w:jc w:val="${side}"/>`
const margin = (left = 108) => `<w:tblCellMar><w:left w:w="${left}" w:type="dxa"/><w:right w:w="${left}" w:type="dxa"/></w:tblCellMar>`
const lines = sz => `<w:tblBorders><w:left w:val="single" w:sz="${sz}"/></w:tblBorders>`
const table = (properties = '', text = '甲方', inner = '') => `<w:tbl><w:tblPr>${properties}</w:tblPr><w:tr><w:tc>${inner}${p(text)}</w:tc><w:tc>${p('乙方')}</w:tc></w:tr></w:tbl>`
const part = async (bytes, name = 'document') => (await JSZip.loadAsync(bytes)).file(`word/${name}.xml`).async('string')
const edit = async (bytes, change, name = 'document') => {
  const zip = await JSZip.loadAsync(bytes)
  zip.file(`word/${name}.xml`, change(await zip.file(`word/${name}.xml`).async('string')))
  return zip.generateAsync({ type: 'uint8array' })
}
const docx = async (body, { mode = 0 } = {}) => mode ? written(body, { mode }) : edit(await written(body), xml => xml.replace(/<w:compatSetting [^>]*compatibilityMode[^>]*>/, ''), 'settings')
const indents = xml => [...xml.matchAll(/<w:tblPr>(.*?)<\/w:tblPr>/g)].map(([, one]) => one.match(/<w:tblInd[^>]*>/)?.[0] || '')

/** An opened and saved file as Writer makes it: read by the mode the file says, written by 12 if it says none. */
async function engine(bytes) {
  const mode = Number((await part(bytes, 'settings')).match(/compatibilityMode"[^>]*w:val="(\d+)/)?.[1] || 0)
  let depth = 0
  const out = mode ? bytes : await edit(bytes, xml => xml.replace('</w:compat>', '<w:compatSetting w:name="compatibilityMode" w:uri="http://schemas.microsoft.com/office/word" w:val="12"/></w:compat>'), 'settings')
  return edit(out, xml => xml.replace(/<w:tbl>|<\/w:tbl>|<w:tblPr>(.*?)<\/w:tblPr>/g, (tag, props) => {
    if (props === undefined) { depth += tag === '<w:tbl>' ? 1 : -1; return tag }
    const own = props.match(/<w:tblInd w:w="(-?\d+)" w:type="dxa"/), side = props.match(/<w:jc w:val="(\w+)/)?.[1] || 'start'
    const half = Number(props.match(/w:sz="(\d+)/)?.[1] || 0) * 1.25, dist = Math.max(half, Number(props.match(/<w:left w:w="(\d+)/)?.[1] ?? 108))
    const at = (own ? Number(own[1]) : 0) + (mode && mode <= 14 && depth === 1 ? -dist : half)
    const w = /center|right|end/.test(side) ? 0 : Math.round(at + (mode <= 14 && depth === 1 ? dist : -half))
    return `<w:tblPr>${jc(side)}<w:tblInd w:w="${w}" w:type="dxa"/>${props.replace(/<w:tblInd[^>]*>|<w:jc[^>]*>/g, '')}</w:tblPr>`
  }))
}
/** Opens the file and saves it once; `user` edits it in between, `baseline: false` is an engine that gave none. */
async function saved(file, { user = x => x, baseline = true } = {}) {
  let held
  const relay = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (action === 'load_document') { held = params.bytes; return { success: true, ...(baseline && { baselineBytes: await engine(held) }) } }
    return { success: true, bytes: await edit(await engine(held), user) }
  } })
  const opened = await relay.executeCommand('load_document', { bytes: file })
  assert.equal(opened.baselineError, undefined)
  const { success, bytes } = await relay.executeCommand('export_document', {})
  assert.equal(success, true)
  return { bytes, baseline: opened.baselineBytes, held }
}
/** Each indent as a number: what is not in twips, or not there, is none. */
const where = xml => indents(xml).map(tag => Number(tag.match(/w:w="(-?\d+)" w:type="dxa"/)?.[1] || 0))
async function stays(body, options) {
  let file = await docx(body, options)
  const was = where(await part(file))
  for (let i = 1; i <= 3; i++) {
    const { bytes, baseline } = await saved(file)
    assert.deepEqual(where(await part(bytes)), was, `save ${i} in ${JSON.stringify(options)}`)
    assert.deepEqual(where(await part(baseline)), was, 'the baseline says the same as the save')
    file = bytes
  }
}
const MODES = [0, 11, 12, 14, 15], BLANK = '签字    '

test('saved three times, every indent is the one of the file', async () => {
  for (const mode of MODES) for (const text of ['甲方', BLANK]) {
    for (const own of ['', ind(0), ind(-159), ind(108), ind(300)]) for (const look of ['', lines(4) + margin(), lines(48) + margin(20), lines(4) + margin(0)]) await stays(table(own + look, text) + p(), { mode })
  }
})
test('also centred, at the right, floating, and in another table', async () => {
  const floating = '<w:tblpPr w:leftFromText="180" w:rightFromText="180" w:vertAnchor="text" w:tblpX="100" w:tblpY="1"/>'
  for (const mode of MODES) for (const text of ['甲方', BLANK]) {
    for (const own of [ind(200) + jc('center'), ind(200) + jc('right'), jc('center'), floating + ind(55) + margin()]) await stays(table(own, text) + p(), { mode })
    await stays(table(ind(70) + margin(), text, table(ind(40) + margin(), '内')) + p(), { mode })
  }
})
test('one that is not in twips is none, and stays none', async () => {
  for (const mode of MODES) for (const own of [ind(0, 'auto'), ind(300, 'nil'), '<w:tblInd w:w="250"/>']) await stays(table(own + margin(), BLANK) + p(), { mode })
})
test('a table that was moved or aligned since keeps what it was given', async () => {
  for (const mode of [0, 12]) for (const text of ['甲方', BLANK]) {
    const file = await docx(table(ind(0) + margin(), text) + table(ind(50) + margin(), '另一张') + p(), { mode })
    const moved = xml => xml.replace(/<w:tblInd[^>]*>/, ind(720)), aligned = xml => xml.replace(/<w:jc[^>]*>/, jc('center'))
    assert.deepEqual(indents(await part((await saved(file, { user: moved })).bytes)), [ind(720), ind(50)])
    assert.match(await part((await saved(file, { user: aligned })).bytes), /<w:jc w:val="center"\/>/)
  }
})
test('the file is known again with its words edited, a table copied or one removed', async () => {
  const file = await docx(table(ind(200) + jc('center')) + table(ind(7) + margin(), '丙') + p())
  const through = async user => indents(await part((await saved(file, { user })).bytes))
  assert.deepEqual(await through(x => x.replace('甲方', '新甲方')), [ind(200), ind(7)])
  assert.deepEqual(await through(x => x.replace(/<w:tbl>.*?<\/w:tbl>/, one => one + one)), [ind(200), ind(200), ind(7)])
  assert.deepEqual(await through(x => x.replace(/<w:tbl>.*?<\/w:tbl>/, '')), [ind(7)])
})
test('the headers and footers are saved in another order and under other names: no table gets the indent of another', () => {
  const parts = (...all) => new Map(all.map((xml, i) => [`word/header${i + 1}.xml`, xml]))
  const through = (was, learned, now = learned) => {
    const held = indentsOf(parts(...was), '')
    learnIndents(held, parts(...learned))
    const saved = parts(...now)
    return [...new Map([...saved, ...keepIndents(held, saved)]).values()].map(xml => where(xml).join())
  }
  const at = (w, text = '同', side = 'left') => table(ind(w) + jc(side), text)
  assert.deepEqual(through([at(0), at(600)], [at(600), at(0)]), ['600', '0'], 'default and even, the same words')
  assert.deepEqual(through([at(0), at(600), at(90)], [at(90), at(0), at(600)]), ['90', '0', '600'], 'and the first page')
  assert.deepEqual(through([at(0), at(600)], [at(600), at(0)], [at(600, '改'), at(0)]), ['600', '0'], 'the words of one edited')
  // Still put back: what is known by its words, what is the same everywhere, and the order within one part.
  assert.deepEqual(through([at(5, '甲', 'center'), at(6, '丙', 'center')], [at(0, '丙', 'center'), at(0, '甲', 'center')]), ['6', '5'])
  assert.deepEqual(through([at(5, '同', 'center'), at(5, '同', 'center')], [at(0, '同', 'center'), at(0, '同', 'center')]), ['5', '5'])
  assert.deepEqual(through([at(5), at(5), at(5)], [at(118), at(5), at(113)]), ['5', '5', '5'], 'whatever Writer made of each')
  assert.deepEqual(through([at(5), at(5)], [at(118), at(113)], [at(118), at(720)]), ['5', '720'], 'one of them moved')
  assert.deepEqual(through([at(5, '第1页'), at(5, '第2页')], [at(118, '第3页'), at(113, '第4页')]), ['5', '5'], 'a page number in them')
  assert.deepEqual(through([at(1, '别'), at(5, '同', 'center') + at(6, '同', 'center')], [at(0, '同', 'center') + at(0, '同', 'center'), at(1, '别')]), ['5,6', '1'])
  assert.deepEqual(through([at(1, '别'), at(5, '同', 'center')], [at(0, '同', 'center'), at(1, '别')], [at(0, '改过', 'center'), at(1, '别')]), ['5', '1'])
})
test('the mode goes only where words would be lost by it, and never out of the save', async () => {
  for (const [text, kept] of [['甲方', true], [BLANK, false]]) {
    const { held, bytes } = await saved(await docx(table(margin(), text) + p(), { mode: 12 }))
    assert.equal(/compatibilityMode/.test(await part(held, 'settings')), kept)
    assert.match(await part(bytes, 'settings'), /compatibilityMode"[^>]*w:val="12"/)
    assert.ok((await part(bytes)).includes(`>${text}<`))
  }
})
test('without a baseline a file with an older mode still does not move', async () => {
  for (const text of ['甲方', BLANK]) {
    const { bytes } = await saved(await docx(table(ind(30) + lines(4) + margin(), text) + p(), { mode: 14 }), { baseline: false })
    assert.deepEqual(indents(await part(bytes)), [ind(30)])
  }
})
test('which paragraphs end in a blank', () => {
  const run = inner => `<w:r>${inner}</w:r>`, one = inner => `<w:tbl><w:tr><w:tc><w:p>${inner}</w:p></w:tc></w:tr></w:tbl>`, say = (text, tag = 't') => run(`<w:${tag} xml:space="preserve">${text}</w:${tag}>`)
  for (const inner of [say('甲 '), say('甲\u00a0'), say('甲&#160;'), say('甲&#xA0;'), say('甲') + run('<w:tab/>'), say('甲 ') + '<w:bookmarkEnd w:id="1"/>', say('甲 ', 'delText'), say('　'), say('甲&#12288;'), say('甲&#x3000;'), say('甲&#8195;')]) assert.equal(endsInBlank(one(inner)), true, inner)
  for (const inner of [say('甲 乙'), say('甲&#20057;'), say('甲&#x4e59;'), say(' ') + say('乙'), run('<w:tab/>') + say('乙'), '<w:pPr><w:tabs><w:tab w:val="left" w:pos="420"/></w:tabs></w:pPr>' + say('甲'), '']) assert.equal(endsInBlank(one(inner)), false, inner)
  assert.equal(endsInBlank('<w:p><w:r><w:t>甲 </w:t></w:r></w:p>' + one(say('乙'))), false, 'outside a table')
  const box = `<w:r><w:txbxContent><w:p>${say('框')}</w:p></w:txbxContent></w:r>`
  assert.equal(endsInBlank(one(say('甲 ') + box)), true, 'a box does not hide what its paragraph ends with')
  assert.equal(endsInBlank(one('').replace('<w:p></w:p>', '<w:p w14:paraId="1"/>')), false)
})
test('what Writer adds is found in the cell, the row, the table and its styles', () => {
  const styles = '<w:styles><w:style w:type="table" w:default="1" w:styleId="N"><w:tblPr>' + margin(100) + '</w:tblPr></w:style>'
    + '<w:style w:type="table" w:styleId="A"><w:basedOn w:val="N"/><w:tblPr>' + ind(500) + lines(8) + '</w:tblPr><w:tblStylePr w:type="firstRow"><w:tcPr><w:tcBorders><w:left w:val="single" w:sz="80"/></w:tcBorders></w:tcPr></w:tblStylePr></w:style></w:styles>'
  const at = (xml, text = styles) => Number(outdent(xml, text).match(/<w:tblInd w:w="(-?\d+)"/)?.[1])
  const first = '<w:tcPr><w:tcMar><w:left w:w="10" w:type="dxa"/></w:tcMar><w:tcBorders><w:left w:val="nil"/></w:tcBorders></w:tcPr>'
  assert.equal(at(table()), -100)
  assert.equal(at(table('<w:tblStyle w:val="A"/>')), 500 - 100 - 10)
  assert.equal(at(table('<w:tblStyle w:val="A"/>', '甲', first)), 490)
  assert.equal(at(table(ind(0) + margin(30)).replace('<w:tr>', `<w:tr><w:tblPrEx>${margin(40)}</w:tblPrEx>`)), -40)
  const bare = table(ind(0))
  assert.equal(outdent(bare, '<w:styles/>'), bare, 'left to docxCellMargins.js')
})
test('a large file with many tables holds up no save', async () => {
  const many = Array.from({ length: 3000 }, (_, i) => table(ind(i % 90) + margin(), i % 3 ? '同' : '第' + i + ' ')).join('') + p()
  const start = Date.now(), { bytes } = await saved(await docx(many, { mode: 12 }))
  assert.ok(Date.now() - start < 8000, `${Date.now() - start} ms`)
  assert.deepEqual(indents(await part(bytes)), indents(many))
})
test('a table with merged cells is known, and one in thousands of others takes no time', () => {
  const indents = indentsOf(new Map([['word/document.xml', table(margin(), '甲', '').replace('<w:tc><w:p><w:r><w:t xml:space="preserve">乙方', '<w:tc><w:tcPr><w:hMerge/></w:tcPr><w:p/></w:tc>$&')]]), '')
  const out = new Map([['word/document.xml', table(ind(113) + margin(), '甲')]])
  learnIndents(indents, out)
  assert.equal(keepIndents(indents, out).get('word/document.xml'), table(margin(), '甲'))
  let deep = ''
  for (let i = 0; i < 5000; i++) deep += '<w:tbl><w:tblPr/><w:tr><w:tc>' + p('第' + i)
  const start = Date.now()
  indentsOf(new Map([['word/document.xml', deep + '</w:tc></w:tr></w:tbl>'.repeat(5000)]]), '')
  assert.ok(Date.now() - start < 1500, `${Date.now() - start} ms`)
})
