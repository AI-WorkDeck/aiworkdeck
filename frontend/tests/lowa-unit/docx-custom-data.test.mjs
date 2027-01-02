// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The data of bound content controls survives a save (dev-board#3222). The saved side of each case is written the way
// the engine writes it; tests/lowa-e2e/docx-custom-data.mjs runs the engine itself.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { addEntry, readZipEntryText } from '../../src/utils/docxAppProps.js'
import { boundControls, dataAt } from '../../src/utils/docxCustomData.js'
import { holdFields } from '../../src/utils/docxFieldText.js'
import { guardDocxExport, mergeBaselines, readDocxBaseline, refusedWithCopy } from '../../src/utils/docxSaveGuard.js'

const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:w14="http://schemas.microsoft.com/office/word/2010/wordml"'
const RELS = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships', PACKAGE = 'http://schemas.openxmlformats.org/package/2006'
const COVER = '{55AF091B-3C7A-41E3-B477-F2FDAA23CFDA}', CORE = '{6C3C8BC8-F283-45AE-878A-BAB7291924A1}', APP = '{6668398D-A668-4E3E-A5EB-62B293D839F1}'
const cover = values => `<?xml version="1.0"?>\n<CoverPageProperties xmlns="urn:cover">${Object.entries(values).map(([name, value]) => `<${name}>${value}</${name}>`).join('')}</CoverPageProperties>`
const bound = (path, store = COVER, names = "xmlns:ns0='urn:cover'") => `<w:dataBinding w:prefixMappings="${names}" w:xpath="${path}" w:storeItemID="${store}"/>`
const at = name => bound(`/ns0:CoverPageProperties[1]/ns0:${name}[1]`)
const title = bound('/ns1:coreProperties[1]/ns0:title[1]', CORE, "xmlns:ns0='http://purl.org/dc/elements/1.1/' xmlns:ns1='urn:core'")
const subject = title.replace('title', 'subject')
const company = bound('/ns0:Properties[1]/ns0:Company[1]', APP, "xmlns:ns0='urn:app'")
const words = text => `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`
const control = (binding, text, kind = '<w:text/>') => `<w:p><w:sdt><w:sdtPr>${binding}${kind}</w:sdtPr><w:sdtContent>${text[0] === '<' ? text : words(text)}</w:sdtContent></w:sdt></w:p>`
const day = (full, as = 'dateTime') => `<w:date w:fullDate="${full}"><w:dateFormat w:val="M/d/yyyy"/><w:storeMappedDataAs w:val="${as}"/></w:date>`

// `items`: number to [id, data]. An export of the engine has everything but the relationships of the items.
async function docx(body, items, { linked = true, header, props = {}, typed = true } = {}) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', `<Types xmlns="${PACKAGE}/content-types"><Default Extension="xml" ContentType="application/xml"/>${typed ? Object.keys(items).map(n => `<Override PartName="/customXml/itemProps${n}.xml" ContentType="application/vnd.openxmlformats-officedocument.customXmlProperties+xml"/>`).join('') : ''}</Types>`)
  zip.file('word/document.xml', `<w:document ${W}><w:body>${body}<w:sectPr/></w:body></w:document>`)
  if (header) zip.file('word/header1.xml', `<w:hdr ${W}>${header}</w:hdr>`)
  zip.file('docProps/core.xml', `<cp:coreProperties xmlns:cp="urn:core" xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>${props.title ?? 'Lease'}</dc:title></cp:coreProperties>`)
  zip.file('docProps/app.xml', `<Properties xmlns="urn:app"><Company>${props.company ?? 'Old Ltd'}</Company></Properties>`)
  for (const [n, [id, data]] of Object.entries(items)) {
    zip.file(`customXml/item${n}.xml`, data)
    zip.file(`customXml/itemProps${n}.xml`, `<ds:datastoreItem ds:itemID="${id}" xmlns:ds="http://schemas.openxmlformats.org/officeDocument/2006/customXml"/>`)
    if (linked) zip.file(`customXml/_rels/item${n}.xml.rels`, `<Relationships xmlns="${PACKAGE}/relationships"><Relationship Id="rId1" Type="${RELS}/customXmlProps" Target="itemProps${n}.xml"/></Relationships>`)
  }
  return zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
}
const engine = (body, items, more) => docx(body, items, { linked: false, ...more })
async function save(opened, exported) {
  assert.ok(await readDocxBaseline(opened), 'the opened file could not be read')
  const result = await guardDocxExport({ success: true, bytes: exported }, { baseline: await readDocxBaseline(opened), log(text) { throw new Error(text) } })
  assert.equal(result.success, true, result.message)
  const zip = await JSZip.loadAsync(result.bytes, { checkCRC32: true })
  for (const name of Object.keys(zip.files).map(name => /^customXml\/(item\d+\.xml)$/.exec(name)?.[1]).filter(Boolean)) {
    const rels = await zip.file(`customXml/_rels/${name}.rels`)?.async('string')
    assert.ok(rels?.includes(`Type="${RELS}/customXmlProps" Target="${name.replace('item', 'itemProps')}"`), `${name}: ${rels}`)
    assert.ok((await zip.file('[Content_Types].xml').async('string')).includes(`PartName="/customXml/${name.replace('item', 'itemProps')}"`))
  }
  return { bytes: result.bytes, text: name => zip.file(name).async('string') }
}

test('the relationship and the data come back; saving again changes nothing more', async () => {
  const data = cover({ PublishDate: '2017-11-22T00:00:00', CompanyPhone: '' })
  const opened = await docx(control(at('PublishDate'), '11/22/2017', day('2017-11-22T00:00:00Z')) + control(at('CompanyPhone'), '[Phone]', '<w:showingPlcHdr/><w:text/>'), { 1: [COVER, data] })
  const body = control(at('PublishDate'), '11/22/2017', day('2017-11-22T00:00:00')) + control(at('CompanyPhone'), '[Phone]', '<w:showingPlcHdr/><w:text/>')
  const exported = await engine(body, { 1: [COVER, cover({ PublishDate: '11/22/2017', CompanyPhone: '[Phone]' })] }, { typed: false })
  const once = await save(opened, exported)
  assert.equal(await once.text('customXml/item1.xml'), data)
  const twice = await save(once.bytes, exported)
  assert.equal(await twice.text('customXml/item1.xml'), data)
})

