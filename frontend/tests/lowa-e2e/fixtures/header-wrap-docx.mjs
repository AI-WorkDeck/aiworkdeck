// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Made-up files with a picture in the page header and a shape among the words of the body (dev-board#3164).
import JSZip from 'jszip'

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture" xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape" xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006" mc:Ignorable=""'
const PNG = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=='
export const outline = '<wp:wrapPolygon edited="0"><wp:start x="-2" y="0"/><wp:lineTo x="-2" y="21544"/><wp:lineTo x="21255" y="21544"/><wp:lineTo x="21255" y="0"/><wp:lineTo x="-2" y="0"/></wp:wrapPolygon>'
export const WRAPS = {
  through: `<wp:wrapThrough wrapText="bothSides">${outline}</wp:wrapThrough>`,
  tight: `<wp:wrapTight wrapText="bothSides">${outline}</wp:wrapTight>`,
  square: '<wp:wrapSquare wrapText="bothSides"/>',
  left: '<wp:wrapSquare wrapText="left"/>',
  none: '<wp:wrapNone/>',
  topbottom: '<wp:wrapTopAndBottom/>',
}
const text = t => `<w:r><w:t xml:space="preserve">${t}</w:t></w:r>`
const stripShape = (cx, cy) => `<a:graphic><a:graphicData uri="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"><wps:wsp><wps:cNvSpPr/><wps:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="${cx}" cy="${cy}"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val="DDDDDD"/></a:solidFill></wps:spPr><wps:bodyPr/></wps:wsp></a:graphicData></a:graphic>`
const picture = (wrap, cx, cy, title, strip) => `<w:r>${strip ? '<mc:AlternateContent><mc:Choice Requires="wps">' : ''}<w:drawing><wp:anchor distT="0" distB="0" distL="114300" distR="114300" simplePos="0" relativeHeight="251657216" behindDoc="0" locked="0" layoutInCell="0" allowOverlap="1"><wp:simplePos x="0" y="0"/><wp:positionH relativeFrom="column"><wp:posOffset>-950595</wp:posOffset></wp:positionH><wp:positionV relativeFrom="paragraph"><wp:posOffset>-457200</wp:posOffset></wp:positionV><wp:extent cx="${cx}" cy="${cy}"/><wp:effectExtent l="0" t="0" r="0" b="0"/>${wrap}<wp:docPr id="3" name="页眉图 1"${title ? ` title="${title}"` : ''}/><wp:cNvGraphicFramePr/>${strip ? stripShape(cx, cy) : `<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic><pic:nvPicPr><pic:cNvPr id="3" name="页眉图 1"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="image"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="${cx}" cy="${cy}"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic>`}</wp:anchor></w:drawing>${strip ? '</mc:Choice></mc:AlternateContent>' : ''}</w:r>`
const shape = (width, height) => `<w:r><mc:AlternateContent><mc:Choice Requires="wps"><w:drawing><wp:inline distT="0" distB="0" distL="0" distR="0"><wp:extent cx="${width}" cy="${height}"/><wp:docPr id="9" name="形状 1"/><wp:cNvGraphicFramePr/><a:graphic><a:graphicData uri="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"><wps:wsp><wps:cNvSpPr/><wps:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="${width}" cy="${height}"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val="DDDDDD"/></a:solidFill></wps:spPr><wps:bodyPr/></wps:wsp></a:graphicData></a:graphic></wp:inline></w:drawing></mc:Choice></mc:AlternateContent></w:r>`

const inlinePicture = (width, height) => `<w:r><w:drawing><wp:inline distT="0" distB="0" distL="0" distR="0"><wp:extent cx="${width}" cy="${height}"/><wp:docPr id="9" name="图 1"/><wp:cNvGraphicFramePr/><a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic><pic:nvPicPr><pic:cNvPr id="9" name="图 1"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="image"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="${width}" cy="${height}"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>`

