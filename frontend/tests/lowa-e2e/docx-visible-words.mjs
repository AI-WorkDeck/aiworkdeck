#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Words that stay in the file but that Word would no longer show, or show otherwise (dev-board#3200): vertical text boxes,
// letters in old groups. Through the host's own relay, in the real engine: every sample is
// opened and saved three times over, and must look the same in each file; what the user changes must stay changed.
//   node tests/lowa-e2e/docx-visible-words.mjs
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { docx } from './fixtures/untouched-text-docx.mjs'

const keep = process.env.LOWA_E2E_OUT, MS = 'http://schemas.microsoft.com/office/word/2010/wordprocessing'
const NS = `xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006" xmlns:wps="${MS}Shape" xmlns:wpg="${MS}Group"`
const VML = 'xmlns:v="urn:schemas-microsoft-com:vml" xmlns:o="urn:schemas-microsoft-com:office:office"'
const r = (t, properties = '') => `<w:r>${properties && `<w:rPr>${properties}</w:rPr>`}<w:t xml:space="preserve">${t}</w:t></w:r>`
const p = inner => `<w:p>${inner}</w:p>`

// ---- boxes. Four margins of their own, in EMU; the engine counts in hundredths of a millimetre (360 EMU).
const SIDES = ['lIns', 'tIns', 'rIns', 'bIns'], MARGINS = [38160, 254160, 88920, 507960], INSET = '3pt,20pt,7pt,40pt', SIZE = 'cx="1143000" cy="3600000"'
const wsp = (vert, inner, { margins = true, name = '', rot = 0 } = {}) => `<wps:wsp>${name && `<wps:cNvPr id="9" name="${name}"/>`}<wps:cNvSpPr txBox="1"/><wps:spPr><a:xfrm${rot && ` rot="${rot}"` || ''}><a:off x="0" y="0"/><a:ext ${SIZE}/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></wps:spPr><wps:txbx><w:txbxContent>${inner}</w:txbxContent></wps:txbx><wps:bodyPr rot="0" vert="${vert}" wrap="square"${margins ? SIDES.map((side, i) => ` ${side}="${MARGINS[i]}"`).join('') : ''} anchor="t"/></wps:wsp>`
let ids = 1
const anchor = (kind, inner) => `<w:r><mc:AlternateContent ${NS}><mc:Choice Requires="${kind === 'Shape' ? 'wps' : 'wpg'}"><w:drawing><wp:anchor distT="0" distB="0" distL="0" distR="0" simplePos="0" relativeHeight="2" behindDoc="0" locked="0" layoutInCell="1" allowOverlap="1"><wp:simplePos x="0" y="0"/><wp:positionH relativeFrom="column"><wp:posOffset>900000</wp:posOffset></wp:positionH><wp:positionV relativeFrom="paragraph"><wp:posOffset>300000</wp:posOffset></wp:positionV><wp:extent ${SIZE}/><wp:wrapNone/><wp:docPr id="${ids}" name="框 ${ids++}"/><a:graphic><a:graphicData uri="${MS}${kind}">${inner}</a:graphicData></a:graphic></wp:anchor></w:drawing></mc:Choice></mc:AlternateContent></w:r>`
const single = (vert, options) => p(r('正文') + anchor('Shape', wsp(vert, p(r('竖字ab')), options)) + r('在后'))
const group = (...boxes) => p(r('正文') + anchor('Group', `<wpg:wgp><wpg:cNvGrpSpPr/><wpg:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext ${SIZE}/><a:chOff x="0" y="0"/><a:chExt ${SIZE}/></a:xfrm></wpg:grpSpPr>${boxes.join('')}</wpg:wgp>`) + r('在后'))
const place = 'position:absolute;margin-left:80pt;margin-top:40pt;width:90pt;height:283pt;z-index:1'
const textbox = (style, inner, inset = INSET) => `<v:textbox${style && ` style="${style}"`}${inset && ` inset="${inset}"`}><w:txbxContent>${inner}</w:txbxContent></v:textbox>`
const oldBox = (style, inset) => p(r('正文') + `<w:r><w:pict><v:rect ${VML} id="r1" style="${place}">${textbox(style, p(r('竖字ab')), inset)}</v:rect></w:pict></w:r>` + r('在后'))
const oldGroup = (style, inner) => p(r('正文') + `<w:r><w:pict><v:group ${VML} id="g1" style="${place}" coordorigin="0,0" coordsize="1800,5660"><v:rect style="position:absolute;left:0;top:0;width:1800;height:5660">${textbox(style, inner)}</v:rect></v:group></w:pict></w:r>` + r('在后'))
/** Like a side bar: aligned with the right of the page, and wider than the box in it. */
const sideBar = p(r('正文') + `<w:r><w:pict><v:group ${VML} id="g1" style="position:absolute;margin-left:627pt;margin-top:-44pt;width:150pt;height:283pt;z-index:1;mso-position-horizontal:right;mso-position-horizontal-relative:page" coordorigin="9211,0" coordsize="3000,5660"><v:rect style="position:absolute;left:10080;top:0;width:1800;height:5660" filled="f" stroked="f">${textbox('layout-flow:vertical', p(r('竖字ab')))}</v:rect></v:group></w:pict></w:r>` + r('在后'))
const DOWN = 'layout-flow:vertical', UP = DOWN + ';mso-layout-flow-alt:bottom-to-top', DEFAULTS = [91440, 45720, 91440, 45720]
const THEME = '<w:rFonts w:asciiTheme="majorHAnsi" w:eastAsiaTheme="majorEastAsia" w:hAnsiTheme="majorHAnsi" w:cstheme="majorBidi"/>'

