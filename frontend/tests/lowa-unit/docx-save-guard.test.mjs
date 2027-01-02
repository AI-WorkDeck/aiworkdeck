// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { guardDocxExport, readDocxBaseline, INVALID_DOCX, repairDeletedFieldStart, repairCrossedDeletionEnd } from '../../src/utils/docxSaveGuard.js'
import { holdFieldText } from '../../src/utils/docxFieldText.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const document = `<w:document xmlns:w="${W}"><w:body><w:p><w:r><w:t>合同 &amp; café 😀</w:t></w:r></w:p></w:body></w:document>`
const deletion = id => `<w:del w:id="${id}" w:author="Reviewer" w:date="2026-12-20T01:02:03Z">`
const begin = '<w:r><w:rPr></w:rPr><w:fldChar w:fldCharType="begin"></w:fldChar></w:r>'
const fieldRest = '<w:r><w:delText> </w:delText></w:r><w:r><w:delInstrText> PAGE </w:delInstrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:delText>1</w:delText></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:del>'
const brokenField = `<w:document xmlns:w="${W}"><w:body><w:p><w:hyperlink w:anchor="A">${deletion(1)}${begin}${deletion(2)}${fieldRest}<w:r><w:t>pages</w:t></w:r></w:hyperlink></w:p></w:body></w:document>`
async function exported(parts = {}, extraTypes = '') {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>' + extraTypes + '</Types>')
  zip.file('word/document.xml', document)
  for (const [name, value] of Object.entries(parts)) zip.file(name, value)
  return { success: true, bytes: await zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' }), editGen: 7 }
}

test('well-formed exports retain the very same bytes, including fields, notes, text boxes and binary objects', async () => {
  const result = await exported({
    'word/footnotes.xml': `<w:footnotes xmlns:w="${W}"><w:footnote w:id="1"><w:p/></w:footnote></w:footnotes>`,
    'word/document.xml': document.replace('<w:p>', '<w:p><w:fldSimple w:instr=" PAGE "/><w:pict><w:txbxContent><w:p/></w:txbxContent></w:pict>'),
    'word/embeddings/object.bin': Uint8Array.from([0, 255, 128, 0, 60, 62]),
    'customXml/item.xml': '<?xml version="1.0" encoding="UTF-16"?><root>双字节</root>'.split('').flatMap(c => [c.charCodeAt(0) & 255, c.charCodeAt(0) >> 8]),
  })
  assert.equal(await guardDocxExport(result), result)
})

for (const [name, xml] of [
  ['word/document.xml', '<a><b></a>'],
  ['word/header1.xml', '<a x="1" x="2"/>'],
  ['word/comments.xml', '<a>&unknown;</a>'],
  ['word/footnotes.xml', '<a>'],
  ['word/_rels/document.xml.rels', '<Relationships></Relationship>'],
  ['word/styles.xml', '<bad>'],
  ['word/settings.xml', '<bad>'],
  ['word/numbering.xml', '<bad>'],
  ['word/endnotes.xml', '<bad>'],
  ['word/footer2.xml', '<bad>'],
  ['[Content_Types].xml', '<Types>'],
]) test('blocks malformed XML in ' + name + ' without returning publishable bytes', async () => {
  const input = await exported({ [name]: xml })
  const result = await guardDocxExport(input)
  assert.equal(result.success, false)
  assert.equal(result.code, INVALID_DOCX)
  assert.equal(result.bytes, undefined)
  const baseline = await readDocxBaseline(input.bytes)
  assert.equal(await guardDocxExport(input, { baseline, log() {} }), input, 'already malformed on opening must not block')
})

for (const [name, xml] of [
  ['customXml/space.xml', ' <?xml version="1.0"?><a/>'],
  ['customXml/prefix.xml', '<x:a/>'], ['customXml/empty.xml', ''],
  ['word/drawings/vml1.vml', '<xml><br></xml>'],
  ['custom/data.weird', '<bad>'],
  ['word/webSettings.xml', '<bad>'],
]) test('carried malformed part logs and saves unchanged: ' + name, async () => {
  const input = await exported({ [name]: xml }, '<Override PartName="/custom/data.weird" ContentType="application/example+xml"/>')
  const logs = []
  assert.equal(await guardDocxExport(input, { log: m => logs.push(m) }), input)
  assert.equal(logs.length, 1); assert.ok(logs[0].includes(name))
})

test('only new core damage blocks; opened-file damage and an unavailable baseline do not', async () => {
  const source = await exported({ 'word/styles.xml': '<bad>' })
  const baseline = await readDocxBaseline(source.bytes)
  assert.deepEqual([...baseline], ['word/styles.xml'])
  assert.equal(await guardDocxExport(source, { baseline, log() {} }), source)
  const changed = await exported({ 'word/styles.xml': '<bad>', 'word/comments.xml': '<bad>' })
  assert.equal((await guardDocxExport(changed, { baseline, log() {} })).code, INVALID_DOCX)
  const logs = []
  assert.equal(await readDocxBaseline(source.bytes, { budgetMs: -1, log: m => logs.push(m) }), null)
  assert.equal(await guardDocxExport(changed, { baseline: null, log: m => logs.push(m) }), changed)
  assert.equal(logs.length, 3)
})

test('a later carried-part check failure never undoes an already proven repair', async () => {
  const input = await exported({ 'word/document.xml': brokenField, 'customXml/item.xml': '<!DOCTYPE a><a/>' })
  const logs = [], checked = await guardDocxExport(input, { log: m => logs.push(m) })
  assert.equal(checked.success, true)
  assert.equal(await (await JSZip.loadAsync(checked.bytes)).file('word/document.xml').async('string'), repairDeletedFieldStart(brokenField))
  assert.equal(logs.length, 1)
})

test('the proven deleted PAGE defect closes the wrapper and preserves following text outside the field code', async () => {
  const following = '<w:r><w:delText> </w:delText></w:r>'
  const expected = brokenField.replace(begin, begin + '</w:del>').replace(following, '').replace(fieldRest.slice(following.length), fieldRest.slice(following.length).replace('</w:del>', following + '</w:del>'))
  assert.equal(repairDeletedFieldStart(brokenField), expected)
  const original = await exported({ 'word/document.xml': brokenField, 'word/embeddings/item.bin': Uint8Array.of(255, 0, 39) })
  const fixed = await guardDocxExport(original)
  assert.equal(fixed.success, true); assert.equal(fixed.editGen, original.editGen)
  const before = await JSZip.loadAsync(original.bytes), after = await JSZip.loadAsync(fixed.bytes)
  for (const [name, entry] of Object.entries(before.files)) {
    if (entry.dir) continue
    if (name === 'word/document.xml') assert.equal(await after.file(name).async('string'), expected)
    else assert.deepEqual(await after.file(name).async('uint8array'), await entry.async('uint8array'))
  }
  assert.equal(await guardDocxExport(fixed), fixed, 'a repaired file is never rewritten again')
})

test('a theme font written twice in a table of figures is saved once, and nothing else in the file changes', async () => {
  const fonts = again => `<w:rFonts w:ascii="Calibri" w:asciiTheme="minorHAnsi" w:cs="Calibri"${again} w:hAnsiTheme="minorHAnsi"/>`
  const figures = again => document.replace('<w:r><w:t>', `<w:hyperlink w:anchor="_Toc1"><w:r><w:rPr>${fonts(again)}</w:rPr><w:t>图 1</w:t></w:r></w:hyperlink><w:r><w:t>`)
  const twice = await exported({ 'word/document.xml': figures(' w:asciiTheme="minorHAnsi"'), 'word/embeddings/item.bin': Uint8Array.of(255, 0, 39) })
  const saved = await guardDocxExport(twice)
  assert.equal(saved.success, true)
  const zip = await JSZip.loadAsync(saved.bytes)
  assert.equal(await zip.file('word/document.xml').async('string'), figures(''))
  assert.deepEqual(await zip.file('word/embeddings/item.bin').async('uint8array'), Uint8Array.of(255, 0, 39))
  assert.equal((await guardDocxExport(await exported({ 'word/document.xml': figures(' w:asciiTheme="majorHAnsi"') }))).code, INVALID_DOCX, 'two different fonts: which one is right is not known')
})

test('uncertain repair, namespace rebinding and unrelated malformed parts stay blocked', async () => {
  for (const xml of [brokenField.replace(deletion(2), deletion(2).replace('Reviewer', 'Other')),
    brokenField.replace('w:fldCharType="end"', 'w:fldCharType="begin"'),
    brokenField.replace('<w:body>', '<w:body xmlns:w="urn:other">'), brokenField.replace(begin, '<w:r><w:t>not a field</w:t></w:r>')]) {
    assert.equal(repairDeletedFieldStart(xml), null)
    assert.equal((await guardDocxExport(await exported({ 'word/document.xml': xml }))).code, INVALID_DOCX)
  }
  assert.equal((await guardDocxExport(await exported({ 'word/document.xml': brokenField, 'word/comments.xml': '<bad>' }))).code, INVALID_DOCX)
})

test('checker timeout and unsupported DTD fail open with a log, never changing bytes', async () => {
  for (const [parts, options] of [[{}, { budgetMs: -1 }], [{ 'customXml/item.xml': '<!DOCTYPE a [<!ENTITY x "hello">]><a>&x;</a>' }, {}]]) {
    const logs = [], result = await exported(parts)
    assert.equal(await guardDocxExport(result, { ...options, log: message => logs.push(message) }), result)
    assert.equal(logs.length, 1)
    assert.match(logs[0], /Not checked/)
  }
})

test('checker exceptions fail open; non-DOCX and failed engine exports are unchanged', async () => {
  const logs = [], result = { success: true, bytes: Uint8Array.of(1, 2, 3) }
  assert.equal(await guardDocxExport(result, { log: m => logs.push(m) }), result)
  assert.equal(logs.length, 1)
  const zip = new JSZip(); zip.file('xl/workbook.xml', '<bad>')
  const xlsx = { success: true, bytes: await zip.generateAsync({ type: 'uint8array' }) }
  assert.equal(await guardDocxExport(xlsx), xlsx)
  const failure = { success: false, code: 'EDITOR_ENGINE_FAILED' }
  assert.equal(await guardDocxExport(failure), failure)
})

test('the shared relay checks both transport outputs before exposing success to any save caller', async () => {
  const bad = await exported({ 'word/document.xml': '<broken>' })
  for (const transport of ['LOWA', 'native']) {
    let receive
    const executor = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: msg => {
      queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result: bad }))
    } })
    const result = await executor.executeCommand('export_document', { name: transport + '.docx' })
    assert.equal(result.code, INVALID_DOCX); assert.equal(result.bytes, undefined)
    const pdf = await executor.executeCommand('export_pdf')
    assert.equal(pdf, bad)
    executor.dispose()
  }
})