export async function headerWrapDocx({ wrap = WRAPS.square, cx = 1064895, cy = 10772140, title = '', inline = true, width = 6053328, height = 360000, body = 'shape', strip = false, words = '合同正文', part = 'header', caption = '页眉的字' } = {}) {
  const zip = new JSZip(), root = part === 'header' ? 'hdr' : 'ftr', TYPE = 'application/vnd.openxmlformats-officedocument.wordprocessingml.', REL = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships/'
  const relations = items => `<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${items.map(([id, type, target]) => `<Relationship Id="${id}" Type="${REL}${type}" Target="${target}"/>`).join('')}</Relationships>`
  zip.file('[Content_Types].xml', `<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="png" ContentType="image/png"/><Override PartName="/word/document.xml" ContentType="${TYPE}document.main+xml"/><Override PartName="/word/${part}1.xml" ContentType="${TYPE}${part}+xml"/></Types>`)
  zip.file('_rels/.rels', relations([['r1', 'officeDocument', 'word/document.xml']]))
  zip.file('word/_rels/document.xml.rels', relations([['part', part, part + '1.xml'], ['image', 'image', 'media/image1.png']]))
  zip.file(`word/_rels/${part}1.xml.rels`, relations([['image', 'image', 'media/image1.png']]))
  zip.file('word/media/image1.png', PNG, { base64: true })
  zip.file(`word/${part}1.xml`, `<?xml version="1.0" encoding="UTF-8"?><w:${root} ${NS}><w:p>${picture(wrap, cx, cy, title, strip)}${caption ? text(caption) : ''}</w:p></w:${root}>`)
  zip.file('word/document.xml', `<?xml version="1.0" encoding="UTF-8"?><w:document ${NS}><w:body><w:p>${words ? text(words) : ''}${inline ? body === 'picture' ? inlinePicture(width, height) : shape(width, height) : ''}</w:p><w:p>${text('别的段落')}</w:p><w:sectPr><w:${part}Reference w:type="default" r:id="part"/><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1417" w:right="1701" w:bottom="1276" w:left="1701" w:header="720" w:footer="720" w:gutter="0"/></w:sectPr></w:body></w:document>`)
  return zip.generateAsync({ type: 'uint8array' })
}

/**
 * Several headers in one file. Each section says which of its headers ('default', 'first', 'even') hold the high picture,
 * which are there without it, and what its paragraphs are: a string, 'WIDE' for words and the wide shape, 'PAGE' for a new page.
 */
export async function headerWrapSections(sections, { wrap = WRAPS.square, cx = 1064895, cy = 10772140, width = 6053328, height = 360000 } = {}) {
  const zip = await JSZip.loadAsync(await headerWrapDocx()), even = sections.some(s => [...(s.high || []), ...(s.plain || [])].includes('even'))
  const headers = [], sectPr = ({ high = [], plain = [] }) => {
    const refs = [...high.map(when => [when, true]), ...plain.map(when => [when, false])].map(([when, tall]) => {
      headers.push(`<w:p>${tall ? picture(wrap, cx, cy, '', false) : ''}${text('页眉' + (headers.length + 1))}</w:p>`)
      return `<w:headerReference w:type="${when}" r:id="h${headers.length}"/>`
    }).join('')
    return `<w:sectPr>${refs}<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1417" w:right="1701" w:bottom="1276" w:left="1701" w:header="720" w:footer="720" w:gutter="0"/>${[...high, ...plain].includes('first') ? '<w:titlePg/>' : ''}</w:sectPr>`
  }
  const body = sections.map((section, i) => {
    const properties = sectPr(section), words = section.body.map(t => `<w:p>${t === 'WIDE' ? text('图前的字') + shape(width, height) : t === 'PAGE' ? '<w:r><w:br w:type="page"/></w:r>' : text(t)}</w:p>`).join('')
    return words + (i < sections.length - 1 ? `<w:p><w:pPr>${properties}</w:pPr></w:p>` : properties)
  }).join('')
  const edit = async (name, change) => zip.file(name, change(await zip.file(name).async('string')))
  await edit('word/document.xml', xml => xml.replace(/<w:body>[^]*<\/w:body>/, () => `<w:body>${body}</w:body>`))
  const type = kind => `application/vnd.openxmlformats-officedocument.wordprocessingml.${kind}+xml`, rel = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships/'
  await edit('[Content_Types].xml', xml => xml.replace(/<Override PartName="\/word\/header1.xml"[^>]*>/, '').replace('</Types>', headers.map((_, i) => `<Override PartName="/word/header${i + 1}.xml" ContentType="${type('header')}"/>`).join('') + `<Override PartName="/word/settings.xml" ContentType="${type('settings')}"/></Types>`))
  await edit('word/_rels/document.xml.rels', xml => xml.replace(/<Relationship Id="part"[^>]*>/, '').replace('</Relationships>', headers.map((_, i) => `<Relationship Id="h${i + 1}" Type="${rel}header" Target="header${i + 1}.xml"/>`).join('') + `<Relationship Id="settings" Type="${rel}settings" Target="settings.xml"/></Relationships>`))
  const images = await zip.file('word/_rels/header1.xml.rels').async('string')
  headers.forEach((inner, i) => zip.file(`word/header${i + 1}.xml`, `<?xml version="1.0" encoding="UTF-8"?><w:hdr ${NS}>${inner}</w:hdr>`).file(`word/_rels/header${i + 1}.xml.rels`, images))
  zip.file('word/settings.xml', `<?xml version="1.0" encoding="UTF-8"?><w:settings ${NS}>${even ? '<w:evenAndOddHeaders/>' : ''}</w:settings>`)
  return zip.generateAsync({ type: 'uint8array' })
}
