// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import JSZip from 'jszip'
import { holdFieldText, releaseFieldText, holdFields } from '../../src/utils/docxFieldText.js'
import { guardDocxExport, readDocxBaseline, INVALID_DOCX } from '../../src/utils/docxSaveGuard.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const run = x => `<w:r><w:rPr><w:b/></w:rPr>${x}</w:r>`
const mark = kind => run(`<w:fldChar w:fldCharType="${kind}"/>`)
const code = x => run(`<w:instrText xml:space="preserve">${x}</w:instrText>`)
const text = x => run(`<w:t xml:space="preserve">${x}</w:t>`)
const field = (c, shown) => mark('begin') + code(c) + mark('separate') + (shown.startsWith('<') ? shown : text(shown)) + mark('end')
const part = body => `<w:document xmlns:w="${W}"><w:body><w:p>${body}</w:p></w:body></w:document>`
const codes = xml => [...xml.matchAll(/<w:(?:instrText|delInstrText)[^>]*>([^<]*)</g)].map(m => m[1])
const words = xml => [...xml.matchAll(/<w:t(?: [^>]*)?>([^<]*)</g)].map(m => m[1]).join('')
// What Writer writes for a field it does not know: code trimmed, one run, always a result part.
const asWriterSaves = xml => xml.replace(/(<w:instrText[^>]*>)\s*(ADDIN [^<]*?)\s*</g, '$1$2<')
  .replace(/(ADDIN awdw [^<]*<\/w:instrText><\/w:r>)/g, '$1<w:r><w:fldChar w:fldCharType="separate"/></w:r>')
const roundtrip = xml => releaseFieldText(asWriterSaves(holdFieldText(xml, 'word/document.xml')))

for (const c of [' =SUM(LEFT) \\# "¥#,##0.00" ', ' =A1*1,5 ', ' STYLEREF 1 \\* MERGEFORMAT ', ' STYLEREF "标题 1" ', ' DOCVARIABLE v1 ', ' DATE \\@ "yyyy年M月d日" ', ' TITLE ', ' IF 1 = 1 "是" "否" ', ' QUOTE "甲" ', ' 书签名 ']) {
  test(`a field that Writer would recompute keeps its words and its code: ${c.trim()}`, () => {
    const xml = part(text('前') + field(c.replaceAll('"', '&quot;'), '原来的字') + text('后'))
    const held = holdFieldText(xml, 'word/document.xml')
    assert.equal(codes(held)[0], ' ADDIN awd' + c.replaceAll('"', '&quot;'))
    assert.equal(words(held), '前原来的字后')
    assert.equal(codes(roundtrip(xml))[0], c.replaceAll('"', '&quot;').trim())
  })
}

test('a simple field is held through its attribute', () => {
  const held = holdFieldText(part(`<w:fldSimple w:instr=" =SUM(ABOVE) ">${text('18')}</w:fldSimple>`), 'word/document.xml')
  assert.match(held, /<w:fldSimple w:instr=" ADDIN awd =SUM\(ABOVE\) ">/)
})

test('page numbers, references, captions, links, tables of contents and form fields stay live', () => {
  for (const c of ['PAGE', 'NUMPAGES', 'SECTIONPAGES', 'REF _Ref1 \\h', 'PAGEREF _Toc1 \\h', 'NOTEREF _Ref2', 'SEQ 图 \\* ARABIC', 'HYPERLINK "https://a.test"', 'TOC \\o "1-3"', 'INDEX', 'FORMTEXT', 'FORMDROPDOWN', 'ADDIN ZOTERO_ITEM x']) {
    const xml = part(field(` ${c.replaceAll('"', '&quot;')} `, '1') + `<w:fldSimple w:instr=" ${c.replaceAll('"', '&quot;')} ">${text('1')}</w:fldSimple>`)
    assert.equal(holdFieldText(xml, 'word/document.xml'), xml, c)
  }
})

test('a comment holds page numbers and references too: Writer drops the field and its words there', () => {
  const xml = part(field(' PAGE ', '3'))
  assert.equal(codes(holdFieldText(xml, 'word/comments.xml'))[0], ' ADDIN awd PAGE ')
})

test('a reference whose words span paragraphs is held: Writer would join them into one line', () => {
  const xml = part(field(' REF 条款 \\h ', text('第一') + '</w:p><w:p>' + text('第二')))
  assert.equal(codes(holdFieldText(xml, 'word/document.xml'))[0], ' ADDIN awd REF 条款 \\h ')
})

test('a code split over runs is recognised by its whole name and marked once', () => {
  const xml = part(mark('begin') + code(' STYL') + code('EREF 1 ') + mark('separate') + text('第一章') + mark('end'))
  assert.deepEqual(codes(holdFieldText(xml, 'word/document.xml')), [' ADDIN awd STYL', 'EREF 1 '])
  const page = part(mark('begin') + code(' PA') + code('GE ') + mark('separate') + text('1') + mark('end'))
  assert.equal(holdFieldText(page, 'word/document.xml'), page)
})

test('a code with fields inside comes back exactly, with formats and inner results', () => {
  const inside = code(' IF ') + field(' DOCPROPERTY 客户 ', '甲&amp;乙') + code(' = &quot;甲&quot; &quot;是&quot; &quot;否&quot; ')
  const xml = part(text('前') + mark('begin') + inside + mark('separate') + text('原字') + mark('end') + text('后'))
  const held = holdFieldText(xml, 'word/document.xml')
  assert.equal(codes(held).length, 1)
  assert.equal(words(held), '前原字后')
  const back = roundtrip(xml)
  assert.ok(back.includes(inside), back)
  assert.equal(words(back), words(xml))
})

