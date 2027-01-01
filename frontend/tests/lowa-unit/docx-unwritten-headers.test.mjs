// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Headers and footers the opened file does not have are not in the saved one either, unless somebody put something there
// (dev-board#3235). The saved side of each case is written the way the engine writes it.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { guardDocxExport, mergeBaselines, readDocxBaseline } from '../../src/utils/docxSaveGuard.js'

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:v="urn:schemas-microsoft-com:vml"'
const LINE = '<w:pBdr><w:bottom w:val="single" w:sz="6" w:space="1" w:color="000000"/></w:pBdr>'
const STYLES = `<w:styles ${NS}><w:docDefaults><w:pPrDefault><w:pPr><w:spacing w:before="0" w:after="160"/></w:pPr></w:pPrDefault></w:docDefaults>
<w:style w:type="paragraph" w:styleId="Normal"><w:name w:val="Normal"/><w:pPr><w:widowControl w:val="false"/></w:pPr></w:style>
<w:style w:type="paragraph" w:styleId="Header"><w:name w:val="header"/><w:basedOn w:val="Normal"/><w:pPr>${LINE}<w:snapToGrid w:val="false"/><w:jc w:val="center"/></w:pPr></w:style>
<w:style w:type="paragraph" w:styleId="Footer"><w:name w:val="footer"/><w:basedOn w:val="Normal"/><w:pPr><w:spacing w:before="0" w:after="0"/></w:pPr></w:style></w:styles>`
const empty = (style, set = '', marks = '') => `<w:p><w:pPr><w:pStyle w:val="${style}"/>${set}<w:rPr></w:rPr></w:pPr><w:r><w:rPr>${marks}</w:rPr></w:r></w:p>`
// What Writer makes for a kind the file does not have: the properties of the style are written out with it.
const BLANK = {
  header: empty('Header', `<w:widowControl w:val="false"/>${LINE}<w:bidi w:val="0"/><w:snapToGrid w:val="false"/><w:jc w:val="center"/>`),
  footer: empty('Footer', '<w:spacing w:before="0" w:after="0"/>', '<w:rtl w:val="true"/>'),
}
const words = (text, set = '') => `<w:p><w:pPr><w:pStyle w:val="Header"/>${set}</w:pPr><w:r><w:t>${text}</w:t></w:r></w:p>`
const PAGE = n => `<w:p><w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText> PAGE </w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:t>${n}</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:p>`
const change = n => `<w:sectPrChange w:id="${n}" w:author="甲"><w:sectPr><w:titlePg/></w:sectPr></w:sectPrChange>`

