// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// overflowPunct, topLinePunct and the size of the paper are saved as the opened file has them (dev-board#2775). The
// engine here does to a file what the real one does (tests/lowa-e2e/docx-paragraph-layout.mjs asks that one).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { withParagraphLayout } from '../../src/utils/docxParagraphLayout.js'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main', OFFICE = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const p = (text, own = '') => `<w:p>${own && `<w:pPr>${own}</w:pPr>`}<w:r><w:t>${text}</w:t></w:r></w:p>`
const EMPTY = text => p(text, ' ').replace(' ', '')
const box = inner => `<w:p><w:r><w:pict><w:txbxContent>${inner}</w:txbxContent></w:pict></w:r></w:p>`
const size = (w, h, more = '') => `<w:pgSz w:w="${w}" w:h="${h}"${more}/>`
const sect = (pgSz, rest = '') => `<w:sectPr>${pgSz}<w:pgMar w:top="1440"/>${rest}</w:sectPr>`
const ON = '<w:overflowPunct/>', OFF = '<w:overflowPunct w:val="0"/>', TOP = '<w:topLinePunct/>', NO_TOP = '<w:topLinePunct w:val="0"/>', A4 = size(11910, 16840)
/** A file of parts given as the inside of their root. Every part but the body is found by its relationship only. */
async function docx(body, parts = {}) {
  const zip = new JSZip(), root = (tag, xml) => `<w:${tag} xmlns:w="${W}">${xml}</w:${tag}>`
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  zip.file('word/document.xml', root('document', `<w:body>${body}</w:body>`))
  for (const [kind, xml] of Object.entries(parts)) zip.file(`word/my${kind}.xml`, root(kind, xml))
  zip.file('word/_rels/document.xml.rels', `<Relationships>${Object.keys(parts).map((kind, i) => `<Relationship Id="r${i}" Type="${OFFICE}/${kind}" Target="${i ? '/word/' : ''}my${kind}.xml"/>`).join('')}</Relationships>`)
  return zip.generateAsync({ type: 'uint8array' })
}
const read = async (bytes, part = 'document') => (await (await JSZip.loadAsync(bytes)).file(`word/${part}.xml`).async('string')).replace(/^<[^>]*>(<w:body>)?|(<\/w:body>)?<[^>]*>$/g, '')
const change = async (bytes, edit) => {
  const zip = await JSZip.loadAsync(bytes)
  for (const name of Object.keys(zip.files).filter(n => /^word\/\w+\.xml$/.test(n))) zip.file(name, edit(await zip.file(name).async('string'), name))
  return zip.generateAsync({ type: 'uint8array' })
}
const NEAR = { 11910: 11906, 16840: 16838, 10433: 10440, 14742: 14740 }
/** What opening and saving in the engine does. */
const engineWrites = (xml, name) => {
  const own = zone => zone.replace(/<w:p>(<w:pPr>(?:(?!<\/w:pPr>)[^])*<\/w:pPr>)?/g, (all, has) => /overflowPunct/.test(has || '') ? all : `<w:p><w:pPr><w:overflowPunct w:val="false"/>${(has || '').slice(7) || '</w:pPr>'}`)
  const out = xml.replace(/<w:overflowPunct[^>]*>/g, tag => `<w:overflowPunct w:val="${/"(?:0|false|off)"/.test(tag)}"/>`).replace(/<w:topLinePunct[^>]*>/g, '').replace(/<w:pPr><\/w:pPr>/g, '')
    .replace(/<w:pgSz w:w="(\d+)" w:h="(\d+)"[^>]*>/g, (all, w, h) => `<w:pgSz w:w="${NEAR[w] || w}" w:h="${NEAR[h] || h}"${/landscape/.test(all) ? ' w:orient="landscape"' : ''}/>`)
  return name.includes('comments') ? own(out) : out.replace(/<w:txbxContent>[^]*?<\/w:txbxContent>/g, own)
}
/** The real relay on that engine. `edit` is what the user does to the open document. */
function editor() {
  let receive, open
  const answers = [], seen = []
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: async ({ __lo, reqId, action, params }) => {
      seen.push({ action, params })
      let result = answers.shift()
      if (!result && action === 'load_document') { open = params.bytes ? await change(params.bytes, engineWrites) : await docx(''); result = { success: true, ...(params.baseline && { baselineBytes: open }) } }
      if (!result && action === 'export_document') result = { success: true, bytes: open, size: open.length }
      receive({ __lo, type: 'result', reqId, result: result || { success: true } })
    },
  })
  const run = (action, params) => relay.executeCommand(action, params)
  return {
    run, answers, seen, dispose: () => relay.dispose(),
    load: (bytes, more) => run('load_document', { name: 'a.docx', fileType: 'docx', baseline: true, bytes, ...more }),
    save: async () => { const result = await run('export_document', { name: 'a.docx' }); assert.equal(result.success, true); assert.equal(result.size, result.bytes.length); return result.bytes },
    edit: async how => { open = await change(open, how) },
  }
}
const turned = xml => xml.replaceAll(OFF, '<w:overflowPunct w:val="false"/>').replaceAll(ON, '<w:overflowPunct w:val="true"/>')
/** Opens a body and saves it, unless told otherwise: the saved body, with overflowPunct written the engine's way. */
async function saved(body, parts, edit) {
  const one = editor()
  await one.load(await docx(body, parts))
  if (edit) await one.edit(edit)
  return one.save()
}

