// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { holdFieldText, releaseFieldText, holdFields } from '../../src/utils/docxFieldText.js'
import { guardDocxExport, readDocxBaseline, INVALID_DOCX } from '../../src/utils/docxSaveGuard.js'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main', R = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const NS = `xmlns:w="${W}" xmlns:r="${R}" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:wp14="http://schemas.microsoft.com/office/word/2010/wordprocessingDrawing"`
const run = x => `<w:r>${x}</w:r>`
const mark = kind => run(`<w:fldChar w:fldCharType="${kind}"/>`)
const code = x => run(`<w:instrText xml:space="preserve">${x.replaceAll('"', '&quot;').replaceAll('<', '&lt;')}</w:instrText>`)
const text = x => run(`<w:t xml:space="preserve">${x}</w:t>`)
const inner = (c, shown) => mark('begin') + code(` ${c} `) + (shown === undefined ? '' : mark('separate') + code(shown)) + mark('end')
const field = (inside, shown) => mark('begin') + inside + (shown === undefined ? '' : mark('separate') + shown) + mark('end')
const P = (body, pPr = '') => `<w:p>${pPr && `<w:pPr>${pPr}</w:pPr>`}${body}</w:p>`
const wrap = (body, root = 'document') => root === 'document' ? `<w:document ${NS}><w:body>${body}<w:sectPr/></w:body></w:document>` : `<w:${root} ${NS}>${body}</w:${root}>`
const codes = xml => [...xml.matchAll(/<w:(?:instrText|delInstrText)[^>]*>([^<]*)</g)].map(m => m[1])
const words = xml => [...xml.matchAll(/<w:t(?: [^>]*)?>([^<]*)</g)].map(m => m[1]).join('')
// What Writer writes for a field it does not know: code trimmed, one run, always a result part.
const asWriterSaves = xml => xml.replace(/(<w:instrText[^>]*>)\s*(ADDIN [^<]*?)\s*</g, '$1$2<')
  .replace(/(ADDIN awdw [^<]*<\/w:instrText><\/w:r>)/g, '$1<w:r><w:fldChar w:fldCharType="separate"/></w:r>')
const roundtrip = (xml, name = 'word/document.xml') => releaseFieldText(asWriterSaves(holdFieldText(xml, name)))

const FIRST = field(code(' IF ') + inner('PAGE', '2') + code(' = 1 "" "第') + inner('PAGE', '2') + code('页" '), text('第2页'))
const LAST = field(code(' IF ') + inner('PAGE', '2') + code(' = ') + inner('NUMPAGES', '3') + code(' "签署页" "" '))
const MINUS = field(code(' =') + inner('NUMPAGES', '5') + code('-1 '), text('4'))
const TWO = field(code(' IF ') + inner('SECTIONPAGES', '1') + code(' = "1" "" "') + field(code(' IF ') + inner('PAGE', '1') + code(' < ') + inner('NUMPAGES', '3') + code(' "续" "完" '), code('续')) + code('" '))
for (const [name, own] of Object.entries({ '首页不显示页码': FIRST, '末页显示签署页': LAST, '页码总数减一': MINUS, '条件里套两层': TWO })) {
  for (const [part, root] of [['word/document.xml', 'document'], ['word/header1.xml', 'hdr'], ['word/footer2.xml', 'ftr']]) {
    test(`${name} (${root}) reaches the editor as one code and comes back exactly, three times`, () => {
      const xml = wrap(P(text('前') + own + text('后')), root), held = holdFieldText(xml, part)
      assert.equal(codes(held).length, 1, held)
      assert.match(codes(held)[0], /^ ADDIN awd[xw] /)
      let saved = xml
      for (let i = 0; i < 3; i++) saved = roundtrip(saved, part)
      assert.equal(saved, xml)
    })
  }
}

