// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxBoxLook.js without an engine: the forms the engine writes (copied from real exports) and what is made of
// them. The same on the real engine: tests/lowa-e2e/docx-visible-words.mjs.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { dropDoubled, dropMarks, looksOf, marksOf, nameDirections, restoreDirections, restoreLetters, restoreMargins, restoreMarks, restorePlace, restoreSigns } from '../../src/utils/docxBoxLook.js'
import { refusedWithCopy } from '../../src/utils/docxSaveGuard.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const body = attributes => `<wps:bodyPr${attributes}>`
const wsp = (attributes, text = '字', name = '') => `<wps:wsp>${name && `<wps:cNvPr id="1" name="${name}"/>`}<wps:txbx><w:txbxContent><w:p><w:r><w:t>${text}</w:t></w:r></w:p></w:txbxContent></wps:txbx><wps:bodyPr${attributes}></wps:bodyPr></wps:wsp>`
const group = (...boxes) => `<w:drawing><wp:docPr id="1" name="组"/><wpg:wgp>${boxes.join('')}</wpg:wgp></w:drawing>`

test('margins of vertical text go back to their sides', () => {
  assert.equal(restoreMargins(body(' lIns="4" rIns="2" tIns="1" bIns="3" vert="vert"')), body(' lIns="1" tIns="2" rIns="3" bIns="4" vert="vert"'))
  assert.equal(restoreMargins(body(' lIns="4" rIns="2" tIns="1" bIns="3" vert="vert270"')), body(' lIns="3" tIns="4" rIns="1" bIns="2" vert="vert270"'))
  // Left out: of the usual size. The right one here is the 45720 the engine wrote for the bottom.
  assert.equal(restoreMargins(body(' lIns="45720" tIns="182880" vert="vert270"')), body(' lIns="45720" tIns="45720" rIns="182880" bIns="91440" vert="vert270"'))
})

test('margins that were not turned stay', () => {
  for (const tag of [body(' lIns="4" rIns="2" tIns="1" bIns="3"'), body(' lIns="4" rIns="2" tIns="1" bIns="3" vert="horz"'), body(' anchor="t" lIns="1" tIns="2" rIns="3" bIns="4" vert="vert270"')]) assert.equal(restoreMargins(tag), tag)
})

test('a direction travels in the name of the box', () => {
  const xml = group(wsp(' vert="vert"', '甲', '框'), wsp(' vert="horz"', '乙'), wsp(' vert="vert270"', '丙')), named = nameDirections(xml)
  assert.match(named, /name="框_awdvert_vert".*name="_awdvert_vert270"/)
  const written = named.replace(/ vert="\w+"/g, '')
  assert.equal(restoreDirections(written), group(wsp(' vert="vert"', '甲', '框'), wsp('', '乙'), wsp(' vert="vert270"', '丙').replace('<wps:wsp>', '<wps:wsp><wps:cNvPr id="0" name=""/>')))
  assert.match(restoreDirections(written.replace(/bodyPr>/, 'bodyPr vert="eaVert">')), /甲.*<wps:bodyPr vert="eaVert">.*乙/, 'the one the user has set stays')
})

test('a turned box alone carries it too, one that is not turned passes as it is', () => {
  const box = rot => `<w:drawing><wp:docPr id="1" name="箭头"/><wps:wsp><a:xfrm${rot}></a:xfrm>${wsp(' vert="vert270"').slice(9)}</w:drawing>`
  assert.equal(nameDirections(box('')), box(''))
  assert.equal(nameDirections(box(' rot="0"')), box(' rot="0"'))
  const named = nameDirections(box(' rot="5400000"'))
  assert.match(named, /name="箭头_awdvert_vert270"/)
  assert.equal(restoreDirections(named.replace(' vert="vert270"', '')), box(' rot="5400000"'))
})

const reference = (mark, font = '', kind = 'footnote') => `<w:r><w:rPr><w:rStyle w:val="FR"/>${font && `<w:rFonts w:ascii="${font}" w:hAnsi="${font}"/>`}</w:rPr><w:${kind}Reference w:customMarkFollows="1" w:id="2"/>${mark}</w:r>`
const note = (inner, kind = 'footnote') => `<w:${kind} w:id="2"><w:p><w:pPr><w:pStyle w:val="N"/></w:pPr>${inner}</w:p></w:${kind}>`
const run = (inner, properties = '') => `<w:r>${properties && `<w:rPr>${properties}</w:rPr>`}${inner}</w:r>`

test('a mark at the start of its note is taken out before opening, and nothing else', () => {
  const sym = '<w:sym w:font="Symbol" w:char="F0A7"/>', words = run('<w:t>注文</w:t>')
  assert.equal(dropMarks(note(run(sym) + words), reference(sym), 'footnote'), note(run('') + words))
  assert.equal(dropMarks(note(run('<w:t>**注文</w:t>')), reference('<w:t>**</w:t>'), 'footnote'), note(run('<w:t xml:space="preserve">注文</w:t>')))
  for (const [notes, document] of [[note(words), reference(sym)], [note(run('<w:footnoteRef/>') + words), reference(sym)], [note(run(sym) + words).replace('w:id="2"', 'w:id="3"'), reference(sym)], [note(run(sym) + words), 'none']]) {
    assert.equal(dropMarks(notes, document, 'footnote'), notes)
  }
})

