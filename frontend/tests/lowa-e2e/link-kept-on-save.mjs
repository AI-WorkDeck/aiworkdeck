// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2881, real engine: a link whose text was edited, then read once by the AI, is still one link in the saved
// docx, in every part of the document; two links that were always two stay two, whatever was edited between them.
// Every case: load -> type -> AI read -> save -> reopen -> accept all / reject all -> save, and the links are read
// from the docx XML. Same cases in the native Writer: desktop/tests/test_native_link_on_save.py
//   node tests/lowa-e2e/link-kept-on-save.mjs [part of a case name]
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"'
const REL = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships/'
const TYPE = 'application/vnd.openxmlformats-officedocument.wordprocessingml.'
const run = (text, props = '') => `<w:r><w:rPr>${props}</w:rPr><w:t xml:space="preserve">${text}</w:t></w:r>`
const link = (inner, id = 'rIdA', attrs = '') => `<w:hyperlink r:id="${id}"${attrs}>${inner}</w:hyperlink>`
const p = inner => `<w:p>${inner}</w:p>`
const who = 'w:author="Reviewer" w:date="2026-12-20T10:00:00Z"'
const del = (text, id = 31) => `<w:del w:id="${id}" ${who}>${run(text).replace(/w:t(?=[ >])/g, 'w:delText')}</w:del>`
const ins = (text, id = 32) => `<w:ins w:id="${id}" ${who}>${run(text)}</w:ins>`

// one docx with body XML and, on request, a header, a footer, a footnote and an endnote
async function docx({ body, header, footer, footnote, endnote }) {
  const zip = new JSZip(), parts = { document: 'document.main', header1: 'header', footer1: 'footer', footnotes: 'footnotes', endnotes: 'endnotes', comments: 'comments' }
  const links = `<Relationship Id="rIdA" Type="${REL}hyperlink" Target="https://example.invalid/a" TargetMode="External"/><Relationship Id="rIdB" Type="${REL}hyperlink" Target="https://example.invalid/b" TargetMode="External"/>`
  const rels = extra => `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${links}${extra}</Relationships>`
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>'
    + Object.entries(parts).map(([n, t]) => `<Override PartName="/word/${n}.xml" ContentType="${TYPE}${t}+xml"/>`).join('') + '</Types>')
  zip.file('_rels/.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="${REL}officeDocument" Target="word/document.xml"/></Relationships>`)
  zip.file('word/_rels/document.xml.rels', rels(['header', 'footer'].map(n => `<Relationship Id="rId${n}" Type="${REL}${n}" Target="${n}1.xml"/>`).join('')
    + ['footnotes', 'endnotes', 'comments'].map(n => `<Relationship Id="rId${n}" Type="${REL}${n}" Target="${n}.xml"/>`).join('')))
  const note = (tag, ref) => (tag ? `<w:r><w:${ref}Reference w:id="1"/></w:r>` : '')
  zip.file('word/document.xml', `<w:document ${NS}><w:body>${body}${footnote || endnote ? p(run('Notes') + note(footnote, 'footnote') + note(endnote, 'endnote')) : ''}<w:sectPr><w:headerReference w:type="default" r:id="rIdheader"/><w:footerReference w:type="default" r:id="rIdfooter"/><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/></w:sectPr></w:body></w:document>`)
  zip.file('word/comments.xml', `<w:comments ${NS}><w:comment w:id="0" ${who}>${p(run('Check'))}</w:comment></w:comments>`)
  zip.file('word/header1.xml', `<w:hdr ${NS}>${p(header || run('Head'))}</w:hdr>`)
  zip.file('word/footer1.xml', `<w:ftr ${NS}>${p(footer || run('Foot'))}</w:ftr>`)
  for (const [n, tag, inner] of [['footnotes', 'footnote', footnote], ['endnotes', 'endnote', endnote]])
    zip.file(`word/${n}.xml`, `<w:${n} ${NS}><w:${tag} w:id="-1" w:type="separator">${p(run(''))}</w:${tag}><w:${tag} w:id="0" w:type="continuationSeparator">${p(run(''))}</w:${tag}><w:${tag} w:id="1">${p(inner || run('Note'))}</w:${tag}></w:${n}>`)
  for (const n of ['header1', 'footer1', 'footnotes', 'endnotes']) zip.file(`word/_rels/${n}.xml.rels`, rels(''))
  return Array.from(await zip.generateAsync({ type: 'uint8array' }))
}
// What a docx says, one line per paragraph with a link in it: <a:text> per link, [-struck-], {+inserted+}
async function linkLines(bytes) {
  const zip = await JSZip.loadAsync(Uint8Array.from(bytes)), lines = [], details = []
  for (const name of Object.keys(zip.files).filter(n => /^word\/(document|header\d*|footer\d*|footnotes|endnotes)\.xml$/.test(n)).sort()) {
    const rel = zip.file(name.replace('word/', 'word/_rels/') + '.rels'), targets = {}
    if (rel) for (const m of (await rel.async('string')).matchAll(/<Relationship\s[^>]*>/g)) targets[/\sId="([^"]*)"/.exec(m[0])[1]] = /\sTarget="([^"]*)"/.exec(m[0])[1]
    // a text box is written twice (drawing and VML fallback): one of them is enough
    const xml = (await zip.file(name).async('string')).replace(/<mc:Fallback>[\s\S]*?<\/mc:Fallback>/g, '')
    for (const para of xml.split('</w:p>')) {
      let line = '', style = ''
      for (const m of para.matchAll(/<w:hyperlink\s[^>]*>|<\/w:hyperlink>|<w:(ins|del)\s[^>]*[^/]>|<\/w:(?:ins|del)>|<w:rStyle w:val="([^"]*)"|<w:(?:t|delText)(?:\s[^>]*)?>([^<]*)</g)) {
        const [tag, revision, rStyle, text] = m
        if (tag.startsWith('<w:hyperlink')) {
          const id = /r:id="([^"]*)"/.exec(tag)
          line += '<' + (id ? targets[id[1]].split('/').pop() : '#') + ':'
          details.push([/w:tooltip="([^"]*)"/, /w:tgtFrame="([^"]*)"/].map(re => (re.exec(tag) || ['', ''])[1]).join('|'))
        } else if (tag === '</w:hyperlink>') line += '>'
        else if (revision) line += revision === 'ins' ? '{+' : '[-'
        else if (tag.startsWith('</w:')) line += tag === '</w:ins>' ? '+}' : '-]'
        else if (rStyle) style = rStyle
        else { line += text; if (style && line.includes('<')) details.push(style + '=' + text); style = '' }
      }
      if (line.includes('<') || /pays/.test(line)) lines.push(line)
    }
  }
  return { lines: lines.filter((l, i) => lines.indexOf(l) === i), details } // the engine writes a header twice (default and even pages)
}

