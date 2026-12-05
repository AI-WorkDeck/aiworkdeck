#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Per-revision DOCX round-trip guard on the real LOWA engine (dev-board#1939).
// Must stay green before and after any engine slimming: open each fixture with
// tracked changes, export it untouched, and compare every revision (kind,
// author, covered text, order, date), every comment, and the accept-all /
// reject-all text. Comparison rules: _revision-structure.mjs.
//
// Known losses are listed in KNOWN_LOSSES with the exact loss line. A listed
// loss that no longer happens fails too, so the list cannot go stale.
//
// The four stress fixtures (fixtures/contracts/gen-revision-stress.py: nested
// and merged table cells, footnotes/endnotes, headers/footers with PAGE fields,
// numbered mixed-language clauses) also have their source structure pinned in
// EXPECTED: every revision's story, kind, author and text in order, the
// accept-all / reject-all text of every story and its fields. So a fixture
// the comparator misreads fails before the engine is even asked.
//
// Typography: ja-JP / de-DE / fr-FR contracts edited with character-level
// tracked changes must keep local punctuation and (narrow) no-break spaces
// exactly, after accept and after reject (_typography-roundtrip.mjs).
//
// Run:  npm run test:lowa-revision-roundtrip      (from frontend/; prerequisites: _boot.mjs)
import fs from 'node:fs'
import JSZip from 'jszip'
import path from 'node:path'
import { fixture as layeredFixture, adjacentDeletions } from './_revision-fixture.mjs'
import { docxRevisionStructure, diffRevisionStructures } from './_revision-structure.mjs'
import { TYPOGRAPHY_CASES, runTypographyCase } from './_typography-roundtrip.mjs'
import { here, preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const file = (rel) => () => fs.readFileSync(path.resolve(here, rel))
const FIXTURES = {
  'synthetic all-kinds (contracts/revision-roundtrip.docx)': file('../../../fixtures/contracts/revision-roundtrip.docx'),
  'contracts/with-revisions.docx': file('../../../fixtures/contracts/with-revisions.docx'),
  'comment-batch-revisions.docx': file('fixtures/comment-batch-revisions.docx'),
  'merge/b13-rc086/other.docx': file('fixtures/merge/b13-rc086/other.docx'),
  'merge/b13b-real/main.docx (table cells)': file('fixtures/merge/b13b-real/main.docx'),
  'layered deletion over insertion': async () => Uint8Array.from(await layeredFixture(true)),
  'adjacent deletions by two authors': async () => Uint8Array.from(await adjacentDeletions()),
  'Word 365 w16du:dateUtc': wordDateUtcFixture,
  'stress: nested tables, gridSpan/vMerge cells': file('../../../fixtures/contracts/revision-stress-tables.docx'),
  'stress: footnotes and endnotes': file('../../../fixtures/contracts/revision-stress-notes.docx'),
  'stress: headers and footers with PAGE fields': file('../../../fixtures/contracts/revision-stress-headers.docx'),
  'stress: numbered clauses, zh/en, digits and percentages': file('../../../fixtures/contracts/revision-stress-clauses.docx'),
  // ja-JP / de-DE / fr-FR review corpus (dev-board#1957); also edited below.
  'contracts/ml-ja-JP-sales.docx': file('../../../fixtures/contracts/ml-ja-JP-sales.docx'),
  'contracts/ml-de-DE-liefervertrag.docx': file('../../../fixtures/contracts/ml-de-DE-liefervertrag.docx'),
  'contracts/ml-fr-FR-fourniture.docx': file('../../../fixtures/contracts/ml-fr-FR-fourniture.docx'),
}

// Source structure of the stress fixtures. Records: [story, kind[/where], author, text].
const LU = '陆知微', GU = '顾行舟'
const EXPECTED = {
  'stress: nested tables, gridSpan/vMerge cells': {
    records: [
      ['body', 'ins', LU, '及附属服务'], ['body', 'del', GU, '分期'],
      ['body', 'ins', LU, '30%'], ['body', 'del', GU, '70%'], ['body', 'ins', GU, '65%'],
      ['body', 'del', GU, '五十'], ['body', 'ins', LU, '六十'],
      ['body', 'ins', GU, '5%'], ['body', 'del', LU, '另行约定'], ['body', 'ins', GU, '验收合格后十日内支付'],
    ],
    body: {
      accepted: '附件一 价款与付款安排\n合同标的及附属服务\n金额\n付款安排\n首期30%\n尾款65%\n以验收为准\n人民币六十万元\n\n质保金5%\n\n验收合格后十日内支付\n以上金额均含税。',
      rejected: '附件一 价款与付款安排\n合同标的\n金额\n付款安排分期\n首期\n尾款70%\n以验收为准\n人民币五十万元\n\n质保金\n另行约定\n\n以上金额均含税。',
      fields: [],
    },
    stories: {},
  },
  'stress: footnotes and endnotes': {
    records: [
      ['body', 'ins', LU, '及仲裁规则'], ['body', 'ins', GU, ''], // the second: a tracked footnote reference
      ['footnotes', 'del', GU, '，不可延长'], ['footnotes', 'ins', LU, '，经双方书面同意可延长一次'], ['footnotes', 'ins', GU, '最新'],
      ['endnotes', 'del', LU, '香港、澳门特别行政区及台湾地区'], ['endnotes', 'ins', LU, '冲突法规则'],
    ],
    body: {
      accepted: '第一条 保密期限为三年。\n第二条 本协议适用中华人民共和国法律及仲裁规则。\n第三条 通知以书面形式送达。',
      rejected: '第一条 保密期限为三年。\n第二条 本协议适用中华人民共和国法律。\n第三条 通知以书面形式送达。',
      fields: [],
    },
    stories: {
      footnotes: {
        accepted: ' 自本协议生效之日起计算，经双方书面同意可延长一次。\n 送达地址以最新书面通知为准。',
        rejected: ' 自本协议生效之日起计算，不可延长。\n 送达地址以书面通知为准。',
        fields: [],
      },
      endnotes: { accepted: ' 不含冲突法规则。', rejected: ' 不含香港、澳门特别行政区及台湾地区。', fields: [] },
    },
  },
  'stress: headers and footers with PAGE fields': {
    records: [
      ['body', 'ins', LU, '双方确认。'],
      ['header:default', 'del', GU, '（初稿）'], ['header:default', 'ins', LU, '（第二稿）'],
      ['header:first', 'ins', GU, '（草案）'],
      ['footer:default', 'ins', LU, '，仅供内部审阅'],
      ['footer:first', 'del', LU, '机密'], ['footer:first', 'ins', GU, 'Page 1'],
    ],
    body: { accepted: '第一条 本协议正文。双方确认。\n第二条 第二页正文。', rejected: '第一条 本协议正文。\n第二条 第二页正文。', fields: [] },
    stories: {
      'header:default': { accepted: '保密协议 Confidentiality Agreement（第二稿）', rejected: '保密协议 Confidentiality Agreement（初稿）', fields: [] },
      'header:first': { accepted: '首页页眉 Cover（草案）', rejected: '首页页眉 Cover', fields: [] },
      'footer:default': { accepted: '第 2 页，仅供内部审阅', rejected: '第 2 页', fields: ['PAGE'] },
      'footer:first': { accepted: 'Page 1', rejected: '机密', fields: ['PAGE'] },
    },
  },
  'stress: numbered clauses, zh/en, digits and percentages': {
    records: [
      ['body', 'del', GU, '1,000,000'], ['body', 'ins', LU, '1,200,000'],
      ['body', 'del', GU, 'one million'], ['body', 'ins', LU, 'one million two hundred thousand'],
      ['body', 'del', LU, '30%'], ['body', 'ins', LU, '35%'],
      ['body', 'del', GU, '0.05%'], ['body', 'ins', GU, '0.1%'], ['body', 'del', LU, '0'], ['body', 'ins', LU, '5'],
      ['body', 'del', GU, '30'], ['body', 'ins', GU, '45'], ['body', 'del', GU, '三十'], ['body', 'ins', GU, '四十五'],
      ['body', 'ins/mark', LU, ''], ['body', 'ins', LU, '增值税税率为 6%（VAT 6%）。'],
      ['body', 'del/mark', GU, ''], ['body', 'del', GU, '本款删除 This sub-clause is deleted.'],
      ['body', 'del', LU, '7'], ['body', 'ins', LU, '5'],
    ],
    body: {
      accepted: '定义 Definitions\n“合同价款”（Contract Price）指人民币 1,200,000 元（RMB one million two hundred thousand）。\n预付款比例 Advance payment: 35%。\n'
        + '逾期违约金按日 0.1% 计算，上限为合同价款的 15%。\nPayment within 45 days（四十五日）。\n付款 Payment\n增值税税率为 6%（VAT 6%）。\n\n发票 Invoice: 收款后 5 个工作日内开具。',
      rejected: '定义 Definitions\n“合同价款”（Contract Price）指人民币 1,000,000 元（RMB one million）。\n预付款比例 Advance payment: 30%。\n'
        + '逾期违约金按日 0.05% 计算，上限为合同价款的 10%。\nPayment within 30 days（三十日）。\n付款 Payment\n\n本款删除 This sub-clause is deleted.\n发票 Invoice: 收款后 7 个工作日内开具。',
      fields: [],
    },
    stories: {},
  },
}
const expectedDiff = (exp, s) => {
  const out = []
  const got = s.records.map((r) => [r.story, r.kind + (r.where !== 'run' ? '/' + r.where : ''), r.author, r.text])
  if (JSON.stringify(got) !== JSON.stringify(exp.records)) out.push('source revisions ' + JSON.stringify(got) + ' != expected ' + JSON.stringify(exp.records))
  const views = { body: { accepted: s.accepted, rejected: s.rejected, fields: s.fields }, ...s.stories }
  for (const [name, v] of Object.entries({ body: exp.body, ...exp.stories })) {
    if (JSON.stringify(views[name]) !== JSON.stringify(v)) out.push(`source ${name} text/fields ${JSON.stringify(views[name])} != expected ${JSON.stringify(v)}`)
  }
  const extra = Object.keys(s.stories).filter((k) => !(k in exp.stories))
  if (extra.length) out.push('unexpected stories in source: ' + extra.join(', '))
  return out
}

// A Word 365 file: w:date is the author's local time (UTC+8 here), w16du:dateUtc the true instant.
async function wordDateUtcFixture() {
  const zip = await JSZip.loadAsync(fs.readFileSync(path.resolve(here, '../../../fixtures/contracts/with-revisions.docx')))
  const xml = (await zip.file('word/document.xml').async('string'))
    .replace(/<w:document\b/, '<w:document xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006" xmlns:w16du="http://schemas.microsoft.com/office/word/2023/wordml/word16du"')
    .replace(/(<w:(?:ins|del)\b[^>]*?w:date="([^"]+)")/g, (m, open, date) => open + ' w16du:dateUtc="' + new Date(Date.parse(date) - 8 * 3600000).toISOString().replace('.000', '') + '"')
  if (!/mc:Ignorable/.test(xml)) zip.file('word/document.xml', xml.replace('xmlns:w16du=', 'mc:Ignorable="w16du" xmlns:w16du='))
  return zip.generateAsync({ type: 'uint8array' })
}

// fixture name -> exact loss lines the engine is known to produce today.
const KNOWN_LOSSES = {
  // The engine has no w16du:dateUtc model and drops it on import (found 2026-12-04, r11);
  // w:date (local time, Word's convention) survives, so Word still shows the right time.
  'Word 365 w16du:dateUtc': [
    'dateUtc of del by Synthetic Editor "百分之十"',
    'dateUtc of ins by Synthetic Editor "百分之二十"',
    'dateUtc of ins by Synthetic Editor "新增：争议解决前双方应先行友好协商不少于十五个工作日。"',
  ],
}
const knownMatch = (line, known) => known.some((k) => line.startsWith(k + ':'))

preflight()
const server = await startServer({})
const browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  const tzOffsetMinutes = await page.evaluate(() => -new Date().getTimezoneOffset()) // now: the engine stamps with today's offset
  console.log('browser time zone offset (min): ' + tzOffsetMinutes)
  const exec = (a, p) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2 || {}), a, p)
  for (const [name, read] of Object.entries(FIXTURES)) {
    const bytes = await read()
    const loaded = await exec('load_document', { name: 'roundtrip.docx', bytes: Array.from(bytes) })
    if (!loaded.success) { failed++; console.log('FAIL ' + name + ': load ' + JSON.stringify(loaded)); continue }
    const out = await page.evaluate(async () => {
      const r = await window.__loExecutor.executeCommand('export_document', { name: 'roundtrip.docx' })
      return { success: r.success, bytes: Array.from(r.bytes || []) }
    })
    if (!out.success) { failed++; console.log('FAIL ' + name + ': export'); continue }
    const before = await docxRevisionStructure(bytes)
    const after = await docxRevisionStructure(Uint8Array.from(out.bytes))
    const { losses } = diffRevisionStructures(before, after)
    const misread = EXPECTED[name] ? expectedDiff(EXPECTED[name], before) : []
    if (misread.length) { failed++; console.log('FAIL ' + name + ': fixture does not read as expected'); for (const l of misread) console.log('    ' + l); continue }
    const known = KNOWN_LOSSES[name] || []
    const unexpected = losses.filter((l) => !knownMatch(l, known))
    const fixed = known.filter((k) => !losses.some((l) => l.startsWith(k + ':')))
    const summary = `${before.records.length} revisions, ${before.comments.length} comments`
    if (unexpected.length || fixed.length) {
      failed++
      console.log('FAIL ' + name + ' (' + summary + ')')
      for (const l of unexpected) console.log('    loss: ' + l)
      for (const l of fixed) console.log('    known loss no longer happens (remove it from KNOWN_LOSSES): ' + l)
    } else {
      console.log('PASS ' + name + ' (' + summary + (known.length ? `; ${known.length} known loss(es)` : '') + ')')
    }
    if (process.env.ROUNDTRIP_DUMP) {
      const dir = process.env.ROUNDTRIP_DUMP
      fs.mkdirSync(dir, { recursive: true })
      const slug = name.replace(/[^\w.-]+/g, '_')
      fs.writeFileSync(path.join(dir, slug + '.out.docx'), Uint8Array.from(out.bytes))
      fs.writeFileSync(path.join(dir, slug + '.json'), JSON.stringify({ before, after, losses }, null, 1))
    }
  }

  // Edited round trip: one new tracked insertion must leave every existing
  // revision intact, and the new one must be dated the way Word dates it:
  // w:date = the author's local wall-clock time followed by "Z" (MS-DOCX:
  // w16du:dateUtc carries the true UTC instant). Writing real UTC into w:date
  // would make Word show the revision off by the zone offset. CI runs at
  // TZ=Asia/Shanghai so the two cannot be confused.
  {
    const name = 'edited: one new insertion after load'
    const bytes = fs.readFileSync(path.resolve(here, '../../../fixtures/contracts/revision-roundtrip.docx'))
    const added = '新增尾句'
    await exec('load_document', { name: 'roundtrip.docx', bytes: Array.from(bytes) })
    await exec('load_document', { authorName: '陆知微' })
    await exec('set_track_changes', { on: true })
    await exec('goto', { type: 'end' })
    const stamped = new Date()
    const ins = await exec('insert_at_cursor', { text: added })
    const out = await page.evaluate(async () => {
      const r = await window.__loExecutor.executeCommand('export_document', { name: 'roundtrip.docx' })
      return { success: r.success, bytes: Array.from(r.bytes || []) }
    })
    const before = await docxRevisionStructure(bytes)
    const after = await docxRevisionStructure(Uint8Array.from(out.bytes))
    const fresh = after.records.filter((r) => r.kind === 'ins' && r.text === added)
    const rest = { ...after, records: after.records.filter((r) => !fresh.includes(r)), accepted: before.accepted, rejected: after.rejected }
    const { losses } = diffRevisionStructures(before, rest)
    const problems = [...losses]
    if (!ins.success || !out.success) problems.push('edit/export failed')
    if (after.accepted !== before.accepted + added) problems.push('accept-all text is not the original plus the new sentence')
    if (fresh.length !== 1 || fresh[0].author !== '陆知微') problems.push('expected one new insertion by 陆知微: ' + JSON.stringify(fresh))
    const shiftMin = fresh.length ? Math.round((Date.parse(fresh[0].date) - stamped.getTime()) / 60000) : NaN
    if (!(Math.abs(shiftMin - tzOffsetMinutes) <= 2)) {
      problems.push(`new revision w:date ${fresh[0]?.date} is not local wall-clock time (now ${stamped.toISOString()}, zone ${tzOffsetMinutes} min): Word would show it shifted`)
    }
    if (problems.length) { failed++; console.log('FAIL ' + name); for (const l of problems) console.log('    loss: ' + l) }
    else console.log(`PASS ${name} (new revision w:date is local wall-clock time, ${shiftMin} min from UTC, as Word writes it)`)
  }

  // Character-level tracked changes next to local punctuation and spacing (_typography-roundtrip.mjs).
  const exportDocx = async () => Uint8Array.from(await page.evaluate(async () => {
    const r = await window.__loExecutor.executeCommand('export_document', { name: 'typography.docx' })
    return Array.from(r.bytes || [])
  }))
  for (const c of TYPOGRAPHY_CASES) {
    const name = 'typography: ' + c.name
    const { problems, summary } = await runTypographyCase(c, path.resolve(here, '../../../fixtures/contracts'), exec, exportDocx)
    if (problems.length) { failed++; console.log('FAIL ' + name + ' (' + summary + ')'); for (const l of problems) console.log('    loss: ' + l) }
    else console.log('PASS ' + name + ' (' + summary + ')')
  }
} finally {
  await browser.close()
  await new Promise((r) => server.close(r))
}
console.log(failed ? `${failed} fixture(s) failed` : 'all fixtures round-trip')
process.exit(failed ? 1 : 0)
