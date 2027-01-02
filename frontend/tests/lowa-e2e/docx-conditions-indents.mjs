#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Conditions with fields in them, and indents switched off in characters, in the real engine through the host's own relay:
// made-up files are saved untouched, typed in and opened again three times, and changed the way a user does.
//   npm run build:zetaoffice && LOWA_ENGINE_DIR=... node tests/lowa-e2e/docx-conditions-indents.mjs ['words of a name|words of another']
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'

const only = (process.argv[2] || '').split('|'), keep = process.env.LOWA_E2E_OUT, TYPED = 'ZQX'
preflight()
if (keep) fs.mkdirSync(keep, { recursive: true })

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"'
const MIME = 'application/vnd.openxmlformats-officedocument.wordprocessingml.', REL = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships/'
const run = x => `<w:r>${x}</w:r>`, text = x => run(`<w:t xml:space="preserve">${x}</w:t>`)
const mark = kind => run(`<w:fldChar w:fldCharType="${kind}"/>`), code = x => run(`<w:instrText xml:space="preserve">${x}</w:instrText>`)
const field = (instruction, result) => mark('begin') + instruction + (result === undefined ? '' : mark('separate') + result) + mark('end')
const page = field(code(' PAGE '), text('1')), pages = field(code(' NUMPAGES '), text('3'))
const p = (x, properties = '') => `<w:p>${properties && `<w:pPr>${properties}</w:pPr>`}${x}</w:p>`
const styled = (words, ind, style = 'A1') => p(words && text(words), `<w:pStyle w:val="${style}"/>${ind ? `<w:ind ${ind}/>` : ''}`)
const style = (id, ind) => `<w:style w:type="paragraph" w:customStyle="1" w:styleId="${id}"><w:name w:val="${id}"/><w:basedOn w:val="a"/><w:qFormat/><w:pPr><w:ind ${ind}/></w:pPr></w:style>`
const STYLES = `<w:style w:type="paragraph" w:default="1" w:styleId="a"><w:name w:val="Normal"/></w:style>` + style('A1', 'w:left="1680" w:firstLine="480"') + style('A2', 'w:leftChars="0" w:right="720"')
const BREAK = p(run('<w:br w:type="page"/>')), OTHER = p(text('别的段落'))

async function docx(body, { header, footer } = {}) {
  const zip = new JSZip(), parts = [['header1', 'header', header], ['footer1', 'footer', footer]].filter(part => part[2])
  const relations = items => `<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${items.map(([id, type, target]) => `<Relationship Id="${id}" Type="${REL}${type}" Target="${target}"/>`).join('')}</Relationships>`
  zip.file('[Content_Types].xml', `<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="${MIME}document.main+xml"/><Override PartName="/word/styles.xml" ContentType="${MIME}styles+xml"/>${parts.map(([name, kind]) => `<Override PartName="/word/${name}.xml" ContentType="${MIME}${kind}+xml"/>`).join('')}</Types>`)
  zip.file('_rels/.rels', relations([['rId1', 'officeDocument', 'word/document.xml']]))
  zip.file('word/_rels/document.xml.rels', relations([['rIdS', 'styles', 'styles.xml'], ...parts.map(([name, kind]) => [name, kind, name + '.xml'])]))
  zip.file('word/styles.xml', `<?xml version="1.0" encoding="UTF-8"?><w:styles ${NS}>${STYLES}</w:styles>`)
  for (const [name, kind, xml] of parts) zip.file(`word/${name}.xml`, `<?xml version="1.0" encoding="UTF-8"?><w:${kind === 'header' ? 'hdr' : 'ftr'} ${NS}>${xml}</w:${kind === 'header' ? 'hdr' : 'ftr'}>`)
  zip.file('word/document.xml', `<?xml version="1.0" encoding="UTF-8"?><w:document ${NS}><w:body>${body}<w:sectPr>${parts.map(([name, kind]) => `<w:${kind}Reference w:type="default" r:id="${name}"/>`).join('')}<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/></w:sectPr></w:body></w:document>`)
  return zip.generateAsync({ type: 'uint8array' })
}

