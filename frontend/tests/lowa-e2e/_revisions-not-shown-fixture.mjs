// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3136: synthetic contracts whose tracked changes the engine may miss when it opens them, plus a control.
import JSZip from 'jszip'

const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
let id = 0
const by = () => `w:id="${++id}" w:author="审阅人" w:date="2026-12-01T08:00:00Z"`
const run = (text) => `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`
const ins = (text) => `<w:ins ${by()}>${run(text)}</w:ins>`
const del = (text) => `<w:del ${by()}><w:r><w:delText xml:space="preserve">${text}</w:delText></w:r></w:del>`
const p = (content, props = '') => `<w:p>${props ? `<w:pPr>${props}</w:pPr>` : ''}${content}</w:p>`
const changed = () => `<w:rPr><w:del ${by()}/></w:rPr><w:pPrChange ${by()}><w:pPr><w:jc w:val="left"/></w:pPr></w:pPrChange>`
const frame = '<w:framePr w:w="2000" w:h="600" w:hSpace="180" w:wrap="around" w:vAnchor="text" w:hAnchor="text" w:x="200" w:y="100"/>'
const dropCap = '<w:framePr w:dropCap="drop" w:lines="3" w:wrap="around" w:vAnchor="text" w:hAnchor="text"/>'
const cell = (content) => `<w:tc><w:tcPr><w:tcW w:w="4500" w:type="dxa"/></w:tcPr>${content}</w:tc>`
const table = (...rows) => `<w:tbl><w:tblPr><w:tblW w:w="9000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4500"/><w:gridCol w:w="4500"/></w:tblGrid>${rows.join('')}</w:tbl>`
const row = (cells, props = '') => `<w:tr>${props ? `<w:trPr>${props}</w:trPr>` : ''}${cells.map(cell).join('')}</w:tr>`
const revised = () => p(run('付款期限为') + del('三十日') + ins('六十日') + run('，自验收之日起算。'))

const CASES = {
  'frame-in-cell': { ins: ['六十日'], del: ['三十日'], body: () => table(row([p(run('甲方'), frame) + p(run('盖章')), p(run('乙方'))])) + revised() + p(run('其余条款不变。')) },
  'drop-cap': { ins: ['六十日'], del: ['三十日'], body: () => p(run('本'), dropCap) + revised() + p(run('其余条款不变。')) },
  'paragraph-deleted-with-format-change': { ins: [], del: ['乙方逾期交付的，甲方有权解除合同。'], body: () => p(run('第一条')) + p(del('乙方逾期交付的，甲方有权解除合同。'), '<w:jc w:val="both"/>' + changed()) + p(run('第三条')) },
  // Everything the check looks at, in a form the engine reads: words, a joined paragraph, a move, a tracked row.
  control: {
    ins: ['六十日', '附件二', '质保金'], del: ['三十日', '附件二'], body: () => p(run('服务合同')) + revised()
      + p(run('上段') + del('末尾'), `<w:rPr><w:del ${by()}/></w:rPr>`) + p(run('下段'))
      + p(`<w:moveFrom ${by()}>${run('附件二')}</w:moveFrom>` + run('位于此处')) + p(run('移至此处') + `<w:moveTo ${by()}>${run('附件二')}</w:moveTo>`)
      + table(row([p(run('款项')), p(run('比例'))]), row([p(ins('质保金'), `<w:rPr><w:ins ${by()}/></w:rPr>`), p(ins('百分之五'), `<w:rPr><w:ins ${by()}/></w:rPr>`)], `<w:ins ${by()}/>`))
      + p(run('其余条款不变。')),
  },
}

export const caseNames = Object.keys(CASES)
export async function revisionCase(name) {
  id = 0
  const { ins, del, body } = CASES[name], zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
  zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  zip.file('word/document.xml', `<w:document ${W}><w:body>${body()}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>`)
  return { ins, del, bytes: await zip.generateAsync({ type: 'uint8array' }) }
}
