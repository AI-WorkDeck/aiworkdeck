// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Synthetic contract whose page count changes when tracked deletions are hidden: several sections, each with its own
// footer, and whole paragraphs deleted with their marks. Writer then lays pages out again and says "modified" for it.
// The first paragraph of each section has a tracked formatting change next to an insertion: an export bookmarks those.
import JSZip from 'jszip'

const R = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships', P = 'http://schemas.openxmlformats.org/package/2006/'
const NS = `xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="${R}"`
const run = text => `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`

export async function reflowContract({ sections = 8, paragraphs = 24, tracked = true } = {}) {
  let id = 0
  const by = () => `w:id="${++id}" w:author="审阅人" w:date="2026-12-01T08:00:00Z"`
  const size = '<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/>'
  const sect = i => `<w:sectPr><w:footerReference w:type="default" r:id="f${i}"/><w:type w:val="nextPage"/>${size}</w:sectPr>`
  const body = []
  for (let s = 0; s < sections; s++) {
    for (let i = 0; i < paragraphs; i++) {
      const no = `${s + 1}.${i + 1}`, text = `第${no}条 双方应当按照本合同约定的时间、地点和方式履行各自的义务，任何一方不得擅自变更或者解除。`
      if (tracked && i % 3) body.push(`<w:p><w:pPr><w:rPr><w:del ${by()}/></w:rPr></w:pPr><w:del ${by()}><w:r><w:delText xml:space="preserve">${text}</w:delText></w:r></w:del></w:p>`)
      else body.push(`<w:p>${tracked && !i ? `<w:pPr><w:jc w:val="both"/><w:pPrChange ${by()}><w:pPr/></w:pPrChange></w:pPr>` : ''}${run(text)}${tracked ? `<w:ins ${by()}>${run(`本条为第${no}处补充。`)}</w:ins>` : ''}</w:p>`)
    }
    if (s < sections - 1) body.push(`<w:p><w:pPr>${sect(s)}</w:pPr>${run(`第${s + 1}部分完。`)}</w:p>`)
  }
  const z = new JSZip(), ids = Array.from({ length: sections }, (_, i) => i)
  z.file('[Content_Types].xml', `<Types xmlns="${P}content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>${ids.map(i => `<Override PartName="/word/footer${i}.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml"/>`).join('')}</Types>`)
  z.file('_rels/.rels', `<Relationships xmlns="${P}relationships"><Relationship Id="d" Type="${R}/officeDocument" Target="word/document.xml"/></Relationships>`)
  z.file('word/_rels/document.xml.rels', `<Relationships xmlns="${P}relationships">${ids.map(i => `<Relationship Id="f${i}" Type="${R}/footer" Target="footer${i}.xml"/>`).join('')}</Relationships>`)
  for (const i of ids) z.file(`word/footer${i}.xml`, `<w:ftr ${NS}><w:p>${run(`第${i + 1}部分 `)}<w:fldSimple w:instr=" PAGE ">${run('1')}</w:fldSimple></w:p></w:ftr>`)
  z.file('word/document.xml', `<w:document ${NS}><w:body>${body.join('')}${sect(sections - 1)}</w:body></w:document>`)
  return z.generateAsync({ type: 'nodebuffer', compression: 'DEFLATE' })
}