test('the parts go with the numbers of the export', async () => {
  const other = ['{00000000-0000-0000-0000-0000000000AA}', '<other xmlns="urn:other"/>'], data = cover({ CompanyPhone: '1' })
  const opened = await docx(control(at('CompanyPhone'), '1'), { 1: other, 2: [COVER, data] })
  const saved = await save(opened, await engine(control(at('CompanyPhone'), '2'), { 1: [COVER, data], 2: other }))
  assert.equal(await saved.text('customXml/item1.xml'), cover({ CompanyPhone: '2' }))
  assert.equal(await saved.text('customXml/item2.xml'), other[1])
})

test('words typed into a control win over the data of the opened file', async () => {
  const data = cover({ PublishDate: '2017-11-22T00:00:00', CompanyAddress: '', CompanyPhone: '1', Abstract: 'A' })
  const opened = await docx(control(at('PublishDate'), '11/22/2017', day('2017-11-22T00:00:00Z')) + control(at('CompanyAddress'), '[Address]') + control(at('Abstract'), 'A') + control(title, 'Lease') + control(company, 'Old Ltd'), { 1: [COVER, data] }, { header: control(at('CompanyPhone'), '1') + control(subject, '[Subject]') })
  const saved = await save(opened, await engine(control(at('PublishDate'), 'to be agreed', day('2017-11-22T00:00:00Z')) + control(at('CompanyAddress'), '1 Main St &amp; Co') + control(at('Abstract'), 'A') + control(title, 'Sale') + control(company, 'New Ltd'), { 1: [COVER, data] }, { header: control(at('CompanyPhone'), '2') + control(subject, 'Office') }))
  assert.equal(await saved.text('customXml/item1.xml'), cover({ PublishDate: 'to be agreed', CompanyAddress: '1 Main St &amp; Co', CompanyPhone: '2', Abstract: 'A' }))
  const core = await saved.text('docProps/core.xml')
  assert.match(core, /<dc:title>Sale<\/dc:title>/)
  assert.match(core, /<ns0:subject xmlns:ns0="http:\/\/purl.org\/dc\/elements\/1.1\/">Office</)
  assert.match(await saved.text('docProps/app.xml'), /<Company>New Ltd</)
})

test('a control Word shows from its data is no change, and a tracked change counts as it reads', async () => {
  const data = cover({ Abstract: 'From the data', CompanyFax: 'old' })
  const opened = await docx(control(at('Abstract'), 'Stale words') + control(at('CompanyFax'), 'old'), { 1: [COVER, data] })
  const tracked = '<w:ins w:id="1" w:author="A"><w:r><w:t>new</w:t></w:r></w:ins><w:del w:id="2" w:author="A"><w:r><w:delText>old</w:delText></w:r></w:del>'
  const saved = await save(opened, await engine(control(at('Abstract'), 'From the data') + control(at('CompanyFax'), tracked), { 1: [COVER, data] }))
  assert.equal(await saved.text('customXml/item1.xml'), cover({ Abstract: 'From the data', CompanyFax: 'new' }))
})

test('words the engine showed from the data go back to what the control held', async () => {
  const data = cover({ Abstract: 'From the data', PublishDate: 'Week #' }), kind = day('2017-11-22T00:00:00Z')
  const opened = await docx(control(at('Abstract'), 'Stale &amp; old') + control(at('PublishDate'), 'Week 7', kind), { 1: [COVER, data] })
  const shown = '<w:r><w:rPr><w:b/></w:rPr><w:t>From the </w:t></w:r><w:r><w:t>data</w:t></w:r>'
  const saved = await save(opened, await engine(control(at('Abstract'), shown) + control(at('PublishDate'), 'Week #', kind) + control(at('Abstract'), '<w:ins w:id="1" w:author="A"><w:r><w:t>From the data</w:t></w:r></w:ins>'), { 1: [COVER, data] }))
  assert.equal(await saved.text('customXml/item1.xml'), data)
  const xml = await saved.text('word/document.xml')
  assert.deepEqual(boundControls(xml).map(control => control.text), ['Stale & old', 'Week 7', 'From the data'])
  assert.match(xml, /<w:rPr><w:b\/><\/w:rPr><w:t xml:space="preserve">Stale &amp; old<\/w:t><\/w:r><w:r><w:t\/>/)
  assert.match(xml, /<w:ins /)
})

test('a control the engine wrote as two comes out as one, which Word opens', async () => {
  const data = cover({ Abstract: 'A', CompanyFax: 'F' }), inner = `<w:sdt><w:sdtPr>${at('Abstract')}</w:sdtPr><w:sdtContent>${words('A')}</w:sdtContent></w:sdt>`
  const plain = control(at('Abstract'), 'A'), apart = `<w:sdt><w:sdtPr>${at('CompanyFax')}</w:sdtPr><w:sdtContent>${words('F')}</w:sdtContent></w:sdt>`
  const other = control(at('Abstract'), apart, '<w:richText/>')
  const saved = await save(await docx(plain + other, { 1: [COVER, data] }), await engine(control(at('Abstract'), '<w:r><w:rPr/></w:r>' + inner) + other, { 1: [COVER, data] }))
  const xml = await saved.text('word/document.xml')
  assert.ok(xml.includes(control(at('Abstract'), '<w:r><w:rPr/></w:r>' + words('A'))), xml)
  assert.ok(xml.includes(apart), 'a control of other data stays')
  assert.equal(await saved.text('customXml/item1.xml'), data)
})

test('a binding without a store is to the data that says its words, and says so from then on', async () => {
  const OTHER = '{00000000-0000-0000-0000-0000000000AA}', one = cover({ Abstract: 'One' }), two = cover({ Abstract: 'Two' })
  const loose = at('Abstract').replace(/ w:storeItemID="[^"]*"/, ''), body = text => control(loose, text) + control(at('Abstract').replace(COVER, ''), text)
  const items = { 1: [COVER, cover({ Abstract: 'x' })], 2: [OTHER, cover({ Abstract: 'x' })] }
  const cases = [ // what the control held, what the export has; then: words, store of the binding, data of OTHER and of COVER
    ['Two', 'One', 'Two', COVER, one, two],
    ['One', 'One', 'One', OTHER, one, two],
    ['Two', 'Typed', 'Typed', COVER, one, cover({ Abstract: 'Typed' })],
    // Nothing tells which one Word takes: it stays open.
    ['Stale', 'One', 'Stale', '', one, two],
  ]
  for (const [held, exported, words, store, first, second] of cases) {
    const saved = await save(await docx(body(held), { 1: [OTHER, one], 2: [COVER, two] }), await engine(body(exported), items))
    assert.equal(await saved.text('customXml/item2.xml'), first, held + ' ' + exported)
    assert.equal(await saved.text('customXml/item1.xml'), second, held + ' ' + exported)
    assert.deepEqual(boundControls(await saved.text('word/document.xml')).map(control => [control.text, control.store]), [[words, store], [words, store]])
  }
})