test('adjacent crossed closes repair only the proven open ranges, without changing any content', async () => {
  const broken = document.replace('<w:p>', '<w:p><w:hyperlink w:anchor="A">' + deletion(3)).replace('</w:p>', '</w:hyperlink></w:del></w:p>')
  const expected = broken.replace('</w:hyperlink></w:del>', '</w:del></w:hyperlink>')
  assert.equal(repairCrossedDeletionEnd(broken), expected)
  const checked = await guardDocxExport(await exported({ 'word/document.xml': broken }))
  assert.equal(checked.success, true)
  assert.equal(await (await JSZip.loadAsync(checked.bytes)).file('word/document.xml').async('string'), expected)
  assert.equal(repairCrossedDeletionEnd(expected), null)
  const validReverse = document.replace('<w:p>', '<w:p>' + deletion(3) + '<w:hyperlink w:anchor="A">').replace('</w:p>', '</w:hyperlink></w:del></w:p>')
  assert.equal(repairCrossedDeletionEnd(validReverse), null)
  for (const unsafe of [broken.replace('</w:hyperlink></w:del>', '</w:hyperlink>text</w:del>'), broken.replace('</w:del>', '</w:ins>'), broken.replace('w:anchor="A"', 'xmlns:w="urn:other" w:anchor="A"')]) assert.equal(repairCrossedDeletionEnd(unsafe), null)
})