test('a form field inside a condition travels with its settings', () => {
  const data = '<w:ffData><w:name w:val="Titel"/><w:enabled/><w:calcOnExit w:val="0"/><w:textInput/></w:ffData>'
  const own = field(code(' IF ') + run(`<w:fldChar w:fldCharType="begin">${data}</w:fldChar>`) + code(' FORMTEXT ') + mark('separate') + code('52') + mark('end') + code(' = 52 "') + field(code(' IF 1 = 0 "Prof. " ')) + code('" '))
  const xml = wrap(P(own + text('x')))
  assert.equal(codes(holdFieldText(xml, 'word/document.xml')).length, 1)
  assert.equal(roundtrip(xml), xml)
})

const head = code(' IF ') + inner('DOCPROPERTY X', '属性') + '</w:p>', tail = code(' = "" "a" "b" ')
const across = (first, second, before = '', shown = text('结果')) => wrap(`<w:p>${first}${before}${mark('begin')}${head}<w:p>${second}${tail}${mark('separate')}${shown}${mark('end')}${text('尾')}</w:p>`)
const LEFT = '<w:pPr><w:jc w:val="left"/></w:pPr>', RIGHT = '<w:pPr><w:pStyle w:val="A1"/><w:jc w:val="right"/></w:pPr>'
test('a code over two paragraphs is opened as the one paragraph Word shows, and is two again when saved', () => {
  const xml = across(LEFT, RIGHT), held = holdFieldText(xml, 'word/document.xml')
  assert.equal(held.match(/<w:p>/g).length, 1)
  assert.equal(codes(held).length, 1)
  assert.equal(words(held), '结果尾')
  assert.ok(held.includes(`<w:p>${RIGHT}`), 'the paragraph has the format of the one its words are in')
  assert.equal(roundtrip(xml), xml)
  for (const same of [across('', ''), across('', RIGHT), across(LEFT, ''), across(RIGHT, RIGHT, text('前'))]) assert.equal(roundtrip(same), same)
})
test('the format given to that paragraph meanwhile is the one saved', () => {
  const held = asWriterSaves(holdFieldText(across(LEFT, RIGHT), 'word/document.xml'))
  const centred = releaseFieldText(held.replace('w:val="right"', 'w:val="center"'))
  assert.equal(centred, across(LEFT, RIGHT.replace('right', 'center')))
  const typed = releaseFieldText(held.replace(RIGHT, RIGHT + text('新写的')))
  assert.equal(typed, across(RIGHT, RIGHT, text('新写的')), 'words before the field keep the format they are shown in')
})
test('a copy of that field, a deleted one and one inside a tracked change stay well formed', () => {
  const held = asWriterSaves(holdFieldText(across(LEFT, RIGHT), 'word/document.xml')), one = held.match(/<w:p>[\s\S]*<\/w:p>/)[0]
  assert.equal(releaseFieldText(held.replace(one, one + one)).match(/<w:p>/g).length, 4)
  assert.equal(releaseFieldText(held.replace(one, P(text('没了')))), wrap(P(text('没了'))))
  const inside = held.replace(RIGHT, RIGHT + '<w:ins w:id="1" w:author="a">').replace('</w:p>', '</w:ins></w:p>'), back = releaseFieldText(inside)
  assert.equal(back.match(/<w:p>/g).length, 1)
  assert.ok(!/awd/.test(back), back)
  assert.ok(codes(back).join('').includes('= &quot;&quot;'))
})
test('a code over paragraphs with a section break or a tracked end is left alone', () => {
  for (const first of ['<w:pPr><w:sectPr/></w:pPr>', '<w:pPr><w:rPr><w:ins w:id="1" w:author="a"/></w:rPr></w:pPr>']) {
    assert.equal(holdFieldText(across(first, RIGHT), 'word/document.xml'), across(first, RIGHT))
  }
})

