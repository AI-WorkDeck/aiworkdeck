#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Symbols that come from a font of pictures, Wingdings or Symbol (dev-board#3200): the □ of 「□ 是 □ 否」 and notes with a
// sign of their own. Text typed beside one must stay readable in Word, and the sign of a note must keep its font. Through the
// host's own relay, in the real engine; every file is saved three times over and must say the same each time.
//   node tests/lowa-e2e/docx-symbol-fonts.mjs [pattern of case names]
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { docx as plainDocx } from './fixtures/untouched-text-docx.mjs'

const keep = process.env.LOWA_E2E_OUT
const r = (t, properties = '') => `<w:r>${properties && `<w:rPr>${properties}</w:rPr>`}<w:t xml:space="preserve">${t}</w:t></w:r>`
const p = inner => `<w:p>${inner}</w:p>`

const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"', STYLES = `<w:styles ${W}><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style><w:style w:type="character" w:styleId="FR"><w:name w:val="footnote reference"/><w:rPr><w:vertAlign w:val="superscript"/></w:rPr></w:style></w:styles>`
/** With the character style of note numbers, as in every file with notes. */
async function docx(body, parts) {
  const zip = await JSZip.loadAsync(await plainDocx(body, parts)), add = async (name, end, tag) => zip.file(name, (await zip.file(name).async('string')).replace(end, tag + end))
  zip.file('word/styles.xml', STYLES)
  await add('word/_rels/document.xml.rels', '</Relationships>', '<Relationship Id="styles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>')
  await add('[Content_Types].xml', '</Types>', '<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>')
  return zip.generateAsync({ type: 'uint8array' })
}

// ---- notes
const SYMBOL = '<w:rFonts w:ascii="Symbol" w:hAnsi="Symbol" w:eastAsia="Symbol" w:cs="Symbol"/>', WINGDINGS = SYMBOL.replaceAll('Symbol', 'Wingdings')
const sym = '<w:sym w:font="Symbol" w:char="F0A7"/>', t = text => `<w:t>${text}</w:t>`
const marked = (inner, properties = '') => `<w:r><w:rPr><w:rStyle w:val="FR"/>${properties}</w:rPr>${inner}</w:r>`
const cited = (kind, id, mark, properties) => marked(`<w:${kind}Reference w:customMarkFollows="1" w:id="${id}"/>${mark}`, properties)
/** One note; `alone`: nothing but its mark in the paragraph. */
const noted = (mark, { properties, kind = 'footnote', alone = false, inNote = marked(mark, properties) + r(' 注文') } = {}) => [
  p((alone ? '' : r('正文')) + cited(kind, 1, mark, properties)) + p(r('末段')), { [kind + 's']: { 1: p(inNote) } }]

