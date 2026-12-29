// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import fs from 'node:fs'
import JSZip from 'jszip'
import { makeDocx } from './docx-save-fixtures.mjs'

export async function regressionCases() {
  const cases = [], directory = new URL('./fixtures/docx-save/', import.meta.url)
  for (const plan of JSON.parse(fs.readFileSync(new URL('sequences.json', directory)))) {
    const bytes = fs.readFileSync(new URL(plan.id + '.docx', directory))
    cases.push({ ...plan, bytes })
    const zip = await JSZip.loadAsync(bytes)
    for (const entry of Object.values(zip.files)) if (/\.xml$/.test(entry.name)) zip.file(entry.name, (await entry.async('string')).replace(/<w:hyperlink\b[^>]*>|<\/w:hyperlink>/g, ''))
    cases.push({ ...plan, id: plan.id + '-no-links', bytes: await zip.generateAsync({ type: 'uint8array' }) })
  }
  const fixtures = await tocDocuments()
  for (const unlocked of [false, true]) for (const action of ['line', 'page', 'whole', 'update', 'reference', 'footnote']) {
    cases.push({ id: 'toc-' + action + '-' + unlocked, bytes: fixtures[['reference', 'footnote'].includes(action) ? 'references' : 'toc'], ops: [['toc', { action, unlocked }], ['save']] })
  }
  return cases
}

async function tocDocuments() {
const r=t=>`<w:r><w:t xml:space="preserve">${t}</w:t></w:r>`;
const fc=kind=>`<w:r><w:fldChar w:fldCharType="${kind}"/></w:r>`;
const instruction=t=>`<w:r><w:instrText xml:space="preserve"> ${t} </w:instrText></w:r>`;
const field=(code,text)=>fc('begin')+instruction(code)+fc('separate')+r(text)+fc('end');
const entry=(title,mark,page)=>`<w:hyperlink w:anchor="${mark}" w:history="1">${r(title)}<w:r><w:tab/></w:r>${field('PAGEREF '+mark+' \\h',page)}</w:hyperlink>`;
const toc='<w:p>'+r('Contents')+'</w:p><w:sdt><w:sdtPr><w:docPartObj><w:docPartGallery w:val="Table of Contents"/><w:docPartUnique/></w:docPartObj></w:sdtPr><w:sdtContent>'+`<w:p><w:pPr><w:pStyle w:val="TOC1"/></w:pPr>${fc('begin')}${instruction('TOC \\o "1-3" \\h \\z \\u')}${fc('separate')}${entry('Alpha section','_Toc001','1')}</w:p><w:p><w:pPr><w:pStyle w:val="TOC1"/></w:pPr>${entry('Beta section','_Toc002','2')}${fc('end')}</w:p></w:sdtContent></w:sdt>`;
const heading=(title,n)=>`<w:p><w:pPr><w:pStyle w:val="Heading1"/><w:outlineLvl w:val="0"/></w:pPr><w:bookmarkStart w:id="${n}" w:name="_Toc00${n}"/>${r(title)}<w:bookmarkEnd w:id="${n}"/></w:p>`;
const refs=`<w:p>${r('Reference line: ')}${field('REF _Toc001 \\h','Alpha section')}${r(' on page ')}${field('PAGEREF _Toc001 \\h','1')}${r('.')}</w:p>`;
const foot=`<w:p>${r('Footnote line: ordinary text')}<w:r><w:footnoteReference w:id="1"/></w:r>${r(' ends here.')}</w:p>`;
let bytes=await makeDocx(toc+heading('Alpha section',1)+'<w:p>'+r('Synthetic clause text.')+'</w:p>'+heading('Beta section',2)+refs+foot);let z=await JSZip.loadAsync(bytes);
z.file('word/styles.xml','<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style><w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:pPr><w:outlineLvl w:val="0"/></w:pPr></w:style><w:style w:type="paragraph" w:styleId="TOC1"><w:name w:val="toc 1"/><w:basedOn w:val="Normal"/></w:style></w:styles>');
z.file('[Content_Types].xml',(await z.file('[Content_Types].xml').async('string')).replace('</Types>','<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/></Types>'));
z.file('word/_rels/document.xml.rels',(await z.file('word/_rels/document.xml.rels').async('string')).replace('</Relationships>','<Relationship Id="styles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>'));

return { toc: await z.generateAsync({type:'uint8array'}), references: await makeDocx(heading('Alpha section',1)+refs+foot) }
}
