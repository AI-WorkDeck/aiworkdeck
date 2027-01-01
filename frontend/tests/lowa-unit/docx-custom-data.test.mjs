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
    // Nothing tells which one Word takes: it stays open, until the user types there.
    ['Stale', 'One', 'Stale', '', one, two],
    ['Stale', 'Typed', 'Typed', OTHER, cover({ Abstract: 'Typed' }), two],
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
  const days = async (opened, exported, was, now) => {
    const item = value => ({ 1: [COVER, cover({ PublishDate: value })] })
    const saved = await save(await docx(control(at('PublishDate'), 'x', opened), item(was)), await engine(control(at('PublishDate'), 'x', exported), item(now)))
    return /<w:date[^>]*>/.exec(await saved.text('word/document.xml'))[0]
  }
  const none = '<w:date><w:storeMappedDataAs w:val="dateTime"/></w:date>'
  // Word does not open a file with such a day.
  assert.equal(await days(none, day('   2012./2013.T00:00:00Z'), '   2012./2013.', '   2012./2013.'), '<w:date>')
  assert.equal(await days(day('   2012./2013.T00:00:00Z'), day('   2012./2013.T00:00:00Z'), '   2012./2013.', '   2012./2013.'), '<w:date>')
  assert.equal(await days(day('2022-04-26T00:00:00Z'), day('2012-04-26T00:00:00'), '2022-04-26T00:00:00', '4/26/2022'), '<w:date w:fullDate="2022-04-26T00:00:00Z">')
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
    assert.ok((await saved.text('word/document.xml')).includes(`w:fullDate="${expected === typed ? '2027-01-01T00:00:00' : expected}Z"`), format)
  }
})
