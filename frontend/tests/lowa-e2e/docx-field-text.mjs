// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Word fields in the real engine, opened and saved the way the product does it (dev-board#3118):
// no mark of ours stays in a saved file, F9 is one undo step, a reference follows its target when
// all revisions are resolved, and what the opened file already had never stops a save.
//   npm run build:zetaoffice && LOWA_ENGINE_DIR=... npm run test:lowa-field-text [-- --only <words>]
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { holdFields } from '../../src/utils/docxFieldText.js'
import { guardDocxExport, readDocxBaseline } from '../../src/utils/docxSaveGuard.js'

const at = process.argv.indexOf('--only'), only = at < 0 ? '' : process.argv[at + 1]
preflight()

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:m="http://schemas.openxmlformats.org/officeDocument/2006/math"'
const MIME = 'application/vnd.openxmlformats-officedocument.wordprocessingml.'
const who = id => `w:id="${id}" w:author="甲" w:date="2026-01-01T00:00:00Z"`
const run = content => `<w:r>${content}</w:r>`
const text = value => run(`<w:t xml:space="preserve">${value}</w:t>`)
const mark = kind => run(`<w:fldChar w:fldCharType="${kind}"/>`)
const code = value => run(`<w:instrText xml:space="preserve">${value}</w:instrText>`)
const field = (instruction, result) => mark('begin') + code(instruction) + mark('separate') + text(result) + mark('end')
const deleted = xml => xml.replace(/(<\/?w:)t(?=[\s>])/g, '$1delText').replace(/(<\/?w:)instrText/g, '$1delInstrText')
const ins = (id, xml) => `<w:ins ${who(id)}>${xml}</w:ins>`
const del = (id, xml) => `<w:del ${who(id)}>${deleted(xml)}</w:del>`
const named = (id, name, xml) => `<w:bookmarkStart w:id="${id}" w:name="${name}"/>${xml}<w:bookmarkEnd w:id="${id}"/>`
const p = xml => `<w:p>${xml}</w:p>`
const cell = xml => `<w:tc><w:tcPr><w:tcW w:w="2800" w:type="dxa"/></w:tcPr>${p(xml)}</w:tc>`
const table = rows => `<w:tbl><w:tblPr><w:tblW w:w="5600" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="2800"/><w:gridCol w:w="2800"/></w:tblGrid>${rows.map(r => `<w:tr>${r.map(cell).join('')}</w:tr>`).join('')}</w:tbl>`

async function docx(body, { header, footer } = {}) {
  const zip = new JSZip(), parts = [['header1', 'header', header], ['footer1', 'footer', footer]].filter(part => part[2])
  zip.file('[Content_Types].xml', `<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="${MIME}document.main+xml"/>${parts.map(([name, kind]) => `<Override PartName="/word/${name}.xml" ContentType="${MIME}${kind}+xml"/>`).join('')}</Types>`)
  const relations = items => `<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${items.map(([id, type, target]) => `<Relationship Id="${id}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/${type}" Target="${target}"/>`).join('')}</Relationships>`
  zip.file('_rels/.rels', relations([['rId1', 'officeDocument', 'word/document.xml']]))
  zip.file('word/_rels/document.xml.rels', relations(parts.map(([name, kind]) => [name, kind, name + '.xml'])))
  for (const [name, kind, xml] of parts) zip.file(`word/${name}.xml`, `<?xml version="1.0" encoding="UTF-8"?><w:${kind === 'header' ? 'hdr' : 'ftr'} ${NS}>${xml}</w:${kind === 'header' ? 'hdr' : 'ftr'}>`)
  zip.file('word/document.xml', `<?xml version="1.0" encoding="UTF-8"?><w:document ${NS}><w:body>${body}<w:sectPr>${parts.map(([name, kind]) => `<w:${kind}Reference w:type="default" r:id="${name}"/>`).join('')}<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/></w:sectPr></w:body></w:document>`)
  return zip.generateAsync({ type: 'uint8array' })
}

