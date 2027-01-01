// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Tables of contents, which Writer writes anew on every save (dev-board#3118). The saved forms here are the ones the
// real engine writes; tests/lowa-e2e/docx-field-text.mjs has the engine's part.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import JSZip from 'jszip'
import { SaxesParser } from 'saxes'
import { holdFieldText, holdFields, releaseFields } from '../../src/utils/docxFieldText.js'
import { guardDocxExport, mergeBaselines, readDocxBaseline } from '../../src/utils/docxSaveGuard.js'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const run = xml => `<w:r><w:rPr><w:noProof/></w:rPr>${xml}</w:r>`
const text = value => run(`<w:t xml:space="preserve">${value}</w:t>`), tab = run('<w:tab/>')
const mark = kind => run(`<w:fldChar w:fldCharType="${kind}"/>`)
const code = value => run(`<w:instrText xml:space="preserve">${value}</w:instrText>`)
const field = (instruction, ...result) => mark('begin') + code(instruction) + mark('separate') + result.join('') + mark('end')
const page = (target, ...result) => field(` PAGEREF ${target} \\h `, ...result)
const link = (target, ...xml) => `<w:hyperlink w:anchor="${target}">${xml.join('')}</w:hyperlink>`
const p = xml => `<w:p>${xml}</w:p>`
const list = (instruction, ...entries) => entries.map((entry, i) => p((i ? '' : mark('begin') + code(instruction) + mark('separate')) + entry)).join('') + p(mark('end'))
const TOC = ' TOC \\o &quot;2-3&quot; \\h \\z ', WRITER = ' TOC \\z \\o &quot;1-3&quot; \\h'

async function docx(body, comments) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  zip.file('word/document.xml', `<w:document xmlns:w="${W}"><w:body>${body}</w:body></w:document>`)
  if (comments) zip.file('word/comments.xml', `<w:comments xmlns:w="${W}">${comments}</w:comments>`)
  return zip.generateAsync({ type: 'uint8array' })
}
// The words with every field where it stands, runs put aside.
const shape = xml => xml.replace(/<w:rPr>.*?<\/w:rPr>|<\/?w:r>/g, '').replace(/<w:fldChar w:fldCharType="(.)\w*"\/>/g, '[$1]').replace(/<\/w:t><w:t xml:space="preserve">/g, '').replace(/&quot;/g, '"')
async function save(opened, exported, told = {}) {
  const bytes = await docx(exported), result = await guardDocxExport({ success: true, bytes, ...told }, { baseline: await readDocxBaseline(await docx(opened)), log() {} })
  assert.equal(result.success, true)
  const xml = await (await JSZip.loadAsync(result.bytes)).file('word/document.xml').async('string')
  return { same: result.bytes === bytes, shape: shape(xml.match(/<w:body>(.*)<\/w:body>/s)[1]) }
}
const restored = async (opened, exported, expected = opened, told) => assert.equal((await save(opened, exported, told)).shape, shape(expected))
const KEPT = { listsUpdated: false }
const untouched = async (opened, exported) => assert.equal((await save(opened, exported)).same, true)

const entry = (target, title, number) => link(target, text(title), tab, page(target, text(number)))
const written = (target, title, number) => link(target, text(title), page(target, tab, text(number)))
const opened = list(TOC, entry('_Toc1', '总则', '1'), entry('_Toc2', '定义', '2'), entry('_Toc3', '价款', '2'))

