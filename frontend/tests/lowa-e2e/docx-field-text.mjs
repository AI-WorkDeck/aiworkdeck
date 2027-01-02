// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Word fields in the real engine, opened and saved the way the product does it (dev-board#3118):
// no mark of ours stays in a saved file, F9 is one undo step, a reference follows its target when
// all revisions are resolved, and what the opened file already had never stops a save.
//   npm run build:zetaoffice && LOWA_ENGINE_DIR=... npm run test:lowa-field-text [-- --only <words>]
import fs from 'node:fs'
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

async function docx(body, { header, footer, comments } = {}) {
  const zip = new JSZip(), parts = [['header1', 'header', header], ['footer1', 'footer', footer], ['comments', 'comments', comments]].filter(part => part[2])
  zip.file('[Content_Types].xml', `<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="${MIME}document.main+xml"/>${parts.map(([name, kind]) => `<Override PartName="/word/${name}.xml" ContentType="${MIME}${kind}+xml"/>`).join('')}</Types>`)
  const relations = items => `<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${items.map(([id, type, target]) => `<Relationship Id="${id}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/${type}" Target="${target}"/>`).join('')}</Relationships>`
  zip.file('_rels/.rels', relations([['rId1', 'officeDocument', 'word/document.xml']]))
  zip.file('word/_rels/document.xml.rels', relations(parts.map(([name, kind]) => [name, kind, name + '.xml'])))
  const root = { header: 'hdr', footer: 'ftr', comments: 'comments' }
  for (const [name, kind, xml] of parts) zip.file(`word/${name}.xml`, `<?xml version="1.0" encoding="UTF-8"?><w:${root[kind]} ${NS}>${xml}</w:${root[kind]}>`)
  zip.file('word/document.xml', `<?xml version="1.0" encoding="UTF-8"?><w:document ${NS}><w:body>${body}<w:sectPr>${parts.filter(([, kind]) => kind !== 'comments').map(([name, kind]) => `<w:${kind}Reference w:type="default" r:id="${name}"/>`).join('')}<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/></w:sectPr></w:body></w:document>`)
  return zip.generateAsync({ type: 'uint8array' })
}

