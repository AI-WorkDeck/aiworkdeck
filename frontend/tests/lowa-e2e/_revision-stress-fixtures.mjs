// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Stress fixtures for the revision round-trip guard (issue #1937): four
// synthetic .docx generators covering the shapes the base fixtures miss —
// tracked changes inside nested/merged table cells, revisions living in
// footnote/endnote parts, revisions in headers/footers next to a PAGE field,
// and mixed CJK + Latin + numeric text in multi-level numbered clauses.
//
// Each cell / part / clause carries a DISTINCT text marker, so a revision
// that survives but lands in the wrong cell or part still fails the diff.
// Everything is generated in code (JSZip, same pattern as
// _revision-fixture.mjs): no binary fixtures to drift out of sync.
import JSZip from 'jszip'

const XML = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n'
const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
const R = 'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"'
const REL_NS = 'http://schemas.openxmlformats.org/package/2006/relationships'
const REL_T = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'

const run = (text) => `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`
const ins = (id, author, date, text) => `<w:ins w:id="${id}" w:author="${author}" w:date="${date}">${run(text)}</w:ins>`
const del = (id, author, date, text) => `<w:del w:id="${id}" w:author="${author}" w:date="${date}"><w:r><w:delText xml:space="preserve">${text}</w:delText></w:r></w:del>`
const p = (inner) => `<w:p>${inner}</w:p>`
const sectPr = (extra = '') => `<w:sectPr>${extra}<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>`

function basePackage(overrides, docRels) {
  const zip = new JSZip()
  const types = ['<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>',
    '<Default Extension="xml" ContentType="application/xml"/>',
    '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>',
    ...overrides].join('')
  zip.file('[Content_Types].xml', `${XML}<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">${types}</Types>`)
  zip.file('_rels/.rels', `${XML}<Relationships xmlns="${REL_NS}"><Relationship Id="rId1" Type="${REL_T}/officeDocument" Target="word/document.xml"/></Relationships>`)
  if (docRels) zip.file('word/_rels/document.xml.rels', `${XML}<Relationships xmlns="${REL_NS}">${docRels}</Relationships>`)
  return zip
}
const rel = (id, type, target) => `<Relationship Id="${id}" Type="${REL_T}/${type}" Target="${target}"/>`
const out = async (zip) => Array.from(await zip.generateAsync({ type: 'uint8array' }))

// 1) Nested tables + merged cells + an inserted row, one marker per cell.
export async function nestedTables() {
  const zip = basePackage([], null)
  const nested = `<w:tbl><w:tblGrid><w:gridCol w:w="2000"/><w:gridCol w:w="2000"/></w:tblGrid><w:tr>`
    + `<w:tc><w:tcPr><w:tcW w:w="2000" w:type="dxa"/></w:tcPr>${p(ins(21, '乙审阅人', '2026-09-11T09:00:00Z', '嵌套A插入'))}</w:tc>`
    + `<w:tc><w:tcPr><w:tcW w:w="2000" w:type="dxa"/></w:tcPr>${p(del(22, '乙审阅人', '2026-09-11T09:05:00Z', '嵌套B删除') + run('嵌套B原文'))}</w:tc>`
    + `</w:tr></w:tbl>`
  const row1 = `<w:tr>`
    + `<w:tc><w:tcPr><w:tcW w:w="4200" w:type="dxa"/></w:tcPr>${p(run('甲单元格原文') + del(11, '甲审阅人', '2026-09-10T08:00:00Z', '甲单元格旧值') + ins(12, '甲审阅人', '2026-09-10T08:01:00Z', '甲单元格新值'))}</w:tc>`
    + `<w:tc><w:tcPr><w:tcW w:w="4200" w:type="dxa"/></w:tcPr>${p(run('乙单元格含嵌套表'))}${nested}</w:tc></w:tr>`
  const rowInserted = `<w:tr><w:trPr><w:ins w:id="31" w:author="丙审阅人" w:date="2026-09-12T10:00:00Z"/></w:trPr>`
    + `<w:tc><w:tcPr><w:tcW w:w="4200" w:type="dxa"/></w:tcPr>${p(run('整行插入的单元格'))}</w:tc>`
    + `<w:tc><w:tcPr><w:tcW w:w="4200" w:type="dxa"/></w:tcPr>${p(run('整行插入的第二格'))}</w:tc></w:tr>`
  const rowMerged = `<w:tr><w:tc><w:tcPr><w:tcW w:w="8400" w:type="dxa"/><w:gridSpan w:val="2"/></w:tcPr>`
    + `${p(run('合并单元格') + ins(41, '丙审阅人', '2026-09-12T10:05:00Z', '合并单元格补充'))}</w:tc></w:tr>`
  const tbl = `<w:tbl><w:tblPr><w:tblW w:w="0" w:type="auto"/></w:tblPr><w:tblGrid><w:gridCol w:w="4200"/><w:gridCol w:w="4200"/></w:tblGrid>${row1}${rowInserted}${rowMerged}</w:tbl>`
  zip.file('word/document.xml', `${XML}<w:document ${W}><w:body>`
    + p(run('表外正文') + ins(1, '甲审阅人', '2026-09-10T07:59:00Z', '表前插入'))
    + tbl
    + p(run('表后正文'))
    + sectPr() + '</w:body></w:document>')
  return out(zip)
}

