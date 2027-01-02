// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Content controls bound to the data of a Word file, in the real engine (dev-board#3222): Word shows the data, not the
// words in the control. After a save the data has to be found, unchanged where nobody typed, and new where somebody did.
//   npm run build:zetaoffice && LOWA_ENGINE_DIR=... npm run test:lowa-custom-data
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { holdFields } from '../../src/utils/docxFieldText.js'
import { guardDocxExport, readDocxBaseline } from '../../src/utils/docxSaveGuard.js'
import { repairCoreLink } from '../../src/utils/docxAppProps.js'
import { boundControls, dataAt } from '../../src/utils/docxCustomData.js'

preflight()
const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"'
const RELS = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships', PACKAGE = 'http://schemas.openxmlformats.org/package/2006'
const CORE = '{6C3C8BC8-F283-45AE-878A-BAB7291924A1}', APP = '{6668398D-A668-4E3E-A5EB-62B293D839F1}'
const COVER = '{55AF091B-3C7A-41E3-B477-F2FDAA23CFDA}', OWN = '{0B5B3C6E-1D2F-4A3B-9C4D-5E6F708192A3}'
const cover = values => `<CoverPageProperties xmlns="http://schemas.microsoft.com/office/2006/coverPageProps">${Object.entries(values).map(([name, value]) => `<${name}>${value}</${name}>`).join('')}</CoverPageProperties>`
const own = values => `<contract xmlns="urn:contract">${Object.entries(values).map(([name, value]) => `<${name}>${value}</${name}>`).join('')}</contract>`
const bound = (store, names, path) => `<w:dataBinding w:prefixMappings="${names}" w:xpath="${path}" w:storeItemID="${store}"/>`
const inCover = name => bound(COVER, "xmlns:ns0='http://schemas.microsoft.com/office/2006/coverPageProps'", `/ns0:CoverPageProperties[1]/ns0:${name}[1]`)
const inOwn = name => bound(OWN, "xmlns:ns0='urn:contract'", `/ns0:contract[1]/ns0:${name}[1]`)
const title = bound(CORE, "xmlns:ns0='http://purl.org/dc/elements/1.1/' xmlns:ns1='http://schemas.openxmlformats.org/package/2006/metadata/core-properties'", '/ns1:coreProperties[1]/ns0:title[1]')
const company = bound(APP, "xmlns:ns0='http://schemas.openxmlformats.org/officeDocument/2006/extended-properties'", '/ns0:Properties[1]/ns0:Company[1]')
const text = value => `<w:r><w:t xml:space="preserve">${value}</w:t></w:r>`
const p = xml => `<w:p>${xml}</w:p>`
let id = 100
const control = (binding, words, kind = '<w:text/>') => `<w:sdt><w:sdtPr><w:id w:val="${id++}"/>${binding}${kind}</w:sdtPr><w:sdtContent>${text(words)}</w:sdtContent></w:sdt>`
const day = '<w:date w:fullDate="2017-11-22T00:00:00Z"><w:dateFormat w:val="M/d/yyyy"/><w:lid w:val="en-US"/><w:storeMappedDataAs w:val="dateTime"/><w:calendar w:val="gregorian"/></w:date>'
// The engine takes this year for a count of days and shows 1905.
const year = '<w:date w:fullDate="2011-01-01T00:00:00Z"><w:dateFormat w:val="yyyy"/><w:lid w:val="en-US"/><w:storeMappedDataAs w:val="dateTime"/><w:calendar w:val="gregorian"/></w:date>'

const COVER_DATA = cover({ PublishDate: '2017-11-22T00:00:00', Abstract: '', CompanyAddress: '甲路一号', CompanyPhone: '', CompanyFax: '', CompanyEmail: '' })
const OWN_DATA = own({ party: '甲公司', court: '乙法院', kept: '不在文中', year: '2011' })
const BODY = p(text('合同标题：') + control(title, '租赁合同')) + p(text('公司：') + control(company, '旧公司')) + p(text('日期：') + control(inCover('PublishDate'), '11/22/2017', day)) +
  p(text('地址：') + control(inCover('CompanyAddress'), '甲路一号')) + p(text('电话：') + control(inCover('CompanyPhone'), '[Phone]', '<w:showingPlcHdr/><w:text/>')) +
  p(text('当事人：') + control(inOwn('party'), '甲公司')) + p(text('年份：') + control(inOwn('year'), '2011', year)) + p(text('别的段落'))