const PICTURE = Uint8Array.from({ length: 300 }, (_, i) => i * 7 % 256)
const drawing = `<w:drawing><wp:inline wp14:anchorId="1A"><wp:extent cx="9" cy="9"/><a:graphic xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><a:blip r:embed="rId7"/></a:graphic></wp:inline></w:drawing>`
const SIGN = field(code(' if ') + inner('PAGE', '3') + code(' = ') + inner('NUMPAGES', '5') + code(' ') + run(drawing) + code(' "" '))
async function packed(footer, { rels = `<Relationship Id="rId7" Type="${R}/image" Target="media/logo.png"/>`, body = P(text('正文')), media = PICTURE } = {}) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="png" ContentType="image/png"/></Types>')
  zip.file('word/document.xml', wrap(body))
  zip.file('word/footer1.xml', footer)
  if (rels) zip.file('word/_rels/footer1.xml.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${rels}</Relationships>`)
  if (media) zip.file('word/media/logo.png', media)
  return zip.generateAsync({ type: 'uint8array' })
}
const read = async (bytes, name) => (await JSZip.loadAsync(bytes)).file(name)?.async('string')
// Writer keeps nothing of a picture that is only in a code: not the file, the relation or the type.
async function engineSaves(held) {
  const zip = await JSZip.loadAsync(held)
  zip.remove('word/_rels/footer1.xml.rels'); zip.remove('word/media')
  zip.file('[Content_Types].xml', (await zip.file('[Content_Types].xml').async('string')).replace(/<Default Extension="png"[^>]*>/, ''))
  zip.file('word/footer1.xml', asWriterSaves(await zip.file('word/footer1.xml').async('string')).replace(/ xmlns:(?:wp|wp14)="[^"]*"/g, (all, at, xml) => at < xml.indexOf('>') ? '' : all))
  return zip.generateAsync({ type: 'uint8array' })
}
async function pictureOf(bytes) {
  const zip = await JSZip.loadAsync(bytes), footer = await zip.file('word/footer1.xml').async('string')
  const id = footer.match(/r:embed="([^"]*)"/)[1], target = (await zip.file('word/_rels/footer1.xml.rels').async('string')).match(new RegExp(`Id="${id}"[^>]*Target="([^"]*)"`))[1]
  return { footer, data: await zip.file('word/' + target).async('uint8array'), types: await zip.file('[Content_Types].xml').async('string'), media: Object.keys(zip.files).filter(n => n.startsWith('word/media/') && !n.endsWith('/')) }
}
test('a picture inside a condition travels with it: file, relation and type come back, three times', async () => {
  let bytes = await packed(wrap(P(SIGN), 'ftr'))
  for (let i = 0; i < 3; i++) {
    const baseline = await readDocxBaseline(bytes), held = await holdFields(bytes)
    assert.equal(codes(await read(held, 'word/footer1.xml')).length, 1)
    const saved = await guardDocxExport({ success: true, bytes: await engineSaves(held) }, { baseline })
    assert.ok(saved.success, saved.code)
    const { footer, data, types, media } = await pictureOf(saved.bytes)
    assert.deepEqual(data, PICTURE)
    assert.equal(media.length, 1)
    assert.match(types, /Extension="png" ContentType="image\/png"/)
    assert.deepEqual(codes(footer), codes(wrap(P(SIGN), 'ftr')))
    assert.ok(!footer.includes('awd'), footer)
    bytes = saved.bytes
  }
})
test('two copies of it share one file, and a deleted one leaves none', async () => {
  const bytes = await packed(wrap(P(SIGN), 'ftr')), baseline = await readDocxBaseline(bytes)
  const held = await engineSaves(await holdFields(bytes)), zip = await JSZip.loadAsync(held), footer = await zip.file('word/footer1.xml').async('string')
  const one = footer.match(/<w:p>[\s\S]*<\/w:p>/)[0]
  zip.file('word/footer1.xml', footer.replace(one, one + one))
  const twice = await guardDocxExport({ success: true, bytes: await zip.generateAsync({ type: 'uint8array' }) }, { baseline })
  assert.equal((await pictureOf(twice.bytes)).media.length, 1)
  assert.equal((await read(twice.bytes, 'word/footer1.xml')).match(/r:embed/g).length, 2)
  zip.file('word/footer1.xml', footer.replace(one, P(text('没了'))))
  const none = await guardDocxExport({ success: true, bytes: await zip.generateAsync({ type: 'uint8array' }) }, { baseline })
  assert.ok(!Object.keys((await JSZip.loadAsync(none.bytes)).files).some(name => name.startsWith('word/media/')))
})
test('a picture outside the file, a missing one and a text box are not carried', async () => {
  for (const [footer, options] of [
    [wrap(P(SIGN), 'ftr'), { rels: `<Relationship Id="rId7" Type="${R}/image" Target="https://a.test/x.png" TargetMode="External"/>` }],
    [wrap(P(SIGN), 'ftr'), { media: null }], [wrap(P(SIGN), 'ftr'), { rels: '' }],
    [wrap(P(SIGN.replace('<a:blip', '<w:txbxContent><w:p/></w:txbxContent><a:blip')), 'ftr'), {}],
    [wrap(P(SIGN.replace('r:embed', 'r:link')), 'ftr'), {}],
  ]) {
    const bytes = await packed(footer, options)
    assert.equal(await read(await holdFields(bytes), 'word/footer1.xml'), footer)
  }
})

const NESTED = field(code(' IF ') + inner('DOCPROPERTY X', '属性') + '<w:sdt><w:sdtContent>' + code(' = "" "a" "b" ') + '</w:sdtContent></w:sdt>', text('结果'))
const file = body => packed(wrap(P(''), 'ftr'), { rels: '', body })
test('a field we could not carry and the engine took apart is not saved over the file; a copy is offered', async () => {
  const bytes = await file(P(NESTED)), baseline = await readDocxBaseline(bytes)
  assert.equal(await holdFields(bytes), bytes, 'this one cannot be carried')
  const torn = [
    P(field(code(' DOCPROPERTY X '), text('属性')) + text('结果')),
    P(field(code(' DOCPROPERTY X '), text('属性')) + field(code(' IF "" "a" '), text('结果'))),
    P(field(code(' IF "52" "" '), text('结果'))),
  ]
  for (const body of torn) {
    const result = await guardDocxExport({ success: true, bytes: await file(body) }, { baseline })
    assert.equal(result.code, INVALID_DOCX, body)
    assert.ok(result.copy?.length)
  }
  for (const body of [P(NESTED) + P(text('新写的')), P(text('整个删了')), P(NESTED + NESTED) + P(field(code(' PAGE '), text('1')))]) {
    const own = await file(body)
    assert.equal((await guardDocxExport({ success: true, bytes: own }, { baseline })).bytes, own, body)
  }
})
test('a carried field the user replaces by a plain one is saved: only what could not be carried is watched', async () => {
  const bytes = await file(P(FIRST)), baseline = await readDocxBaseline(bytes), own = await file(P(field(code(' PAGE '), text('2'))))
  assert.equal((await guardDocxExport({ success: true, bytes: own }, { baseline })).bytes, own)
})
test('a condition in a condition that only lost its outer one is taken apart as well', async () => {
  const last = field(code(' IF ') + inner('NUMPAGES', '3') + code(' = 3 "A" "B" '), text('A'))
  const both = field(code(' IF ') + inner('PAGE', '1') + code(' = 1 "" ') + last + '<w:sdt><w:sdtContent>' + code(' ') + '</w:sdtContent></w:sdt>', text('A'))
  const baseline = await readDocxBaseline(await file(P(both) + P(last)))
  for (const [body, torn] of [[P(last) + P(last), true], [P(last), false], [P(both) + P(last + last), false]]) {
    const own = await file(body), result = await guardDocxExport({ success: true, bytes: own }, { baseline })
    assert.equal(result.code === INVALID_DOCX, torn, body)
  }
})
