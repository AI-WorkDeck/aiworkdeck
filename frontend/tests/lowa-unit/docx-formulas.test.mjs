// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxFormulas.js without an engine (dev-board#3197). On the real one: tests/lowa-e2e/docx-formulas.mjs.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { withEngineShape } from '../../src/utils/docxEngineShape.js'
import { formulaStore, markFormulas, restoreFormulas, withoutNumbers } from '../../src/utils/docxFormulas.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const M = 'xmlns:m="http://schemas.openxmlformats.org/officeDocument/2006/math"', W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
const t = words => `<m:r><m:t>${words}</m:t></m:r>`
const math = inner => `<m:oMath>${inner}</m:oMath>`
const root = (inner, names = `${W} ${M}`) => `<w:document ${names}><w:body><w:p>${inner}</w:p></w:body></w:document>`
const OURS = /[\u206a-\u206d]/
/** What the engine makes of a formula: its own names and look, the number kept, "=" in front and "sum" dropped. */
const engine = xml => xml.replace(/<m:oMath(?:\s[^>]*)?>/g, `<m:oMath ${M}>`)
  .replace(/<m:r><m:rPr><m:nor\/><\/m:rPr><m:t>/g, '<m:r><m:rPr><m:lit/><m:nor/></m:rPr><w:rPr><w:rFonts w:ascii="Cambria Math"/></w:rPr><m:t xml:space="preserve">')
  .replace(/<m:t>=?(?:sum of )?/g, '<m:t xml:space="preserve">')
/** Opens `xml`, learns what the engine writes when nothing was touched, and restores `edit` of that. */
function through(xml, edit = x => x) {
  const store = formulaStore(), opened = markFormulas(xml, store)
  store.learning = true; const base = restoreFormulas(engine(opened), [store]); store.learning = false
  return { store, opened, base, saved: restoreFormulas(edit(engine(opened)), [store]) }
}

test('a formula nobody touched comes back letter for letter, and is numbered while open', () => {
  const inner = '<m:r><m:rPr><m:sty m:val="b"/></m:rPr><w:rPr><w:color w:val="C00000"/></w:rPr><m:t>=sum of A</m:t></m:r>', xml = root(math(inner) + math(t('=P')))
  const { opened, base, saved } = through(xml)
  assert.match(opened, OURS)
  for (const out of [base, saved]) {
    assert.ok(out.includes(`>${inner}</m:oMath>`) && out.includes(`>${t('=P')}</m:oMath>`))
    assert.doesNotMatch(out, OURS)
  }
})

test('a look that declares its names again is still only a look', () => {
  const inner = `<m:r><w:rPr ${W}><w:color w:val="C00000"/></w:rPr><m:t>=sum of A</m:t></m:r><m:r><w:rPr ${W} /><m:t>=P</m:t></m:r>`
  const { opened, saved } = through(root(math(inner)))
  assert.match(opened, OURS)
  assert.ok(saved.includes(`>${inner}</m:oMath>`))
})

test('brackets that are no pair are quoted text while open, inside each other too, and come back as they were', () => {
  const d = (a, b, inside) => `<m:d><m:dPr><m:begChr m:val="${a}"/><m:sepChr m:val=";"/><m:endChr m:val="${b}"/><m:ctrlPr/></m:dPr><m:e>${inside}</m:e></m:d>`
  const given = d('[', '[', t('0') + d('(', ')', t('=1')) + `<m:d><m:dPr><m:endChr m:val="]"/></m:dPr><m:e>${t('2')}</m:e></m:d>`), quoted = c => `<m:r><m:rPr><m:nor/></m:rPr><m:t>${c}</m:t></m:r>`
  const { opened, saved } = through(root(math(given)))
  const none = more => `<m:d><m:dPr><m:begChr m:val=""/>${more}<m:endChr m:val=""/>`
  assert.ok(opened.endsWith(`${quoted('[')}${none('<m:sepChr m:val=";"/>')}<m:ctrlPr/></m:dPr><m:e>${t('0')}${d('(', ')', t('=1'))}${quoted('(')}${none('')}</m:dPr><m:e>${t('2')}</m:e></m:d>${quoted(']')}</m:e></m:d>${quoted('[')}</m:oMath></w:p></w:body></w:document>`), opened)
  assert.ok(saved.includes(`>${given}</m:oMath>`))
  for (const [a, b, left] of [['{', '', true], ['', '}', true], ['', '', true], ['⌈', '⌉', true], ['|', '|', true], ['(', '', false], ['', '{', false], ['}', '', false], ['|', '', false], [']', '[', false]]) {
    const one = d(a, b, t('A')); assert.equal(markFormulas(root(math(one)), formulaStore()).includes(one), left, a + ' ' + b)
  }
  const plain = `<m:d><m:e>${t('A')}</m:e></m:d>`; assert.ok(markFormulas(root(math(plain)), formulaStore()).includes(plain))
})