test('SET and ASK stay invisible and come back whole, bookmark included', () => {
  const inside = code(' SET 甲方 &quot;某公司&quot; ') + mark('separate') + '<w:bookmarkStart w:id="3" w:name="甲方"/>' + text('某公司') + '<w:bookmarkEnd w:id="3"/>'
  const xml = part(text('前') + mark('begin') + inside + mark('end') + text('后'))
  const held = holdFieldText(xml, 'word/document.xml')
  assert.equal(words(held), '前后')
  const back = roundtrip(xml)
  assert.equal(words(back), '前某公司后')
  assert.equal(back.match(/w:fldCharType="separate"/g).length, 1)
  assert.equal(back.match(/<w:bookmark(?:Start|End) w:id="(\d+)"/g).length, 2)
  assert.ok(!/w:id="3"/.test(back), 'the number must not meet one that Writer handed out')
  // Opened and saved again: the same numbers.
  assert.equal(roundtrip(back), back)
})

test('a held field that was deleted with tracked changes comes back in deletion elements', () => {
  const inside = code(' IF ') + field(' DOCPROPERTY 客户 ', '甲') + code(' = 1 2 3 ')
  const held = holdFieldText(part(mark('begin') + inside + mark('separate') + text('原字') + mark('end')), 'word/document.xml')
  const back = releaseFieldText(asWriterSaves(held).replace(/(<\/?w:)instrText/g, '$1delInstrText').replace(/(<\/?w:)t(?=[ >])/g, '$1delText'))
  assert.ok(!/<w:(?:t|instrText)[ >]/.test(back))
  assert.equal(codes(back).length, 3)
})

test('codes that cannot be carried as one piece are left as they are', () => {
  const xml = part(mark('begin') + code(' IF ') + '</w:p></w:tc><w:tc><w:p>' + field(' DATE ', '1') + mark('separate') + text('字') + mark('end'))
  assert.equal(holdFieldText(xml, 'word/document.xml'), xml)
  const picture = part(field(' INCLUDEPICTURE &quot;a.png&quot; ', run('<w:drawing/>')))
  assert.equal(holdFieldText(picture, 'word/document.xml'), picture)
})

// Writer drops the lock of every field.
const locked = c => `<w:r><w:fldChar w:fldCharType="begin" w:fldLock="1"/></w:r>${code(c)}`
const asWriterLocks = xml => asWriterSaves(xml).replace(/ w:fldLock="[^"]*"/g, '')
const locks = xml => [...xml.matchAll(/<w:(?:fldChar|fldSimple)[^>]*w:fldLock="true"[^>]*>/g)].length
for (const [name, inside, shown] of [
  ['a date', ' DATE \\@ &quot;yyyy&quot; ', text('2020')],
  ['a reference, which stays live without the lock', ' REF 条款 \\h ', text('第一条')],
  ['a code with fields inside', ' IF ', null],
  ['a field that shows nothing', ' SET 甲 乙 ', text('乙')],
]) test(`a locked field keeps its lock: ${name}`, () => {
  const xml = part(field(' TITLE ', '前') + locked(inside) + (shown ? '' : field(' PAGE ', '1') + code(' = 1 2 3 ')) + mark('separate') + (shown || text('字')) + mark('end') + field(' TITLE ', '后'))
  const back = releaseFieldText(asWriterLocks(holdFieldText(xml, 'word/document.xml')))
  assert.equal(locks(back), 1)
  assert.match(back, new RegExp(`w:fldLock="true"[^>]*></w:r><w:r><w:rPr><w:b/></w:rPr><w:instrText[^>]*>\\s*${inside.trim().split(' ')[0]}`))
  assert.ok(!back.includes('ADDIN'))
  assert.equal(words(back), words(xml))
})

test('a locked simple field keeps its lock, once', () => {
  const xml = part(`<w:fldSimple w:instr=" DATE " w:fldLock="true">${text('2020')}</w:fldSimple>`)
  const held = holdFieldText(xml, 'word/document.xml')
  for (const engine of [held, held.replace(' w:fldLock="true"', '')]) assert.equal(locks(releaseFieldText(engine)), 1)
  assert.equal(releaseFieldText(held), xml)
})

test('the lock goes to the field the code belongs to where Writer has begun the next one early', () => {
  const back = releaseFieldText(part(mark('begin') + mark('begin') + code('ADDIN awdl DATE ') + mark('separate') + text('2020') + mark('end') + code('PAGE') + mark('separate') + text('1') + mark('end')))
  assert.ok(back.indexOf('w:fldLock') < back.indexOf('fldCharType="begin"') + 40)
  assert.equal(locks(back), 1)
})

