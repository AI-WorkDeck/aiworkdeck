// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import JSZip from 'jszip'

export async function preservationDocx(long = false) {
  const zip = new JSZip()
  const w = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
  const rel = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
  const run = (text, tag = 't') => `<w:r><w:${tag} xml:space="preserve">${text}</w:${tag}></w:r>`
  const p = text => `<w:p>${run(text)}</w:p>`
  const parts = ['header1', 'header2', 'header3', 'footer1', 'footer2', 'footer3', 'footnotes', 'endnotes', 'comments', 'settings']
  const type = n => n.replace(/[123]$/, '')
  zip.file('[Content_Types].xml', `<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>${parts.map(n => `<Override PartName="/word/${n}.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.${type(n)}+xml"/>`).join('')}</Types>`)
  zip.file('_rels/.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="main" Type="${rel}/officeDocument" Target="word/document.xml"/></Relationships>`)
  zip.file('word/_rels/document.xml.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${parts.map(n => `<Relationship Id="${n}" Type="${rel}/${type(n)}" Target="${n}.xml"/>`).join('')}</Relationships>`)
  zip.file('word/header1.xml', `<w:hdr xmlns:w="${w}">${p('页眉：重复短语 保持原样')}</w:hdr>`)
  zip.file('word/footer1.xml', `<w:ftr xmlns:w="${w}">${p('页脚：完整保留 footer')}</w:ftr>`)
  for (const n of [2, 3]) {
    zip.file(`word/header${n}.xml`, `<w:hdr xmlns:w="${w}">${p(`页眉${n}：重复短语 保持原样`)}</w:hdr>`)
    zip.file(`word/footer${n}.xml`, `<w:ftr xmlns:w="${w}">${p(`页脚${n}：完整保留 footer`)}</w:ftr>`)
  }
  zip.file('word/settings.xml', `<w:settings xmlns:w="${w}"><w:evenAndOddHeaders/></w:settings>`)
  for (const kind of ['footnote', 'endnote']) {
    zip.file(`word/${kind}s.xml`, `<w:${kind}s xmlns:w="${w}"><w:${kind} w:type="separator" w:id="-1"><w:p><w:r><w:separator/></w:r></w:p></w:${kind}><w:${kind} w:type="continuationSeparator" w:id="0"><w:p><w:r><w:continuationSeparator/></w:r></w:p></w:${kind}><w:${kind} w:id="1">${p(kind + '：附注文字不变')}</w:${kind}></w:${kind}s>`)
  }
  zip.file('word/comments.xml', `<w:comments xmlns:w="${w}"><w:comment w:id="0" w:author="Original" w:date="2026-01-01T00:00:00Z">${p('批注：保留中文、标点和 spaces')}</w:comment></w:comments>`)
  const repeated = Array.from({ length: long ? 400 : 3 }, (_, i) => p(`第${i + 1}段：重复短语，同样的文字。 untouched English ${i}。`)).join('')
  zip.file('word/document.xml', `<w:document xmlns:w="${w}" xmlns:r="${rel}"><w:body>${p('开头：只改目标三日，其余重复短语不变。')}${repeated}<w:tbl><w:tblPr><w:tblW w:w="5000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="5000"/></w:tblGrid><w:tr><w:tc><w:tcPr><w:tcW w:w="5000" w:type="dxa"/></w:tcPr>${p('表格：重复短语 不变')}</w:tc></w:tr></w:tbl><w:p>${run('历史修订：')}<w:del w:id="8" w:author="Original" w:date="2026-01-01T00:00:00Z">${run('旧文字', 'delText')}</w:del><w:ins w:id="9" w:author="Original" w:date="2026-01-01T00:00:00Z">${run('新文字')}</w:ins></w:p><w:p><w:commentRangeStart w:id="0"/>${run('注释锚点')}<w:commentRangeEnd w:id="0"/><w:r><w:commentReference w:id="0"/><w:footnoteReference w:id="1"/><w:endnoteReference w:id="1"/></w:r></w:p>${p('末尾：目标三日，重复短语 必须完整')}<w:sectPr><w:headerReference w:type="even" r:id="header2"/><w:headerReference w:type="first" r:id="header3"/><w:footerReference w:type="even" r:id="footer2"/><w:footerReference w:type="first" r:id="footer3"/><w:titlePg/><w:headerReference w:type="default" r:id="header1"/><w:footerReference w:type="default" r:id="footer1"/></w:sectPr></w:body></w:document>`)
  return zip.generateAsync({ type: 'nodebuffer' })
}