test('a day picked here is stored the way Word stores it', async () => {
  const item = as => [control(at('PublishDate'), '11/22/2017', day('2017-11-22T00:00:00Z', as)), control(at('PublishDate'), '1/9/2027', day('2027-01-09T00:00:00Z', as))]
  for (const [as, expected] of [['dateTime', '2027-01-09T00:00:00'], ['date', '2027-01-09'], ['text', '1/9/2027']]) {
    const [before, after] = item(as)
    const saved = await save(await docx(before, { 1: [COVER, cover({ PublishDate: '2017-11-22T00:00:00' })] }), await engine(after, { 1: [COVER, cover({ PublishDate: '1/9/2027' })] }))
    assert.equal(await saved.text('customXml/item1.xml'), cover({ PublishDate: expected }), as)
  }
})

test('a choice is stored by its value, a box by its state', async () => {
  const list = '<w:dropDownList><w:listItem w:displayText="First" w:value="1"/><w:listItem w:displayText="Second" w:value="2"/></w:dropDownList>'
  const box = on => `<w14:checkbox><w14:checked w14:val="${on}"/></w14:checkbox>`
  const data = cover({ Kind: '1', Paid: 'false' })
  const saved = await save(await docx(control(at('Kind'), 'First', list) + control(at('Paid'), '☐', box(0)), { 1: [COVER, data] }), await engine(control(at('Kind'), 'Second', list) + control(at('Paid'), '☒', box(1)), { 1: [COVER, data] }))
  assert.equal(await saved.text('customXml/item1.xml'), cover({ Kind: '2', Paid: 'true' }))
})

test('controls whose words no data could show keep them without the data', async () => {
  const data = cover({ Abstract: 'A' }), two = (a, b) => control(at('Abstract'), a) + control(at('Abstract'), b)
  const saved = await save(await docx(two('A', 'A'), { 1: [COVER, data] }), await engine(two('B', 'C'), { 1: [COVER, data] }))
  const xml = await saved.text('word/document.xml')
  assert.doesNotMatch(xml, /dataBinding/)
  assert.deepEqual([...xml.matchAll(/<w:t [^>]*>([^<]*)/g)].map(m => m[1]), ['B', 'C'])
  assert.equal(await saved.text('customXml/item1.xml'), data)
})

test('an export that lost the data is refused, with a copy', async () => {
  const opened = await docx(control(at('Abstract'), 'A'), { 1: [COVER, cover({ Abstract: 'A' })] })
  const result = await guardDocxExport({ success: true, bytes: await engine(control(at('Abstract'), 'A'), {}) }, { baseline: await readDocxBaseline(opened), log() {} })
  assert.equal(result.success, false)
  assert.equal(result.code, 'DOCX_INVALID_XML')
  assert.ok(result.copy)
})

test('files without such data are left alone, byte for byte', async () => {
  for (const [opened, exported] of [
    [await docx(words('A'), {}), await engine(words('B'), {})],
    [await docx(control(title, 'Lease'), {}), await engine(control(title, 'Lease'), {})],
  ]) assert.deepEqual((await save(opened, exported)).bytes, exported)
})

test('without a baseline the relationships still come back; one of another file does not count', async () => {
  const items = text => ({ 1: [COVER, cover({ Abstract: text })] }), body = text => control(at('Abstract'), text)
  const [one, two] = [await readDocxBaseline(await docx(body('A'), items('A'))), await readDocxBaseline(await docx(body('B'), items('B')))]
  for (const baseline of [undefined, mergeBaselines([one, two])]) {
    const result = await guardDocxExport({ success: true, bytes: await engine(body('C'), items('A')) }, { baseline, log() {} })
    const zip = await JSZip.loadAsync(result.bytes)
    assert.ok(zip.file('customXml/_rels/item1.xml.rels'))
    assert.equal(await zip.file('customXml/item1.xml').async('string'), cover({ Abstract: 'C' }))
  }
})

test('the copy of a refused save has its data too', async () => {
  const opened = await docx(control(at('Abstract'), 'A'), { 1: [COVER, cover({ Abstract: 'A' })] })
  const { copy } = await refusedWithCopy({ bytes: await engine(control(at('Abstract'), 'B'), { 1: [COVER, cover({ Abstract: 'A' })] }) }, { baseline: await readDocxBaseline(opened) })
  const zip = await JSZip.loadAsync(copy)
  assert.ok(zip.file('customXml/_rels/item1.xml.rels'))
  assert.equal(await zip.file('customXml/item1.xml').async('string'), cover({ Abstract: 'B' }))
})

test('paths: positions, attributes, conditions, and what is no plain path', () => {
  const xml = '<?xml version="1.0"?><f:a xmlns:f="urn:f"><f:b ref="x" text="1 &amp; 2"/><f:b ref="y" text="3"/><f:c><![CDATA[<4>]]></f:c><f:d/><f:e><f:g/></f:e></f:a>'
  const names = 'xmlns:q="urn:f"'
  const read = path => dataAt(xml, path, names)?.value
  assert.equal(read('/q:a[1]/q:b[2]/@text'), '3')
  assert.equal(read("/*[name()='f:a']/*[name()='f:b' and @ref='x']/@text"), '1 & 2')
  assert.equal(read("/*[local-name()='a' and namespace-uri()='urn:f'][1]/*[local-name()='b'][2]/@text"), '3')
  assert.equal(read('/q:a/q:c/text()'), '<4>')
  assert.equal(dataAt(xml, '/q:a/q:x', names), null)
  for (const path of ['//q:b', '/q:a/q:e', '/q:a/q:b[last()]/@text', '/z:a', 'q:a', '']) assert.equal(dataAt(xml, path, names), undefined, path)
  assert.match(dataAt(xml, '/q:a/q:d', names).put('a<b'), /<f:d>a&lt;b<\/f:d>/)
  assert.match(dataAt(xml, "/q:a/q:b[@ref='y']/@text", names).put('"$&'), /ref="y" text="&quot;\$&amp;"/)
})

test('the words of a control: its own, without what is deleted or only a fallback', () => {
  const [one] = boundControls(control(at('Abstract'), `${words('a')}<w:r><w:tab/><w:t>b</w:t><w:br/><w:t>c</w:t></w:r><mc:AlternateContent><mc:Choice>${words('d')}</mc:Choice><mc:Fallback>${words('d')}</mc:Fallback></mc:AlternateContent>`))
  assert.equal(one.text, 'a\tb\ncd')
})