const noResult = (...codes) => mark('begin') + codes.map(code).join('') + mark('end')
for (const [name, codes, shown] of [
  ['a circled number, as Word splits it', ['eq \\o\\ac(○,', '3', ')'], '③'],
  ['a circled number over twenty', ['eq \\o\\ac(○,21)'], '○21'],
  ['a character in a square', ['eq \\o\\ac(□,甲)'], '□甲'],
  ['a fraction', [' EQ \\f(1,2) '], '1/2'],
  ['a root', [' EQ \\r(3,x) '], '3√x'],
  ['a boxed word', [' EQ \\x(方框) '], '方框'],
  ['raised and lowered text', ['eq \\o(\\s\\up 12(甲方),\\s\\do 4(乙方公司名))'], '甲方乙方公司名'],
  ['brackets, a list separator and an escaped sign', ['EQ \\b\\lc\\[\\rc\\](\\f(a&amp;b;2)\\,c)'], '(a&amp;b/2,c)'],
]) test(`an equation Word stores no result for is shown and saved as it was: ${name}`, () => {
  const xml = part(text('前') + noResult(...codes) + text('后'))
  const held = holdFieldText(xml, 'word/document.xml')
  assert.equal(words(held), `前${shown}后`)
  assert.equal(releaseFieldText(asWriterLocks(held)), xml)
})

test('a symbol without a result is shown and saved as it was, also when Writer returns a letter for it', () => {
  for (const c of ['SYMBOL 211 \\f &quot;Symbol&quot;', '\\SYMBOL 94 \\f &quot;Symbol&quot; \\s 12']) {
    const xml = part(text('前') + noResult(c) + text('后')), held = holdFieldText(xml, 'word/document.xml')
    const [sym, char] = held.match(/<w:sym w:font="Symbol" w:char="(F0[0-9A-F]{2})"\/>/)
    assert.equal(releaseFieldText(held), xml)
    assert.equal(releaseFieldText(held.replace(sym, `<w:t>${String.fromCharCode(parseInt(char, 16))}</w:t>`)), xml)
    assert.ok(words(releaseFieldText(held.replace(sym, '<w:t>改</w:t>'))).includes('改'))
  }
})

test('a result made for an equation that the user changed is kept, code and words', () => {
  const xml = part(text('前') + noResult('eq \\o\\ac(○,', '3', ')') + text('后')), held = holdFieldText(xml, 'word/document.xml')
  for (const [from, to, want] of [['③', '③④', '前③④后'], ['③', '', '前后']]) {
    const back = releaseFieldText(held.replace(from, to))
    assert.equal(words(back), want)
    assert.equal(codes(back).join(''), 'eq \\o\\ac(○,3)')
    assert.equal(back.match(/"separate"/g).length, 1)
  }
  // Only the characters deleted with tracked changes: that stays a deletion.
  assert.ok(releaseFieldText(held.replace(/<w:t [^>]*>③<\/w:t>/, '<w:delText>③</w:delText>')).includes('<w:delText>③'))
})

test('an equation deleted with tracked changes comes back as a deletion', () => {
  const held = holdFieldText(part(noResult('eq \\o\\ac(○,3)')), 'word/document.xml')
  const back = releaseFieldText(held.replace(/(<\/?w:)instrText/g, '$1delInstrText').replace(/(<\/?w:)t(?=[ >])/g, '$1delText'))
  assert.equal(back, part(noResult('eq \\o\\ac(○,3)')).replace(/(<\/?w:)instrText/g, '$1delInstrText'))
})

test('an equation without characters, or one not understood, stays invisible and is saved as it was', () => {
  for (const inside of [code('EQ \\f(1,2'), code('EQ \\d\\fo10()'), code('EQ \\x(') + field(' PAGE ', '1') + code(')')]) {
    const xml = part(text('前') + mark('begin') + inside + mark('end') + text('后')), held = holdFieldText(xml, 'word/document.xml')
    assert.equal(words(held), '前后')
    assert.equal(releaseFieldText(asWriterLocks(held)), xml)
  }
})

test('fields without a result that Writer would drop or write with another code are saved as they were', () => {
  for (const c of [' AUTONUM ', ' AUTONUMLGL \\e ', ' AUTONUMOUT ', ' IF 1 = 1 &quot;甲&quot; &quot;乙&quot; ', ' MERGEREC ', ' NEXT ', ' NEXTIF 1 = 1 ', ' SKIPIF 1 = 1 ', ' INCLUDEPICTURE &quot;a.png&quot; ']) {
    const xml = part(text('前') + noResult(c) + text('后')), held = holdFieldText(xml, 'word/document.xml')
    assert.deepEqual(codes(held).map(c => c.trim().slice(0, 11)), ['ADDIN awdw '], c)
    assert.equal(words(held), '前后')
    assert.equal(releaseFieldText(asWriterLocks(held)), xml)
  }
})

test('equations and symbols as Word 16 writes them, with an empty result, are shown and saved as they were', () => {
  const word = (...codes) => mark('begin') + codes.map(code).join('') + mark('separate') + mark('end')
  for (const [codes, shown] of [[[' EQ \\f(1,2) '], '1/2'], [[' EQ \\r(3,x) '], '3√x'], [[' EQ \\x(', '方框', ') '], '方框'], [[' EQ \\f(1,2) \\* MERGEFORMAT '], '1/2']]) {
    const xml = part(text('前') + word(...codes) + text('后')), held = holdFieldText(xml, 'word/document.xml')
    assert.equal(words(held), `前${shown}后`)
    assert.equal(releaseFieldText(asWriterLocks(held)), xml)
  }
  const xml = part(text('前') + word(' SYMBOL 94 \\f &quot;Symbol&quot; ') + text('后')), held = holdFieldText(xml, 'word/document.xml')
  assert.ok(held.includes('w:char="F05E"'))
  assert.equal(releaseFieldText(asWriterLocks(held)), xml)
})