test('XML encodings preserve legal legacy text and reject malformed encoded bytes', async () => {
  const legacy = Buffer.from('<?xml version="1.0" encoding="ISO-8859-1"?><a>caf\u00e9</a>', 'latin1')
  const good = await exported({ 'customXml/item.xml': legacy })
  assert.equal(await guardDocxExport(good), good)
  const bad = await exported({ 'word/settings.xml': Uint8Array.from([60, 97, 62, 255, 60, 47, 97, 62]) })
  assert.equal((await guardDocxExport(bad)).code, INVALID_DOCX)
})

test('a good large XML part and large embedded object are never refused', async () => {
  const good = await exported({ 'customXml/item.xml': '<a>' + 'ordinary text '.repeat(200000) + '</a>', 'word/embeddings/large.bin': new Uint8Array(32 * 1024 * 1024) })
  good.bytes = await (await JSZip.loadAsync(good.bytes)).generateAsync({ type: 'uint8array', compression: 'STORE' })
  assert.ok(good.bytes.length > 32 * 1024 * 1024)
  assert.equal(await guardDocxExport(good), good)
})


test('an entirely deleted PAGE field at the end of its link has a proven wrapper end', async () => {
  const following = '<w:r><w:delText> </w:delText></w:r>'
  const whole = brokenField.replace(deletion(2), '').replace(following, '').replace('</w:del><w:r><w:t>pages</w:t></w:r>', '')
  const expected = whole.replace('</w:hyperlink>', '</w:del></w:hyperlink>')
  assert.equal(repairDeletedFieldStart(whole), expected)
  const crossed = whole.replace('</w:hyperlink>', '</w:hyperlink></w:del>')
  assert.equal(repairDeletedFieldStart(crossed), null, 'an existing crossed close must not be duplicated')
  assert.equal(repairCrossedDeletionEnd(crossed), expected)
  assert.equal((await guardDocxExport(await exported({ 'word/document.xml': whole }))).success, true)
  assert.equal(repairDeletedFieldStart(whole.replace('w:delInstrText', 'w:instrText')), null)
})