/** What Word shows: letters and signs, each one in a font of pictures with the name of that font. Deleted text is left out. */
async function looks(bytes) {
  const zip = await JSZip.loadAsync(bytes), part = async name => (await zip.file(`word/${name}.xml`)?.async('string')) || ''
  const PICTURES = /^(?:Symbol|Webdings|Wingdings(?: [23])?)$/
  const signs = inner => [...inner.matchAll(/<w:del [^>]*[^/]>(?:(?!<\/w:del>)[^])*<\/w:del>|<w:r>(?:<w:rPr>((?:(?!<\/w:rPr>)[^])*)<\/w:rPr>)?((?:(?!<\/w:r>)[^])*)<\/w:r>/g)].map(([, own = '', run = '']) => {
    const fonts = own.split('<w:rPrChange')[0].match(/<w:rFonts [^>]*>/)?.[0] || '', named = kind => (fonts.match(new RegExp(` w:${kind}="([^"]*)"`)) || [])[1] || ''
    const shown = c => { const f = named(c >= '\u2e80' && !/[\uf000-\uf0ff]/.test(c) ? 'eastAsia' : 'ascii'); return c === ' ' || !PICTURES.test(f) ? c : `<${f} ${/[\uf000-\uf0ff]/.test(c) ? c.charCodeAt(0).toString(16).toUpperCase() : c}>` }
    return [...run.matchAll(/<w:sym w:font="([^"]+)" w:char="(\w+)"\/>|<w:t(?: [^>]*)?>([^<]+)/g)].map(([, f, c, text]) => text ? [...text].map(shown).join('') : `<${f} ${parseInt(c, 16).toString(16).toUpperCase()}>`).join('')
  }).join('')
  const xml = await part('document')
  // What each run is given of `tag`, and in brackets what it had before a recorded change; Word shows the last of two.
  const all = (inner, tag, name) => [...inner.matchAll(new RegExp(`<w:${tag}(?: [^>]*)?/>`, 'g'))].map(([found]) => found.match(new RegExp(` w:${name}="([^"]*)"`))?.[1] ?? 'on').join('+')
  const given = (tag, name = 'val') => [...xml.matchAll(/<w:r><w:rPr>((?:(?!<\/w:rPr>|<w:rPrChange[ >])[^])*)(?:<w:rPrChange[ >]((?:(?!<\/w:rPrChange>)[^])*)<\/w:rPrChange>)?<\/w:rPr><w:t(?: [^>]*)?>([^<]*)/g)].reduce((runs, [, own, had = '', words]) => {
    const is = all(own, tag, name) + (all(had, tag, name) && `(${all(had, tag, name)})`), last = runs.at(-1)
    if (last?.is === is) last.words += words; else runs.push({ words, is })
    return runs
  }, []).map(({ words, is }) => words + ':' + is).join(' ')
  const [now, was = ''] = (xml.match(/<w:pPr>[^]*?<\/w:pPr>(?=<w:r>)/)?.[0] || '').split('<w:pPrChange')
  return { fonts: given('rFonts', 'eastAsia'), size: given('sz'), color: given('color'), bold: given('b'), underline: given('u'), highlight: given('highlight'), align: all(now, 'jc', 'val') + (was && `(${all(was, 'jc', 'val')})`), text: signs(xml.slice(xml.indexOf('<w:body>'))), notes: (await Promise.all(['footnotes', 'endnotes'].map(part))).map(signs).join('') }
}

const NOTES = {
  'a sign of Symbol': [...noted(sym), { text: '正文<Symbol F0A7>末段', notes: '<Symbol F0A7> 注文' }],
  'a sign alone in its paragraph': [...noted(sym, { alone: true }), { text: '<Symbol F0A7>末段', notes: '<Symbol F0A7> 注文' }],
  'a sign written as a letter, alone': [...noted(t('\uf0a7'), { properties: SYMBOL, alone: true }), { text: '<Symbol F0A7>末段', notes: '<Symbol F0A7> 注文' }],
  'a letter in Wingdings': [...noted(t('a'), { properties: WINGDINGS }), { text: '正文<Wingdings a>末段', notes: '<Wingdings a> 注文' }],
  'a sign on an endnote': [...noted(sym, { kind: 'endnote' }), { text: '正文<Symbol F0A7>末段', notes: '<Symbol F0A7> 注文' }],
  'an asterisk': [...noted(t('*')), { text: '正文*末段', notes: '* 注文' }],
  'an asterisk in one run with the note': [...noted(t('*'), { inNote: r('* 注文') }), { text: '正文*末段', notes: '* 注文' }],
  'a mark of three characters': [...noted(t('(1)')), { text: '正文(1)末段', notes: '(1) 注文' }],
  'a mark of three characters, then the text goes on': [p(r('正文') + cited('footnote', 1, t('(1)')) + r('(1)后')) + p(r('末段')), noted(t('(1)'))[1], { text: '正文(1)(1)后末段', notes: '(1) 注文' }],
  'two asterisks, formatted by hand': [p(r('正文') + cited('footnote', 1, t('**')).replace('<w:rStyle w:val="FR"/>', '<w:b/>') + r('后')), noted(t('**'))[1], { text: '正文**后', notes: '** 注文' }],
  'two signs of Symbol': [...noted(sym + sym), { text: '正文<Symbol F0A7><Symbol F0A7>末段', notes: '<Symbol F0A7><Symbol F0A7> 注文' }],
}

