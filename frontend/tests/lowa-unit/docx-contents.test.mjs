// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Tables of contents, which Writer writes anew on every save (dev-board#3118). The saved forms here are the ones the
// real engine writes; tests/lowa-e2e/docx-field-text.mjs has the engine's part.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { holdFieldText, holdFields, releaseFields } from '../../src/utils/docxFieldText.js'
import { guardDocxExport, readDocxBaseline } from '../../src/utils/docxSaveGuard.js'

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
async function save(opened, exported) {
  const bytes = await docx(exported), result = await guardDocxExport({ success: true, bytes }, { baseline: await readDocxBaseline(await docx(opened)), log() {} })
  assert.equal(result.success, true)
  const xml = await (await JSZip.loadAsync(result.bytes)).file('word/document.xml').async('string')
  return { same: result.bytes === bytes, shape: shape(xml.match(/<w:body>(.*)<\/w:body>/s)[1]) }
}
const restored = async (opened, exported, expected = opened) => assert.equal((await save(opened, exported)).shape, shape(expected))
const untouched = async (opened, exported) => assert.equal((await save(opened, exported)).same, true)

const entry = (target, title, number) => link(target, text(title), tab, page(target, text(number)))
const written = (target, title, number) => link(target, text(title), page(target, tab, text(number)))
const opened = list(TOC, entry('_Toc1', '总则', '1'), entry('_Toc2', '定义', '2'), entry('_Toc3', '价款', '2'))

test('the code and the page fields come back', () => restored(opened, list(WRITER, written('_Toc1', '总则', '1'), written('_Toc2', '定义', '2'), written('_Toc3', '价款', '2'))))
test('a field around the title, in one run with the tab and the number', () => restored(opened, list(WRITER, ...[['_Toc1', '总则', '1'], ['_Toc2', '定义', '2'], ['_Toc3', '价款', '2']].map(([target, title, number]) => link(target, page(target, run(`<w:t>${title}</w:t><w:tab/><w:t>${number}</w:t>`)))))))
test('a page field Writer added goes, one it dropped comes back', async () => {
  const bare = list(TOC, link('_Toc1', text('总则')), text('定义') + tab + page('_Toc2', text('2')))
  await restored(bare, list(WRITER, link('_Toc1', page('_Toc1', text('总则'))), text('定义') + tab + text('2')))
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
  return restored(opened, list(WRITER, changed, written('_Toc2', '定义', '2'), written(...rest)), list(TOC, changed, entry('_Toc2', '定义', '2'), entry(...rest)))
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
  await restored(twice, list(WRITER, written('_Toc2', '附件', '1')), list(TOC, entry('_Toc2', '附件', '1')))
  const bare = list(TOC, text('附件') + tab + page('_Toc1', text('1')), text('附件') + tab + page('_Toc2', text('1')))
  await untouched(bare, list(WRITER, text('附件') + tab + text('1')))
})
test('revisions and other fields in an entry leave it alone', async () => {
  const revised = link('_Toc1', text('总则'), `<w:ins w:id="1" w:author="甲" w:date="2026-01-01T00:00:00Z">${text('')}</w:ins>`, page('_Toc1', tab, text('1')))
  await restored(opened, list(TOC, revised, entry('_Toc2', '定义', '2'), entry('_Toc3', '价款', '2')), list(TOC, revised, entry('_Toc2', '定义', '2'), entry('_Toc3', '价款', '2')))
  const other = link('_Toc1', text('总则'), page('_Toc1', tab, field(' QUOTE 1 ', text('1'))))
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
  const saved = async comments => { const bytes = await docx(p(text('one') + on(1)), comments); return commentsOf(await releaseFields(await JSZip.loadAsync(bytes), bytes, opened)) }
  const back = await saved(filled('second'))
  assert.deepEqual(words(back), ['first &lt;line&gt; 第一', 'second'])
  assert.ok(back.lastIndexOf('<w:p') === back.indexOf('<w:p w14:paraId="0A">'))
  assert.ok((await saved(filled('third'))).includes(filled('third')))
})