async function docx({ body = BODY, header = p(text('页眉法院：') + control(inOwn('court'), '乙法院')), items = { 3: [COVER, COVER_DATA], 7: [OWN, OWN_DATA] } } = {}) {
  const zip = new JSZip(), part = (name, type) => `<Override PartName="/${name}" ContentType="${type}"/>`
  const relations = list => `<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="${PACKAGE}/relationships">${list.map(([type, target], i) => `<Relationship Id="rId${i + 1}" Type="${type}" Target="${target}"/>`).join('')}</Relationships>`
  const word = 'application/vnd.openxmlformats-officedocument.wordprocessingml.'
  zip.file('[Content_Types].xml', `<?xml version="1.0" encoding="UTF-8"?><Types xmlns="${PACKAGE}/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>${part('word/document.xml', word + 'document.main+xml')}${part('word/header1.xml', word + 'header+xml')}${part('docProps/core.xml', 'application/vnd.openxmlformats-package.core-properties+xml')}${part('docProps/app.xml', 'application/vnd.openxmlformats-officedocument.extended-properties+xml')}${Object.keys(items).map(n => part(`customXml/itemProps${n}.xml`, 'application/vnd.openxmlformats-officedocument.customXmlProperties+xml')).join('')}</Types>`)
  zip.file('_rels/.rels', relations([[RELS + '/officeDocument', 'word/document.xml'], [PACKAGE + '/relationships/metadata/core-properties', 'docProps/core.xml'], [RELS + '/extended-properties', 'docProps/app.xml']]))
  zip.file('word/_rels/document.xml.rels', relations([[RELS + '/header', 'header1.xml'], ...Object.keys(items).map(n => [RELS + '/customXml', `../customXml/item${n}.xml`])]))
  zip.file('word/document.xml', `<?xml version="1.0" encoding="UTF-8"?><w:document ${NS}><w:body>${body}<w:sectPr><w:headerReference w:type="default" r:id="rId1"/><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/></w:sectPr></w:body></w:document>`)
  zip.file('word/header1.xml', `<?xml version="1.0" encoding="UTF-8"?><w:hdr ${NS}>${header}</w:hdr>`)
  zip.file('docProps/core.xml', `<?xml version="1.0" encoding="UTF-8"?><cp:coreProperties xmlns:cp="${PACKAGE}/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>租赁合同</dc:title></cp:coreProperties>`)
  zip.file('docProps/app.xml', '<?xml version="1.0" encoding="UTF-8"?><Properties xmlns="http://schemas.openxmlformats.org/officeDocument/2006/extended-properties"><Company>旧公司</Company></Properties>')
  for (const [n, [store, data]] of Object.entries(items)) {
    zip.file(`customXml/item${n}.xml`, data)
    zip.file(`customXml/itemProps${n}.xml`, `<?xml version="1.0" encoding="UTF-8" standalone="no"?><ds:datastoreItem ds:itemID="${store}" xmlns:ds="http://schemas.openxmlformats.org/officeDocument/2006/customXml"/>`)
    zip.file(`customXml/_rels/item${n}.xml.rels`, relations([[RELS + '/customXmlProps', `itemProps${n}.xml`]]))
  }
  return zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
}