// ---- the boxes to tick in a contract, one kind for each way of writing them, and what Word shows of one
const fonts = (f, more = '') => `<w:rFonts w:ascii="${f}" w:hAnsi="${f}" w:cs="${f}"${more}/>`, SONG = fonts('宋体', ' w:eastAsia="宋体"')
const w = (inner, properties) => `<w:r><w:rPr>${properties}</w:rPr>${inner}</w:r>`
const BOXES = {
  'w:sym of Wingdings': [w('<w:sym w:font="Wingdings" w:char="F0A8"/>', SONG), '<Wingdings F0A8>'],
  'w:sym of Wingdings 2': [w('<w:sym w:font="Wingdings 2" w:char="F0A3"/>', SONG), '<Wingdings 2 F0A3>'],
  'w:sym of Symbol': [w('<w:sym w:font="Symbol" w:char="F0F0"/>', SONG), '<Symbol F0F0>'],
  'private range in Wingdings': [w(t('\uf0a8'), fonts('Wingdings')), '<Wingdings F0A8>'],
  'the letter o in Wingdings': [w(t('o'), fonts('Wingdings')), '<Wingdings o>'],
  'an ordinary character': [w(t('□'), SONG), '□'],
  'an ordinary character of MS Gothic': [w(t('☐'), fonts('MS Gothic', ' w:eastAsia="MS Gothic" w:hint="eastAsia"')), '☐'],
}
const choice = box => p(box + w('<w:t xml:space="preserve"> 是 </w:t>', SONG) + box + w('<w:t xml:space="preserve"> 否</w:t>', SONG))
/** Caret at `at`, `length` characters selected. */
const select = (at, length = 0) => ['probe_js', { code: `const c = xModel.getText().createTextCursor(); c.gotoStart(false); c.goRight(${at}, false); if (${length}) c.goRight(${length}, true); ctrl.getViewCursor().gotoRange(c, false)` }]
const type = text => ['insert_at_cursor', { text, replaceSelection: true }], typed = 'A1改c'
const track = ['probe_js', { code: `xModel.setPropertyValue('RecordChanges', true)` }], undo = ['probe_js', { code: 'xModel.getUndoManager().undo()' }]
/** name -> [body, parts, steps, expected] */
const TYPED = {}
for (const [kind, [box, shown]] of Object.entries(BOXES)) {
  const at = (name, before, steps, text) => { TYPED[`${kind}: ${name}`] = [before, null, steps, { text }] }
  const keys = [type('A1'), type('改'), type('c')]
  at('nothing typed', choice(box), [], `${shown} 是 ${shown} 否`)
  at('before the first', choice(box), [select(0), ...keys], `${typed}${shown} 是 ${shown} 否`)
  at('after the first', choice(box), [select(1), ...keys], `${shown}${typed} 是 ${shown} 否`)
  at('in place of the first', choice(box), [select(0, 1), ...keys], `${typed} 是 ${shown} 否`)
  at('before the second', choice(box), [select(4), ...keys], `${shown} 是 ${typed}${shown} 否`)
  at('after the second', choice(box), [select(5), ...keys], `${shown} 是 ${shown}${typed} 否`)
  at('in place of the second', choice(box), [select(4, 1), ...keys], `${shown} 是 ${typed} 否`)
  at('in place of the first, tracked', choice(box), [track, select(0, 1), ...keys], `${typed} 是 ${shown} 否`)
  at('after the second, tracked', choice(box), [track, select(5), ...keys], `${shown} 是 ${shown}${typed} 否`)
  at('alone in its paragraph', p(box), [select(1), ...keys], shown + typed)
  at('alone in its paragraph, replaced', p(box), [select(0, 1), ...keys], typed)
  at('the next line', p(box), [select(1), type('\n'), ...keys], shown + typed)
}
const [wingdings, sign] = BOXES['w:sym of Wingdings'], pick = fontName => ['format_selection', { fontName, atCursor: true }]
const ORDINARY = `<w:p><w:pPr><w:jc w:val="right"/></w:pPr>${w('<w:t>甲乙丙丁</w:t>', SONG.replaceAll('宋体', '黑体') + '<w:b/><w:color w:val="FF0000"/><w:sz w:val="24"/><w:highlight w:val="green"/><w:u w:val="single"/>')}</w:p>`
const given = format => [select(1, 2), ['format_selection', format]], resolve = action => [['resolve_all_revisions', { action }]], REOPEN = [['reopen']], UNTRACKED = [['probe_js', { code: `xModel.setPropertyValue('RecordChanges', false)` }]]
const replaceAll = (at, length, text) => [track, select(at, length), ['replace_selection', { text }]]
Object.assign(TYPED, {
  'the user picks Wingdings to type in': [choice(wingdings), null, [select(3), pick('Wingdings'), type('a'), type('b')], { text: `${sign} 是<Wingdings a><Wingdings b> ${sign} 否` }],
  'the user picks Wingdings right behind a symbol': [choice(wingdings), null, [select(1), pick('Wingdings'), type('a'), type('b')], { text: `${sign}<Wingdings 61><Wingdings 62> 是 ${sign} 否` }],
  'the user picks another font right behind a symbol': [choice(wingdings), null, [select(1), pick('Arial'), type('ab')], { text: `${sign}ab 是 ${sign} 否` }],
  'the user gives text saved as symbols an ordinary font': [choice(wingdings + w('<w:sym w:font="Wingdings" w:char="0041"/><w:sym w:font="Wingdings" w:char="6539"/>', SONG)), null, [select(1, 2), ['format_selection', { fontName: '宋体' }]], { text: `${sign}A改 是 ${sign}<Wingdings 41><Wingdings 6539> 否` }],
  ...Object.fromEntries(Object.entries({
    // As a user works: every document records changes from the start. What is given is new, what it was is kept to go back to.
    'another font': [[given({ fontName: '宋体' })], { fonts: '甲:黑体 乙丙:宋体(黑体) 丁:黑体', color: '甲:FF0000 乙丙:FF0000(FF0000) 丁:FF0000' }],
    'another size': [[given({ fontSize: 20 })], { size: '甲:24 乙丙:40(24) 丁:24', fonts: '甲:黑体 乙丙:黑体(黑体) 丁:黑体' }],
    'another color': [[given({ color: '#0000FF' })], { color: '甲:FF0000 乙丙:0000FF(FF0000) 丁:FF0000' }],
    'no bold': [[given({ bold: false })], { bold: '甲:on 乙丙:false(on) 丁:on' }],
    'another underline': [[given({ underlineStyle: 'double' })], { underline: '甲:single 乙丙:double(single) 丁:single' }],
    'another highlight': [[given({ highlight: 'yellow' })], { highlight: '甲:green 乙丙:yellow(green) 丁:green' }],
    // The engine keeps no record of alignment given this way.
    'another alignment': [[[select(1), ['set_paragraph_format', { alignment: 'center' }]]], { align: 'center' }],
    'another font, size and color at once': [[given({ fontName: '宋体', fontSize: 20, color: '#0000FF' })], { fonts: '甲:黑体 乙丙:宋体(黑体) 丁:黑体', size: '甲:24 乙丙:40(24) 丁:24', color: '甲:FF0000 乙丙:0000FF(FF0000) 丁:FF0000' }],
    'another font, then a third': [[given({ fontName: '宋体' }), given({ fontName: '楷体' })], { fonts: '甲:黑体 乙丙:楷体(黑体) 丁:黑体' }],
    'another font, saved, then a third': [[given({ fontName: '宋体' }), REOPEN, given({ fontName: '楷体' })], { fonts: '甲:黑体 乙丙:楷体(黑体) 丁:黑体' }],
    'another font, without a record': [[UNTRACKED, given({ fontName: '宋体' })], { fonts: '甲:黑体 乙丙:宋体 丁:黑体' }],
    'another font, accepted': [[given({ fontName: '宋体' }), resolve('accept')], { fonts: '甲:黑体 乙丙:宋体 丁:黑体' }],
    'another font, rejected': [[given({ fontName: '宋体' }), resolve('reject')], { fonts: '甲乙丙丁:黑体' }],
    'another font, saved, accepted': [[given({ fontName: '宋体' }), REOPEN, resolve('accept')], { fonts: '甲:黑体 乙丙:宋体 丁:黑体' }],
    'another font, saved, rejected': [[given({ fontName: '宋体' }), REOPEN, resolve('reject')], { fonts: '甲乙丙丁:黑体' }],
    'another color, accepted': [[given({ color: '#0000FF' }), resolve('accept')], { color: '甲:FF0000 乙丙:0000FF 丁:FF0000' }],
    'another color, saved, rejected': [[given({ color: '#0000FF' }), REOPEN, resolve('reject')], { color: '甲乙丙丁:FF0000' }],
  }).map(([name, [steps, expected]]) => ['the user gives ordinary text ' + name, [ORDINARY, null, steps.flat(), { text: '甲乙丙丁', ...expected }]])),
  'a symbol of the font typed beside one': [choice(wingdings), null, [select(1), type('\uf0fe')], { text: `${sign}<Wingdings F0FE> 是 ${sign} 否` }],
  'one undo takes the typed text away': [choice(wingdings), null, [select(1), type('改c'), undo], { text: `${sign} 是 ${sign} 否` }],
  'bold text in Markdown behind a symbol': [choice(wingdings), null, [select(1), type('**粗A**后')], { text: `${sign}粗A后 是 ${sign} 否` }],
  'a variable behind a symbol': [choice(wingdings), null, [select(1), ['var_insert', { name: '甲方', text: '某A公司' }]], { text: `${sign}某A公司 是 ${sign} 否` }],
  'a link to evidence behind a symbol': [choice(wingdings), null, [select(1), ['insert_link_with_bookmark', { text: '证据A' }]], { text: `${sign}证据A 是 ${sign} 否` }],
  'an assistant ticks the box, tracked': [choice(wingdings), null, replaceAll(0, 3, '☑ 是'), { text: `☑ 是 ${sign} 否` }],
  'an assistant writes a word for the box, tracked': [choice(wingdings), null, replaceAll(4, 1, '不'), { text: `${sign} 是 不 否` }],
  'an assistant adds a word behind the box, tracked': [choice(wingdings), null, replaceAll(0, 3, '\uf0a8另 是'), { text: `${sign}另 是 ${sign} 否` }],
})