test('the code and the page fields come back', () => restored(opened, list(WRITER, written('_Toc1', '总则', '1'), written('_Toc2', '定义', '2'), written('_Toc3', '价款', '2'))))
test('a field around the title, in one run with the tab and the number', () => restored(opened, list(WRITER, ...[['_Toc1', '总则', '1'], ['_Toc2', '定义', '2'], ['_Toc3', '价款', '2']].map(([target, title, number]) => link(target, page(target, run(`<w:t>${title}</w:t><w:tab/><w:t>${number}</w:t>`)))))))
test('the format of the page numbers comes back with it', () => {
  const section = format => `<w:sectPr><w:pgNumType w:fmt="${format}"/></w:sectPr>`
  const saved = list(WRITER, written('_Toc1', '总则', '1'), written('_Toc2', '定义', '2'), written('_Toc3', '价款', '2'))
  return restored(opened + section('numberInDash'), saved + section('decimal'))
})
test('a page field Writer added goes, one it dropped comes back', async () => {
  const bare = list(TOC, link('_Toc1', text('总则')), text('定义') + tab + page('_Toc2', text('2')))
  await restored(bare, list(WRITER, link('_Toc1', page('_Toc1', text('总则'))), text('定义') + tab + text('2')))
})
test('a list an older version saved with the tab or the title in the page field is mended', async () => {
  const twice = (target, title, number) => link(target, page(target, text(title), tab, text(number)))
  for (const was of [written, twice]) await restored(list(WRITER, was('_Toc1', '总则', '1'), was('_Toc2', '1.\t定义', '12')), list(WRITER, twice('_Toc1', '总则', '1'), twice('_Toc2', '1.\t定义', '12')), list(WRITER, entry('_Toc1', '总则', '1'), entry('_Toc2', '1.\t定义', '12')))
})
test('the number of the chapter is a field again', () => {
  const chapter = field(' SEQ chapter _Toc1 \\* ARABIC ', text('1'))
  const own = list(TOC, link('_Toc1', text('总则'), tab, chapter, text('-'), page('_Toc1', text('4'))))
  return restored(own, list(WRITER, link('_Toc1', text('总则'), page('_Toc1', tab, text('1-4')))))
})
test('the number of a chapter in a table of contents is opened as words, for Writer would drop it', () => {
  const chapter = field(' SEQ chapter _Toc1 \\* ARABIC ', text('1'))
  const xml = holdFieldText(list(TOC, link('_Toc1', text('总则'), tab, chapter, text('-'), page('_Toc1', text('4')))), 'word/document.xml')
  assert.equal(shape(xml), shape(list(TOC, link('_Toc1', text('总则'), tab, text('1'), text('-'), page('_Toc1', text('4'))))))
  assert.match(holdFieldText(p(chapter), 'word/document.xml'), /SEQ chapter/)
})
test('special characters in the words count as one', () => {
  const own = list(TOC, entry('_Toc1', '甲&amp;乙 &lt;丙&gt;', '1'))
  return restored(own, list(WRITER, written('_Toc1', '甲&amp;乙 &lt;丙&gt;', '1')))
})
test('entries with other words or another target are not touched, the rest is', () => {
  const rest = ['_Toc3', '价款', '2'], changed = written('_Toc1', '总则（修订）', '1')
  return restored(opened, list(WRITER, changed, written('_Toc2', '定义', '2'), written(...rest)), list(TOC, entry('_Toc1', '总则（修订）', '1'), entry('_Toc2', '定义', '2'), entry(...rest)), KEPT)
})
test('a table of contents after an update stays as Writer has it', async () => {
  await untouched(opened, list(WRITER, ...['总则', '定义', '价款'].map((title, i) => written('__RefHeading___Toc' + i, title, '2'))))
  await untouched(opened, list(WRITER, written('_Toc7', '附则', '9')))
})
test('without targets, the code comes back only while every entry is there', () => {
  const bare = list(TOC, text('总则'), text('定义'), text('价款')), fewer = list(WRITER, text('总则'), text('定义'))
  return untouched(bare, fewer)
})
test('entries with the same words need their target or their count', async () => {
  const twice = list(TOC, entry('_Toc1', '附件', '1'), entry('_Toc2', '附件', '1'))
  await restored(twice, list(WRITER, written('_Toc1', '附件', '1'), written('_Toc2', '附件', '1')))
  await restored(twice, list(WRITER, written('_Toc2', '附件', '1')), list(TOC, entry('_Toc2', '附件', '1')), KEPT)
  const bare = list(TOC, text('附件') + tab + page('_Toc1', text('1')), text('附件') + tab + page('_Toc2', text('1')))
  await untouched(bare, list(WRITER, text('附件') + tab + text('1')))
})
test('revisions and other fields in an entry leave it alone', async () => {
  const revised = (...number) => link('_Toc1', text('总则'), `<w:ins w:id="1" w:author="甲" w:date="2026-01-01T00:00:00Z">${text('')}</w:ins>`, ...number)
  await restored(opened, list(TOC, revised(page('_Toc1', tab, text('1'))), entry('_Toc2', '定义', '2'), entry('_Toc3', '价款', '2')), list(TOC, revised(tab, page('_Toc1', text('1'))), entry('_Toc2', '定义', '2'), entry('_Toc3', '价款', '2')))
  const other = link('_Toc1', text('总则'), tab, page('_Toc1', field(' QUOTE 1 ', text('1'))))
  await restored(opened, list(TOC, other, entry('_Toc2', '定义', '2'), entry('_Toc3', '价款', '2')), list(TOC, other, entry('_Toc2', '定义', '2'), entry('_Toc3', '价款', '2')))
})
test('an index keeps its code, a new table of contents keeps its own', async () => {
  const words = [text('保密, 3'), text('违约, 5')]
  await restored(list(' INDEX \\e &quot; &quot; \\c &quot;2&quot; \\z &quot;2052&quot; ', ...words), list(' INDEX \\c &quot;2&quot;\\e &quot;</w:instrText><w:tab/><w:instrText xml:space="preserve">&quot;', ...words))
  await restored(opened, list(WRITER, written('_Toc9', '新目录', '1')) + list(WRITER, written('_Toc1', '总则', '1'), written('_Toc2', '定义', '2'), written('_Toc3', '价款', '2')), list(WRITER, written('_Toc9', '新目录', '1')) + opened)
})
test('a table of contents in one element is known as well', () => {
  const none = text('未找到目录项。')
  return restored(p(`<w:fldSimple w:instr="${TOC}">${none}</w:fldSimple>`), p(mark('begin') + code(WRITER) + mark('separate') + none + mark('end')), p(mark('begin') + code(TOC) + mark('separate') + none + mark('end')))
})
test('the paragraphs a list starts and ends in are no entries when they show nothing of it', () => {
  const CODE = ' INDEX \\c &quot;4&quot; ', words = p(text('保密, 3')) + p(text('违约, 5'))
  return restored(p(text('前文') + mark('begin') + code(CODE) + mark('separate')) + words + p(mark('end') + text('后文')),
    p(text('前文')) + p(mark('begin') + code(' INDEX \\c &quot;4&quot; \\e &quot;&quot;') + mark('separate') + text('保密, 3')) + p(text('违约, 5') + mark('end')) + p(text('后文')),
    p(text('前文')) + p(mark('begin') + code(CODE) + mark('separate') + text('保密, 3')) + p(text('违约, 5') + mark('end')) + p(text('后文')))
})
test('a file without a table of contents is byte for byte the export', () => untouched(p(text('正文') + page('_Toc1', text('1'))), p(text('正文') + page('_Toc1', text('1')))))