test('phonetic guides and other names stay as they are', () => {
  for (const c of ['EQ \\* jc0 \\* &quot;Font:宋体&quot; \\* hps10 \\o\\ad(\\s\\up 9(yī),一)', 'EQUAL (1)']) {
    const xml = part(noResult(c))
    assert.equal(holdFieldText(xml, 'word/document.xml'), xml, c)
  }
})

test('the switches of a symbol Word knows are read, and a symbol with any other is saved as it was', () => {
  const ends = [mark('end'), mark('separate') + mark('end')]
  for (const end of ends) {
    for (const c of ['SYMBOL 94 \\f &quot;Symbol&quot; \\h', 'SYMBOL 94 \\f &quot;Symbol&quot; \\s 10.5', 'SYMBOL 94 \\s 12 \\f &quot;Symbol&quot;', 'SYMBOL 94 \\f Symbol', 'SYMBOL 0x5E \\f Symbol\\h', ' symbol 94 \\f &quot;Symbol&quot; \\s 10.5 \\h \\* MERGEFORMAT ']) {
      const xml = part(text('前') + mark('begin') + code(c) + end + text('后')), held = holdFieldText(xml, 'word/document.xml')
      assert.ok(held.includes('<w:sym w:font="Symbol" w:char="F05E"/>'), c)
      assert.equal(releaseFieldText(asWriterLocks(held)), xml, c)
    }
    for (const c of ['SYMBOL 9746 \\u \\f &quot;MS Gothic&quot;', '\\SYMBOL 94', 'SYMBOL 94 \\a', 'SYMBOL 94 \\f &quot;Symbol&quot; \\k', 'SYMBOL A \\f &quot;Symbol&quot;']) {
      const xml = part(text('前') + mark('begin') + code(c) + end + text('后')), held = holdFieldText(xml, 'word/document.xml')
      assert.match(codes(held).join(), /^ ADDIN awdw /, c)
      assert.equal(words(held), '前后')
      assert.equal(releaseFieldText(asWriterLocks(held)), xml, c)
    }
  }
})

test('a simple field without a result is saved with its code and its lock', () => {
  for (const [c, shown] of [[' EQ \\f(1,2) ', '1/2'], [' SYMBOL 9746 \\u ', ''], [' MERGEREC ', ''], [' AUTONUM ', ''], [' SET 甲 乙 ', ''], ['IF 1 = 1 &quot;是&quot; &quot;否&quot;', '']]) {
    for (const lock of ['', ' w:fldLock="true"']) for (const rest of ['/>', '></w:fldSimple>', '><w:r><w:rPr><w:b/></w:rPr></w:r></w:fldSimple>', '><w:r><w:t></w:t></w:r></w:fldSimple>']) {
      const held = holdFieldText(part(text('前') + `<w:fldSimple w:instr="${c}"${lock}${rest}` + text('后')), 'word/document.xml')
      assert.equal(words(held), `前${shown}后`, c + rest)
      const back = releaseFieldText(asWriterLocks(held))
      assert.deepEqual(codes(back), [c])
      assert.equal(locks(back), lock ? 1 : 0)
      assert.equal(words(back), '前后')
      assert.ok(back.indexOf('前') < back.indexOf('"begin"') && back.indexOf('"end"') < back.indexOf('后'))
    }
  }
  for (const xml of [part(`<w:fldSimple w:instr=" PAGE "/>`), part(`<w:fldSimple w:instr=" EQ \\* jc2 \\o(甲) "/>`)]) assert.equal(holdFieldText(xml, 'word/document.xml'), xml)
})

// How Writer writes a field that opens a link: it begins before the link. And one inside a revision: only its words are in there.
const RUN = String.raw`<w:r><w:rPr><w:b/></w:rPr>(?:(?!</w:r>)[\s\S])*</w:r>`
const asWriterLinks = xml => asWriterSaves(xml).replaceAll('</w:instrText><w:fldChar', `</w:instrText></w:r>${mark('separate')}<w:r><w:rPr><w:b/></w:rPr><w:fldChar`).replace(new RegExp(String.raw`(<w:hyperlink [^>]*>)(${RUN}<w:r>(?:(?!</w:r>)[\s\S])*instrText(?:(?!</w:r>)[\s\S])*</w:r>|${RUN}${RUN})`), '$2$1<w:r></w:r>')
const asWriterRevises = xml => asWriterSaves(xml).replace(/<w:(ins|del) [^>]*>(?:(?!<\/w:\1>)[\s\S])*<\/w:\1>/, all => {
  const [, open, , inside] = all.match(/^(<w:(ins|del) [^>]*>)([\s\S]*)<\/w:\2>$/), close = open.startsWith('<w:ins') ? '</w:ins>' : '</w:del>'
  return inside.replaceAll('delInstrText', 'instrText').replace(/<w:r>(?:(?!<\/w:r>)[\s\S])*<w:(?:t|delText|sym)\b(?:(?!<\/w:r>)[\s\S])*<\/w:r>/g, '<w:r></w:r>' + open + '$&' + close + '<w:r></w:r>')
})
const inDeletion = xml => xml.replace(/(<\/?w:)t(?=[\s>])/g, '$1delText').replace(/(<\/?w:)instrText/g, '$1delInstrText')
const change = (kind, xml) => `<w:${kind} w:id="7" w:author="甲" w:date="2026-01-01T00:00:00Z">${kind === 'del' ? inDeletion(xml) : xml}</w:${kind}>`
const tidy = xml => xml.replace(/<w:r>(?:<w:rPr><w:b\/><\/w:rPr>)?<\/w:r>/g, '')
const WITHOUT = { equation: ' EQ \\f(1,2) ', symbol: ' SYMBOL 94 \\f &quot;Symbol&quot; ', 'other symbol': ' SYMBOL 94 \\u \\f &quot;Symbol&quot; ', number: ' AUTONUM ', record: ' MERGEREC ' }