test('each paragraph is saved the way it is written, on, off or not at all', async () => {
  const body = p('a', ON) + p('b', OFF) + p('c') + p('d', '<w:overflowPunct w:val="1"/>') + p('e', '<w:overflowPunct w:val="false"></w:overflowPunct>') + p('f', '<w:pStyle w:val="S"/><w:overflowPunct w:val="on"/><w:jc w:val="both"/>')
  assert.equal(await read(await saved(body)), turned(p('a', ON) + p('b', OFF) + p('c') + p('d', ON) + p('e', OFF) + p('f', `<w:pStyle w:val="S"/>${ON}<w:jc w:val="both"/>`)))
})
test('styles, headers, footers, notes and comments too', async () => {
  const xml = p('a', ON + TOP) + p('b', OFF) + p('c', NO_TOP)
  const bytes = await saved(p('x'), { styles: `<w:style><w:pPr>${OFF}${TOP}</w:pPr></w:style>`, header: xml, footer: xml, footnotes: xml, endnotes: xml, comments: xml })
  assert.equal(await read(bytes, 'mystyles'), turned(`<w:style><w:pPr>${OFF}${TOP}</w:pPr></w:style>`))
  for (const kind of ['header', 'footer', 'footnotes', 'endnotes']) assert.equal(await read(bytes, 'my' + kind), turned(xml), kind)
  // The engine adds its own to the third; the file has both kinds, so it cannot be told from one that was chosen.
  assert.equal(await read(bytes, 'mycomments'), turned(p('a', ON + TOP) + p('b', OFF) + p('c', OFF + NO_TOP)))
})
test('what the engine adds to text boxes and comments that never say it is taken out', async () => {
  for (const [inner, expected] of [[p('a') + p('b', '<w:jc/>'), EMPTY('a') + p('b', '<w:jc/>')], [p('a', ON) + p('b'), p('a', ON) + EMPTY('b')]]) {
    const bytes = await saved(p('x', OFF) + box(inner), { header: box(inner), comments: inner })
    assert.equal(await read(bytes), turned(p('x', OFF) + box(expected)))
    assert.equal(await read(bytes, 'mycomments'), turned(expected))
  }
})
test('topLinePunct goes back to its place, beside w:cnfStyle, before a tracked change and the end of a section', async () => {
  const cnf = '<w:cnfStyle w:val="000000100000" w:oddHBand="1"/>', odd = '<w:cnfStyle w:val="111111110001"/>'
  const body = p('a', `<w:pStyle w:val="S"/><w:keepNext/>${TOP}<w:autoSpaceDE w:val="0"/><w:spacing w:line="400"/><w:rPr><w:b/></w:rPr>`) + p('b', NO_TOP) + p('c', `${TOP}<w:jc w:val="both"/>${cnf}<w:rPr/>`)
    + p('d', `<w:jc/>${cnf}`) + p('e', `<w:jc/>${odd}`) + p('f', `${TOP}<w:rPr/><w:pPrChange w:id="1"><w:pPr>${NO_TOP}<w:jc/></w:pPr></w:pPrChange>`) + p('g', `${TOP}<w:spacing/>${sect(size(11906, 16838))}`) + p('h', '<w:jc/>') + sect(size(11906, 16838))
  assert.equal(await read(await saved(body)), body)
})
test('where the engine writes the end of a section first, topLinePunct still stands right', async () => {
  const end = sect(size(11906, 16838)), body = p('a', `<w:pStyle w:val="S"/>${TOP}<w:jc/>${end}`)
  const bytes = await saved(body, {}, xml => xml.replace(/(<w:pStyle[^]*?)(<w:sectPr>[^]*?<\/w:sectPr>)/, '$2$1'))
  assert.equal(await read(bytes), p('a', `${end}<w:pStyle w:val="S"/>${TOP}<w:jc/>`))
})
test('it moves, is copied and is deleted with its paragraph; a new paragraph has none', async () => {
  const one = editor()
  await one.load(await docx(p('a', TOP) + p('b') + p('c', NO_TOP)))
  await one.edit((xml, name) => name.includes('document') ? xml.replace(/(<w:p>[^]*?<\/w:p>)(<w:p>[^]*?<\/w:p>)(<w:p>[^]*?<\/w:p>)/, (all, a, b, c) => b + a + p('new') + a + c.replace('>c<', '>changed<')) : xml)
  assert.equal(await read(await one.save()), p('b') + p('a', TOP) + p('new') + p('a', TOP) + p('changed', NO_TOP))
})
test('a saved file opened and saved again is the same, and so is a second save', async () => {
  const body = p('a', ON + TOP) + p('b', OFF + NO_TOP) + box(p('c')) + p('d', sect(A4)) + sect(size(16840, 11910, ' w:orient="landscape" w:code="9"'))
  const one = editor()
  await one.load(await docx(body))
  const first = await one.save(), text = await read(first)
  assert.equal(await read(await one.save()), text)
  await one.load(first)
  assert.equal(await read(await one.save()), text)
  assert.equal(text, turned(body.replace(p('c'), EMPTY('c'))))
})
test('the export made on opening gets the same as a save: a file opened and closed is no change', async () => {
  const one = editor(), { baselineBytes } = await one.load(await docx(p('a', ON + TOP) + box(p('b')) + sect(A4)))
  assert.equal(await read(baselineBytes), await read(await one.save()))
  assert.match(await read(baselineBytes), /topLinePunct.*11910/)
})

