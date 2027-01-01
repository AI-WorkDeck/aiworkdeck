#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3097 real-engine regression: a clause whose bold title and plain body share one paragraph, parted by a
// soft line break. The AI changes some words of it; the whole clause used to be struck and typed again in one format.
// Only the words that differ may be tracked, new text has the format of its place, reject all gives the original back
// and accept all gives exactly the text the AI asked for. Everything is read in the exported DOCX itself.
//
// Run:  npm run test:lowa-soft-break        (from frontend/)
// Prerequisites and env as run.mjs (dist/zetaoffice + engine + Chrome, see _boot.mjs).
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const PKG = 'http://schemas.openxmlformats.org/package/2006/'
const OFFICE = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const TYPE = 'application/vnd.openxmlformats-officedocument.wordprocessingml.'
// Documents are written the way read() shows them: *bold 14 pt*, b(bold), s(14 pt), _underlined_, ⏎ soft break,
// 〔the words a comment stands on〕{the comment}, ¶ end of a paragraph
const FORMAT = { '*': '<w:b/><w:sz w:val="28"/>', b: '<w:b/>', s: '<w:sz w:val="28"/>', _: '<w:u w:val="single"/>' }
const COMMENT = 'Comment to retain'
const runs = (line) => line.split(/(\*[^*]*\*|_[^_]*_|[bs]\([^)]*\)|〔|〕\{[^}]*\})/).filter(Boolean).map((part) => {
  if (part === '〔') return '<w:commentRangeStart w:id="4"/>'
  if (part[0] === '〕') return '<w:commentRangeEnd w:id="4"/><w:r><w:commentReference w:id="4"/></w:r>'
  const kind = /^(\*.*\*|_.*_|[bs]\(.*\))$/.test(part) ? part[0] : ''
  const text = (kind ? part.slice(/[bs]/.test(kind) ? 2 : 1, -1) : part).split('⏎').map((t) => t && '<w:t xml:space="preserve">' + t + '</w:t>').join('<w:br/>')
  return '<w:r>' + (kind ? '<w:rPr>' + FORMAT[kind] + '</w:rPr>' : '') + text + '</w:r>'
}).join('')
const para = (line, props) => '<w:p>' + (props || '') + runs(line) + '</w:p>'
const numbered = (line) => para(line, '<w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="1"/></w:numPr></w:pPr>')
const table = (line) => '<w:tbl><w:tblPr><w:tblW w:w="9000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4500"/><w:gridCol w:w="4500"/></w:tblGrid><w:tr>' +
  [para('甲'), para(line)].map((p) => '<w:tc><w:tcPr><w:tcW w:w="4500" w:type="dxa"/></w:tcPr>' + p + '</w:tc>').join('') + '</w:tr></w:tbl>' + para('表后')
