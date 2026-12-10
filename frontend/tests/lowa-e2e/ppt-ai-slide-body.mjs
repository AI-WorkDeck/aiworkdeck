#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2151: slides the AI adds (slide_add_page title/body) use the layout's own placeholders, like a slide a
// user adds: the body is a presentation.OutlinerShape that follows the theme, bullet levels come from "- " indentation,
// earlier slides keep their content, and text + levels survive save as .pptx and reopen. Two themes.
// Unmarked lines are plain text (no bullet); slide_set_shape_text and text boxes follow the same "- " contract and
// the tool result reports the real level/bullet of each paragraph (dev-board#2151 send-back).
import assert from 'node:assert/strict'
import AdmZip from 'adm-zip'
import fs from 'node:fs'
import path from 'node:path'
import { here, preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

// titlePt: the deck's own content-slide titles (case-report: 44pt); a deck without one gets 44pt (the PPTX master
// titleStyle size, which the engine drops on import).
const THEMES = [
  { file: path.resolve(here, '../../../backend/src/main/resources/new-document/blank-16x9.pptx'), titlePt: 44 },
  { file: path.resolve(here, '../../../scripts/eval/fixtures/case-report.pptx'), titlePt: 44 },
]
const DECK = [
  { title: '案件概况', body: '- 原告：甲公司\n  - 住所地：北京\n  - 法定代表人：张三\n- 被告：乙公司' },
  { title: '争议焦点', body: '合同是否解除\n违约金是否过高' },
  { title: '下一步安排' },
]
const LEVELS = [[0, 1, 1, 0], [0, 0], []]
const BULLETS = [[true, true, true, true], [false, false], []]
const TEXTS = [['原告：甲公司', '住所地：北京', '法定代表人：张三', '被告：乙公司'], ['合同是否解除', '违约金是否过高'], []]
// Slide 4: body rewritten with slide_set_shape_text, plus a text box with a sub-level and a plain line.
const REWRITE = '- 书证\n  - 合同原件\n  - 付款凭证\n- 证人证言'
const REWRITE_PARAS = [['书证', 0, true], ['合同原件', 1, true], ['付款凭证', 1, true], ['证人证言', 0, true]]
const BOX = '- 第一点\n  - 细节\n备注一行'
const BOX_PARAS = [['第一点', 0, true], ['细节', 1, true], ['备注一行', 0, false]]

preflight()
// Test-only read: shape types and paragraph outline levels (slide_get_page reports neither).
const server = await startServer({ patchServed(url, b) {
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(b.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_slide_shapes"'))
  if (url !== '/office_thread.js') return b
  const s = b.toString()
  const anchor = 'const EXEC = {'
  assert.equal(s.split(anchor).length, 2, 'EXEC anchor')
  return Buffer.from(s.replace(anchor, anchor + ` debug_slide_shapes(p) {
    const page = xModel.getDrawPages().getByIndex(p.slideNumber - 1); const shapes = [];
    for (let i = 0; i < page.getCount(); i++) {
      const sh = page.getByIndex(i); const paras = [];
      try { const en = sh.getText().createEnumeration(); while (en.hasMoreElements()) { const q = en.nextElement();
        // A plain paragraph reopened from .pptx (buNone) has no level: read it as -1 (no list).
        let level = -1; try { const n = Number(q.getPropertyValue('NumberingLevel')); if (Number.isFinite(n)) level = n; } catch (e) {}
        let isNum = null; try { isNum = q.getPropertyValue('NumberingIsNumber'); } catch (e) {}
        paras.push({ text: String(q.getString()), level, bullet: level >= 0 && isNum !== false }); } } catch (e) {}
      let ch = null; try { const c = sh.getText().createTextCursor(); c.gotoStart(false); c.gotoEnd(false); ch = Number(c.getPropertyValue('CharHeight')); } catch (e) {}
      const ps = sh.getPosition(), sz = sh.getSize();
      shapes.push({ type: String(sh.getShapeType()), paras, ch, top: ps.Y, bottom: ps.Y + sz.Height });
    }
    return { success: true, shapes };
  },`))
} })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => {
  console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  — ' + detail : ''))
  if (!ok) failures++
}
const T = 'com.sun.star.presentation.TitleTextShape', O = 'com.sun.star.presentation.OutlinerShape'
const triples = paras => JSON.stringify(paras.filter(q => q.text.trim()).map(q => [q.text, Math.max(0, q.level), q.bullet]))

try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.equal(r && r.success, true, a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  const bytesOf = (action, p = {}) => page.evaluate(async (a2, p2) => {
    const r = await window.__loExecutor.executeCommand(a2, p2)
    const b = r && r.bytes ? new Uint8Array(r.bytes.buffer || r.bytes, r.bytes.byteOffset || 0, r.bytes.byteLength || r.bytes.length) : null
    return b ? Array.from(b) : null
  }, action, p)
  const shapesOf = async n => (await ok('debug_slide_shapes', { slideNumber: n })).shapes
  const textOf = shapes => shapes.map(s => s.paras.map(q => q.text).join('|')).join(' / ')

  for (const { file, titlePt } of THEMES) {
    const name = path.basename(file)
    await ok('load_document', { name, bytes: Array.from(fs.readFileSync(file)) })
    const n0 = (await ok('slide_get_overview')).slides.length
    const before = []
    for (let n = 1; n <= n0; n++) before.push(textOf(await shapesOf(n)))

    for (const slide of DECK) await ok('slide_add_page', slide)
    const s4 = (await ok('slide_add_page', { title: '证据', body: '待补' })).slideNumber
    const bodyName = (await ok('slide_get_page', { slideNumber: s4 })).shapes.find(s => (s.text || '').includes('待补')).shapeName
    const set = await ok('slide_set_shape_text', { slideNumber: s4, shapeName: bodyName, text: REWRITE })
    check(`${name}: slide_set_shape_text reports real levels/bullets`, triples(set.paragraphs || []) === JSON.stringify(REWRITE_PARAS), JSON.stringify(set))
    const box = await ok('slide_add_text_box', { slideNumber: s4, text: BOX, left: 60, top: 440, width: 600, height: 80 })
    check(`${name}: slide_add_text_box reports real levels/bullets`, triples(box.paragraphs || []) === JSON.stringify(BOX_PARAS), JSON.stringify(box))
    const verify = async (stage) => {
      for (let n = 1; n <= n0; n++) {
        check(`${name} ${stage}: original slide ${n} keeps its content`, textOf(await shapesOf(n)) === before[n - 1])
      }
      for (let k = 0; k < DECK.length; k++) {
        const shapes = await shapesOf(n0 + k + 1)
        const title = shapes.find(s => s.type === T)
        check(`${name} ${stage}: AI slide ${k + 1} title is the layout title placeholder`, !!title && title.paras[0]?.text === DECK[k].title,
          JSON.stringify(shapes.map(s => [s.type, s.paras.map(q => q.text)])))
        const body = shapes.find(s => s.type === O)
        check(`${name} ${stage}: AI slide ${k + 1} title matches the deck (${titlePt}pt) and sits above the body`,
          !!title && Math.abs(title.ch - titlePt) < 0.5 && (!body || title.bottom <= body.top),
          JSON.stringify({ ch: title && title.ch, title: title && [title.top, title.bottom], body: body && [body.top, body.bottom] }))
        if (!DECK[k].body) {
          check(`${name} ${stage}: title-only AI slide has no body shape`, !body && shapes.length === 1, JSON.stringify(shapes.map(s => s.type)))
          continue
        }
        check(`${name} ${stage}: AI slide ${k + 1} body is a presentation.OutlinerShape, no extra text box`,
          !!body && shapes.length === 2, JSON.stringify(shapes.map(s => s.type)))
        if (!body) continue
        check(`${name} ${stage}: AI slide ${k + 1} body text and bullet levels`,
          JSON.stringify(body.paras.map(q => q.text)) === JSON.stringify(TEXTS[k]) &&
          JSON.stringify(body.paras.map(q => Math.max(0, q.level))) === JSON.stringify(LEVELS[k]), JSON.stringify(body.paras))
        check(`${name} ${stage}: AI slide ${k + 1} bullets only on "- " lines`,
          JSON.stringify(body.paras.map(q => q.bullet)) === JSON.stringify(BULLETS[k]), JSON.stringify(body.paras))
      }
      const s4shapes = await shapesOf(n0 + DECK.length + 1)
      const body4 = s4shapes.find(s => s.type === O)
      check(`${name} ${stage}: set_shape_text on the body placeholder keeps sub-levels`,
        !!body4 && triples(body4.paras) === JSON.stringify(REWRITE_PARAS), JSON.stringify(body4 && body4.paras))
      const box4 = s4shapes.find(s => s.paras.some(q => q.text === '细节'))
      check(`${name} ${stage}: text box has a real sub-level and a plain line`,
        !!box4 && triples(box4.paras) === JSON.stringify(BOX_PARAS), JSON.stringify(box4 && box4.paras))
    }
    await verify('after adding')
    const out = await bytesOf('export_document', { name })
    check(`${name}: exported as .pptx`, !!out && out.length > 1000)
    // The saved file itself: sub-points carry lvl="1", plain lines carry buNone (what PowerPoint and Q read).
    const zip = new AdmZip(Buffer.from(out))
    const paraXml = (n, needle) => {
      const xml = zip.readAsText(`ppt/slides/slide${n}.xml`)
      return (xml.match(/<a:p>[\s\S]*?<\/a:p>/g) || []).find(p => p.includes(needle)) || ''
    }
    check(`${name}: saved sub-point has lvl="1"`, /<a:pPr[^>]*lvl="1"/.test(paraXml(n0 + 1, '住所地')), paraXml(n0 + 1, '住所地').slice(0, 300))
    check(`${name}: saved plain line has no bullet`, /<a:buNone\/>/.test(paraXml(n0 + 2, '合同是否解除')), paraXml(n0 + 2, '合同是否解除').slice(0, 300))
    check(`${name}: saved rewritten sub-point has lvl="1"`, /<a:pPr[^>]*lvl="1"/.test(paraXml(n0 + 4, '合同原件')), paraXml(n0 + 4, '合同原件').slice(0, 300))
    await ok('load_document', { name, bytes: out })
    await verify('after save as .pptx and reopen')
  }
} finally {
  await browser.close(); server.close()
}
console.log(failures ? `\n${failures} failed` : '\nall passed')
process.exit(failures ? 1 : 0)