test('one that was edited keeps what the engine wrote; look alone is no edit; a copy and a move come back too', () => {
  const xml = root(math(t('=sum of A')) + math(t('=B')))
  const edited = through(xml, x => x.replace('>A<', '>C<')).saved
  assert.ok(edited.includes('>C<') && !edited.includes('sum of') && edited.includes('>=B<'))
  assert.doesNotMatch(edited, OURS)
  assert.ok(through(xml, x => x.replace('Cambria Math', 'STIX')).saved.includes('>=sum of A<'))
  const turned = through(xml, x => x.replace(/(<m:oMath .*?<\/m:oMath>)(<m:oMath .*?<\/m:oMath>)/, '$2$1$2')).saved
  assert.deepEqual([...turned.matchAll(/<m:t[^>]*>([^<]*)/g)].map(m => m[1]), ['=B', '=sum of A', '=B'])
})

test('an edited formula that opened with something missing is reported, unless the user put it back or it opened whole', () => {
  const xml = root(math(t('=sum of A&quot;')) + math(t('B−C')))
  const lost = edit => through(xml, edit).store.lost
  assert.equal(lost(), false)
  assert.equal(lost(x => x.replace('>A&quot;<', '>D"<')), true)
  assert.equal(lost(x => x.replace('>A&quot;<', '>=sum of D&quot;<')), false)
  assert.equal(lost(x => x.replace('>B−C<', '>B-D<')), false)
  assert.equal(lost(x => x.replace(/<m:oMath .*?<\/m:oMath>/, '')), false, 'deleted')
})

test('without a look at the untouched file nothing is guessed: the engine\'s formula, no number', () => {
  const store = formulaStore(), saved = restoreFormulas(engine(markFormulas(root(math(t('=A'))), store)), [store])
  assert.ok(saved.includes('>A<') && !OURS.test(saved))
  const other = restoreFormulas(engine(markFormulas(root(math(t('=A'))), formulaStore())), [])   // pasted from another file
  assert.ok(other.includes('>A<') && !OURS.test(other))
})

test('formulas that hold more than a formula, or names we cannot vouch for, are opened as they are', () => {
  for (const inner of [`<w:ins w:id="1">${t('A')}</w:ins>`, `<w:del w:id="1">${t('A')}</w:del>`, `<w:r><w:t>字</w:t></w:r>${t('A')}`, `${t('A')}<w:commentReference w:id="1"/>`, '', `${t('A')}<x:y/>`]) {
    const xml = root(math(inner)); assert.equal(markFormulas(xml, formulaStore()), xml, inner)
  }
  const strict = root(math(t('A')), `${W} xmlns:m="http://purl.oclc.org/ooxml/officeDocument/math"`)
  assert.equal(markFormulas(strict, formulaStore()), strict)
})

test('who inserted the sign of a fraction, bookmarks and spelling marks inside are left out of what is put back', () => {
  const f = change => `<m:f><m:fPr><m:ctrlPr><w:rPr>${change}</w:rPr></m:ctrlPr></m:fPr><m:num>${t('=A')}</m:num><m:den>${t('B')}</m:den></m:f>`
  const { saved } = through(root(math('<w:bookmarkStart w:id="1" w:name="x"/><w:proofErr w:type="spellStart"/>' + f('<w:ins w:id="3" w:author="甲" w:date="2026-12-01T00:00:00Z"/>') + '<w:bookmarkEnd w:id="1"/>')))
  assert.ok(saved.includes(`>${f('')}</m:oMath>`), saved)
})

test('a name the export does not declare is declared with the formula that needs it', () => {
  const W14 = 'xmlns:w14="http://schemas.microsoft.com/office/word/2010/wordml"', look = '<w:rPr><w14:ligatures w14:val="none"/></w:rPr>'
  const xml = root(math(`<m:r>${look}<m:t>=A</m:t></m:r>`), `${W} ${M} ${W14}`)
  const { saved } = through(xml, x => x.replace(' ' + W14, ''))
  assert.ok(saved.includes(look) && saved.startsWith('<w:document ' + W14))
})