// 2) Footnotes + endnotes carrying their own tracked changes.
export async function footnotesEndnotes() {
  const zip = basePackage([
    '<Override PartName="/word/footnotes.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.footnotes+xml"/>',
    '<Override PartName="/word/endnotes.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.endnotes+xml"/>',
  ], rel('rId2', 'footnotes', 'footnotes.xml') + rel('rId3', 'endnotes', 'endnotes.xml'))
  zip.file('word/document.xml', `${XML}<w:document ${W} ${R}><w:body>`
    + p(run('正文带脚注') + '<w:r><w:footnoteReference w:id="1"/></w:r>' + run('与尾注') + '<w:r><w:endnoteReference w:id="1"/></w:r>')
    + p(run('第二段') + del(1, '甲审阅人', '2026-09-10T08:00:00Z', '正文删除') + ins(2, '乙审阅人', '2026-09-10T08:02:00Z', '正文插入') + '<w:r><w:footnoteReference w:id="2"/></w:r>')
    + sectPr() + '</w:body></w:document>')
  const sep = (kind) => `<w:${kind} w:type="separator" w:id="-1"><w:p><w:r><w:separator/></w:r></w:p></w:${kind}>`
    + `<w:${kind} w:type="continuationSeparator" w:id="0"><w:p><w:r><w:continuationSeparator/></w:r></w:p></w:${kind}>`
  zip.file('word/footnotes.xml', `${XML}<w:footnotes ${W}>${sep('footnote')}`
    + `<w:footnote w:id="1">${p(run('脚注原文') + del(11, '脚注作者', '2026-09-11T09:00:00Z', '脚注旧注') + ins(12, '脚注作者', '2026-09-11T09:01:00Z', '脚注新注'))}</w:footnote>`
    + `<w:footnote w:id="2">${p(ins(13, '乙审阅人', '2026-09-11T09:02:00Z', '第二条脚注整条插入'))}</w:footnote>`
    + '</w:footnotes>')
  zip.file('word/endnotes.xml', `${XML}<w:endnotes ${W}>${sep('endnote')}`
    + `<w:endnote w:id="1">${p(run('尾注原文') + del(21, '尾注作者', '2026-09-12T10:00:00Z', '尾注删除'))}</w:endnote>`
    + '</w:endnotes>')
  return out(zip)
}

