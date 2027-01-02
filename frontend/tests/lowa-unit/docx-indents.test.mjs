// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { shapeForEngine, restoreFromEngine } from '../../src/utils/docxEngineShape.js'

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"'
const REL = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const text = x => `<w:r><w:t>${x}</w:t></w:r>`
const P = (words, ind = '', style = 'A1', more = '') => `<w:p><w:pPr><w:pStyle w:val="${style}"/>${more}${ind && `<w:ind ${ind}/>`}<w:jc w:val="both"/></w:pPr>${words && text(words)}</w:p>`
const style = (name, ind) => `<w:style w:type="paragraph" w:styleId="${name}"><w:name w:val="${name}"/><w:basedOn w:val="a"/><w:pPr><w:ind ${ind}/></w:pPr><w:rPr><w:b/></w:rPr></w:style>`
const STYLES = style('A1', 'w:left="1680" w:firstLine="480"') + style('A2', 'w:leftChars="0" w:right="99"')
async function docx(body, { styles = STYLES, header } = {}) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types/>')
  zip.file('word/document.xml', `<w:document ${NS}><w:body>${body}<w:sectPr>${header ? '<w:headerReference w:type="default" r:id="rId1"/>' : ''}</w:sectPr></w:body></w:document>`)
  zip.file('word/styles.xml', `<w:styles ${NS}>${styles}</w:styles>`)
  zip.file('word/_rels/document.xml.rels', `<Relationships>${header ? `<Relationship Id="rId1" Type="${REL}/header" Target="header1.xml"/>` : ''}</Relationships>`)
  if (header) zip.file('word/header1.xml', `<w:hdr ${NS}>${header}</w:hdr>`)
  return zip.generateAsync({ type: 'uint8array' })
}
const read = async (bytes, name = 'document') => (await JSZip.loadAsync(bytes)).file(`word/${name}.xml`).async('string')
// What the engine writes: no indent in characters, and no empty element.
const asEngineSaves = xml => xml.replace(/\sw:\w+Chars="\d+"/g, '').replace(/<w:ind\s*\/>/g, '')
async function engineSaves(bytes, edit = x => x) {
  const zip = await JSZip.loadAsync(bytes)
  for (const name of Object.keys(zip.files)) if (/^word\/\w+\.xml$/.test(name)) zip.file(name, edit(asEngineSaves(await zip.file(name).async('string')), name))
  return zip.generateAsync({ type: 'uint8array' })
}
/** Opens `source`, takes the engine's own export as the baseline, edits, saves. */
async function edited(source, edit, baseline = true) {
  const { bytes, state } = await shapeForEngine(source)
  if (baseline) await restoreFromEngine(await engineSaves(bytes), state, [], new Set(), undefined, true)
  return restoreFromEngine(await engineSaves(bytes, edit), state)
}
const inds = xml => [...xml.matchAll(/<w:p>.*?<\/w:p>/g)].map(([p]) => [[...p.matchAll(/<w:t(?:\s[^>]*)?>([^<]*)/g)].map(m => m[1]).join(''), p.match(/<w:ind [^>]*>/)?.[0].slice(7, -2) || ''])
const ZERO = 'w:leftChars="0"', FIRST = 'w:firstLineChars="0"'

