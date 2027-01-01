// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Tables of contents, which Writer writes anew on every save (dev-board#3118). The saved forms here are the ones the
// real engine writes; tests/lowa-e2e/docx-field-text.mjs has the engine's part.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { SaxesParser } from 'saxes'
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
async function save(opened, exported, told = {}) {
  const bytes = await docx(exported), result = await guardDocxExport({ success: true, bytes, ...told }, { baseline: await readDocxBaseline(await docx(opened)), log() {} })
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
  return restored(opened, list(WRITER, changed, written('_Toc2', '定义', '2'), written(...rest)), list(TOC, entry('_Toc1', '总则（修订）', '1'), entry('_Toc2', '定义', '2'), entry(...rest)))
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
  await restored(list(TOC, ...was), list(WRITER, ...now(2)), list(TOC, ...own(2)))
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