const sentence = word => run('The ') + link(run(word + ' now')) + run(' pays.')
const cell = inner => `<w:tbl><w:tblPr><w:tblW w:w="5000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="5000"/></w:tblGrid><w:tr><w:tc><w:tcPr><w:tcW w:w="5000" w:type="dxa"/></w:tcPr>${inner}</w:tc></w:tr></w:tbl>`
const box = inner => `<w:p><w:r><w:pict xmlns:v="urn:schemas-microsoft-com:vml"><v:shape id="b1" type="#_x0000_t202" style="width:300pt;height:60pt"><v:textbox><w:txbxContent>${inner}</w:txbxContent></v:textbox></v:shape></w:pict></w:r></w:p>`
const twoLinks = (first, second) => p(run('The ') + first + second + run(' pays.'))
// what can stand inside a link beside its words: a comment, a bookmark, a note, a field
const comment = inner => `<w:commentRangeStart w:id="0"/>${inner}<w:commentRangeEnd w:id="0"/><w:r><w:commentReference w:id="0"/></w:r>`
const bookmark = inner => `<w:bookmarkStart w:id="7" w:name="Duty"/>${inner}<w:bookmarkEnd w:id="7"/>`
const note = '<w:r><w:footnoteReference w:id="1"/></w:r>', field = '<w:fldSimple w:instr=" PAGE "><w:r><w:t>1</w:t></w:r></w:fldSimple>'
const around = (inner, behind = '') => ({ body: p(run('The ') + link(inner) + behind + run(' pays.')) })
// name, document, edits [find, offset, characters struck, typed], lines after accept all, lines after reject all
const CASES = [
  ['a letter inside the link', { body: p(sentence('Buyer')) }, [['Buyer', 1, 1, 'o']], ['The <a:Boyer now> pays.'], ['The <a:Buyer now> pays.']],
  ['a letter struck out only', { body: p(sentence('Buyer')) }, [['Buyer', 1, 1, '']], ['The <a:Byer now> pays.'], ['The <a:Buyer now> pays.']],
  ['two places in one link', { body: p(sentence('Buyer')) }, [['Buyer', 1, 1, 'o'], ['now', 1, 1, 'i']], ['The <a:Boyer niw> pays.'], ['The <a:Buyer now> pays.']],
  ['every part of the document', {
    body: p(sentence('Bodya')) + cell(p(sentence('Table')) + cell(p(sentence('Inner'))) + p(run('after'))) + box(p(sentence('Boxed'))),
    header: sentence('Upper'), footer: sentence('Lower'), footnote: sentence('Under'), endnote: sentence('Ender') },
  ['Bodya', 'Table', 'Inner', 'Boxed', 'Upper', 'Lower', 'Under', 'Ender'].map(w => [w, 1, 1, 'z']),
  ['Bzdya', 'Tzble', 'Izner', 'Bzxed', 'Ezder', 'Lzwer', 'Uzder', 'Uzper'].map(w => `The <a:${w} now> pays.`),
  ['Bodya', 'Table', 'Inner', 'Boxed', 'Ender', 'Lower', 'Under', 'Upper'].map(w => `The <a:${w} now> pays.`)],
  ['name, target and styles', { body: p(run('The ') + link(run('Buyer', '<w:rStyle w:val="Strong"/>') + run(' now', '<w:b/>'), 'rIdA', ' w:tooltip="Term sheet" w:tgtFrame="_blank"') + run(' pays.')) },
    [['Buyer', 1, 1, 'o']], ['The <a:Boyer now> pays.'], ['The <a:Buyer now> pays.']],
  ['a comment inside the link', around(run('Con') + comment(run('tract')) + run('ual duties')), [['duties', 2, 1, 'Z']], ['The <a:Contractual duZies> pays.'],
    ['The <a:Contractual duties> pays.']],
  ['a bookmark inside the link', around(run('Con') + bookmark(run('tract')) + run('ual duties')), [['duties', 2, 1, 'Z']], ['The <a:Contractual duZies> pays.'],
    ['The <a:Contractual duties> pays.']],
  ['a footnote inside the link', around(run('Contract') + note + run('ual duties')), [['duties', 2, 1, 'Z']], ['The <a:Contractual duZies> pays.'],
    ['The <a:Contractual duties> pays.']],
  ['a field inside the link', around(run('Contract ') + field + run(' duties')), [['duties', 2, 1, 'Z']], ['The <a:Contract 1 duZies> pays.'],
    ['The <a:Contract 1 duties> pays.']],
  // Written as one link, a deleted note or field at its end gives a file that does not open: left as the engine does it.
  ['a footnote struck out at the end of the link', around(run('Contractual duties') + note), [['duties', 4, 3, '']], ['The <a:Contractual duti><a: pays.>'],
    ['The <a:Contractual duti><a:es> pays.']],
  ['a field struck out right behind the link', around(run('Contractual duties'), field), [['duties', 4, 3, '']], ['The <a:Contractual duti> pays.'],
    ['The <a:Contractual duti><a:es>1 pays.']],
  // Joined, the first would take both notes in and touch the second, which would lose "der rights" on the next save.
  ['only notes between two links', around(run('Contractual') + note + '</w:hyperlink>' + note + '<w:hyperlink r:id="rIdB">' + run('Ten') + note + run('der rights')),
    [['Contractual', 3, 2, '']], ['The <a:Con><a:actual><b:Tender rights> pays.'],
    ['The <a:Con><a:tr><a:actual><b:Tender rights> pays.']],
  // The bookmark cuts the first link in the engine's eyes; joined up to there only, the word behind it would be lost.
  ['a bookmark inside the first of two links', around(run('Con') + bookmark(run('tract')) + run('ual') + '</w:hyperlink><w:hyperlink r:id="rIdA">' + run('Seller')),
    [['Contractual', 1, 1, 'Z']], ['The <a:C><a:Z>ntractual<a:Seller> pays.'],
    ['The <a:C><a:o><a:n>tractual<a:Seller> pays.']],
  // Side by side, one address or two: never one link over both, and every letter stays a link. The engine's docx filter
  // drops the rest of a second link with a tracked change in it, so that one is written in pieces. An edit at the very
  // border: nothing is joined, the links are saved as before (dev-board#2882).
  ['two links to one address, edited in the first', { body: twoLinks(link(run('Buyer')), link(run('Seller'))) }, [['Buyer', 1, 1, 'o']],
    ['The <a:Boyer><a:Seller> pays.'], ['The <a:Buyer><a:Seller> pays.']],
  ['two links to one address, edited in the second', { body: twoLinks(link(run('Buyer')), link(run('Seller'))) }, [['Seller', 2, 1, 'z']],
    ['The <a:Buyer><a:Se><a:z><a:ler> pays.'], ['The <a:Buyer><a:Se><a:l><a:ler> pays.']],
  ['two links to one address, second one from its first letter', { body: twoLinks(link(run('Buyer')), link(run('Seller'))) }, [['Seller', 0, 1, 'T']],
    ['The <a:Buyer><a:T>eller pays.'], ['The <a:Buyer><a:S><a:eller pays.>']],
  ['two links to one address, first one to its last letter', { body: twoLinks(link(run('Buyer')), link(run('Seller'))) }, [['Buyer', 4, 1, 's']],
    ['The <a:Buye><a:s><a:Seller> pays.'], ['The <a:Buye><a:r><a:Seller> pays.']],
  ['two links to one address, struck across the seam', { body: twoLinks(link(run('Buyer')), link(run('Seller'))) }, [['BuyerSeller', 4, 2, '']],
    ['The <a:Buye><a:eller> pays.'], ['The <a:Buye><a:r><a:S><a:eller> pays.']],
  ['two links to one address, already struck at the seam in the file', { body: twoLinks(link(run('Buye') + del('r') + ins('s')), link(run('Seller'))) + p(sentence('Other')) },
    [['Seller', 2, 1, 'z']], ['The <a:Buye><a:s><a:Se><a:z>ler pays.', 'The <a:Other now> pays.'], ['The <a:Buye><a:r><a:Se><a:l><a:ler pays.>', 'The <a:Other now> pays.']],
  ['two links to two addresses', { body: twoLinks(link(run('Buyer')), link(run('Seller'), 'rIdB')) }, [['Buyer', 4, 1, ''], ['Seller', 0, 1, '']],
    ['The <a:Buye><b:eller> pays.'], ['The <a:Buyer><b:S><b:eller> pays.']],
]