test('numbers are taken out wherever they stand; the user\'s own rare characters stay', () => {
  const store = formulaStore(), number = markFormulas(root(math(t('A'))), store).match(/[\u206a-\u206d]+/)[0]
  assert.equal(withoutNumbers(`<w:t>前${number}后\u206a\u206b\u206d</w:t>`), '<w:t>前后\u206a\u206b\u206d</w:t>')
})

test('through the host: baseline and saves have the file\'s own formulas, a comparison gets no numbers', async () => {
  const given = math(t('=sum of A')).replace('<m:oMath>', `<m:oMath ${M}>`), file = await docx(`<w:p>${given}</w:p>`)
  const read = async bytes => (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')
  const engineFile = async bytes => { const zip = await JSZip.loadAsync(bytes); zip.file('word/document.xml', engine(await read(bytes))); return zip.generateAsync({ type: 'uint8array' }) }
  let open, compared
  const host = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (action === 'load_document') { open = await engineFile(params.bytes); return { success: true, baselineBytes: open } }
    if (action === 'compare_document') compared = params.baseBytes
    return action === 'export_document' ? { success: true, bytes: open } : { success: true }
  } })
  const { baselineBytes } = await host.executeCommand('load_document', { bytes: file, baseline: true })
  for (const bytes of [baselineBytes, (await host.executeCommand('export_document', {})).bytes]) assert.ok((await read(bytes)).includes(`>${t('=sum of A')}</m:oMath>`))
  const saved = open
  assert.ok(!('formulasLost' in await host.executeCommand('export_document', {})))
  const edited = await JSZip.loadAsync(open); edited.file('word/document.xml', (await read(open)).replace('>A<', '>D<')); open = await edited.generateAsync({ type: 'uint8array' })
  assert.equal((await host.executeCommand('export_document', {})).formulasLost, true)
  open = saved
  assert.ok(!('formulasLost' in await host.executeCommand('export_document', {})), 'undone')
  await host.executeCommand('compare_document', { baseBytes: file })
  assert.doesNotMatch(await read(compared), OURS)
})

test('through the host: checked in another engine, a formula that lost words is reported, a whole one is not', async () => {
  const read = async bytes => (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')
  for (const [words, lost] of [['=sum of A', true], ['A+B', undefined]]) {
    let open
    const host = withEngineShape({ dispose() {}, async executeCommand(action, params) {
      if (action !== 'load_document') return { success: true, bytes: open }
      const zip = await JSZip.loadAsync(params.bytes); zip.file('word/document.xml', engine(await read(params.bytes)))
      open = await zip.generateAsync({ type: 'uint8array' })
      return { success: true }   // no baseline from this engine (dev-board#3186)
    } })
    await host.executeCommand('load_document', { bytes: await docx(`<w:p>${math(t(words)).replace('<m:oMath>', `<m:oMath ${M}>`)}</w:p>`) })
    assert.equal((await host.executeCommand('export_document', {})).formulasLost, lost, words)
  }
})

test('through the host: a formula with the invisible character that changes elsewhere are opened with keeps its own', async () => {
  const given = math(t('=sum of\u2063 A')).replace('<m:oMath>', `<m:oMath ${M}>`), by = 'w:author="A" w:date="2026-12-01T00:00:00Z"'
  const header = `<w:p><w:r><w:t>H</w:t></w:r><w:ins w:id="1" ${by}><w:del w:id="2" ${by}><w:r><w:delText>gone</w:delText></w:r></w:del></w:ins></w:p>`
  const read = async (bytes, name = 'word/document.xml') => (await JSZip.loadAsync(bytes)).file(name).async('string')
  let open
  const host = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (action !== 'load_document') return { success: true, bytes: open }
    const zip = await JSZip.loadAsync(params.bytes); zip.file('word/document.xml', engine(await read(params.bytes)))
    open = await zip.generateAsync({ type: 'uint8array' })
    return { success: true, baselineBytes: open }
  } })
  const { baselineBytes } = await host.executeCommand('load_document', { baseline: true, bytes: await docx(`<w:p>${given}</w:p>`, { headers: { header1: header } }) })
  assert.match(await read(open, 'word/header1.xml'), /\u2063/)
  for (const bytes of [baselineBytes, (await host.executeCommand('export_document', {})).bytes]) {
    assert.ok((await read(bytes)).includes(`>${t('=sum of\u2063 A')}</m:oMath>`))
    assert.doesNotMatch(await read(bytes, 'word/header1.xml'), /\u2063/)
  }
})