test('a field without a result that opens a link goes back into the link', () => {
  for (const [name, c] of Object.entries(WITHOUT)) for (const tail of ['', text('条'), noResult(c) + text('条')]) {
    const xml = part(text('前') + `<w:hyperlink w:anchor="_R5">${noResult(c)}${tail}</w:hyperlink>`)
    const written = asWriterLinks(holdFieldText(xml, 'word/document.xml'))
    assert.match(written, /ADDIN awd[^<]*<\/w:instrText><\/w:r><w:hyperlink/, 'the shape Writer writes')
    assert.equal(tidy(releaseFieldText(written)), xml, name)
  }
  const dated = part(`<w:hyperlink w:anchor="_R5">${field('DATE', '2019')}${text('条')}</w:hyperlink>`)
  assert.equal(tidy(releaseFieldText(asWriterLinks(holdFieldText(dated, 'word/document.xml')))), dated)
})

test('a field that is not held and opens a link goes back into the link too', () => {
  const rest = mark('separate') + text('1') + mark('end') + text('条') + '</w:hyperlink>', link = '<w:hyperlink w:anchor="_R5">'
  for (const c of ['SECTION', 'ADDIN EN.CITE']) assert.equal(releaseFieldText(part(mark('begin') + code(c) + link + rest)), part(link + mark('begin') + code(c) + rest))
})

test('a field that ends behind the link it is written around stays where it is', () => {
  const xml = part(mark('begin') + code('DATE') + '<w:hyperlink w:anchor="_R5">' + mark('separate') + text('2019') + '</w:hyperlink>' + mark('end'))
  assert.equal(roundtrip(xml), xml)
})

test('a field without a result inside a deletion or an insertion of the file stays inside', () => {
  for (const kind of ['del', 'ins']) for (const [name, c] of Object.entries(WITHOUT)) {
    const xml = part(text('前') + change(kind, noResult(c)) + text('后'))
    const written = asWriterRevises(holdFieldText(xml, 'word/document.xml'))
    assert.match(written, /ADDIN awdq[^<]*<\/w:instrText>/, 'the shape Writer writes')
    assert.equal(tidy(releaseFieldText(written)), xml, `${kind} ${name}`)
  }
  const goto = part(change('del', field('GOTOBUTTON a b', '甲')))
  assert.equal(tidy(releaseFieldText(asWriterRevises(holdFieldText(goto, 'word/document.xml')))), goto)
})

test('a deleted field in a link goes back into both', () => {
  const xml = part(`<w:hyperlink w:anchor="_R5">${change('del', noResult(WITHOUT.equation))}${change('del', text('条'))}</w:hyperlink>`)
  const written = asWriterRevises(holdFieldText(xml, 'word/document.xml')).replace(new RegExp(`(<w:hyperlink [^>]*>)(${RUN}<w:r>(?:(?!</w:r>)[\\s\\S])*</w:r>|${RUN}${RUN})`), '$2$1')
  assert.match(written, /ADDIN awdq[^<]*<\/w:instrText><\/w:r><w:hyperlink/)
  assert.equal(tidy(releaseFieldText(written)), xml)
})

test('resolving the revision of a field without a result takes it away or leaves it as a normal one', () => {
  for (const [name, c] of Object.entries(WITHOUT)) for (const kind of ['del', 'ins']) {
    const written = asWriterRevises(holdFieldText(part(text('前') + change(kind, noResult(c)) + text('后')), 'word/document.xml'))
    const gone = written.replace(/<w:(ins|del) [\s\S]*?<\/w:\1>/, ''), stays = written.replace(/<\/?w:(?:ins|del)(?: [^>]*)?>/g, '').replaceAll('delText', 't')
    assert.equal(tidy(releaseFieldText(gone)), part(text('前') + text('后')), `${kind} ${name} gone`)
    assert.equal(tidy(releaseFieldText(stays)), part(text('前') + noResult(c) + text('后')), `${kind} ${name} stays`)
  }
})

test('a field inserted and deleted again gets no result: Writer writes those words as if they had never been deleted', () => {
  const twice = `<w:ins w:id="8" w:author="甲" w:date="2026-01-01T00:00:00Z">${change('del', noResult(WITHOUT.equation))}</w:ins>`
  assert.equal(holdFieldText(part(twice), 'word/document.xml'), part(twice))
})

test('a comment gets no result for a field without one, as Writer keeps only the words of comments', () => {
  for (const c of ['EQ \\f(1,2)', 'SYMBOL 94 \\f &quot;Symbol&quot;', 'SYMBOL 94', 'AUTONUM']) {
    for (const xml of [part(noResult(c)), part(`<w:fldSimple w:instr="${c}"/>`)]) assert.equal(holdFieldText(xml, 'word/comments.xml'), xml)
  }
})