const DEBUG = `debug_type_over(q) { // strike and type at the caret like a person, in whatever part of the document the text is
  const d = xModel.createSearchDescriptor(); d.setSearchString(q.find); const hit = xModel.findFirst(d); if (!hit) return { success: false, message: 'not found ' + q.find };
  const c = hit.getText().createTextCursorByRange(hit.getStart()); c.goRight(q.at, false); c.goRight(q.cut, true);
  xModel.setPropertyValue('RecordChanges', true); ctrl.getViewCursor().gotoRange(c, false);
  if (q.cut) dispatchUno('.uno:Delete');
  if (q.text) css.frame.DispatchHelper.create(context).executeDispatch(ctrl.getFrame(), '.uno:InsertText', '', 0, [mkProp('Text', q.text)]);
  return { success: true }; },
debug_select(q) { const d = xModel.createSearchDescriptor(); d.setSearchString(q.find); ctrl.select(xModel.findFirst(d)); return { success: true }; },
debug_caret_before(q) { const d = xModel.createSearchDescriptor(); d.setSearchString(q.find); ctrl.getViewCursor().gotoRange(xModel.findFirst(d).getStart(), false); return { success: true }; },
debug_state() { return { success: true, pending: typeof linkState === 'undefined' ? false : !!linkState.pending, state: { modified: xModel.isModified(), recording: xModel.getPropertyValue('RecordChanges'), locked: xModel.getUndoManager().isLocked(),
  undo: xModel.getUndoManager().getAllUndoActionTitles().length, revisions: countRedlines() } }; },
debug_break_join(q) { breakJoin = !!q.on; return { success: true }; },
debug_break_look(q) { breakLook = !!q.on; return { success: true }; },`
preflight()
const server = await startServer({ patchServed(url, bytes) {
  if (url === '/office_thread.js') return Buffer.from('let breakJoin = false, breakLook = false;\n' + bytes.toString().replace('const EXEC = {', () => 'const EXEC = {\n' + DEBUG)
    .replace('function joinSplitLinks() {', m => m + '\n  if (breakJoin) throw new Error("test: no joining");')
    .replace('function forEachLinkRun(fn) {', m => m + '\n  if (breakLook) throw new Error("test: no looking");'))
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_type_over","debug_state","debug_select","debug_caret_before","debug_break_join","debug_break_look"'))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
let failed = 0
const check = async (name, fn) => {
  if (process.argv[2] && !name.includes(process.argv[2])) return
  try { await fn(); console.log('ok   ' + name) } catch (e) { failed++; console.log('FAIL ' + name + '\n     ' + String(e.message).split('\n').join('\n     ')) }
}
try {
  const page = await openEditor(browser, { clipboard: false })
  const logs = []
  page.on('console', m => logs.push(m.text()))
  const exec = async (a, q = {}) => { const r = await page.evaluate((a, q) => window.__loExecutor.executeCommand(a, q), a, q); assert.notEqual(r && r.success, false, a + ': ' + JSON.stringify(r)); return r }
  // the check for touching links ends a moment after loading, long before a person has typed anything
  const load = async bytes => {
    await exec('load_document', { name: 'link.docx', bytes })
    while ((await exec('debug_state')).pending) await new Promise(r => setTimeout(r, 20))
  }
  const save = async () => Object.values((await exec('export_document', { name: 'link.docx' })).bytes)
  const type = async edits => { for (const [find, at, cut, text] of edits) await exec('debug_type_over', { find, at, cut, text }) }
  const aiRead = () => exec('get_document_text', { __agent: true })
  const resolved = async (bytes, action) => { await load(bytes); await exec('resolve_all_revisions', { action }); return linkLines(await save()) }

  for (const [name, doc, edits, accepted, rejected] of CASES) await check(name, async () => {
    await load(await docx(doc))
    await type(edits)
    await aiRead()
    const before = (await exec('debug_state')).state
    const saved = await save()
    assert.deepEqual((await exec('debug_state')).state, before, 'saving left a trace in the open document')
    const after = { accept: await resolved(saved, 'accept'), reject: await resolved(saved, 'reject') }
    if (process.env.SHOW) console.log(JSON.stringify({ saved: (await linkLines(saved)).lines, accept: after.accept, reject: after.reject }, null, 1))
    assert.deepEqual(after.accept.lines.slice().sort(), accepted.slice().sort(), 'accept all')
    assert.deepEqual(after.reject.lines.slice().sort(), rejected.slice().sort(), 'reject all')
    if (!name.startsWith('name,')) return
    await load(await docx(doc)) // name, target and styles come out as they do from the untouched document
    assert.deepEqual(after.reject.details, (await linkLines(await save())).details)
  })
  const one = () => docx({ body: p(sentence('Buyer')) }), edited = 'The <a:B[-u-]{+o+}yer now> pays.'
  const lines = async () => (await linkLines(await save())).lines
  await check('saved again and again, read by the AI in between', async () => {
    await load(await one()); await type([['Buyer', 1, 1, 'o']])
    for (let i = 0; i < 4; i++) { await aiRead(); assert.deepEqual(await lines(), [edited]); assert.deepEqual(await lines(), [edited]) }
  })
  await check('closed, reopened and edited again', async () => {
    await load(await one()); await type([['Buyer', 1, 1, 'o']]); await aiRead()
    await load(await save()); await type([['now', 1, 1, 'i']]); await aiRead()
    assert.deepEqual(await lines(), ['The <a:B[-u-]{+o+}yer n[-o-]{+i+}w> pays.'])
  })
  await check('undo and redo after saving', async () => {
    await load(await one()); await type([['Buyer', 1, 1, 'o']]); await aiRead(); await save()
    for (let i = 0; i < 2; i++) await exec('undo')
    await aiRead(); assert.deepEqual(await lines(), ['The <a:Buyer now> pays.'])
    for (let i = 0; i < 2; i++) await exec('redo')
    await aiRead(); assert.deepEqual(await lines(), [edited])
  })
  await check('the border of two links edited, saved, undone and redone', async () => { // nobody knows the border any more: hands off
    await load(await docx({ body: twoLinks(link(run('Contractual')), link(run('Seller rights'))) }))
    await type([['ContractualSeller', 9, 3, 'Q']]); await aiRead()
    const got = [await lines()]
    for (const action of ['undo', 'redo']) { for (let i = 0; i < 2; i++) await exec(action); await aiRead(); got.push(await lines()) }
    await exec('resolve_all_revisions', { action: 'accept' }); got.push(await lines())
    assert.deepEqual(got, [['The <a:Contractu><a:[-al-]><a:[-S-]><a:{+Q+}>eller rights pays.'], ['The <a:Contractu><a:al><a:S><a:eller rights> pays.'],
      ['The <a:Contractu><a:[-al-]><a:[-S-]>{+Q+}<a:eller rights> pays.'], ['The <a:Contractu><a:Q><a:eller rights> pays.']])
  })
  for (const mode of ['final', 'margin', 'balloons']) await check('saved from the ' + mode + ' view', async () => {
    await load(await one()); await type([['Buyer', 1, 1, 'o']]); await exec('set_revision_view', { mode }); await aiRead()
    assert.deepEqual(await lines(), [edited]); await exec('set_revision_view', { mode: 'all' })
  })
  // Edited at the border, both are saved as before; the point is that they never become one link.
  await check('a link made next to one with the same address', async () => {
    await load(await docx({ body: p(run('The ') + link(run('Buyer')) + run('Seller pays.')) }))
    await exec('debug_select', { find: 'Seller' })
    await exec('set_selection_hyperlink', { url: 'https://example.invalid/a' })
    await aiRead(); await type([['Buyer', 1, 1, 'o'], ['Seller', 0, 1, 'T']]); await aiRead()
    assert.deepEqual(await lines(), ['The <a:B><a:[-u-]><a:{+o+}>yer<a:[-S-]><a:{+T+}>eller pays.'])
  })
  await check('a link inserted right behind one with the same address', async () => {
    await load(await docx({ body: p(run('The ') + link(run('Buyer')) + run(' pays.')) }))
    await exec('debug_caret_before', { find: ' pays.' })
    await exec('insert_link_with_bookmark', { text: 'Seller', url: 'https://example.invalid/a' })
    await type([['Buyer', 1, 1, 'o']]); await aiRead()
    assert.deepEqual(await lines(), ['The <a:B><a:[-u-]><a:{+o+}>yer<a:{+Seller+}> pays.'])
  })
  await check('joining fails: the file is saved, the text is untouched', async () => {
    await load(await one()); await type([['Buyer', 1, 1, 'o']]); await aiRead()
    const before = (await exec('debug_state')).state
    await exec('debug_break_join', { on: true })
    try {
      const text = (await lines())[0].replace(/<a:|>/g, '')
      assert.equal(text, 'The B[-u-]{+o+}yer now pays.')
      assert.ok(logs.some(l => l.includes('joinSplitLinks: ') && l.includes('no joining')), 'nothing in the log')
      assert.deepEqual((await exec('debug_state')).state, before)
    } finally { await exec('debug_break_join', { on: false }) }
    assert.deepEqual(await lines(), [edited], 'the next save makes it good')
  })
  await check('looking for touching links fails: nothing is joined, the text is untouched', async () => {
    await exec('debug_break_look', { on: true })
    try { await load(await docx({ body: twoLinks(link(run('Buyer')), link(run('Seller'))) })) } finally { await exec('debug_break_look', { on: false }) }
    await type([['BuyerSeller', 4, 2, 'o']]); await aiRead()
    const [line] = await lines()
    // Two links as before; the piece without its link is what the docx filter drops when nothing is joined.
    assert.equal(line, 'The <a:Buye><a:[-r-]><a:[-S-]><a:{+o+}>eller pays.')
    assert.ok(logs.some(l => l.includes('noteLinkSeams: ') && l.includes('no looking')), 'nothing in the log')
  })
} finally { await browser.close(); server.close() }
console.log(failed ? failed + ' failed' : 'all passed')
process.exit(failed ? 1 : 0)