// ---- comments on words of a list: Writer opens them without their words ----
const remark = (id, ...lines) => `<w:comment w:id="${id}" w:author="甲" w:initials="J&amp;">${lines.map(line => p(text(line))).join('')}</w:comment>`
const on = id => run(`<w:commentReference w:id="${id}"/>`)
const commentsOf = async bytes => (await JSZip.loadAsync(bytes)).file('word/comments.xml').async('string')
const words = xml => xml.split('</w:p>').slice(0, -1).map(line => [...line.matchAll(/<w:t(?: [^>]*)?>([^<]*)/g)].map(m => m[1]).join(''))
const commented = docx(p(text('before') + on(0)) + list(TOC, link('_Toc1', text('one') + on(1) + tab + page('_Toc1', text('3')))), remark(0, 'outside') + remark(1, 'first &lt;line&gt; 第一', 'second'))

test('a comment on an entry travels with its words, any other stays as it is', async () => {
  const held = await commentsOf(await holdFields(await commented))
  assert.ok(held.includes(remark(0, 'outside')))
  const [, data] = held.match(/w:id="1"[^>]* w:initials="awd:([^"]*)"/)
  assert.deepEqual(JSON.parse(Buffer.from(data, 'base64').toString()), ['J&', 'first <line> 第一\nsecond'])
})
test('a comment in a document without a list is not touched', async () => {
  const bytes = await docx(p(text('one') + on(0)), remark(0, 'words'))
  assert.equal(await holdFields(bytes), bytes)
})
test('no mark stays in a saved comment, and one the editor left empty has its words', async () => {
  for (const empty of [false, true]) {
    let bytes = await holdFields(await commented)
    const zip = await JSZip.loadAsync(bytes)
    if (empty) { zip.file('word/comments.xml', (await commentsOf(bytes)).replace(/<w:t .*?<\/w:t>/g, '')); bytes = await zip.generateAsync({ type: 'uint8array' }) }
    const saved = await commentsOf(await releaseFields(await JSZip.loadAsync(bytes), bytes, new Set()))
    assert.ok(!saved.includes('awd:') && saved.includes('w:initials="J&amp;"'))
    assert.deepEqual(words(saved), [empty ? '' : 'outside', 'first &lt;line&gt; 第一', 'second'])
  }
})
test('words the editor filled in get their paragraphs back, a comment the user changed does not', async () => {
  const opened = await readDocxBaseline(await commented)
  const filled = second => `<w:comment w:id="1" w:initials="J"><w:p w14:paraId="0A"><w:r><w:t>first &lt;line&gt; 第一</w:t><w:t>${second}</w:t></w:r></w:p></w:comment>`
  const saved = async comments => { const bytes = await docx(list(TOC, text('one') + on(1)), comments); return commentsOf(await releaseFields(await JSZip.loadAsync(bytes), bytes, opened)) }
  const back = await saved(filled('second'))
  assert.deepEqual(words(back), ['first &lt;line&gt; 第一', 'second'])
  assert.ok(back.lastIndexOf('<w:p') === back.indexOf('<w:p w14:paraId="0A">'))
  assert.ok((await saved(filled('third'))).includes(filled('third')))
})