const types = '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>'
async function docx(parts) {
  const zip = new JSZip().file('[Content_Types].xml', types)
  for (const [name, value] of Object.entries({ 'word/document.xml': part(text('字')), ...parts })) zip.file(name, value)
  return zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
}
const read = async (bytes, name = 'word/document.xml') => (await JSZip.loadAsync(bytes)).file(name).async('string')

test('files without such fields, and other formats, are handed over untouched', async () => {
  const plain = await docx({}), sheet = await new JSZip().file('xl/workbook.xml', '<a/>').generateAsync({ type: 'uint8array' }), old = Uint8Array.from([0xd0, 0xcf, 0x11])
  for (const bytes of [plain, sheet, old]) assert.equal(await holdFields(bytes), bytes)
})

test('every part is held on opening and released on saving; other parts keep their content', async () => {
  const names = ['word/document.xml', 'word/header1.xml', 'word/footer2.xml', 'word/footnotes.xml', 'word/endnotes.xml', 'word/comments.xml']
  const image = Uint8Array.from({ length: 5000 }, (_, i) => i * 7)
  const bytes = await docx({ ...Object.fromEntries(names.map(n => [n, part(field(' =SUM(LEFT) ', '18'))])), 'word/media/image1.png': image })
  const held = await holdFields(bytes)
  for (const name of names) assert.match(await read(held, name), /> ADDIN awd =SUM/)
  const saved = await guardDocxExport({ success: true, bytes: held, editGen: 4 })
  assert.equal(saved.editGen, 4)
  assert.equal(saved.size, saved.bytes.length)
  for (const name of names) assert.ok(!(await read(saved.bytes, name)).includes('awd'), name)
  assert.deepEqual(await (await JSZip.loadAsync(saved.bytes)).file('word/media/image1.png').async('uint8array'), image)
  assert.ok(saved.bytes.length < bytes.length * 1.2, 'compressed as before')
})

test('the marks are taken off even when the XML check has no time left', async () => {
  const held = await holdFields(await docx({ 'word/document.xml': part(field(' DATE ', '旧')) }))
  const saved = await guardDocxExport({ success: true, bytes: held }, { budgetMs: 0, log() {} })
  assert.deepEqual(codes(await read(saved.bytes)), [' DATE '])
})

// Codes are often written without a space in front; the mark must come off all the same.
const bare = {
  'complex field': field('DATE \\@ &quot;yyyy&quot;', '2019'),
  'code in two pieces': mark('begin') + code('STYLE') + code('REF 9') + mark('separate') + text('第一章') + mark('end'),
  'first piece empty': mark('begin') + code('') + code('TITLE') + mark('separate') + text('原标题') + mark('end'),
  'first piece only spaces': mark('begin') + code('  ') + code('TITLE') + mark('separate') + text('原标题') + mark('end'),
  'first piece empty, closed at once': mark('begin') + run('<w:instrText/>') + code('TITLE') + mark('separate') + text('原标题') + mark('end'),
  'fldSimple': `<w:fldSimple w:instr="AUTHOR">${text('某律师')}</w:fldSimple>`,
  'tracked insertion': `<w:ins w:id="1" w:author="a">${field('TITLE', '原标题')}</w:ins>`,
  'tracked deletion': `<w:del w:id="1" w:author="a">${field('TITLE', '原标题').replace(/(<\/?w:)instrText/g, '$1delInstrText').replace(/(<\/?w:)t(?=[ >])/g, '$1delText')}</w:del>`,
  'fields inside the code': mark('begin') + code('IF ') + field('PAGE', '1') + code(' = 1 2 3') + mark('separate') + text('原字') + mark('end'),
}
for (const [name, body] of Object.entries(bare)) test('no mark stays in the saved file when the code has no space in front: ' + name, async () => {
  const xml = part(text('前') + body + text('后')), parts = ['word/document.xml', 'word/header1.xml', 'word/footer1.xml', 'word/footnotes.xml']
  const held = await holdFields(await docx(Object.fromEntries(parts.map(n => [n, xml]))))
  for (const n of parts) assert.match(await read(held, n), /ADDIN awdx? /, n)
  const zip = await JSZip.loadAsync(held)
  for (const n of parts) zip.file(n, asWriterSaves(await read(held, n)))
  const saved = await guardDocxExport({ success: true, bytes: await zip.generateAsync({ type: 'uint8array' }) })
  assert.equal(saved.success, true)
  const plain = value => value.replace(/<w:instrText\/>/g, '<w:instrText></w:instrText>').replace(/(<w:instrText[^>]*>)\s+/g, '$1')
  for (const n of parts) assert.equal(plain(await read(saved.bytes, n)), plain(xml), n)
})

test('a save that would leave a mark in the file is refused', async () => {
  for (const left of [field('ADDIN awdTITLE', '旧'), field('ADDIN  awd TITLE', '旧').replace('ADDIN  awd', 'ADDIN\nawd'), `<w:fldSimple w:instr="ADDIN awdTITLE">${text('旧')}</w:fldSimple>`]) {
    const result = await guardDocxExport({ success: true, bytes: await docx({ 'word/header1.xml': part(left) }) }, { log() {} })
    assert.deepEqual([result.code, result.bytes], [INVALID_DOCX, undefined], left)
  }
  const words = await docx({ 'word/document.xml': part(text('说明：ADDIN awd 是一个词')) })
  assert.equal((await guardDocxExport({ success: true, bytes: words })).success, true, 'the same words in the text are no mark')
})