test('a part is added behind the others, which stay where they are', async () => {
  const bytes = await docx(words('A'), {}), out = await addEntry(bytes, 'customXml/é.xml', '<a>字</a>')
  assert.equal(await readZipEntryText(out, 'customXml/é.xml'), '<a>字</a>')
  assert.equal(await (await JSZip.loadAsync(out, { checkCRC32: true })).file('customXml/é.xml').async('string'), '<a>字</a>')
  assert.deepEqual(out.subarray(0, 200), bytes.subarray(0, 200))
  assert.equal(await addEntry(bytes, 'word/document.xml', 'x'), bytes)
})

test('a date control nobody touched keeps its day, and none is written that is no date', async () => {
  const days = async (opened, exported, was, now, words = 'x') => {
    const item = value => ({ 1: [COVER, cover({ PublishDate: value })] })
    const saved = await save(await docx(control(at('PublishDate'), words, opened), item(was)), await engine(control(at('PublishDate'), words, exported), item(now)))
    return /<w:date[^>]*>/.exec(await saved.text('word/document.xml'))[0]
  }
  const none = '<w:date><w:storeMappedDataAs w:val="dateTime"/></w:date>'
  // Word does not open a file with such a day.
  assert.equal(await days(none, day('   2012./2013.T00:00:00Z'), '   2012./2013.', '   2012./2013.'), '<w:date>')
  assert.equal(await days(day('   2012./2013.T00:00:00Z'), day('   2012./2013.T00:00:00Z'), '   2012./2013.', '   2012./2013.'), '<w:date>')
  assert.equal(await days(day('2022-04-26T00:00:00Z'), day('2012-04-26T00:00:00'), '2022-04-26T00:00:00', '4/26/2022', '4/26/2022'), '<w:date w:fullDate="2022-04-26T00:00:00Z">')
})

test('a year in the data that the engine takes for a count of days is no change', async () => {
  const data = cover({ PublishDate: '2011' }), date = full => `<w:date${full}><w:dateFormat w:val="yyyy"/></w:date>`
  const opened = await docx(control(at('PublishDate'), '2011', date(' w:fullDate="2011-01-01T00:00:00Z"')), { 1: [COVER, data] })
  const shown = await save(opened, await engine(control(at('PublishDate'), '1905', date(' w:fullDate="2011"')), { 1: [COVER, cover({ PublishDate: '1905' })] }))
  assert.equal(await shown.text('customXml/item1.xml'), data)
  assert.match(await shown.text('word/document.xml'), /w:fullDate="2011-01-01T00:00:00Z"[\s\S]*>2011</)
  const typed = await save(opened, await engine(control(at('PublishDate'), '2012', date(' w:fullDate="2011"')), { 1: [COVER, cover({ PublishDate: '2012' })] }))
  assert.equal(await typed.text('customXml/item1.xml'), cover({ PublishDate: '2012' }))
})