// Every story of a saved file: its words by paragraph, the deleted ones, and the code of every field, spaces trimmed.
async function read(bytes) {
  const zip = await JSZip.loadAsync(bytes), out = { bytes, words: [], deleted: '', codes: [], xml: '' }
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

// The product has no command of its own that updates a table of contents: the native menu does it. A test asks the engine.
const updateIndex = `update_index(q) {
  const cursor = ctrl.getViewCursor(), text = xModel.getText();
  if (q.take) { cursor.gotoRange(text.getStart(), false); cursor.gotoRange(text.getEnd(), true); globalThis.taken = ctrl.getTransferable(); return { success: true } }
  if (q.put) { if (q.over) { cursor.gotoRange(text.getStart(), false); cursor.gotoRange(text.getEnd(), true) } else cursor.gotoEnd(false); ctrl.insertTransferable(globalThis.taken); return { success: true } }
  const lists = xModel.getDocumentIndexes(), all = Array.from({ length: lists.getCount() }, (_, i) => lists.getByIndex(i));
  const index = q.without ? all.find(one => !one.getAnchor().getString().includes(q.without)) : all[0];
  if (q.cut) { const entries = index.getAnchor().createEnumeration(); while (entries.hasMoreElements()) { const entry = entries.nextElement(); if (entry.getString().includes(q.cut)) { const line = entry.getText().createTextCursorByRange(entry.getStart()); line.gotoRange(entries.nextElement().getStart(), true); line.setString(''); return { success: true, text: index.getAnchor().getString() } } } return { success: false } }
  if (q.remove) { index.dispose(); return { success: true } } if (q.level) index.setPropertyValue('Level', shortAny(q.level)); index.update(); return { success: true, text: index.getAnchor().getString() }; },`
const server = await startServer({ patchServed: (url, body) => url.endsWith('/office_thread.js') ? Buffer.from(body.toString().replace('const EXEC = {', 'const EXEC = {\n' + updateIndex))
  : /^\/assets\/editor-.*\.js$/.test(url) ? Buffer.from(body.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"update_index"')) : body }), browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  let page = await openEditor(browser, { clipboard: false })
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
    found = new Map()
    const opening = {}, held = await holdFields(bytes, opening)
    must((await call('load_document', { name: 't.docx', bytes: held, authorName: '乙', ...opening })).success, 'not opened')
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
  // As a person does it: by the time of the key press the focus has gone from the canvas to the input box.
  const wait = ms => new Promise(r => setTimeout(r, ms))
  const input = () => page.waitForFunction(() => document.activeElement?.tagName === 'INPUT', { timeout: 5000 })
  // Finding words puts bookmarks in the document, an undo step each: a test that counts its steps finds them first.
  let found = new Map()
  const find = async words => {
    if (!found.has(words)) found.set(words, (await call('find_text_locations', { keyword: words })).matches?.[0]?.anchorId)
    return found.get(words)
  }
  const select = words => async () => must((await call('set_selection', { anchor: await find(words) })).success, 'not selected: ' + words)
  // A mouse click right behind the words. The caret the engine reports can be some pixels off the screen (its own
  // toolbars): the click is repeated by as much as it missed.
  let clicked = null
  const behind = words => async () => {
    let x = 0, y = 0, before = ''
    for (let i = 0; i < 6; i++) {
      await select(words)()
      await wait(600) // or the next click counts as a double click
      const seen = await call('get_cursor_rect', { selectionRects: true }), goal = seen.selectionRects?.end || seen.nativeCaret
      const at = await page.evaluate((c, x, y) => {
        const r = document.querySelector('#qtcanvas').getBoundingClientRect(), s = r.width / c.frameWidth
        return { x: r.left + x * s, y: r.top + Math.max(0, r.height - c.frameHeight * s) + y * s }
      }, goal, goal.x + x, goal.y + goal.height / 2 + y)
      await page.mouse.click(at.x, at.y)
      clicked = at
      await wait(300)
      const caret = (await call('get_cursor_rect')).nativeCaret, dx = goal.x - caret.x, dy = goal.y - caret.y
      before = (await call('get_cursor_context', { radius: 20 })).before
      if (Math.abs(dx) < 2 && Math.abs(dy) < 2 && (!before || before.endsWith(words) || before.endsWith('\n'))) return // a result in a cell is not in `before`
      if (Math.abs(dy) < 2) x += dx // on another line dx says nothing
      y += dy
    }
    throw new Error(`no click behind ${words}, the last one came behind ${before}`)
  }
  const press = async (...keys) => { await input(); await wait(300); for (const key of keys) { await page.keyboard.down(key) } for (const key of keys.reverse()) await page.keyboard.up(key); await wait(300) }
  // `place` puts the caret or the selection where F9 is to work.
  const f9 = async place => {
    await page.click('#qtcanvas')
    await input()
    await place()
    await input()
    await wait(600)
    await page.keyboard.press('F9')
    await wait(800)
    await call('get_ui_state')
  }
  const all = async () => { await behind('别的')(); must((await call('ui_command', { name: 'select_all' })).success, 'not all selected') }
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
    'table formula': [table([...amounts, [text('合计'), field('=SUM(ABOVE)', '301')]]) + other],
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
    await f9(behind('301'))
    must((await save()).words.includes('700'), 'the sum is not 700')
  })

  await check('F9 with the focus on the canvas, right after the click, updates too', async () => {
    await open(await docx(written['table formula'][0]))
    await change('100', '500')
    await behind('301')()
    await page.focus('#qtcanvas')
    await page.keyboard.press('F9')
    await new Promise(r => setTimeout(r, 800))
    must((await save()).words.includes('700'), 'the sum is not 700')
  })
  await check('F9 in the margin view of revisions updates, and the view stays', async () => {
    await open(await docx(written['table formula'][0]))
    await change('100', '500')
    must((await call('set_revision_view', { mode: 'margin' })).mode === 'margin', 'no margin view')
    await f9(behind('301'))
    must((await save()).words.includes('700'), 'the sum is not 700')
  })

  // ---- M2: F9 is one undo step ----
  await check('one undo takes back one F9, one redo brings it again', async () => {
    await open(await docx(table([...amounts, [text('合计'), field(' =SUM(ABOVE) ', '300')]]) + p(text('间隔')) + table([[text('丙'), text('1')], [text('合计'), field(' =SUM(ABOVE) ', '9')]]) + other))
    await find('别的')
    await change('100', '500')
    const sums = async () => { const { words } = await save(); return [words[1], words[5], words[9 + 1]] }
    same(await sums(), ['500', '300', '9'], 'before F9')
    await f9(all)
    same(await sums(), ['500', '700', '1'], 'after F9')
    await call('undo')
    same(await sums(), ['500', '300', '9'], 'after one undo')
    await call('redo')
    same(await sums(), ['500', '700', '1'], 'after one redo')
    await call('undo')
    await call('undo')
    same(await sums(), ['100', '300', '9'], 'after two undos')
  })

  // ---- F9 is for the place of the caret or the selection, as in Word ----
  const mixed = () => docx(
    table([[text('甲'), text('100')], [text('乙'), text('200')], [text('合计'), field(' =SUM(ABOVE) ', '300')], [text('平均'), field(' =AVERAGE(B1:B2) ', '150')]]) +
    p(text('签订日期：') + field(' DATE \\@ &quot;yyyy&quot; ', '2019')) +
    p(named(2, '_Ref200', text('第六条 付款'))) +
    p(text('手打编号：') + field(' REF _Ref200 \\h ', '6.2') + text('；')) +
    p(text('再次引用：') + field(' REF _Ref200 \\h ', '6.3') + text('；')) +
    p(text('图') + field(' SEQ 图 \\* ARABIC ', '8') + text('示意')) +
    table([[text('丙'), text('1')], [text('小计'), field(' =SUM(ABOVE) ', '9')]]) + other)
  const year = String(new Date().getFullYear())
  // [what is selected, the words that change: from, to]
  const places = {
    'the caret in a sum': [behind('300'), [['300', '700']]],
    'the caret in the words before a date': [behind('签订'), []],
    'the caret before a date': [behind('签订日期：'), [['签订日期：2019', '签订日期：' + year]]],
    'the caret before a reference': [behind('手打编号：'), [['手打编号：6.2；', '手打编号：第六条 付款；']]],
    'the caret in plain words': [behind('别的'), []],
    'the caret in another cell of the table': [behind('平均'), []],
    'two cells of a table': [async () => { await behind('300')(); await press('Shift', 'ArrowDown') }, [['300', '700'], ['150', '350']]],
    'words without a field': [select('签订日期'), []],
    'words with a date in them': [async () => { await behind('签')(); for (let i = 0; i < 6; i++) await press('Shift', 'ArrowRight') }, [['签订日期：2019', '签订日期：' + year]]],
    'the caret before the number of a figure': [behind('图'), [['图8示意', '图1示意']]],
    'everything': [all, [['300', '700'], ['150', '350'], ['签订日期：2019', '签订日期：' + year], ['手打编号：6.2；', '手打编号：第六条 付款；'], ['再次引用：6.3；', '再次引用：第六条 付款；'], ['图8示意', '图1示意'], ['9', '1']]],
  }
  for (const [name, [place, changes]] of Object.entries(places)) await check('F9 updates only what is at the place: ' + name, async () => {
    const bytes = await mixed(), edited = (await read(bytes)).words.map(w => w === '100' ? '500' : w)
    await open(bytes)
    await change('100', '500')
    same((await save()).words, edited, 'before F9')
    await f9(place)
    const expected = edited.map(w => changes.find(([from]) => from === w)?.[1] ?? w)
    const { words } = await save()
    same(words, expected, 'after F9')
    if (changes.length) {
      await call('undo')
      same((await save()).words, edited, 'after one undo')
      await call('redo')
      same((await save()).words, expected, 'after one redo')
    }
    // Saved, closed and opened again: the new words are there, and nothing moves by itself.
    const saved = await call('export_document', { name: 't.docx', fileType: 'docx' })
    const file = (await guardDocxExport(saved, { baseline, log() {} })).bytes
    await open(file)
    await call('get_ui_state')
    same((await save()).words, expected, 'after it was opened again')
  })
  await check('F9 on numbers of figures and tables: one without a switch is counted like the others', async () => {
    const number = (label, code, was, words) => p(text(label) + field(code, was) + text(words))
    await open(await docx(number('图', ' SEQ 图 \\* ARABIC ', '8', '甲') + number('图', ' SEQ 图 ', '9', '乙') + number('图', ' SEQ 图 \\* ARABIC ', '9', '丙') + number('表', 'SEQ 表', '7', '丁') + other))
    await f9(all)
    same((await save()).words, ['图1甲', '图2乙', '图3丙', '表1丁', '别的段落'], 'numbers')
  })
  // The words of real Word: it counts the figures of a chapter from 1, Chinese numerals and a name however it is
  // written. The engine does not, so these keep what the file shows, and what it can count is counted.
  const numbered = (label, code, was, words = '。') => p(text(label) + field(code, was) + text(words))
  const chapter = words => p('<w:pPr><w:outlineLvl w:val="0"/></w:pPr>' + text(words))
  for (const figure of ['图', 'Figure']) {
    const plain = ` SEQ ${figure} \\* ARABIC `, anew = plain + '\\s 1 ', annex = ' SEQ 附件 \\* ARABIC ', table = ' SEQ Table \\* ARABIC '
    const series = {
      'of chapters': [chapter('第一章') + numbered('图1-', anew, '1') + chapter('第二章') + numbered('图2-', anew, '1') + numbered('图2-', anew, '2') + chapter('第三章') + numbered('图3-', anew, '1')],
      'not of chapters': [numbered('图', plain, '7') + numbered('图', plain, '8') + numbered('图', plain, '9'), ['图1。', '图2。', '图3。']],
      'of both kinds in one file': [chapter('第一章') + numbered('图1-', anew, '1') + numbered('表', table, '7') + chapter('第二章') + numbered('图2-', anew, '1') + numbered('图2-', anew, '2') + numbered('表', table, '7') + numbered('附件', annex, '7'),
        ['第一章', '图1-1。', '表1。', '第二章', '图2-1。', '图2-2。', '表2。', '附件1。']],
      'in Chinese numerals': [numbered('图', ` SEQ ${figure} \\* CHINESENUM3 `, '一') + numbered('图', ` SEQ ${figure} \\* CHINESENUM3 `, '二')],
      'with a name written in two ways': [numbered('图', plain, '1') + numbered('图', ` SEQ "${figure}" \\* ARABIC `, '2')],
      'with a quoted name': [numbered('图', ` SEQ "${figure}" \\* ARABIC `, '7') + numbered('图', ` SEQ "${figure}" \\* ARABIC `, '8') + numbered('图', ` SEQ "${figure}" \\* ARABIC `, '9')],
      'with a bookmark behind the name': [numbered('图', plain, '7') + numbered('图', plain, '8') + numbered('图', ` SEQ ${figure} _RefA \\* ARABIC `, '7')],
      'that begin with 5': [numbered('图', ` SEQ ${figure} \\r 5 `, '9') + numbered('图', plain, '9'), ['图5。', '图6。']],
      'that begin with 5, one of them of chapters': [numbered('图', ` SEQ ${figure} \\r 5 `, '9') + numbered('图', anew, '9')],
    }
    for (const [name, [body, updated]] of Object.entries(series)) await check(`F9 on numbers ${name}, ${figure}`, async () => {
      const bytes = await docx(body + other), file = await read(bytes), words = updated ? [...updated, '别的段落'] : file.words
      await open(bytes)
      await f9(all)
      const saved = await save()
      same(saved.words, words, 'after F9')
      same(saved.codes, file.codes, 'codes')
      if (!updated) return
      await call('undo')
      same((await save()).words, file.words, 'after one undo')
      await call('redo')
      same((await save()).words, words, 'after one redo')
    })
  }
  // A reference shows the words of its bookmark: with a number in it that stays, it stays too, as one to that reference does.
  const ofChapter = ' SEQ 图 \\* ARABIC \\s 1 ', figureAt = (id, name, label, was, words = '') => p(named(id, name, text(label) + field(ofChapter, was) + text(words)))
  const chapters = () => docx(chapter('第一章') + figureAt(11, '_RefA', '图1-', '1') + chapter('第二章') + figureAt(12, '_RefB', '图2-', '1') + chapter('第三章') + figureAt(13, '_RefC', '图3-', '1') +
    p(named(14, '_RefT', text('表') + field(' SEQ 表 \\* ARABIC ', '7'))) + p(text('图3-') + field(ofChapter, '2') + named(15, '_RefW', text('付款'))) +
    p(named(16, '_RefR', text('见二：') + field(' REF _RefB \\h ', '图2-1')) + text('；')) + p(text('见三：') + field(' REF _RefC \\h ', '图3-1') + text('；')) + p(text('转引：') + field(' REF _RefR \\h ', '见二：图2-1') + text('；')) +
    p(text('见表：') + field(' REF _RefT \\h ', '表7') + text('；')) + p(text('见文：') + field(' REF _RefW \\h ', '旧') + text('；')) + p(text('页码：') + field(' PAGEREF _RefC \\h ', '9') + text('；')) + other)
  await check('F9 on references to numbers of chapters', async () => {
    const bytes = await chapters(), file = await read(bytes)
    const news = file.words.map(w => ({ '表7': '表1', '见表：表7；': '见表：表1；', '见文：旧；': '见文：付款；', '页码：9；': '页码：1；' })[w] || w)
    await open(bytes)
    await f9(all)
    same((await save()).words, news, 'after F9')
    await call('undo')
    same((await save()).words, file.words, 'after one undo')
    await call('redo')
    same((await save()).words, news, 'after one redo')
  })
  await check('F9 behind one reference to a number of a chapter', async () => {
    const bytes = await chapters(), file = await read(bytes)
    await open(bytes)
    for (const words of ['见二：', '转引：', '见三：']) await f9(async () => { await select(words)(); must((await call('collapse_selection', { to: 'end' })).success, 'no caret') })
    same((await save()).words, file.words, 'after F9')
  })
  for (const action of ['accept', 'reject']) await check(`references to numbers of chapters after ${action}ing all revisions`, async () => {
    const see = (name, was) => p(text('见：') + field(` REF ${name} \\h `, was) + text('；'))
    await open(await docx(chapter('第一章') + p(del(21, text('图1-') + field(ofChapter, '1') + text('删'))) + figureAt(11, '_RefA', '图1-', '2', '存') +
      chapter('第二章') + p(named(12, '_RefB', text('图2-') + field(ofChapter, '1') + del(22, text('旧')) + ins(23, text('新')))) + p(named(13, '_RefW', del(24, text('甲')) + ins(25, text('乙')) + text('款'))) +
      see('_RefA', '图1-2存') + see('_RefB', '图2-1旧') + see('_RefW', '甲款') + other))
    must((await call('resolve_all_revisions', { action })).success, 'not done')
    const accepted = action === 'accept'
    same((await save()).words, ['第一章', ...(accepted ? [] : ['图1-1删']), '图1-2存', '第二章', accepted ? '图2-1新' : '图2-1旧', accepted ? '乙款' : '甲款', '见：图1-2存；', accepted ? '见：图2-1新；' : '见：图2-1旧；', accepted ? '见：乙款；' : '见：甲款；', '别的段落'], 'words')
  })
  await check('accepting all revisions leaves numbers of chapters alone', async () => {
    const code = ' SEQ 图 \\* ARABIC \\s 1 ', gone = `<w:p><w:del w:id="9" w:author="甲" w:date="2026-01-01T00:00:00Z">${field(code, '1').replace(/<(\/?)w:t(?=[ >])/g, '<$1w:delText').replace(/instrText/g, 'delInstrText')}</w:del>${text('删')}</w:p>`
    await open(await docx(gone + numbered('图1-', code, '2', '乙') + numbered('图2-', code, '1', '丙') + other))
    must((await call('resolve_all_revisions', { action: 'accept' })).success, 'not accepted')
    same((await save()).words, ['删', '图1-2乙', '图2-1丙', '别的段落'], 'words')
  })
  await check('F9 in a document that is only for reading changes nothing', async () => {
    const bytes = await mixed()
    must((await call('load_document', { name: 't.dotx', bytes: await holdFields(bytes) })).readOnlyReason, 'not read-only')
    must((await call('ui_command', { name: 'update_fields' })).code === 'FORMAT_READ_ONLY', 'not refused')
    await page.focus('#qtcanvas')
    await call('ui_command', { name: 'select_all' })
    await page.keyboard.press('F9')
    await wait(800)
    must(JSON.stringify(await call('get_document_text', {})).includes('签订日期：2019'), 'the date has changed')
  })
  for (const type of ['xlsx', 'pptx']) await check('F9 does nothing in ' + type, async () => {
    const blank = fs.readFileSync(new URL(`../../../backend/src/main/resources/new-document/blank-${type === 'xlsx' ? 'a4' : '16x9'}.${type}`, import.meta.url))
    must((await call('load_document', { name: 't.' + type, bytes: blank })).success, 'not opened')
    must((await call('ui_command', { name: 'update_fields' })).skipped, 'not skipped')
  })
  await check('F9 on one reference after another: every undo takes back its own', async () => {
    await open(await mixed())
    await find('手打编号：')
    await find('再次引用：')
    const refs = async () => (await save()).words.filter(w => /引用|手打/.test(w)).map(w => w.split('：')[1])
    await f9(behind('手打编号：'))
    await f9(behind('再次引用：'))
    same(await refs(), ['第六条 付款；', '第六条 付款；'], 'after two F9')
    await call('undo')
    same(await refs(), ['第六条 付款；', '6.3；'], 'after one undo')
    await call('undo')
    same(await refs(), ['6.2；', '6.3；'], 'after two undos')
    await call('redo')
    same(await refs(), ['第六条 付款；', '6.3；'], 'after one redo')
  })

  await check('a save leaves what was undone ready for redo, with references in the file', async () => {
    await open(await mixed())
    await change('100', '500')
    await call('undo')
    must((await save()).words.includes('100'), 'not undone')
    must((await call('redo')).success, 'nothing to redo')
    must((await save()).words.includes('500'), 'not redone')
  })

  // Finding words leaves bookmarks, and a save with those in the file locks the undo list anyway: so the place is
  // clicked in a file opened anew.
  for (const [what, words, old] of [['table formula', '301', '301'], ['date', '签订日期：', '签订日期：2019'], ['reference', '手打编号：', '手打编号：6.2']]) await check(`a save after undoing F9 leaves the update ready for redo: ${what}`, async () => {
    const bytes = await docx(table([[text('甲'), text('100')], [text('乙'), text('200')], [text('合计'), field(' =SUM(ABOVE) ', '301')]]) +
      p(text('签订日期：') + field(' DATE \\@ &quot;yyyy&quot; ', '2019')) + p(named(2, '_Ref200', text('第六条'))) + p(text('手打编号：') + field(' REF _Ref200 \\h ', '6.2')) + other)
    await open(bytes)
    await behind(words)()
    const at = clicked
    await open(bytes)
    await wait(1000)
    await f9(() => page.mouse.click(at.x + (what === 'table formula' ? 15 : 0), at.y)) // in the number, not on the edge of its cell
    const updated = (await save()).words
    must(!updated.includes(old), 'not updated')
    await call('undo')
    for (let i = 0; i < 3; i++) must((await save()).words.includes(old), 'not undone')
    must((await call('redo')).success, 'nothing to redo')
    same((await save()).words, updated, 'after redo')
    await call('undo')
    must((await save()).words.includes(old), 'not undone again')
    must(!(await call('undo')).success, 'a save has added an undo step')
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
    if (action === 'reject') { await f9(all); must((await save()).words.includes('引用总价：200万元'), 'F9 gives the words as revised') }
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
  // ---- fields without a stored result, and locked ones ----
  // Word 16 writes an enclosed character without a result at all, the other equations and SYMBOL with an empty one.
  const bare = (...codes) => mark('begin') + codes.map(code).join('') + mark('end')
  const empty = (...codes) => mark('begin') + codes.map(code).join('') + mark('separate') + mark('end')
  const locked = (instruction, result) => field(instruction, result).replace('w:fldCharType="begin"', '$& w:fldLock="true"')
  const circled = bare(' eq \\o\\ac(', '○', ',', '甲', ')')
  const silent = [
    p(text('带圈') + circled + text('之后')),
    p(text('分数') + empty(' EQ \\f(1,2) ') + text('根号') + empty(' EQ \\r(3,x) ') + text('方框') + empty(' EQ \\x(', '方框', ') ') + text('之后')),
    p(text('符号') + empty(' SYMBOL 94 \\f &quot;Symbol&quot; ') + text('之后')),
    p(text('锁定') + locked(' DATE \\@ &quot;yyyy-M-d&quot; ', '2019-3-4') + text('之后')),
    p(text('其他') + bare(' AUTONUM ') + bare(' IF 1 = 1 &quot;是&quot; &quot;否&quot; ') + bare(' MERGEREC ') + bare(' NEXT ') + text('之后')),
  ].join('')
  const kinds = file => [...file.xml.matchAll(/w:fldCharType="(\w+)"/g)].map(m => m[1]).join(' ')
  const locks = file => (file.xml.match(/w:fldLock="(?:true|1)"/g) || []).length
  const asOpened = (after, before, step) => {
    same([...new Set(after.words)], before.words.map(w => w.replace('别的', '改过的')), 'words ' + step)
    same([...new Set(after.codes)], [...new Set(before.codes)], 'codes ' + step)
    same(locks(after), locks(before), 'locks ' + step)
    must(!/ADDIN\s*awd/.test(after.xml), 'mark left ' + step)
  }
  await check('fields without a stored result and locked ones are shown and saved as they were', async () => {
    const bytes = await docx(silent + other), before = await read(bytes)
    await open(bytes)
    const seen = JSON.stringify(await call('get_document_text', {}))
    for (const words of ['带圈○甲之后', '分数1/2', '3√x', '方框方框', '2019-3-4']) must(seen.includes(words), words + ' in ' + seen)
    await change('别的段落', '改过的段落')
    const saved = await save()
    asOpened(saved, before, 'after a save')
    same(kinds(saved), kinds(before), 'no result added')
    await open(saved.bytes)
    asOpened(await save(), await read(saved.bytes), 'after a second save')
  })
  await check('fields without a stored result and locked ones in a header', async () => {
    const bytes = await docx(other, { header: p(text('页眉') + circled + locked(' DATE \\@ &quot;yyyy&quot; ', '2019') + text('之后')) }), before = await read(bytes)
    await open(bytes)
    await change('别的段落', '改过的段落')
    const saved = await save()
    same([...new Set(saved.words)], before.words.map(w => w.replace('别的', '改过的')), 'words')
    same([...new Set(saved.codes)], [...new Set(before.codes)], 'codes')
    must(locks(saved) >= 1, 'lock lost')
  })
  await check('F9 on everything leaves equations and locked fields as they were', async () => {
    const bytes = await docx(silent + p(text('手填') + field(' DATE \\@ &quot;yyyy&quot; ', '2018')) + other), before = await read(bytes)
    await open(bytes)
    await f9(all)
    const saved = await save()
    same(saved.words.slice(0, 5), before.words.slice(0, 5), 'words')
    must(!saved.words.includes('手填2018'), 'the date without a lock is not updated')
    same(kinds(saved), kinds(before), 'no result added')
    same(locks(saved), locks(before), 'locks')
  })
  await check('an equation deleted with revisions on is saved as deleted, and comes back when that is rejected', async () => {
    const bytes = await docx(silent + other), before = await read(bytes)
    await open(bytes)
    must((await call('set_track_changes', { on: true })).success, 'revisions not on')
    await behind('别的')() // the keyboard goes to the document
    await select('带圈')() // the engine's search does not run across a field: the line is selected with the keyboard
    await input()
    await page.keyboard.press('Home')
    await page.keyboard.down('Shift')
    await page.keyboard.press('End')
    await page.keyboard.up('Shift')
    await page.keyboard.press('Delete')
    await wait(800)
    const gone = await save()
    must(/<w:delInstrText[^>]*> ?eq /.test(gone.xml), 'the deleted code is not in the file: ' + gone.xml.slice(0, 1500))
    must(gone.deleted.includes('之后'), 'deleted ' + gone.deleted)
    must((await call('resolve_all_revisions', { action: 'reject' })).success, 'not rejected')
    const back = await save()
    same(back.words, before.words, 'words')
    same(back.codes, before.codes, 'codes')
  })
  // Marks, codes, words and what encloses them, one line for each paragraph. Neighbours of the same kind count as one, an empty simple field as its marks.
  const shape = xml => [...xml.matchAll(/<w:p[ >][\s\S]*?<\/w:p>/g)].map(([paragraph]) => {
    let line = ''
    const spelled = paragraph.replace(/<w:fldSimple[^>]*?w:instr="([^"]*)"[^>]*?(?:\/>|><\/w:fldSimple>)/g, (all, c) => bare(c))
    for (const [, close, name, attributes, empty, words] of spelled.matchAll(/<(\/?)w:(hyperlink|ins|del|fldChar|t|delText|instrText|delInstrText|sym)\b([^>]*?)(\/?)>([^<]*)/g)) {
      if (name === 'fldChar') { if (!close) line += `{${attributes.match(/fldCharType="(\w+)"/)[1]}}` }
      else if (name === 'sym') line += '{sym}'
      else if (/^(?:hyperlink|ins|del)$/.test(name)) line += close ? `</${name}>` : empty ? '' : `<${name}>`
      else if (!close && words) line += /nstr/.test(name) ? `[${words.replace(/&quot;/g, '"').trim()}]` : words
    }
    return line.replace(/<\/(ins|del)><\1>/g, '').replaceAll('][', '')
  }).filter(Boolean)
  const EQ = ' EQ \\f(1,2) ', SYMBOL = ' SYMBOL 94 \\f &quot;Symbol&quot; '
  const link = xml => `<w:hyperlink w:anchor="_R5">${xml}</w:hyperlink>`, simple = (c, rest = '/>') => `<w:fldSimple w:instr="${c}"${rest}`
  const target = p(named(90, '_R5', text('链接目标')))
  const twice = async (body, step) => {
    const bytes = await docx(target + body + other), before = await read(bytes), expected = shape(before.xml).map(line => line.replace('别的', '<ins>改过</ins><del>别</del>的'))
    await open(bytes)
    await change('别的段落', '改过的段落')
    let saved = await save()
    same(shape(saved.xml), expected, step + ' after a save')
    must(!/ADDIN\s*awd|\u2060/.test(saved.xml), 'mark left')
    await open(saved.bytes)
    saved = await save()
    same(shape(saved.xml), expected, step + ' after a second save')
  }
  await check('a section number that opens a link is saved twice', () => twice(p(link(field(' SECTION ', '1') + text('条'))), 'section'))
  const groups = {
    'in a link': [link(empty(EQ) + text('条')), link(bare(EQ) + text('条')), link(text('第') + empty(EQ) + text('条')), link(text('第') + empty(EQ)), link(empty(EQ)), link(empty(SYMBOL) + text('条')), link(empty(EQ) + empty(EQ) + text('条'))],
    'in a link, with other codes': [link(bare(' AUTONUM ') + text('条')), link(text('第') + bare(' MERGEREC ') + text('条'))],
    'in a deletion': [del(1, empty(EQ)), del(2, text('甲') + bare(EQ) + text('乙')), del(3, empty(SYMBOL)), del(4, text('甲') + empty(SYMBOL) + text('乙')), link(del(5, empty(EQ) + text('条'))), del(6, bare(' MERGEREC ')), del(7, text('甲') + bare(' AUTONUM ') + text('乙'))],
    'in an insertion': [ins(8, empty(EQ)), ins(9, text('甲') + bare(EQ) + text('乙')), ins(10, bare(' MERGEREC ')), ins(11, text('甲') + bare(' AUTONUM ') + text('乙')), ins(12, empty(SYMBOL)), link(ins(13, empty(EQ) + text('条')))],
    'as one element': [simple(EQ), simple(EQ, '></w:fldSimple>'), simple(SYMBOL), simple(' MERGEREC '), simple(' AUTONUM '), simple(' SET 甲 乙 ', '></w:fldSimple>')],
    'with other switches': ['SYMBOL 94 \\f &quot;Symbol&quot; \\h', 'SYMBOL 94 \\f &quot;Symbol&quot; \\s 10.5', 'SYMBOL 94 \\f Symbol', 'SYMBOL 94 \\f &quot;Symbol&quot; \\* MERGEFORMAT', 'SYMBOL 9746 \\u', 'SYMBOL 94 \\a'].flatMap(c => [bare(c), empty(c)]),
  }
  for (const [name, bodies] of Object.entries(groups)) await check('fields without a stored result are saved as they were: ' + name, () => twice(bodies.map((xml, i) => p(text(`第${i}行前`) + xml + text('之后'))).join(''), name))
  for (const [kind, change] of [['deletion', del], ['insertion', ins]]) for (const action of ['accept', 'reject']) await check(`fields the file has in a revision: ${action} the ${kind}`, async () => {
    await open(await docx(p(text('前') + change(1, empty(EQ)) + text('后')) + p(text('前') + change(2, text('甲') + bare(EQ) + text('乙')) + text('后')) + p(text('前') + change(3, bare(' MERGEREC ')) + text('后')) + other))
    must((await call('resolve_all_revisions', { action })).success, 'not done')
    const saved = await save()
    same(shape(saved.xml).slice(0, 3), (action === 'accept') === (kind === 'deletion') ? ['前后', '前后', '前后'] : ['前{begin}[EQ \\f(1,2)]{separate}{end}后', '前甲{begin}[EQ \\f(1,2)]{end}乙后', '前{begin}[MERGEREC]{end}后'], action)
    must(!/ADDIN\s*awd|\u2060/.test(saved.xml), 'mark left')
  })
  await check('a comment with fields without a result gets no characters it did not have', async () => {
    const zip = await JSZip.loadAsync(await docx(p('<w:commentRangeStart w:id="1"/>' + text('有批注的字') + '<w:commentRangeEnd w:id="1"/>' + run('<w:commentReference w:id="1"/>')) + other))
    const part = async (name, from, to) => zip.file(name, (await zip.file(name).async('string')).replace(from, to))
    await part('[Content_Types].xml', '</Types>', `<Override PartName="/word/comments.xml" ContentType="${MIME}comments+xml"/></Types>`)
    await part('word/_rels/document.xml.rels', '</Relationships>', '<Relationship Id="rId9" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/comments" Target="comments.xml"/></Relationships>')
    zip.file('word/comments.xml', `<?xml version="1.0" encoding="UTF-8"?><w:comments ${NS}><w:comment ${who(1)}>${p(text('批注前') + circled + empty(EQ) + empty(SYMBOL) + bare(' AUTONUM ') + text('批注后'))}</w:comment></w:comments>`)
    await open(await zip.generateAsync({ type: 'uint8array' }))
    await change('别的段落', '改过的段落')
    const saved = await save(), xml = await (await JSZip.loadAsync(saved.bytes)).file('word/comments.xml').async('string')
    same([...xml.matchAll(/<w:t(?: [^>]*)?>([^<]*)</g)].map(m => m[1]).join(''), '批注前批注后', 'comment')
    must(!/<w:sym\b|ADDIN/.test(xml), 'left in the comment ' + xml.slice(-900))
  })
  // ---- names and index entries, which the engine writes in its own way and in the language of its interface ----
  const entry = c => mark('begin') + code(` ${c} `) + mark('end')
  const captions = [
    p(field('TOC \\c &quot;Figure&quot; \\h', '图一的目录行')), // the switches of a table of figures as the engine orders them: only the name is looked at
    ...['Figure', 'Table', 'Illustration', 'Drawing', 'Text', 'Equation', '图', '图示'].map(name => p(text(name + ' ') + field(`SEQ ${name} \\* ARABIC`, '1') + text(' 图注'))),
    // what else a caption's code can say; Writer drops it, or the name itself when no switch follows
    ...[['SEQ 甲 \\* ARABIC \\s 1', '1'], ['SEQ 甲 \\* ARABIC \\s 1', '2'], ['SEQ 甲 \\r 5', '5'], ['SEQ 乙 \\h', ''], ['SEQ 乙 \\c', '1'], ['SEQ 乙 \\n', '3'],
      ['SEQ 丙 \\* MERGEFORMAT', '1'], ['SEQ 丁 \\* CHINESENUM3', '一'], ['SEQ 戊 \\* roman \\* MERGEFORMAT', 'i'], ['SEQ 己', '1'], ['SEQ &quot;庚&quot;', '1'], ['seq 辛 \\* arabic', '1'], ['SEQ Figure', '2'], ['SEQ Table \\s 1', '1'],
    ].map(([code, shown]) => p(text('编号 ') + field(code, shown) + text(' 其他写法'))),
    p(text('条目') + entry('XE &quot;合同:解除&quot; \\b') + entry('XE &quot;违约&quot; \\i') + entry('XE &quot;管辖&quot; \\t &quot;见仲裁&quot;') + entry('XE &quot;保密&quot;') + entry('TC &quot;附件一&quot; \\f C \\l 2') + entry('TC &quot;附件二&quot;')),
  ].join('') + other
  for (const language of ['zh-CN', 'zh-TW', 'en-US']) await check(`names of numberings and index entries keep the code they have, interface in ${language}`, async () => {
    await page.close()
    page = await openEditor(browser, { clipboard: false, query: 'uilang=' + language })
    const bytes = await docx(captions), before = await read(bytes)
    await open(bytes)
    await change('别的段落', '改过的段落')
    const saved = await save(), words = before.words.map(w => w.replace('别的', '改过的')), codes = file => file.codes.map(c => c.replaceAll('&quot;', '"'))
    same(codes(saved), codes(before), 'codes')
    same(saved.words, words, 'words')
    must(!/_awd|ADDIN awd/.test(saved.xml), 'a mark is left')
    await open(saved.bytes)
    const again = await save()
    same(codes(again), codes(before), 'codes after a second save')
    same(again.words, words, 'words after a second save')
  })
  // ---- page number formats Writer does not have: "- 1 -", Chinese numbers, numbers with the chapter (dev-board#3158) ----
  // A file of sections, each { number: attributes of its w:pgNumType, header, footer: codes }, and what a file has of that.
  const paged = async sections => {
    const zip = await JSZip.loadAsync(await docx('<!--sections-->')), parts = []
    const properties = ({ number, ...own }, i) => {
      const refs = Object.entries(own).map(([kind, codes]) => { parts.push([`${kind}${i + 1}`, kind, codes]); return `<w:${kind}Reference w:type="default" r:id="${kind}${i + 1}"/>` })
      return `<w:sectPr>${refs.join('')}<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/>${number ? `<w:pgNumType ${number}/>` : ''}</w:sectPr>`
    }
    const all = sections.map(properties), edit = async (name, fn) => zip.file(name, fn(await zip.file(name).async('string')))
    await edit('word/document.xml', xml => xml.replace(/<!--sections-->[\s\S]*<\/w:body>/, () => other + all.map((x, i) => i < all.length - 1 ? `<w:p><w:pPr>${x}</w:pPr>${text('第' + (i + 1) + '节')}</w:p>` : p(text('末节')) + x).join('') + '</w:body>'))
    await edit('[Content_Types].xml', xml => xml.replace('</Types>', parts.map(([name, kind]) => `<Override PartName="/word/${name}.xml" ContentType="${MIME}${kind}+xml"/>`).join('') + '</Types>'))
    zip.file('word/_rels/document.xml.rels', `<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${parts.map(([name, kind]) => `<Relationship Id="${name}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/${kind}" Target="${name}.xml"/>`).join('')}</Relationships>`)
    for (const [name, kind, codes] of parts) zip.file(`word/${name}.xml`, `<?xml version="1.0" encoding="UTF-8"?><w:${kind === 'header' ? 'hdr' : 'ftr'} ${NS}>${p(codes.map(c => text(' 第') + field(` ${c} `, '1')).join(''))}</w:${kind === 'header' ? 'hdr' : 'ftr'}>`)
    return zip.generateAsync({ type: 'uint8array' })
  }
  const pagesOf = async bytes => {
    const zip = await JSZip.loadAsync(bytes), names = {}
    for (const [, id, target] of [...(await zip.file('word/_rels/document.xml.rels').async('string')).matchAll(/<Relationship (?=[^>]*\bId="([^"]*)")(?=[^>]*\bTarget="([^"]*)")/g)]) names[id] = target
    const out = [], shown = {}
    for (const [xml] of (await zip.file('word/document.xml').async('string')).matchAll(/<w:sectPr[ >][\s\S]*?<\/w:sectPr>/g)) {
      for (const [ref, kind] of xml.matchAll(/<w:(header|footer)Reference [^>]*>/g)) {
        if (!ref.includes('w:type="default"')) continue
        shown[kind] = [...(await zip.file('word/' + names[ref.match(/r:id="([^"]*)"/)[1]]).async('string')).matchAll(/<w:instrText[^>]*>([^<]*)/g)].map(m => m[1].trim())
      }
      const number = xml.match(/<w:pgNumType[^>]*>/)?.[0] || '', value = name => number.match(new RegExp(` w:${name}="([^"]*)"`))?.[1]
      out.push({ format: value('fmt') || 'decimal', start: value('start'), chapStyle: value('chapStyle'), chapSep: value('chapSep'), ...shown })
    }
    return out
  }
  const files = {
    'in a footer': [{ number: 'w:fmt="numberInDash" w:start="1"', footer: ['PAGE'] }],
    'in the codes of a footer': [{ footer: ['PAGE \\* ArabicDash', 'NUMPAGES \\* CHINESENUM3 \\* MERGEFORMAT', 'PAGE \\* Arabic', 'PAGE \\* ROMAN', 'PAGE'] }],
    'in a header': [{ number: 'w:fmt="chineseCounting"', header: ['PAGE', 'PAGE \\* CHINESENUM3', 'NUMPAGES'] }],
    'in sections': [{ number: 'w:fmt="upperRoman"', footer: ['PAGE'] }, { number: 'w:fmt="numberInDash" w:start="1"', header: ['PAGE \\* Hex'], footer: ['PAGE \\* ArabicDash'] }, { number: 'w:chapStyle="1" w:chapSep="emDash"' }, { number: 'w:fmt="japaneseCounting"', footer: ['PAGE', 'NUMPAGES \\* Upper'] }, {}],
  }
  for (const language of ['zh-CN', 'zh-TW', 'en-US']) {
    await page.close()
    page = await openEditor(browser, { clipboard: false, query: 'uilang=' + language })
    for (const [where, sections] of Object.entries(files)) await check(`page number formats ${where} stay, interface in ${language}`, async () => {
      const bytes = await paged(sections), before = await pagesOf(bytes)
      await open(bytes)
      await change('别的段落', '改过的段落')
      const saved = await save()
      same(await pagesOf(saved.bytes), before, 'page numbers')
      await open(saved.bytes)
      same(await pagesOf((await save()).bytes), before, 'page numbers after a second save')
    })
  }

  // ---- tables of contents: the codes and fields around words that stay ----
  {
    // A document as its words with every field where it stands: {code|result}, <target:link>.
    const shape = async bytes => (await (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')).split('</w:p>').map(paragraph => {
      let out = '', inside = false
      for (const [, kind, code, words, tab, link, close] of paragraph.replace(/<w:pPr>[\s\S]*?<\/w:pPr>/g, '').matchAll(/<w:fldChar\b[^>]*?w:fldCharType="(\w+)"|<w:instrText\b[^>]*>([^<]*)|<w:t(?: [^>]*)?>([^<]*)|<w:(tab)\/>|<w:hyperlink\b[^>]*?w:anchor="([^"]*)"|(<\/w:hyperlink>)/g)) {
        if (kind) { inside = kind === 'begin'; out += { begin: '{', separate: '|', end: '}' }[kind] }
        else if (link !== undefined) out += '<' + link + ':'
        else out += close ? '>' : tab ? '\t' : inside ? code?.replaceAll('&quot;', '"') ?? '' : words ?? ''
      }
      return out.replace(/ *([{|}]) */g, '$1')
    }).filter(Boolean)
    const tab = run('<w:tab/>'), styled = (level, xml) => `<w:p><w:pPr><w:outlineLvl w:val="${level}"/></w:pPr>${xml}</w:p>`
    const link = (target, xml) => `<w:hyperlink w:anchor="${target}" w:history="1">${xml}</w:hyperlink>`, page9 = target => field(` PAGEREF ${target} \\h `, '9')
    const list = (code, entries) => entries.map((entry, i) => p((i ? '' : mark('begin') + code_(code) + mark('separate')) + entry)).join('') + p(mark('end'))
    const code_ = code
    // The paragraph with nothing but the end of the field is gone once the engine has read the file, unless it is in a content control.
    const ended = shapes => shapes.join('\n').replace(/\n}/g, '}').split('\n')
    const headings = styled(0, named(1, '_Toc1', text('第一章 总则'))) + styled(1, named(2, '_Toc2', text('第一条 定义'))) + styled(1, named(3, '_Toc3', text('第二条 价款'))) + other
    const contents = {
      'as Word writes it': list(' TOC \\o &quot;1-3&quot; \\h \\z \\u ', [link('_Toc1', text('第一章 总则') + tab + page9('_Toc1')), link('_Toc2', text('第一条 定义') + tab + page9('_Toc2')), link('_Toc3', text('第二条 价款') + tab + page9('_Toc3'))]),
      'without links': list(' TOC \\o &quot;1-3&quot; ', [text('第一章 总则') + tab + page9('_Toc1'), text('第一条 定义') + tab + page9('_Toc2')]),
      'other levels, some entries without a page': list(' TOC \\o &quot;2-3&quot; \\n &quot;2-2&quot; \\h \\z ', [link('_Toc2', text('第一条 定义')), link('_Toc3', text('第二条 价款') + tab + page9('_Toc3'))]),
      'numbers of chapters': list(' TOC \\o &quot;1-3&quot; \\h \\s chapter \\d &quot;-&quot; ', [link('_Toc1', text('第一章 总则') + tab + field(' SEQ chapter _Toc1 \\* ARABIC ', '1') + text('-') + page9('_Toc1')), link('_Toc2', text('第一条 定义') + tab + field(' SEQ chapter _Toc2 \\* ARABIC ', '1') + text('-') + page9('_Toc2'))]),
      'figures': list(' TOC \\h \\z \\c &quot;图&quot; ', [link('_Toc1', text('图 1 流程') + tab + page9('_Toc1')), link('_Toc2', text('图 2 架构') + tab + page9('_Toc2'))]),
      'index': list(' INDEX \\e &quot; &quot; \\c &quot;2&quot; \\z &quot;2052&quot; ', [text('保密, 3'), text('违约, 5')]),
    }
    await page.close()
    page = await openEditor(browser, { clipboard: false })
    for (const [name, body] of Object.entries(contents)) await check('a table of contents stays as it is: ' + name, async () => {
      const bytes = await docx(body + headings), before = ended(await shape(bytes)).map(w => w.replace('别的', '改过的'))
      await open(bytes)
      await change('别的段落', '改过的段落')
      const saved = await save()
      same(await shape(saved.bytes), before, 'document')
      await open(saved.bytes)
      same(await shape((await save()).bytes), before, 'after a second save')
    })
    // Writer opens these comments without their words.
    const remark = (id, ...lines) => `<w:comment ${who(id)} w:initials="J">${lines.map(line => p(text(line))).join('')}</w:comment>`
    const on = (id, xml) => `<w:commentRangeStart w:id="${id}"/>${xml}<w:commentRangeEnd w:id="${id}"/>${run(`<w:commentReference w:id="${id}"/>`)}`
    const remarks = async bytes => (await (await JSZip.loadAsync(bytes)).file('word/comments.xml').async('string')).split('</w:comment>').slice(0, -1)
      .map(one => [one.match(/w:initials="([^"]*)"/)?.[1], ...one.split('</w:p>').slice(0, -1).map(line => [...line.matchAll(/<w:t(?: [^>]*)?>([^<]*)/g)].map(m => m[1]).join(''))].join('\n')).sort()
    const commented = {
      'in a table of contents': list(' TOC \\o &quot;1-3&quot; \\h \\z ', [link('_Toc1', on(0, text('第一章 总则')) + tab + page9('_Toc1')), on(1, link('_Toc2', text('第一条 定义') + tab + page9('_Toc2'))), link('_Toc3', text('第二条 价款') + tab + page9('_Toc3'))]),
      'in one without links': list(' TOC \\o &quot;1-3&quot; ', [on(0, text('第一章 总则')) + tab + page9('_Toc1'), text('第一条 定义') + tab + page9('_Toc2') + on(1, ''), text('第二条 价款') + tab + page9('_Toc3')]),
      'in an index': list(' INDEX \\e &quot; &quot; ', [on(0, text('保密, 3')), on(1, text('违约, 5')), text('争议, 7')]),
    }
    for (const [name, body] of Object.entries(commented)) await check('comments keep their words: ' + name, async () => {
      const bytes = await docx(body + headings + p(on(2, text('正文'))), { comments: remark(0, '甲说：&lt;改&gt;', '第二行') + remark(1, '批注乙') + remark(2, '目录外') }), before = await remarks(bytes)
      await open(bytes)
      const shown = async () => (await call('list_comments')).comments.map(one => one.content.replace(/\r?\n/g, '\n')).sort()
      same(await shown(), ['甲说：<改>\n第二行', '批注乙', '目录外'].sort(), 'on screen')
      await change('别的段落', '改过的段落')
      const saved = await save()
      same(await remarks(saved.bytes), before, 'saved')
      await open(saved.bytes)
      same(await shown(), ['甲说：<改>\n第二行', '批注乙', '目录外'].sort(), 'opened again')
      same(await remarks((await save()).bytes), before, 'after a second save')
    })
    // The targets are Writer's own by then, so the entries alone do not tell an update from a file nobody touched.
    await check('other levels for a table of contents this editor saved before are kept', async () => {
      await open(await docx(contents['as Word writes it'] + headings))
      must((await call('update_index', { level: 1 })).success, 'not updated')
      await open((await save()).bytes)
      must((await call('update_index', { level: 2 })).success, 'not updated again')
      const saved = await shape((await save()).bytes)
      must(saved[0].startsWith('{TOC \\z \\o "1-2"'), 'saved ' + saved)
    })
    await check('a table of contents the user updates shows and keeps the new entries', async () => {
      await open(await docx(contents['as Word writes it'] + headings))
      await change('第二条 价款', '第二条 价款')
      must((await call('update_index', { level: 1 })).success, 'not updated')
      const saved = await shape((await save()).bytes)
      must(saved[0].startsWith('{TOC \\z \\o "1-1"') && /^[^\n]*:第一章 总则\t1>}$/.test(saved[0]) && !saved[1].includes('{'), 'saved ' + saved)
    })
    // The code of the old one is not for the new one, whether the old one is still there or not. Once one is inserted, the
    // old one is saved as the engine writes it: which of them is the opened one is not guessed.
    for (const remove of [false, true]) await check('a new table of contents keeps its own levels' + (remove ? ', the old one gone' : ' in front of the old one'), async () => {
      await open(await docx(p(text('封面')) + contents['other levels, some entries without a page'] + headings))
      if (remove) must((await call('update_index', { remove })).success, 'not removed')
      const made = await call('insert_toc', { levels: 1, title: '', position: 'start' })
      must(made.success && made.text.includes('第一章 总则'), 'not inserted ' + JSON.stringify(made))
      const codes = async bytes => [...(await shape(bytes)).join('\n').matchAll(/\{(TOC[^:|}]*)/g)].map(m => m[1].match(/\\o "([^"]*)"/)?.[1])
      const own = codes => { same(codes.length, remove ? 1 : 2, 'lists'); return codes[0] }
      const saved = await save()
      same(own(await codes(saved.bytes)), '1-1', 'saved')
      await open(saved.bytes)
      same(own(await codes((await save()).bytes)), '1-1', 'after a second save')
    })
    // With changes not recorded the opened list is gone at once, and its name is free for the next one.
    const levels = async bytes => [...(await shape(bytes)).join('\n').matchAll(/\{(TOC[^:|}]*)/g)].map(m => m[1].match(/\\o "([^"]*)"/)?.[1]).join()
    const low = list(' TOC \\o &quot;2-3&quot; \\h \\z ', [link('_Toc2', text('第一条 定义') + tab + page9('_Toc2')), link('_Toc3', text('第二条 价款') + tab + page9('_Toc3'))])
    const around = xml => p(text('封面')) + xml + headings
    for (const over of [true, false]) await check('a table of contents pasted ' + (over ? 'with the rest of another version over everything' : 'after the opened one was deleted') + ' keeps its own levels', async () => {
      await open(await docx(around(contents['as Word writes it'])))
      must((await call('update_index', { take: true })).success, 'not taken')
      await open(await docx(around(low)))
      await call('set_track_changes', { on: false })
      if (!over) must((await call('update_index', { remove: true })).success, 'not removed')
      must((await call('update_index', { put: true, over })).success, 'not pasted')
      const saved = await save()
      same(await levels(saved.bytes), '1-3', 'saved')
      await open(saved.bytes)
      same(await levels((await save()).bytes), '1-3', 'after a second save')
    })
    await check('the code of a deleted table of contents is not for the one that is left', async () => {
      await open(await docx(around(list(' TOC \\o &quot;1-1&quot; \\h \\z ', [link('_Toc1', text('第一章 总则') + tab + page9('_Toc1'))]) + p(text('隔开')) + contents['as Word writes it'])))
      await call('set_track_changes', { on: false })
      must((await call('update_index', { remove: true, without: '第二条' })).success, 'not removed')
      const left = await call('update_index', { cut: '第一条' })
      must(left.success && /第一章/.test(left.text) && !/第一条/.test(left.text) && /第二条/.test(left.text), 'not cut ' + JSON.stringify(left))
      same(await levels((await save()).bytes), '1-3', 'saved')
    })
  }
} finally { await browser.close(); server.close() }
console.log(failed ? failed + ' failed' : 'all passed')
process.exit(failed ? 1 : 0)