// The check stops only what this save lost, never a way of writing the opened file already had.
const inLink = body => `<w:hyperlink w:anchor="a">${body}</w:hyperlink>`
const already = {
  'a link that starts with a field in a field': inLink(mark('begin') + field(' QUOTE 1 ', '1') + mark('separate') + text('原标题') + mark('end') + text('条')),
  'words in the code of a link': inLink(mark('begin') + text('丢失的字') + code(' PAGE ') + mark('separate') + text('1') + mark('end')),
  'words in the code outside a link': mark('begin') + code(' MACROBUTTON x ') + text('双击填写') + mark('end'),
}
for (const [name, body] of Object.entries(already)) test('a file that came this way can be saved, new damage in it cannot: ' + name, async () => {
  const bytes = await docx({ 'word/document.xml': part(body) }), baseline = await readDocxBaseline(bytes), options = { baseline, log() {} }
  assert.equal((await guardDocxExport({ success: true, bytes }, options)).success, true)
  const lost = mark('begin') + code(' DATE ') + text('新丢的字') + mark('separate') + text('1') + mark('end')
  assert.equal((await guardDocxExport({ success: true, bytes: await docx({ 'word/document.xml': part(body + lost) }) }, options)).code, INVALID_DOCX)
  if (name.includes('in a field')) return
  const again = await guardDocxExport({ success: true, bytes: await docx({ 'word/document.xml': part(body + body.replace('w:anchor="a"', 'w:anchor="b"')) }) }, options)
  // The same words lost once more: refused, or put back where the repair knows how.
  if (name.includes('outside')) assert.equal(again.code, INVALID_DOCX)
  else assert.equal((await read(again.bytes)).match(/fldCharType="end"\/><\/w:r><w:r><w:rPr><w:b\/><\/w:rPr><w:t [^>]*>丢失的字/g)?.length, 2)
})
test('a field that starts with a field outside a link is a normal code, whatever is known of the opened file', async () => {
  const bytes = await docx({ 'word/document.xml': part(mark('begin') + field(' QUOTE 1 ', '1') + mark('separate') + text('原标题') + mark('end')) })
  for (const baseline of [new Set(), null]) assert.equal((await guardDocxExport({ success: true, bytes }, { baseline, log() {} })).success, true)
})

test('a carried code that no longer reads back refuses the save', async () => {
  const bytes = await docx({ 'word/document.xml': part(field(' ADDIN awdx %% ', '旧')) })
  assert.equal((await guardDocxExport({ success: true, bytes }, { log() {} })).code, INVALID_DOCX)
})

test('the relay hands the editor held bytes for opening, comparing and merging', async () => {
  const bytes = await docx({ 'word/document.xml': part(field(' DATE ', '旧')) })
  const sent = [], listeners = []
  const relay = createRelayExecutor({ send: m => { sent.push(m) }, subscribe: cb => { listeners.push(cb); return () => {} } })
  const calls = [relay.executeCommand('load_document', { name: 'a.docx', bytes }),
    relay.executeCommand('build_comparison_document', { baseBytes: bytes, revisedBytes: bytes }),
    relay.executeCommand('build_merge_draft', { baseBytes: bytes, otherBytes: bytes, mainBytes: bytes }), relay.executeCommand('insert_at_cursor', { text: '字' })]
  for (let i = 0; i < 100 && sent.length < 4; i++) await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(sent.map(m => m.action), ['load_document', 'build_comparison_document', 'build_merge_draft', 'insert_at_cursor'], 'in the order they were asked for')
  for (const { params } of sent) for (const [key, value] of Object.entries(params)) if (/bytes$/i.test(key)) assert.match(await read(value), /ADDIN awd DATE/, key)
  assert.match(await read(bytes), /> DATE </, 'the caller keeps its own bytes')
  relay.dispose()
  await Promise.all(calls)
})

test('the relay tells the editor which numbers of the files it must not count', async () => {
  const chapters = await docx({ 'word/document.xml': part(field(' SEQ 图 \\* ARABIC \\s 1 ', '1')), 'word/footnotes.xml': part(field(' SEQ Table \\* CHINESENUM3 ', '一')).replaceAll('w:document', 'w:footnotes') })
  const plain = await docx({ 'word/document.xml': part(field(' SEQ 图 \\* ARABIC ', '1')) }), sent = []
  const relay = createRelayExecutor({ send: m => { sent.push(m) }, subscribe: () => () => {} })
  const calls = [relay.executeCommand('load_document', { bytes: chapters }), relay.executeCommand('load_document', { bytes: plain }),
    relay.executeCommand('build_comparison_document', { baseBytes: plain, revisedBytes: chapters }), relay.executeCommand('load_document', { name: 'blank' })]
  for (let i = 0; i < 100 && sent.length < 4; i++) await new Promise(r => setTimeout(r, 10))
  relay.dispose()
  await Promise.all(calls)
  assert.deepEqual(sent.map(m => m.params.fixedNumbers), [['图', 'table'], [], ['图', 'table'], undefined])
})

