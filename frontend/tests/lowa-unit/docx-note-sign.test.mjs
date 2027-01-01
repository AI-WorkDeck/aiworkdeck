// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxNoteSign.js without an engine: the forms the engine writes (copied from real exports) and what is made of
// them. The same on the real engine: tests/lowa-e2e/docx-symbol-fonts.mjs.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { dropDoubled, dropMarks, marksOf, restoreMarks, restoreSigns } from '../../src/utils/docxNoteSign.js'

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
  assert.equal(marksOf(reference('<w:t>\uf0a7</w:t>', 'Symbol').replace('w:customMarkFollows="1" w:id="2"', 'w:id="2" w:customMarkFollows="1"'), 'footnote').size, 1, 'in either order')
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