test('indents switched off in characters come back, three times, in the text, a header and the styles', async () => {
  const body = P('一') + P('二', ZERO) + P('三', FIRST) + P('四', 'w:leftChars="0" w:left="0" w:firstLineChars="0" w:firstLine="0"') + P('五', 'w:right="1134" w:hangingChars="100" w:leftChars="0"') + P('', ZERO) + P('六', 'w:rightChars="0"', 'A2', '<w:numPr><w:ilvl w:val="0"/><w:numId w:val="3"/></w:numPr>')
  const source = await docx(body, { header: P('页眉', ZERO) })
  for (const baseline of [true, false]) {
    let bytes = source
    for (let i = 0; i < 3; i++) bytes = await edited(bytes, undefined, baseline)
    const zeros = xml => inds(xml).map(([words, ind]) => [words, words === '四' ? '' : (ind.match(/w:\w+Chars="0"/g) || []).join()])
    assert.deepEqual(zeros(await read(bytes)), zeros(await read(source)))
    assert.equal(inds(await read(bytes, 'header1'))[0][1], ZERO)
    assert.match(await read(bytes, 'styles'), /w:leftChars="0"[^>]*w:right="99"/)
    for (const name of ['document', 'header1']) assert.ok(!/bookmark/.test(await read(bytes, name)))
    if (baseline) assert.equal(inds(await read(bytes))[4][1], 'w:right="1134" w:hangingChars="100" w:leftChars="0"')
  }
})
test('a file without them passes as the same object', async () => {
  const source = await docx(P('一') + P('二', 'w:left="0"'), { styles: style('A1', 'w:leftChars="200" w:left="480"') }), { bytes, state } = await shapeForEngine(source)
  assert.equal(bytes, source)
  assert.ok(!state || state.charIndents.every(one => !one.kept.size && !one.styles.size))
})
test('an indent, style or list the user has changed is the one saved', async () => {
  const source = await docx(P('一') + P('二', ZERO))
  const change = (from, to) => edited(source, (xml, name) => name.endsWith('document.xml') ? xml.replace(/(?<=<w:t>一.*<w:pStyle )w:val="A1"\/>/, `${from}/>${to}`) : xml)
  for (const to of ['<w:ind w:left="720"/>', '<w:ind w:left="0" w:firstLine="0"/>']) assert.equal(inds(await read(await change('w:val="A1"', to)))[1][1], to.slice(7, -2))
  assert.equal(inds(await read(await change('w:val="A9"', '')))[1][1], '')
  assert.equal(inds(await read(await change('w:val="A1"', '<w:numPr><w:ilvl w:val="0"/><w:numId w:val="1"/></w:numPr>')))[1][1], '')
  const styled = await edited(source, xml => xml.replace('w:right="99"', 'w:right="11"'))
  assert.ok(!(await read(styled, 'styles')).includes('leftChars'))
})
test('words before it, a new line inside it and a copy keep the indent; a deleted one leaves nothing on others', async () => {
  const source = await docx(P('一') + P('二二', ZERO) + P('三'))
  const doc = change => edited(source, (xml, name) => name.endsWith('document.xml') ? change(xml) : xml).then(read).then(inds)
  const second = /<w:p>(?:(?!<\/w:p>).)*二二.*?<\/w:p>/
  assert.deepEqual((await doc(xml => xml.replace(/(<\/w:pPr>)(<w:bookmarkStart[^>]*>)(?=<w:r><w:t>二二)/, `$1${text('前')}$2`)))[1], ['前二二', ZERO])
  assert.deepEqual((await doc(xml => xml.replace('二二</w:t></w:r>', `二</w:t></w:r></w:p>${P('二').slice(0, -6)}`))).slice(1, 3), [['二', ZERO], ['二', ZERO]])
  assert.deepEqual((await doc(xml => xml.replace(second, all => all + all.replace(/_is"/, '_is1"').replaceAll('w:id="', 'w:id="7')))).slice(1, 3), [['二二', ZERO], ['二二', ZERO]])
  assert.deepEqual(await doc(xml => xml.replace(second, '')), [['一', ''], ['三', '']])
  // Joined to the end of the one before: that one's format holds.
  assert.deepEqual((await doc(xml => xml.replace(/<\/w:p><w:p><w:pPr>(?:(?!<\/w:pPr>).)*<\/w:pPr>(?=(?:<w:bookmark[^>]*>)*<w:r><w:t>二二)/, '')))[0], ['一二二', ''])
  // An empty line before it deleted.
  const empty = await docx(P('一') + P('') + P('二二', ZERO))
  const joined = inds(await read(await edited(empty, (xml, name) => name.endsWith('document.xml') ? xml.replace(/(<w:p><w:pPr>(?:(?!<\/w:pPr>).)*<\/w:pPr>)((?:<w:bookmark[^>]*>)+)<\/w:p>(<w:p>.*?<\/w:pPr>)/, '$3$2') : xml)))
  assert.deepEqual(joined.at(-1), ['二二', ZERO])
})
test('a paragraph broken in two by the engine, which then leaves out an indent equal to that of the style', async () => {
  const same = '<w:ind w:firstLine="480" w:start="1680"/>', engine = xml => xml.replace(/(<w:pStyle w:val="A1"\/>)(?!<w:ind)/g, '$1' + same)
  const { bytes, state } = await shapeForEngine(await docx(P('一') + P('二二', ZERO) + P('三')))
  const export_ = change => engineSaves(bytes, (xml, name) => name.endsWith('document.xml') ? change(engine(xml)) : xml)
  await restoreFromEngine(await export_(x => x), state, [], new Set(), undefined, true)
  const saved = async change => inds(await read(await restoreFromEngine(await export_(change), state)))
  const second = /<w:p>(?:(?!<\/w:p>).)*二二.*?<\/w:p>/, bare = p => p.replace(same, '').replace('二二', '二')
  const broken = xml => xml.replace(second, p => bare(p).replace(/<w:bookmarkEnd[^>]*>/g, '') + bare(p).replaceAll('w:id="', 'w:id="7'))
  assert.deepEqual((await saved(broken)).slice(1, 3), [['二', ZERO], ['二', ZERO]])
  // The same in one paragraph alone: the user has cleared its format.
  assert.deepEqual((await saved(xml => xml.replace(second, bare)))[1], ['二', ''])
  // One half given another indent, or another style.
  assert.deepEqual((await saved(xml => broken(xml).replace(/(?<=二<.*<w:pStyle w:val="A1"\/>)(?=.*二<)/, '<w:ind w:start="99"/>'))).slice(1, 3), [['二', ZERO], ['二', 'w:start="99"']])
})
test('a paragraph a field runs through gets no bookmark, so that the field can still travel whole', async () => {
  const mark = kind => `<w:r><w:fldChar w:fldCharType="${kind}"/></w:r>`
  const source = await docx(P('一', ZERO).replace('</w:p>', mark('begin') + '</w:p>') + P('二', ZERO).replace('</w:p>', mark('end') + '</w:p>'))
  assert.ok(!(await read((await shapeForEngine(source)).bytes)).includes('_awdind_'))
})
test('a file with line breaks between its elements, and a paragraph that holds a text box', async () => {
  const box = `<w:r><w:pict><v:textbox xmlns:v="urn:schemas-microsoft-com:vml"><w:txbxContent>${P('框')}${P('里', FIRST)}</w:txbxContent></v:textbox></w:pict></w:r>`
  const body = `<w:p><w:pPr><w:pStyle w:val="A1"/><w:ind w:right="1134"  w:hangingChars="100" w:leftChars="0" /></w:pPr>${box}</w:p>${P('后')}`.replace(/></g, '>\n  <')
  const saved = await read(await edited(await docx(body)))
  assert.match(saved, /<w:pStyle w:val="A1"\/>\s*<w:ind w:right="1134"  w:hangingChars="100" w:leftChars="0" \/>/)
  assert.deepEqual([...saved.matchAll(/w:\w+Chars="0"/g)].map(m => m[0]), [ZERO, FIRST])
  assert.ok(!/bookmark/.test(saved))
})
test('pasted to the end of another paragraph, or joined to an empty one that got words, it gives its indent to neither', async () => {
  const doc = (source, change) => edited(source, (xml, name) => name.endsWith('document.xml') ? change(xml) : xml).then(read).then(inds)
  const marked = /(<w:bookmarkStart[^>]*>)(<w:r><w:t>二二<\/w:t><\/w:r>)(<w:bookmarkEnd[^>]*>)/
  const pasted = await doc(await docx(P('一') + P('隔开') + P('二二', ZERO)), xml => {
    const copy = xml.match(marked)[0].replace('_is"', '_is1"').replaceAll('w:id="', 'w:id="7')
    return xml.replace('一</w:t></w:r>', all => all + copy)
  })
  assert.deepEqual(pasted, [['一二二', ''], ['隔开', ''], ['二二', ZERO]])
  for (const empty of ['<w:p/>', '<w:p w:rsidR="00112233"/>']) {
    const source = await docx(P('一') + empty + P('二二', ZERO))
    assert.deepEqual((await doc(source, xml => xml)).at(-1), ['二二', ZERO])
    const joined = await doc(source, xml => xml.replace(/<w:p(?: w:rsidR="\w+")?>((?:<w:bookmark[^>]*>)+)<\/w:p><w:p>(<w:pPr>.*?<\/w:pPr>)/, (all, own, properties) => `<w:p>${properties}${text('新前文')}${own}`))
    assert.deepEqual(joined, [['一', ''], ['新前文二二', '']])
  }
})
test('a style without a name gives its indent to no other', async () => {
  const bare = (id, ind) => `<w:style w:type="paragraph" w:styleId="${id}"><w:pPr>${ind}<w:jc w:val="left"/></w:pPr></w:style>`
  const styles = bare('S1', `<w:ind ${ZERO}/>`) + bare('S2', '') + style('A2', ZERO)
  const saved = await read(await edited(await docx(P('一'), { styles }), undefined), 'styles')
  assert.equal(saved.match(/leftChars/g).length, 1)
  assert.match(saved, /w:styleId="A2".*leftChars/)
})
test('the end of a field that never began does not switch the indents off', async () => {
  const end = '<w:r><w:fldChar w:fldCharType="end"/></w:r>'
  assert.deepEqual(inds(await read(await edited(await docx(P('一').replace('</w:p>', end + '</w:p>') + P('二', ZERO)), undefined)))[1], ['二', ZERO])
})