// Every story of a saved file: its words by paragraph, the deleted ones, and the code of every field, spaces trimmed.
async function read(bytes) {
  const zip = await JSZip.loadAsync(bytes), out = { words: [], deleted: '', codes: [], xml: '' }
  for (const name of Object.keys(zip.files).filter(n => /^word\/(?:document|header\d*|footer\d*)\.xml$/.test(n)).sort()) {
    const xml = await zip.file(name).async('string')
    out.xml += xml
    for (const [paragraph] of xml.matchAll(/<w:p[ >][\s\S]*?<\/w:p>/g)) {
      const words = [...paragraph.matchAll(/<w:t(?: [^>]*)?>([^<]*)</g)].map(m => m[1]).join('')
      if (words) out.words.push(words)
    }
    for (const m of xml.matchAll(/<w:delText(?: [^>]*)?>([^<]*)</g)) out.deleted += m[1]
    for (const m of xml.matchAll(/<w:(?:instrText|delInstrText)[^>]*>([^<]*)<|<w:fldSimple [^>]*?w:instr="([^"]*)"/g)) out.codes.push((m[1] ?? m[2]).trim())
  }
  return out
}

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
  const same = (actual, expected, words) => must(JSON.stringify(actual) === JSON.stringify(expected), `${words}\n      expected ${JSON.stringify(expected)}\n      actual   ${JSON.stringify(actual)}`)
  let baseline
  const open = async bytes => {
    baseline = await readDocxBaseline(bytes)
    must((await call('load_document', { name: 't.docx', bytes: await holdFields(bytes), authorName: '乙' })).success, 'not opened')
  }
  const save = async () => {
    const result = await guardDocxExport(await call('export_document', { name: 't.docx', fileType: 'docx' }), { baseline, log() {} })
    must(result.success, 'save refused: ' + result.code)
    return read(result.bytes)
  }
  const change = async (from, to) => {
    const found = await call('find_text_locations', { keyword: from })
    must((await call('replace_at_position', { anchor: found.matches[0].anchorId, newText: to, __agent: true })).success, 'not changed: ' + from)
  }
  const f9 = async () => {
    await page.click('#qtcanvas')
    await page.keyboard.press('F9')
    await new Promise(r => setTimeout(r, 800))
    await call('get_ui_state')
  }
  const check = async (name, fn) => {
    if (!name.includes(only)) return
    try { await fn(); console.log('PASS ' + name) } catch (e) { failed++; console.log('FAIL ' + name + '\n      ' + e.message) }
  }

  // ---- M1: codes without a leading space ----
  const amounts = [[text('甲'), text('100')], [text('乙'), text('200')]]
  const other = p(text('别的段落'))
  const written = {
    'complex field': [p(field('DATE \\@ &quot;yyyy&quot;', '2019')) + other],
    'code in two pieces': [p(mark('begin') + code('') + code('STYLE') + code('REF 9') + mark('separate') + text('第一章') + mark('end')) + other],
    'fldSimple': [p(`<w:fldSimple w:instr="AUTHOR">${text('某律师')}</w:fldSimple>`) + other],
    'field with a field inside its code': [p(mark('begin') + code('IF ') + field('PAGE', '1') + code(' = 1 &quot;是&quot; &quot;否&quot;') + mark('separate') + text('原来的字') + mark('end')) + other],
    'header and footer': [other, { header: p(field('STYLEREF 9', '原章名') + text('页眉')), footer: p(`<w:fldSimple w:instr="TITLE">${text('原标题')}</w:fldSimple>` + text('页脚')) }],
    'tracked insertion': [p(text('前') + ins(5, field('TITLE', '原标题'))) + other],
    'tracked deletion': [p(text('前') + del(5, field('TITLE', '原标题')) + text('后')) + other],
    'table formula': [table([...amounts, [text('合计'), field('=SUM(ABOVE)', '300')]]) + other],
  }
  for (const [name, [body, more]] of Object.entries(written)) await check('no mark is left in a saved file, code without a space in front: ' + name, async () => {
    const bytes = await docx(body, more), before = await read(bytes)
    await open(bytes)
    const seen = JSON.stringify(await call('get_document_text', {}))
    must(!seen.includes('awd'), 'the text given to the AI has the mark: ' + seen)
    await change('别的段落', '改过的段落')
    const after = await save()
    must(!/ADDIN\s*awd/.test(after.xml), 'mark left: ' + after.codes)
    // The engine writes a header and a footer twice, for the first page and for the rest.
    same([...new Set(after.words)], before.words.map(w => w.replace('别的', '改过的')), 'words')
    must(after.deleted.startsWith(before.deleted), 'deleted words ' + after.deleted)
    const codes = file => [...new Set(file.codes.map(c => c.replace(/\s+/g, '')))].join('')
    same(codes(after), codes(before), 'codes')
  })
  await check('F9 works on a formula without a space in front of its code', async () => {
    await open(await docx(written['table formula'][0]))
    await change('100', '500')
    await f9()
    must((await save()).words.includes('700'), 'the sum is not 700')
  })

  // ---- Table formulas are the engine's, as in 0.99.0; what stands beside them keeps its words ----
  const kept = p(text('签订日期：') + field(' DATE \\@ &quot;yyyy年M月d日&quot; ', '2020年1月2日')) + p(text('章名：') + field(' STYLEREF &quot;标题 1&quot; ', '第一章'))
  const keptWords = ['签订日期：2020年1月2日', '章名：第一章']
  const referred = p(named(1, 'price', text('6.2'))) + p(text('见第') + field(' REF price \\h ', '6.3') + text('条'))
  const row = (...cells) => cells.map(c => c.startsWith?.('<') ? c : text(c))
  const priced = table([row('桌子', '100'), row('乘二', field(' =B1*2 ', '200')), row('合计', field(' =SUM(B1:B2) ', '300'))])
  await check('a total follows the cells when the file is opened again, dates and headings keep their words', async () => {
    const original = await docx(priced + kept + other)
    await open(original)
    same((await save()).words, (await read(original)).words, 'nothing changed')
    await change('100', '500')
    const result = await guardDocxExport(await call('export_document', { name: 't.docx', fileType: 'docx' }), { baseline, log() {} })
    must(result.success, 'save refused: ' + result.code)
    await open(result.bytes)
    same((await save()).words, ['桌子', '500', '乘二', '1000', '合计', '1500', ...keptWords, '别的段落'], 'opened again')
  })
  await check('a total follows the cells within seconds in a file with references, and those keep their words', async () => {
    await open(await docx(priced + kept + referred + other))
    await change('100', '500')
    await new Promise(r => setTimeout(r, 2000)) // the engine computes when it is idle
    same((await save()).words, ['桌子', '500', '乘二', '1000', '合计', '1500', ...keptWords, '6.2', '见第6.3条', '别的段落'], 'saved')
  })

  // ---- M3: references when all revisions are resolved ----
  const revised = del(10, text('100万元')) + ins(11, text('200万元'))
  const contract = () => docx(
    p(text('合同总价：') + named(1, '_Ref100', revised) + text('。')) +
    p(named(2, '_Ref200', text('第六条 付款'))) +
    p(text('修订在书签外') + ins(12, text('新增的字')) + named(3, '_Ref300', text('附件一'))) +
    p(text('保证金') + ins(13, text('为') + named(4, '_Ref400', text('五万元')))) +
    p(text('引用总价：') + field(' REF _Ref100 \\h ', '100万元')) +
    p(text('手打编号：') + field(' REF _Ref200 \\h ', '6.2')) +
    p(text('手打附件：') + field(' REF _Ref300 \\h ', '附件1')) + other)
  for (const [action, price] of [['accept', '200万元'], ['reject', '100万元']]) await check(`a reference to revised words follows them after ${action} all; the others keep theirs`, async () => {
    const bytes = await contract()
    await open(bytes)
    if (action === 'reject') { await f9(); must((await save()).words.includes('引用总价：200万元'), 'F9 gives the words as revised') }
    must((await call('resolve_all_revisions', { action })).success, 'not resolved')
    const { words } = await save()
    must(words.includes(`合同总价：${price}。`), 'price ' + words)
    same(words.filter(w => /^(?:引用|手打)/.test(w)).map(w => w.split('：')[1]), [price, ...(action === 'accept' ? ['6.2', '附件1'] : ['第六条 付款', '附件一'])], 'references')
  })

  // ---- what is on screen after opening ----
  await check('an opened file shows the words it has', async () => {
    await open(await docx(p(named(2, '_Ref200', text('第六条 付款'))) + p(text('手打编号：') + field(' REF _Ref200 \\h ', '6.2')) + p(text('目标已删：') + field(' REF _Ref999 \\h ', '7.1')) + p(text('章：') + field('STYLEREF 9', '第一章')) + p(text('图') + field(' SEQ 图 ', '8'))))
    await call('get_ui_state')
    const seen = JSON.stringify(await call('get_document_text', {}))
    for (const words of ['手打编号：6.2', '目标已删：7.1', '章：第一章', '图8']) must(seen.includes(words), words + ' in ' + seen)
  })

  // ---- M4: what the opened file already had never stops a save ----
  const legal = {
    'the outer code starts with a field': p(text('标题：') + mark('begin') + field(' QUOTE &quot;TITLE&quot; ', 'TITLE') + mark('separate') + text('原合同标题') + mark('end')),
    'a link an earlier version damaged': p(`<w:hyperlink w:anchor="here">${mark('begin') + text('页条款目录链接') + code(' PAGE ') + mark('separate') + text('1') + mark('end')}</w:hyperlink>`),
    'a link that starts with a field in a field': p(`<w:hyperlink w:anchor="here">${mark('begin') + field(' QUOTE &quot;TITLE&quot; ', 'TITLE') + mark('separate') + text('原标题') + mark('end') + text('条')}</w:hyperlink>`),
    'words in the code, no result': p(text('按钮：') + mark('begin') + code(' MACROBUTTON NoMacro ') + text('双击此处填写') + mark('end')),
    'a formula in the code': p(text('公式：') + mark('begin') + code(' IF 1 = 1 &quot;') + '<m:oMath><m:r><m:t>x+1</m:t></m:r></m:oMath>' + code('&quot; &quot;0&quot; ') + mark('separate') + text('原结果') + mark('end')),
  }
  for (const [name, body] of Object.entries(legal)) await check('a file that came this way can be saved: ' + name, async () => {
    const bytes = await docx(body + other), before = await read(bytes)
    await open(bytes)
    await change('别的段落', '改过的段落')
    const after = await save()
    // Words an earlier version left in a code are gone once the engine has read the file (v0.99.0 too): nothing to compare.
    must(after.words.includes('改过的段落') && (name.includes('damaged') || after.words[0].startsWith(before.words[0])), 'words ' + after.words)
  })

  // ---- a link that starts with its page number, then a floating shape ----
  await check('a floating shape after the page number in a link: words and shape are saved', async () => {
    const box = '<a:off x="0" y="0"/><a:ext cx="360000" cy="360000"/>'
    const shape = run(`<mc:AlternateContent xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006"><mc:Choice xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape" Requires="wps"><w:drawing><wp:anchor xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" distT="0" distB="0" distL="0" distR="0" simplePos="0" relativeHeight="2" behindDoc="0" locked="0" layoutInCell="1" allowOverlap="1"><wp:simplePos x="0" y="0"/><wp:positionH relativeFrom="column"><wp:posOffset>900000</wp:posOffset></wp:positionH><wp:positionV relativeFrom="paragraph"><wp:posOffset>300000</wp:posOffset></wp:positionV><wp:extent cx="360000" cy="360000"/><wp:wrapSquare wrapText="bothSides"/><wp:docPr id="7" name="s"/><a:graphic xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><a:graphicData uri="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"><wps:wsp><wps:cNvSpPr/><wps:spPr><a:xfrm>${box}</a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></wps:spPr><wps:bodyPr/></wps:wsp></a:graphicData></a:graphic></wp:anchor></w:drawing></mc:Choice></mc:AlternateContent>`)
    const bytes = await docx(p(text('前文')) + p(`<w:hyperlink w:anchor="here"><w:fldSimple w:instr=" PAGE ">${text('1')}</w:fldSimple>${shape}${text('页条款')}</w:hyperlink>`) + other), before = await read(bytes)
    await open(bytes)
    await change('别的段落', '改过的段落')
    const after = await save()
    same(after.words, before.words.map(w => w.replace('别的', '改过的')), 'words')
    same((after.xml.match(/<wp:anchor/g) || []).length, 1, 'shapes')
  })
} finally { await browser.close(); server.close() }
console.log(failed ? failed + ' failed' : 'all passed')
process.exit(failed ? 1 : 0)