const two = sect(A4), sizes = async bytes => (await read(bytes)).match(/<w:pgSz[^>]*>/g)
test('paper is saved in its own size; a size or direction the user chose stays', async () => {
  const body = p('a', sect(A4)) + p('b', sect(size(10433, 14742))) + p('c', sect(size(12240, 15840))) + two
  assert.deepEqual(await sizes(await saved(body)), [A4, size(10433, 14742), size(12240, 15840), A4])
  const wide = size(16838, 11906, ' w:orient="landscape"'), legal = size(12240, 20160)
  const picked = await saved(body, {}, (xml, name) => name.includes('document') ? xml.replace(size(11906, 16838), wide).replace(size(10440, 14740), legal).replace(size(12240, 15840), size(11906, 16838)) : xml)
  assert.deepEqual(await sizes(picked), [wide, legal, size(11906, 16838), A4])
})
test('sections added or taken out: only what can be told for certain', async () => {
  const add = (xml, name) => name.includes('document') ? xml.replace('<w:body>', '<w:body>' + p('new', sect(size(11906, 16838)))) : xml
  assert.deepEqual(await sizes(await saved(p('a', sect(A4)) + two, {}, add)), [A4, A4, A4])
  assert.deepEqual(await sizes(await saved(p('a', sect(A4)) + sect(size(11906, 16838)), {}, add)), [size(11906, 16838), size(11906, 16838), size(11906, 16838)])
})
test('the paper a section had before a tracked change is not counted', async () => {
  const was = '<w:sectPrChange w:id="1"><w:sectPr><w:pgSz w:w="10433" w:h="14742"/></w:sectPr></w:sectPrChange>'
  assert.deepEqual(await sizes(await saved(p('a', sect(A4, was)) + two)), [A4, size(10440, 14740), A4])
})
test('without the export made on opening, or after another rounding than that of a standard size, paper stays as it is saved', async () => {
  const one = editor()
  await one.load(await docx(p('a', ON) + two), { baseline: false })
  assert.equal(await read(await one.save()), turned(p('a', ON) + sect(size(11906, 16838))))
  // Paper differing by > 30 twips is restored by withEngineShape (#3197), not treated as a rounding by withParagraphLayout.
  const far = sect(size(10433, 16840)), opened = await docx(far), savedFar = await docx(sect(size(11906, 16838)))
  const direct = withParagraphLayout({
    dispose() {},
    async executeCommand(action) { return action === 'load_document' ? { success: true, baselineBytes: savedFar } : { success: true, bytes: savedFar, size: savedFar.length } },
  })
  await direct.executeCommand('load_document', { name: 'a.docx', fileType: 'docx', baseline: true, bytes: opened })
  assert.deepEqual(await sizes((await direct.executeCommand('export_document', { name: 'a.docx' })).bytes), [size(11906, 16838)])
})