test('the relay gives the fields back whatever name the export is given', async () => {
  const bytes = await holdFields(await docx({ 'word/document.xml': part(field(' DATE ', '旧')) }))
  for (const name of ['合同.修订稿', '合同.docx', undefined]) {
    let receive
    const relay = createRelayExecutor({ subscribe: cb => { receive = cb; return () => {} },
      send: m => { queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: m.reqId, result: { success: true, bytes } })) } })
    const saved = await relay.executeCommand('export_document', { name })
    relay.dispose()
    assert.doesNotMatch(await read(saved.bytes), /ADDIN awd/, String(name))
  }
})

test('GOTOBUTTON comes back with the words it shows, which stand in its code', () => {
  const xml = part(text('见') + mark('begin') + code('GOTOBUTTON') + code(' 目标 第五行 ') + mark('end') + text('后'))
  assert.match(codes(holdFieldText(xml, 'word/document.xml'))[0], /^ ADDIN awdw /)
  assert.equal(codes(roundtrip(xml)).join(''), 'GOTOBUTTON 目标 第五行 ')
})

// ---- F9 in the editor: the held fields get their new text from office_thread.js
const thread = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const cut = (from, to) => thread.slice(thread.indexOf(from), thread.indexOf(to, thread.indexOf(from)))
const { formulaText, clockText } = new Function(`${cut('function writtenNumber(', 'function propertyText(')}; return { formulaText, clockText }`)()
const PRICES = [['项目', '数量', '金额'], ['甲', '2', '1,200.50'], ['乙', '3', '800.00'], ['合计', '', '9']]

for (const [name, code, old, rows, row, column, expected] of [
  ['adds the column above, the heading left out', '=SUM(ABOVE)', '9', PRICES, 3, 2, '2,000.50'],
  ['keeps the way the old result was written', '=SUM(ABOVE)', '¥9.00元', PRICES, 3, 2, '¥2,000.50元'],
  ['uses the number format of the field', '=SUM(ABOVE) \\# "#,##0.00"', '9', PRICES, 3, 2, '2,000.50'],
  ['uses the number format of the field (no decimals)', '=SUM(ABOVE) \\# "¥#,##0" \\* MERGEFORMAT', '9', PRICES, 3, 2, '¥2,001'],
  ['adds the row to the left', '=SUM(LEFT)', '0', [['甲', '2', '3', '0']], 0, 3, '5'],
  ['multiplies cells', '=B2*C2', '0', PRICES, 3, 2, '2,401.00'],
  ['reads areas and lists', '=SUM(B2:B3, 5)', '0', PRICES, 3, 2, '10'],
  ['averages', '=AVERAGE(B2:B3)', '0', PRICES, 3, 2, '2.5'],
  ['knows precedence and brackets', '=(1+2)*3-4/2', '0', PRICES, 3, 2, '7'],
  ['adds decimals without a rounding tail', '=SUM(ABOVE)', '0', [['0.1'], ['0.2'], ['0']], 2, 0, '0.3'],
  ['takes the last cell of each row under a merged total row', '=SUM(ABOVE)', '9', [...PRICES.slice(0, 3), ['合计', '9']], 3, 1, '2,000.50'],
  ['leaves an unchanged amount exactly as it is written', '=SUM(ABOVE)', ' 2,000.5', PRICES, 3, 2, ' 2,000.5'],
]) test(`F9 on a table formula ${name}`, () => assert.equal(formulaText(code, old, rows, row, column), expected))

for (const [name, code, rows, row, column] of [
  ['a year in the heading', '=SUM(ABOVE)', [['2026年金额'], ['5'], ['9']], 2, 0],
  ['a number behind an empty cell', '=SUM(ABOVE)', [['5'], [''], ['6'], ['9']], 3, 0],
  ['a decimal comma', '=SUM(ABOVE)', [['3,5'], ['4,5'], ['9']], 2, 0],
  ['a percentage', '=SUM(ABOVE)', [['5%'], ['9']], 1, 0],
  ['a formula it does not know', '=IF(DEFINED(A1),1,0)', [['5'], ['9']], 1, 0],
  ['an amount in Chinese capitals', '=SUM(ABOVE) \\* CHINESENUM2', [['5'], ['9']], 1, 0],
  ['itself', '=SUM(A1:A2)', [['5'], ['9']], 1, 0],
  ['columns that merged cells shifted', '=SUM(ABOVE)', [['1', '2', '3', '4'], ['合计', '9', '备注']], 1, 1],
  ['a division by zero', '=A1/0', [['5'], ['9']], 1, 0],
  ['a cell that is not there', '=B7', [['5'], ['9']], 1, 0],
  ['no numbers at all', '=SUM(ABOVE)', [['金额'], ['9']], 1, 0],
]) test(`F9 keeps the old amount rather than guess: ${name}`, () => assert.equal(formulaText(code, '9', rows, row, column), null))

test('F9 writes the present date and time in the format of the field', () => {
  const now = new Date(2026, 11, 3, 15, 4, 5)
  assert.equal(clockText('DATE \\@ "yyyy年M月d日"', now), '2026年12月3日')
  assert.equal(clockText('DATE \\@ "yyyy-MM-dd" \\* MERGEFORMAT', now), '2026-12-03')
  assert.equal(clockText('TIME \\@ "HH:mm:ss"', now), '15:04:05')
  for (const c of ['DATE', 'DATE \\@ "EEEE年O月A日"', 'DATE \\@ "MMMM d, yyyy"', 'SAVEDATE \\@ "yyyy"']) assert.equal(clockText(c, now), null)
})