test('the mark of a note gets the font it has in the text', () => {
  for (const kind of ['footnote', 'endnote']) {
    const marks = marksOf(reference('<w:t>\uf0a7</w:t>', 'Symbol', kind), kind), written = note(run('<w:t>\uf0a7</w:t>', '<w:rStyle w:val="FR"/>') + run('<w:t>注文</w:t>'), kind)
    assert.equal(restoreMarks(written, kind, marks), note(run('<w:sym w:font="Symbol" w:char="F0A7"/>', '<w:rStyle w:val="FR"/>') + run('<w:t>注文</w:t>'), kind))
  }
  assert.equal(marksOf(reference('<w:t>*</w:t>', 'Arial'), 'footnote').size, 0)
})

test('a sign the user has given another font says that font once, with the format before a tracked change left alone', () => {
  const two = '<w:rFonts w:ascii="Wingdings" w:hAnsi="Wingdings"/><w:rFonts w:ascii="Symbol" w:hAnsi="Symbol"/>', before = '<w:rPrChange w:id="1" w:author="甲"><w:rPr><w:rFonts w:ascii="Symbol" w:hAnsi="Symbol"/></w:rPr></w:rPrChange>'
  const written = `<w:r><w:rPr>${two}${before}</w:rPr><w:footnoteReference w:customMarkFollows="1" w:id="2"/><w:t>\uf0a7</w:t></w:r>`
  assert.equal(restoreSigns(written), `<w:r><w:rPr>${two.slice(0, two.length / 2 + 3)}${before}</w:rPr><w:footnoteReference w:customMarkFollows="1" w:id="2"/><w:sym w:font="Wingdings" w:char="F0A7"/></w:r>`)
})

test('a mark of several characters is not left behind the note once more', () => {
  const three = reference('<w:t>(1)</w:t>')
  assert.equal(dropDoubled(three + run('<w:t>(1)后</w:t>')), three + run('<w:t>后</w:t>'))
  for (const xml of [three + run('<w:t>后(1)</w:t>'), reference('<w:t>*</w:t>') + run('<w:t>*后</w:t>')]) assert.equal(dropDoubled(xml), xml)
})

test('letters and direction in an old group come back by the text, not where the user has set a font', () => {
  const properties = '<w:rFonts w:asciiTheme="majorHAnsi" w:hAnsiTheme="majorHAnsi"/><w:caps/>'
  const looks = looksOf(`<v:group id="g"><v:textbox style="layout-flow:vertical;mso-layout-flow-alt:bottom-to-top"><w:txbxContent><w:p>${run('<w:t>ab</w:t>', properties)}${run('<w:t>cd</w:t>')}</w:p></w:txbxContent></v:textbox></v:group>`)
  const written = (own = '') => `<wpg:wgp><wps:wsp><wps:txbx><w:txbxContent><w:p>${run('<w:t>abcd</w:t>', own)}</w:p></w:txbxContent></wps:txbx><wps:bodyPr vert="eaVert"></wps:bodyPr></wps:wsp></wpg:wgp>`
  const back = restoreDirections(restoreLetters(written(), looks), looks)
  assert.ok(back.includes(run('<w:t xml:space="preserve">ab</w:t>', properties) + run('<w:t xml:space="preserve">cd</w:t>')))
  assert.match(back, /vert="vert270"/)
  assert.doesNotMatch(restoreLetters(written('<w:rFonts w:ascii="Arial" w:hAnsi="Arial"/>'), looks), /majorHAnsi/)
  assert.equal(restoreLetters(written().replace('abcd', 'abxd'), looks), written().replace('abcd', 'abxd'))
})

test('a color of the theme comes back where the color is still the same, and an aligned old group takes no room for effects', () => {
  const themed = '<w:color w:val="575F6D" w:themeColor="text2"/>'
  const looks = looksOf(`<v:group id="g"><v:textbox><w:txbxContent><w:p>${run('<w:t>ab</w:t>', themed)}</w:p></w:txbxContent></v:textbox></v:group>`)
  const written = color => `<wpg:wgp><w:txbxContent><w:p>${run('<w:t>ab</w:t>', `<w:sz w:val="72"/><w:color w:val="${color}"/>`)}</w:p></w:txbxContent></wpg:wgp>`
  assert.equal(restoreLetters(written('575F6D'), looks), written('575F6D').replace('<w:color w:val="575F6D"/>', themed))
  assert.equal(restoreLetters(written('FF0000'), looks), written('FF0000'))
  const placed = (position, r, more = '<a:ln w="0">') => `<w:drawing><wp:anchor><wp:positionH relativeFrom="page">${position}</wp:positionH><wp:effectExtent l="0" t="0" r="${r}" b="0"/><wpg:wgp>${more}</wpg:wgp></wp:anchor></w:drawing>`
  const right = '<wp:align>right</wp:align>'
  assert.equal(restorePlace(placed(right, 988695), looks), placed(right, 0))
  for (const kept of [placed('<wp:posOffset>9</wp:posOffset>', 9), placed(right, 9, '<a:ln w="9525">'), placed(right, 9, '<a:xfrm rot="5400000">'), placed(right, 9, '<a:effectLst>')]) assert.equal(restorePlace(kept, looks), kept)
  assert.equal(restorePlace(placed(right, 9), new Map()), placed(right, 9))
})

test('the copy that goes with a refusal has no direction in a name', async () => {
  const { copy } = await refusedWithCopy({ bytes: await docx(`<w:p><w:r>${group(wsp('', '甲', '框_awdvert_vert'))}</w:r></w:p>`) }, { checked: true })
  assert.match(await (await JSZip.loadAsync(copy)).file('word/document.xml').async('string'), /name="框"/)
})
