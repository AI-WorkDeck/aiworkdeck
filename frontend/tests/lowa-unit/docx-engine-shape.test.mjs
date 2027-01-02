// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxEngineShape.js without an engine: what it hands over, and what it makes of the exports the engine is known
// to write (copied from real ones). The same files on the real engine: tests/lowa-e2e/docx-untouched-text.mjs.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { shapeForEngine, restoreFromEngine, withEngineShape } from '../../src/utils/docxEngineShape.js'
import { cases, partlyMoved, docx, story } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const read = async (bytes, name = 'document') => (await JSZip.loadAsync(bytes)).file(`word/${name}.xml`).async('string')
const write = async (bytes, change, name = 'document') => {
  const zip = await JSZip.loadAsync(bytes)
  zip.file(`word/${name}.xml`, change(await zip.file(`word/${name}.xml`).async('string')))
  return zip.generateAsync({ type: 'uint8array' })
}
const p = (inner, properties = '') => `<w:p>${properties && `<w:pPr>${properties}</w:pPr>`}${inner}</w:p>`
const t = text => `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`
const dt = text => `<w:r><w:delText xml:space="preserve">${text}</w:delText></w:r>`
const by = (author = '甲', id = 1) => `w:id="${id}" w:author="${author}" w:date="2026-12-01T00:00:00Z"`
const FRAME = '<w:framePr w:hSpace="180" w:wrap="around" w:vAnchor="text" w:hAnchor="margin" w:y="1"/>'
const PICTURE = '<w:r><w:drawing><wp:anchor distT="0"><wp:docPr id="7" name="P"/><pic:pic/></wp:anchor></w:drawing></w:r>'
const text = xml => xml.split('<').map(part => part.slice(part.indexOf('>') + 1)).join('')
/** Opens `body`, and restores an export whose document says what `engine` makes of the opened one. */
async function through(body, engine = xml => xml, { marks, ...parts } = {}) {
  const { bytes, state } = await shapeForEngine(await docx(body, parts))
  return read(await restoreFromEngine(await write(bytes, engine), state, marks))
}

test('every sample says the same once reworded and put back', async () => {
  for (const [name, file, , , result, { settled } = {}] of [...await cases(), ...await partlyMoved()]) {
    const { bytes, state } = await shapeForEngine(file), sign = name.match(/with the sign (\S+) of its own/)?.[1]
    // The engine writes such a sign into the note by itself.
    const back = await restoreFromEngine(sign ? await write(bytes, xml => xml.replace('<w:r></w:r>', t(sign)), 'footnotes') : bytes, state)
    // The compatibility mode is put back into the one the engine writes itself, see below.
    assert.deepEqual({ ...await story(back), mode: '' }, { ...await story(settled ? result : file), mode: '' }, name)
    assert.doesNotMatch(await read(back), /_awd(?:sec|frame|rev|end)_|[\u2062\u2063\u2064\u0001]/, name)
  }
})

// Copied from the real engine: the sign of a note written as a letter where the file had w:sym, and one that nobody
// tracked taken into the insertion behind it.
test('the sign of its own a note starts with does not hide the marks at its paragraph ends', async () => {
  const sign = (inner, tag = '') => `<w:r><w:rPr><w:rStyle w:val="FR"/>${tag}</w:rPr>${inner}</w:r>`, added = inner => `<w:ins ${by()}>${inner}</w:ins>`
  const INS = `<w:rPr><w:ins ${by()}/></w:rPr>`, BOTH = `<w:rPr><w:ins ${by()}/><w:del ${by()}/></w:rPr>`, SYMBOL = '<w:rFonts w:ascii="Symbol" w:hAnsi="Symbol"/>'
  const ends = xml => [...xml.matchAll(/<w:pPr>(?:(?!<\/w:pPr>)[^])*<\/w:pPr>/g)].flatMap(([own]) => own.match(/<w:(?:ins|del)(?= )/g) || []).join('')
  for (const kind of ['footnote', 'endnote']) {
    for (const [mark, tag, engine = mark] of [['<w:sym w:font="Symbol" w:char="F0A7"/>', SYMBOL, '<w:t>\uf0a7</w:t>'], ['<w:t>\uf0a7</w:t>', SYMBOL], ['<w:t>*</w:t>', ''], ['<w:t>(1)</w:t>', '']]) {
      const cited = m => sign(`<w:${kind}Reference w:customMarkFollows="1" w:id="1"/>${m}`, tag)
      for (const [body, note, saved, wanted] of [
        [m => added(cited(m)), m => p(added(sign(m, tag) + t(' 注文')), INS), m => p(added(sign(m)) + added(t(' 注文'))), '<w:ins'],
        [cited, m => p(sign(m, tag) + added(t('加的字')), BOTH) + p(t('第二段')), m => p(added(sign(m)) + added(t('加的字')), `<w:rPr><w:del ${by()}/></w:rPr>`) + p(t('第二段')), '<w:ins<w:del'],
      ]) {
        const { bytes, state } = await shapeForEngine(await docx(p(t('正文') + body(mark)) + p(t('尾')), { [kind + 's']: { 1: note(mark) } }))
        const swap = x => xml => xml.replace(/(<w:(?:foot|end)note [^>]*w:id="1"[^>]*>)(?:(?!<\/w:(?:foot|end)note>)[^])*/, (_, start) => start + x)
        const exported = await write(await write(bytes, swap(saved(engine)), kind + 's'), xml => xml.replace(mark, engine)), told = []
        const back = await read(await restoreFromEngine(exported, state, [], new Set(), (...n) => told.push(n)), kind + 's')
        assert.equal(ends(back), wanted, `${kind} ${mark}`)
        assert.deepEqual(told, [], `${kind} ${mark}: nothing to tell of`)
        assert.doesNotMatch(back, /\u200d/)
        // With the words of the note gone for others the marks are still not put back.
        const other = await read(await restoreFromEngine(await write(exported, xml => xml.replace(/ 注文|加的字/, '别的'), kind + 's'), state), kind + 's')
        assert.doesNotMatch(ends(other), /<w:ins/, `${kind} ${mark}: other words`)
      }
    }
  }
})

test('a file without any of the forms passes as the same object, both ways', async () => {
  const file = await docx(p(t('一')) + p(t('二') + `<w:ins ${by()}>${t('加')}</w:ins>` + t('三')))
  const { bytes, state } = await shapeForEngine(file)
  assert.equal(bytes, file)
  assert.equal(state, null)
  assert.equal(await restoreFromEngine(file, state), file)
})

// Copied from the real engine: it takes the paragraph in between, which nobody changed, into one insertion with both.
test('an empty paragraph between two that were added is kept out of both', async () => {
  const added = words => p(`<w:ins ${by()}>${t(words)}</w:ins>`, `<w:rPr><w:ins ${by()}/></w:rPr>`), HELD = '<w:r><w:t>\u2063</w:t></w:r></w:p>'
  const opened = async body => read((await shapeForEngine(await docx(body))).bytes), last = p(t('尾'))
  for (const empty of ['<w:p/>', '<w:p w:rsidR="00A1"/>', p(''), p('', '<w:jc w:val="center"/>'), p('<w:bookmarkStart w:id="7" w:name="B"/><w:bookmarkEnd w:id="7"/>')]) {
    for (const next of [added('后'), p('', `<w:rPr><w:ins ${by()}/></w:rPr>`), p('', `<w:rPr><w:ins ${by()}/></w:rPr><w:sectPr/>`)]) {
      const body = added('前') + empty + next + last, xml = await opened(body)
      assert.equal(xml.split(HELD).length, 2, empty + next)
      assert.ok(xml.indexOf(HELD) < xml.indexOf('<w:p>', xml.indexOf('</w:p>') + 1) || !/<w:ins/.test(xml.slice(xml.indexOf('</w:p>') + 6, xml.indexOf(HELD))), 'in the one between, outside any change')
      assert.doesNotMatch(await through(body), /\u2063/)
    }
    for (const body of [added('前') + empty + last, added('前') + empty + empty + added('后') + last, p(t('前')) + empty + added('后') + last, added('前') + p(t('中')) + added('后') + last])
      assert.doesNotMatch(await opened(body), /<w:t>\u2063/, 'where the engine keeps them apart')
  }
})

test('anything that is no Word package passes as the same object', async () => {
  const zip = new JSZip()
  zip.file('xl/workbook.xml', '<workbook/>')
  for (const file of [await zip.generateAsync({ type: 'uint8array' }), new TextEncoder().encode('%PDF-1.7 a file of some length'), new Uint8Array(0), new Uint8Array([0x50, 0x4b, 3, 4, ...Array(40).fill(1)])]) {
    const { bytes, state } = await shapeForEngine(file)
    assert.equal(bytes, file)
    assert.equal(state, null)
    assert.equal(await restoreFromEngine(file, null), file)
  }
})

// A run of paragraphs deleted whole is one deletion to the engine: its bookmark starts in the first paragraph and
// again, under another id, in the last, where it ends.
test('a deletion the export left out over several paragraphs is put back in all of them', async () => {
  const mark = id => `<w:bookmarkStart w:id="${id}" w:name="_awdrev_0"/>`
  const xml = await through(p(t('x')), () => `<w:document><w:body>${p(mark(3) + t('第一段'))}${p(t('第二段'))}${p(mark(4) + t('第三段') + '<w:bookmarkEnd w:id="4"/>' + t('留下'))}</w:body></w:document>`,
    { marks: [{ name: '_awdrev_0', changes: [{ type: 'Delete', author: '甲 & 乙', date: '2026-12-01T00:00:00Z' }] }] })
  assert.equal(xml.match(/<w:del w:id="\d+" w:author="甲 &amp; 乙" w:date="2026-12-01T00:00:00Z"><w:r><w:delText xml:space="preserve">第.段<\/w:delText><\/w:r><\/w:del>/g)?.length, 3)
  assert.match(xml, /<w:t xml:space="preserve">留下/)
  assert.doesNotMatch(xml, /bookmark/)
  assert.equal(new Set(xml.match(/<w:del w:id="\d+"/g)).size, 3, 'each with an id of its own')
})

test('a change the export did write is not written twice, and a mark without its end only goes', async () => {
  const marks = [{ name: '_awdrev_0', changes: [{ type: 'Insert', author: '甲' }] }, { name: '_awdrev_1', changes: [{ type: 'Delete', author: '甲' }] }]
  const written = `<w:ins ${by()}>${t('加上')}</w:ins>`
  const xml = await through(p(t('x')), () => `<w:document><w:body>${p('<w:bookmarkStart w:id="1" w:name="_awdrev_0"/>' + written + '<w:bookmarkEnd w:id="1"/>')}${p('<w:bookmarkStart w:id="2" w:name="_awdrev_1"/>' + t('留下'))}</w:body></w:document>`, { marks })
  assert.equal(xml, `<w:document><w:body>${p(written)}${p(t('留下'))}</w:body></w:document>`)
})

test('a deletion of an insertion is put back inside it', async () => {
  const xml = await through(p(t('x')), () => `<w:document><w:body>${p('<w:bookmarkStart w:id="1" w:name="_awdrev_0"/>' + t('字') + '<w:bookmarkEnd w:id="1"/>')}</w:body></w:document>`,
    { marks: [{ name: '_awdrev_0', changes: [{ type: 'Insert', author: '甲' }, { type: 'Delete', author: '乙' }] }] })
  assert.match(xml, /<w:ins [^>]*甲"><w:del [^>]*乙"><w:r><w:delText [^>]*>字<\/w:delText><\/w:r><\/w:del><\/w:ins>/)
})

// The engine writes a paragraph's tracked end as an element with an end tag and nothing in it.
test('tracked paragraph ends written as empty elements stay when objects and numbers are taken out of changes', async () => {
  const INS = `<w:rPr><w:ins ${by('甲', 8)}></w:ins></w:rPr>`, DEL = `<w:rPr><w:del ${by('甲', 9)}></w:del></w:rPr>`
  const file = p(t('前半'), INS) + p(t('甲段') + PICTURE + `<w:del ${by()}>${dt('尾巴')}</w:del>`, DEL) + p(t('末'))
  const xml = await through(file, x => x.replace(PICTURE + `<w:del ${by()}>`, `<w:del ${by()}>` + PICTURE))
  assert.ok(xml.includes(INS) && xml.includes(DEL), xml)
  assert.ok(xml.indexOf('</w:drawing>') < xml.indexOf('尾巴') && !/<w:del [^>]*[^/]>(?:(?!<\/w:del>).)+<\/w:drawing>/.test(xml), 'picture outside the deletion')
  assert.match(xml, /尾巴<\/w:delText><\/w:r><\/w:del>/)

  const note = p('<w:r><w:footnoteRef/></w:r>' + t('注'), INS) + p(t('注二'))
  const source = await docx(p(t('正文') + '<w:r><w:footnoteReference w:id="1"/></w:r>'), { footnotes: { 1: `${p(`<w:ins ${by()}><w:r><w:footnoteRef/></w:r>${t('新注')}</w:ins>`, INS)}${note}` } })
  const { bytes, state } = await shapeForEngine(source)
  assert.equal((await read(bytes, 'footnotes')).split(INS).length, 3)
  assert.equal((await read(await restoreFromEngine(bytes, state), 'footnotes')).split(INS).length, 3)
})

test('a picture that a tracked change really holds stays in it', async () => {
  const body = p(t('前') + `<w:del ${by()}>${dt('删一')}${PICTURE}${dt('删二')}</w:del>` + t('后') + PICTURE.replace('"P"', '"Q"'))
  assert.match(await through(body), /<w:del [^>]*>(?:(?!<\/w:del>).)*name="P"/)
})

test('the two marks the engine puts beside a tracked floating picture go, those of the file stay', async () => {
  const Z = '\u200b', tracked = (a, b) => p(`<w:del ${by()}>${dt(a)}${PICTURE}${dt(b)}</w:del>`)
  assert.equal(text(await through(tracked('一', '二'), x => x.replace('>一<', `>一${Z}<`).replace('>二<', `>${Z}二<`))), '一二')
  assert.equal(text(await through(p(t('自' + Z + '己')) + tracked('一', '二'), x => x.replace('>一<', `>一${Z}<`).replace('>二<', `>${Z}二<`))), `自${Z}己一二`)
})

