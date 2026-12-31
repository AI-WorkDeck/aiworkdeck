#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Taking our own marks out of what the engine wrote is checked too (dev-board#3118). Through the host's own relay, in the
// real engine: twenty ordinary contracts are typed in and saved, and not one may be refused; then the engine's answer is
// spoiled so that the marks cannot be taken out, and the save must be refused, with a copy that opens and has every word.
//   node tests/lowa-e2e/docx-restore-check.mjs
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { docx, story } from './fixtures/untouched-text-docx.mjs'

const TYPED = 'ZQX改动处', keep = process.env.LOWA_E2E_OUT
const r = t => `<w:r><w:t xml:space="preserve">${t}</w:t></w:r>`
const p = (inner, properties = '') => `<w:p>${properties && `<w:pPr>${properties}</w:pPr>`}${inner}</w:p>`
let ids = 100
const by = (author = '李四') => `w:id="${ids++}" w:author="${author}" w:date="2026-12-01T00:00:00Z"`
const added = t => `<w:ins ${by()}>${r(t)}</w:ins>`
const deleted = t => `<w:del ${by()}><w:r><w:delText xml:space="preserve">${t}</w:delText></w:r></w:del>`
const field = (code, shown) => `<w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText xml:space="preserve"> ${code} </w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r>${r(shown)}<w:r><w:fldChar w:fldCharType="end"/></w:r>`
const nested = field('IF </w:instrText></w:r>' + field('DOCPROPERTY Kind', '买卖') + '<w:r><w:instrText xml:space="preserve"> = "买卖" "货款" "费用"', '货款')
const realigned = inner => p(inner, `<w:jc w:val="center"/><w:pPrChange ${by()}><w:pPr><w:jc w:val="left"/></w:pPr></w:pPrChange>`)
const table = rows => `<w:tbl><w:tblPr><w:tblW w:w="9000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4500"/><w:gridCol w:w="4500"/></w:tblGrid>${rows.map(cells => `<w:tr>${cells.map(t => `<w:tc><w:tcPr><w:tcW w:w="4500" w:type="dxa"/></w:tcPr>${t}</w:tc>`).join('')}</w:tr>`).join('')}</w:tbl>`
const sect = (type = '') => `<w:sectPr><w:headerReference w:type="default" r:id="header1"/><w:footerReference w:type="default" r:id="footer1"/>${type && `<w:type w:val="${type}"/>`}<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1800" w:bottom="1440" w:left="1800" w:header="851" w:footer="992" w:gutter="0"/></w:sectPr>`

const KINDS = ['买卖', '租赁', '借款', '承揽', '建设工程施工', '运输', '技术开发', '技术许可', '保管', '仓储', '委托', '物业服务', '中介', '合伙', '保证', '保理', '融资租赁', '赠与', '劳动', '股权转让']
/** What contracts are usually made of; the `i`th bit of the number says whether the contract has the `i`th of them. */
const PARTS = [
  () => p(r('签订日期：') + field('DATE \\@ "yyyy年M月d日"', '2026年3月5日') + r('，合同编号：') + field('DOCPROPERTY 合同编号 \\* MERGEFORMAT', 'HT-0305')),
  () => p(r('图 ') + field('SEQ Figure \\* ARABIC', '1') + r(' 交付流程')) + p(r('价款按照本合同支付，') + nested + r('以人民币结算。')),
  () => p(r('付款期限为') + deleted('三十日') + added('十五日') + r('，自验收合格之日起算。')) + realigned(deleted('原先的') + r('违约责任')),
  () => table([[p(r('甲方（盖章）：')), p(r('乙方（盖章）：'))], [p(r('签字：') + '<w:r><w:rPr><w:u w:val="single"/></w:rPr><w:tab/></w:r>'), p(r('日期：'))]]),
  () => p(r('以下为附件。'), sect()) + p(r('附件一　报价单')) + p(r('单价以本表为准。'), sect('oddPage')),
]
async function contract(i, more = '') {
  const clauses = Array.from({ length: 12 }, (_, n) => p(r(`第${n + 1}条　双方就${KINDS[i]}事项约定如下，编号 ${i + 1}-${n + 1}。任何一方变更本条，应当提前书面通知对方。`)))
  const parts = PARTS.filter((_, bit) => (i + 1) >> bit & 1).map(part => part())
  parts.forEach((part, n) => clauses.splice(3 + n * 3, 0, part))
  return docx(p(r(KINDS[i] + '合同'), '<w:jc w:val="center"/>') + clauses.join('') + more + p(r('本合同一式两份，双方各执一份。')) + sect(), {
    headers: { header1: p(r(KINDS[i] + '合同　保密')), footer1: p(r('第 ') + field('PAGE', '1') + r(' 页，共 ') + field('NUMPAGES', '1') + r(' 页')) },
  })
}