preflight()
if (keep) fs.mkdirSync(keep, { recursive: true })
// Tests only: `probe_js` runs code beside the document, for what a user does by mouse.
const patchServed = (url, content) => url.endsWith('/office_thread.js') ? Buffer.from(content.toString().replace('const EXEC = {', '$& probe_js(p) { eval(p.code); return { success: true } },'))
  : /^\/assets\/editor-.*\.js$/.test(url) ? Buffer.from(content.toString().replace(/(['"`])get_hyperlink_at_cursor\1/, '$&,"probe_js"')) : content
const server = await startServer({ patchServed }), browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  let receive
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await page.evaluate(async (a, q, b64) => {
      if (b64) q.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, q) }
      if (result.bytes) result.bytes = btoa(Array.from(new Uint8Array(result.bytes), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    if (answer.bytes) answer.bytes = new Uint8Array(Buffer.from(answer.bytes, 'base64'))
    return answer
  }
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params }) => { inPage(action, params).then(result => receive({ __lo, type: 'result', reqId, result })) },
  })
  const run = async (action, params) => {
    const result = await relay.executeCommand(action, params)
    assert.equal(result?.success, true, `${action}: ${JSON.stringify({ ...result, bytes: undefined, copy: undefined }).slice(0, 300)}`)
    return result
  }
  for (const [name, [body, parts, steps, expected]] of [...Object.entries(NOTES).map(([name, [body, parts, expected]]) => [name, [body, parts, [], expected]]), ...Object.entries(TYPED),
    ['the user gives a sign another font', [...noted(sym), [['probe_js', { code: `xModel.getFootnotes().getByIndex(0).getAnchor().setPropertyValue('CharFontName', 'Wingdings')` }]], { text: '正文<Wingdings F0A7>末段', notes: '<Wingdings F0A7> 注文' }]]]) {
    if (process.argv[2] && !new RegExp(process.argv[2]).test(name)) continue
    try {
      let bytes = await docx(body, parts || undefined)
      for (let round = 1; round <= 3; round++) {
        await run('load_document', { name: 'a.docx', bytes })
        if (round === 1) for (const [action, params] of steps) {
          if (action === 'reopen') await run('load_document', { name: 'a.docx', bytes: (await run('export_document', { name: 'a.docx' })).bytes })
          else await run(action, params)
        }
        bytes = (await run('export_document', { name: 'a.docx' })).bytes
        if (keep) fs.writeFileSync(path.join(keep, `${name.replace(/\W+/g, '-')}-${round}.docx`), bytes)
        const got = await looks(bytes)
        for (const [key, value] of Object.entries(expected)) assert.equal(got[key], value, `${key}, saved ${round} times`)
      }
      console.log('ok   ' + name)
    } catch (error) { failed++; console.error('FAIL ' + name + '\n     ' + String(error.message).replace(/\n/g, '\n     ')) }
  }
} finally { await browser.close(); server.close() }
if (failed) { console.error(failed + ' failed'); process.exit(1) }
console.log('all passed')
process.exit(0)   // the browser's connection can keep node waiting for minutes