/** The fields of one part, nested as in the file: `{code|result}`, inner ones inside. The rest of the words follow. */
function fieldsOf(xml) {
  const top = { code: '', result: '' }, open = [top], found = []
  let words = ''
  for (const m of xml.matchAll(/<w:fldChar [^>]*w:fldCharType="(begin|separate|end)"|<w:(?:instrText|t)(?: [^>]*)?>([^<]*)</g)) {
    const at = open.at(-1)
    if (m[1] === 'begin') open.push({ code: '', result: '' })
    else if (m[1] === 'separate') at.shown = true
    else if (m[1] === 'end') {
      const { code, result, shown } = open.pop(), whole = `{${code.replace(/\s+/g, ' ').trim()}${shown ? '|' + result : ''}}`
      if (open.length === 1) { found.push(whole); words += whole } else { const outer = open.at(-1); outer[outer.shown ? 'result' : 'code'] += whole }
    } else if (open.length === 1) words += m[2]
    else at[at.shown ? 'result' : 'code'] += m[2]
  }
  return { fields: found, words }
}
/** The file as it reads with its tracked changes accepted. The engine leaves the inner marks of a deleted field outside the deletion. */
const accepted = xml => {
  let depth = 0
  return xml.replace(/<w:del\s[^>]*[^/]>[\s\S]*?<\/w:del>/g, '').replace(/<w:fldChar [^>]*w:fldCharType="(begin|separate|end)"[^>]*>/g, (tag, kind) => {
    if (kind === 'begin') depth++
    else if (!depth) return ''
    else if (kind === 'end') depth--
    return tag
  })
}
/** What a file says: fields and words of body, headers and footers, the indent of each paragraph with words, and of the styles. */
async function read(bytes) {
  const zip = await JSZip.loadAsync(bytes), out = { body: null, header: [], footer: [], ind: {}, styles: {} }
  for (const name of Object.keys(zip.files).filter(n => /^word\/(document|header\d*|footer\d*)\.xml$/.test(n)).sort()) {
    const xml = accepted(await zip.file(name).async('string')), kind = name.match(/word\/([a-z]+)/)[1]
    assert.ok(!/_awd|ADDIN\s*awd|<awd:/.test(xml), 'a mark of ours in ' + name)
    if (kind === 'document') {
      out.body = fieldsOf(xml)
      for (const [paragraph] of xml.matchAll(/<w:p[ >][\s\S]*?<\/w:p>/g)) {
        const words = [...paragraph.matchAll(/<w:t(?: [^>]*)?>([^<]*)</g)].map(m => m[1]).join('')
        if (words) out.ind[words] = (paragraph.match(/<w:ind [^>]*>/)?.[0].slice(7, -2) || '').trim()
      }
    } else { const says = fieldsOf(xml); if (says.words) out[kind].push(JSON.stringify(says)) }
  }
  for (const kind of ['header', 'footer']) out[kind] = [...new Set(out[kind])]   // the engine writes them twice, and an empty one for even pages
  for (const [s] of (await zip.file('word/styles.xml').async('string')).matchAll(/<w:style [\s\S]*?<\/w:style>/g)) {
    const name = s.match(/<w:name w:val="([^"]*)"/)[1]
    if (/^A\d$/.test(name)) out.styles[name] = (s.match(/<w:ind [^>]*>/)?.[0].slice(7, -2) || '').trim()
  }
  return out
}