// A file: one object for each section, { 'header even': content, …, titlePg, extra }; content written twice is one part.
async function docx(sections, { alternating = false, prefix = 'x', background = '', shown = false, styles = STYLES } = {}) {
  const zip = new JSZip(), ids = []
  const all = sections.map(({ titlePg, type, extra = '', ...refs }) => '<w:sectPr>' + Object.entries(refs).map(([kind, content]) => {
    const [part, of] = kind.split(' '), name = part + (ids.length + 1), tag = part === 'header' ? 'hdr' : 'ftr'
    const given = content === 'GIVEN', id = (given ? 'awdBlank_' : prefix) + name
    ids.push([id, name])
    zip.file(`word/${name}.xml`, `<w:${tag} ${NS}>${given ? '<w:p/>' : content}</w:${tag}>`)
    return `<w:${part}Reference w:type="${of}" r:id="${id}"/>`
  }).join('') + (type ? `<w:type w:val="${type}"/>` : '') + (titlePg ? '<w:titlePg/>' : '') + extra + '</w:sectPr>')
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  zip.file('word/_rels/document.xml.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${ids.map(([id, name]) => `<Relationship Id="${id}" Type="t" Target="${name}.xml"/>`).join('')}</Relationships>`)
  zip.file('word/styles.xml', styles)
  zip.file('word/settings.xml', `<w:settings ${NS}>${shown ? '<w:displayBackgroundShape/>' : ''}${alternating ? '<w:evenAndOddHeaders/>' : ''}</w:settings>`)
  zip.file('word/document.xml', `<w:document ${NS}>${background}<w:body>${all.map((x, i) => i < all.length - 1 ? `<w:p><w:pPr>${x}</w:pPr></w:p>` : x).join('')}</w:body></w:document>`)
  return zip.generateAsync({ type: 'uint8array' })
}
async function kindsOf(bytes) {
  const xml = await (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')
  return xml.replace(/<w:sectPrChange[\s\S]*?<\/w:sectPrChange>/g, '').match(/<w:sectPr>[\s\S]*?<\/w:sectPr>/g)
    .map(one => [...one.matchAll(/<w:(header|footer)Reference w:type="(\w+)"/g)].map(m => m[1] + ' ' + m[2]).join(', '))
}
const guard = (bytes, baseline) => guardDocxExport({ success: true, bytes }, { baseline, log(words) { throw new Error(words) } })
async function save(opened, exported) {
  const result = await guard(exported, await readDocxBaseline(opened))
  assert.equal(result.success, true)
  assert.equal(result.size ?? result.bytes.length, result.bytes.length)
  return kindsOf(result.bytes)
}
const HEAD = words('合同'), FOOT = PAGE(1)

test('even pages without a header of their own stay without one, also where the style has a line', async () => {
  const own = { 'header default': HEAD, 'footer even': FOOT, 'footer default': FOOT }
  assert.deepEqual(await save(await docx([own], { alternating: true }), await docx([{ 'header even': BLANK.header, ...own }], { alternating: true })), ['footer even, footer default'.replace(/^/, 'header default, ')])
})
test('a first page without a header or footer of its own stays without one', async () => {
  const all = { 'header default': HEAD, 'footer default': PAGE(2), titlePg: true }
  assert.deepEqual(await save(await docx([all]), await docx([{ ...all, 'header first': BLANK.header, 'footer first': BLANK.footer }])), ['header default, footer default'])
})
test('pages that somebody gave the words of the other ones keep them', async () => {
  const own = { 'header default': HEAD, 'footer default': FOOT, titlePg: true }, alternating = { alternating: true }
  for (const [kind, content] of [['header even', HEAD], ['footer even', FOOT], ['header first', HEAD], ['footer first', FOOT]]) {
    const exported = await docx([{ [kind]: content, ...own }, {}], alternating), all = [kind + ', header default, footer default', '']
    let bytes = await docx([own, {}], alternating)
    const opened = await readDocxBaseline(bytes)
    for (const step of ['saved', 'again']) {
      bytes = (await guard(exported, opened)).bytes
      assert.deepEqual(await kindsOf(bytes), all, kind + ' ' + step)
    }
    assert.deepEqual(await save(bytes, exported), all, kind + ' opened again')
  }
})
test('the copy of the usual one Writer keeps where no first page is different goes, so the sections after it need none', async () => {
  const one = { 'header default': HEAD }, two = { ...one, titlePg: true }, blank = { ...two, 'header first': BLANK.header }
  assert.deepEqual(await save(await docx([one, two, two]), await docx([{ ...one, 'header first': HEAD }, blank, blank])), ['header default', 'header default', 'header default'])
  // One that is used is somebody's.
  assert.deepEqual(await save(await docx([one, two, two]), await docx([{ ...two, 'header first': HEAD }, blank, blank])), Array(3).fill('header default, header first'))
})
test('no header at all: the empty ones go, the usual one too', async () => {
  const blank = { 'header even': BLANK.header, 'header default': BLANK.header, 'footer even': BLANK.footer, 'footer first': '<w:p/>' }
  assert.deepEqual(await save(await docx([{ 'footer default': FOOT }]), await docx([{ ...blank, 'footer default': FOOT }])), ['footer default'])
})
test('a file without section properties has none either', async () => {
  const zip = await JSZip.loadAsync(await docx([{}]))
  zip.file('word/document.xml', `<w:document ${NS}><w:body><w:p/></w:body></w:document>`)
  assert.deepEqual(await save(await zip.generateAsync({ type: 'uint8array' }), await docx([{ 'header default': BLANK.header, 'header even': BLANK.header }])), [''])
})
test('what somebody put there stays: words, a line, a picture, another look', async () => {
  const own = { 'header default': HEAD, titlePg: true }, opened = await docx([own], { alternating: true })
  const line = '<w:pBdr><w:bottom w:val="single" w:sz="12" w:space="1" w:color="000000"/></w:pBdr>'
  for (const [what, content] of Object.entries({
    words: words('首页'), space: words(' '), line: empty('Header', line), noLine: empty('Header', '<w:jc w:val="end"/>'), topLine: empty('Footer', line),
    picture: '<w:p><w:r><w:drawing/></w:r></w:p>', two: BLANK.header + BLANK.header, style: empty('Title'), marks: '<w:p><w:pPr><w:pStyle w:val="Header"/><w:rPr><w:b/></w:rPr></w:pPr></w:p>',
  })) for (const kind of ['first', 'even']) {
    assert.deepEqual(await save(opened, await docx([{ ['header ' + kind]: content, ...own }], { alternating: true })), [`header ${kind}, header default`], what + ' ' + kind)
  }
})
test('each section goes on with what the one before shows', async () => {
  const one = { 'header default': HEAD, 'header first': words('封面'), titlePg: true }, two = { 'header default': words('正文'), titlePg: true }
  // The second section shows the first page header of the first one. One written there is somebody's.
  assert.deepEqual(await save(await docx([one, two]), await docx([one, { ...two, 'header first': BLANK.header }])), ['header default, header first', 'header default, header first'])
  // Here only the second one has it: the first stays without, the third goes on with that of the second.
  assert.deepEqual(await save(await docx([two, one, two]), await docx([{ ...two, 'header first': BLANK.header }, one, two])), ['header default', 'header default, header first', 'header default'])
})
test('an empty one that Writer wrote a section too early goes back to the section that has it', async () => {
  const one = { 'header default': HEAD }, two = { 'header default': words('正文'), 'header even': BLANK.header }, early = { ...one, 'header even': BLANK.header }, late = { 'header default': words('正文') }
  const alternating = { alternating: true }
  assert.deepEqual(await save(await docx([one, one, two, one], alternating), await docx([early, one, late, one], alternating)), ['header default', 'header default', 'header even, header default', 'header default'])
  // Nothing goes back where somebody has put something in between: that is what the pages showed.
  assert.deepEqual(await save(await docx([one, one, two], alternating), await docx([early, { ...one, 'header even': words('新') }, late], alternating)), ['header default', 'header default, header even', 'header default'])
})
test('once one stays, the sections after it keep theirs, or they would show it', async () => {
  const own = { 'header default': HEAD, titlePg: true }, blank = { ...own, 'header first': BLANK.header }
  assert.deepEqual(await save(await docx([own, own, own]), await docx([blank, { ...own, 'header first': words('新') }, blank])),
    ['header default', 'header default, header first', 'header default, header first'])
})
test('pages that have become different since keep what they show', async () => {
  const own = { 'header default': HEAD }, both = { 'header even': BLANK.header, 'header first': BLANK.header, ...own }
  assert.deepEqual(await save(await docx([own]), await docx([{ ...both, titlePg: true }])), ['header first, header default'])
  assert.deepEqual(await save(await docx([own]), await docx([both], { alternating: true })), ['header even, header default'])
  assert.deepEqual(await save(await docx([own, own]), await docx([both, { ...both, titlePg: true }])), ['header default', 'header first, header default'])
})
test('a section that only goes on after one with a first page of its own did not get one from somebody', async () => {
  const opened = [{ 'header default': HEAD, titlePg: true }, { type: 'continuous' }]
  const saved = [{ 'header default': HEAD, 'header first': BLANK.header, titlePg: true }, { 'header default': HEAD, 'header first': BLANK.header, type: 'continuous', titlePg: true }]
  assert.deepEqual(await save(await docx(opened), await docx(saved)), ['header default', 'header default'])
})
test('a first page that got an empty header for the engine loses only an empty one', async () => {
  const own = { 'header default': HEAD, titlePg: true }, opened = await docx([{ ...own, 'header first': 'GIVEN' }])
  assert.deepEqual(await save(opened, await docx([{ ...own, 'header first': empty('Normal', '<w:widowControl w:val="false"/>') }])), ['header default'])
  assert.deepEqual(await save(opened, await docx([{ ...own, 'header first': HEAD }])), ['header default, header first'])
  // Writer says it where a paragraph keeps its lines together, which they do unless the style says otherwise.
  const together = { ...own, 'header first': empty('Normal', '<w:widowControl/><w:bidi w:val="0"/><w:jc w:val="start"/>') }
  assert.deepEqual(await save(opened, await docx([together], { styles: STYLES.replace('<w:widowControl w:val="false"/>', '') })), ['header default'])
  assert.deepEqual(await save(opened, await docx([together])), ['header default, header first'], 'not as the style has it')
})
test('with a section more or less only a kind no section had goes', async () => {
  const own = { 'header default': HEAD, 'footer default': FOOT }, blank = { ...own, 'header even': BLANK.header, 'footer even': BLANK.footer }
  const opened = await docx([own, { ...own, 'footer even': FOOT }])
  assert.deepEqual(await save(opened, await docx([blank, blank, blank])), Array(3).fill('header default, footer default, footer even'))
})
test('the earlier properties a tracked change keeps are no section', async () => {
  const own = { 'header default': HEAD, extra: change(1) }
  assert.deepEqual(await save(await docx([own, { titlePg: true }]), await docx([{ ...own, 'header even': BLANK.header }, { titlePg: true, 'header first': BLANK.header }])), ['header default', ''])
})
test('nothing to take out: the same bytes; saved again: the same file', async () => {
  const own = { 'header default': HEAD, 'footer default': FOOT }, all = { ...own, 'header even': BLANK.header, 'footer even': BLANK.footer }
  const opened = await docx([own]), same = await docx([own], { prefix: 'rId' })
  assert.equal((await guard(same, await readDocxBaseline(opened))).bytes, same)
  const full = Object.fromEntries(['header', 'footer'].flatMap(part => ['default', 'first', 'even'].map(type => [part + ' ' + type, part === 'header' ? BLANK.header : BLANK.footer])))
  const exported = await docx([full])
  assert.equal((await guard(exported, await readDocxBaseline(exported))).bytes, exported, 'a file that has them all keeps them, empty or not')
  let bytes = opened
  for (let i = 0; i < 3; i++) {
    bytes = (await guard(await docx([all]), await readDocxBaseline(bytes))).bytes
    assert.deepEqual(await kindsOf(bytes), ['header default, footer default'], 'save ' + (i + 1))
  }
})
test('a page colour the file does not show is still in it: with it Word draws the line of an empty header', async () => {
  const white = '<w:background w:color="FFFFFF" w:themeColor="background1"/>', body = [{ 'footer default': FOOT }]
  const after = async (opened, exported) => (await (await JSZip.loadAsync((await guard(exported, await readDocxBaseline(opened))).bytes)).file('word/document.xml').async('string')).match(/^<w:document[^>]*>([\s\S]*?)<w:body>/)[1]
  const opened = await docx(body, { background: white }), plain = await docx(body)
  assert.equal(await after(opened, plain), white)
  assert.equal(await after(opened, await docx([{ 'footer even': BLANK.footer, ...body[0] }])), white, 'with a footer taken out as well')
  assert.equal(await after(opened, await docx(body, { background: '<w:background w:color="00FF00"/>', shown: true })), '<w:background w:color="00FF00"/>', 'a colour somebody chose')
  assert.equal(await after(await docx(body, { background: white, shown: true }), plain), '', 'one that was shown was taken away by somebody')
  assert.equal(await after(plain, plain), '')
})
test('files compared or merged: only if none of them had it', async () => {
  const own = { 'header default': HEAD }, exported = await docx([{ ...own, 'header even': BLANK.header }])
  const a = await readDocxBaseline(await docx([own])), b = await readDocxBaseline(await docx([{ ...own, 'header even': HEAD }]))
  assert.deepEqual(await kindsOf((await guard(exported, mergeBaselines([a, a]))).bytes), ['header default'])
  assert.equal((await guard(exported, mergeBaselines([a, b]))).bytes, exported)
})
test('a file too large to check in time is looked at all the same; one that was never read is left alone', async () => {
  const own = { 'header default': HEAD }, exported = await docx([{ ...own, 'header even': BLANK.header }])
  const late = await readDocxBaseline(await docx([own], { alternating: true }), { budgetMs: -1, log() {} })
  assert.equal(late.unread, true)
  assert.deepEqual(await kindsOf((await guard(exported, late)).bytes), ['header default'])
  assert.equal((await guard(exported, null)).bytes, exported)
})