// What Word finds for each bound control, by the last name of its path: the data, reached through the relationships.
async function dataOf(bytes) {
  const zip = await JSZip.loadAsync(bytes, { checkCRC32: true }), read = name => zip.file(name)?.async('string'), stores = {}, out = {}, words = {}, days = {}, changes = []
  const types = await read('[Content_Types].xml')
  stores[CORE] = await read('docProps/core.xml'); stores[APP] = await read('docProps/app.xml')
  for (const [, target] of (await read('word/_rels/document.xml.rels')).matchAll(/Target="\.\.\/(customXml\/item\d+\.xml)"/g)) {
    const props = /relationships\/customXmlProps" Target="([^"]+)"/.exec(await read(target.replace('customXml/', 'customXml/_rels/') + '.rels') || '')?.[1]
    if (!props || !types.includes(`PartName="/customXml/${props}"`)) continue
    stores[/itemID="([^"]+)"/.exec(await read('customXml/' + props))[1].toUpperCase()] = await read(target)
  }
  for (const name of Object.keys(zip.files).filter(n => /^word\/(?:document|header\d*)\.xml$/.test(n)).sort()) {
    const xml = await read(name)
    for (const c of boundControls(xml)) {
      changes.push(...[...xml.slice(c.from, c.to).matchAll(/<w:(ins|del)\s[\s\S]*?<w:(?:t|delText)[^>]*>([^<]*)/g)].map(([, kind, words]) => (kind === 'ins' ? '+' : '-') + words))
      const data = stores[c.store.toUpperCase()], key = /(\w+)\[1\]$/.exec(c.path)[1]
      words[key] = c.text
      if (c.kind === 'date') days[key] = c.date
      out[key] = data === undefined ? 'NOT FOUND' : dataAt(data, c.path, c.names)?.value
    }
  }
  return { data: out, words, days, stores, changes: [...new Set(changes)] } // one header can be written as several parts
}
const OPENED = { title: '租赁合同', Company: '旧公司', PublishDate: '2017-11-22T00:00:00', CompanyAddress: '甲路一号', CompanyPhone: '', party: '甲公司', court: '乙法院', year: '2011' }

const server = await startServer(), browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  const call = async (action, params = {}) => {
    const { bytes, ...rest } = params
    const answer = await page.evaluate(async (a, q, data) => {
      if (data) q.bytes = Uint8Array.from(atob(data), c => c.charCodeAt(0))
      const r = await window.__loExecutor.executeCommand(a, q)
      if (!r?.bytes) return { ...r }
      let s = ''
      for (const b of new Uint8Array(r.bytes)) s += String.fromCharCode(b)
      return { ...r, bytes: undefined, data: btoa(s) }
    }, action, rest, bytes && Buffer.from(bytes).toString('base64'))
    if (answer.data) answer.bytes = new Uint8Array(Buffer.from(answer.data, 'base64'))
    return answer
  }
  const must = (value, words) => { if (!value) throw new Error(words) }
  const same = (actual, expected, words) => { const line = o => JSON.stringify(Object.entries(o).sort()); must(line(actual) === line(expected), `${words}\n      expected ${line(expected)}\n      actual   ${line(actual)}`) }
  let baseline
  const open = async bytes => {
    baseline = await readDocxBaseline(bytes)
    const opening = {}, held = await holdFields(bytes, opening)
    must((await call('load_document', { name: 't.docx', bytes: held, authorName: '乙', ...opening })).success, 'not opened')
  }
  const save = async () => {
    const exported = await call('export_document', { name: 't.docx', fileType: 'docx' })
    must(exported.success, 'not exported')
    const result = await guardDocxExport({ ...exported, bytes: await repairCoreLink(exported.bytes) }, { baseline, log() {} })
    must(result.success, 'save refused: ' + result.code)
    return result.bytes
  }
  const place = async words => {
    const found = (await call('find_text_locations', { keyword: words })).matches?.[0]?.anchorId
    must(found, 'not found: ' + words)
    return found
  }
  // This command always leaves a tracked change.
  const change = async (from, to) => must((await call('replace_at_position', { anchor: await place(from), newText: to })).success, 'not changed: ' + from)
  // The words of a person: select what the control shows, then keys.
  const type = async (from, to) => {
    must((await call('set_track_changes', { on: false })).success, 'track changes not set')
    await page.click('#qtcanvas')
    must((await call('set_selection', { anchor: await place(from) })).success, 'not selected: ' + from)
    await page.waitForFunction(() => document.activeElement?.tagName === 'INPUT', { timeout: 5000 })
    await new Promise(r => setTimeout(r, 400))
    await page.keyboard.type(to, { delay: 60 })
    await new Promise(r => setTimeout(r, 600))
  }
  const check = async (name, work) => {
    try { await work(); console.log('ok   ' + name) } catch (error) { failed++; console.log('FAIL ' + name + '\n      ' + (error?.message || error)) }
  }
  // Saved, opened and saved again: the data is the same both times.
  const twice = async (expected, more = () => {}) => {
    let bytes = await save()
    for (const round of ['saved', 'saved again']) {
      const read = await dataOf(bytes)
      same(read.data, expected, round)
      await more(read)
      if (round === 'saved') { await open(bytes); await change('段落', '段落。'); bytes = await save() }
    }
  }

  await check('nothing in a control changed: the data stays as it was', async () => {
    await open(await docx())
    await change('别的段落', '改过的段落')
    await twice(OPENED, read => {
      must(read.stores[COVER] === COVER_DATA, 'cover data: ' + read.stores[COVER])
      must(read.stores[OWN] === OWN_DATA, 'own data: ' + read.stores[OWN])
    })
  })
  for (const tracked of [false, true]) await check(`words changed in a control reach the data, ${tracked ? 'as tracked changes' : 'the changes accepted'}`, async () => {
    await open(await docx())
    await change('别的段落', '改过的段落')
    await change('租赁合同', '买卖合同')
    await change('旧公司', '新公司')
    await change('甲路一号', '乙路二号')
    await change('甲公司', '丙公司')
    if (!tracked) must((await call('resolve_all_revisions', { action: 'accept' })).success, 'changes not accepted')
    await twice({ ...OPENED, title: '买卖合同', Company: '新公司', CompanyAddress: '乙路二号', party: '丙公司' }, read =>
      same(read.changes, tracked ? ['+买卖', '-租赁', '+新', '-旧', '+乙路二', '-甲路一', '+丙', '-甲'] : [], 'tracked changes'))
  })
  await check('words changed in a control of a header reach the data', async () => {
    await open(await docx())
    await change('别的段落', '改过的段落')
    await change('乙法院', '丁法院')
    await twice({ ...OPENED, court: '丁法院' })
  })
  await check('tracked changes in the controls of the opened file stay', async () => {
    const at = 'w:author="甲" w:date="2026-01-02T03:04:05Z"'
    const swapped = (xml, was, now, rest) => xml.replace(text(was + rest), `<w:ins w:id="901" ${at}>${text(now)}</w:ins><w:del w:id="902" ${at}><w:r><w:delText>${was}</w:delText></w:r></w:del>${text(rest)}`)
    const body = swapped(swapped(BODY, '甲', '丙', '公司'), '11/22', '11/23', '/2017').replace('2017-11-22T', '2017-11-23T')
    await open(await docx({ body, header: p(text('页眉法院：') + swapped(control(inOwn('court'), '乙法院'), '乙', '丁', '法院')),
      items: { 3: [COVER, COVER_DATA.replace('2017-11-22', '2017-11-23')], 7: [OWN, own({ party: '丙公司', court: '丁法院', kept: '不在文中', year: '2011' })] } }))
    await change('别的段落', '改过的段落')
    await twice({ ...OPENED, PublishDate: '2017-11-23T00:00:00', party: '丙公司', court: '丁法院' }, read => same(read.changes, ['+11/23', '-11/22', '+丙', '-甲', '+丁', '-乙'], 'tracked changes'))
  })
  const signed = '<w:dateFormat w:val="yyyy年M月d日"/><w:lid w:val="zh-CN"/><w:storeMappedDataAs w:val="dateTime"/><w:calendar w:val="gregorian"/></w:date>'
  const DAYS = { signed: '2027-01-01T00:00:00', blank: '2027年  月  日', spelled: '二〇二七年一月一日', open: '待定' }
  for (const typed of ['', '2027年3月15日', '待定']) await check(`dates of a contract: ${!typed ? 'nobody touched them' : typed === '待定' ? 'words that are no day leave none behind' : 'a day typed in is stored as a date'}`, async () => {
    const body = Object.entries(DAYS).map(([name, value]) => p(text(name + '：') + control(inOwn(name), name === 'signed' ? '2027年1月1日' : value, (name === 'signed' ? '<w:date w:fullDate="2027-01-01T00:00:00Z">' : '<w:date>') + signed))).join('') + p(text('别的段落'))
    await open(await docx({ body, header: p(text('页眉')), items: { 1: [OWN, own(DAYS)] } }))
    await change('别的段落', '改过的段落')
    const day = typed === '待定' ? '' : typed ? '2027-03-15T00:00:00' : DAYS.signed
    if (typed) await type('2027年1月1日', typed)
    await twice({ ...DAYS, signed: day || typed }, read => {
      same(read.words, { ...DAYS, signed: typed || '2027年1月1日' }, 'words')
      same(read.days, { signed: day && day + 'Z', blank: '', spelled: '', open: '' }, 'w:fullDate')
      must(typed || read.stores[OWN] === own(DAYS), 'own data: ' + read.stores[OWN])
    })
  })
  await check('words typed on the keyboard reach the data', async () => {
    await open(await docx())
    await change('别的段落', '改过的段落')
    await type('甲路一号', 'No. 5 Main St')
    await twice({ ...OPENED, CompanyAddress: 'No. 5 Main St' })
  })
  await check('a binding without a store id gets no empty one', async () => {
    const loose = control(inOwn('party').replace(/ w:storeItemID="[^"]*"/, ''), '甲公司')
    await open(await docx({ body: BODY + p(text('又：') + loose) }))
    await change('别的段落', '改过的段落')
    const bytes = await save(), xml = await (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')
    must(!/storeItemID=""/.test(xml), 'an empty store id')
    same((await dataOf(bytes)).data, OPENED, 'data')
  })
  await check('the last item has the lowest number', async () => {
    await open(await docx({ items: { 9: [COVER, COVER_DATA], 2: [OWN, OWN_DATA] } }))
    await change('别的段落', '改过的段落')
    await change('甲公司', '丙公司')
    await twice({ ...OPENED, party: '丙公司' })
  })
} finally { await browser.close(); server.close() }
console.log(failed ? failed + ' failed' : 'all passed')
process.exit(failed ? 1 : 0)