test('the engine does not find the data of a control with tracked changes in it, Word does', async () => {
  const change = '<w:ins w:id="1" w:author="A"><w:r><w:t>New</w:t></w:r></w:ins><w:del w:id="2" w:author="A"><w:r><w:delText>Old</w:delText></w:r></w:del>'
  const items = { 1: [COVER, cover({ Company: 'New', Address: 'A' })] }, other = control(at('Address'), 'A')
  for (const binding of [at('Company'), at('Company').replace(/ w:storeItemID="[^"]*"/, '')]) {
    const opened = await docx(control(binding, change) + other, items, { header: control(binding, change) })
    const held = await JSZip.loadAsync(await holdFields(opened)), body = await held.file('word/document.xml').async('string'), header = await held.file('word/header1.xml').async('string')
    assert.deepEqual([body, header].map(xml => xml.match(/w:xpath="\/awd_held\/ns0:/g).length), [1, 1])
    assert.ok(body.includes(other))
    const exported = await engine(body.slice(body.indexOf('<w:body>') + 8, body.indexOf('<w:sectPr/>')), items, { header: control(binding.replace('w:xpath="', '$&/awd_held'), change) })
    const saved = await save(opened, exported), xml = await saved.text('word/document.xml')
    assert.ok(xml.includes(change) && xml.includes(`w:storeItemID="${COVER}"`) && !/awd_held/.test(xml + await saved.text('word/header1.xml')), xml)
    assert.equal(await saved.text('customXml/item1.xml'), items[1][1])
    const { copy } = await refusedWithCopy({ bytes: exported }, { baseline: await readDocxBaseline(opened) })
    assert.ok(!/awd_held/.test(await (await JSZip.loadAsync(copy)).file('word/document.xml').async('string')))
  }
  const plain = await docx(other, items)
  assert.equal(await holdFields(plain), plain)
})

test('a binding without prefixes stays one: with empty prefixes Word does not find the data', async () => {
  const items = { 1: [COVER, '<list><name>Word</name></list>'] }, bare = (text, prefixes = '') => control(`<w:dataBinding${prefixes} w:xpath="/list/name" w:storeItemID="${COVER}"/>`, text)
  for (const [typed, expected] of [['Word', 'Word'], ['New', 'New']]) {
    const saved = await save(await docx(bare('Word'), items), await engine(bare(typed, ' w:prefixMappings=""'), { 1: [COVER, items[1][1].replace('Word', typed)] }))
    assert.ok((await saved.text('word/document.xml')).includes(bare(typed)))
    assert.equal(await saved.text('customXml/item1.xml'), items[1][1].replace('Word', expected))
  }
})

test('a day typed in the format of its control is stored as a date, other words as they are', async () => {
  const date = (text, format) => control(at('PublishDate'), text, `<w:date w:fullDate="2027-01-01T00:00:00Z"><w:dateFormat w:val="${format}"/><w:storeMappedDataAs w:val="dateTime"/></w:date>`)
  for (const [format, typed, expected] of [
    ['yyyy年M月d日', '2027年3月15日', '2027-03-15T00:00:00'], ["yyyy'年'MM'月'dd'日'", '2027年03月05日', '2027-03-05T00:00:00'], ['M/d/yyyy', '3/5/2027', '2027-03-05T00:00:00'],
    ['yyyy年M月d日', '2027年  月  日', '2027年  月  日'], ['yyyy年M月d日', '2027年2月30日', '2027年2月30日'], ['yyyy年M月d日', '2027年03月05日', '2027年03月05日'],
    ['yyyy年M月d日', '2027-3-5', '2027-3-5'], ['d MMMM yyyy', '5 MMMM 2027', '5 MMMM 2027'], ['d MMM yyyy', '5 M3 2027', '5 M3 2027'], ['yyyy.MM.dd', '2027x03x05', '2027x03x05'],
  ]) {
    const saved = await save(await docx(date('first', format), { 1: [COVER, cover({ PublishDate: '2027-01-01T00:00:00' })] }), await engine(date(typed, format), { 1: [COVER, cover({ PublishDate: typed })] }))
    assert.equal(await saved.text('customXml/item1.xml'), cover({ PublishDate: expected }), format)
    assert.ok((await saved.text('word/document.xml')).includes(expected === typed ? '<w:date>' : `w:fullDate="${expected}Z"`), format)
  }
})

// A save that has to be refused, with a copy in which the words typed here stand.
async function refusal(opened, exported, words) {
  const result = await guardDocxExport({ success: true, bytes: exported }, { baseline: await readDocxBaseline(opened), log() {} })
  assert.equal(result.success, false)
  assert.equal(result.code, 'DOCX_INVALID_XML')
  const zip = await JSZip.loadAsync(result.copy, { checkCRC32: true })
  const found = boundControls(await zip.file('word/document.xml').async('string'))
  assert.ok((await zip.file('word/document.xml').async('string')).includes(words))
  return { bound: found, text: name => zip.file(name).async('string') }
}
const noStore = binding => binding.replace(/ w:storeItemID="[^"]*"/, '')
const OTHER = '{00000000-0000-0000-0000-0000000000AA}'

test('one path, other namespaces: each control writes to its own element', async () => {
  const data = (a, b) => `<root xmlns="urn:root"><a:item xmlns:a="urn:a">${a}</a:item><b:item xmlns:b="urn:b">${b}</b:item></root>`
  const to = (uri, prefix = 'ns1') => bound(`/ns0:root[1]/${prefix}:item[1]`, COVER, `xmlns:ns0='urn:root' xmlns:${prefix}='${uri}'`)
  const body = (a, b, c = a) => control(to('urn:a'), a) + control(to('urn:b'), b) + control(to('urn:a', 'x'), c)
  const opened = await docx(body('Alpha', 'Beta'), { 1: [COVER, data('Alpha', 'Beta')] })
  const saved = await save(opened, await engine(body('Alpha', 'New'), { 1: [COVER, data('New', 'Beta')] }))
  assert.equal(await saved.text('customXml/item1.xml'), data('Alpha', 'New'))
  // The same element under another prefix: no data says both words.
  const two = await save(opened, await engine(body('One', 'Beta', 'Two'), { 1: [COVER, data('Two', 'Beta')] }))
  assert.equal(await two.text('customXml/item1.xml'), data('Alpha', 'Beta'))
  assert.deepEqual(boundControls(await two.text('word/document.xml')).map(({ text }) => text), ['Beta'])
})

test('bindings without a store: each finds the data of its own namespace', async () => {
  const data = (uri, name) => `<doc xmlns="${uri}"><name>${name}</name></doc>`
  const to = uri => noStore(bound('/ns0:doc[1]/ns0:name[1]', COVER, `xmlns:ns0='${uri}'`)), body = seller => control(to('urn:buyer'), 'BuyerCo') + control(to('urn:seller'), seller)
  const items = { 1: [COVER, data('urn:buyer', 'BuyerCo')], 2: [OTHER, data('urn:seller', 'SellerCo')] }
  const saved = await save(await docx(body('SellerCo'), items), await engine(body('SellerNew'), items))
  assert.equal(await saved.text('customXml/item1.xml'), items[1][1])
  assert.equal(await saved.text('customXml/item2.xml'), data('urn:seller', 'SellerNew'))
  assert.deepEqual(boundControls(await saved.text('word/document.xml')).map(({ store }) => store), [COVER, OTHER])
})

test('typed where nothing tells which data is meant: refused, and the copy keeps the words', async () => {
  const loose = noStore(at('Abstract')), one = cover({ Abstract: 'One' }), two = cover({ Abstract: 'Two' }), same = { 1: [COVER, one], 2: [OTHER, one] }
  for (const [held, items] of [['Stale', { 1: [COVER, one], 2: [OTHER, two] }], ['One', same]]) {
    const opened = await docx(control(loose, held), items)
    const { bound, text } = await refusal(opened, await engine(control(loose, 'Typed'), items), 'Typed')
    assert.deepEqual(bound, [], 'Word would show the data in place of the words')
    for (const n of [1, 2]) assert.equal(await text(`customXml/item${n}.xml`), items[n][1])
    await save(opened, await engine(control(loose, held), items)) // untouched, it is saved
  }
})

const ymd = (text, full = '2027-01-01T00:00:00Z') => control(at('PublishDate'), text, `<w:date${full && ` w:fullDate="${full}"`}><w:dateFormat w:val="yyyy年M月d日"/><w:storeMappedDataAs w:val="dateTime"/></w:date>`)
const dated = value => ({ 1: [COVER, cover({ PublishDate: value })] })
const dateTag = async saved => /<w:date\b[^>]*>/.exec(await saved.text('word/document.xml'))[0]

test('a day the calendar does not have is never written as one', async () => {
  const opened = await docx(ymd('2027年1月1日'), dated('2027-01-01T00:00:00'))
  for (const typed of ['2027-02-30', '2027-99-99', '2027-02-29T00:00:00', '2027-01-01T:::', '0000-01-01']) {
    const saved = await save(opened, await engine(ymd(typed), dated(typed)))
    assert.equal(await saved.text('customXml/item1.xml'), cover({ PublishDate: typed }))
    assert.equal(await dateTag(saved), '<w:date>', typed)
  }
  // Nor is one the opened file or the export has.
  for (const bad of ['2027-02-30T00:00:00Z', '2027-01-01T25:00:00Z']) assert.equal(await dateTag(await save(await docx(ymd('x', bad), dated('x')), await engine(ymd('x', bad), dated('x')))), '<w:date>', bad)
  assert.equal(await dateTag(await save(opened, await engine(ymd('2028-02-29'), dated('2028-02-29')))), '<w:date w:fullDate="2028-02-29T00:00:00Z">')
})

test('words that are no day leave no day behind, and stay when the file is saved again', async () => {
  for (const typed of ['待定', '2027年1月', '2027年3月', '2027-3-5', '']) {
    const saved = await save(await docx(ymd('2027年1月1日'), dated('2027-01-01T00:00:00')), await engine(ymd(typed), dated(typed)))
    assert.equal(await saved.text('customXml/item1.xml'), cover({ PublishDate: typed }))
    assert.equal(await dateTag(saved), '<w:date>', typed)
    // The engine shows day zero for data that is no date.
    const again = await save(saved.bytes, await engine(ymd('1899年12月30日', '1899-12-30T00:00:00Z'), dated('1899年12月30日')))
    assert.equal(await again.text('customXml/item1.xml'), cover({ PublishDate: typed }))
    assert.equal(boundControls(await again.text('word/document.xml'))[0].text, typed)
    assert.equal(await dateTag(again), '<w:date>')
  }
  // Without the data too: the control then shows its own words.
  const gone = date => ymd(date).replace('PublishDate', 'Missing')
  assert.equal(await dateTag(await save(await docx(gone('2027年1月1日'), dated('x')), await engine(gone('待定'), dated('x')))), '<w:date>')
})

test('controls of the same data go along, and the old words can be typed again', async () => {
  const two = (a, b) => control(at('Abstract'), a) + control(at('Abstract'), b), items = text => ({ 1: [COVER, cover({ Abstract: text })] })
  const first = await save(await docx(two('A', 'A'), items('A')), await engine(two('B', 'A'), items('B')))
  assert.equal(await first.text('customXml/item1.xml'), cover({ Abstract: 'B' }))
  assert.deepEqual(boundControls(await first.text('word/document.xml')).map(({ text }) => text), ['B', 'B'])
  for (const typed of [['A', 'B'], ['A', 'A'], ['B', 'A']]) {
    const second = await save(first.bytes, await engine(two(...typed), items('A')))
    assert.equal(await second.text('customXml/item1.xml'), cover({ Abstract: 'A' }), typed.join())
  }
  // Two dates: the day goes along with the words.
  const dates = await save(await docx(ymd('2027年1月1日') + ymd('2027年1月1日'), dated('2027-01-01T00:00:00')), await engine(ymd('2027年3月5日') + ymd('2027年1月1日'), dated('x')))
  assert.deepEqual(boundControls(await dates.text('word/document.xml')).map(({ text, date }) => [text, date]), Array(2).fill(['2027年3月5日', '2027-03-05T00:00:00Z']))
})

test('words a file held beside its data can be typed: they are a change like any other', async () => {
  const items = { 1: [COVER, cover({ Abstract: 'B' })] }, two = (a, b) => control(at('Abstract'), a) + control(at('Abstract'), b)
  const saved = await save(await docx(two('B', 'A'), items), await engine(two('A', 'A'), items))
  assert.equal(await saved.text('customXml/item1.xml'), cover({ Abstract: 'A' }))
  const single = await save(await docx(control(at('Abstract'), 'A'), items), await engine(control(at('Abstract'), 'A'), items))
  assert.equal(await single.text('customXml/item1.xml'), cover({ Abstract: 'A' }))
})

test('comments and CDATA: no words of a control, no control, no id, no end of a part', async () => {
  assert.deepEqual(boundControls(control(at('Abstract'), '<w:r><w:t>Hello<!-- secret -->World<![CDATA[ & 1]]></w:t></w:r>')).map(({ text }) => text), ['HelloWorld & 1'])
  assert.deepEqual(boundControls(`<w:body><!-- ${control(at('Abstract'), 'x')} --><![CDATA[${control(at('Abstract'), 'x')}]]></w:body>`), [])
  const data = cover({ Abstract: 'A' }), change = async (bytes, parts) => {
    const zip = await JSZip.loadAsync(bytes)
    for (const [name, edit] of Object.entries(parts)) zip.file(name, edit(await zip.file(name)?.async('string')))
    return zip.generateAsync({ type: 'uint8array' })
  }
  const opened = await docx(control(at('Abstract'), 'A') + control(subject, '[Subject]'), { 1: [COVER, data] })
  const exported = await engine(control(at('Abstract'), 'B') + control(subject, 'Office'), { 1: [COVER, data] }, { typed: false })
  const remark = { 'customXml/itemProps1.xml': xml => `<!-- ds:itemID="${OTHER}" -->` + xml }
  const other = (target, type = 'customXmlProps') => `<Relationship Id="rId2" Type="${RELS}/${type}" Target="${target}"/>`
  for (const target of ['itemProps1.xml', './itemProps1.xml', '../customXml/itemProps1.xml', '/customXml/itemProps1.xml']) {
    const rels = () => `<Relationships xmlns="${PACKAGE}/relationships"><!-- ${other('x.xml')} -->${other('other.xml', 'other')}${other(target)}</Relationships>`
    const saved = await save(await change(opened, { ...remark, 'customXml/_rels/item1.xml.rels': rels }), await change(exported, {
      ...remark, '[Content_Types].xml': xml => xml + '<!-- </Types> -->', 'docProps/core.xml': xml => xml + '<!-- </x> -->',
    }))
    assert.equal(await saved.text('customXml/item1.xml'), cover({ Abstract: 'B' }), target)
    assert.match(await saved.text('docProps/core.xml'), />Office<\/ns0:subject><\/cp:coreProperties><!-- <\/x> -->$/)
    assert.match(await saved.text('[Content_Types].xml'), /itemProps1\.xml"[^>]*\/><\/Types><!-- <\/Types> -->$/)
  }
})

test('data that is broken or cannot be read is not written: refused, with a copy', async () => {
  for (const data of ['<CoverPageProperties xmlns="urn:cover"><Abstract>A</Abstract>', '<!DOCTYPE x><CoverPageProperties xmlns="urn:cover"><Abstract>A</Abstract></CoverPageProperties>', '<CoverPageProperties xmlns="urn:cover"><Abstract>A</Abstract><x></CoverPageProperties>', '<CoverPageProperties xmlns="urn:cover"><!-- <Abstract>A</Abstract>']) {
    const items = { 1: [COVER, data] }, opened = await docx(control(at('Abstract'), 'A'), items)
    const { bound, text } = await refusal(opened, await engine(control(at('Abstract'), 'B'), items), 'B')
    assert.deepEqual(bound, [])
    assert.equal(await text('customXml/item1.xml'), data)
    const untouched = await guardDocxExport({ success: true, bytes: await engine(control(at('Abstract'), 'A'), items) }, { baseline: await readDocxBaseline(opened), log() {} })
    assert.equal(untouched.success, true) // as the opened file had it
    assert.equal(await readZipEntryText(untouched.bytes, 'customXml/item1.xml'), data)
  }
  const latin = Uint8Array.from('<CoverPageProperties xmlns="urn:cover"><Abstract>\xe9</Abstract></CoverPageProperties>', c => c.charCodeAt(0))
  await refusal(await docx(control(at('Abstract'), 'A'), { 1: [COVER, latin] }), await engine(control(at('Abstract'), 'B'), { 1: [COVER, latin] }), 'B')
})

test('two parts with one id: the same data is written to both, other data is not guessed', async () => {
  const items = (a, b = a) => ({ 1: [COVER, cover({ Abstract: a })], 2: [COVER, cover({ Abstract: b })] })
  const saved = await save(await docx(control(at('Abstract'), 'A'), items('A')), await engine(control(at('Abstract'), 'B'), items('A')))
  for (const n of [1, 2]) assert.equal(await saved.text(`customXml/item${n}.xml`), cover({ Abstract: 'B' }))
  await refusal(await docx(control(at('Abstract'), 'A'), items('A', 'Z')), await engine(control(at('Abstract'), 'B'), items('A', 'Z')), 'B')
  await save(await docx(control(at('Abstract'), 'A'), items('A', 'Z')), await engine(control(at('Abstract'), 'A'), items('Z', 'A')))
})

test('the time to read a part grows with its length, not with its square', () => {
  const least = run => Math.min(...[0, 1, 2, 3, 4].map(() => { const start = performance.now(); run(); return performance.now() - start }))
  for (const [what, run] of [
    ['the word alone', n => boundControls('<w:p><w:r><w:t>' + 'dataBinding '.repeat(n) + '</w:t></w:r></w:p>')],
    ['after a control', n => boundControls(control(at('Abstract'), 'A') + '<w:p><w:r><w:t>' + 'some words dataBinding '.repeat(n) + '</w:t></w:r></w:p>')],
    ['open properties', n => boundControls('<w:sdt><w:sdtPr>' + '<w:x/>dataBinding '.repeat(n))],
    ['open controls', n => boundControls(`<w:sdt><w:sdtPr>${at('Abstract')}</w:sdtPr>`.repeat(n))],
    ['open comments', n => [boundControls('dataBinding ' + '<!-- '.repeat(n)), dataAt('<a>' + '<!-- '.repeat(n), '/a/b', '')]],
  ]) {
    const [short, long] = [4000, 32000].map(n => least(() => run(n)))
    assert.ok(long < 24 * Math.max(short, 1), `${what}: ${short.toFixed(1)} ms, eight times the length ${long.toFixed(1)} ms`)
  }
})

test('an empty store id goes: Word does not open a file with one', async () => {
  const loose = noStore(at('Abstract')), empty = at('Abstract').replace(COVER, '')
  const two = { 1: [COVER, cover({ Abstract: 'One' })], 2: [OTHER, cover({ Abstract: 'Two' })] }
  for (const [held, items] of [['Stale', two], ['One', two], ['One', { 1: [COVER, cover({ Title: 'One' })] }]]) {
    const saved = await save(await docx(control(loose, held), items), await engine(control(empty, held), items))
    assert.doesNotMatch(await saved.text('word/document.xml'), /storeItemID=""/)
    const again = await save(saved.bytes, await engine((await saved.text('word/document.xml')).replace(/^.*?<w:body>|<w:sectPr\/>.*$/g, '').replace(/(<w:dataBinding(?![^>]*storeItemID)[^>]*?)\/>/, '$1 w:storeItemID=""/>'), items))
    assert.equal(await again.text('word/document.xml'), await saved.text('word/document.xml'))
  }
  // Nothing else changes: another binding, and an empty id the opened file has itself.
  const other = control(at('Title'), 'T')
  for (const [had, now] of [[loose, loose], [empty, empty]]) {
    const saved = await save(await docx(control(had, 'Stale') + other, two), await engine(control(empty, 'Stale') + other, two))
    assert.ok((await saved.text('word/document.xml')).includes(control(now, 'Stale') + other))
  }
})

// As the engine (r17) writes them when nobody touches them.
test('what the engine shows for the data is no change, whatever the control held', async () => {
  const date = (format, full) => `<w:date${full ? ` w:fullDate="${full}"` : ''}><w:dateFormat w:val="${format}"/><w:storeMappedDataAs w:val="dateTime"/></w:date>`
  const choice = tag => `<w:${tag}><w:listItem w:displayText="First" w:value="1"/><w:listItem w:displayText="Second" w:value="2"/></w:${tag}>`
  const iso = '2027-01-09T00:00:00', old = '2017-11-22T00:00:00Z'
  const cases = [ // data, words of the control, words the engine shows, kind
    ['DATA', 'Stale', 'DATA', ''], ['DATA', 'Stale', 'DATA', '<w:richText/>'], ['', 'Stale', 'Stale', '<w:text/>'],
    ['2', 'First', '2', choice('dropDownList')], ['zzz', 'First', 'zzz', choice('dropDownList')], ['2', 'First', '2', choice('comboBox')], ['zzz', 'First', 'zzz', choice('comboBox')],
    [iso, '2017/11/22', '2027/1/9', 'yyyy/M/d', old], [iso, 'Stale', '20272027年O月A日', 'EEEE年O月A日', old], [iso, 'Stale', '9 一月 2027', 'd MMMM yyyy', old],
    ['待定', '待定', '1899年12月30日', 'yyyy年M月d日'], ['待定', '待定', '18991899年O月A日', 'EEEE年O月A日'], ['tbd', 'tbd', '十二月 30, 1899', 'MMMM d, yyyy'], ['', 'Stale', 'Stale', 'yyyy/M/d'], ['', 'Stale', 'Stale', 'yyyy/M/d', old],
    ['2011', '2011', '1905', 'yyyy'], ['2027-02-30', '2027-02-30', '1899/12/30', 'yyyy/M/d'], ['2027-03', '2027-03', '1899-12', 'yyyy-MM'], ['2027-3-5', '2027-3-5', '2027/3/5', 'yyyy/M/d'],
  ]
  for (const [data, held, shown, kind, full] of cases) {
    const isDate = kind && kind[0] !== '<', item = value => ({ 1: [COVER, cover({ Abstract: value })] })
    const opened = control(at('Abstract'), held, isDate ? date(kind, full) : kind), exported = control(at('Abstract'), shown, isDate ? date(kind, data || full) : kind)
    const saved = await save(await docx(opened, item(data)), await engine(exported, item(shown)))
    assert.equal(await saved.text('customXml/item1.xml'), cover({ Abstract: data }), data + ' ' + kind)
    const [now] = boundControls(await saved.text('word/document.xml'))
    assert.deepEqual([now.text, now.date ?? ''], [held, full ?? ''], data + ' ' + kind)
  }
  // The words it held, typed again where the engine showed the data, are a change.
  for (const [kind, typed] of [[choice('dropDownList'), '1'], ['', 'First']]) {
    const item = { 1: [COVER, cover({ Abstract: '2' })] }
    const saved = await save(await docx(control(at('Abstract'), 'First', kind), item), await engine(control(at('Abstract'), 'First', kind), item))
    assert.equal(await saved.text('customXml/item1.xml'), cover({ Abstract: typed }))
  }
})

test('a part that is missing or broken costs the file none of its other checks', async () => {
  const other = '{00000000-0000-0000-0000-0000000000AA}', data = cover({ Abstract: 'A' }), rels = 'customXml/_rels/item2.xml.rels', props = 'customXml/itemProps2.xml'
  const target = to => zip => zip.file(rels, `<Relationships xmlns="${PACKAGE}/relationships"><Relationship Id="rId1" Type="${RELS}/customXmlProps" Target="${to}"/></Relationships>`)
  const cases = {
    'no data': zip => zip.remove('customXml/item2.xml'), 'no id': zip => zip.remove(props), 'no relationships': zip => zip.remove(rels), 'no header': zip => zip.remove('word/header1.xml'), 'no properties': zip => zip.remove('docProps/core.xml'),
    'a target that is no address': target('%ZZ.xml'), 'a target outside': target('http://[/'), 'a target that is not there': target('gone.xml'), 'no target': zip => zip.file(rels, `<Relationships><Relationship Type="${RELS}/customXmlProps"/></Relationships>`),
    'an id of no characters': zip => zip.file(props, '<ds:datastoreItem ds:itemID="&#x110000;" xmlns:ds="urn:ds"/>'), 'data of no characters': zip => zip.file('customXml/item2.xml', '<a>&#99999999;</a>'), 'header words of no characters': zip => zip.file('word/header1.xml', `<w:hdr ${W}>${control(title, '&#x110000;')}</w:hdr>`),
    ...Object.fromEntries(['customXml/item2.xml', props, rels, 'docProps/core.xml'].map(name => ['does not unpack: ' + name, () => name])),
  }
  for (const [what, damage] of Object.entries(cases)) {
    const zip = await JSZip.loadAsync(await docx(control(at('Abstract'), 'A'), { 1: [COVER, data], 2: [other, '<a/>'] }, { header: control(title, 'Lease') }))
    const garbled = damage(zip), bytes = await zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
    if (typeof garbled === 'string') bytes[Buffer.from(bytes).indexOf(garbled) + garbled.length] = 7 // a kind of block there is none of
    const baseline = await readDocxBaseline(bytes, { log(text) { throw Error(what + ': ' + text) } })
    assert.ok(baseline && !baseline.unread, what)
    const saved = await guardDocxExport({ success: true, bytes: await engine(control(at('Abstract'), 'B'), { 1: [COVER, data] }) }, { baseline })
    assert.equal(saved.success, true, what)
    assert.equal(await readZipEntryText(saved.bytes, 'customXml/item1.xml'), cover({ Abstract: 'B' }), what)
    const broken = await JSZip.loadAsync(await engine(control(at('Abstract'), 'A'), { 1: [COVER, data] }))
    broken.file('word/document.xml', `<w:document ${W}><w:body></w:document>`)
    assert.equal((await guardDocxExport({ success: true, bytes: await broken.generateAsync({ type: 'uint8array' }) }, { baseline, log() {} })).success, false, what)
  }
})

// utils/docxDateControls.js comes first on save: it takes words out of w:fullDate, puts the opened date back, and writes the words into data left empty.
test('a bound date control nobody touched is not taken for a changed one after its date was put right', async () => {
  const DAY = '2027-01-01T00:00:00Z', none = '<w:date>', had = `<w:date w:fullDate="${DAY}">`
  for (const [data, shown, before, written, now, tag] of [
    ['待定', '待定', '', '待定T00:00:00Z', '', none], ['待定', '待定', DAY, '待定T00:00:00Z', '', had], ['待定', '待定', DAY, '', '', had],
    ['2027年  月  日', '2027年  月  日', '', '2027年  月  日T00:00:00Z', '2027年  月  日', none],
    ['2027年1月1日', '2027年1月1日', DAY, '2027年1月1日T00:00:00Z', '', had], ['2027年1月1日', '2027年1月1日', DAY, DAY, '2027年1月1日', had],
    ['2027-01-01T00:00:00', '2027年1月1日', DAY, '2027年1月1日T00:00:00Z', '2027年1月1日', had], ['2027-01-01T00:00:00', '2027年1月1日', DAY, DAY, '2027年1月1日', had],
    ['', '待定', DAY, '待定T00:00:00Z', '待定', had], ['', '待定', '', '待定T00:00:00Z', '', none],
  ]) {
    const opened = await docx(ymd(shown, before), dated(data)), label = JSON.stringify([data, shown, before, written, now])
    const saved = await save(opened, await engine(ymd(shown, written), dated(now)))
    assert.equal(await saved.text('customXml/item1.xml'), cover({ PublishDate: data }), label)
    assert.equal(boundControls(await saved.text('word/document.xml'))[0].text, shown, label)
    assert.equal(await dateTag(saved), tag, label)
  }
})

test('a bound date control the user changed keeps the new words, with the data held back on opening too', async () => {
  for (const [data, shown, typed, written, tag] of [
    ['待定', '待定', '2027年3月5日', '2027-03-05T00:00:00Z', '<w:date w:fullDate="2027-03-05T00:00:00Z">'], ['待定', '待定', '另行通知', '另行通知T00:00:00Z', '<w:date>'],
    ['2027-01-01T00:00:00', '2027年1月1日', '待定', '待定T00:00:00Z', '<w:date>'], ['2027-01-01T00:00:00', '2027年1月1日', '2027年3月5日', '2027年3月5日T00:00:00Z', '<w:date w:fullDate="2027-03-05T00:00:00Z">'],
  ]) for (const now of ['', typed]) {
    const saved = await save(await docx(ymd(shown), dated(data)), await engine(ymd(typed, written), dated(now))), label = JSON.stringify([data, typed, now])
    assert.equal(await saved.text('customXml/item1.xml'), cover({ PublishDate: typed === '2027年3月5日' ? '2027-03-05T00:00:00' : typed }), label)
    assert.equal(boundControls(await saved.text('word/document.xml'))[0].text, typed, label)
    assert.equal(await dateTag(saved), tag, label)
  }
})