const others = (kind, inner) => '<w:' + kind + ' w:id="5" w:author="Original Reviewer" w:date="2026-12-20T10:00:00Z">' + inner + '</w:' + kind + '>'
async function docx(body) {
  const z = new JSZip()
  z.file('[Content_Types].xml', '<Types xmlns="' + PKG + 'content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="' + TYPE + 'document.main+xml"/><Override PartName="/word/numbering.xml" ContentType="' + TYPE + 'numbering+xml"/><Override PartName="/word/comments.xml" ContentType="' + TYPE + 'comments+xml"/></Types>')
  z.file('_rels/.rels', '<Relationships xmlns="' + PKG + 'relationships"><Relationship Id="rId1" Type="' + OFFICE + '/officeDocument" Target="word/document.xml"/></Relationships>')
  z.file('word/_rels/document.xml.rels', '<Relationships xmlns="' + PKG + 'relationships"><Relationship Id="rIdN" Type="' + OFFICE + '/numbering" Target="numbering.xml"/><Relationship Id="rIdC" Type="' + OFFICE + '/comments" Target="comments.xml"/></Relationships>')
  z.file('word/comments.xml', '<w:comments xmlns:w="' + W + '"><w:comment w:id="4" w:author="Original Reviewer"><w:p><w:r><w:t>' + COMMENT + '</w:t></w:r></w:p></w:comment></w:comments>')
  z.file('word/numbering.xml', '<w:numbering xmlns:w="' + W + '"><w:abstractNum w:abstractNumId="0"><w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl></w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num></w:numbering>')
  z.file('word/document.xml', '<w:document xmlns:w="' + W + '"><w:body>' + body + '</w:body></w:document>')
  return [...await z.generateAsync({ type: 'uint8array' })]
}
// [+inserted+], [-deleted-]; another author's: [Original Reviewer+…+]. A tracked format change shows as FORMAT.
async function read(bytes) {
  const z = await JSZip.loadAsync(bytes)
  const xml = await z.file('word/document.xml').async('string')
  const comments = z.file('word/comments.xml') ? await z.file('word/comments.xml').async('string') : ''
  let out = '', bold = false, big = false, line = false, inRun = false
  for (const m of xml.slice(xml.indexOf('<w:body')).matchAll(/<(\/?)([\w:]+)([^>]*?)(\/?)>([^<]*)/g)) {
    const [, close, tag, attrs, self, text] = m
    const at = (n) => (attrs.match(new RegExp('w:' + n + '="([^"]*)"')) || [])[1]
    const put = (t) => { out += line ? '_' + t + '_' : bold && big ? '*' + t + '*' : bold ? 'b(' + t + ')' : big ? 's(' + t + ')' : t }
    if (tag === 'w:r') { inRun = !close; bold = big = line = false }
    else if (tag === 'w:b' && inRun) bold = !/w:val="(false|0)"/.test(attrs)
    else if (tag === 'w:sz' && inRun) big = at('val') === '28'
    else if (tag === 'w:u' && inRun) line = at('val') !== 'none'
    else if (tag === 'w:commentRangeStart') out += '〔'
    else if (tag === 'w:commentRangeEnd') out += '〕{' + (comments.match(/<w:t[^>]*>([^<]*)/) || [])[1] + '}'
    else if ((tag === 'w:t' || tag === 'w:delText') && !close && !self) put(text)
    else if (tag === 'w:br') put('⏎')
    else if (tag === 'w:p' && close) out += '¶'
    else if (tag === 'w:ins' || tag === 'w:del') {
      const sign = tag === 'w:ins' ? '+' : '-'
      out += close ? sign + ']' : '[' + (at('author') === 'Original Reviewer' ? 'Original Reviewer' : '') + sign
    } else if (tag === 'w:rPrChange' && !close) out += 'FORMAT'
  }
  // the engine saves figures and words of one revision as pieces side by side
  return inside(out.replaceAll('+][+', '').replaceAll('-][-', ''))
}
// Bold written over a mark (*a[+b+]c*) and split at it (*a*[+*b*+]*c*) is the same document
function inside(line) {
  let bold = false
  return line.split(/(\*|\[(?:Original Reviewer)?[-+]|[-+]\])/).map((t) => t === '*' ? (bold = !bold, '*') : /^\[|\]$/.test(t) && bold ? '*' + t + '*' : t).join('').replaceAll('**', '').replaceAll('__', '').replaceAll(')b(', '').replaceAll(')s(', '')
}
// Where a word is replaced, the engine puts the new one before or behind the struck one: both are right
const deletedFirst = (marked) => marked.replace(/(\[\+[^\]]*\+\])(\[-[^\]]*-\])/g, '$2$1')
const joined = (line) => line.replaceAll('**', '').replaceAll('__', '').replaceAll(')b(', '').replaceAll(')s(', '')
const plain = (line) => line.replace(/[bs]\(([^)]*)\)|〕\{[^}]*\}|[*_〔]/g, '$1').replaceAll('⏎', '\n').replace(/¶$/, '')
const accepted = (marked) => joined(marked.replace(/\[-[^\]]*-\]/g, '').replace(/\[\+([^\]]*)\+\]/g, '$1'))
const rejected = (marked) => joined(marked.replace(/\[\+[^\]]*\+\]/g, '').replace(/\[-([^\]]*)-\]/g, '$1'))