test('relay byte representations repair without mutating the original ZIP', async () => {
  const original = (await exported({ 'word/document.xml': brokenField })).bytes
  for (const bytes of [Buffer.from(original), original.slice().buffer, Array.from(original)]) {
    const input = { success: true, bytes }, before = Buffer.from(bytes instanceof ArrayBuffer ? new Uint8Array(bytes) : bytes)
    const result = await guardDocxExport(input)
    assert.equal(result.success, true)
    assert.notEqual(result.bytes, bytes)
    assert.deepEqual(Buffer.from(bytes instanceof ArrayBuffer ? new Uint8Array(bytes) : bytes), before)
    await JSZip.loadAsync(result.bytes)
  }
})


test('relay baseline follows the opened document, survives author updates, and rolls back a failed load', async () => {
  const inherited = await exported({ 'word/styles.xml': '<bad>' }), clean = await exported()
  let receive, nextResult = { success: true }
  const executor = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: msg => {
    const result = nextResult
    queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result }))
  } })
  try {
    await executor.executeCommand('load_document', { bytes: inherited.bytes })
    await executor.executeCommand('load_document', { author: 'Reviewer' })
    nextResult = inherited
    assert.equal(await executor.executeCommand('export_document', { name: 'a.docx' }), inherited)
    nextResult = { success: false }
    await executor.executeCommand('load_document', { bytes: clean.bytes })
    nextResult = inherited
    assert.equal(await executor.executeCommand('export_document', { name: 'a.docx' }), inherited)
    nextResult = { success: true }
    await executor.executeCommand('load_document', { bytes: clean.bytes })
    nextResult = inherited
    assert.equal((await executor.executeCommand('export_document', { name: 'a.docx' })).code, INVALID_DOCX)
  } finally { executor.dispose() }
})

test('both exact repairs work beyond 1 MiB and respect an expired budget', async () => {
  const padding = '<w:p><w:r><w:t>' + 'contract '.repeat(140000) + '</w:t></w:r></w:p>'
  const large = brokenField.replace('<w:body>', '<w:body>' + padding)
  const crossed = document.replace('<w:p>', '<w:p><w:hyperlink w:anchor="A">' + deletion(3)).replace('</w:p>', '</w:hyperlink></w:del></w:p>').replace('<w:body>', '<w:body>' + padding)
  for (const [repair, xml] of [[repairDeletedFieldStart, large], [repairCrossedDeletionEnd, crossed]]) {
    assert.equal(repair(xml, Date.now() - 1), null)
    assert.ok(repair(xml))
    assert.equal((await guardDocxExport(await exported({ 'word/document.xml': xml }))).success, true)
  }
  assert.equal(repairCrossedDeletionEnd(document.replace('<w:body>', '<w:body><!--'.repeat(10000))), null)
})


