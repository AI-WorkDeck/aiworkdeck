// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxBoxLook.js without an engine: the forms the engine writes (copied from real exports) and what is made of
// them. The same on the real engine: tests/lowa-e2e/docx-visible-words.mjs.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { looksOf, nameDirections, restoreDirections, restoreLetters, restoreMargins, restorePlace, withoutDirections } from '../../src/utils/docxBoxLook.js'
import { dropDoubled, dropMarks, marksOf, restoreSigns } from '../../src/utils/docxNoteSign.js'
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

const turnedBox = (rot, name = '箭头') => `<w:drawing><wp:docPr id="1" name="${name}"/><wps:wsp><a:xfrm${rot}></a:xfrm>${wsp(' vert="vert270"').slice(9)}</w:drawing>`

test('a box the user has turned back is not written vertical again', () => {
  const named = nameDirections(turnedBox(' rot="5400000"')).replace(' vert="vert270"', '')
  for (const rot of ['', ' rot="0"']) assert.equal(restoreDirections(named.replace(' rot="5400000"', rot)), turnedBox(rot).replace(' vert="vert270"', ''))
})

test('the same letters outside the name of a shape are the user\'s, and boxes beside them keep their direction', async () => {
  const words = '<w:p><w:r><w:t>见 _awdvert_note 与 _awdvert_vert</w:t></w:r></w:p>', boxes = group(wsp(' vert="vert"', '_awdvert_vert270', '甲 _awdvert_note > 乙'))
  const xml = words + boxes + turnedBox(' rot="5400000"'), named = nameDirections(xml)
  assert.equal(named.match(/_awdvert_vert(?:270)?"/g).length, 2)
  assert.equal(restoreDirections(named.replace(/ vert="\w+"/g, '')), xml)
  const shape = '<v:rect id="x_awdvert_vert" ID="框_awdvert_vert270">'
  assert.equal(withoutDirections(words + shape), words + '<v:rect id="x" ID="框">')
  const { copy } = await refusedWithCopy({ bytes: await docx(words + `<w:p><w:r>${nameDirections(boxes)}</w:r></w:p>`) }, { checked: true })
  const kept = await (await JSZip.loadAsync(copy)).file('word/document.xml').async('string')
  assert.ok(kept.includes(words) && kept.includes(boxes), kept)
})

test('a box without a name in its properties gets its direction back', () => {
  const xml = group(wsp(' vert="vert"').replace('<wps:txbx>', '<wps:cNvPr id="9"/><wps:txbx>')), named = nameDirections(xml)
  assert.match(named, /<wps:cNvPr id="9" name="_awdvert_vert"\/>/)
  assert.match(restoreDirections(named.replace(' vert="vert"', '')), /<wps:cNvPr id="9" name=""\/>.*vert="vert"/)
})

/** The milliseconds of processor time `times` calls take: waiting for other programs is not in it, as it is on the clock. */
function cpu(work, xml, times = 1) {
  const from = process.cpuUsage()
  for (let i = 0; i < times; i++) work(xml)
  const { user, system } = process.cpuUsage(from)
  return (user + system) / 1000
}

/** Halfway between 16 and 256, as factors go. */
const LINE = 64

/**
 * How many times as long a text sixteen times as long takes: about 16 where every letter is read once, 256 where the rest is
 * read again from every tag. Four times the length is too little to tell: a text that no longer fits the nearest cache of the
 * processor, or needs more room for the pattern's own notes, costs up to twice as much a letter, which made 4 into 6.5.
 */
function timesAsLong(work, text) {
  const long = text(8000), short = text(500)
  let least = Infinity // the first round is before the patterns are compiled, and the machine adds its own: the best of five
  for (let round = 0; round < 5 && least >= LINE; round++) {
    const once = cpu(work, long)
    // From every one of 8000 tags to the end is at least 288 MB: no processor reads that in a millisecond.
    if (once < 1) return 0
    let times = 1, few
    while ((few = cpu(work, short, times)) < 5) times *= 2
    least = Math.min(least, once / (few / times))
  }
  return least
}

// Broken or odd parts must not hold up opening or saving: the time may grow with the length, not with its square.
{
  const own = 'w:customMarkFollows="1"', reference = `<w:footnoteReference ${own} w:id="2"/>`, old = inner => `<v:group id="g"><w:txbxContent>${inner}</v:group>`
  const looks = new Map([['p:字', [[1, '', '<w:caps/>', '']]], ['box:字', 'vert']]), signs = [restoreSigns, dropDoubled, xml => marksOf(xml, 'footnote'), xml => dropMarks('', xml, 'footnote')]
  const box = [looksOf, nameDirections, withoutDirections, restoreMargins, xml => restoreDirections(xml, looks), xml => restoreLetters(xml, looks), xml => restorePlace(xml, looks)]
  for (const [what, text, all] of [
    ['spaces in a run', n => own + '<w:r>' + ' '.repeat(n * 10) + 'X', signs],
    ['spaces in a paragraph', n => old('<w:p><w:t>字</w:t><w:r>' + ' '.repeat(n * 10) + 'X'), box],
    ['open marks', n => ('<w:r>' + reference).repeat(n), signs],
    ['open runs', n => own + '<w:r><w:rPr>'.repeat(n), signs],
    ['open runs in a group', n => old('<w:p><w:t>字</w:t>' + '<w:r><w:rPr>'.repeat(n)), box],
    ['open references', n => own + '<w:r '.repeat(n) + '<w:r><w:footnoteReference '.repeat(n), signs],
    ['open copies', n => '<v:group>' + '<mc:Fallback>'.repeat(n) + '</v:group>', box],
    ['open groups', n => '<v:group '.repeat(n), box],
    ['open names', n => ' vert="<w:drawing><wpg:wgp>' + '<wp:docPr '.repeat(n) + '<wps:cNvPr '.repeat(n) + '_awdvert_vert', box],
    ['open properties', n => ' vert="_awdvert_<w:drawing>' + '<wps:bodyPr '.repeat(n) + '<a:xfrm '.repeat(n), box],
    ['open boxes', n => ' vert="_awdvert_' + '<w:drawing><wps:wsp>'.repeat(n), box],
  ]) test(`long stretches of spaces and tags left open take time in proportion: ${what}`, () => {
    for (const [i, work] of all.entries()) {
      const longer = timesAsLong(work, text)
      assert.ok(longer < LINE, `${what}, ${i}: ${longer.toFixed(0)} times as long for 16 times the text`)
    }
  })
}

const run = (inner, properties = '') => `<w:r>${properties && `<w:rPr>${properties}</w:rPr>`}${inner}</w:r>`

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