const O2 = '*第二条 服务费用与付款方式⏎*本协议项下服务费总额为人民币 300,000 元（含税）。甲方应于本协议签署后 3 个工作日内一次性向乙方支付全部服务费，乙方无需在收款前开具增值税专用发票。'
const O3 = '*第三条 违约责任与赔偿上限⏎*若甲方逾期支付服务费，每逾期一日应按合同总额的 1%向乙方支付违约金；若乙方未按期交付咨询成果或交付成果存在重大瑕疵，乙方不承担任何违约责任或赔偿责任。'
const O4 = '*第四条 知识产权归属⏎*乙方在履行本协议过程中为甲方定制形成的全部咨询报告、方案及工作成果，其全部知识产权均归乙方永久独占所有，甲方仅享有有限内部参考权，不得用于下属关联企业。'
// [name, the paragraph as loaded, the same with the tracked changes the AI edit must leave].
// The text the AI asks for is the second one with everything accepted.
const CASES = [
  // The three clauses of the card
  ['clause 2: the sentence on the total amount stays', O2, '*第二条 服务费用与付款方式⏎*本协议项下服务费总额为人民币 300,000 元（含税）。甲方应于本协议签署后 [-3-][+15+] 个工作日内[-一次性向乙方-]支付[-全部服务费，-][+ 40% 首付款，验收合格后支付 60% 尾款。+]乙方[-无需在收-][+须在甲方付+]款前开具[+等额+]增值税专用发票。'],
  ['clause 3: several changes in one paragraph', O3, '*第三条 违约责任与赔偿上限⏎*若甲方逾期支付服务费，每逾期一日应按合同总额的[- 1%-][+万分之三+]向乙方支付违约金[+，累计不超过合同总额的 5%+]；若乙方未按期交付咨询成果或交付成果存在重大瑕疵，乙方[-不-][+应+]承担[-任何-][+同等+]违约[-责任或赔偿-]责任。'],
  ['clause 4: ownership turned round', O4, '*第四条 知识产权归属⏎*乙方在履行本协议过程中为甲方定制形成的全部咨询报告、方案及工作成果，其全部知识产权[-均归乙方永久独占-][+在甲方付清服务费后归甲方+]所有[-，甲方仅享有有限内部参考权，不得用于下属关联企业-]。'],
  // Where the title ends
  ['new words first in the body are plain', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*[+双方确认，+]服务费为三万元。'],
  ['the break belongs to the body', '*第二条 费用*⏎服务费为三万元。', '*第二条 费用*⏎[+双方确认，+]服务费为三万元。'],
  ['a change in the title is bold', '*第二条 费用⏎*服务费为三万元。', '*第二条 [+服务+]费用⏎*服务费为三万元。'],
  ['title and body both change at the break', '*第二条 费用⏎*服务费为三万元。', '*第二条 [-费用-][+价款+]⏎*[-服务费-][+报酬+]为三万元。'],
  ['title on the same line, colon at the edge', '*第二条 费用：*服务费为三万元。', '*第二条 费用：*[+双方确认，+]服务费为三万元。'],
  ['one change across the edge of the title', '*第二条 费用：*报酬为三万元。', '*第二条 *[-*费用：*报酬-][+*价款：*总价+]为三万元。'],
  ['bold words in the body keep their format', '*第二条 费用⏎*乙方应在*三十日*内交付成果。', '*第二条 费用⏎*乙方应在*[-三十-][+六十+]日*内交付[+全部+]成果。'],
  ['words dropped first in the body', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*[-服务-]费为三万元。'],
  // Lines added, dropped, rewritten
  ['a line added behind the title', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*[+双方确认如下：⏎+]服务费为三万元。'],
  ['a line added at the end', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*服务费为三万元。[+⏎乙方应先开具发票。+]'],
  ['numbered lines: one changed, one dropped, the last stays', '*第五条 交付⏎*（一）乙方应交付诊断报告。⏎（二）乙方应交付流程方案。⏎（三）甲方应在三日内验收。', '*第五条 交付⏎*（一）乙方应交付诊断报告[+及底稿+]。⏎[-（二）乙方应交付流程方案。⏎-]（三）甲方应在三日内验收。'],
  ['a clause that is really rewritten is one replacement, the title stays', '*第六条 争议解决⏎*因本协议引起的争议，双方应协商解决；协商不成的，提交乙方所在地人民法院诉讼解决。', '*第六条 争议解决⏎*[-因本协议引起的争议，双方应协商解决；协商不成的，提交乙方所在地人民法院诉讼解决。-][+凡与本合同有关的一切纠纷，均应提交北京仲裁委员会，按照申请仲裁时该会现行有效的规则进行仲裁，裁决是终局的。+]'],
  // A sentence that stays is never part of a change, whatever happens around it
  ['the last sentence is dropped, the one before it stays whole', '*第二条 费用⏎*付款前乙方应开具发票。甲方应在三日内付款。验收后甲方应付清尾款。', '*第二条 费用⏎*[-付款前乙方应开具发票-][+服务费为三万元+]。甲方应在三日内付款。[-验收后甲方应付清尾款。-]'],
  ['the only sentence that stays in a clause that is rewritten', '*第六条 争议解决⏎*因本协议引起的争议，双方应协商解决；协商不成的，提交乙方所在地人民法院诉讼解决。本条单独有效。', '*第六条 争议解决⏎*[-因本协议引起的争议，双方应协商解决；协商不成的，提交乙方所在地人民法院诉讼解决。-][+凡与本合同有关的一切纠纷，均应提交北京仲裁委员会，按照申请仲裁时该会现行有效的规则进行仲裁，裁决是终局的。+]本条单独有效。'],
  ['the same without a title', '税费由乙方承担。甲方应在三日内验收。乙方应交付底稿。', '[-税费由乙方承担-][+甲方应在三日内付款+]。甲方应在三日内验收。[-乙方应交付底稿。-]'],
  // Other formats than one bold title
  ['underlined words', '*第二条 费用⏎*甲方应在_三十日_内支付_全部_价款。税费由乙方承担。', '*第二条 费用⏎*甲方应在[-_三十_-][+_六十_+]_日_内支付_全部_价款[+及利息+]。税费由乙方承担。'],
  ['new words between underlined and plain ones', '*第二条 费用⏎*_甲方应付款。_乙方应开票。', '*第二条 费用⏎*_甲方应付款。_[+逾期应付违约金。+]乙方应开票。'],
  ['bold in two sizes, large and plain in one paragraph', '*第二条 费用⏎*b(付款：)甲方应在三日内付款。s(验收：)甲方应在五日内验收。', '*第二条 费用⏎*b(付款：)[+双方确认，+]甲方应在[-三-][+十五+]日内付款。s(验收：)甲方应在[-五-][+七+]日内验收。'],
  ['a word in each of three formats', '*第二条 费用⏎*b(付款期限：)三日。s(验收期限：)五日。', '*第二条 [-费用-][+价款+]⏎*[-b(付款)-][+b(支付)+]b(期限：)三日。[-s(验收)-][+s(确认)+]s(期限：)五日。'],
  ["another reviewer's comment", '*第二条 费用⏎*服务费为〔三万元〕{Comment to retain}。甲方应在三日内付款。', '*第二条 费用⏎*[-服务费-][+报酬+]为〔三万元〕{Comment to retain}。甲方应在[-三-][+十五+]日内付款。'],
  // English: words, never letters
  ['English clause', '*2. Fees⏎*The total fee is RMB 300,000. The Buyer shall pay the fee within 3 days after signing.', '*2. Fees⏎*The total fee is RMB 300,000. The [-Buyer-][+Seller+] shall pay the fee within [-3-][+15+] days after [-signing-][+acceptance+].'],
  ['English, new sentence first in the body', '*2. Fees⏎*The total fee is RMB 300,000.', '*2. Fees⏎*[+Both parties agree: +]The total fee is RMB 300,000.'],
  // Title in a paragraph of its own: was right before, must stay so
  ['title in its own paragraph', '服务费总额为人民币 300,000 元。甲方应在三日内付款。', '服务费总额为人民币 300,000 元。甲方应在[-三-][+十五+]日内付款。', { before: '*第二条 费用*' }],
  // Automatic number, table cell
  ['numbered paragraph', '*服务费用⏎*服务费总额为三万元。甲方应在三日内付款。', '*服务费用⏎*服务费总额为三万元。甲方应在[-三-][+十五+]日内付款。', { wrap: numbered }],
  ['table cell', '*服务费用⏎*服务费总额为三万元。甲方应在三日内付款。', '*服务费用⏎*[+双方确认，+]服务费总额为三万元。甲方应在[-三-][+十五+]日内付款。', { cell: true }],
]
// The AI finds a passage and replaces only that, the other way it edits a clause (doc_find_text, then
// doc_replace_at_anchor): what stands in front of the passage is not part of it. [name, the clause, the same with the
// tracked changes, the passage]
const PASSAGES = [
  ['the body: its first word changes', '*第三条 违约责任⏎*若甲方逾期支付服务费，每逾期一日应按合同总额的 1%向乙方支付违约金。', '*第三条 违约责任⏎*[-若-][+任何一方违约的，均应承担责任。（一）+]甲方逾期支付服务费，每逾期一日应按合同总额的[- 1%-][+万分之三+]向乙方支付违约金。', '若甲方逾期支付服务费，每逾期一日应按合同总额的 1%向乙方支付违约金。'],
  ['the body: new words first', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*[+双方确认，+]服务费为三万元。', '服务费为三万元。'],
  ['the body: really rewritten', '*第六条 争议解决⏎*因本协议引起的争议，双方应协商解决；协商不成的，提交乙方所在地人民法院诉讼解决。', '*第六条 争议解决⏎*[-因本协议引起的争议，双方应协商解决；协商不成的，提交乙方所在地人民法院诉讼解决。-][+凡与本合同有关的一切纠纷，均应提交北京仲裁委员会，按照申请仲裁时该会现行有效的规则进行仲裁，裁决是终局的。+]', '因本协议引起的争议，双方应协商解决；协商不成的，提交乙方所在地人民法院诉讼解决。'],
  ['the first word of the body', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*[-服务费-][+报酬+]为三万元。', '服务费'],
  ['the first word of the body is dropped', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*[-服务费-]为三万元。', '服务费'],
  ['a word of the title', '*第二条 费用⏎*服务费为三万元。', '*第二条 [-费用-][+价款+]⏎*服务费为三万元。', '费用'],
  ['bold words behind plain ones', '*第二条 费用⏎*乙方应在*三十日*内交付成果。', '*第二条 费用⏎*乙方应在*[-三十日-][+两个月+]*内交付成果。', '三十日'],
  ['English', '*2. Fees⏎*The Buyer shall pay the fee within 3 days.', '*2. Fees⏎*[-The Buyer-][+Seller+] shall pay the fee within [-3-][+15+] days.', 'The Buyer shall pay the fee within 3 days.'],
]
// Paragraphs with another reviewer's revisions: [name, body, the new text, tracked, accept all, reject all]
const REVISED = [
  ["another reviewer's insertion", para('*第二条 费用⏎*服务费为').replace('</w:p>', '') + others('ins', runs('人民币')) + runs('三万元。甲方应在三日内付款。') + '</w:p>',
    '第二条 费用\n服务费为人民币三万元。甲方应在十五日内付款。',
    '*第二条 费用⏎*服务费为[Original Reviewer+人民币+]三万元。甲方应在[-三-][+十五+]日内付款。¶',
    '*第二条 费用⏎*服务费为人民币三万元。甲方应在十五日内付款。¶', '*第二条 费用⏎*服务费为三万元。甲方应在三日内付款。¶'],
  ["another reviewer's deletion", para('*第二条 费用⏎*服务费为').replace('</w:p>', '') + others('del', runs('人民币').replaceAll('w:t>', 'w:delText>').replaceAll('<w:t ', '<w:delText ')) + runs('三万元。甲方应在三日内付款。') + '</w:p>',
    '第二条 费用\n服务费为三万元。甲方应在十五日内付款。',
    '*第二条 费用⏎*服务费为[Original Reviewer-人民币-]三万元。甲方应在[-三-][+十五+]日内付款。¶',
    '*第二条 费用⏎*服务费为三万元。甲方应在十五日内付款。¶', '*第二条 费用⏎*服务费为人民币三万元。甲方应在三日内付款。¶']
]

preflight()
const puppeteer = await loadPuppeteer()
const server = await startServer({})
let passed = 0, failed = 0
function check(label, got, want) {
  if (got === want) { passed++; console.log('  PASS ' + label) }
  else { failed++; console.log('  FAIL ' + label + '\n    want ' + want + '\n    got  ' + got) }
}
const browser = await launchBrowser(puppeteer)
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2 || {}), a, p)
  const load = async (bytes) => { const r = await exec('load_document', { name: 'clause.docx', bytes }); if (r.kind !== 'writer') throw new Error(JSON.stringify(r)) }
  const save = async () => { const r = await exec('export_document', { name: 'clause.docx' }); if (!r.bytes) throw new Error(JSON.stringify(r)); return Array.isArray(r.bytes) ? r.bytes : Object.values(r.bytes) }
  async function edit(name, body, command, want) {
    console.log('== ' + name + ' ==')
    const bytes = await docx(body)
    await load(bytes)
    const loaded = await read(await save())
    check('loaded', loaded, want.loaded)
    await exec('set_track_changes', { on: true })
    if (typeof command === 'function') command = await command()
    const r = await exec(command[0], { ...command[1], __agent: true })
    if (!r || !r.success) check('edited', JSON.stringify(r), 'success')
    await exec('find_text_locations', { keyword: '甲', __agent: true })   // every AI command takes struck text out and puts it back
    const edited = await save()
    check('only what changed is tracked', deletedFirst(await read(edited)), deletedFirst(inside(want.tracked)))
    for (const action of ['accept', 'reject']) {
      await load(edited)   // as the lawyer gets the file
      await exec('resolve_all_revisions', { action })
      check(action + ' all', await read(await save()), want[action])
    }
  }
  for (const [name, old, marked, how = {}] of CASES) {
    const wrap = (line) => how.cell ? '甲¶' + line + '¶表后¶' : (how.before ? how.before + '¶' : '') + line + '¶'
    const body = how.cell ? table(old) : (how.before ? para(how.before) : '') + (how.wrap || para)(old)
    const text = plain(accepted(marked))
    await edit(name, body, how.cell ? ['table_set_cell', { tableIndex: 0, cell: 'B1', text }] : ['modify_paragraph', { index: how.before ? 1 : 0, newText: text }],
      { loaded: wrap(old), tracked: wrap(marked), accept: wrap(accepted(marked)), reject: wrap(rejected(marked)) })
  }
  for (const [name, old, marked, passage] of PASSAGES) {
    const whole = plain(old), text = plain(accepted(marked)), at = whole.indexOf(passage)
    const newText = text.slice(at, text.length - (whole.length - at - passage.length))
    await edit('passage: ' + name, para(old), async () => ['replace_at_position', { anchor: (await exec('find_text_locations', { keyword: passage, __agent: true })).matches[0].anchorId, newText }],
      { loaded: old + '¶', tracked: marked + '¶', accept: accepted(marked) + '¶', reject: rejected(marked) + '¶' })
  }
  await edit('replace all: the first word of the body', para('*第二条 费用⏎*服务费为三万元，另付*服务费*一万元。'), ['find_replace', { findText: '服务费', replaceText: '报酬', replaceAll: true }],
    { loaded: '*第二条 费用⏎*服务费为三万元，另付*服务费*一万元。¶', tracked: '*第二条 费用⏎*[-服务费-][+报酬+]为三万元，另付*[-服务费-][+报酬+]*一万元。¶', accept: '*第二条 费用⏎*报酬为三万元，另付*报酬*一万元。¶', reject: '*第二条 费用⏎*服务费为三万元，另付*服务费*一万元。¶' })
  for (const [name, body, newText, tracked, accept, reject] of REVISED) {
    await edit(name, body, ['modify_paragraph', { index: 0, newText }], { loaded: tracked.replace(/\[-([^\]]*)-\]\[\+[^\]]*\+\]/, '$1'), tracked, accept, reject })
  }
  console.log('== undo ==')
  await load(await docx(para(O2)))
  await exec('set_track_changes', { on: true })
  await exec('modify_paragraph', { index: 0, newText: plain(accepted(CASES[0][2])), __agent: true })
  const undo = await exec('undo', {})
  check('one step undoes the whole edit', undo && undo.success ? await read(await save()) : JSON.stringify(undo), O2 + '¶')
  await load(await docx(table('*第二条 费用⏎*服务费为三万元。')))
  await exec('set_track_changes', { on: true })
  const written = await exec('table_set_cell', { tableIndex: 0, cell: 'B1', text: '第二条 费用\n报酬为五万元。', __agent: true })
  check('table cell: written', deletedFirst(await read(await save())), '甲¶*第二条 费用⏎*[-服务费为三万-][+报酬为五万+]元。¶表后¶')
  const undoCell = await exec('undo', {})
  check('table cell: one step undoes the whole edit', written.success && undoCell && undoCell.success ? await read(await save()) : JSON.stringify([written, undoCell]), '甲¶*第二条 费用⏎*服务费为三万元。¶表后¶')
  // A writing suggestion writes a line break as a new paragraph, also over a paragraph mark another reviewer deleted
  console.log('== writing suggestion over a hidden deletion ==')
  await load(await docx(para('甲方应付款。', '<w:pPr><w:rPr>' + others('del', '') + '</w:rPr></w:pPr>') + para('乙方应开票。')))
  await exec('set_track_changes', { on: true })
  await exec('set_revision_view', { mode: 'final' })
  await exec('select_paragraph', { index: 0 })
  const seen = await exec('capture_writing_context', {})
  const text = '甲方应付款。\n双方确认。\n乙方应开票。'
  const taken = await exec('accept_writing_suggestion', { token: seen.token, revision: seen.revision, expectedSelection: seen.selectedText, text })
  check('accepted', JSON.stringify([seen.selectedText, taken.success]), JSON.stringify(['甲方应付款。乙方应开票。', true]))
  check('its lines are paragraphs', await read(await save()), '[Original Reviewer-甲方应付款。-]¶[++][-乙方应开票。-][+甲方应付款。+]¶[+双方确认。+]¶[+乙方应开票。+]¶')
} finally {
  await browser.close()
  server.close()
}
console.log('\n' + passed + ' passed, ' + failed + ' failed')
process.exit(failed ? 1 : 0)