for (const [action, keys] of [['build_comparison_document', ['baseBytes', 'revisedBytes']], ['build_merge_draft', ['baseBytes', 'otherBytes', 'mainBytes']]]) {
  test(action + ' captures every input baseline instead of reusing the previous document', async () => {
    const damaged = await exported({ 'word/settings.xml': '<bad>' }), clean = await exported()
    for (const inheritedKey of keys) {
      let receive, output = { success: true }
      const executor = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: msg => {
        queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result: output }))
      } })
      try {
        await executor.executeCommand('load_document', { bytes: clean.bytes })
        await executor.executeCommand(action, Object.fromEntries(keys.map(k => [k, k === inheritedKey ? damaged.bytes : clean.bytes])))
        output = damaged
        assert.equal(await executor.executeCommand('export_document', { name: 'draft.docx' }), damaged)
      } finally { executor.dispose() }
    }
  })
}

for (const name of ['Contract.修订稿', 'Contract', 'Contract.DOCX', 'Contract.docx.bak']) {
  test('relay checks actual DOCX bytes regardless of export name: ' + name, async () => {
    let receive, returned = await exported({ 'word/document.xml': '<broken>' })
    const executor = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: msg => {
      queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result: returned }))
    } })
    try {
      assert.equal((await executor.executeCommand('export_document', { name })).code, INVALID_DOCX)
      returned = await exported({ 'word/document.xml': brokenField })
      const repaired = await executor.executeCommand('export_document', { name })
      assert.equal(repaired.success, true)
      assert.equal(await (await JSZip.loadAsync(repaired.bytes)).file('word/document.xml').async('string'), repairDeletedFieldStart(brokenField))
    } finally { executor.dispose() }
  })
}

for (const [name, part] of [['a.xlsx', 'xl/workbook.xml'], ['a.pptx', 'ppt/presentation.xml']]) {
  test('relay leaves actual non-DOCX ZIP bytes identical: ' + name, async () => {
    const zip = new JSZip().file(part, '<part/>')
    const returned = { success: true, bytes: await zip.generateAsync({ type: 'uint8array' }) }
    let receive
    const executor = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: msg => {
      queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result: returned }))
    } })
    try { assert.equal(await executor.executeCommand('export_document', { name }), returned) }
    finally { executor.dispose() }
  })
}

// releaseFields rewrites parts before the check. What it rewrote is checked to the end, however long that takes; the
// rest keeps the time limit.
const heldField = code => `<w:p><w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText> ADDIN awdx ${Buffer.from(code).toString('base64')}</w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:t>1</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:p>`
const holding = code => document.replace('<w:body>', () => '<w:body>' + heldField(code))
const own = '<w:instrText> PAGE </w:instrText>'

test('a part whose fields were put back is checked past the time limit, the others are not', async () => {
  const words = async result => (await JSZip.loadAsync(result.bytes)).file('word/document.xml').async('string')
  const good = await guardDocxExport(await exported({ 'word/document.xml': holding(own) }), { budgetMs: -1, log() {} })
  assert.ok((await words(good)).includes(own))
  const bad = await guardDocxExport(await exported({ 'word/document.xml': holding('<w:instrText> PAGE <') }), { budgetMs: -1, log() {} })
  assert.equal(bad.code, INVALID_DOCX)
  assert.equal(bad.bytes, undefined)
  const other = await guardDocxExport(await exported({ 'word/document.xml': holding(own), 'word/comments.xml': '<bad>' }), { budgetMs: -1, log() {} })
  assert.equal(other.success, true)
})

test('without a baseline a part that putting back broke is refused, one that came broken is kept', async () => {
  const save = async xml => guardDocxExport(await exported({ 'word/document.xml': xml }), { baseline: null, budgetMs: -1, log() {} })
  assert.equal((await save(holding('<w:instrText> PAGE <'))).code, INVALID_DOCX)
  assert.equal((await save(holding(own).replace('</w:body>', '<x:odd/></w:body>'))).success, true)
  // Words in a field code: the opened file may have had them, and nobody can tell.
  const words = document.replace('<w:body>', '<w:body><w:p><w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:t>字</w:t></w:r><w:r><w:instrText> PAGE </w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:t>1</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:p>' + heldField(own))
  assert.equal((await save(words)).success, true)
})