// ---- a list the user updated, codes that cannot be replaced, comments off the list ----
const parsed = xml => { let ok = true; const parser = new SaxesParser({ xmlns: true }); parser.on('error', () => { ok = false }); parser.write(xml).close(); return ok }
const saveWith = async (opened, exported, told) => { // [document, comments], each as [body, comments]
  const result = await guardDocxExport({ success: true, bytes: await docx(...exported), ...told }, { baseline: await readDocxBaseline(await docx(...opened)), log() {} })
  assert.equal(result.success, true)
  const zip = await JSZip.loadAsync(result.bytes), parts = [await zip.file('word/document.xml').async('string'), await zip.file('word/comments.xml')?.async('string')]
  for (const xml of parts) assert.ok(!xml || parsed(xml), 'not well formed: ' + xml)
  return parts
}
test('after the user updated a list, nothing of the old one comes back', async () => {
  const kept = [['__RefHeading___Toc1', '第一章', '1'], ['__RefHeading___Toc2', '第一节', '1']]
  const before = list(TOC, ...kept.map(one => entry(...one)), entry('__RefHeading___Toc3', '第一款', '1')), after = list(' TOC \\z \\o &quot;1-2&quot; \\h', ...kept.map(one => written(...one)))
  assert.equal((await save(before, after, { listsUpdated: true })).same, true)
  assert.equal((await save(list(TOC, text('总则') + tab + text('1')), list(WRITER, text('总则') + tab + text('1')), { listsUpdated: true })).same, true)
})
test('the code comes back with half of the entries, not with fewer', async () => {
  const names = ['总则', '定义', '价款', '附则'], was = names.map((name, i) => entry('_Toc' + i, name, '1'))
  const now = changed => names.map((name, i) => written('_Toc' + i, i < changed ? name + '（改）' : name, '1')), own = changed => names.map((name, i) => i < changed ? entry('_Toc' + i, name + '（改）', '1') : was[i])
  await restored(list(TOC, ...was), list(WRITER, ...now(2)), list(TOC, ...own(2)), KEPT)
  await restored(list(TOC, ...was), list(WRITER, ...now(3)), list(WRITER, ...own(3)))
})
test('a code with a revision or a paragraph inside is left alone', async () => {
  const was = list(' TOC \\o &quot;2-3&quot; \\h ', entry('_Toc1', '总则', '1'))
  const revised = p(mark('begin') + code(' TOC \\o ') + '<w:ins w:id="1" w:author="甲" w:date="2026-01-01T00:00:00Z">' + code('&quot;1-3&quot; \\h') + '</w:ins>' + mark('separate') + entry('_Toc1', '总则', '1')) + p(mark('end'))
  const across = p(mark('begin') + code(' TOC ')) + p(code('\\o &quot;1-3&quot; \\h') + mark('separate') + entry('_Toc1', '总则', '1')) + p(mark('end'))
  for (const now of [revised, across]) assert.equal(shape((await saveWith([was], [now]))[0]), shape((await JSZip.loadAsync(await docx(now)).then(zip => zip.file('word/document.xml').async('string')))))
})
test('an empty paragraph in one tag starts no entry', () => restored('<w:p w:rsidR="001"/>' + opened, '<w:p w:rsidR="001"/>' + list(WRITER, written('_Toc1', '总则', '1'), written('_Toc2', '定义', '2'), written('_Toc3', '价款', '2'))))
test('comments after the list are the user\'s: format, line breaks and joined paragraphs stay', async () => {
  const body = opened + p(text('正文') + on(5)), own = xml => `<w:comment w:id="5" w:author="甲" w:initials="J">${xml}</w:comment>`
  const styled = own('<w:p><w:pPr><w:pStyle w:val="CommentText"/></w:pPr><w:r><w:rPr><w:b/></w:rPr><w:t>重要</w:t><w:br/><w:t>请修改</w:t></w:r></w:p>')
  assert.ok((await saveWith([body, styled], [body, styled]))[1].includes(styled))
  const joined = own(p(text('第一句第二句')))
  assert.ok((await saveWith([body, own(p(text('第一句')) + p(text('第二句')))], [body, joined]))[1].includes(joined))
  const bytes = await docx(body, styled)
  assert.equal(await holdFields(bytes), bytes)
})
test('the word Index in the text is no list', async () => {
  const bytes = await docx(p(text('Index')) + p(text('one') + on(1)), remark(1, 'words'))
  assert.equal(await holdFields(bytes), bytes)
})
test('an empty paragraph in one tag counts in a comment on a list', async () => {
  const body = list(TOC, link('_Toc1', text('one') + on(1) + tab + page('_Toc1', text('3')))), own = xml => `<w:comment w:id="1" w:author="甲" w:initials="J">${xml}</w:comment>`
  const now = own('<w:p w:rsidR="001"/>' + p(text('行1行2')))
  assert.ok((await saveWith([body, own(p(text('行1')) + p(text('行2')))], [body, now]))[1].includes(now))
  const back = (await saveWith([body, own(p(text('行1')) + '<w:p w:rsidR="001"/>' + p(text('行2')))], [body, own(p(text('行1行2')))]))[1]
  assert.deepEqual(words(back), ['行1', '', '行2'])
})