test('the names that keep two changes apart are for the engine only', async () => {
  const nested = p(`<w:ins ${by()}>${t('加')}<w:del ${by('甲', 2)}>${dt('删')}</w:del></w:ins>` + t('后'))
  const neighbours = p(t('一') + `<w:ins ${by('乙', 3)}>${t('末')}</w:ins>`) + p(`<w:ins ${by('乙', 4)}>${t('首')}</w:ins>` + t('二'))
  const file = await docx(nested + neighbours), { bytes, state } = await shapeForEngine(file), opened = await read(bytes)
  assert.deepEqual([...opened.matchAll(/w:author="([^"]*)"/g)].map(m => m[1]), ['甲', '甲\u2062', '乙', '乙\u2062'])
  assert.equal(await read(await restoreFromEngine(bytes, state)), await read(file))
})

test('changes one author made next to each other within a minute go to the engine under two names', async () => {
  const at = (kind, minute, author = '甲') => `<w:${kind} w:id="1" w:author="${author}" w:date="2026-12-01T12:${minute}:00Z"`
  const para = (kind, minute, words, author) => p(words ? `${at(kind, minute, author)}>${kind === 'ins' ? t(words) : dt(words)}</w:${kind}>` : '', `<w:rPr>${at(kind, minute, author)}/></w:rPr>`)
  const names = async body => {
    const file = await docx(body), { bytes, state } = await shapeForEngine(file)
    assert.equal(await read(await restoreFromEngine(bytes, state)), await read(file), 'and back')
    return [...(await read(bytes)).matchAll(/w:author="([^"]*)"/g)].map(m => m[1].replace(/\u2062/g, '+')).join(' ')
  }
  for (const kind of ['ins', 'del']) {
    assert.equal(await names(para(kind, 40, '一') + para(kind, 41, '二') + para(kind, 42, '三')), '甲 甲 甲++ 甲++ 甲 甲', 'every other one')
    assert.equal(await names(para(kind, 42, '一') + para(kind, 41, '二')), '甲 甲 甲++ 甲++', 'the later one first')
    assert.equal(await names(para(kind, 40, '') + para(kind, 41, '')), '甲 甲++', 'without words')
    assert.equal(await names(para(kind, 40, '一') + '<w:tbl><w:tblPr/><w:tr><w:tc>' + para(kind, 41, '二') + '</w:tc></w:tr></w:tbl>'), '甲 甲 甲++ 甲++', 'in a table')
    assert.equal(await names(para(kind, 40, '一') + para(kind, 40, '二')), '甲 甲 甲 甲', 'at the same time: one change')
    assert.equal(await names(para(kind, 40, '一') + para(kind, 42, '二')), '甲 甲 甲 甲', 'further apart')
    assert.equal(await names(para(kind, 40, '一') + p(t('原文')) + para(kind, 41, '二')), '甲 甲 甲 甲', 'words between them')
    assert.equal(await names(para(kind, 40, '一') + para(kind, 41, '二', '乙')), '甲 甲 乙 乙', 'by two people')
  }
  assert.equal(await names(para('ins', 40, '一') + para('del', 41, '二')), '甲 甲 甲 甲', 'one added, one deleted')
  assert.equal(await names(p(`${at('ins', 40)}>${t('加')}${at('del', 41)}>${dt('删')}</w:del></w:ins>${at('ins', 41)}>${at('del', 42)}>${dt('再删')}</w:del></w:ins>`)), '甲 甲+ 甲++ 甲+++ 甲+++', 'deleted again, with our character at the end')
})

test('a section with nothing but deleted text keeps something when the changes are hidden, and its end is put back', async () => {
  const mark = '<w:del ' + by('甲', 5) + '/>', former = `<w:rPrChange ${by('甲', 7)}><w:rPr>${mark}<w:b/></w:rPr></w:rPrChange>`
  for (const [words, why] of [[wrapped('del', dt('删的一节')), 'with words'], ['', 'empty']]) for (const more of ['', former]) {
    const file = await docx(p(t('前')) + p(words, `<w:rPr>${mark}${more}</w:rPr><w:sectPr/>`) + p(t('后'))), { bytes, state } = await shapeForEngine(file)
    const opened = await read(bytes), its = opened.slice(opened.indexOf('</w:p>') + 6, opened.lastIndexOf('<w:p>'))
    assert.doesNotMatch(its.slice(0, its.indexOf('</w:pPr>')), /<w:del /, why + ': the engine takes no mark from it, nor from its former formatting')
    assert.match(its, /<\/w:del><w:r><w:t>\u2063<\/w:t><\/w:r><\/w:p>$/, why + ': one character stays')
    const named = xml => xml.replace(/ w:id="\d+"/g, '')
    assert.equal(named(await read(await restoreFromEngine(bytes, state))), named(await read(file)), why + ': and back')
  }
})

test('a section the engine ends in a paragraph of its own is given back to the one before', async () => {
  const end = type => `<w:sectPr><w:type w:val="${type}"/></w:sectPr>`, gone = type => p(wrapped('del', dt('删的一节')), `<w:rPr><w:del ${by('甲', 5)}/></w:rPr>${end(type)}`)
  const apart = x => x.replace(/(<w:sectPr>.*?<\/w:sectPr>)<\/w:pPr>(.*?<\/w:p>)/g, (_, own, rest) => '</w:pPr>' + rest + `<w:p><w:pPr>${own}</w:pPr></w:p>`)
  const back = async (body, change) => {
    const file = await docx(body), { bytes, state } = await shapeForEngine(file)
    let left = 0
    const said = await read(await restoreFromEngine(await write(bytes, change), state, [], undefined, n => { left = n }))
    return { said: said.replaceAll('<w:pPr></w:pPr>', ''), file: await read(file), left }
  }
  const twice = gone('continuous') + gone('continuous') + p(t('中')) + gone('continuous') + p(t('后'))
  const whole = await back(twice, apart)
  assert.equal(whole.said.replace(/ w:id="\d+"/g, ''), whole.file.replace(/ w:id="\d+"/g, ''), 'the same words each time')
  assert.equal(whole.left, 0)
  // An empty paragraph typed at the end of a section on a page of its own is the writer's.
  const typed = await back(p(t('前')) + gone('nextPage') + p(t('后')), apart)
  assert.equal(typed.said.match(/<w:p>/g).length, 4, 'typed there')
})

test('a section the engine ends in a paragraph of its own is given back when an earlier paragraph is gone', async () => {
  const section = '<w:sectPr><w:type w:val="continuous"/></w:sectPr>', first = p(`<w:del ${by('丙', 8)}>${dt('删')}</w:del>`, `<w:rPr><w:del ${by('丙', 9)}/></w:rPr>`)
  const named = xml => xml.replace(/ w:id="\d+"/g, '').replaceAll('<w:pPr></w:pPr>', '')
  const apart = x => x.replace(/(<w:sectPr>.*?<\/w:sectPr>)<\/w:pPr>(.*?<\/w:p>)/, (_, own, rest) => '</w:pPr>' + rest + `<w:p><w:pPr>${own}</w:pPr></w:p>`)
  const back = async (rest, change) => {
    const { bytes, state } = await shapeForEngine(await docx(first + rest))
    let told = [0, 0]
    const xml = await read(await restoreFromEngine(await write(bytes, x => change(x.replace(/<w:p>.*?<\/w:p>/, ''))), state, [], new Set(), (...n) => { told = n }))
    return { xml: named(xml), told }
  }
  for (const kind of ['del', 'ins']) {
    const rest = p('') + p('', `<w:rPr><w:${kind} ${by('甲', 5)}/></w:rPr>${section}`) + p(t('后')), { xml, told } = await back(rest, apart)
    assert.equal(xml, named(await read(await docx(rest))), kind + ': as it was, without the first')
    assert.deepEqual(told, [0, 0], kind + ': none missing, none taken for settled')
    // Not to be told from another empty one in the same change: left as it is, and told of.
    const alike = p('') + p('', `<w:rPr><w:${kind} ${by('甲', 5)}/></w:rPr>${section}`) + p('', `<w:rPr><w:${kind} ${by('甲', 6)}/></w:rPr>`) + p('', section) + p(t('后'))
    const other = await back(alike, apart), marks = xml => xml.match(new RegExp(`<w:rPr><w:${kind} `, 'g'))?.length || 0
    assert.ok(marks(other.xml) + other.told[0] >= 2, kind + ': each is there or told of')
  }
  // An empty paragraph whose deletion was rejected stays one of its own before the one that ends the section.
  const kept = await back(p('') + p('', `<w:rPr><w:del ${by('甲', 5)}/></w:rPr>`) + p('', section) + p(t('后')), x => x.replace(/<w:rPr><w:del [^>]*\/><\/w:rPr>/, '').replace(/<w:del [^>]*>(.*?)<\/w:del>/, (_, inner) => inner.replaceAll('delText', 't')))
  assert.equal(kept.xml.match(/<w:p>/g).length, 4)
})

test('a mark whose change the engine gave another time is told of, not taken for settled', async () => {
  const table = '<w:tbl><w:tblPr/><w:tr><w:tc><w:p/></w:tc></w:tr></w:tbl>'
  const file = await docx(p(`<w:del ${by()}>${dt('删掉的一段')}</w:del>`, `<w:rPr><w:del ${by('甲', 5)}/></w:rPr>`) + table), { bytes, state } = await shapeForEngine(file)
  const told = async change => { let said = [0, 0]; await restoreFromEngine(await write(bytes, x => change(x.replace(/<w:rPr><w:del [^>]*\/><\/w:rPr>/, ''))), state, [], new Set(), (...n) => { said = n }); return said }
  assert.deepEqual(await told(x => x.replace(/T00:00:00Z/g, 'T00:01:00Z')), [1, 0])
  assert.deepEqual(await told(x => x.replace(/<w:del .*?<\/w:del>/, '')), [0, 1], 'accepted')
  assert.deepEqual(await told(x => x.replace(/<w:del [^>]*>|<\/w:del>/g, '')), [0, 1], 'rejected')
})

test('the lost insertion at the end of a paragraph added and deleted again is told of where no table follows too', async () => {
  const both = (inner, id) => p(`<w:ins ${by('甲', id)}><w:del ${by('乙', id + 1)}>${dt(inner)}</w:del></w:ins>`, `<w:rPr><w:ins ${by('甲', id + 2)}/><w:del ${by('乙', id + 3)}/></w:rPr>`)
  const lost = x => x.replace(/<w:rPr><w:ins [^>]*\/>/g, '<w:rPr>'), later = x => x.replace(/T00:00:00Z/g, 'T00:01:00Z')
  for (const [body, change, wanted] of [
    [both('先加后删', 1) + p(t('尾')), x => later(lost(x)), [1, 0]],
    // One of three that say the same is gone, and nobody can say which: none is marked again, and all are told of.
    [both('同', 1) + both('同', 5) + both('同', 9) + p(t('尾')), x => lost(x).replace(/<w:p>.*?<\/w:p>/, ''), [3, 0]],
  ]) {
    const { bytes, state } = await shapeForEngine(await docx(body)), told = []
    await restoreFromEngine(await write(bytes, change), state, [], new Set(), (...n) => told.push(n))
    assert.deepEqual(told, [wanted])
  }
})

test('two insertions with an inserted paragraph break between them stay one', async () => {
  const file = await docx(p(`<w:ins ${by()}>${t('末')}</w:ins>`, `<w:rPr><w:ins ${by('甲', 5)}/></w:rPr>`) + p(`<w:ins ${by('甲', 2)}>${t('首')}</w:ins>`))
  assert.equal((await shapeForEngine(file)).bytes, file)
})

test('a frame position comes back at its own paragraph only, in schema order', async () => {
  const cell = inner => `<w:tbl><w:tblPr/><w:tr><w:tc>${inner}</w:tc></w:tr></w:tbl>`
  const body = cell(p(t('框'), '<w:pStyle w:val="a"/>' + FRAME + '<w:jc w:val="center"/>')) + p(t('前') + `<w:ins ${by()}>${t('加')}</w:ins>`)
  const back = '<w:pPr><w:pStyle w:val="a"/>' + FRAME + '<w:jc w:val="center"/></w:pPr>'
  const file = await docx(body), { bytes } = await shapeForEngine(file)
  assert.doesNotMatch(await read(bytes), /framePr/)
  assert.ok((await through(body)).includes(back))
  // A copied paragraph brings the mark under a name ending in a number.
  const copied = await through(body, x => x.replace(/<w:p><w:pPr>.*?<\/w:p>/, para => para + para.replace(/(_is)"/, '$11"').replaceAll(/w:id="991\d+"/g, 'w:id="77"')))
  assert.equal(copied.match(/<w:framePr/g).length, 1)
  assert.doesNotMatch(copied, /_awdframe_/)
  // Joined to the paragraph before it, the text goes on without the position.
  assert.doesNotMatch(await through(body, x => x.replace(/(<w:p><w:pPr>.*?<\/w:pPr>)/, '$1' + t('前一段'))), /framePr|_awdframe_/)
  // Given another position since then.
  const other = FRAME.replace('w:y="1"', 'w:y="9"'), moved = await through(body, x => x.replace('<w:pStyle w:val="a"/>', '<w:pStyle w:val="a"/>' + other))
  assert.ok(moved.includes(other) && !moved.includes(FRAME))
})

test('a frame the engine reads correctly is left alone', async () => {
  const cell = `<w:tbl><w:tblPr/><w:tr><w:tc>${p(t('格'), FRAME)}</w:tc></w:tr></w:tbl>`, change = p(`<w:ins ${by()}>${t('加')}</w:ins>`)
  for (const body of [p(t('边注'), FRAME) + p(t('正文')) + p(t('正文')), p(t('信头'), FRAME) + cell + p(t('正文')), change + cell + p(t('正文'))]) {
    const file = await docx(body)
    assert.equal((await shapeForEngine(file)).bytes, file)
  }
  // Only a frame that opens the document goes with the frames of the table after it.
  const left = async body => (await read((await shapeForEngine(await docx(body))).bytes)).split('<w:framePr').length - 1
  assert.equal(await left(p(t('信头'), FRAME) + cell + p(t('正文')) + p(t('正文')) + change), 0)
  assert.equal(await left(p(t('正文')) + p(t('信头'), FRAME) + cell + p(t('正文')) + p(t('正文')) + change), 1)
})

test('a paragraph end before a table is a change again only while its own change is there', async () => {
  const table = '<w:tbl><w:tblPr/><w:tr><w:tc><w:p/></w:tc></w:tr></w:tbl>', change = (kind, inner) => `<w:${kind} ${by()}>${inner}</w:${kind}>`
  const end = (kind, more = '') => `<w:rPr><w:${kind} ${by('甲', 5)}/>${more}</w:rPr>`, gone = change('del', dt('删掉的一段'))
  // What the engine writes: no mark at the end, and formatting tracked before rPr.
  const engine = x => x.replace(/<w:(?:ins|del) [^>]*w:id="5"[^>]*\/>|<w:(?:ins|del) w:id="5"[^>]*\/>/g, ''), marks = x => (x.match(/<w:rPr>(?:<w:(?:ins|del) [^>]*\/>)+/g) || []).length
  const body = p(t('前')) + p(gone, end('del', '<w:b/>')) + table + p(t('后') + change('ins', t('别处加的')))
  const back = await through(body, engine)
  assert.match(back, /<w:pPr><w:rPr><w:del [^>]*\/><w:b\/><\/w:rPr><\/w:pPr>/)
  assert.doesNotMatch(back, /_awdend_/)
  assert.equal(marks(await through(body)), 1, 'a mark the engine did write is not written twice')
  const after = async change => marks(await through(body, x => change(engine(x))))
  assert.equal(await after(x => x.replace(gone, '')), 0, 'accepted')
  assert.equal(await after(x => x.replace(gone, t('删掉的一段'))), 0, 'rejected')
  assert.equal(await after(x => x.replace(gone, gone + t('后打的字'))), 1, 'typed after it')
  assert.equal(await after(x => x.replace(table, p(t('表没了')))), 1, 'no table any more: the change and its end are still what they were')
  assert.equal(await after(x => x.replace(/<w:p><w:pPr>.*?<\/w:p>/, para => para + para)), 1, 'copied: only the one before the table')
  assert.equal(await after(x => x.replace('<w:rPr><w:b/></w:rPr>', '')), 1, 'without run properties')
  assert.match(await through(body, x => engine(x).replace(/<w:pPr><w:rPr><w:b\/><\/w:rPr><\/w:pPr>/, '')), /<w:p><w:pPr><w:rPr><w:del [^>]*\/><\/w:rPr><\/w:pPr><w:del /)
  assert.match(await through(body, x => engine(x).replace('<w:rPr><w:b/></w:rPr>', `<w:pPrChange ${by('甲', 9)}><w:pPr><w:rPr/></w:pPr></w:pPrChange>`)), /<w:pPr><w:rPr><w:del [^>]*\/><\/w:rPr><w:pPrChange /)
  for (const own of ['<w:rPr></w:rPr>', '<w:rPr/>', '<w:rPr><w:b/></w:rPr>']) {
    const formatted = await through(body, x => engine(x).replace('<w:rPr><w:b/></w:rPr>', `<w:pPrChange ${by('甲', 9)}><w:pPr><w:rPr/></w:pPr></w:pPrChange>` + own))
    assert.match(formatted, /<\/w:pPrChange><w:rPr><w:del [^>]*\/>(?:<w:b\/>)?<\/w:rPr><\/w:pPr>/, 'into the rPr the engine wrote, no second one')
    assert.equal(marks(formatted), 1)
  }
  // An empty paragraph shows no change of its own: it follows the others of the file.
  const empty = p('', end('del')) + table + p(t('后') + change('ins', t('别处加的')))
  assert.equal(marks(await through(empty, engine)), 1)
  assert.equal(marks(await through(empty, x => engine(x).replace(/<\/?w:ins[^>]*>/g, ''))), 0, 'all of them accepted')
  assert.equal(marks(await through(p('', end('ins')) + table, engine)), 1, 'none but this one')
})

// ---- marks the engine loses: of paragraph ends before a table, last in a cell, a box, a note or the text, and of rows

/** What the engine writes of the marks: none at such an end, none for a row. Every mark made by `end` and `row` below has id 5. */
const unmarked = x => x.replace(/<w:(?:ins|del) w:id="5"[^>]*\/>/g, '')
const wrapped = (kind, inner, author, id = 1) => `<w:${kind} ${by(author, id)}>${inner}</w:${kind}>`
const end = (kind, author) => `<w:rPr><w:${kind} ${by(author, 5)}/></w:rPr>`
const cells = (...inner) => inner.map(one => `<w:tc><w:tcPr/>${one}</w:tc>`).join('')
const row = (inner, ...marks) => `<w:tr>${marks.length ? `<w:trPr>${marks.map(([kind, author]) => `<w:${kind} ${by(author, 5)}/>`).join('')}</w:trPr>` : ''}${inner}</w:tr>`
const table = (...rows) => `<w:tbl><w:tblPr/>${rows.join('')}</w:tbl>`
const removed = (words, author) => p(wrapped('del', dt(words), author), end('del', author))
const once = (x, what, by) => { assert.ok(x.includes(what), what); return x.replace(what, by) }
/** Saves `body` after `edit` in the engine: the words of each paragraph with the marks at its end, those of the rows, and how many were told of as not put back. */
async function kept(body, edit = x => x, parts, name = 'document') {
  const { bytes, state } = await shapeForEngine(await docx(body, parts))
  let unplaced = 0
  const back = await restoreFromEngine(await write(bytes, x => edit(unmarked(x)), name), state, [], undefined, n => { unplaced = n }), xml = await read(back, name)
  const marks = part => (part.match(/<w:(?:ins|del) [^>]*\/>/g) || []).map(tag => tag.slice(3, 6) + ' ' + tag.match(/author="([^"]*)" w:date="2026-12-01T00:00:00Z"/)[1])
  const ends = [...xml.matchAll(/<w:p>(?:<w:pPr>(.*?)<\/w:pPr>)?((?:(?!<\/?w:p>).)*)/g)].map(([, own = '', inner]) => [text(inner).replace(/[\u200d\u2063]/g, ''), ...marks(own)].join('|')).filter(one => one.includes('|'))
  const rows = [...xml.matchAll(/<w:tr>((?:<w:trPr>.*?<\/w:trPr>)?)(.*?)<\/w:tr>/g)].map(([, own, inner]) => [text(inner), ...marks(own)].join('|')).filter(one => one.includes('|'))
  return { ends, rows, unplaced, xml }
}
const same = async (promise, ends, rows = [], unplaced = 0, why = '') => { const { xml, ...is } = await promise; assert.deepEqual(is, { ends, rows, unplaced }, why) }
const TAIL = p(t('后') + wrapped('ins', t('别处加的')))

test('a lost paragraph end comes back last in a cell, a box, a note, a header and the text, as it was', async () => {
  await same(kept(table(row(cells(p(t('一')) + removed('删一', '乙'), p(t('二'))))) + TAIL), ['删一|del 乙'])
  await same(kept(p(t('前')) + removed('删末', '乙')), ['删末|del 乙'])
  const box = inner => `<w:r><w:pict><v:textbox><w:txbxContent>${inner}</w:txbxContent></v:textbox></w:pict></w:r>`
  await same(kept(p(box(p(t('框')) + removed('删框', '乙'))) + TAIL), ['删框|del 乙'])
  const note = { footnotes: { 1: p(t('注')) + removed('删注', '乙') } }, cited = p(t('文') + '<w:r><w:footnoteReference w:id="1"/></w:r>') + TAIL
  await same(kept(cited, x => x, note, 'footnotes'), ['删注|del 乙'])
  const header = { headers: { header1: p(t('页')) + removed('删页眉', '乙') + table(row(cells(p(wrapped('ins', t('格'), '丙'))), ['ins', '丙'])) + p('') } }
  const cites = '<w:sectPr><w:headerReference w:type="default" r:id="header1"/></w:sectPr>'
  await same(kept(TAIL + cites, x => x, header, 'header1'), ['删页眉|del 乙'], ['格|ins 丙'])
  // A header that no longer says what it said is none of the opened ones for certain: nothing is put in, and that is told.
  await same(kept(TAIL + cites, x => once(x, '页', '新页'), header, 'header1'), [], [], 2)
})

test('headers that say the same: each copy gets the marks back, one changed since then is told of, another one gets none', async () => {
  const marked = p(t('页')) + removed('删页眉', '乙'), refs = '<w:sectPr>' + ['default', 'first'].map((type, i) => `<w:headerReference w:type="${type}" r:id="header${i + 1}"/>`).join('') + '</w:sectPr>'
  const saved = async (first, second, edit = x => x) => {
    const { bytes, state } = await shapeForEngine(await docx(TAIL + refs, { headers: { header1: first, header2: second } }))
    let unplaced = 0
    const out = await write(await write(bytes, unmarked, 'header1'), x => edit(unmarked(x)), 'header2')
    const back = await restoreFromEngine(out, state, [], undefined, n => { unplaced = n })
    return [...await Promise.all(['header1', 'header2'].map(async name => ((await read(back, name)).match(/<w:rPr><w:del /g) || []).length)), unplaced]
  }
  assert.deepEqual(await saved(marked, marked), [1, 1, 0], 'the engine writes one header for several kinds of page')
  assert.deepEqual(await saved(marked, marked, x => once(x, '页', '新页')), [1, 0, 1], 'one of the two was changed')
  assert.deepEqual(await saved(marked, p(t('页')) + p(t('删页眉'))), [1, 0, 0], 'the other one never had a change')
  assert.deepEqual(await saved(marked, p(t('页')) + p(wrapped('del', dt('删页眉'), '乙'))), [0, 0, 2], 'the other one has the change but not at its end: nothing is guessed')
})

test('of several paragraphs or rows that say the same only the marked one is marked again', async () => {
  const plain = p(wrapped('del', dt('同'))), marked = removed('同'), front = table(row(cells(p(t('格')))))
  // Equal cells, the mark in the second; equal paragraphs, each before a table; empty ones.
  const three = table(row(cells(plain, marked, plain))) + TAIL
  await same(kept(three), ['同|del 甲'])
  assert.equal((await kept(three)).xml.split('</w:tc>')[1].includes('/></w:rPr>'), true, 'the second cell')
  const blank = p('', end('ins')), blanks = table(row(cells(p(''), blank, p('')))) + TAIL
  assert.equal((await kept(blanks)).xml.split('</w:tc>')[1].includes('<w:ins '), true, 'the second empty cell')
  const fronts = plain + front + marked + front + plain + front + TAIL
  assert.equal((await kept(fronts)).xml.split('</w:tbl>')[1].includes('/></w:rPr>'), true, 'before the second table')
  // One of them taken out, or one more put in: which one is left cannot be told, so none is marked, and that is told.
  const cell = `<w:tc><w:tcPr/>${plain}</w:tc>`
  await same(kept(three, x => once(x, cell, '')), [], [], 1, 'one less')
  await same(kept(three, x => once(x, cell, cell + cell)), [], [], 1, 'one more')
  const rows = table(...[0, 1, 2].map(i => row(cells(p(wrapped('del', dt('行')))), ...(i === 1 ? [['del']] : [])))) + TAIL
  await same(kept(rows), [], ['行|del 甲'])
  assert.equal((await kept(rows)).xml.split('</w:tr>')[1].includes('<w:trPr>'), true, 'the second row')
  const line = row(cells(p(wrapped('del', dt('行')))))
  await same(kept(rows, x => once(x, line, '')), [], [], 1, 'a row less')
  await same(kept(rows, x => once(x, line, line + line)), [], [], 1, 'a row more')
})

test('a mark whose paragraph was deleted, moved, copied, split, joined, accepted or rejected does not come back', async () => {
  const front = table(row(cells(p(t('格'))))), gone = wrapped('del', dt('删掉的一段')), it = p(gone, '<w:rPr></w:rPr>'), body = p(t('前')) + removed('删掉的一段') + front + p(t('中')) + front + TAIL
  await same(kept(body), ['删掉的一段|del 甲'])
  await same(kept(body, x => once(x, it, '')), [], [], 0, 'accepted, or deleted for good')
  await same(kept(body, x => once(x, it, p(t('删掉的一段')))), [], [], 0, 'rejected')
  await same(kept(body, x => once(x, it, p(''))), [], [], 0, 'its words accepted, the empty paragraph left')
  await same(kept(body, x => once(once(x, it, ''), p(t('中')), p(t('中')) + it)), ['删掉的一段|del 甲'], [], 0, 'moved to the front of the other table')
  const copied = kept(body, x => once(x, p(t('中')), p(t('中')) + it))
  await same(copied, ['删掉的一段|del 甲'], [], 0, 'copied to the front of the other table')
  assert.ok((await copied).xml.split('</w:tbl>')[0].includes('/></w:rPr>'), 'the first one keeps it')
  const earlier = kept(p(t('前')) + front + p(t('中')) + removed('删掉的一段') + front + TAIL, x => once(x, p(t('前')), p(t('前')) + it))
  await same(earlier, ['删掉的一段|del 甲'], [], 0, 'copied to the front of a table before it')
  assert.ok((await earlier).xml.split('</w:tbl>')[1].includes('/></w:rPr>'), 'the last one keeps it')
  await same(kept(body, x => once(x, p(t('前')), p(t('前')) + it)), ['删掉的一段|del 甲'], [], 0, 'copied to another place')
  await same(kept(body, x => once(x, it, p(wrapped('del', dt('删掉'))) + p(wrapped('del', dt('的一段'))))), ['的一段|del 甲'], [], 0, 'split: the end stays with the last part')
  await same(kept(body, x => once(x, p(t('前')) + it, p(t('前') + gone))), [], [], 1, 'joined to the one before: not certain any more')
  // Other words of the same place, of another change.
  await same(kept(body, x => once(x, it, p(wrapped('del', dt('另一段'), '乙')))), [], [], 0, 'the change of somebody else')
  await same(kept(body, x => once(x, it, p(t('新写的一段')))), [], [], 0, 'new words in its place')
})

test('a row is marked again only while it holds what it held', async () => {
  const first = wrapped('del', dt('删一')), second = wrapped('del', dt('删二')), body = table(row(cells(p(first), p(second)), ['del'])) + TAIL
  await same(kept(body), [], ['删一删二|del 甲'])
  // Accepted or rejected in part, typed into: the row still holds a deletion of the mark's own, and that is told.
  await same(kept(body, x => once(x, second, '')), [], [], 1, 'one accepted')
  await same(kept(body, x => once(x, second, t('删二'))), [], [], 1, 'one rejected')
  await same(kept(body, x => once(x, second, second + t('后打的字'))), [], [], 1, 'typed into it')
  await same(kept(body, x => once(once(x, first, t('删一')), second, t('删二'))), [], [], 0, 'all rejected')
  await same(kept(body, x => x.replace(/<w:tbl>.*<\/w:tbl>/, '')), [], [], 0, 'the table taken out')
  await same(kept(body, x => once(x, first, wrapped('del', '<w:r><w:delText>删</w:delText></w:r><w:r><w:lastRenderedPageBreak/><w:delText>一</w:delText></w:r>'))), [], ['删一删二|del 甲'], 0, 'cut into other runs')
  // Order in the properties, and an author the engine took from the first cell.
  const both = await kept(table(row(cells(p(wrapped('ins', first)), p('')), ['ins'], ['del', '乙'])) + TAIL,
    x => x.replace(/<w:trPr>.*?<\/w:trPr>/, `<w:trPr><w:cantSplit/><w:del ${by('甲', 7)}/><w:trPrChange ${by()}><w:trPr/></w:trPrChange></w:trPr>`))
  assert.match(both.xml, /<w:trPr><w:cantSplit\/><w:ins [^>]*"甲"[^>]*\/><w:del [^>]*"乙"[^>]*\/><w:trPrChange /)
  // Without words in a change of its own it follows the others of the file.
  const plain = table(row(cells(p(t('没标的'))), ['ins'])) + TAIL
  await same(kept(plain), [], ['没标的|ins 甲'])
  await same(kept(plain, x => x.replace(/<\/?w:ins [^>]*>|<\/w:ins>/g, '')), [], [], 0, 'all of them accepted')
  // A table in a cell: its row is its own.
  const nested = await kept(table(row(cells(p(first) + table(row(cells(p(second)), ['del'])) + p('')))) + TAIL)
  assert.equal(nested.xml.match(/<w:trPr>/g).length, 1)
  assert.ok(nested.xml.indexOf('<w:trPr>') > nested.xml.indexOf('删一'))
  // An empty row: the engine fills it with a character, added, and dates it with zeros.
  const empty = await kept(table(row(cells(p(''), p('')), ['ins'])) + TAIL, x => x.replace('<w:tcPr/><w:p></w:p>', `<w:tcPr/><w:p><w:ins w:id="8" w:author="" w:date="0-00-00T00:00:00Z">${t('\u200d')}</w:ins></w:p>`))
  assert.deepEqual([empty.rows, empty.unplaced], [['|ins 甲'], 0])
  assert.doesNotMatch(empty.xml, /\u200d|0-00-00/)
})

test('an empty tracked paragraph that ends a section stays with its change, and what the engine adds goes', async () => {
  const section = '<w:sectPr><w:type w:val="continuous"/></w:sectPr>', front = table(row(cells(p(t('格')))))
  const ends = kind => `<w:rPr><w:${kind} ${by('甲', 5)}/></w:rPr>${section}`, body = p(t('前')) + p('', ends('del')) + front + TAIL
  const { bytes } = await shapeForEngine(await docx(body))
  assert.match(await read(bytes), /<w:delText>\u2063<\/w:delText>/, 'something for the engine to hold the change by')
  assert.doesNotMatch((await read(bytes)).replace(/<w:tbl>[^]*/, ''), /<w:rPr>[^/]*<w:del /, 'no mark that reaches into the table: hiding the changes would move the paragraph there')
  const back = await kept(body)
  assert.deepEqual([back.ends, back.unplaced], [['|del 甲'], 0])
  assert.doesNotMatch(back.xml, /\u2063/)
  await same(kept(body, x => x.replace(/<w:del [^>]*><w:r><w:delText>\u2063.*?<\/w:del>/, '')), [], [], 0, 'accepted')
  await same(kept(body, x => x.replace(/<w:del [^>]*>(<w:r><w:)delText>\u2063<\/w:delText>(.*?)<\/w:del>/, '$1t>\u2063</w:t>$2')), [], [], 0, 'rejected')
  // Whatever follows it: before words, too, the engine drops an empty one, and the mark went without a word.
  for (const after of [TAIL, removed('删') + TAIL]) assert.match(await read((await shapeForEngine(await docx(p(t('前')) + p('', ends('ins')) + after))).bytes), /<w:ins [^>]*><w:r><w:t>\u2063<\/w:t><\/w:r><\/w:ins><\/w:p>/)
  // One the engine writes for the section alone, after the paragraph that ended it.
  const plain = p(t('前')) + p('', section) + removed('删') + front + TAIL
  const joined = await kept(plain, x => x.replace(/<w:p><w:pPr>(<w:sectPr>.*?<\/w:sectPr>)<\/w:pPr>/, (all, own) => `<w:p></w:p><w:p><w:pPr>${own}</w:pPr>`))
  assert.equal(joined.xml.match(/<w:p[ >]/g).length, (await read(await docx(plain))).match(/<w:p[ >]/g).length)
})

test('a change taken back in part: the end goes with the last stretch, not with one before it', async () => {
  const first = wrapped('del', dt('删一')), last = wrapped('del', dt('删二'), '甲', 2), front = table(row(cells(p(t('格')))))
  const body = p(t('前')) + p(first + t('中') + last, end('del')) + front + p(t('后') + wrapped('del', dt('别处删的'), '甲', 9))
  await same(kept(body), ['删一中删二|del 甲'])
  await same(kept(body, x => once(x, last, t('删二'))), [], [], 0, 'the last one rejected')
  await same(kept(body, x => once(x, last, '')), [], [], 0, 'the last one accepted')
  await same(kept(body, x => once(x, first, t('删一'))), ['删一中删二|del 甲'], [], 0, 'the first one rejected')
  await same(kept(body, x => once(x, first, '')), ['中删二|del 甲'], [], 0, 'the first one accepted')
})

test('a paragraph with a change at its end only is not marked once it says something else, and that is told', async () => {
  const front = table(row(cells(p(t('格'))))), other = p(t('后') + wrapped('del', dt('别处删的'), '甲', 9)), none = '<w:p><w:pPr><w:rPr></w:rPr></w:pPr>'
  const empty = p(t('前')) + p('', end('del')) + front + other, plain = p(t('前')) + p(t('原条款'), end('del')) + front + other
  await same(kept(empty), ['|del 甲'])
  await same(kept(plain), ['原条款|del 甲'])
  await same(kept(empty, x => once(x, none, none + t('新写的正常条款'))), [], [], 1, 'typed into the empty one')
  await same(kept(plain, x => once(x, t('原条款'), t('彻底改写过'))), [], [], 1, 'other words in its place')
  await same(kept(plain, x => once(x, t('原条款'), t('原有条款'))), ['原有条款|del 甲'], [], 0, 'a word typed into it')
  await same(kept(empty, x => once(x, none, none + wrapped('ins', t('跟踪着打的'), '丙', 8))), ['跟踪着打的|del 甲'], [], 0, 'typed with changes tracked')
  await same(kept(empty, x => once(x, wrapped('del', dt('别处删的'), '甲', 9), '')), [], [], 0, 'all changes accepted')
})

test('marks that went with their change are counted apart from those not put back', async () => {
  const front = table(row(cells(p(t('格'))))), gone = wrapped('del', dt('整段')), it = p(gone, '<w:rPr></w:rPr>'), other = p(t('后') + wrapped('del', dt('别处删的'), '甲', 9))
  const count = async (body, edit) => {
    const { bytes, state } = await shapeForEngine(await docx(body))
    let told = [0, 0]
    await restoreFromEngine(await write(bytes, x => edit(unmarked(x))), state, [], undefined, (...n) => { told = n })
    return told
  }
  const body = p(t('前')) + removed('整段') + front + p(t('中')) + front + other
  assert.deepEqual(await count(body, x => x), [0, 0], 'put back')
  assert.deepEqual(await count(body, x => once(x, it, '')), [0, 1], 'accepted')
  assert.deepEqual(await count(body, x => once(x, it, p(''))), [0, 1], 'accepted, the empty paragraph left')
  assert.deepEqual(await count(body, x => once(x, it, p(t('整段')))), [0, 1], 'rejected')
  assert.deepEqual(await count(body, x => once(x, it, p(gone + t('后打的')))), [0, 0], 'typed after it')
  assert.deepEqual(await count(p(t('首')) + body, x => once(once(x, it, ''), p(t('首')), it + p(t('首')))), [1, 0], 'moved: its change is still there, the end is not')
  assert.deepEqual(await count(body, x => once(x, p(t('前')) + it, p(t('前') + gone))), [1, 0], 'joined to the one before')
  const block = p(t('前')) + p('', end('del')) + front + other
  assert.deepEqual(await count(block, x => once(x, '<w:p><w:pPr><w:rPr></w:rPr></w:pPr></w:p>', '')), [0, 1], 'an empty one taken out')
  const first = wrapped('del', dt('删一')), second = wrapped('del', dt('删二')), rows = table(row(cells(p(first), p(second)), ['del'])) + p(t('中')) + other
  assert.deepEqual(await count(rows, x => x.replace(/<w:tbl>.*<\/w:tbl>/, '')), [0, 1], 'the row accepted')
  assert.deepEqual(await count(rows, x => once(once(x, first, t('删一')), second, t('删二'))), [0, 1], 'the row rejected')
  assert.deepEqual(await count(rows, x => once(x, first, t('删一'))), [1, 0], 'half of it')
  // Inserted by one person and deleted by another: in the text the engine keeps the deletion of such an end, not the insertion.
  const both = wrapped('ins', wrapped('del', dt('加了又删'), '乙'), '甲'), twice = p(t('前')) + p(both, `<w:rPr><w:ins ${by('甲', 5)}/><w:del ${by('乙', 6)}/></w:rPr>`) + p(t('后'))
  const whole = /<w:p>(?:(?!<\/w:p>).)*加了又删(?:(?!<\/w:p>).)*<\/w:p>/
  assert.deepEqual(await count(twice, x => x), [0, 0], 'in the text, put back')
  assert.deepEqual(await count(twice, x => x.replace(whole, '')), [0, 1], 'in the text, accepted')
  // Where a section ends the file is opened without the mark, so the editor knows nothing of it.
  const section = p(t('前')) + p(wrapped('del', dt('删三')), `<w:rPr><w:del ${by('甲', 7)}/></w:rPr><w:sectPr/>`) + p(t('后')), third = wrapped('del', dt('删三'))
  assert.deepEqual(await count(section, x => x), [0, 0], 'at the end of a section, put back')
  assert.deepEqual(await count(section, x => once(x, third, t('删三'))), [0, 1], 'at the end of a section, rejected')
})

test('a table in a content control with nothing said of the control is a table', async () => {
  const front = table(row(cells(p(t('格')))))
  for (const properties of ['<w:sdtPr/>', '<w:sdtPr />', '<w:sdtPr><w:alias w:val="x"/></w:sdtPr>', '<w:sdtPr/><w:sdtEndPr/>'])
    await same(kept(p(t('前')) + removed('控件前') + `<w:sdt>${properties}<w:sdtContent>${front}</w:sdtContent></w:sdt>` + TAIL), ['控件前|del 甲'], [], 0, properties)
})

test('a paragraph put in between the marked one and its table takes no mark, and the marked one keeps its own', async () => {
  const front = table(row(cells(p(t('格'))))), body = p(t('前')) + removed('表前删') + front + TAIL
  for (const more of [p(t('新加的')), p(''), p(t('新一')) + p(t('新二'))])
    await same(kept(body, x => once(x, '<w:tbl>', more + '<w:tbl>')), ['表前删|del 甲'], [], 0, more)
  await same(kept(body, x => once(once(x, '<w:tbl>', p(t('新加的')) + '<w:tbl>'), wrapped('del', dt('表前删')), t('表前删'))), [], [], 0, 'rejected as well')
  // Its words are in a paragraph that cannot be the same one for certain.
  await same(kept(body, x => once(x, '<w:tbl>', p(wrapped('del', dt('表前删'))) + '<w:tbl>')), ['表前删|del 甲'], [], 0, 'a copy: only the one before the table')
})

test('a row in a box gets its mark back in both copies that the engine writes of the box', async () => {
  const box = p('<w:r><w:pict><v:textbox><w:txbxContent>' + table(row(cells(p(wrapped('del', dt('框行')))), ['del'])) + p(t('框')) + '</w:txbxContent></v:textbox></w:pict></w:r>')
  const both = x => x.replace(/<w:pict>(.*?)<\/w:pict>/, '<mc:AlternateContent><mc:Choice>$1</mc:Choice><mc:Fallback><w:pict>$1</w:pict></mc:Fallback></mc:AlternateContent>')
  await same(kept(box + TAIL), [], ['框行|del 甲'])
  await same(kept(box + TAIL, both), [], ['框行|del 甲', '框行|del 甲'])
})

test('a section goes back to an empty paragraph written as one tag', async () => {
  const section = '<w:sectPr><w:type w:val="continuous"/></w:sectPr>', front = table(row(cells(p(t('格')))))
  for (const tag of ['<w:p/>', '<w:p />']) {
    const { xml } = await kept(p(t('前')) + p('', section) + removed('删') + front + TAIL, x => x.replace(/<w:p><w:pPr>(<w:sectPr>.*?<\/w:sectPr>)<\/w:pPr>/, (all, own) => `${tag}<w:p><w:pPr>${own}</w:pPr>`))
    assert.match(xml, /前<\/w:t><\/w:r><\/w:p><w:p><w:pPr><w:sectPr>(?:(?!<w:p>).)*<\/w:sectPr><\/w:pPr><\/w:p><w:p>(?:(?!<w:p>).)*删/, tag)
  }
})

test('the former formatting of a tracked paragraph end keeps the changes named in it', async () => {
  const former = `<w:rPrChange ${by('乙', 6)}><w:rPr><w:del ${by('甲', 7)}/><w:b/></w:rPr></w:rPrChange>`
  const body = p(wrapped('del', dt('删')), `<w:rPr><w:del ${by('甲', 5)}/>${former}</w:rPr>`) + table(row(cells(p(t('格'))))) + TAIL
  const { xml } = await kept(body, x => once(x, former, ''))
  assert.match(xml, /<w:rPr><w:del [^>]*\/><w:rPrChange [^>]*"乙"[^>]*><w:rPr><w:del [^>]*"甲"[^>]*\/><w:b\/><\/w:rPr><\/w:rPrChange><\/w:rPr>/)
})

test('a frame and a section keep their place when the engine renames the bookmarks in a copy or in deleted text', async () => {
  for (const name of [n => n + '_副本_1', n => n + ' Copy 1']) {
    const xml = await through(p(t('框里'), FRAME) + p(t('正文'), '<w:sectPr><w:type w:val="oddPage"/></w:sectPr>') + p(t('后')) + '<w:sectPr><w:type w:val="continuous"/></w:sectPr>', x => x.replace(/w:name="(_awd[^"]*)"/g, (all, n) => `w:name="${name(n)}"`))
    assert.doesNotMatch(xml, /_awd/)
  }
})

test('marks that were not put back are told of with the export of the opened document, and only then', async () => {
  const gone = p(wrapped('del', dt('同'))), three = await docx(table(row(cells(gone, removed('同'), gone))) + TAIL)
  let held, edit = x => x
  const relay = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (params?.bytes) held = params.bytes
    return action === 'export_document' ? { success: true, bytes: await write(held, x => edit(unmarked(x))) } : { success: true }
  } })
  await relay.executeCommand('load_document', { bytes: three })
  assert.equal((await relay.executeCommand('export_document', {})).unplacedRevisions, undefined)
  edit = x => once(x, '<w:tc><w:tcPr/>' + gone + '</w:tc>', '')
  assert.equal((await relay.executeCommand('export_document', {})).unplacedRevisions, 1)
})

test('an insertion deleted again at the end of a paragraph gets a character after it, for the engine only', async () => {
  const again = `<w:ins ${by()}><w:del ${by('乙', 2)}>${dt('字')}</w:del></w:ins>`, opened = async body => read((await shapeForEngine(await docx(body))).bytes)
  assert.match(await opened(p(t('前') + again)), /<\/w:del><\/w:ins><w:del [^>]*w:author="乙" w:date="2026-12-01T00:00:00Z"><w:r><w:delText>\u2063<\/w:delText><\/w:r><\/w:del><\/w:p>/)
  assert.doesNotMatch(await opened(p(again + t('后')) + p(`<w:ins ${by()}>${t('加')}</w:ins>`) + p(`<w:del ${by()}>${dt('删')}</w:del>`)), /\u2063/, 'where nothing is lost')
  assert.doesNotMatch(await opened(p(t('自\u2063己')) + p(again)), /<w:delText>\u2063/, 'a file with such characters of its own')
  // Joined to the deletion before it, turned into plain text by a rejection, or typed after.
  const plain = p(t('前') + again)
  assert.equal(await through(plain, x => x.replace('字</w:delText></w:r></w:del></w:ins>', '字</w:delText></w:r></w:del></w:ins><w:bookmarkEnd w:id="9"/>').replace(/<w:del [^>]*><w:r><w:delText>(\u2063)<\/w:delText><\/w:r><\/w:del>/, t('$1后打的'))), (await read(await docx(p(t('前') + again + '<w:bookmarkEnd w:id="9"/>' + t('后打的'))))))
  assert.equal(await through(plain, x => x.replace(again, '')), await read(await docx(p(t('前')))), 'accepted: nothing is left of it')
})

test('a paragraph end that was added and deleted again gets back the half the engine drops', async () => {
  const both = `<w:rPr><w:ins ${by('甲', 5)}/><w:del ${by('乙', 6)}/></w:rPr>`, body = p('', both) + p(t('后') + `<w:ins ${by()}>${t('加')}</w:ins>`)
  const dropped = x => x.replace(/<w:ins w:id="5"[^>]*\/>/, '')
  assert.match(await through(body, dropped), /<w:rPr><w:ins [^>]*"甲"[^>]*\/><w:del w:id="6" [^>]*\/><\/w:rPr>/)
  assert.doesNotMatch(await through(body, x => dropped(x).replace(/<w:del w:id="6"[^>]*\/>/, '')), /<w:rPr><w:ins/, 'its deletion rejected')
})

{
  // The engine drops the insertion half of such an end, on an AI read as well as without one. It is put back by what the
  // paragraph says: no bookmark goes in, so none can be renamed, dropped or slide into the next paragraph on a read.
  const at = (author, id, day) => `w:id="${id}" w:author="${author}" w:date="2026-12-0${day}T01:00:00Z"`
  const end = id => `<w:rPr><w:ins ${at('甲', id, 1)}/><w:del ${at('甲', id + 1, 2)}/></w:rPr>`
  const again = (id, text) => `<w:ins ${at('甲', id, 1)}><w:del ${at('甲', id + 1, 2)}>${dt(text)}</w:del></w:ins>`
  const dropped = x => { assert.doesNotMatch(x, /_awd/, 'no bookmark goes in'); return x.replace(/<w:ins w:id="5\d"[^>]*\/>/g, '') }
  const endOf = (xml, i) => xml.match(/<w:p>(?:(?!<\/w:p>)[^])*<\/w:p>/g)[i].match(/^<w:p>(?:<w:pPr>((?:(?!<\/w:pPr>)[^])*)<\/w:pPr>)?/)[1] || ''
  const whole = /^<w:rPr><w:ins [^>]*"甲"[^>]*\/><w:del [^>]*\/><\/w:rPr>$/
  const nexts = {
    'plain text': t('隔开'),
    'the same insertion': `<w:ins ${at('甲', 70, 1)}>${t('新加')}</w:ins>${t('原有')}`,
    'another author’s insertion': `<w:ins ${at('乙', 70, 3)}>${t('新加')}</w:ins>${t('原有')}`,
    'a deletion': `<w:del ${at('乙', 70, 3)}>${dt('删掉')}</w:del>${t('原有')}`,
  }
  for (const [name, next] of Object.entries(nexts)) test('a paragraph end added and deleted again before a paragraph opening with ' + name, async () => {
    const back = await through(p(again(1, '先加后删'), end(51)) + p(next), dropped)
    assert.match(endOf(back, 0), whole, 'the paragraph keeps its end')
    assert.doesNotMatch(endOf(back, 1), /<w:ins|<w:del/, 'the next paragraph gets none')
  })
  test('the ends of several paragraphs in a row added and deleted again', async () => {
    const back = await through(p(again(1, '一'), end(51)) + p(again(3, '二'), end(53)) + p(again(5, '三'), end(55)) + p(t('隔开')), dropped)
    for (const i of [0, 1, 2]) assert.match(endOf(back, i), whole, 'paragraph ' + i)
    assert.equal(endOf(back, 3), '')
  })
  test('whitespace beside such a paragraph costs no time', async () => {
    const started = Date.now()
    await through(p(again(1, '先加后删'), end(51)) + p(' '.repeat(5000) + t('原有')), dropped)
    assert.ok(Date.now() - started < 1000, `took ${Date.now() - started} ms`)
  })
}

test('the end of a paragraph goes before section properties, empty ones too', async () => {
  const table = '<w:tbl><w:tblPr/><w:tr><w:tc><w:p/></w:tc></w:tr></w:tbl>'
  for (const sect of ['<w:sectPr/>', '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/></w:sectPr>']) {
    const body = p(`<w:del ${by()}>${dt('删')}</w:del>`, `<w:rPr><w:del ${by('甲', 5)}/></w:rPr>` + sect) + table + p('')
    assert.match(await through(body, x => x.replace(/<w:rPr><w:del [^>]*\/><\/w:rPr>/, '')), /<w:pPr><w:rPr><w:del [^>]*\/><\/w:rPr><w:sectPr/)
  }
})

test('a mark in deleted text is still ours under the name the engine gives it, in one place only', async () => {
  // The engine renames bookmarks in deleted text each time the final text is shown, as an AI read does.
  const renamed = (x, times = '_副本_1') => x.replace(/_is"/g, `_is${times}"`).replace(/(_awdsec_\w+_(?:odd|even|cont))"/g, `$1${times}"`)
  const gone = `<w:del ${by()}>${dt('删')}</w:del>`
  const table = `<w:tbl><w:tblPr/><w:tr><w:tc>${p(gone)}</w:tc></w:tr></w:tbl>`
  const bodies = [
    [p(gone, FRAME) + table + p(''), /<w:framePr [^>]*>/g],
    [p(t('一'), '<w:sectPr/>') + p(gone) + '<w:sectPr><w:type w:val="oddPage"/></w:sectPr>', /w:val="oddPage"/g],
  ]
  for (const [body, lost] of bodies) {
    const count = async change => {
      const back = await through(body, change)
      assert.doesNotMatch(back, /_awd/, 'none stays in the file')
      return (back.match(lost) || []).length
    }
    for (const times of ['_副本_1', '_副本_1_副本_1', '_Copy_1']) assert.equal(await count(x => renamed(x, times)), 1, times)
    const second = (x, name) => x.replace('<w:body>', `<w:body><w:p><w:bookmarkStart w:id="77" w:name="${(x.match(/_awd[^"]*_odd/) || x.match(/_awd[^"]*/))[0]}${name}"/><w:bookmarkEnd w:id="77"/></w:p>`)
    assert.equal(await count(x => renamed(second(x, ''))), 0, 'the same name in two places')
  }
})

test('a section keeps its odd-page start when it is copied, and loses it with its text', async () => {
  const sect = type => `<w:sectPr>${type && `<w:type w:val="${type}"/>`}<w:pgSz w:w="11906" w:h="16838"/></w:sectPr>`
  const body = p(t('一'), sect('')) + p(t('二')) + sect('oddPage')
  const { bytes } = await shapeForEngine(await docx(body))
  assert.match(await read(bytes), /_awdsec_\w+_1_odd".*w:val="nextPage"/)
  assert.equal((await through(body)).match(/w:val="oddPage"/g).length, 1)
  assert.doesNotMatch(await through(body, x => x.replace(/<w:bookmarkStart[^>]*_awdsec_\w+_1_odd[^>]*><w:bookmarkEnd[^>]*>/, '')), /oddPage|_awdsec_/)
  const foreign = '<w:bookmarkStart w:id="5" w:name="_awdsec_abcdefgh_0_even"/><w:bookmarkEnd w:id="5"/>'
  assert.doesNotMatch(await through(body, x => x.replace('<w:body><w:p>', '<w:body><w:p>' + foreign)), /evenPage/, 'a mark of another file says nothing')
})

// What the engine writes back is copied from its exports: the properties first among the paragraph's own, and a mark at the
// start of a section begun at the end of the paragraph before.
const A4 = '<w:pgSz w:w="11906" w:h="16838"/>', LAND = '<w:pgSz w:w="16838" w:h="11906" w:orient="landscape"/>'
const section = (inner = '', type = '') => `<w:sectPr>${type && `<w:type w:val="${type}"/>`}${inner}</w:sectPr>`
const headed = ids => ids.map(([when, id]) => `<w:headerReference w:type="${when}" r:id="${id}"/>`).join('')
const sectionsIn = xml => xml.match(/<w:sectPr>.*?<\/w:sectPr>/g)
const reordered = xml => xml.replace(/<w:pPr>(.*?)(<w:sectPr>.*?<\/w:sectPr>)<\/w:pPr>/g, '<w:pPr>$2$1<w:jc w:val="start"/></w:pPr>')
const asEngine = xml => reordered(xml).replace(/<\/w:p>(<w:p>(?:<w:pPr>.*?<\/w:pPr>)?)(<w:bookmarkStart [^>]*_awdsec_[^>]*>)/g, '$2</w:p>$1')

test('each section gets its own start back, wherever the engine puts its mark', async () => {
  const body = p(t('一'), section(A4)) + p(t('二'), section(A4, 'oddPage')) + p(t('三'), section(LAND, 'evenPage')) + p(t('四')) + section(A4)
  for (const engine of [xml => xml, reordered, asEngine]) {
    assert.deepEqual(sectionsIn(await through(body, engine)).map(s => s.match(/w:type w:val="(\w+)"/)?.[1] || 'nextPage'), ['nextPage', 'oddPage', 'evenPage', 'nextPage'])
  }
})

test('a continuous section on other paper, or with a first page of its own, is opened on the next page and comes back', async () => {
  const other = p(t('一'), section(A4)) + p(t('二')) + section(LAND, 'continuous')
  assert.match(await read((await shapeForEngine(await docx(other))).bytes), /_1_cont".*"nextPage"/)
  assert.equal(sectionsIn(await through(other, asEngine))[1], section(LAND, 'continuous'))
  const headers = { header1: p(t('常')) }, first = p(t('一'), section(headed([['default', 'header1']]) + A4)) + p(t('二')) + section(A4 + '<w:titlePg/>', 'continuous')
  assert.match(await read((await shapeForEngine(await docx(first, { headers }))).bytes), /_1_cont".*"nextPage"/)
  assert.equal(sectionsIn(await through(first, asEngine, { headers }))[1], section('<w:type w:val="continuous"/>' + A4 + '<w:titlePg/>').replace('<w:type', '<w:headerReference w:type="first" r:id="awdBlank_header"/><w:type'))
})

test('a first page with no header of its own anywhere gets a blank one, which the engine would fill with the usual one', async () => {
  const headers = { header1: p(t('常')), footer1: p(t('脚')) }, usual = '<w:headerReference w:type="default" r:id="header1"/><w:footerReference w:type="default" r:id="footer1"/>'
  const opened = async (one, two) => (await shapeForEngine(await docx(p(t('一'), section(one)) + p(t('二')) + section(two), { headers }))).bytes
  const bytes = await opened(usual + A4, A4 + '<w:titlePg/>'), rels = await (await JSZip.loadAsync(bytes)).file('word/_rels/document.xml.rels').async('string')
  for (const [kind, root] of [['header', 'hdr'], ['footer', 'ftr']]) {
    assert.ok(sectionsIn(await read(bytes))[1].includes(`<w:${kind}Reference w:type="first" r:id="awdBlank_${kind}"/>`))
    assert.match(rels, new RegExp(`Id="awdBlank_${kind}" Type="[^"]*/${kind}" Target="awdBlank_${kind}.xml"`))
    assert.match(await read(bytes, `awdBlank_${kind}`), new RegExp(`^<w:${root} xmlns:w="[^"]+"><w:p/></w:${root}>$`))
  }
  assert.doesNotMatch(await read(await opened(usual + A4 + '<w:titlePg/>', A4)), /awdBlank_/, 'the engine leaves the first page of the file blank')
  assert.doesNotMatch(await read(await opened(A4, A4 + '<w:titlePg/>')), /awdBlank_/, 'nothing to repeat')
  const cover = sectionsIn(await read(await opened(usual.replace('"default" r:id="header1"', '"first" r:id="header1"') + A4 + '<w:titlePg/>', A4)))[0]
  assert.match(cover, /<w:footerReference w:type="first" r:id="awdBlank_footer"\/>/, 'a cover with a header of its own and no footer')
  assert.doesNotMatch(cover, /awdBlank_header/)
  // Named before the usual header, the first-page footer would be lost.
  const early = sectionsIn(await read(await opened('<w:footerReference w:type="first" r:id="footer1"/><w:headerReference w:type="default" r:id="header1"/>' + A4 + '<w:titlePg/>', A4)))[0]
  assert.deepEqual([...early.matchAll(/r:id="(\w+)"/g)].map(m => m[1]), ['header1', 'awdBlank_header', 'footer1'])
})

test('a first page gets a blank header also where the usual one has no words', async () => {
  const headers = { header1: p(t('甲')), header2: p(''), header3: p('', '<w:pBdr><w:bottom w:val="double" w:sz="12" w:space="1" w:color="FF0000"/></w:pBdr>'), footer1: p(''), header4: p(t('封面')) }
  const ref = (kind, type, id) => `<w:${kind}Reference w:type="${type}" r:id="${id}"/>`, blank = kind => ref(kind, 'first', 'awdBlank_' + kind)
  const opened = async (...list) => sectionsIn(await read((await shapeForEngine(await docx(list.map((one, i) => i < list.length - 1 ? p(t('字'), section(one)) : p(t('字')) + section(one)).join(''), { headers }))).bytes))
  const usual = ref('header', 'default', 'header1') + A4, first = '<w:titlePg/>'
  for (const id of ['header2', 'header3']) {
    const later = (await opened(usual, ref('header', 'default', id) + A4 + first))[1]
    assert.ok(later.includes(blank('header')), id + ': else the engine shows the header of the section before')
    assert.doesNotMatch(later, /awdBlank_footer/, 'no section has a footer')
  }
  assert.ok((await opened(usual, ref('header', 'default', 'header2') + A4, A4 + first))[2].includes(blank('header')), 'taken over from the section before')
  const cover = (await opened(ref('footer', 'default', 'footer1') + ref('header', 'first', 'header4') + A4 + first))[0]
  assert.ok(cover.includes(blank('footer')), 'a cover with a header of its own and an empty footer')
})

test('a section that runs on in the one before gets no blank first-page footer, and the next one with a first page does', async () => {
  const parts = { headers: { footer1: p(t('脚')), header1: p(t('丙')) } }, FIRST = '<w:titlePg/>', usual = '<w:footerReference w:type="default" r:id="footer1"/>'
  const blanks = async (...list) => sectionsIn(await read((await shapeForEngine(await docx(list.map(([own, type], i) => i < list.length - 1 ? p(t('字'), section(own, type)) : p(t('字')) + section(own, type)).join(''), parts))).bytes)).map(one => one.includes('awdBlank_footer'))
  const cover = [usual + A4 + FIRST], on = [A4 + FIRST, 'continuous'], next = [A4 + FIRST]
  assert.deepEqual(await blanks(cover, on, next), [false, false, true])
  assert.deepEqual(await blanks(cover, on, ['<w:headerReference w:type="default" r:id="header1"/>' + A4 + FIRST]), [false, false, true])
  assert.deepEqual(await blanks(cover, on, on), [false, false, false])
  assert.deepEqual(await blanks(cover, on, on, next, next), [false, false, false, true, false], 'taken over from there on')
  assert.deepEqual(await blanks(cover, [LAND + FIRST, 'continuous'], next), [false, true, false], 'on other paper it is opened on a new page')
  assert.deepEqual(await blanks([usual + A4], on, next), [false, true, false], 'so it is where the one before has no first page')
})

test('the first-page header and footer are opened behind the others, the header first', async () => {
  const headers = { header1: p(t('首')), header2: p(t('双')), footer1: p(t('脚')), footer2: p(''), footer3: p(t('双')) }
  const ref = (kind, type, id) => `<w:${kind}Reference w:type="${type}" r:id="${id}"/>`
  const H1 = ref('header', 'first', 'header1'), HE = ref('header', 'even', 'header2'), FD = ref('footer', 'default', 'footer1'), F1 = ref('footer', 'first', 'footer2'), FE = ref('footer', 'even', 'footer3')
  const order = async (...refs) => [...sectionsIn(await read((await shapeForEngine(await docx(p(t('一')) + section(refs.join('') + A4 + '<w:titlePg/>'), { headers }))).bytes))[0].matchAll(/<w:\w+Reference [^>]*>/g)].map(m => m[0])
  for (const refs of [[H1, FD, F1], [FD, H1, F1], [FD, F1, H1], [F1, H1, FD], [F1, FD, H1], [H1, F1, FD]]) assert.deepEqual(await order(...refs), [FD, H1, F1], refs.join(''))
  // Those of even pages keep their place.
  assert.deepEqual(await order(H1, FE, F1, FD, HE), [FE, FD, HE, H1, F1])
  assert.deepEqual(await order(F1, H1, HE, FD, FE), [HE, FD, FE, H1, F1])
})

test('a continuous section keeps its page numbers and has no first page the engine gives it', async () => {
  const headers = { header1: p(t('常')), header2: p(t('首')) }, own = A4 + '<w:pgNumType w:fmt="lowerRoman" w:start="3"/>'
  const body = p(t('一'), section(headed([['default', 'header1'], ['first', 'header2']]) + A4 + '<w:titlePg/>')) + p(t('二')) + section(own, 'continuous')
  // The engine leaves the numbers out and writes the first page of the section before.
  const back = sectionsIn(await through(body, xml => asEngine(xml).replace(own, A4 + '<w:titlePg/>'), { headers }))[1]
  assert.equal(back.replace(/<w:pgNumType [^>]*>/, ''), section(A4, 'continuous'))
  assert.match(back, /<w:pgNumType w:fmt="lowerRoman" w:start="3"\/>/)
})

test('a text box in the paragraph of a section break belongs to the section before it', async () => {
  const box = `<w:r><w:pict><w:txbxContent>${p(t('框'))}</w:txbxContent></w:pict></w:r>`
  const body = p(t('一') + box, section(A4)) + p(t('二')) + section(LAND, 'continuous'), opened = await read((await shapeForEngine(await docx(body))).bytes)
  const at = opened.search(/<w:bookmarkStart [^>]*_awdsec_[0-9a-z]+_1_/)
  assert.ok(at > opened.indexOf('框') && at < opened.indexOf('二'))
})

test('a section that starts with a table after a continuous one keeps its start', async () => {
  const table = `<w:tbl><w:tr><w:tc>${p(t('表'))}</w:tc></w:tr></w:tbl>`
  const saved = async (type, first) => sectionsIn(await through(p(t('一'), section(A4)) + p(t('二'), section(A4, 'continuous')) + first + p(t('三')) + section(A4, type), xml => { const at = xml.lastIndexOf('<w:sectPr'); return xml.slice(0, at) + section(A4, 'continuous') + xml.slice(xml.indexOf('</w:sectPr>', at) + 11) }))[2]
  assert.match(await saved('nextPage', table), /w:val="nextPage"/)
  assert.match(await saved('oddPage', table), /w:val="oddPage"/)
  assert.match(await saved('nextPage', ''), /w:val="continuous"/, 'made continuous since')
})

test('a page break at the end of a section stays when the next one runs on', async () => {
  const PAGE = '<w:r><w:br w:type="page"/></w:r>', body = (end, type = 'continuous') => p(t('一')) + p(end, section(A4)) + p(t('二')) + section(LAND, type)
  // Left as they are the engine drops the section, or the break: it gets a section on the next page and no break.
  const given = await read((await shapeForEngine(await docx(body(PAGE)))).bytes)
  assert.doesNotMatch(given, /w:type="page"/)
  assert.match(sectionsIn(given)[1], /"nextPage"/)
  const engine = xml => asEngine(xml).replace(/<w:r><w:br w:type="page"\/><\/w:r>/, '')
  const back = await through(body(PAGE), engine)
  assert.match(back, /<\/w:sectPr>(?:(?!<w:p>)[^])*<w:r><w:br w:type="page"\/><\/w:r><\/w:p><w:p>/)
  assert.match(sectionsIn(back)[1], /"continuous"/)
  assert.equal((await through(body(PAGE), xml => asEngine(xml).replace(/(<\/w:sectPr>)((?:(?!<\/w:p>)[^])*)<\/w:p>/, `$1$2${PAGE}</w:p>`))).split(PAGE).length, 2, 'not twice when it is there')
  assert.equal((await through(body(PAGE + PAGE), asEngine)).split(PAGE).length, 3, 'both of two')
  assert.doesNotMatch(await through(body(PAGE + t('后')), engine), /w:type="page"/, 'words follow it')
  assert.doesNotMatch(await through(body(`<w:ins ${by()}>${PAGE}</w:ins>`), engine), /w:type="page"/, 'a tracked one is not put back as settled')
  const beside = await through(body(`<w:ins ${by()}>${t('加')}</w:ins>${PAGE}`), engine)
  assert.match(beside, /<\/w:ins>(?:(?!<w:ins)[^])*<w:br w:type="page"\/>/, 'words added beside it are another matter')
  assert.doesNotMatch(await through(body(''), asEngine), /w:type="page"/)
})

test('page number formats and a next-column start the engine does not write come back, unless set differently since', async () => {
  const body = p(t('一'), section(A4 + '<w:pgNumType w:fmt="numberInDash"/>')) + p(t('二'), section(A4, 'nextColumn')) + p(t('三')) + section(A4 + '<w:pgNumType w:start="1" w:chapStyle="1" w:chapSep="hyphen"/>')
  const engine = xml => asEngine(xml).replace('w:fmt="numberInDash"', 'w:fmt="decimal"').replace('"nextColumn"', '"nextPage"').replace(' w:chapStyle="1" w:chapSep="hyphen"', ' w:fmt="decimal"')
  const back = sectionsIn(await through(body, engine))
  assert.match(back[0], /w:fmt="numberInDash"/)
  assert.match(back[1], /"nextColumn"/)
  assert.match(back[2], /w:start="1" w:chapStyle="1" w:chapSep="hyphen"/)
  const set = sectionsIn(await through(body, xml => engine(xml).replace('w:fmt="decimal"', 'w:fmt="upperRoman"')))
  assert.match(set[0], /w:fmt="upperRoman"/)
})

/** Opens `body` with the export made right after it; gives what a save holds after `user` changed what `engine` made of it. */
async function laidOut(body, engine, parts = {}) {
  const { bytes, state } = await shapeForEngine(await docx(body, parts))
  const first = await restoreFromEngine(await write(bytes, engine), state, [], new Set(), undefined, true)
  const save = async (user = xml => xml) => sectionsIn(await read(await restoreFromEngine(await write(bytes, xml => user(engine(xml))), state)))
  return { first: sectionsIn(await read(first)), save }
}
const TWO = '<w:cols w:num="2" w:space="425"/>', UNEQUAL = '<w:cols w:num="2" w:sep="1" w:equalWidth="0"><w:col w:w="5670" w:space="200"/><w:col w:w="2835"/></w:cols>'
const margins = (left, header = 851, gutter = 0) => `<w:pgMar w:top="1440" w:right="1800" w:bottom="1440" w:left="${left}" w:header="${header}" w:footer="992" w:gutter="${gutter}"/>`
const BORDERS = '<w:pgBorders w:offsetFrom="page"><w:top w:val="single" w:sz="4" w:space="24" w:color="auto"/></w:pgBorders>'

test('what the engine changes in a section nobody touched comes back, in schema order', async () => {
  const rest = margins(1800, 708, 567) + BORDERS + '<w:pgNumType w:start="3"/>' + TWO + '<w:vAlign w:val="center"/><w:textDirection w:val="tbRl"/><w:docGrid w:type="lines" w:linePitch="312"/>'
  const engine = xml => xml.replace(rest, margins(1800, 0) + '<w:pgNumType w:start="3"/><w:textDirection w:val="lrTb"/><w:docGrid w:type="default" w:linePitch="100"/>')
  const { first, save } = await laidOut(p(t('一')) + section(A4 + rest), engine)
  assert.deepEqual(first, [section(A4 + rest)])
  assert.deepEqual(await save(), [section(A4 + rest)])
  assert.deepEqual(await save(xml => xml.replace('w:left="1800"', 'w:left="2400"')), [section(A4 + rest.replace('w:left="1800"', 'w:left="2400"'))], 'a margin set since stays, beside the others')
  const bordered = (await save(xml => xml.replace('<w:pgNumType', BORDERS.replace('single', 'double') + '<w:pgNumType')))[0]
  assert.match(bordered, /"double"/)
  assert.doesNotMatch(bordered, /"single"/)
})

test('what the engine changes comes back in a file whose headers are gone through as well', async () => {
  const body = p(`<w:ins ${by()}>${PICTURE}</w:ins>`) + section(headed([['default', 'header1']]) + A4 + margins(1800) + BORDERS)
  const { first, save } = await laidOut(body, xml => xml.replace(BORDERS, '').replace('w:left="1800"', 'w:left="1900"'), { headers: { header1: p(t('页眉')) } })
  assert.match(first[0], /w:left="1800".*<w:pgBorders/)
  assert.deepEqual(await save(), first)
})

test('the same written another way is left as the engine writes it', async () => {
  const body = p(t('一')) + section('<w:pgSz w:w="11907" w:h="16840"/>' + margins(1800) + '<w:cols w:space="425"/><w:docGrid w:linePitch="312"/>')
  const written = section(A4 + margins(1801) + '<w:paperSrc w:first="0" w:other="0"/><w:cols w:num="1"/><w:vAlign w:val="top"/><w:textDirection w:val="lrTb"/><w:docGrid w:type="default" w:linePitch="100"/>')
  assert.deepEqual((await laidOut(body, xml => xml.replace(/<w:sectPr>.*<\/w:sectPr>/, written))).first, [written])
})

test('a file laid out as it was is handed on as the same object when saved', async () => {
  const { bytes, state } = await shapeForEngine(await docx(p(t('一')) + section(A4 + margins(1800))))
  assert.equal(await restoreFromEngine(bytes, state, [], new Set(), undefined, true), bytes)
  assert.equal(await restoreFromEngine(bytes, state), bytes)
})

test('a header at a fixed height comes back without the first-page one the engine names itself, or the file would not open again', async () => {
  const fixed = margins(1800).replace('w:top="1440"', 'w:top="-1440"'), title = '<w:titlePg/>', refs = headed([['default', 'header1']]), more = headed([['first', 'header2'], ['default', 'header1']])
  const engine = xml => xml.replaceAll('w:top="-1440"', 'w:top="1440"').replaceAll(refs, more), parts = { headers: { header1: p(t('页眉')), header2: p(t('首页')) } }
  const two = own => p(t('一'), section(refs + A4 + fixed)) + p(t('二')) + section((own ? more : refs) + A4 + fixed + own)
  assert.deepEqual(await (await laidOut(two(''), engine, parts)).save(), [section(more + A4 + fixed), section(refs + A4 + fixed)])
  assert.match((await (await laidOut(two(title), engine, parts)).save())[1], /"first".*w:top="-1440".*titlePg/, 'one that is shown stays')
})

test('page setup the user changes, and sections the user adds or takes away, stay', async () => {
  const body = p(t('一'), section(A4 + margins(1800) + BORDERS)) + p(t('二'), section(LAND + margins(1000), 'continuous')) + p(t('三')) + section(A4 + margins(1200) + TWO, 'continuous')
  // Known from real files: the first section loses its borders, one that runs on its margins, the last one its start.
  const engine = xml => xml.replace(BORDERS, '').replace('w:left="1000"', 'w:left="1800"').replace(/continuous(?!.*continuous)/, 'nextPage')
  const { first, save } = await laidOut(body, engine), [one, two, three] = [section(A4 + margins(1800) + BORDERS), section(LAND + margins(1000), 'continuous'), section(A4 + margins(1200) + TWO, 'continuous')]
  assert.deepEqual(first, [one, two, three])
  assert.deepEqual(await save(), [one, two, three])
  const turned = await save(xml => xml.replace(LAND, A4).replace('w:left="1200"', 'w:left="900"').replace('w:num="2"', 'w:num="3"'))
  assert.deepEqual(turned, [one, section(A4 + margins(1000), 'continuous'), three.replace('1200', '900').replace('w:num="2"', 'w:num="3"')])
  const cover = section(A4 + margins(500))
  assert.deepEqual(await save(xml => xml.replace('<w:body>', '<w:body>' + p(t('封'), cover))), [cover, one, two, three], 'a break added in front')
  const split = await save(xml => xml.replace(/(<w:p>(?:(?!<w:p>).)*二)/, p(t('半'), section(LAND + margins(1800))) + '$1'))
  assert.equal(split.length, 4)
  assert.deepEqual([split[0], split[2], split[3]], [one, two, three], 'a break added in the middle')
  const joined = await save(xml => xml.replace(/<w:sectPr>(?:(?!<w:sectPr>).)*landscape.*?<\/w:sectPr>/, ''))
  assert.equal(joined.length, 2, 'a break deleted')
  assert.equal(joined[0], one)
  assert.match(joined[1], /w:left="1200"/)
  assert.match(joined[1], /w:num="2"/)
})

test('a start and columns the engine gives a section come back only while they are the ones it gave', async () => {
  const numbers = '<w:pgNumType w:fmt="lowerRoman"/>', last = xml => xml.lastIndexOf('<w:sectPr>'), end = by => xml => { const at = last(xml); return xml.slice(0, at) + by + xml.slice(xml.indexOf('</w:sectPr>', at) + 11) }
  const { save } = await laidOut(p(t('一'), section(A4 + UNEQUAL)) + p(t('二')) + section(A4 + numbers + UNEQUAL, 'nextColumn'), end(section(A4, 'continuous')))
  assert.equal((await save())[1], section(A4 + numbers + UNEQUAL, 'nextColumn'))
  assert.match((await save(end(section(A4 + TWO.replace('2', '3'), 'continuous'))))[1], /w:num="3"/)
  const page = await laidOut(p(t('一'), section(A4)) + p(t('二')) + section(A4), end(section(A4, 'continuous')))
  assert.equal((await page.save())[1], section(A4), 'the next page written as running on')
  assert.equal((await page.save(end(section(A4, 'oddPage'))))[1], section(A4, 'oddPage'))
})

test('facing pages stay mirrored, and a file without them does not get them', async () => {
  const settings = '<w:zoom w:percent="100"/>', file = async mirror => write(await docx(p(t('一')) + section(A4 + margins(1800)), { mode: 15 }), x => x.replace(/(<w:settings[^>]*>)/, '$1' + settings + mirror), 'settings')
  const lose = bytes => write(bytes, x => x.replace('<w:mirrorMargins/>', ''), 'settings')
  const { bytes, state } = await shapeForEngine(await file('<w:mirrorMargins/>')), lost = await lose(bytes)
  for (const opening of [true, false]) assert.match(await read(await restoreFromEngine(lost, state, [], new Set(), undefined, opening), 'settings'), /<w:zoom w:percent="100"\/><w:mirrorMargins\/>/)
  const kept = await shapeForEngine(await file('<w:mirrorMargins/>'))
  await restoreFromEngine(kept.bytes, kept.state, [], new Set(), undefined, true)
  assert.doesNotMatch(await read(await restoreFromEngine(await lose(kept.bytes), kept.state), 'settings'), /mirrorMargins/, 'the engine keeps it, so it was switched off since')
})

test('a first-page header taken over from a section that does not use it is written out', async () => {
  const headers = { header1: p(t('常')), header2: p(t('首')) }, before = headed([['default', 'header1'], ['first', 'header2']]) + A4
  const opened = async (one, two) => sectionsIn(await read((await shapeForEngine(await docx(p(t('一'), section(one)) + p(t('二')) + section(two), { headers }))).bytes))
  assert.equal((await opened(before, A4 + '<w:titlePg/>'))[1], section(headed([['first', 'header2']]) + A4 + '<w:titlePg/>'))
  assert.equal((await opened(before + '<w:titlePg/>', A4 + '<w:titlePg/>'))[1], section(A4 + '<w:titlePg/>'), 'the section before uses it: the engine carries it on')
})

test('what the user does to the sections stays', async () => {
  const body = p(t('一'), section(A4)) + p(t('二'), section(LAND, 'oddPage')) + p(t('三')) + section(A4)
  const turned = sectionsIn(await through(body, xml => asEngine(xml).replace('w:w="16838" w:h="11906" w:orient="landscape"', 'w:w="11906" w:h="16838"')))
  assert.deepEqual(turned, [section(A4), section(A4, 'oddPage'), section(A4)])
  const joined = sectionsIn(await through(body, xml => asEngine(xml.replace(/<w:pPr><w:sectPr>.*?<\/w:sectPr><\/w:pPr>/, ''))))
  assert.equal(joined.length, 2, 'a break deleted')
  assert.doesNotMatch(joined[0], /oddPage/, 'the section it leaves starts where the first one did')
  const split = sectionsIn(await through(body, xml => asEngine(xml).replace('<w:body>', '<w:body>' + p(t('封面'), section(LAND)))))
  assert.deepEqual(split.map(s => /oddPage/.test(s)), [false, false, true, false], 'a break added')
})

/** As `through`, with the export made right after opening restored first; `user`: what is done in the editor afterwards. */
async function afterOpening(body, engine, user, parts = {}) {
  const { bytes, state } = await shapeForEngine(await docx(body, parts))
  await restoreFromEngine(await write(bytes, engine), state, [], new Set(), undefined, true)
  return sectionsIn(await read(await restoreFromEngine(await write(bytes, xml => user(engine(xml))), state)))
}

test('what the editor shows of a section and the user sets back to the default is not put back', async () => {
  const numbers = '<w:pgNumType w:fmt="lowerRoman" w:start="3"/>', own = A4 + numbers
  const headers = { header1: p(t('常')), header2: p(t('首')) }, both = headed([['default', 'header1'], ['first', 'header2']])
  const body = p(t('一'), section(both + A4)) + p(t('二')) + section(own, 'continuous'), last = (xml, edit) => { const at = xml.lastIndexOf('<w:sectPr'); return xml.slice(0, at) + edit(xml.slice(at)) }
  // The engine wrote the numbers on opening, so they were there to be taken away.
  assert.equal((await afterOpening(body, asEngine, xml => last(xml, x => x.replace(numbers, '')), { headers }))[1], section(A4, 'continuous'))
  // It did not: nobody has seen them, and they come back.
  const without = xml => last(asEngine(xml), x => x.replace(numbers, ''))
  assert.match((await afterOpening(body, without, xml => xml, { headers }))[1], /<w:pgNumType w:fmt="lowerRoman" w:start="3"\/>/)
  // A first page of its own, set or taken away in the editor.
  const titled = xml => last(xml, x => x.replace('</w:sectPr>', '<w:titlePg/></w:sectPr>'))
  assert.match((await afterOpening(p(t('一'), section(both + A4)) + p(t('二')) + section(A4, 'continuous'), asEngine, titled, { headers }))[1], /<w:titlePg\/>/)
  assert.doesNotMatch((await afterOpening(p(t('一'), section(both + A4 + '<w:titlePg/>')) + p(t('二')) + section(A4, 'continuous'), xml => titled(asEngine(xml)), xml => xml, { headers }))[1], /<w:titlePg/)
  // A chapter number the engine wrote and the user took away.
  const chapter = ' w:chapStyle="1" w:chapSep="hyphen"', chapters = p(t('一')) + section(A4 + `<w:pgNumType w:fmt="decimal"${chapter}/>`)
  assert.doesNotMatch((await afterOpening(chapters, xml => xml, xml => xml.replace(chapter, '')))[0], /chapStyle/)
  assert.match((await afterOpening(chapters, xml => xml.replace(chapter, ''), xml => xml))[0], /w:chapStyle="1"/)
  // A section that ran on, made to start on a new page.
  const runs = p(t('一'), section(A4)) + p(t('二'), section(A4 + numbers, 'continuous')) + p(t('三')) + section(A4)
  assert.match((await afterOpening(runs, asEngine, xml => xml.replace('"continuous"', '"nextPage"')))[1], /"nextPage"/)
})

test('a paragraph moved into another section does not give that one another start', async () => {
  const first = /<w:p><w:bookmarkStart [^>]*_1_\w+"\/><w:bookmarkEnd [^>]*\/><w:r>.*?<\/w:p>/
  const moved = xml => { const [m] = xml.match(first); return xml.replace(m, '').replace(/(<w:p><w:bookmarkStart [^>]*_2_is")/, m + '$1') }
  const of = (type, inner = A4) => p(t('一'), section(A4)) + p(t('二首')) + p(t('二尾'), section(inner, type)) + p(t('三首')) + section(A4)
  const starts = sections => sections.map(s => s.match(/w:type w:val="(\w+)"/)?.[1] || 'nextPage')
  assert.deepEqual(starts(await afterOpening(of('oddPage'), xml => xml, xml => xml)), ['nextPage', 'oddPage', 'nextPage'])
  assert.deepEqual(starts(await afterOpening(of('oddPage'), xml => xml, moved)), ['nextPage', 'nextPage', 'nextPage'])
  // More than a blank page hangs on it, and the same marks are there after one break is deleted and another added.
  await assert.rejects(afterOpening(of('continuous', LAND), xml => xml, moved), /not recognised/)
  // The mark gone with its paragraph: still the section it was.
  assert.deepEqual(starts(await afterOpening(of('continuous', LAND), xml => xml, xml => xml.replace(first, ''))), ['nextPage', 'continuous', 'nextPage'])
})

test('a paragraph that says it has no page break before it keeps the one in it', async () => {
  const none = '<w:pageBreakBefore w:val="0"/>', br = '<w:r><w:br w:type="page"/></w:r>', say = (style, inner = '') => `<w:p><w:pPr>${style && `<w:pStyle w:val="${style}"/>`}<w:keepNext w:val="0"/>${none}<w:jc w:val="center"/></w:pPr>${inner}${t('附件')}</w:p>`
  const styled = async body => {
    const zip = await JSZip.loadAsync(await docx(body))
    return zip.file('word/styles.xml', `<w:styles>${styles}</w:styles>`).generateAsync({ type: 'uint8array' })
  }
  const opened = async body => read((await shapeForEngine(await styled(body))).bytes)
  const styles = '<w:style w:type="paragraph" w:default="1" w:styleId="a"/><w:style w:type="paragraph" w:styleId="1"><w:pPr><w:pageBreakBefore/></w:pPr></w:style><w:style w:type="paragraph" w:styleId="2"><w:basedOn w:val="1"/></w:style>'
  assert.equal(await opened(say('', br) + say('a')), await opened((say('', br) + say('a')).replaceAll(none, '')))
  for (const style of ['1', '2']) assert.match(await opened(say(style, br)), /pageBreakBefore w:val="0"/, 'its style puts one there')
  const plain = await styled(say('') + say('a'))
  assert.equal((await shapeForEngine(plain)).bytes, plain, 'no break, nothing to do')
})

test('a section whose mark the engine puts into the next one on opening is still told', async () => {
  const body = `<w:tbl><w:tblPr/><w:tr><w:tc><w:p/></w:tc></w:tr></w:tbl>` + p('', section(A4 + margins(1800))) + p(t('二')) + section(LAND + margins(1800))
  // It drops the empty paragraph after the table and writes another margin.
  const engine = xml => {
    const mark = xml.match(/<w:bookmarkStart [^>]*_0_is"\/><w:bookmarkEnd [^>]*>/)[0]
    return xml.replace(mark, '').replace(/(<w:bookmarkStart [^>]*_1_is")/, mark + '$1').replaceAll('w:left="1800"', 'w:left="1700"')
  }
  const same = [section(A4 + margins(1800)), section(LAND + margins(1800))]
  assert.deepEqual(await afterOpening(body, engine, xml => xml), same)
  assert.deepEqual(await afterOpening(body, engine, xml => xml.replace('二', '二改')), same)
})

test('a section whose mark is in the one before it as well is told from that one', async () => {
  const body = p(t('一'), section(A4)) + p('', section(A4, 'continuous')) + p('', section(LAND)) + p(t('四')) + section(A4)
  const engine = xml => { const [mark] = xml.match(/<w:bookmarkStart [^>]*_2_is"\/><w:bookmarkEnd [^>]*>/); return xml.replace(/<w:bookmarkStart [^>]*_1_\w+"/, mark + '$&') }
  const same = [section(A4), section(A4, 'continuous'), section(LAND), section(A4)]
  assert.deepEqual(await afterOpening(body, engine, xml => xml), same)
  assert.deepEqual(await afterOpening(body, engine, xml => xml.replace('四', '四改')), same)
  // That one's own paragraph taken away into the next: which is which is still not known.
  const first = /<w:p><w:bookmarkStart [^>]*_1_\w+"\/><w:bookmarkEnd [^>]*\/><w:r>.*?<\/w:p>/
  const twice = xml => { const [mark] = xml.match(/<w:bookmarkStart [^>]*_2_is"\/><w:bookmarkEnd [^>]*>/); return xml.replace(/<w:r>(?:(?!<w:r>).)*二尾/, mark + '$&') }
  const moved = xml => { const [m] = xml.match(first); return xml.replace(m, '').replace(/(<w:p><w:bookmarkStart [^>]*_2_is"(?:(?!<w:p>).)*三首)/, m + '$1') }
  const two = p(t('一'), section(A4)) + p(t('二首')) + p(t('二尾'), section(LAND, 'continuous')) + p(t('三首')) + section(A4)
  assert.deepEqual(await afterOpening(two, twice, xml => xml), [section(A4), section(LAND, 'continuous'), section(A4)])
  await assert.rejects(afterOpening(two, twice, moved), /not recognised/)
})

test('first-page headers a tracked change remembers stay in the change', async () => {
  const headers = { header1: p(t('常')), header2: p(t('旧首')), footer1: p(t('脚')) }
  const change = `<w:sectPrChange ${by()}><w:sectPr><w:headerReference w:type="first" r:id="header2"/>${A4}</w:sectPr></w:sectPrChange>`
  const live = '<w:footerReference w:type="first" r:id="footer1"/><w:headerReference w:type="default" r:id="header1"/>' + A4 + '<w:titlePg/>'
  const opened = await read((await shapeForEngine(await docx(p(t('一')) + `<w:sectPr>${live}${change}</w:sectPr>`, { headers }))).bytes)
  const [own, rest] = opened.split('<w:sectPrChange')
  assert.deepEqual([...own.matchAll(/r:id="(\w+)"/g)].map(m => m[1]), ['header1', 'awdBlank_header', 'footer1'])
  assert.equal('<w:sectPrChange' + rest.slice(0, rest.indexOf('</w:sectPr></w:body>')), change)
})

test('an older Word mode is kept from the engine and written back', async () => {
  const table = `<w:tbl><w:tblPr/><w:tr><w:tc>${p(t('签字  '))}</w:tc></w:tr></w:tbl>`, file = await docx(table + p(''), { mode: 12 })
  const { bytes, state } = await shapeForEngine(file)
  assert.doesNotMatch(await read(bytes, 'settings'), /compatibilityMode/)
  const exported = await write(bytes, x => x.replace('</w:compat>', '<w:compatSetting w:name="compatibilityMode" w:uri="http://schemas.microsoft.com/office/word" w:val="15"/></w:compat>'), 'settings')
  assert.match(await read(await restoreFromEngine(exported, state), 'settings'), /compatibilityMode"[^>]*w:val="12"/)
  const current = await docx(table + p('')), opened = await shapeForEngine(current)
  assert.equal(opened.bytes, current, 'the current mode is no concern')
  assert.equal(opened.state.mode, '')
})

// ---- the relay

const FORMATTED = p(t('x'), `<w:jc w:val="center"/><w:pPrChange ${by()}><w:pPr/></w:pPrChange>`)
const ODD = p(t('一'), '<w:sectPr/>') + p(t('二')) + '<w:sectPr><w:type w:val="oddPage"/></w:sectPr>'
function editor() {
  const sent = [], held = {}
  const relay = withEngineShape({ dispose() { held.disposed = true }, async executeCommand(action, params) {
    sent.push([action, params])
    if (action === 'load_document') { if (held.refuse) return { success: false, message: 'no' }; if (params.bytes) held.bytes = params.bytes }
    if (action === 'export_document') return held.disposed ? { success: false, message: 'disposed' } : { success: true, bytes: held.bytes, editGen: 4, ...(params?.revisionMarks ? { revisionMarks: [] } : {}) }
    return { success: true, action }
  } })
  return { relay, sent, held }
}

test('commands sent while a file is being reworded go after it, in order', async () => {
  const { relay, sent } = editor(), file = await docx(ODD)
  const all = [relay.executeCommand('load_document', { bytes: file }), relay.executeCommand('get_doc_kind'), relay.executeCommand('export_document', { name: 'a.docx' })]
  const [, , saved] = await Promise.all(all)
  assert.deepEqual(sent.map(([action]) => action), ['load_document', 'get_doc_kind', 'export_document'])
  assert.match(await read(saved.bytes), /oddPage/)
  assert.equal(saved.editGen, 4)
})

test('a file that did not open leaves the open one its state', async () => {
  const { relay, held } = editor()
  await relay.executeCommand('load_document', { bytes: await docx(ODD) })
  held.refuse = true
  await relay.executeCommand('load_document', { bytes: await docx(p(t('别的'))) })
  assert.match(await read((await relay.executeCommand('export_document', {})).bytes), /oddPage/)
  held.refuse = false
  await relay.executeCommand('load_document', { blank: true })
  held.bytes = await docx(p(t('空白')))
  assert.equal((await relay.executeCommand('export_document', {})).bytes, held.bytes)
})

test('the places next to tracked formatting are asked for, and once more when it came in since', async () => {
  const { relay, sent, held } = editor(), asked = () => sent.filter(([action]) => action === 'export_document').map(([, params]) => !!params?.revisionMarks)
  await relay.executeCommand('load_document', { bytes: await docx(FORMATTED) })
  assert.equal('revisionMarks' in await relay.executeCommand('export_document', {}), false, 'not passed on')
  assert.deepEqual(asked(), [true])
  await relay.executeCommand('load_document', { bytes: await docx(p(t('x'))) })
  await relay.executeCommand('export_document', {})
  assert.deepEqual(asked(), [true, false])
  held.bytes = await docx(FORMATTED)
  await relay.executeCommand('export_document', {})
  await relay.executeCommand('export_document', {})
  assert.deepEqual(asked(), [true, false, false, true, true])
})

test('a comparison rewords both files, and one against an older version keeps what the open document needs', async () => {
  const { relay, sent, held } = editor()
  await relay.executeCommand('build_comparison_document', { baseBytes: await docx(ODD), revisedBytes: await docx(ODD) })
  for (const key of ['baseBytes', 'revisedBytes']) assert.match(await read(sent[0][1][key]), /_awdsec_/)
  await relay.executeCommand('load_document', { bytes: await docx(ODD) })
  const open = held.bytes
  await relay.executeCommand('compare_document', { baseBytes: await docx(p(t('旧稿'))) })
  held.bytes = open
  assert.match(await read((await relay.executeCommand('export_document', {})).bytes), /oddPage/)
})

test('a relay closed while an export is under way does not hand the file out', async () => {
  const { relay } = editor()
  await relay.executeCommand('load_document', { bytes: await docx(ODD) })
  const saved = relay.executeCommand('export_document', {})
  relay.dispose()
  assert.equal((await saved).success, false)
})

// The putting back comes after the check of the save (utils/docxSaveGuard.js), so what it wrote is read once more.
/** Saves `made` out of a relay that has `file` open; `marks` is what the engine says of the changes it left out. */
async function saving(file, made, marks) {
  const relay = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (action === 'export_document') return { success: true, bytes: await made(), editGen: 4, ...(marks ? { revisionMarks: marks } : {}) }
    return { success: true }
  } })
  await relay.executeCommand('load_document', { bytes: file })
  return relay.executeCommand('export_document', {})
}
const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
const LEFT_OUT = inner => `<w:document ${W}><w:body>${p('<w:bookmarkStart w:id="1" w:name="_awdrev_0"/>' + t('字') + '<w:bookmarkEnd w:id="1"/>' + inner)}</w:body></w:document>`
const change = author => [{ name: '_awdrev_0', changes: [{ type: 'Insert', author }] }]

// Copied from the real engine: it writes a change around an empty run into a paragraph with nothing but a tracked end.
test('a change around no text is not saved, but one the file came with is', async () => {
  const run = '<w:r><w:rPr></w:rPr></w:r>', end = kind => `<w:rPr><w:${kind} ${by()}></w:${kind}></w:rPr>`
  const xml = body => `<w:document ${W}><w:body>${body}</w:body></w:document>`
  const hollow = p(t('前')) + p(`<w:ins ${by()}>${run}</w:ins>`, end('ins')) + p(`<w:ins ${by()}><w:del ${by('乙')}>${run}<w:r/></w:del></w:ins>`.replace('<w:r/>', '<w:r w:rsidR="1"></w:r>'), end('del')) + p(t('尾'))
  const clean = p(t('前')) + p('', end('ins')) + p('', end('del')) + p(t('尾'))
  // A new document, and one the editor never had to reword.
  for (const file of [undefined, await docx(p(t('一')))]) {
    const state = file && (await shapeForEngine(file)).state
    assert.equal(await read(await restoreFromEngine(await write(await docx(p(t('一'))), () => xml(hollow)), state)), xml(clean))
  }
  const file = await docx(hollow), saved = await saving(file, () => write(file, () => xml(hollow)))
  assert.equal((await read(saved.bytes)).replace(/ w:id="\d+"/g, ''), xml(hollow).replace(/ w:id="\d+"/g, ''))
  assert.deepEqual([saved.settledRevisions || 0, saved.unplacedRevisions || 0], [0, 0])
  // Anything in it, and it stays.
  for (const inner of [t('字'), '<w:r><w:tab/></w:r>', '<w:r><w:br/></w:r>', PICTURE, run + t('字'), '<w:bookmarkStart w:id="3" w:name="B"/>' + run, `<w:r><w:rPr><w:rPrChange ${by()}/></w:rPr></w:r>`]) {
    const body = xml(p(`<w:ins ${by()}>${inner}</w:ins>`)), made = await write(await docx(p(t('一'))), () => body)
    assert.equal(await restoreFromEngine(made, null), made, inner)
  }
})

// What the engine makes of them was read from its exports: next to text they are gone, alone they come back with a tracked
// end of the paragraph, and before a table the paragraph comes back without either.
test('the changes around no text that a file came with are put back, or told of as many as are gone', async () => {
  const hollow = (kind, who) => `<w:${kind} ${by(who)}><w:r><w:rPr/></w:r></w:${kind}>`, end = kind => `<w:rPr><w:${kind} ${by()}/></w:rPr>`
  const xml = body => `<w:document ${W}><w:body>${body}</w:body></w:document>`, plain = text => text.replace(/ w:id="\d+"/g, '')
  const other = p(`<w:ins ${by()}>${t('别处')}</w:ins>`), said = saved => [saved.settledRevisions || 0, saved.unplacedRevisions || 0]
  const section = '<w:sectPr><w:type w:val="nextPage"/></w:sectPr>', table = '<w:tbl><w:tr><w:tc>' + p(t('格')) + '</w:tc></w:tr></w:tbl>'
  // Nothing changed: the whole file as it was. `made` is what the engine writes for the paragraph.
  for (const [name, body, made] of [
    ['deleted before a table', x => p(x ? '<w:r><w:rPr></w:rPr></w:r>' : hollow('del'), x ? '' : end('del')) + table],
    ['inserted before a table', x => p(x ? '<w:r><w:rPr></w:rPr></w:r>' : hollow('ins'), x ? '' : end('ins')) + table],
    ['deleted at a section end', x => p(x ? `<w:del ${by()}><w:r><w:delText>\u2063</w:delText></w:r></w:del><w:r><w:t>\u2063</w:t></w:r>` : hollow('del'), (x ? '' : end('del')) + section) + p(t('再'))],
    ['an end that is not tracked', x => p(x ? '<w:r><w:rPr></w:rPr></w:r>' : hollow('ins')) + p(t('再'))],
    ['an insertion deleted', x => p(x ? hollow('del', '乙') : `<w:ins ${by()}>${hollow('del', '乙')}</w:ins>`, x ? `<w:rPr><w:del ${by('乙')}/></w:rPr>` : `<w:rPr><w:ins ${by()}/><w:del ${by('乙')}/></w:rPr>`) + p(t('再'))],
  ]) {
    const whole = own => p(t('首')) + body(own) + other + p(t('尾')), file = await docx(whole(false)), saved = await saving(file, () => write(file, () => xml(whole(true))))
    assert.deepEqual(said(saved), [0, 0], name)
    assert.equal(plain(await read(saved.bytes)), plain(xml(whole(false))), name)
  }
  // The engine is not given them, so that it makes no tracked end of one.
  assert.doesNotMatch(await read((await shapeForEngine(await docx(p(hollow('ins')) + other))).bytes), /<w:r><w:rPr\/><\/w:r>/)
  // Next to text: one is gone, and two more when the engine makes one change of those on both sides; typed between them, not.
  const cut = text => `<w:del ${by()}><w:r><w:delText>${text}</w:delText></w:r></w:del>`
  for (const [name, from, to, told] of [
    ['in text', t('前') + hollow('del') + t('后'), t('前后'), 1],
    ['beside the same change', cut('删') + hollow('del'), cut('删'), 0],
    ['between two of the same person', cut('删一') + hollow('ins', '乙') + cut('删二'), cut('删一删二'), 2],
    ['both of them accepted', t('前') + cut('删一') + hollow('ins', '乙') + cut('删二'), t('前'), 2],
    ['typed between them', cut('删一') + hollow('ins', '乙') + cut('删二'), cut('删一') + t('字') + cut('删二'), 1],
  ]) {
    const file = await docx(p(from) + other), saved = await saving(file, () => write(file, () => xml(p(to) + other)))
    assert.deepEqual(said(saved), [told, 0], name)
  }
  // The deletion of such a paragraph accepted: with its mark the hollow one goes too.
  const file = await docx(p(t('首')) + p(hollow('del'), end('del')) + p(t('再')) + other), saved = await saving(file, () => write(file, () => xml(p(t('首')) + p(t('再')) + other)))
  assert.deepEqual(said(saved), [1, 0])
})

test('a save that putting back would break is refused, with the message there is', async () => {
  const file = await docx(p(t('一'))), made = body => () => write(file, () => body)
  const good = await saving(file, made(LEFT_OUT('')), change('甲'))
  assert.match(await read(good.bytes), /<w:ins [^>]*甲"><w:r>/)
  assert.equal(good.editGen, 4)
  const { bytes, copy, ...bad } = await saving(file, made(LEFT_OUT('<w:r><w:t>尾\u2063</w:t></w:r>')), change('甲\u0001'))
  assert.equal(bytes, undefined)
  assert.deepEqual(bad, { success: false, code: 'DOCX_INVALID_XML', message: 'DOCX_INVALID_XML', retryable: false })
  assert.equal(await read(copy), `<w:document ${W}><w:body>${p(t('字') + '<w:r><w:t>尾</w:t></w:r>')}</w:body></w:document>`, 'the user can keep a copy: every word, none of our marks')
})

test('a part that was broken before it was put back is not held against the save', async () => {
  const file = await docx(p(t('一')))
  const saved = await saving(file, () => write(file, () => LEFT_OUT('<w:r><x:odd/></w:r>')), change('甲'))
  assert.equal(saved.success, true)
  assert.match(await read(saved.bytes), /<w:ins [^>]*甲"><w:r>/)
})

test('a save whose marks cannot be taken out is refused, not written with them', async () => {
  const file = await docx(p(`<w:ins ${by()}>${t('加')}<w:del ${by('甲', 2)}>${dt('删')}</w:del></w:ins>`))
  let opened
  const relay = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (action === 'load_document') opened = params.bytes
    return action === 'export_document' ? { success: true, bytes: opened } : { success: true }
  } })
  await relay.executeCommand('load_document', { bytes: file })
  const replace = String.prototype.replace
  String.prototype.replace = function (what, ...rest) { if (what instanceof RegExp && what.source.startsWith('( w:author=')) throw Error('no'); return replace.call(this, what, ...rest) }
  let saved
  try { saved = await relay.executeCommand('export_document', {}) } finally { String.prototype.replace = replace }
  assert.equal(saved.code, 'DOCX_INVALID_XML')
  assert.equal(saved.bytes, undefined)
  const copy = await read(saved.copy)
  assert.ok(copy.includes('加') && copy.includes('删') && !/[\u2062-\u2064]|_awd/.test(copy))
})

test('an export whose parts cannot be read back is refused, not written with our marks', async () => {
  const file = await docx(p(`<w:ins ${by()}>${t('加')}<w:del ${by('甲', 2)}>${dt('删')}</w:del></w:ins>`))
  const { bytes: opened } = await shapeForEngine(file)
  assert.match(await read(opened), /\u2062/)
  // One byte behind the end of the archive: JSZip opens it, the reader of single parts does not.
  const saved = await saving(file, async () => new Uint8Array([...opened, 0]))
  assert.deepEqual([saved.code, saved.bytes], ['DOCX_INVALID_XML', undefined])
  const copy = await read(saved.copy)
  assert.ok(copy.includes('加') && copy.includes('删') && !/[\u2062-\u2064]|_awd/.test(copy))
})

test('a contract with fields to fill in gets its copy when putting back fails', async () => {
  const button = '<w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText> MACROBUTTON NoMacro </w:instrText></w:r><w:r><w:t>[请输入甲方]</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r>'
  const file = await docx(p(button)), made = LEFT_OUT(button + '<w:r><w:t>尾</w:t></w:r>')
  const saved = await saving(file, () => write(file, () => made), change('甲\u0001'))
  assert.equal(saved.code, 'DOCX_INVALID_XML')
  const copy = await read(saved.copy)
  assert.ok(copy.includes('[请输入甲方]') && copy.includes('尾') && !copy.includes('_awd'))
})

test('copies of _GoBack the engine left in a file go, and nothing else does', async () => {
  const start = (id, name) => `<w:bookmarkStart w:id="${id}" w:name="${name}"/>`, end = id => `<w:bookmarkEnd w:id="${id}"/>`
  const opened = async (...marks) => {
    const body = p(marks.map(([id, name]) => start(id, name)).join('') + t('字') + marks.map(([id]) => end(id)).join(''))
    const { bytes } = await shapeForEngine(await docx(body)), xml = await read(bytes)
    assert.equal(xml.match(/<w:bookmarkStart/g)?.length, xml.match(/<w:bookmarkEnd/g)?.length)
    return [...xml.matchAll(/<w:bookmarkStart w:id="(\d+)" w:name="([^"]*)"/g)].map(([, id, name]) => id + ' ' + name)
  }
  assert.deepEqual(await opened([1, '_GoBack_副本_2'], [2, '_GoBack'], [3, '_GoBack_Copy_1_副本_3'], [4, '_GoBack 副本 1']), ['2 _GoBack'])
  assert.deepEqual(await opened([1, '_GoBack_副本_2'], [2, '_GoBack_副本_2_副本_1']), ['1 _GoBack'], 'the first copy where the original is gone')
  const cut = ['副本', '副1', '副g'].map((end, i) => [i + 2, '_GoBack' + '_副本_1'.repeat(6) + '_' + end])
  assert.deepEqual(await opened([1, '_GoBack'], ...cut, [9, '_GoBack' + '_Copy_1'.repeat(4) + '_Cop1']), ['1 _GoBack'], 'names the engine cut off at 40 characters')
  assert.deepEqual(await opened([1, '_GoBack'], [2, '_GoBack_副本_1_副本_1_副本_1_副本']), ['1 _GoBack', '2 _GoBack_副本_1_副本_1_副本_1_副本'], 'shorter than that it was not cut off')
  const others = [[1, '_GoBack'], [2, '_GoBack1'], [3, '条款_副本_1'], [4, '条款'], [5, '_Ref12_副本_1'], [6, '_GoBack_副本_x']]
  assert.deepEqual(await opened(...others), others.map(mark => mark.join(' ')), 'other names stay')
  assert.deepEqual(await opened([1, '_GoBack'], [2, '_GoBack_副本_1'], [2, '_GoBack_副本_2']), ['1 _GoBack', '2 _GoBack_副本_1', '2 _GoBack_副本_2'], 'ends that cannot be told apart')
  const cited = p(start(1, '_GoBack') + start(2, '_GoBack_副本_1') + t('字') + end(1) + end(2) + `<w:hyperlink w:anchor="_GoBack_副本_1">${t('见')}</w:hyperlink>`), file = await docx(cited)
  assert.equal((await shapeForEngine(file)).bytes, file, 'a copy something points to')
})

test('a file with thousands of copies of _GoBack is opened without delay', async () => {
  const many = Array.from({ length: 20000 }, (_, i) => `<w:bookmarkStart w:id="${i}" w:name="_GoBack_副本_${i}_副本_1"/><w:bookmarkEnd w:id="${i}"/>`).join('')
  const from = Date.now(), { bytes } = await shapeForEngine(await docx(p(many + t('字'))))
  assert.equal((await read(bytes)).match(/<w:bookmarkStart/g).length, 1)
  assert.ok(Date.now() - from < 5000)
})

// The open-time baseline (dev-board#2775) is put back like a save; when that fails the file still opens, without it.
async function opening(file, baseline, marks) {
  const relay = withEngineShape({ dispose() {}, async executeCommand(action) {
    return action === 'load_document' ? { success: true, via: 'file', baselineBytes: await baseline(), baselineRevisionMarks: marks } : { success: true }
  } })
  return relay.executeCommand('load_document', { bytes: file })
}

test('a baseline whose parts cannot be read back is dropped, and the file opens', async () => {
  const file = await docx(p(`<w:ins ${by()}>${t('加')}<w:del ${by('甲', 2)}>${dt('删')}</w:del></w:ins>`))
  const { bytes: opened } = await shapeForEngine(file)
  const res = await opening(file, async () => new Uint8Array([...opened, 0]), [])
  assert.equal(res.success, true)
  assert.equal(res.baselineBytes, undefined)
  assert.equal(res.baselineError, 'baseline restore failed')
  assert.equal('baselineRevisionMarks' in res, false)
})

test('a baseline that putting back would break is dropped, and the file opens', async () => {
  const file = await docx(p(t('一'))), made = body => () => write(file, () => body)
  const good = await opening(file, made(LEFT_OUT('')), change('甲'))
  assert.match(await read(good.baselineBytes), /<w:ins [^>]*甲"><w:r>/)
  assert.equal(good.baselineError, undefined)
  const bad = await opening(file, made(LEFT_OUT('<w:r><w:t>尾\u2063</w:t></w:r>')), change('甲\u0001'))
  assert.deepEqual([bad.success, bad.baselineBytes, bad.baselineError], [true, undefined, 'DOCX_INVALID_XML'])
})

test('the baseline of a vertical box in the line has its direction and its margins, in the text and in a header', async () => {
  const box = (rot, look) => `<w:p><w:r><w:drawing><wp:inline><wp:docPr id="1" name="框"/><wps:wsp><a:xfrm${rot}></a:xfrm><wps:txbx><w:txbxContent>${p(t('竖'))}</w:txbxContent></wps:txbx><wps:bodyPr${look}></wps:bodyPr></wps:wsp></wp:inline></w:drawing></w:r></w:p>`
  const given = ' vert="eaVert" lIns="1" tIns="2" rIns="3" bIns="4"', wanted = ' lIns="1" tIns="2" rIns="3" bIns="4" vert="eaVert"'
  for (const [rot, written] of [[' rot="5400000"', ' lIns="1" tIns="2" rIns="3" bIns="4"'], ['', ' lIns="4" rIns="2" tIns="1" bIns="3" vert="eaVert"']]) {
    const file = await docx(box(rot, given) + '<w:sectPr><w:headerReference w:type="default" r:id="header1"/></w:sectPr>', { headers: { header1: box(rot, given) } })
    let opened
    const relay = withEngineShape({ dispose() {}, async executeCommand(action, { bytes }) {
      opened = bytes
      for (const name of ['document', 'header1']) opened = await write(opened, xml => xml.replace(given, written), name)
      return { success: true, baselineBytes: opened }
    } })
    const { baselineBytes, baselineError } = await relay.executeCommand('load_document', { bytes: file })
    assert.equal(baselineError, undefined)
    if (rot) assert.match(await read(opened), /_awdvert_eaVert/)
    for (const name of ['document', 'header1']) {
      const xml = await read(baselineBytes, name), tag = xml.match(/<wps:bodyPr[^>]*>/)[0]
      assert.match(xml, /name="框"/, name)
      assert.deepEqual(tag.match(/\w+="\w+"/g).sort(), wanted.match(/\w+="\w+"/g).sort(), name)
    }
  }
})

// What the engine writes of text given another font or color with changes recorded (24.2.8): both in the run, the old one last.
test('of a tracked change of font or color, the old one goes where it belongs; a run with one stays', async () => {
  const font = name => `<w:rFonts w:ascii="${name}" w:hAnsi="${name}"/>`, run = (own, had) => `<w:r><w:rPr>${own}<w:rPrChange ${by()}>${had}</w:rPrChange></w:rPr><w:t>字</w:t></w:r>`
  const file = await docx(p(t('一')))
  for (const [own, had, wanted] of [
    [font('宋体') + '<w:b/>' + font('黑体'), '<w:rPr></w:rPr>', [font('宋体') + '<w:b/>', `<w:rPr>${font('黑体')}</w:rPr>`]],
    [font('宋体') + font('黑体'), '<w:rPr><w:rStyle w:val="a"/><w:i/></w:rPr>', [font('宋体'), `<w:rPr><w:rStyle w:val="a"/>${font('黑体')}<w:i/></w:rPr>`]],
    [font('宋体') + font('黑体') + '<w:b/><w:sz w:val="40"/>', '<w:rPr><w:b/></w:rPr>', [font('宋体') + '<w:b/><w:sz w:val="40"/>', `<w:rPr>${font('黑体')}<w:b/></w:rPr>`]],
    [font('宋体') + '<w:color w:val="0000FF"/><w:color w:val="FF0000"/><w:sz w:val="40"/>', '<w:rPr><w:b/></w:rPr>', [font('宋体') + '<w:color w:val="0000FF"/><w:sz w:val="40"/>', '<w:rPr><w:color w:val="FF0000"/><w:b/></w:rPr>']],
    [font('宋体') + font('黑体'), '', [font('宋体'), `<w:rPr>${font('黑体')}</w:rPr>`]],
    [font('宋体') + font('黑体'), '<w:rPr/>', [font('宋体'), `<w:rPr>${font('黑体')}</w:rPr>`]],
  ]) {
    const saved = await saving(file, () => write(file, xml => xml.replace(t('一'), run(own, had))))
    assert.ok((await read(saved.bytes)).includes(run(...wanted)), await read(saved.bytes))
  }
  const single = await write(file, xml => xml.replace(t('一'), run(font('宋体'), '<w:rPr></w:rPr>')))
  assert.equal((await saving(file, () => single)).bytes, single)
})