test('a refusal for our own marks leaves a copy with every word and no mark; one for what the engine wrote does not', async () => {
  const text = async bytes => (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')
  const save = async (xml, more) => guardDocxExport(await exported({ 'word/document.xml': xml, ...more }), { log() {} })
  const fine = heldField(own).replace('>1<', '>7<'), odd = heldField('').replace(/awdx [^<]*/, 'awdx %%%')
  const { code, bytes, copy } = await save(document.replace('<w:body>', () => '<w:body>' + fine + odd))
  assert.deepEqual([code, bytes], [INVALID_DOCX, undefined])
  const xml = await text(copy)
  assert.ok(!/awd/.test(xml) && xml.includes('<w:t>7</w:t>') && xml.includes('<w:t>1</w:t>'), xml)
  assert.equal((await guardDocxExport({ success: true, bytes: copy }, { log() {} })).success, true, 'the copy is a file that can be saved')
  assert.equal((await save(document.replace('<w:body>', () => '<w:body>' + odd.replace('awdx', 'awdw')))).copy, undefined, 'its words were in the code')
  assert.equal((await save(document + '<bad>')).copy, undefined)
  assert.equal((await save(document.replace('<w:body>', () => '<w:body>' + odd), { 'word/styles.xml': '<bad>' })).copy, undefined)
})

// Words inside a field code are text nobody sees: a code read back must not make new ones, with or without a baseline.
const HIDDEN = '<w:t>被吞的字</w:t>'
test('without a baseline words that putting back moved into a field code are refused, those the file had are kept', async () => {
  const save = async xml => guardDocxExport(await exported({ 'word/document.xml': xml }), { baseline: null, budgetMs: -1, log() {} })
  const { code, bytes } = await save(holding(own + HIDDEN))
  assert.deepEqual([code, bytes], [INVALID_DOCX, undefined])
  // A field carried whole brings its own words along, which the opened file had there.
  const whole = holding('<w:instrText> SET x </w:instrText>' + HIDDEN + '</w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:t>1</w:t></w:r><w:r>').replace('awdx', 'awdw').replace('<w:t>1</w:t>', '')
  const kept = await save(whole)
  assert.equal(kept.success, true)
  assert.ok((await (await JSZip.loadAsync(kept.bytes)).file('word/document.xml').async('string')).includes(HIDDEN))
})

test('what putting back wrote is checked, whatever is wrong with the rest of the package', async () => {
  const bare = async (xml, types) => {
    const zip = await JSZip.loadAsync((await exported({ 'word/document.xml': xml })).bytes)
    if (types) zip.file('[Content_Types].xml', types); else zip.remove('[Content_Types].xml')
    return guardDocxExport({ success: true, bytes: await zip.generateAsync({ type: 'uint8array' }) }, { log() {} })
  }
  for (const types of [null, '<!DOCTYPE Types [<!ENTITY a "b">]><Types>&a;</Types>']) {
    const { code, bytes } = await bare(holding('<w:instrText> PAGE <'), types)
    assert.deepEqual([code, bytes], [INVALID_DOCX, undefined])
    assert.equal((await bare(holding(own), types)).success, true)
  }
})

test('the copy is not withheld for what the opened file had: words in a code, a field carried whole, a broken part', async () => {
  const button = '<w:p><w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText> MACROBUTTON NoMacro </w:instrText></w:r><w:r><w:t>[请输入甲方]</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:p>'
  const set = '<w:p><w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText> SET x 1 </w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:t>金额一</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:p>'
  const opened = document.replace('<w:body>', () => '<w:body>' + button + set), more = { 'word/styles.xml': '<bad>' }
  const baseline = await readDocxBaseline((await exported({ 'word/document.xml': opened, ...more })).bytes)
  const held = holdFieldText(opened, 'word/document.xml')
  assert.match(held, /ADDIN awdw /)
  const odd = heldField('').replace(/awdx [^<]*/, 'awdx %%%')
  const { code, copy } = await guardDocxExport(await exported({ 'word/document.xml': held.replace('<w:body>', () => '<w:body>' + odd), ...more }), { baseline, log() {} })
  assert.equal(code, INVALID_DOCX)
  const xml = await (await JSZip.loadAsync(copy)).file('word/document.xml').async('string')
  assert.ok(xml.includes(button) && xml.includes(set) && !/awd/.test(xml), xml)
})

// dev-board#3237: a picture that has no file in the document comes back from the engine as a frame with nothing in it.
const PICTURE = 'http://schemas.openxmlformats.org/drawingml/2006/picture'
const graphic = (inside, uri = PICTURE) => `<w:drawing><wp:inline xmlns:wp="urn:wp"><a:graphic xmlns:a="urn:a"><a:graphicData uri="${uri}">${inside}</a:graphicData></a:graphic></wp:inline></w:drawing>`
const EMPTY = graphic(''), WHOLE = graphic('<pic:pic xmlns:pic="urn:pic"/>')
const choice = (first, second) => `<mc:AlternateContent xmlns:mc="urn:mc"><mc:Choice Requires="wps">${first}</mc:Choice><mc:Fallback>${second}</mc:Fallback></mc:AlternateContent>`
const story = (root, drawing) => `<w:${root} xmlns:w="${W}"><w:p><w:r><w:t>甲方</w:t></w:r><w:r>${drawing}</w:r></w:p></w:${root}>`
const drawn = drawing => document.replace('</w:t></w:r>', '</w:t></w:r><w:r>' + drawing + '</w:r>')

test('an empty picture frame that the opened file had not is refused with a copy, wherever it stands and however it is written', async () => {
  const opened = await readDocxBaseline((await exported({ 'word/document.xml': drawn(WHOLE), 'word/header1.xml': story('hdr', WHOLE) })).bytes)
  const places = {
    'word/document.xml': drawn(EMPTY), 'word/header1.xml': story('hdr', EMPTY), 'word/footer2.xml': story('ftr', EMPTY),
    'word/footnotes.xml': story('footnotes', EMPTY), 'word/endnotes.xml': story('endnotes', EMPTY), 'word/comments.xml': story('comments', EMPTY),
  }
  const ways = [EMPTY, EMPTY.replace('></a:graphicData>', '/>'), EMPTY.replace('></a:graphicData>', '>\n </a:graphicData>'),
    EMPTY.replaceAll('a:graphicData', 'graphicData'), graphic('', 'http://schemas.openxmlformats.org/drawingml/2006/chart'),
    choice(EMPTY, '<w:pict/>'), choice(WHOLE, EMPTY), WHOLE + EMPTY]
  const cases = [...Object.entries(places), ...ways.map(way => ['word/document.xml', drawn(way)])]
  for (const [name, xml] of cases) for (const baseline of [opened, null, undefined]) for (const budgetMs of [1500, 0]) {
    const result = await guardDocxExport(await exported({ [name]: xml }), { baseline, budgetMs, log() {} }), label = name + ' ' + xml + ' ' + budgetMs
    assert.deepEqual([result.success, result.code, result.reason, result.bytes], [false, INVALID_DOCX, 'emptyPicture', undefined], label)
    assert.equal(await (await JSZip.loadAsync(result.copy)).file(name).async('string'), xml, 'the copy has what was written')
  }
})

test('whole pictures, one more and one less are saved, and so is an empty frame the opened file had', async () => {
  const file = async (...drawings) => exported({ 'word/document.xml': drawn(drawings.join('')), 'word/header1.xml': story('hdr', WHOLE) })
  const two = await readDocxBaseline((await file(WHOLE, WHOLE)).bytes), had = await file(WHOLE, EMPTY)
  for (const now of [await file(WHOLE, WHOLE), await file(WHOLE, WHOLE, WHOLE), await file(WHOLE), await file(choice(WHOLE, '<w:pict/>'))]) {
    assert.equal(await guardDocxExport(now, { baseline: two }), now)
  }
  // The time limit of the opening check must not turn what the file had into something new.
  for (const budgetMs of [1500, 0]) {
    const baseline = await readDocxBaseline(had.bytes, { budgetMs, log() {} })
    assert.equal(await guardDocxExport(had, { baseline, log() {} }), had)
  }
  assert.equal((await guardDocxExport(had, { baseline: two })).reason, 'emptyPicture')
})
