// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Text inserted and then moved away, the insertion inside the move (utils/docxMovedInserts.js). The same on the real
// engine: tests/lowa-e2e/docx-untouched-text.mjs moved
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { insertsOutside } from '../../src/utils/docxMovedInserts.js'
import { shapeForEngine, restoreFromEngine } from '../../src/utils/docxEngineShape.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const r = text => `<w:r><w:t>${text}</w:t></w:r>`
const tag = (kind, author, id) => `<w:${kind} w:id="${id}" w:author="${author}" w:date="2026-12-01T00:00:00Z">`
const mark = (kind, author, id) => `<w:${kind} w:id="${id}" w:author="${author}"/>`
const ins = (inner, author = '甲', id = 1) => tag('ins', author, id) + inner + '</w:ins>'
const gone = (inner, author = '乙', id = 2, kind = 'moveFrom') => tag(kind, author, id) + inner + `</w:${kind}>`
const p = inner => `<w:p>${inner}</w:p>`
const opened = async file => (await JSZip.loadAsync((await shapeForEngine(file)).bytes)).file('word/document.xml').async('string')

test('the insertion goes outside, and what stands next to it stays moved away', () => {
  assert.equal(insertsOutside(p(r('前') + gone(ins(r('加'))) + r('后'))), p(r('前') + ins(gone(r('加'))) + r('后')))
  assert.equal(insertsOutside(p(gone(r('一') + ins(r('加')) + r('二')))), p(gone(r('一')) + ins(gone(r('加'))) + gone(r('二'))))
  assert.equal(insertsOutside(p(gone(ins(r('加')) + ins(r('又加'), '丙', 3)))), p(ins(gone(r('加'))) + ins(gone(r('又加')), '丙', 3)))
  assert.equal(insertsOutside(p(gone(ins(r('加')), '乙', 2, 'del'))), p(ins(gone(r('加'), '乙', 2, 'del'))))
  const twice = p(gone(ins(r('加')))) + p(gone(r('二') + ins(r('又加'))))
  assert.equal(insertsOutside(twice), p(ins(gone(r('加')))) + p(gone(r('二')) + ins(gone(r('又加')))))
  assert.equal(insertsOutside(insertsOutside(twice)), insertsOutside(twice))
})

test('the insertion is found behind another change, a content control or an author with a > in it', () => {
  const moved = (inner, id = 4) => tag('moveTo', '甲', id) + inner + '</w:moveTo>', del = inner => gone(inner, '丙', 3, 'del')
  const control = inner => `<w:sdt><w:sdtPr><w:id w:val="7"/></w:sdtPr><w:sdtContent>${inner}</w:sdtContent></w:sdt>`
  for (const [xml, wanted] of [
    [gone(r('原') + del(ins(r('加')))), gone(r('原')) + ins(gone(del(r('加'))))],
    [gone(ins(del(r('加')))), ins(gone(del(r('加'))))],
    [del(moved(r('移来'))), moved(del(r('移来')))],
    [gone(moved(r('移来'))), moved(gone(r('移来')))],
    [gone(r('前') + control(ins(r('加'))) + r('后')), gone(r('前')) + control(ins(gone(r('加')))) + gone(r('后'))],
    [gone(ins(r('加'), '甲>丁')), ins(gone(r('加')), '甲>丁')],
  ]) assert.equal(insertsOutside(p(xml)), p(wanted))
  // Nothing in the control was inserted: it goes with the move, whole.
  assert.equal(insertsOutside(p(gone(control(r('原')) + ins(r('加'))))), p(gone(control(r('原'))) + ins(gone(r('加')))))
})

test('everything else stays as it is', () => {
  const box = inner => `<w:r><w:pict><v:textbox><w:txbxContent>${inner}</w:txbxContent></v:textbox></w:pict></w:r>`
  for (const xml of [
    p(ins(gone(r('加')))), p(ins(r('加')) + gone(r('挪'))), p(gone(ins(r('加')), '乙', 2, 'moveTo')),
    p(gone(box(p(ins(r('框里加的')))))),                                                  // the insertion is the text box's own
    p(gone(gone(box(p(ins(r('框里加的')))), '丙', 3, 'del'))),                             // and so it is two changes down
    p(gone(gone(box(p(ins(r('框里加的')))), '丙', 3), '乙', 2, 'del')),
    p(gone(gone(`<w:fldSimple w:instr=" DATE ">${ins(r('加'))}</w:fldSimple>`, '丙', 3, 'del'))),
    `<w:p><w:pPr><w:rPr>${mark('ins', '甲', 1)}${mark('moveFrom', '乙', 2)}</w:rPr></w:pPr>${gone(r('挪'))}</w:p>`,
    p(tag('moveFrom', '乙', 2) + ins(r('加')) + '</w:del>'),                           // not closed the way it was opened
  ]) assert.equal(insertsOutside(xml), xml)
})

test('both keep their authors, also when they have the same one', async () => {
  const body = p(r('前文') + ins(r('段尾加的'), '甲', 5)) + p(gone(ins(r('加')), '甲') + r('后文'))
  const file = await docx(body), xml = await opened(file)
  // The second insertion is told from the one before it, and the move from its insertion.
  const authors = [...xml.matchAll(/<w:(ins|moveFrom) [^>]*w:author="([^"]*)"/g)].map(m => m[1] + ' ' + m[2].length)
  assert.deepEqual(authors, ['ins 1', 'ins 2', 'moveFrom 1'])
  const { bytes, state } = await shapeForEngine(file), back = await restoreFromEngine(bytes, state)
  const saved = await (await JSZip.loadAsync(back)).file('word/document.xml').async('string')
  assert.ok(saved.includes(ins(gone(r('加'), '甲'))))
  assert.doesNotMatch(saved, /[\u2062\u2063\u2064]/)
  assert.match(await opened(await docx(p(gone(ins(r('加')), '甲')))), /<w:ins [^>]*w:author="甲"[^>]*><w:moveFrom [^>]*w:author="甲\u2062"/)
})

test('an insertion moved away is told from the one ending the paragraph before, past the marks of the move', async () => {
  const range = (edge, id, more = '') => `<w:moveFromRange${edge} w:id="${id}"${more}/>`
  const start = range('Start', 9, ' w:author="甲" w:name="move7"'), added = inner => p(r('段一') + ins(r('段尾加的'), '甲', 5) + inner)
  for (const body of [
    added('') + p(start + gone(ins(r('加')), '甲') + range('End', 9) + r('段二')),
    p(start + gone(r('挪')) + ins(r('段尾加的'), '甲', 5) + range('End', 9)) + p(ins(r('加')) + r('段二')),
  ]) {
    const authors = [...(await opened(await docx(body))).matchAll(/<w:ins [^>]*w:author="([^"]*)"/g)].map(m => m[1])
    assert.deepEqual(authors, ['甲', '甲\u2062'])
  }
})