const change = (kind, xml) => `<w:${kind} w:id="1" w:author="甲" w:date="2026-01-01T00:00:00Z">${kind === 'del' ? xml.replace(/<(\/?)w:t(?=[ >])/g, '<$1w:delText').replace(/<(\/?)w:instrText/g, '<$1w:delInstrText') : xml}</w:${kind}>`
test('the tab leaves the page field of an entry inside a revision', async () => {
  for (const kind of ['ins', 'del']) {
    const was = [link('_Toc1', change(kind, text('总则') + tab + page('_Toc1', text('1')))), entry('_Toc2', '定义', '2'), entry('_Toc3', '价款', '2')]
    for (const number of [tab + text('1'), run('<w:tab/><w:t xml:space="preserve">1</w:t>')]) {
      const now = [link('_Toc1', change(kind, text('总则')) + change(kind, page('_Toc1', number))), written('_Toc2', '定义', '2'), written('_Toc3', '价款', '2')]
      const own = [link('_Toc1', change(kind, text('总则')) + change(kind, tab + page('_Toc1', text('1')))), ...was.slice(1)]
      await restored(list(TOC, ...was), list(WRITER, ...now), list(TOC, ...own))
    }
  }
})
test('the title leaves the page field of an entry inside a deletion, when one run holds title, tab and number', async () => {
  const was = [link('_Toc1', change('del', text('1') + tab + text('总则') + tab + page('_Toc1', text('3')))), entry('_Toc2', '定义', '4'), entry('_Toc3', '价款', '4')]
  const words = (...parts) => parts.map(part => part === '\t' ? '<w:tab/>' : `<w:t xml:space="preserve">${part}</w:t>`).join('')
  for (const [before, inside] of [['', ['1', '\t', '总则', '\t']], [text('1'), ['\t', '总则', '\t']]]) {
    const now = [link('_Toc1', change('del', before + page('_Toc1', run(words(...inside, '3'))))), written('_Toc2', '定义', '4'), written('_Toc3', '价款', '4')]
    const own = [link('_Toc1', change('del', before + run(words(...inside)) + page('_Toc1', text('3')))), ...was.slice(1)]
    await restored(list(TOC, ...was), list(WRITER, ...now), list(TOC, ...own))
  }
})
test('an edited entry that had no page field gets none', async () => {
  const was = list(TOC, link('_Toc1', text('图一')), entry('_Toc2', '图二', '2')), own = list(TOC, text('新') + link('_Toc1', text('图一')), entry('_Toc2', '图二', '2'))
  const now = list(WRITER, text('新') + link('_Toc1', page('_Toc1', text('图一'))), written('_Toc2', '图二', '2'))
  assert.equal((await save(was, now, { listsUpdated: false })).shape, shape(own))
})
test('a list whose only entry was edited keeps its code when the editor knows that it was not updated', async () => {
  const was = list(TOC, entry('_Toc1', '总则', '1')), now = list(WRITER, written('_Toc1', '总则（改）', '1')), own = list(TOC, entry('_Toc1', '总则（改）', '1'))
  assert.equal((await save(was, now, { listsUpdated: false })).shape, shape(own))
  assert.equal((await save(was, now)).same, true) // not told: nothing is guessed
  const bare = (code, title) => list(code, text(title) + tab + text('1'))
  assert.equal((await save(bare(TOC, '总则'), bare(WRITER, '总则（改）'), { listsUpdated: false })).shape, shape(bare(TOC, '总则（改）')))
  // Without \\h the entries are no links, and Writer leaves the page field of such an entry out as well.
  const unlinked = (title, page) => list(TOC, text(title) + tab + page)
  assert.equal((await save(unlinked('总则', field(' PAGEREF _Toc1 \\h ', text('1'))), bare(WRITER, '总则（改）'), { listsUpdated: false })).shape, shape(unlinked('总则（改）', field(' PAGEREF _Toc1 \\h ', text('1')))))
  const added = `<w:ins w:id="7" w:author="A">${text('改')}</w:ins>`
  const revised = (instruction, number) => list(instruction, added + text('总则') + tab + number)
  assert.equal((await save(unlinked('总则', field(' PAGEREF _Toc1 \\h ', text('1'))), revised(WRITER, text('1')), { listsUpdated: false })).shape, shape(revised(TOC, field(' PAGEREF _Toc1 \\h ', text('1')))))
  // Another number than the opened one is not the field's.
  assert.equal((await save(unlinked('总则', field(' PAGEREF _Toc1 \\h ', text('1'))), list(WRITER, text('总则') + tab + text('12')), { listsUpdated: false })).shape, shape(list(TOC, text('总则') + tab + text('12'))))
  // Other targets are from an update, another number of lists from the user.
  assert.equal((await save(was, list(WRITER, written('__RefHeading___Toc1', '总则（改）', '1')), { listsUpdated: false })).same, true)
  assert.equal((await save(was, now + list(WRITER, written('_Toc9', '新目录', '1')), { listsUpdated: false })).same, true)
})
test('a list Writer wrote without its field is a list again', async () => {
  const one = ['_Toc1', '总则', '1'], two = ['_Toc2', '定义', '2'], rest = ['_Toc8', '图一', '3']
  const was = list(TOC, entry(...one), entry(...two)) + list(' TOC \\h \\c &quot;图&quot; ', entry(...rest))
  const lines = (...entries) => entries.map(p).join('') + p('')
  const own = (code, ...entries) => entries.map((xml, i) => p((i ? '' : mark('begin') + code + mark('separate')) + xml + (i === entries.length - 1 ? mark('end') : ''))).join('') + p('')
  const now = lines(written(...one), written(...two)) + lines(written(...rest))
  assert.equal((await save(was, now, { listsUpdated: false })).shape, shape(own(code(TOC), entry(...one), entry(...two)) + own(code(' TOC \\h \\c &quot;图&quot; '), entry(...rest))))
  assert.equal((await save(was, now)).same, true)
  // Not when an entry is missing or has other words, and not inside another list.
  for (const other of [lines(written(...one)), lines(written(...one), p('') + written('_Toc2', '定义（改）', '2')), lines(written(...one), text('夹在中间'), written(...two))]) assert.equal((await save(list(TOC, entry(...one), entry(...two)), other, { listsUpdated: false })).same, true)
})
test('an empty table of contents is carried past Writer, which would drop it', async () => {
  const empty = p(mark('begin') + code(TOC) + mark('separate') + mark('end'))
  const held = holdFieldText(empty, 'word/document.xml')
  assert.match(held, /ADDIN awdw /)
  const zip = await JSZip.loadAsync(await docx(held)), bytes = await releaseFields(zip, await docx(held), new Set())
  assert.equal(shape((await (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')).match(/<w:body>(.*)<\/w:body>/s)[1]), shape(empty))
  assert.equal(holdFieldText(opened, 'word/document.xml').includes('ADDIN awd'), false)
})

// ---- initials like our mark, text boxes, several lists, comments and CDATA in the XML (all by hand: Writer writes none of the last two) ----
const same = [['_Toc1', '总则', '1'], ['_Toc2', '定义', '2'], ['_Toc3', '价款', '2']], ownEntries = same.map(one => entry(...one)), writtenEntries = same.map(one => written(...one))
const signed = (id, initials, body) => `<w:comment w:id="${id}" w:author="甲" w:initials="${initials}">${body}</w:comment>`
const packed = value => 'awd:' + Buffer.from(typeof value === 'string' ? value : JSON.stringify(value)).toString('base64')
// Initials no one of us wrote: not base64, not JSON, not two strings.
const INITIALS = ['awd:hz', 'awd:', 'awd:李', packed('no JSON'), packed(['one']), packed([1, 2]), packed({ length: 2 }), packed('null')]

test('initials that begin like our mark are the user\'s, in a file without a list and on a list', async () => {
  const plain = p(text('普通合同正文') + on(1)), listed = list(TOC, link('_Toc1', text('总则') + on(1) + tab + page('_Toc1', text('1'))))
  for (const body of [plain, listed]) for (const initials of INITIALS) {
    const own = signed(1, initials, p(text('普通批注')))
    assert.ok((await saveWith([body, own], [body, own]))[1].includes(own), initials)
  }
  const bytes = await docx(plain, signed(1, 'awd:hz', p(text('普通批注'))))
  assert.equal(await holdFields(bytes), bytes)
})
test('a comment on a list whose paragraph tag has a line break gets its paragraphs back, one without a paragraph stays', async () => {
  const body = list(TOC, link('_Toc1', text('总则') + on(1) + tab + page('_Toc1', text('1')))), was = signed(1, 'J', p(text('行一')) + p(text('行二')))
  for (const tag of ['<w:p\n w:rsidR="001">', '<w:p\tw:rsidR="001">', '<w:p\n>']) {
    const back = (await saveWith([body, was], [body, signed(1, 'J', `${tag}${text('行一行二')}</w:p>`)]))[1]
    assert.deepEqual(words(back), ['行一', '行二'])
    assert.ok(back.includes(tag))
  }
})
const thread = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const cut = (from, to) => { const at = thread.indexOf(from), end = thread.indexOf(to, at); assert.ok(at >= 0 && end > at, from); return thread.slice(at, end) }
test('the editor fills in the comments we marked and leaves initials of the user\'s alone', () => {
  const comment = initials => { const all = { Content: '', Initials: initials }; return { all, getPropertyValue: name => all[name], setPropertyValue: (name, value) => { all[name] = value } } }
  const ours = comment(packed(['J', 'words'])), others = INITIALS.map(comment), undo = { lock() {}, unlock() {} }
  new Function('model', 'comments', 'log', 'errStr', `${cut('function fillComments(', '\n}\n')}\n}\nfillComments(model, comments)`)({ getUndoManager: () => undo }, [...others, ours], () => {}, String)
  assert.deepEqual([ours.all.Initials, ours.all.Content], ['J', 'words'])
  assert.deepEqual(others.map(one => [one.all.Initials, one.all.Content]), INITIALS.map(one => [one, '']))
})

const boxed = xml => run(`<w:drawing><w:txbxContent>${xml}</w:txbxContent></w:drawing>`), box = boxed(p(text('框')))
test('a text box in an entry: nothing after the entry is touched, the other entries and the code come back', async () => {
  const after = p(text('正文引用') + page('_BodyRef', tab, text('9')))
  const within = (number, first = '') => link('_Toc1', first + text('总则') + box + number), now = page('_Toc1', tab, text('1')), own = tab + page('_Toc1', text('1'))
  await restored(list(TOC, within(own)) + after, list(TOC, within(now)) + after)
  await restored(list(TOC, within(own), ...ownEntries.slice(1)) + after, list(WRITER, within(now), ...writtenEntries.slice(1)) + after)
  // The box before every word, two boxes, a box of Word with its copy for older versions, a page field in the box.
  const twice = run(`<mc:AlternateContent xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006"><mc:Choice Requires="wps"><w:txbxContent>${p(text('框'))}</w:txbxContent></mc:Choice><mc:Fallback><w:txbxContent>${p(text('框'))}</w:txbxContent></mc:Fallback></mc:AlternateContent>`)
  for (const first of [box, box + box, twice, boxed(p(text('框') + page('_Box', tab, text('7'))) + p(text('二')))]) {
    await restored(list(TOC, within(own, first), ...ownEntries.slice(1)) + after, list(WRITER, within(now, first), ...writtenEntries.slice(1)) + after)
  }
})
test('a table of contents that stands in a text box, or after one in its first paragraph, comes back', async () => {
  await restored(p(text('前') + boxed(opened)), p(text('前') + boxed(list(WRITER, ...writtenEntries))))
  const first = lead => (instruction, entries) => list(instruction, ...entries).replace('<w:p>', `<w:p>${lead}`)
  for (const lead of [box, box + box]) await restored(first(lead)(TOC, ownEntries), first(lead)(WRITER, writtenEntries))
})

const REF = '__RefHeading___Toc', four = ['第一章', '总则', '定义', '价款'].map((title, i) => [REF + (i + 1), title, '1'])
const ownList = list(TOC, ...four.slice(1).map(one => entry(...one))), savedList = list(WRITER, ...four.slice(1).map(one => written(...one)))
const newList = list(WRITER, ...four.map(one => written(...one)))
test('a new table of contents before or after the opened one keeps its code, the opened one gets its own back', async () => {
  await restored(ownList, newList + savedList, newList + ownList)
  await restored(ownList, savedList + newList, ownList + newList)
})
test('a list that is left or pasted after the opened one was deleted keeps its own code', async () => {
  // All but one of its entries are those of the deleted list, which went without the chapter.
  await restored(ownList, newList, list(WRITER, ...four.map(one => entry(...one))))
  // The list of the chapters is deleted, the other one cut down to its first and last entry.
  const chapters = list(' TOC \\o &quot;1-1&quot; \\h ', entry(...four[0])), left = make => [make(...four[0]), make(...four[3])]
  await restored(chapters + list(TOC, ...four.map(one => entry(...one))), list(WRITER, ...left(written)), list(WRITER, ...left(entry)))
})
test('a table of contents that is no better match than another gets no code', async () => {
  const both = (...pair) => list(WRITER, ...pair.map(one => written(...one)))
  await untouched(list(TOC, ...four.map(one => entry(...one))), both(four[0], four[1]) + both(four[2], four[3]))
  // Two opened ones with the same words and other codes, one left: which of them is not known.
  const other = ' TOC \\o &quot;1-1&quot; \\h '
  await untouched(list(TOC, ...ownEntries) + list(other, ...ownEntries), list(WRITER, ...writtenEntries))
  // Both left, the editor knowing of no change, or two that say the same: the place tells.
  const now = list(WRITER, ...writtenEntries) + list(WRITER, ...writtenEntries)
  assert.equal((await save(list(TOC, ...ownEntries) + list(other, ...ownEntries), now, { listsUpdated: false })).shape, shape(list(TOC, ...ownEntries) + list(other, ...ownEntries)))
  await restored(opened + opened, now)
})
test('a new table of contents with links is not one without', async () => {
  const bare = list(' TOC \\o &quot;2-3&quot; \\n ', ...['总则', '定义', '价款'].map(title => text(title)))
  const linked = list(WRITER, ...['总则', '定义', '价款'].map((title, i) => link(REF + i, text(title))))
  await untouched(bare, linked + bare)
  await untouched(bare, linked)
})
test('a link whose target stands in another part is the one Writer saves with its target', async () => {
  const outward = (...xml) => `<w:hyperlink r:id="rId7" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">${xml.join('')}</w:hyperlink>`
  const words = [['总则', '1'], ['定义', '2'], ['价款', '2']], now = words.map(([title, number], i) => link(REF + i, page(REF + i, text(title) + tab + text(number))))
  const own = made => list(TOC, ...words.map(([title, number]) => made(text(title), tab, text(number))))
  await restored(own(outward), list(WRITER, ...now), own((...xml) => link('_Toc', ...xml)).replace(/_Toc(?=")/g, (all, i, s) => REF + (s.slice(0, i).match(/_Toc(?=")/g) || []).length))
  // One title edited: the field Writer put around it goes as well.
  const edited = [link(REF + 0, page(REF + 0, text('新总则') + tab + text('1'))), ...now.slice(1)]
  assert.doesNotMatch((await save(own(outward), list(WRITER, ...edited), { listsUpdated: false })).shape, /PAGEREF/)
})
test('a table of contents moved elsewhere is given back at both places', async () => {
  const gone = xml => change('del', xml), moved = one => link(one[0], gone(text(one[1])), gone(mark('begin') + code(` PAGEREF ${one[0]} \\h `) + mark('separate') + run(`<w:tab/><w:t>${one[2]}</w:t>`)) + mark('end'))
  const from = list(TOC, ...four.map(one => change('moveFrom', entry(...one)))), to = list(TOC, ...four.map(one => change('moveTo', entry(...one))))
  const { shape: saved } = await save(from + to, list(WRITER, ...four.map(moved)) + list(WRITER, ...four.map(one => change('ins', written(...one)))), { listsUpdated: false })
  assert.equal(saved.split(shape(code(TOC))).length, 3)
  assert.doesNotMatch(saved, /\[s\]<w:tab\/>/)
})
test('in a comparison a table of contents and the comments on one count only if all files had the same', async () => {
  const names = async (...file) => readDocxBaseline(await docx(...file)), one = { baseline: null, log() {} }
  const base = list(' TOC \\o &quot;1-3&quot; \\h \\z ', ...four.map(one => entry(...one)))
  const merged = mergeBaselines([await names(base), await names(ownList)]), result = await guardDocxExport({ success: true, bytes: await docx(savedList) }, { ...one, baseline: merged })
  const xml = await (await JSZip.loadAsync(result.bytes)).file('word/document.xml').async('string')
  assert.equal(shape(xml.match(/<w:body>(.*)<\/w:body>/s)[1]), shape(savedList))
  const body = list(TOC, link('_Toc1', text('总则') + on(1))), two = remark(1, '行一', '行二')
  const kinds = baseline => [...baseline].map(name => name.split('\0')[0]).filter(kind => /^(?:contents|comment lines)$/.test(kind)).sort()
  assert.deepEqual(kinds(mergeBaselines([await names(body, two), await names(body, two)])), ['comment lines', 'contents'])
  assert.deepEqual(kinds(mergeBaselines([await names(body, two), await names(body, remark(1, '行一行二'))])), ['contents'])
})

const editor = (opened, now = opened) => {
  const lists = { current: opened }, sent = [], model = { getDocumentIndexes: () => ({ getCount: () => lists.current.length, getByIndex: i => ({ id: lists.current[i], getName: () => lists.current[i].split('#')[0], getPropertyValue: () => 3 }) }), createInstance: () => ({ setPropertyValue() {}, update() {}, getAnchor: () => ({ getString: () => '' }) }) }
  const cursor = { gotoStart() {}, collapseToEnd() {}, getText: () => ({ insertTextContent: () => { lists.current = now } }) }
  const names = ['xModel', 'isWriterDoc', 'log', 'errStr', 'zetajs', 'css', 'mkProp', 'restoreFieldTexts', 'ctrl', 'applyProfileToStylesSafe', 'shortAny', 'HOUSE', 'tableFail', 'invalidateParaIndex', 'fieldTexts', 'heldFields', 'inUndoStep', 'updateHeldFields']
  const own = new Function(...names, `${cut('function fieldUpdateDispatch(', '// A save puts the code')}${cut('const openedLists', 'let fieldUpdateWatch')}
    openedLists.set(xModel, { settings: listSettings(xModel), updated: false })
    return { updated: listsUpdated, commands: FIELD_UPDATES, dispatch: fieldUpdateDispatch, exec: { ${cut('  insert_toc(p) {', '  // 分页符/分节符')} } }`)(model, () => true, () => {}, String, { unoObject: (_, it) => it, sameUnoObject: (a, b) => a.id === b.id }, { frame: {} }, (name, value) => ({ name, value }), () => {}, { getViewCursor: () => cursor }, () => {}, Number, { tocLevels: 3, tocTitle: '目录' }, error => ({ error }), () => {}, () => [], () => [], (_, work) => work(), () => {})
  return { ...own, lists, sent, run: (command, args) => own.dispatch({ dispatch: (...one) => sent.push(one) }, { Complete: command }).dispatch(command, args) }
}
test('the editor says that a list was updated after a new one and after the dialogs of a list', () => {
  const untouchedOne = editor(['目录1'])
  assert.equal(untouchedOne.updated(), false)
  for (const now of [['目录1', '目录2'], ['目录1']]) { // the name of a deleted one is given again
    const one = editor(['目录1'], now)
    assert.equal(one.exec.insert_toc({ levels: 3 }).success, true)
    assert.equal(one.updated(), true)
  }
  const pasted = editor(['目录1'])
  pasted.lists.current = ['目录1', '目录2']
  assert.equal(pasted.updated(), true)
  pasted.lists.current = []
  assert.equal(pasted.updated(), undefined)
  pasted.lists.current = ['目录1#2'] // pasted after the opened one was deleted: the same name and settings, another list
  assert.equal(pasted.updated(), undefined)
  pasted.lists.current = ['目录1']
  assert.equal(pasted.updated(), false)
  for (const command of ['.uno:EditCurIndex', '.uno:InsertMultiIndex']) {
    const one = editor(['目录1']), args = [{ name: 'a' }]
    assert.ok(one.commands.includes(command), command)
    one.run(command, args)
    assert.deepEqual(one.sent, [[command, args]]) // as the user gave it
    assert.equal(one.updated(), true)
  }
})

test('tags in a comment of the XML are no tags', async () => {
  const note = `<!-- ${mark('begin')}${code(' TOC \\o "1-3" ')}${mark('separate')} -->`, tail = p(text('正文') + on(5))
  const two = remark(5, '第一句', '第二句'), file = await docx(p(text('前')) + note + opened + tail, two)
  assert.ok((await commentsOf(await holdFields(file))).includes(two))
  const clean = p(text('前')) + list(WRITER, ...writtenEntries) + tail
  await restored(p(text('前')) + note + opened + tail, clean, p(text('前')) + opened + tail)
  // Saved with a comment, an instruction or CDATA, which Writer never does, the part stays as it is, outside the list as well.
  for (const odd of [note, '<?word keep?>', p(run('<w:t><![CDATA[甲&乙]]></w:t>'))]) await untouched(p(text('前')) + opened + tail, odd + clean)
  // In an entry, and in front of a number that is no field of a list.
  const inside = '<!-- <w:t>12</w:t> -->'
  const was = ownEntries.map(xml => xml.replace('</w:t>', '</w:t>' + inside)), now = same.map(([target, title, number]) => link(target, page(target, run(`<w:t>${title}</w:t>${inside}<w:tab/><w:t>${number}</w:t>`))))
  await restored(list(TOC, ...was), list(WRITER, ...writtenEntries), opened)
  await untouched(opened, list(WRITER, ...now))
  const sequence = p(field(' SEQ 图 \\* ARABIC ', text('1')))
  assert.match(holdFieldText(note + sequence, 'word/document.xml'), /SEQ 图/)
  assert.match(holdFieldText(note.replace('<!-- ', '<w:p><w:r><w:t><![CDATA[').replace(' -->', ']]></w:t></w:r></w:p>') + sequence, 'word/document.xml'), /SEQ 图/)
})
test('a code and words in CDATA are read', async () => {
  const cdata = value => `<![CDATA[${value}]]>`, TEXT = ' TOC \\o "2-3" \\h \\z '
  await restored(list(cdata(TEXT), ...ownEntries), list(WRITER, ...writtenEntries), opened)
  await untouched(opened, list(WRITER, ...same.map(([target, title, number]) => written(target, cdata(title), number))))
  await restored(list(TOC, ...same.map(([target, title, number]) => entry(target, cdata(title), number))), list(WRITER, ...writtenEntries), opened)
  assert.equal((await save(opened, list(TOC, ...same.map(([target, title, number]) => entry(target, cdata(title), number))))).same, true)
})
test('an entry with a changed format gets the page field back that Writer dropped', async () => {
  const format = '<w:rPr><w:b/><w:rPrChange w:id="3" w:author="甲" w:date="2026-01-01T00:00:00Z"><w:rPr><w:i/></w:rPr></w:rPrChange></w:rPr>'
  const changed = value => run(`${format}<w:t>${value}</w:t>`), gap = run(format + '<w:tab/>')
  const entries = last => [link('_Toc1', changed('总则'), gap, last), ...writtenEntries.slice(1)]
  const [xml] = await saveWith([list(TOC, ...entries(page('_Toc1', changed('1'))))], [list(WRITER, ...entries(changed('1')))])
  assert.equal(shape(xml.replaceAll(format, '').replaceAll('<w:t>', '<w:t xml:space="preserve">').match(/<w:body>(.*)<\/w:body>/s)[1]), shape(opened))
})
