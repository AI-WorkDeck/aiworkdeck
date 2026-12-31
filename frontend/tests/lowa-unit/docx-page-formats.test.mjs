// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Page number formats Writer does not have are put back on save (dev-board#3158). The saved side of each case is
// written the way the engine writes it; tests/lowa-e2e/docx-field-text.mjs runs the engine itself.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { guardDocxExport, mergeBaselines, readDocxBaseline } from '../../src/utils/docxSaveGuard.js'
import { pageWatch } from '../../src/utils/docxPageFormats.js'

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"'
const run = x => `<w:r>${x}</w:r>`
const mark = kind => run(`<w:fldChar w:fldCharType="${kind}"/>`)
const field = code => mark('begin') + run(`<w:instrText xml:space="preserve"> ${code} </w:instrText>`) + mark('separate') + run('<w:t>1</w:t>') + mark('end')
const number = attributes => attributes == null ? '' : `<w:pgNumType${attributes && ' ' + attributes}/>`
// A section: [its w:pgNumType attributes, { 'footer default': part name, … }]
const section = ([attributes, refs = {}], before = '') => `<w:sectPr>${Object.entries(refs).map(([kind, name]) => `<w:${kind.split(' ')[0]}Reference w:type="${kind.split(' ')[1]}" r:id="${name}"/>`).join('')}${number(attributes)}${before}</w:sectPr>`
async function docx(sections, parts = {}, body = '') {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  zip.file('word/_rels/document.xml.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${Object.keys(parts).map(name => `<Relationship Id="${name}" Type="t" Target="${name}.xml"/>`).join('')}</Relationships>`)
  for (const [name, codes] of Object.entries(parts)) zip.file(`word/${name}.xml`, `<w:ftr ${NS}><w:p>${codes.map(field).join('')}</w:p></w:ftr>`)
  const all = sections.map(one => typeof one === 'string' ? one : section(one))
  zip.file('word/document.xml', `<w:document ${NS}><w:body>${body}${all.map((x, i) => i < all.length - 1 ? `<w:p><w:pPr>${x}</w:pPr></w:p>` : x).join('')}</w:body></w:document>`)
  return zip.generateAsync({ type: 'uint8array' })
}
async function save(opened, exported) {
  const result = await guardDocxExport({ success: true, bytes: exported }, { baseline: await readDocxBaseline(opened), log(words) { throw new Error(words) } })
  assert.equal(result.success, true)
  const zip = await JSZip.loadAsync(result.bytes), out = { same: result.bytes === exported, codes: {} }
  for (const name of Object.keys(zip.files).filter(n => /^word\/\w+\.xml$/.test(n))) {
    const xml = await zip.file(name).async('string')
    out.codes[name.slice(5, -4)] = [...xml.matchAll(/<w:instrText[^>]*>([^<]*)/g)].map(m => m[1].trim())
    if (name === 'word/document.xml') out.numbers = [...xml.matchAll(/<w:pgNumType([^>]*)\/>/g)].map(m => m[1].trim())
  }
  return out
}
const F = { 'footer default': 'footer1' }, own = name => ({ 'footer default': name })

test('the format of a section comes back; where its numbers start stays as saved', async () => {
  const saved = await save(await docx([['w:fmt="numberInDash" w:start="3"']]), await docx([['w:start="5" w:fmt="decimal"']]))
  assert.deepEqual(saved.numbers, ['w:fmt="numberInDash" w:start="5"'])
})
test('each section gets its own', async () => {
  const saved = await save(
    await docx([['w:fmt="numberInDash"'], [null], ['w:fmt="upperRoman"'], ['w:fmt="chineseCounting"'], ['w:start="1"']]),
    await docx([['w:fmt="decimal"'], ['w:fmt="decimal"'], ['w:fmt="upperRoman"'], ['w:fmt="taiwaneseCountingThousand"'], ['w:start="1" w:fmt="decimal"']]))
  assert.deepEqual(saved.numbers, ['w:fmt="numberInDash"', 'w:fmt="decimal"', 'w:fmt="upperRoman"', 'w:fmt="chineseCounting"', 'w:start="1" w:fmt="decimal"'])
})
test('numbers with the chapter in front keep it', async () => {
  const saved = await save(await docx([['w:fmt="lowerRoman" w:chapStyle="1" w:chapSep="emDash"'], ['w:chapStyle="2"']]), await docx([['w:fmt="lowerRoman"'], ['w:fmt="decimal"']]))
  assert.deepEqual(saved.numbers, ['w:fmt="lowerRoman" w:chapStyle="1" w:chapSep="emDash"', 'w:fmt="decimal" w:chapStyle="2"'])
})
test('a format chosen since stays', async () => {
  const saved = await save(await docx([['w:fmt="numberInDash"'], ['w:fmt="numberInDash"']]), await docx([['w:fmt="upperRoman"'], ['w:fmt="decimal"']]))
  assert.deepEqual(saved.numbers, ['w:fmt="upperRoman"', 'w:fmt="numberInDash"'])
})
test('a section set to 1, 2, 3 since does not get the format of another one', async () => {
  const saved = await save(await docx([['w:fmt="numberInDash"'], ['w:fmt="upperRoman"']]), await docx([['w:fmt="decimal"'], ['w:fmt="decimal"']]))
  assert.deepEqual(saved.numbers, ['w:fmt="numberInDash"', 'w:fmt="decimal"'])
})
test('with a section more or less, a format comes back only if all sections it can be had the same', async () => {
  const one = await save(await docx([['w:fmt="numberInDash"'], ['w:fmt="numberInDash"']]), await docx([['w:fmt="decimal"'], ['w:fmt="decimal"'], ['w:fmt="decimal"']]))
  assert.deepEqual(one.numbers, Array(3).fill('w:fmt="numberInDash"'))
  const two = await save(await docx([['w:fmt="numberInDash"'], [null], ['w:fmt="chineseCounting"']]), await docx([['w:fmt="decimal"'], ['w:fmt="taiwaneseCountingThousand"']]))
  assert.deepEqual(two.numbers, ['w:fmt="decimal"', 'w:fmt="chineseCounting"'])
})
test('the earlier properties a tracked change keeps are no section', async () => {
  const change = '<w:sectPrChange w:id="1" w:author="甲"><w:sectPr><w:pgNumType w:fmt="hex"/></w:sectPr></w:sectPrChange>'
  const saved = await save(await docx([section(['w:fmt="numberInDash"'], change), ['w:fmt="hex"']]), await docx([['w:fmt="decimal"'], ['w:fmt="decimal"']]))
  assert.deepEqual(saved.numbers, ['w:fmt="numberInDash"', 'w:fmt="hex"'])
})

test('the format of a page field comes back, with everything else in its code', async () => {
  const codes = ['PAGE \\* ArabicDash', 'PAGE', 'NUMPAGES \\* CHINESENUM3 \\* MERGEFORMAT', 'PAGE \\* roman', 'PAGE \\* Arabic', 'PAGE \\* ARABIC', 'page \\# &quot;00&quot;', 'PAGE\\* MERGEFORMAT', 'NUMPAGES \\* Upper']
  const saved = await save(await docx([['', F]], { footer1: codes }),
    await docx([['w:fmt="decimal"', F]], { footer1: ['PAGE', 'PAGE', 'NUMPAGES', 'PAGE \\* roman', 'PAGE \\* ARABIC', 'PAGE', 'PAGE', 'PAGE', 'NUMPAGES'] }))
  assert.deepEqual(saved.codes.footer1, codes)
})
test('also in the body, and beside other fields', async () => {
  const body = codes => `<w:p>${codes.map(field).join('')}</w:p>`
  const saved = await save(await docx([['']], {}, body(['PAGE \\* ArabicDash', 'REF a \\h'])), await docx([['w:fmt="decimal"']], {}, body(['PAGE', 'REF a \\h'])))
  assert.deepEqual(saved.codes.document, ['PAGE \\* ArabicDash', 'REF a \\h'])
})
test('a footer is known by the sections that show it, for the engine gives the parts new names', async () => {
  const saved = await save(
    await docx([['', { ...own('footer7'), 'header default': 'header1' }], [''], ['', own('footer8')]], { footer7: ['PAGE \\* ArabicDash'], header1: ['PAGE \\* CHINESENUM3'], footer8: ['PAGE \\* Hex'] }),
    await docx([['', { 'header default': 'header2', 'footer even': 'footer1', 'footer default': 'footer2', 'footer first': 'footer3' }], [''], ['', { ...own('footer4'), 'footer first': 'footer5' }]], { header2: ['PAGE'], footer1: [], footer2: ['PAGE'], footer3: ['PAGE'], footer4: ['PAGE'], footer5: ['PAGE'] }))
  assert.deepEqual(saved.codes, { document: [], header2: ['PAGE \\* CHINESENUM3'], footer1: [], footer2: ['PAGE \\* ArabicDash'], footer3: ['PAGE \\* ArabicDash'], footer4: ['PAGE \\* Hex'], footer5: ['PAGE \\* Hex'] })
})
test('a page field added, or one removed beside different ones, leaves the fields of its kind as saved', async () => {
  const opened = await docx([['', F]], { footer1: ['PAGE \\* ArabicDash', 'PAGE'] })
  for (const now of [['PAGE', 'PAGE', 'PAGE'], ['PAGE']]) {
    const saved = await save(opened, await docx([['', F]], { footer1: now }))
    assert.deepEqual(saved.codes.footer1, now)
    assert.equal(saved.same, true)
  }
})
test('a format chosen for a field since stays', async () => {
  const saved = await save(await docx([['', F]], { footer1: ['PAGE \\* ArabicDash'] }), await docx([['', F]], { footer1: ['PAGE \\* roman'] }))
  assert.deepEqual(saved.codes.footer1, ['PAGE \\* roman'])
})
test('a file with nothing of the kind is not written again, nor one whose baseline is missing', async () => {
  const plain = await docx([['w:start="1"', F], ['w:fmt="upperRoman"']], { footer1: ['PAGE', 'NUMPAGES'] })
  assert.equal((await save(plain, await docx([['w:start="1" w:fmt="decimal"', F], ['w:fmt="upperRoman"']], { footer1: ['PAGE', 'NUMPAGES'] }))).same, true)
  assert.equal([...await readDocxBaseline(plain)].length, 0)
  const exported = await docx([['w:fmt="decimal"']])
  assert.equal((await guardDocxExport({ success: true, bytes: exported }, { baseline: null, log() {} })).bytes, exported)
})

// The next ones are from the review of the first version: each of them failed there.
const pieces = (...codes) => `<w:p>${mark('begin')}${codes.map(code => run(`<w:instrText xml:space="preserve">${code}</w:instrText>`)).join('')}${mark('separate')}${run('<w:t>1</w:t>')}${mark('end')}</w:p>`
const bodyOf = async result => (await JSZip.loadAsync(result.bytes)).file('word/document.xml').async('string')
test('a code in pieces, one of them blank, keeps its tags', async () => {
  const saved = await guardDocxExport({ success: true, bytes: await docx([['w:fmt="decimal"']], {}, pieces(' ', 'PAGE', ' ')) },
    { baseline: await readDocxBaseline(await docx([['']], {}, pieces(' PAGE \\* ArabicDash '))), log(words) { throw new Error(words) } })
  assert.equal(saved.success, true)
  assert.ok((await bodyOf(saved)).includes(pieces(' ', ' PAGE \\* ArabicDash ', ' ')))
})
test('the same for a numbering', async () => {
  const saved = await guardDocxExport({ success: true, bytes: await docx([['']], {}, pieces(' ', 'SEQ Clause \\* ARABIC', ' ')) },
    { baseline: await readDocxBaseline(await docx([['']], {}, pieces(' SEQ Clause \\* ARABIC \\s 1 '))), log(words) { throw new Error(words) } })
  assert.equal(saved.success, true)
  assert.ok((await bodyOf(saved)).includes(pieces(' ', ' SEQ Clause \\* ARABIC \\s 1 ', ' ')))
})
test('a code split over two pieces stays as saved', async () => {
  const exported = await docx([['w:fmt="decimal"']], {}, pieces('PA', 'GE'))
  const saved = await guardDocxExport({ success: true, bytes: exported }, { baseline: await readDocxBaseline(await docx([['']], {}, pieces(' PAGE \\* ArabicDash '))), log() {} })
  assert.equal(saved.bytes, exported)
})
test('what is put back is checked like the rest: a format that would break the file is left out', async () => {
  const exported = await docx([['w:fmt="decimal"', F]], { footer1: ['PAGE'] })
  const baseline = await readDocxBaseline(await docx([['w:fmt="numberInDash"', F]], { footer1: ['PAGE \\* ArabicDash'] }))
  const broken = new Set([...baseline].map(name => name.replaceAll('ArabicDash', 'A<b')))
  assert.notDeepEqual([...broken], [...baseline])
  const saved = await guardDocxExport({ success: true, bytes: exported }, { baseline: broken, log() {} })
  assert.equal(saved.success, true)
  const zip = await JSZip.loadAsync(saved.bytes)
  assert.match(await zip.file('word/footer1.xml').async('string'), /> PAGE </)
  assert.match(await zip.file('word/document.xml').async('string'), /w:fmt="numberInDash"/) // the other part is sound
})
test('another section changed since does not cost the others their format', async () => {
  const saved = await save(await docx([['w:fmt="upperRoman"'], ['w:fmt="numberInDash"'], [null]]), await docx([['w:fmt="lowerRoman"'], ['w:fmt="decimal"'], ['w:fmt="decimal"']]))
  assert.deepEqual(saved.numbers, ['w:fmt="lowerRoman"', 'w:fmt="numberInDash"', 'w:fmt="decimal"'])
})
for (const kind of ['first', 'even']) {
  const refs = { [`footer ${kind}`]: 'footer1', 'footer default': 'footer2' }
  test(`the footer of ${kind} pages has its own format, not the one of the others`, async () => {
    const saved = await save(await docx([['', refs]], { footer1: ['PAGE \\* ArabicDash'], footer2: ['PAGE \\* CHINESENUM3'] }), await docx([['', refs]], { footer1: ['PAGE'], footer2: ['PAGE'] }))
    assert.deepEqual([saved.codes.footer1, saved.codes.footer2], [['PAGE \\* ArabicDash'], ['PAGE \\* CHINESENUM3']])
  })
  test(`a page number put in a footer of ${kind} pages that had none stays plain`, async () => {
    const saved = await save(await docx([['', refs]], { footer1: [], footer2: ['PAGE \\* ArabicDash'] }), await docx([['', refs]], { footer1: ['PAGE'], footer2: ['PAGE'] }))
    assert.deepEqual([saved.codes.footer1, saved.codes.footer2], [['PAGE'], ['PAGE \\* ArabicDash']])
  })
}
for (const change of ['<w:sectPrChange w:id="1" w:author="甲"/>', '<w:sectPrChange w:id="1" w:author="甲"></w:sectPrChange>']) test('a tracked change without earlier properties does not hide the next section: ' + change.slice(-20), async () => {
  const saved = await save(await docx([section(['w:fmt="upperRoman"'], change), ['w:fmt="numberInDash"']]), await docx([section(['w:fmt="upperRoman"'], change), ['w:fmt="decimal"']]))
  assert.deepEqual(saved.numbers, ['w:fmt="upperRoman"', 'w:fmt="numberInDash"'])
})
test('the word page in the text is no page field', async () => {
  const watch = pageWatch(), tag = local => ({ local, attributes: {} })
  watch.onTag(tag('t')); watch.onText('See page 3')
  assert.equal(watch.paged(), false)
  watch.onTag(tag('instrText')); watch.onText(' PA'); watch.onTag(tag('instrText')); watch.onText('GE ')
  assert.equal(watch.paged(), true)
})
test('a comparison gets the formats of its files only if they had the same', async () => {
  const dashed = await readDocxBaseline(await docx([['w:fmt="numberInDash"']])), plain = await readDocxBaseline(await docx([['w:fmt="decimal"']])), other = new Set(['word/styles.xml'])
  assert.equal(dashed.size, 1)
  assert.deepEqual(mergeBaselines([dashed, plain, other]), other)
  assert.deepEqual(mergeBaselines([dashed, new Set(dashed)]), dashed)
  assert.equal(mergeBaselines([dashed, null]), null)
})

// A file too large for the time limit of the check: the format comes back all the same, or the save is refused.
const LATE = { budgetMs: -1, log() {} }
const dashedFile = () => docx([['w:fmt="numberInDash"', F]], { footer1: ['PAGE \\* ArabicDash'] }), plainFile = () => docx([['w:fmt="decimal"', F]], { footer1: ['PAGE'] })
async function formats(bytes) {
  const zip = await JSZip.loadAsync(bytes)
  return [(await zip.file('word/document.xml').async('string')).match(/w:fmt="(\w+)"/)[1], (await zip.file('word/footer1.xml').async('string')).match(/<w:instrText[^>]*>([^<]*)/)[1].trim()]
}
for (const [when, open, close] of [['the save', {}, LATE], ['the opening', LATE, {}], ['both', LATE, LATE]]) test(`past the time limit of ${when} the formats still come back`, async () => {
  const baseline = await readDocxBaseline(await dashedFile(), open)
  const saved = await guardDocxExport({ success: true, bytes: await plainFile() }, { log() {}, ...close, baseline })
  assert.equal(saved.success, true)
  assert.deepEqual(await formats(saved.bytes), ['numberInDash', 'PAGE \\* ArabicDash'])
})
test('past the time limit a file without such formats goes out as before', async () => {
  const opened = await plainFile(), result = { success: true, bytes: await plainFile() }
  assert.equal(await readDocxBaseline(opened, LATE), null)
  for (const baseline of [null, await readDocxBaseline(opened)]) assert.equal(await guardDocxExport(result, { ...LATE, baseline }), result)
})
test('formats that cannot be put back: the save is refused and comes with a copy', async () => {
  const saved = await guardDocxExport({ success: true, bytes: await plainFile() }, { ...LATE, baseline: new Set(['pages\0{']) })
  assert.equal(saved.code, 'DOCX_INVALID_XML')
  assert.deepEqual(await formats(saved.copy), ['decimal', 'PAGE'])
})
test('a file not read in time is still not known: damage it may have had does not stop its save', async () => {
  const damaged = async bytes => { const zip = await JSZip.loadAsync(bytes); zip.file('word/styles.xml', '<bad>'); return zip.generateAsync({ type: 'uint8array' }) }
  const baseline = await readDocxBaseline(await damaged(await dashedFile()), LATE)
  const saved = await guardDocxExport({ success: true, bytes: await damaged(await plainFile()) }, { log() {}, baseline })
  assert.equal(saved.success, true)
  assert.deepEqual(await formats(saved.bytes), ['numberInDash', 'PAGE \\* ArabicDash'])
  assert.equal(mergeBaselines([baseline, null]), null)
  const both = mergeBaselines([baseline, await readDocxBaseline(await dashedFile())])
  assert.deepEqual(await formats((await guardDocxExport({ success: true, bytes: await damaged(await plainFile()) }, { log() {}, baseline: both })).bytes), ['numberInDash', 'PAGE \\* ArabicDash'])
})