test('a file without any of it goes to the engine and comes back as the same object', async () => {
  const one = editor(), bytes = await docx(p('a', '<w:jc/>') + sect(size(11906, 16838)))
  await one.load(bytes)
  assert.equal(one.seen[0].params.bytes, bytes)
  const answer = { success: true, bytes, size: bytes.length }
  one.answers.push(answer)
  assert.equal((await one.run('export_document')).bytes, bytes)
  const xlsx = new Uint8Array([0x50, 0x4b, 3, 4, 1]), text = new Uint8Array([1, 2, 3])
  for (const other of [xlsx, text]) {
    one.answers.push({ success: true }, { success: true, bytes: other, size: other.length })
    await one.load(other)
    assert.equal(one.seen.findLast(call => call.action === 'load_document').params.bytes, other)
    assert.equal((await one.run('export_document')).bytes, other)
  }
})
test('a part that cannot be read stays as it is', async () => {
  const body = '<!-- -->' + p('a', ON + TOP), one = editor(), bytes = await docx(body)
  await one.load(bytes)
  assert.equal(one.seen[0].params.bytes, bytes)
})
test('a refused save keeps its copy right too', async () => {
  const one = editor()
  await one.load(await docx(p('a', ON + TOP)))
  const copy = await one.save()
  one.answers.push({ success: false, code: 'X', copy: await change(await docx(p('a', ON + '<w:cnfStyle w:val="000011110000"/>')), xml => xml) })
  const refused = await one.run('export_document')
  assert.equal(refused.success, false)
  assert.equal(turned(await read(refused.copy)), await read(copy))
})
test('it belongs to the document that is open', async () => {
  const wps = await docx(p('a') + box(p('b', ON)) + two), one = editor()
  await one.load(wps)
  one.answers.push({ success: false, message: 'no' })
  await one.load(await docx(p('z')))
  assert.match(await read(await one.save()), /<w:txbxContent>.*11910/, 'a file that did not open changes nothing')
  // A comparison takes the other file in the same way and leaves the open one as it is.
  const older = await docx(p('a', ON + TOP) + sect(size(10433, 14742)))
  await one.run('compare_document', { baseBytes: older })
  assert.equal(await read(one.seen.at(-1).params.baseBytes), p('a', OFF + TOP + '<w:cnfStyle w:val="000011110000"/>') + sect(size(10433, 14742)))
  assert.deepEqual(await sizes(await one.save()), [A4])
  await one.load(undefined, { blank: true })
  one.answers.push({ success: true, bytes: await docx(box(p('n', OFF)) + sect(size(11906, 16838))) })
  assert.equal(await read((await one.run('export_document')).bytes), box(p('n', OFF)) + sect(size(11906, 16838)))
})
test('a document made of several files gets its marks back and keeps its paper', async () => {
  const one = editor(), a = await docx(p('a', TOP) + two), b = await docx(p('b', ON + NO_TOP))
  await one.run('build_merge_draft', { baseBytes: a, otherBytes: b, mainBytes: a })
  const sent = one.seen.at(-1).params, mark = async bytes => (await read(bytes)).match(/<w:cnfStyle[^>]*>/)[0]
  assert.equal(await mark(sent.baseBytes), await mark(sent.mainBytes))
  assert.notEqual(await mark(sent.baseBytes), await mark(sent.otherBytes))
  one.answers.push({ success: true, bytes: await docx(p('a', await mark(sent.baseBytes)) + p('b', await mark(sent.otherBytes)) + sect(size(11906, 16838))), size: 1 })
  assert.equal(await read((await one.run('export_document')).bytes), p('a', TOP) + p('b', NO_TOP) + sect(size(11906, 16838)))
})
test('commands stay in the order they were sent', async () => {
  const one = editor(), file = await docx(p('a', ON))
  await Promise.all([one.load(file), one.run('insert_at_cursor', { text: 'x' }), one.run('export_document'), one.load(file), one.run('undo')])
  assert.deepEqual(one.seen.map(call => call.action), ['load_document', 'insert_at_cursor', 'export_document', 'load_document', 'undo'])
})
test('closed while a file is read, the command is answered as by a closed editor', async () => {
  const one = editor(), opening = one.load(await docx(p('a', ON)))
  one.dispose()
  const answer = await opening
  assert.equal(answer.success, false)
  assert.equal(one.seen.length, 0)
})