/** Every word of the file, whoever added or deleted it; not page numbers, which follow the layout, nor the answer of a field in another's code (买卖). */
const words = async bytes => {
  const { body, sections } = await story(bytes)
  return JSON.stringify([body, sections]).replace(/(?:ins|del) [^{}]*\{|[{}]/g, '').replace(/第 \d+ 页，共 \d+ 页/g, '第 # 页，共 # 页').replace('买卖货款', '货款')
}
const marks = async bytes => {
  const zip = await JSZip.loadAsync(bytes), found = []
  for (const { name } of Object.values(zip.files)) if (/^word\/[^/]+\.xml$/.test(name)) found.push(...(await zip.file(name).async('string')).match(/ADDIN\s+awd\w?|_awd\w*|[\u2062-\u2064]/g) || [])
  return found
}

preflight()
if (keep) fs.mkdirSync(keep, { recursive: true })
const server = await startServer(), browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  let receive, spoil = null, written
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await page.evaluate(async (a, q, b64) => {
      if (b64) q.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, q) }
      if (result.bytes) result.bytes = btoa(Array.from(new Uint8Array(result.bytes), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    if (answer.bytes) answer.bytes = written = new Uint8Array(Buffer.from(answer.bytes, 'base64'))
    return action === 'export_document' && spoil ? spoil(answer) : answer
  }
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params }) => { inPage(action, params).then(result => receive({ __lo, type: 'result', reqId, result })) },
  })
  const run = async (action, params) => {
    const result = await relay.executeCommand(action, params)
    assert.equal(result.success, true, action + ': ' + JSON.stringify(result).slice(0, 300))
    return result
  }
  const check = async (name, body) => {
    try { console.log('PASS', name, await body() || '') } catch (error) { failed++; console.log('FAIL', name, '\n' + error.message.slice(0, 1500)) }
  }

  let refused = 0, putBack = 0
  for (let i = 0; i < KINDS.length; i++) {
    await check(`contract ${i + 1}`, async () => {
      const source = await contract(i), before = await words(source)
      await run('load_document', { name: 'a.docx', bytes: source })
      await run('insert_at_cursor', { text: TYPED })
      const saved = await relay.executeCommand('export_document', { name: 'a.docx' })
      if (!saved.success) refused++
      assert.equal(saved.success, true, saved.code)
      if (keep) fs.writeFileSync(path.join(keep, `contract-${i + 1}.docx`), saved.bytes)
      const after = await words(saved.bytes)
      assert.ok(after.includes(TYPED))
      assert.equal(after.replace(TYPED, ''), before)
      assert.equal((await marks(saved.bytes)).join(' '), '')
      if (saved.bytes !== written) putBack++
      return saved.bytes === written ? '(as the engine wrote it)' : '(our marks taken out)'
    })
  }
  console.log(`${KINDS.length} ordinary contracts saved: ${refused} refused; in ${putBack} our marks were taken out`)
  assert.ok(putBack >= 10, 'most of them go through the check this is about')

  const spoiled = {
    'after the check: a change put back as XML that cannot be read': result => {
      assert.ok(result.revisionMarks?.length, 'the engine says where it may have left a change out')
      return { ...result, revisionMarks: result.revisionMarks.map(mark => ({ ...mark, changes: mark.changes.map(change => ({ ...change, author: '李四\u0001' })) })) }
    },
    'before the check: a field code that cannot be read back': async result => {
      const zip = await JSZip.loadAsync(result.bytes), xml = await zip.file('word/document.xml').async('string')
      const bad = xml.replace(/ADDIN(\s+)awdx [^<"]*/, 'ADDIN$1awdx %%%')
      assert.notEqual(bad, xml, 'the field that holds another is a code of ours')
      return { ...result, bytes: await zip.file('word/document.xml', bad).generateAsync({ type: 'uint8array' }) }
    },
  }
  for (const [name, change] of Object.entries(spoiled)) {
    await check(name, async () => {
      // Dates, nested fields, tracked changes, and paragraphs the engine leaves the deletion out of.
      const source = await contract(6, Array.from({ length: 7 }, (_, n) => realigned(deleted(`原第${n + 1}款`) + r('改后的条款'))).join(''))
      const before = await words(source)
      await run('load_document', { name: 'a.docx', bytes: source })
      await run('insert_at_cursor', { text: TYPED })
      spoil = change
      let saved
      try { saved = await relay.executeCommand('export_document', { name: 'a.docx' }) } finally { spoil = null }
      assert.deepEqual([saved.success, saved.code, saved.bytes], [false, 'DOCX_INVALID_XML', undefined], 'refused, and nothing to write over the file')
      assert.ok(saved.copy?.length, 'with a copy')
      if (keep) fs.writeFileSync(path.join(keep, `copy-${name.split(' ')[0]}.docx`), saved.copy)
      const text = await words(saved.copy)
      assert.ok(text.includes(TYPED), 'the last edit is in the copy')
      assert.equal(text.replace(TYPED, ''), before, 'every word is in the copy')
      assert.equal((await marks(saved.copy)).join(' '), '', 'none of our marks is')
      await run('load_document', { name: 'copy.docx', bytes: saved.copy })
      assert.equal((await words((await run('export_document', { name: 'copy.docx' })).bytes)).replace(TYPED, ''), before, 'the copy opens and saves again')
    })
  }
} finally { await browser.close(); server.close() }
if (failed) { console.error(failed + ' failed'); process.exit(1) }
console.log('all passed')