const server = await startServer(), browser = await launchBrowser(await loadPuppeteer())
const failures = []
let count = 0
try {
  const tab = await openEditor(browser, { clipboard: false })
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await tab.evaluate(async (a, q, b64) => {
      if (b64) q.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, q) }
      for (const key of ['bytes', 'baselineBytes']) if (result[key]) result[key] = { b64: btoa(Array.from(new Uint8Array(result[key]), c => String.fromCharCode(c)).join('')) }
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    for (const key of ['bytes', 'baselineBytes']) if (answer[key]?.b64) answer[key] = new Uint8Array(Buffer.from(answer[key].b64, 'base64'))
    return answer
  }
  let receive
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params }) => { inPage(action, params).then(result => receive({ __lo, type: 'result', reqId, result })) },
  })
  const call = async (action, params = {}) => {
    const result = await relay.executeCommand(action, params)
    assert.equal(result.success, true, action + ': ' + JSON.stringify({ ...result, bytes: undefined, copy: undefined }).slice(0, 300))
    return result
  }
  // The application asks for the engine's own export with every file it opens for editing.
  const open = (bytes, baseline = true) => call('load_document', { name: 'a.docx', bytes, authorName: '乙', fileType: 'docx', baseline })
  let name = ''
  const save = async step => {
    const { bytes } = await call('export_document', { name: 'a.docx', fileType: 'docx' })
    if (keep) fs.writeFileSync(path.join(keep, `${name}-${step}.docx`), bytes)
    return bytes
  }
  const select = async (words, to) => {
    const { matches } = await call('find_text_locations', { keyword: words })
    assert.ok(matches?.length, 'not found: ' + words)
    await call('set_selection', { anchor: matches[0].anchorId })
    if (to) await call('collapse_selection', { to })
  }
  const check = async (what, fn) => {
    if (!only.some(words => what.includes(words))) return
    name = what; count++
    try { await fn(); console.log('PASS ' + what) } catch (e) { failures.push(what); console.log('FAIL ' + what + '\n      ' + e.message.slice(0, 1500)) }
  }

  // ---- Conditions ----
  const conditions = {
    'no number on the first page': field(code(' IF ') + page + code(' = 1 "" "第') + page + code('页" ')),
    'signature page at the end': field(code(' IF ') + page + code(' = ') + pages + code(' "签署页" "第') + page + code('页" '), text('第1页')),
    'number of pages less one': text('共 ') + field(code(' = ') + pages + code(' - 1 '), text('2')) + text(' 页'),
    'two conditions deep': field(code(' IF ') + page + code(' = 1 "" ') + field(code(' IF ') + page + code(' = ') + pages + code(' "签署页" "第') + page + code('页" '), text('第2页')), text('第2页')),
    'a document property in the condition': field(code(' IF ') + field(code(' DOCPROPERTY  Kind '), text('甲类')) + code(' = "甲类" "适用" "不适用" '), text('适用')),
  }
  for (const [what, xml] of Object.entries(conditions)) for (const place of ['body', 'header', 'footer']) await check(`${what}, ${place}`, async () => {
    const more = p(text('甲') + xml + text('乙'))
    const source = await docx((place === 'body' ? more : '') + OTHER + BREAK + BREAK + p(text('完')), place === 'body' ? {} : { [place]: more })
    const before = await read(source)
    await open(source)
    assert.deepEqual((await read(await save('untouched')))[place], before[place], 'saved untouched')
    let bytes = source
    for (let round = 1; round <= 3; round++) {
      await open(bytes)
      await select('别的段落', 'end')
      await call('insert_at_cursor', { text: TYPED })
      bytes = await save('round' + round)
      const after = await read(bytes)
      after.body.words = after.body.words.replaceAll(TYPED, '')
      assert.deepEqual(after[place], before[place], 'round ' + round)
      assert.equal(after.body.words, before.body.words, 'the words of round ' + round)
    }
  })
  for (const on of [true, false]) await check(`a condition deleted by the user stays deleted, changes ${on ? 'tracked' : 'not tracked'}`, async () => {
    await open(await docx(p(text('甲') + conditions['signature page at the end'] + text('乙')) + p(text('丙') + conditions['two conditions deep'] + text('丁')) + OTHER))
    await call('set_track_changes', { on })
    await select('甲', 'start')
    await call('ui_command', { name: 'line_end_sel' })
    await call('delete_selection')
    const after = await read(await save('deleted-' + on))
    assert.equal(after.body.fields.length, 1)
    assert.match(after.body.fields[0], /^\{IF \{PAGE\|1\} = 1 "" \{IF /)
    assert.ok(!after.body.words.includes('甲') && after.body.words.includes('丙'))
  })
  for (const on of [true, false]) await check(`a condition replaced by the user is the new one, changes ${on ? 'tracked' : 'not tracked'}`, async () => {
    await open(await docx(p(text('甲') + conditions['number of pages less one'] + text('乙')) + OTHER))
    await call('set_track_changes', { on })
    await select('甲', 'start')
    await call('ui_command', { name: 'line_end_sel' })
    await call('replace_selection', { text: '共五页' })
    const after = await read(await save('replaced-' + on))
    assert.deepEqual(after.body.fields, [])
    assert.ok(after.body.words.startsWith('共五页'), after.body.words)
  })

  await check('a condition that cannot travel, taken apart by the engine: a copy, and no save', async () => {
    const cell = x => `<w:tc><w:tcPr><w:tcW w:w="4000" w:type="dxa"/></w:tcPr>${p(x)}</w:tc>`
    const over = `<w:tbl><w:tblPr><w:tblW w:w="8000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4000"/><w:gridCol w:w="4000"/></w:tblGrid><w:tr>`
      + cell(mark('begin') + code(' IF ') + page + code(' = 1 "甲')) + cell(code('乙" "丙" ') + mark('separate') + text('甲') + mark('end')) + '</w:tr></w:tbl>'
    await open(await docx(over + OTHER))
    const answer = await relay.executeCommand('export_document', { name: 'a.docx', fileType: 'docx' })
    assert.equal(answer.success, false)
    assert.ok(answer.copy?.length)
  })

  // ---- Conditions in tracked changes: saved and opened three times, then resolved. ----
  const STAMP = 'w:author="甲律师" w:date="2026-01-02T03:04:00Z"'
  const gone = x => x.replaceAll('w:instrText', 'w:delInstrText').replace(/(<\/?w:)t(?=[ >])/g, '$1delText')
  let id = 50
  const inOne = (kind, x, stamp = STAMP) => `<w:${kind} w:id="${id++}" ${stamp}>${kind === 'del' ? gone(x) : x}</w:${kind}>`
  const byRun = (kind, x) => x.replace(/<w:r>[\s\S]*?<\/w:r>/g, r => inOne(kind, r))
  // As the engine writes a field deleted in it: the marks around the result are outside the deletion.
  const inPieces = x => { const at = x.lastIndexOf(mark('separate')), to = x.lastIndexOf(mark('end')); return at < 0 || x.slice(at).includes('instrText') ? inOne('del', x.slice(0, to)) + '<w:r></w:r>' + inOne('del', run('')) + mark('end') : inOne('del', x.slice(0, at)) + inOne('del', run('')) + mark('separate') + byRun('del', x.slice(at + mark('separate').length, to)) + mark('end') }
  /** What is in the file when all changes are accepted or rejected, by the letter of the file. */
  const resolved = async (bytes, accept, part) => {
    const zip = await JSZip.loadAsync(bytes), found = []
    for (const name of Object.keys(zip.files).filter(n => new RegExp(`^word/${part === 'body' ? 'document' : part}\\d*\\.xml$`).test(n))) {
      const xml = await zip.file(name).async('string')
      assert.ok(!/_awd|ADDIN\s*awd|<awd:/.test(xml), 'a mark of ours in ' + name)
      let out = xml
      for (let before = ''; before !== out;) { before = out; out = out.replace(accept ? /<w:del\s[^>]*[^/]>(?:(?!<w:(?:ins|del)\s)[\s\S])*?<\/w:del>/g : /<w:ins\s[^>]*[^/]>(?:(?!<w:(?:ins|del)\s)[\s\S])*?<\/w:ins>/g, '').replace(accept ? /<w:ins\s[^>]*[^/]>((?:(?!<w:(?:ins|del)\s)[\s\S])*?)<\/w:ins>/g : /<w:del\s[^>]*[^/]>((?:(?!<w:(?:ins|del)\s)[\s\S])*?)<\/w:del>/g, '$1') }
      const { fields, words } = fieldsOf(out.replace(/w:delInstrText/g, 'w:instrText').replace(/w:delText/g, 'w:t')), marks = kind => (out.match(new RegExp(`w:fldCharType="${kind}"`, 'g')) || []).length
      assert.equal(marks('begin'), marks('end'), `a field of ${name} without an end, ${accept ? 'accepted' : 'rejected'}`)
      if (words || part === 'body') found.push(JSON.stringify({ fields, words: words.replaceAll(TYPED, '') }))
    }
    assert.equal(new Set(found).size, 1, `${part}: ${[...new Set(found)].join('\n')}`)
    return JSON.parse(found[0])
  }
  const three = async (bytes, part, kind) => {
    const on = [await resolved(bytes, true, part), await resolved(bytes, false, part)]
    const stays = async (file, want, what) => assert.deepEqual([await resolved(file, true, part), await resolved(file, false, part)], want, what)
    const title = name
    for (let round = 1; round <= 3; round++) {
      await open(bytes)
      await call('set_track_changes', { on: false })
      if (round === 2) await stays(await save('untouched'), on, 'saved untouched')
      await select('别的段落', 'end')
      await call('insert_at_cursor', { text: TYPED })
      bytes = await save('round' + round)
      await stays(bytes, on, 'round ' + round)
      const authors = [...(await (await JSZip.loadAsync(bytes)).file(part === 'body' ? 'word/document.xml' : Object.keys((await JSZip.loadAsync(bytes)).files).find(n => n.startsWith('word/' + part))).async('string')).matchAll(/<w:(?:ins|del) [^>]*w:author="([^"]*)"/g)].map(m => m[1])
      assert.ok(authors.length && authors.every(author => author === kind), 'the author of the change: ' + authors)
    }
    for (const action of ['accept', 'reject']) {
      await open(bytes)
      await call('resolve_all_revisions', { action })
      const want = on[action === 'accept' ? 0 : 1]
      let file = await save(action)
      await stays(file, [want, want], action)
      await open(file)
      file = await save(action + '-again')
      await stays(file, [want, want], action + ', opened and saved again')
    }
    name = title
  }
  const deletable = { 'with a result': 'signature page at the end', 'without a result': 'no number on the first page', 'two deep': 'two conditions deep' }
  for (const [what, key] of Object.entries(deletable)) await check(`tracked: a condition ${what} deleted in the editor, three times saved and opened, accepted, rejected`, async () => {
    const source = await docx(p(text('甲') + conditions[key] + text('乙')) + OTHER), before = await resolved(source, false, 'body')
    await open(source)
    await call('set_track_changes', { on: true })
    await select('甲', 'start')
    await call('ui_command', { name: 'line_end_sel' })
    await call('delete_selection')
    const bytes = await save('deleted')
    await open(bytes)
    await save('opened-again')
    assert.deepEqual(await resolved(bytes, false, 'body'), before, 'rejected')
    assert.deepEqual(await resolved(bytes, true, 'body'), { fields: [], words: '别的段落' }, 'accepted')
    await three(bytes, 'body', '乙')
  })
  for (const [what, key] of Object.entries(deletable)) for (const part of ['body', 'footer']) for (const [shape, change] of Object.entries({
    'deleted in one piece': x => inOne('del', x), 'deleted run by run': x => byRun('del', x), 'deleted as the engine writes it': inPieces, 'inserted in one piece': x => inOne('ins', x), 'inserted run by run': x => byRun('ins', x),
  })) await check(`tracked: a condition ${what} opened ${shape}, ${part}`, async () => {
    const more = p(text('甲') + change(conditions[key]) + text('乙'))
    const whole = await docx((part === 'body' ? p(text('甲') + inOne(shape.startsWith('ins') ? 'ins' : 'del', conditions[key]) + text('乙')) : '') + OTHER, part === 'body' ? {} : { footer: p(text('甲') + inOne(shape.startsWith('ins') ? 'ins' : 'del', conditions[key]) + text('乙')) })
    const source = shape.endsWith('engine writes it') ? await docx((part === 'body' ? more : '') + OTHER, part === 'body' ? {} : { footer: more }) : whole
    if (source === whole) return three(await docx((part === 'body' ? more : '') + OTHER, part === 'body' ? {} : { footer: more }), part, '甲律师')
    // That shape says something else by its letter: what it means is the whole one.
    await open(source)
    const bytes = await save('first')
    assert.deepEqual([await resolved(bytes, true, part), await resolved(bytes, false, part)], [await resolved(whole, true, part), await resolved(whole, false, part)], 'put right')
    await three(bytes, part, '甲律师')
  })
  for (const [what, key] of Object.entries(deletable)) await check(`tracked: another one deletes a condition ${what} that somebody had inserted`, async () => {
    await open(await docx(p(text('甲') + inOne('ins', conditions[key]) + text('乙')) + OTHER))
    await call('set_track_changes', { on: true })
    await select('甲', 'start')
    await call('ui_command', { name: 'line_end_sel' })
    await call('delete_selection')
    let bytes = await save('deleted')
    for (let round = 1; round <= 3; round++) {
      assert.deepEqual(await resolved(bytes, true, 'body'), { fields: [], words: '别的段落' }, 'accepted, round ' + round)
      assert.deepEqual(await resolved(bytes, false, 'body'), { fields: [], words: '甲乙别的段落' }, 'rejected, round ' + round)
      await open(bytes)
      bytes = await save('round' + round)
    }
  })
  /** The paragraph marks that are inserted or deleted, in order. */
  const markedEnds = async bytes => [...(await (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')).matchAll(/<w:pPr>(?:(?!<\/w:pPr>)[\s\S])*?<w:rPr>(?:(?!<\/w:rPr>)[\s\S])*?<w:(ins|del)\s/g)].map(m => m[1])
  const paragraphs = async bytes => ((await (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')).match(/<w:p[ >]/g) || []).length
  const endsStay = async (bytes, want, [accepted, rejected]) => {
    assert.deepEqual(await markedEnds(bytes), want, 'saved')
    for (let round = 1; round <= 2; round++) {
      await open(bytes)
      bytes = await save('ends' + round)
      assert.deepEqual(await markedEnds(bytes), want, 'round ' + round)
    }
    for (const [action, count] of [['accept', accepted], ['reject', rejected]]) {
      await open(bytes)
      await call('resolve_all_revisions', { action })
      const file = await save('ends-' + action)
      assert.deepEqual([await markedEnds(file), await paragraphs(file)], [[], count], action)
    }
  }
  for (const [what, key] of Object.entries(deletable)) {
    await check(`tracked: a condition ${what} is deleted in the editor and Enter pressed in another paragraph, both stay changes`, async () => {
      await open(await docx(p(text('甲') + conditions[key] + text('乙')) + OTHER + p(text('尾段'))))
      await call('set_track_changes', { on: true })
      await select('别的段落', 'end')
      await call('insert_paragraph')
      await call('insert_at_cursor', { text: '新的一段' })
      await select('甲', 'start')
      await call('ui_command', { name: 'line_end_sel' })
      await call('delete_selection')
      await endsStay(await save('deleted'), ['ins'], [4, 3])
    })
    for (const [kind, counts] of Object.entries({ ins: [4, 3], del: [3, 4] })) await check(`tracked: a file with a deleted condition ${what} and a paragraph mark in <w:${kind}> keeps both`, async () => {
      await open(await docx(p(text('甲') + inOne('del', conditions[key]) + text('乙')) + p(text('上半'), `<w:rPr><w:${kind} w:id="900" ${STAMP}/></w:rPr>`) + p(text('下半')) + p(text('尾段'))))
      await endsStay(await save('untouched'), [kind], counts)
    })
  }
  await check('tracked: only the words a condition shows are deleted, the condition stays', async () => {
    await open(await docx(p(text('甲') + field(code(' IF ') + page + code(' = 1 "天地玄黄" "" '), text('天地玄黄')) + text('乙')) + OTHER))
    await call('set_track_changes', { on: true })
    await select('玄黄')
    await call('delete_selection')
    let bytes = await save('words')
    for (let round = 1; round <= 2; round++) {
      assert.deepEqual((await resolved(bytes, true, 'body')).fields, ['{IF {PAGE|1} = 1 "天地玄黄" ""|天地}'], 'round ' + round)
      await open(bytes)
      bytes = await save('round' + round)
    }
  })

  // ---- Indents ----
  const LEFT = 'w:leftChars="0"', FIRST = 'w:firstLineChars="0"', BOTH = 'w:leftChars="0" w:left="0" w:firstLineChars="0" w:firstLine="0"'
  const indented = () => docx(styled('甲段按样式', '') + styled('乙段没有左缩进', LEFT) + styled('丙段没有首行缩进', FIRST) + styled('丁段两种都写', BOTH) + styled('', LEFT) + styled('戊段样式里就没有', '', 'A2') + OTHER)
  const zeros = ind => (ind?.match(/w:\w+Chars="0"/g) || []).sort().join(' ')
  await check('indents switched off, three times saved and opened', async () => {
    let bytes = await indented()
    for (let round = 1; round <= 3; round++) {
      await open(bytes)
      if (round === 1) assert.equal((await read(await save('untouched'))).ind['乙段没有左缩进'], LEFT, 'saved untouched')
      await select('别的段落', 'end')
      await call('insert_at_cursor', { text: TYPED })
      bytes = await save('round' + round)
      const { ind, styles } = await read(bytes)
      assert.equal(ind['乙段没有左缩进'], LEFT, 'round ' + round)
      assert.equal(ind['丙段没有首行缩进'], FIRST, 'round ' + round)
      assert.equal(zeros(ind['甲段按样式']) + zeros(ind['戊段样式里就没有']), '', 'round ' + round)
      assert.equal(zeros(styles.A2), LEFT, 'the style of round ' + round)
    }
  })
  await check('words typed at both ends, and a line broken in two, keep the indent', async () => {
    await open(await indented())
    await select('乙段没有左缩进', 'start')
    await call('insert_at_cursor', { text: '前' })
    await select('乙段没有左缩进', 'end')
    await call('insert_at_cursor', { text: '后' })
    await select('丙段没有', 'end')
    await call('insert_at_cursor', { text: '\n' })
    const { ind } = await read(await save('typed'))
    assert.equal(ind['前乙段没有左缩进后'], LEFT, JSON.stringify(ind))
    assert.deepEqual([ind['丙段没有'], ind['首行缩进']], [FIRST, FIRST], JSON.stringify(ind))
  })
  await check('Enter at the end of a paragraph: the new one is written as the engine shows it', async () => {
    await open(await indented())
    await select('乙段没有左缩进', 'end')
    await call('insert_paragraph')
    await call('insert_at_cursor', { text: '新的一段' })
    const { ind } = await read(await save('enter'))
    assert.equal(ind['乙段没有左缩进'], LEFT)
    assert.equal(ind['新的一段'], ind['甲段按样式'])
  })
  await check('an indent the user sets is the one saved', async () => {
    await open(await indented())
    await select('乙段没有左缩进')
    await call('set_paragraph_format', { leftIndentPt: 36 })
    await select('丙段没有首行缩进')
    await call('set_paragraph_format', { styleName: 'A2' })
    const { ind } = await read(await save('set'))
    assert.ok(/w:(?:left|start)="7[12]\d"/.test(ind['乙段没有左缩进']) && !zeros(ind['乙段没有左缩进']), ind['乙段没有左缩进'])
    assert.ok(!zeros(ind['丙段没有首行缩进']), ind['丙段没有首行缩进'])
  })
  await check('a deleted paragraph gives its indent to no other', async () => {
    await open(await indented())
    await select('乙段没有左缩进')
    await call('delete_selection')
    await call('delete_forward')
    const { ind } = await read(await save('gone'))
    assert.equal(zeros(ind['甲段按样式']), '')
    assert.equal(ind['乙段没有左缩进'], undefined)
    assert.equal(ind['丙段没有首行缩进'] === FIRST || ind['丙段没有首行缩进'] === LEFT, true, JSON.stringify(ind))
  })
} finally { await browser.close(); server.close() }
console.log(`${count - failures.length} of ${count} passed`)
if (failures.length) process.exit(1)