/** What Word shows of the boxes. */
async function looks(bytes) {
  const whole = await (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string'), xml = whole.replace(/<mc:Fallback>(?:(?!<\/mc:Fallback>)[^])*<\/mc:Fallback>/g, '')
  return {
    boxes: [...xml.matchAll(/<wps:wsp>((?:(?!<\/wps:wsp>)[^])*)/g)].map(([, box]) => {
      const tag = box.match(/<wps:bodyPr[^>]*>/)[0], of = name => tag.match(new RegExp('\\s' + name + '="([^"]*)"'))?.[1]
      return [of('vert') || 'horz', ...SIDES.map((side, i) => +(of(side) ?? DEFAULTS[i]))]
    }),
    letters: [...xml.matchAll(/<w:txbxContent>((?:(?!<\/w:txbxContent>)[^])*)/g)].map(([, box]) => [...box.matchAll(/<w:r>(?:<w:rPr>((?:(?!<\/w:rPr>)[^])*)<\/w:rPr>)?<w:t[^>]*>([^<]*)/g)].map(([, own = '', text]) =>
      [text, own.match(/w:asciiTheme="(\w+)"/)?.[1] || own.match(/w:ascii="([^"]+)"/)?.[1] || '', (own.match(/w:(?:caps|smallCaps)(?=[ /])/) || [''])[0]].join('|'))),
    colors: [...xml.matchAll(/<w:color [^>]*w:themeColor="(\w+)"/g)].map(m => m[1]).join(),
    room: [...xml.matchAll(/<wp:effectExtent ([^>]*)\/>/g)].map(m => m[1].replace(/[^\d ]/g, '')).join(),
    names: [...xml.matchAll(/<wps:cNvPr [^>]*name="([^"]*)"/g)].map(m => m[1]).join(),
    ours: whole.match(/_awd\w*/g),
  }
}

/** A margin counts as the same when it is the same in hundredths of a millimetre or in twips. */
const near = (box, expected) => box.map((x, i) => Math.abs(x - expected[i]) < 400 ? expected[i] : x)
const boxes = (...verts) => ({ boxes: verts.map(vert => [vert, ...MARGINS]) })
const CASES = {
  ...Object.fromEntries(['vert', 'eaVert', 'vert270'].map(vert => [`a box, ${vert}`, [single(vert), boxes(vert)]])),
  'a box with the usual margins': [single('vert', { margins: false }), { boxes: [['vert', ...DEFAULTS]] }],
  'a turned box': [single('vert270', { rot: 5400000 }), boxes('vert270')],
  'a turned box, downwards': [single('vert', { rot: 16200000 }), boxes('vert')],
  'a turned box beside words like our marks': [single('vert270', { rot: 5400000 }) + p(r('见 _awdvert_note')), { ...boxes('vert270'), ours: ['_awdvert_note'] }],
  'a horizontal box': [single('horz'), boxes('horz')],
  'an old box': [oldBox(DOWN), boxes('eaVert')],
  'an old box, upwards, with the usual margins': [oldBox(UP, ''), { boxes: [['vert270', ...DEFAULTS]] }],
  'an old box, upwards, with one of the usual margins': [oldBox(UP, '3.6pt,,14.4pt,7.2pt'), { boxes: [['vert270', 45720, 45720, 182880, 91440]] }],
  'an old group': [oldGroup(DOWN, p(r('竖字ab'))), boxes('vert')],
  'an old group, upwards': [oldGroup(UP, p(r('竖字ab'))), boxes('vert270')],
  'an old group, upright': [oldGroup(DOWN + '-ideographic', p(r('竖字ab'))), boxes('eaVert')],
  'a horizontal old group': [oldGroup('', p(r('横字ab'))), boxes('horz')],
  'a group with boxes of every direction': [group(...['vert', 'horz', 'eaVert', 'vert270', 'mongolianVert'].map((vert, i) => wsp(vert, p(r('字' + i)), { name: i % 2 ? '' : '框' + i }))),
    { ...boxes('vert', 'horz', 'eaVert', 'vert270', 'mongolianVert'), names: '框0,,框2,,框4' }],
  'capitals and a theme font in an old group': [oldGroup(DOWN, p(r('ab', THEME + '<w:caps/>') + r('cd') + r('ef', '<w:smallCaps/>')) + p(r('Georgia', '<w:rFonts w:ascii="Georgia" w:hAnsi="Georgia"/>'))),
    { ...boxes('vert'), letters: got => assert.deepEqual([got[0][0], got[0].at(-2).split('|')[2], got[0].at(-1)], ['ab|majorHAnsi|w:caps', 'w:smallCaps', 'Georgia|Georgia|']) }],
  'a color of the theme in an old group': [oldGroup(DOWN, p(r('ab', '<w:color w:val="575F6D" w:themeColor="text2"/>'))), { ...boxes('vert'), colors: 'text2' }],
  'an old group at the right of the page': [sideBar, { ...boxes('vert'), room: '0 0 0 0' }],
}

const SHAPES = `const all = [], add = s => { if (s.getCount) for (let i = 0; i < s.getCount(); i++) add(s.getByIndex(i)); else all.push(s) }; add(xModel.getDrawPage());`
/** The sample, what the user does to it, and what it then looks like. */
const EDITS = {
  'the user sets the left margin of a vertical box': [single('vert'), SHAPES + `all[0].setPropertyValue('TextLeftDistance', 1000)`, { boxes: [['vert', 360000, ...MARGINS.slice(1)]] }],
  'the user turns a turned box back': [single('vert270', { rot: 5400000 }), SHAPES + `all[0].setPropertyValue('RotateAngle', 0)`, { boxes: [['horz', ...MARGINS]] }],
  'the user sets the left margin of a box in an old group': [oldGroup(DOWN, p(r('竖字ab'))), SHAPES + `all[0].setPropertyValue('TextLeftDistance', 1000)`, { boxes: [['vert', 360000, ...MARGINS.slice(1)]] }],
  'the user gives letters in an old group another color': [oldGroup(DOWN, p(r('ab', '<w:color w:val="575F6D" w:themeColor="text2"/>'))), SHAPES + `const c = all[0].createTextCursor(); c.gotoEnd(true); c.setPropertyValue('CharColor', 0xff0000)`, { ...boxes('vert'), colors: '' }],
  'the user gives letters in an old group another font': [oldGroup(DOWN, p(r('ab', THEME + '<w:caps/>'))), SHAPES + `const c = all[0].createTextCursor(); c.gotoEnd(true); c.setPropertyValue('CharFontName', 'Arial')`, { letters: [['ab|Arial|w:caps']] }],
}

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
  for (const [name, given] of [...Object.entries(CASES), ...Object.entries(EDITS)]) {
    const body = given[0], expected = given.at(-1), edit = given.length > 2 && given[1]
    try {
      let bytes = await docx(body)
      for (let round = 1; round <= 3; round++) {
        await run('load_document', { name: 'a.docx', bytes })
        if (edit && round === 1) await run('probe_js', { code: edit })
        bytes = (await run('export_document', { name: 'a.docx' })).bytes
        if (keep) fs.writeFileSync(path.join(keep, `${name.replace(/\W+/g, '-')}-${round}.docx`), bytes)
        const got = await looks(bytes)
        for (const [key, value] of Object.entries({ ours: null, ...expected })) {
          if (typeof value === 'function') value(got[key])
          else assert.deepEqual(got[key] && key === 'boxes' ? got[key].map((box, i) => near(box, value[i] || [])) : got[key], value, `${key}, saved ${round} times`)
        }
      }
      console.log('ok   ' + name)
    } catch (error) { failed++; console.error('FAIL ' + name + '\n     ' + String(error.message).replace(/\n/g, '\n     ')) }
  }
} finally { await browser.close(); server.close() }
if (failed) { console.error(failed + ' failed'); process.exit(1) }
console.log('all passed')
process.exit(0)   // the browser's connection can keep node waiting for minutes
