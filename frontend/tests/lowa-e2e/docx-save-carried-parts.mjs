// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import JSZip from 'jszip'
import { makeDocx } from './docx-save-fixtures.mjs'

export async function carriedPartCases() {
  const cases = []
  for (const [id, part, xml] of [
    ['space', 'customXml/item1.xml', ' <?xml version="1.0"?><a/>'],
    ['prefix', 'customXml/item1.xml', '<x:a/>'],
    ['empty', 'customXml/item1.xml', ''],
    ['vml', 'word/drawings/vml1.vml', '<xml><br></xml>'],
    ['inherited-core', 'word/header999.xml', '<w:hdr>'],
  ]) {
    const zip = await JSZip.loadAsync(await makeDocx('<w:p><w:r><w:t>Synthetic carried-part contract.</w:t></w:r></w:p>', { [part]: xml }))
    if (part.startsWith('customXml/')) {
      const rels = 'word/_rels/document.xml.rels'
      zip.file(rels, (await zip.file(rels).async('string')).replace('</Relationships>', '<Relationship Id="custom" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/customXml" Target="../customXml/item1.xml"/></Relationships>'))
    }
    cases.push({ id: 'carried-' + id, bytes: await zip.generateAsync({ type: 'nodebuffer', compression: 'DEFLATE' }), ops: [['edit', { at: 0, cut: 0, text: 'X' }], ['save']] })
  }
  return cases
}