// 3) Headers/footers (default + first page) with revisions and a PAGE field.
export async function headersFooters() {
  const zip = basePackage([
    '<Override PartName="/word/header1.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml"/>',
    '<Override PartName="/word/header2.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml"/>',
    '<Override PartName="/word/footer1.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml"/>',
    '<Override PartName="/word/footer2.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml"/>',
  ], rel('rId3', 'header', 'header1.xml') + rel('rId4', 'header', 'header2.xml')
   + rel('rId5', 'footer', 'footer1.xml') + rel('rId6', 'footer', 'footer2.xml'))
  const refs = '<w:headerReference w:type="default" r:id="rId3"/><w:headerReference w:type="first" r:id="rId4"/>'
    + '<w:footerReference w:type="default" r:id="rId5"/><w:footerReference w:type="first" r:id="rId6"/><w:titlePg/>'
  zip.file('word/document.xml', `${XML}<w:document ${W} ${R}><w:body>`
    + p(run('正文') + ins(1, '甲审阅人', '2026-09-10T08:00:00Z', '正文插入'))
    + sectPr(refs) + '</w:body></w:document>')
  zip.file('word/header1.xml', `${XML}<w:hdr ${W}>`
    + p(run('页眉') + ins(11, '甲审阅人', '2026-09-11T09:00:00Z', '页眉插入') + del(12, '乙审阅人', '2026-09-11T09:01:00Z', '页眉删除'))
    + '</w:hdr>')
  zip.file('word/header2.xml', `${XML}<w:hdr ${W}>`
    + p(ins(21, '丙审阅人', '2026-09-12T10:00:00Z', '首页页眉插入')) + '</w:hdr>')
  zip.file('word/footer1.xml', `${XML}<w:ftr ${W}>`
    + p(run('第 ') + '<w:fldSimple w:instr=" PAGE "><w:r><w:t>1</w:t></w:r></w:fldSimple>' + run(' 页') + del(31, '甲审阅人', '2026-09-11T09:02:00Z', '页脚旧字'))
    + '</w:ftr>')
  zip.file('word/footer2.xml', `${XML}<w:ftr ${W}>`
    + p(run('首页页脚') + ins(41, '乙审阅人', '2026-09-12T10:01:00Z', '首页页脚插入')) + '</w:ftr>')
  return out(zip)
}

// 4) Multi-level numbered clauses mixing CJK, Latin and numbers/currency.
export async function numberedClauses() {
  const zip = basePackage([
    '<Override PartName="/word/numbering.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml"/>',
  ], rel('rId2', 'numbering', 'numbering.xml'))
  const lvl = (ilvl, fmt, text) => `<w:lvl w:ilvl="${ilvl}"><w:start w:val="1"/><w:numFmt w:val="${fmt}"/><w:lvlText w:val="${text}"/><w:lvlJc w:val="left"/><w:pPr><w:ind w:left="${720 + ilvl * 360}" w:hanging="360"/></w:pPr></w:lvl>`
  zip.file('word/numbering.xml', `${XML}<w:numbering ${W}><w:abstractNum w:abstractNumId="0">`
    + lvl(0, 'decimal', '第%1条') + lvl(1, 'lowerLetter', '%1.%2') + lvl(2, 'lowerRoman', '(%3)')
    + '</w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num></w:numbering>')
  const clause = (ilvl, inner) => `<w:p><w:pPr><w:numPr><w:ilvl w:val="${ilvl}"/><w:numId w:val="1"/></w:numPr></w:pPr>${inner}</w:p>`
  zip.file('word/document.xml', `${XML}<w:document ${W} ${R}><w:body>`
    + clause(0, run('总价为 ') + del(1, '甲审阅人', '2026-09-10T08:00:00Z', 'USD 900,000') + ins(2, '甲审阅人', '2026-09-10T08:01:00Z', 'USD 1,250,000') + run('，预付百分之三十。'))
    + clause(1, run('Payment 须在 ') + del(3, 'J. Alvarez', '2026-09-11T09:00:00Z', 'thirty days') + ins(4, 'J. Alvarez', '2026-09-11T09:01:00Z', 'forty-five days') + run(' 内以 EUR 4,500 结算。'))
    + clause(2, run('违约金为合同额的百分之五（5%），上限 €12,000。') + ins(5, '丙审阅人', '2026-09-12T10:00:00Z', '另加滞纳金每日万分之五'))
    + clause(0, run('争议解决适用中国法，仲裁地为 ') + del(6, '乙审阅人', '2026-09-12T10:05:00Z', 'Singapore') + ins(7, '乙审阅人', '2026-09-12T10:06:00Z', '新加坡') + run('，期限至 2026 年 12 月 31 日。'))
    + sectPr() + '</w:body></w:document>')
  return out(zip)
}
