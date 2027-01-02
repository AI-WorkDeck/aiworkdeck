// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Small made-up .docx files, one per form the engine reads wrongly (dev-board#3141), and `story`, which writes a
// file out as text: words, pictures and note numbers with the deletion or insertion they stand in, who made it and when,
// notes where they are cited, table rows added or deleted, the place of frames, section ends (§), starts, paper, page numbers and headers, and
// the Word version the file is laid out for. A changed paragraph end is written after its ¶.
import JSZip from 'jszip'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const R = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const P = 'http://schemas.openxmlformats.org/package/2006/'
const NS = `xmlns:w="${W}" xmlns:r="${R}" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"`
const PNG = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==', 'base64')

const r = t => `<w:r><w:t xml:space="preserve">${t}</w:t></w:r>`
const d = t => `<w:r><w:delText xml:space="preserve">${t}</w:delText></w:r>`
const p = (inner, properties = '') => `<w:p>${properties && `<w:pPr>${properties}</w:pPr>`}${inner}</w:p>`
let ids = 10
const by = (author = '张三') => `w:id="${ids++}" w:author="${author}" w:date="2026-12-01T00:00:00Z"`
const tracked = (kind, inner, author) => `<w:${kind} ${by(author)}>${inner}</w:${kind}>`
/** A paragraph whose alignment was changed while changes were tracked. */
const realigned = inner => p(inner, `<w:jc w:val="center"/><w:pPrChange ${by()}><w:pPr><w:jc w:val="left"/></w:pPr></w:pPrChange>`)
const control = (kind, id, inner) => `<w:sdt><w:sdtPr>${kind}<w:id w:val="${id}"/></w:sdtPr><w:sdtContent>${inner}</w:sdtContent></w:sdt>`
const cell = inner => `<w:tc><w:tcPr><w:tcW w:w="4500" w:type="dxa"/></w:tcPr>${inner}</w:tc>`
const sect = ({ refs = [], type = '', extra = '' } = {}) => `<w:sectPr>${refs.map(([kind, when, id]) => `<w:${kind}Reference w:type="${when}" r:id="${id}"/>`).join('')}${type && `<w:type w:val="${type}"/>`}<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="708" w:footer="708" w:gutter="0"/>${extra}</w:sectPr>`
const PICTURE = '<w:r><w:drawing><wp:anchor distT="0" distB="0" distL="0" distR="0" simplePos="0" relativeHeight="2" behindDoc="0" locked="0" layoutInCell="1" allowOverlap="1"><wp:simplePos x="0" y="0"/><wp:positionH relativeFrom="column"><wp:posOffset>0</wp:posOffset></wp:positionH><wp:positionV relativeFrom="paragraph"><wp:posOffset>219075</wp:posOffset></wp:positionV><wp:extent cx="600000" cy="600000"/><wp:wrapSquare wrapText="bothSides"/><wp:docPr id="7" name="P"/><wp:cNvGraphicFramePr/><a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic><pic:nvPicPr><pic:cNvPr id="7" name="P"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="img"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="600000" cy="600000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:anchor></w:drawing></w:r>'

export async function docx(body, { headers = {}, footnotes = {}, endnotes = {}, comments = '', replies = '', comment = '', evenAndOdd = false, mirrored = false, mode = 15 } = {}) {
  const zip = new JSZip(), types = [], rels = []
  const add = (name, kind, xml) => {
    zip.file(`word/${name}.xml`, xml)
    types.push(`<Override PartName="/word/${name}.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.${kind}+xml"/>`)
    rels.push(`<Relationship Id="${name}" Type="${R}/${kind}" Target="${name}.xml"/>`)
    // a picture is looked up in the relationships of its own part; without them its frame is saved empty
    if (xml.includes('r:embed="img"')) zip.file(`word/_rels/${name}.xml.rels`, `<Relationships xmlns="${P}relationships"><Relationship Id="img" Type="${R}/image" Target="media/i.png"/></Relationships>`)
  }
  for (const [name, xml] of Object.entries(headers)) {
    const kind = name.startsWith('header') ? 'header' : 'footer', root = kind === 'header' ? 'w:hdr' : 'w:ftr'
    add(name, kind, `<${root} ${NS}>${xml}</${root}>`)
  }
  for (const [kind, notes] of [['footnote', footnotes], ['endnote', endnotes]]) {
    if (!Object.keys(notes).length) continue
    const line = (id, type) => `<w:${kind} w:id="${id}" w:type="${type}"><w:p><w:r><w:${type}/></w:r></w:p></w:${kind}>`
    add(kind + 's', kind + 's', `<w:${kind}s ${NS}>${line(-1, 'separator')}${line(0, 'continuationSeparator')}${Object.entries(notes).map(([id, xml]) => `<w:${kind} w:id="${id}">${xml}</w:${kind}>`).join('')}</w:${kind}s>`)
  }
  if (comments) add('comments', 'comments', `<w:comments ${NS} xmlns:w14="http://schemas.microsoft.com/office/word/2010/wordml">${comments}</w:comments>`)
  if (replies) {
    zip.file('word/commentsExtended.xml', `<w15:commentsEx xmlns:w15="http://schemas.microsoft.com/office/word/2012/wordml">${replies}</w15:commentsEx>`)
    types.push('<Override PartName="/word/commentsExtended.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.commentsExtended+xml"/>')
    rels.push('<Relationship Id="commentsExtended" Type="http://schemas.microsoft.com/office/2011/relationships/commentsExtended" Target="commentsExtended.xml"/>')
  }
  if (comment && !comments) add('comments', 'comments', `<w:comments ${NS}><w:comment w:id="5" w:author="王五" w:date="2026-12-01T00:00:00Z" w:initials="W">${p(r(comment))}</w:comment></w:comments>`)
  add('settings', 'settings', `<w:settings ${NS}>${mirrored ? '<w:mirrorMargins/>' : ''}${evenAndOdd ? '<w:evenAndOddHeaders/>' : ''}<w:compat><w:compatSetting w:name="compatibilityMode" w:uri="http://schemas.microsoft.com/office/word" w:val="${mode}"/></w:compat></w:settings>`)
  rels.push(`<Relationship Id="img" Type="${R}/image" Target="media/i.png"/>`)
  zip.file('word/media/i.png', PNG)
  zip.file('[Content_Types].xml', `<Types xmlns="${P}content-types"><Default Extension="png" ContentType="image/png"/><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>${types.join('')}</Types>`)
  zip.file('_rels/.rels', `<Relationships xmlns="${P}relationships"><Relationship Id="d" Type="${R}/officeDocument" Target="word/document.xml"/></Relationships>`)
  zip.file('word/_rels/document.xml.rels', `<Relationships xmlns="${P}relationships">${rels.join('')}</Relationships>`)
  zip.file('word/document.xml', `<w:document ${NS}><w:body>${body}</w:body></w:document>`)
  return zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
}

/** Sections of two paragraphs, each with its own header and footer. */
function sections(types, { extra = '', evenAndOdd = false } = {}) {
  const headers = {}, last = types.length - 1
  let body = ''
  types.forEach((type, i) => {
    const refs = (evenAndOdd ? ['default', 'even'] : ['default']).flatMap(when => ['header', 'footer'].map(kind => {
      const id = kind + when + i
      headers[id] = p(r(`第${i + 1}节${kind}${when}`))
      return [kind, when, id]
    }))
    const properties = sect({ refs, type, extra: i ? extra : '' })
    body += p(r(`第${i + 1}节正文一`)) + (i < last ? p(r(`第${i + 1}节正文末`), properties) : p(r(`第${i + 1}节正文末`)) + properties)
  })
  return docx(body, { headers, evenAndOdd })
}
/** Sections said in full: `[type, what else its properties hold, headers and footers by kind, paragraphs or how many, what the last paragraph also holds, what comes first]`, taken over from the one before when left out. */
function varied(list, more = {}) {
  const headers = {}, last = list.length - 1
  const body = list.map(([type, extra = '', own = {}, count = 2, held = '', first = ''], i) => {
    const refs = Object.entries(own).map(([key, words]) => { const [kind, when] = key.split(' '), id = kind + when + i; headers[id] = words === LINE ? LINE : p(r(words)); return `<w:${kind}Reference w:type="${when}" r:id="${id}"/>` }).join('')
    const properties = `<w:sectPr>${refs}${type && `<w:type w:val="${type}"/>`}${extra.includes('<w:pgSz') ? '' : UPRIGHT}${extra}</w:sectPr>`
    const words = Array.isArray(count) ? count.map(r) : Array.from({ length: count }, (_, n) => r(`第${i + 1}节第${n + 1}段`)), end = words.pop() || ''
    return first + words.map(inner => p(inner)).join('') + (i < last ? p(end + held, properties) : p(end) + properties)
  }).join('')
  return docx(body, { headers, ...more })
}
/** A header or footer of a drawn line and no words. */
const LINE = p('', '<w:pBdr><w:bottom w:val="double" w:sz="12" w:space="1" w:color="FF0000"/></w:pBdr>')
const UPRIGHT = '<w:pgSz w:w="11906" w:h="16838"/>', TURNED = '<w:pgSz w:w="16838" w:h="11906" w:orient="landscape"/>', FIRST = '<w:titlePg/>'
const TABLE = `<w:tbl><w:tblPr><w:tblW w:w="5000" w:type="pct"/></w:tblPr><w:tblGrid><w:gridCol w:w="4500"/></w:tblGrid><w:tr><w:tc><w:tcPr><w:tcW w:w="4500" w:type="dxa"/></w:tcPr>${p(r('表内文字'))}</w:tc></w:tr></w:tbl>`
const BOX = `<w:r><w:pict><v:rect xmlns:v="urn:schemas-microsoft-com:vml" id="box" style="position:absolute;margin-left:200pt;margin-top:0;width:90pt;height:40pt;z-index:1"><v:textbox><w:txbxContent>${p(r('框内文字'))}</w:txbxContent></v:textbox></v:rect></w:pict></w:r>`
const margins = (left, top = 1440, gutter = 0) => `<w:pgMar w:top="${top}" w:right="1440" w:bottom="1440" w:left="${left}" w:header="708" w:footer="708" w:gutter="${gutter}"/>`
const BORDERS = `<w:pgBorders w:offsetFrom="page">${['top', 'left', 'bottom', 'right'].map(side => `<w:${side} w:val="single" w:sz="4" w:space="24" w:color="auto"/>`).join('')}</w:pgBorders>`
const TWO = '<w:cols w:num="2" w:space="425"/>', DOWN = '<w:textDirection w:val="tbRl"/>', LINES = '<w:docGrid w:type="lines" w:linePitch="312"/>'
/** Three sections with a page setup of their own; `change` says what the user made of them. */
const setUp = (change = list => list, more) => varied(change([['', margins(720, 1440, 567) + BORDERS, {}, ['甲']], ['', margins(1800, -1440) + '<w:vAlign w:val="center"/>', {}, ['乙']], ['', TURNED + margins(1000) + TWO + DOWN + LINES, {}, ['丙']]]), more)
const UNTRACKED = ['set_track_changes', { on: false }]
/** What the user sets in the editor is what is saved, and the rest is still the file's. */
const userMade = async () => [
  // Known: on a page with borders the engine takes 40 mm up to the border, and the file counts from the text.
  ['sections margins set by the user', await setUp(), true, [['set_page_setup', { margins: { left: 40 } }]], await setUp(([a, ...rest]) => [['', margins(3075, 1440, 567) + BORDERS, {}, ['甲']], ...rest])],
  ['sections turned by the user', await setUp(), true, [['set_page_setup', { orientation: 'landscape' }]], await setUp(([a, ...rest]) => [['', TURNED + margins(720, 1440, 567) + BORDERS, {}, ['甲']], ...rest])],
  // Known: with the page style of the section around it, the engine writes the break as a page break.
  ['sections one put in by the user', await setUp(), true, [UNTRACKED, ['insert_break', { breakType: 'sectionNext' }]], await setUp(([a, ...rest]) => [[...a, '', p('<w:r><w:br w:type="page"/></w:r>')], ...rest])],
  ['sections one taken out by the user', await setUp(), true, [UNTRACKED, ['select_paragraph', { index: 1 }], ['collapse_selection', { to: 'start' }], ['delete_backward', {}]], await setUp(([a, b, c]) => [['', a[1], {}, ['甲乙']], c])],
]
const numbered = attributes => `<w:pgNumType ${attributes}/>`
const one = (body, parts) => docx(p(r('正文第一段')) + body + sect(), parts)
const cite = (id, kind = 'footnote') => `<w:r><w:${kind}Reference w:id="${id}"/></w:r>`
const FOOT = '<w:r><w:footnoteRef/></w:r>', END = '<w:r><w:endnoteRef/></w:r>'
const PART = '<w:docPartObj><w:docPartGallery w:val="Page Numbers (Bottom of Page)"/><w:docPartUnique/></w:docPartObj>'
const LIST = '<w:dropDownList><w:listItem w:displayText="甲" w:value="1"/></w:dropDownList>'
const sentence = inner => p(r('保留的开头') + inner + r('保留的结尾'))
const sameRun = (after, kind = 'footnote') => one(p(r('前文') + `<w:r><w:${kind}Reference w:id="1"/>${after}</w:r>` + r('后文')),
  { footnotes: { 1: p(FOOT + r('注一')) }, endnotes: { 1: p(END + r('尾一')) } })

const UNDERLINED = inner => `<w:r><w:rPr><w:u w:val="single"/></w:rPr>${inner}</w:r>`
const table = rows => `<w:tbl><w:tblPr><w:tblW w:w="9000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4500"/><w:gridCol w:w="4500"/></w:tblGrid>${rows.map(cells => `<w:tr>${cells.map(cell).join('')}</w:tr>`).join('')}</w:tbl>`
const PAGE_BREAK = '<w:r><w:br w:type="page"/></w:r>'
const signature = mode => one(table([[p(r('甲方：') + UNDERLINED('<w:t xml:space="preserve">        </w:t>')), p(r('签字：') + UNDERLINED('<w:tab/><w:tab/>'))]]) + p(r('表后一段')), { mode })
const FRAME = '<w:framePr w:hSpace="180" w:wrap="around" w:vAnchor="text" w:hAnchor="margin" w:y="1"/>'
const DROPPED = '<w:framePr w:dropCap="drop" w:lines="2" w:wrap="around" w:vAnchor="text" w:hAnchor="text"/>'
const changed = () => sentence(tracked('ins', r('加上的'))) + p(r('没动的')) + sentence(tracked('del', d('删掉的'), '李四')) + sentence(tracked('moveFrom', r('挪走的'))) + sentence(tracked('moveTo', r('挪走的')))
  + table([[sentence(tracked('ins', r('格里加的'))), sentence(tracked('del', d('格里删的')))]]) + p(r('最后一段'))
/** A paragraph, and a table row, added or deleted whole and formatted while changes were tracked. */
const whole = (kind, words, properties = '<w:jc w:val="center"/>') => p(tracked(kind, kind === 'del' ? d(words) : r(words)),
  `${properties}<w:rPr><w:${kind} ${by()}/></w:rPr><w:pPrChange ${by()}><w:pPr><w:jc w:val="left"/></w:pPr></w:pPrChange>`)
const row = (kind, words) => table([['一', '二'].map(n => whole(kind, words + n))]).match(/<w:tr>[^]*<\/w:tr>/)[0].replace('<w:tr>', `<w:tr><w:trPr><w:${kind} ${by()}/></w:trPr>`)
/** `before` changes come first: which paragraphs the engine loses a change in depends on how many there are. */
const formatted = before => one(p(r('开头') + ['ins', 'del', 'ins'].slice(0, before).map((kind, i) => tracked(kind, kind === 'del' ? d('前删' + i) : r('前加' + i)) + r('隔开')).join(''))
  + whole('ins', '新加的一段') + p(r('没动的一段')) + whole('del', '删掉的一段') + p(r('没动的又一段'))
  + table([[p(r('甲')), p(r('乙'))], [p(r('丙')), p(r('丁'))]]).replace('</w:tbl>', () => row('ins', '新加的行') + row('del', '删掉的行') + '</w:tbl>') + p(r('最后一段')))
/** Three notes, each added or deleted whole, its number included. */
const notes = (kind, note, number) => one(p(r('前文') + [1, 2, 3].map(id => tracked(kind, cite(id, note)) + r('后文' + id)).join('')),
  { [note + 's']: Object.fromEntries([1, 2, 3].map(id => [id, p(tracked(kind, number + (kind === 'del' ? d('注' + id) : r('注' + id))))])) })
const INS_END = () => `<w:rPr><w:ins ${by()}/></w:rPr>`, DEL_END = () => `<w:rPr><w:del ${by()}/></w:rPr>`
/** Eight times over: which of them the engine loses depends on how many changes there are. */
const manyTimes = paragraph => one(Array.from({ length: 8 }, paragraph).join('') + p(r('最后一段')))
const manyDeleted = () => Array.from({ length: 7 }, (_, i) => realigned(tracked('del', d(`删${i}`)) + r(`留${i}`))).join('')
const beside = inner => one(sentence(inner))

/** One change of a file reworded on the way is accepted or rejected: the others stay, and that one does not come back. */
async function resolved(action, left) {
  const file = inner => { ids = 500; return one(table([[p(r('甲方'), FRAME), p(r('乙方'), FRAME)]]) + realigned(inner + r('原来的')) + p(r('隔开')) + realigned(tracked('del', d('删掉的')) + r('留下的')) + p(r('最后一段'))) }
  return [[`one of the changes: ${action}`, await file(tracked('ins', r('加上的'))), true, [['resolve', { text: '加上的', action }]], await file(left)]]
}

const GRID = () => table([[p(r('甲')), p(r('乙'))]])
const [INSERTED, DELETED] = ['ins', 'del'].map(kind => words => p(tracked(kind, kind === 'del' ? d(words) : r(words)), kind === 'del' ? DEL_END() : INS_END()))
const controlled = inner => `<w:sdt><w:sdtPr><w:id w:val="77"/></w:sdtPr><w:sdtContent>${inner}</w:sdtContent></w:sdt>`
const movedWhole = (kind, id) => `<w:p><w:pPr><w:rPr><w:${kind} ${by()}/></w:rPr></w:pPr><w:${kind}RangeStart w:id="${id}" w:author="张三" w:date="2026-12-01T00:00:00Z" w:name="move1"/>${tracked(kind, r('挪走的一段'))}</w:p><w:${kind}RangeEnd w:id="${id}"/>`
/** Changes around no text at all, as the editor itself wrote them up to 0.99.1: in empty paragraphs they stay, next to text the engine drops them. */
async function hollow() {
  const empty = (kind, end, own = '', author) => p(tracked(kind, '<w:r><w:rPr></w:rPr></w:r>', author), end() + own), nested = () => p(tracked('ins', tracked('del', '<w:r><w:rPr></w:rPr></w:r>', '李四')), BOTH())
  const beside = around => one(p(r('前') + around + r('后')) + empty('del', DEL_END) + GRID() + p(r('最后一段')))
  return [
    ['empty paragraphs deleted or added before tables, a change around nothing in them', await one(empty('del', DEL_END) + GRID() + empty('ins', INS_END) + GRID() + nested() + GRID() + p(r('最后一段'))), true],
    ['empty paragraphs deleted or added in the text, a change around nothing in them', await one(p(r('开头')) + empty('del', DEL_END) + p(r('隔开')) + empty('ins', INS_END) + p(r('又隔开')) + nested() + p(r('最后一段'))), false],
    ['empty paragraphs deleted or added that end sections, a change around nothing in them', await one(empty('del', DEL_END, sect()) + p(r('隔开')) + empty('ins', INS_END, CONTINUOUS()) + p(r('最后一段'))), true],
    ['change around nothing next to text', await beside(tracked('del', '<w:r><w:rPr></w:rPr></w:r>')), true, [], await beside(''), { settled: 1 }],
  ]
}
const beforeTable = (...paragraphs) => one(paragraphs.map(inner => inner + GRID()).join('') + p(r('最后一段')))
/** Of the paragraphs before tables, the change in the first one is settled: its end is no change any more, the others are. */
const settled = async (action, left) => {
  const file = first => { ids = 700; return beforeTable(first, INSERTED('加上的一段'), DELETED('删掉的又一段')) }
  return [[`paragraph deleted before a table: ${action}`, await file(DELETED('删掉的一段')), true, [['resolve', { text: '删掉的一段', action }]], await file(p(left))]]
}

/** Deleted at both its ends: with the last one rejected, what the end of the paragraph belonged to is gone, the first one stays. */
const twoStretches = async () => {
  const file = (last, end) => { ids = 700; return beforeTable(p(tracked('del', d('第一删')) + r('中间留着') + last, end), DELETED('删掉的又一段')) }
  return [['paragraph deleted at both ends before a table: the last one rejected', await file(tracked('del', d('第二删')), DEL_END()), true, [['resolve', { text: '第二删', action: 'reject' }]], await file(r('第二删'))]]
}

/** Words one person added and another (or the same one) deleted again, with nothing after them in the paragraph. */
const again = (words, author = '李四') => tracked('ins', tracked('del', d(words), author))
const BOTH = (author = '李四') => `<w:rPr><w:ins ${by()}/><w:del ${by(author)}/></w:rPr>`
const WHOLE = (words, author) => p(again(words, author), BOTH(author))
/** The deletion is settled: accepted, the words are gone; rejected, they are an insertion as before. */
const settledAgain = async (action, left) => {
  const file = first => { ids = 900; return one(p(r('前文') + first()) + p(r('隔开')) + p(r('又一段') + again('另一处')) + p(r('最后一段'))) }
  return [[`insertion deleted again: ${action}`, await file(() => again('先加后删')), true, [['resolve', { text: '先加后删', action }]], await file(left)],
    [`insertion deleted again: ${action} at the end of the paragraph`, await file(() => again('先加后删')), true, [['resolve at the end', { text: '先加后删', action }]], await file(left)]]
}

/** An insertion inside the move that took it away; and that move settled. */
const moved = (gone, before = r('前文')) => one(p(before + gone) + sentence(tracked('moveTo', r('挪到这里'))) + p(r('最后一段')))
/** A move the way Word marks it, with where it starts and where it goes named. */
const marked = (kind, inner, name = 'move7') => { const id = ++ids; return `<w:${kind}RangeStart w:id="${id}" w:author="张三" w:date="2026-12-01T00:00:00Z" w:name="${name}"/>${inner}<w:${kind}RangeEnd w:id="${id}"/>` }
const came = (words, name, author) => marked('moveFrom', tracked('moveFrom', r(words), author), name)
const wentAndGone = (words, name, by, author) => marked('moveTo', tracked('moveTo', tracked('del', d(words), by), author), name)
/** A row of a table moved down, as Word writes it: each paragraph's end moved with its words, one range over the cells. */
const rowsMoved = () => {
  const end = kind => `<w:rPr><w:${kind} ${by()}/></w:rPr>`
  const row = kind => `<w:tr><w:trPr><w:${kind === 'moveTo' ? 'ins' : 'del'} ${by()}/></w:trPr>${['移甲', '移乙'].map(words => cell(p(tracked(kind, r(words)), end(kind)))).join('')}</w:tr>`
  const over = (kind, id) => row(kind).replace(`<w:${kind} `, '\0').replace('</w:pPr>', `</w:pPr><w:${kind}RangeStart w:id="${id}" w:author="张三" w:date="2026-12-01T00:00:00Z" w:name="move3"/>`).replace('\0', `<w:${kind} `) + `<w:${kind}RangeEnd w:id="${id}"/>`
  return table([[p(r('留甲')), p(r('留乙'))]]).replace('<w:tr>', () => over('moveFrom', 71) + '<w:tr>').replace('</w:tbl>', () => over('moveTo', 72) + '</w:tbl>')
}
/** Three paragraphs in one range, the first and the last in part. */
const acrossParagraphs = (kind, made = r) => { const end = `<w:rPr><w:${kind} ${by('李四')}/></w:rPr>`, part = words => tracked(kind, made(words), '李四'); return marked(kind, part('头段尾') + '\0' + part('中段') + '\0' + part('尾段头')).split('\0').map((inner, i) => [inner, i < 2 ? end : '']) }
const settledMove = async (action, left) => {
  const file = first => { ids = 900; return one(p(r('前文') + first()) + p(r('又一段') + tracked('moveFrom', tracked('ins', r('另一处')), '李四')) + p(r('最后一段'))) }
  return [[`added and moved away: ${action}`, await file(() => tracked('moveFrom', tracked('ins', r('加了又挪')), '李四')), true, [['resolve', { text: '加了又挪', action }]], await file(left)]]
}

/** Rows marked as added or deleted, between two that are not. `marks` are [kind, author], `cells` what the row holds. */
const markedRow = (marks, ...cells) => `<w:tr><w:trPr>${marks.map(([kind, author]) => `<w:${kind} ${by(author)}/>`).join('')}</w:trPr>${cells.map(cell).join('')}</w:tr>`
const gridOf = (...rows) => table([[p(r('表头')), p(r('表头二'))], [p(r('表尾')), p(r('表尾二'))]]).replace('</w:tr>', () => '</w:tr>' + rows.join(''))
const withRows = (...rows) => one(gridOf(...rows) + p(r('最后一段')))
const BOLD = t => `<w:r><w:rPr><w:b/></w:rPr><w:delText>${t}</w:delText></w:r>`
/** Deleted in two pieces, one of them bold, and realigned: the engine loses the mark of such a row. */
const PIECES = (one, two) => whole('del', one).replace(/<\/w:del>(?=<\/w:p>$)/, () => BOLD(two) + '</w:del>')
const DEL = [['del']], INS = [['ins']]
/** What is settled in or around such a row; `left` is the row, and the words elsewhere, that must then be there. */
const settledRow = async (said, edits, left, cells = [PIECES('删甲', '粗甲'), DELETED('删乙')], loses = true, notes = {}) => {
  const file = (row, elsewhere) => { ids = 1100; return one(gridOf(row) + p(r('后文') + elsewhere) + p(r('最后一段'))) }
  return [`row deleted whole: ${said}`, await file(markedRow(DEL, ...cells), tracked('ins', r('别处加的'))), loses, edits, await file(...left), notes]
}

/** What a paragraph end says of its former formatting, its own deletion once more: older files have it so. */
const FORMER = () => `<w:rPr><w:del ${by()}/><w:b/><w:rPrChange ${by()}><w:rPr><w:del ${by()}/></w:rPr></w:rPrChange></w:rPr>`
const emptyCells = (...kinds) => table([[p(r('甲')), p(r('乙'))]]).replace('</w:tbl>', () => '<w:tr>' + kinds.map(kind => `<w:tc><w:tcPr><w:tcW w:w="4500" w:type="dxa"/><w:cell${kind} ${by()}/></w:tcPr>${p('')}</w:tc>`).join('') + '</w:tr></w:tbl>')
const CONTINUOUS = () => sect({ type: 'continuous' })
/** The same text in a header, a footer, a footnote and an endnote, `said` telling them apart. */
const everywhere = inner => docx(p(r('正文') + cite(1) + r('后文') + cite(1, 'endnote') + r('完')) + sect({ refs: [['header', 'default', 'header1'], ['footer', 'default', 'footer1']] }),
  { headers: { header1: inner('页眉', ''), footer1: inner('页脚', '') }, footnotes: { 1: inner('脚注', FOOT) }, endnotes: { 1: inner('尾注', END) } })

/** Changes next to each other that one person made within a minute, where the engine loses the marks: they are not to become one. */
const closeTimes = async () => {
  const made = []
  for (const kind of ['ins', 'del']) for (const minutes of [[40, 41, 42], [42, 41, 40]]) for (const says of ['words', 'nothing']) {
    const change = minute => `<w:${kind} w:id="${ids++}" w:author="张三" w:date="2026-12-01T12:${minute}:00Z"`
    const run = (minute, words) => `${change(minute)}>${(kind === 'ins' ? r : d)(words)}</w:${kind}>`
    const whole = (nth, own = '') => p(says === 'words' ? run(minutes[nth], '第' + nth + '句') : '', `<w:rPr>${change(minutes[nth])}/></w:rPr>${own}`)
    const three = own => whole(0) + whole(1) + whole(2, own), table = inner => `<w:tbl><w:tblPr><w:tblW w:w="4500" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4500"/></w:tblGrid>${inner}</w:tbl>`
    const parts = [three() + table(`<w:tr>${cell(p(r('格')))}</w:tr>`), table(`<w:tr>${cell(three())}</w:tr>`) + whole(0), three(sect())]
    if (says === 'nothing') parts.push(whole(0, CONTINUOUS()) + whole(1, CONTINUOUS()))
    else {
      parts.push(table([0, 1, 2].map(nth => `<w:tr><w:trPr>${change(minutes[nth])}/></w:trPr>${cell(whole(nth))}</w:tr>`).join('')))
      parts.push(p(run(minutes[0], '前半') + run(minutes[1], '后半'), `<w:rPr>${change(minutes[1])}/></w:rPr>`) + table(`<w:tr>${cell(p(r('格')))}</w:tr>`))
    }
    made.push([`changes a minute apart, ${kind} ${minutes[0]} first, ${says}`, await docx(parts.map((part, nth) => p(r('隔开的一段' + nth)) + part).join('') + p(r('最后一段')) + sect()), true])
  }
  return made
}

/**
 * [name, file, whether the engine loses something of it when it is opened as it is, and for a file changed on the way:
 * the commands (`resolve` takes the change by its words, `resolve at the end` with the caret behind them), and the file it must then say the same as,
 * `unplaced`: marks the save must report as left out;
 * `floats`: with a table in a footnote, which the engine always writes as a floating one with an empty paragraph after it]
 */
export const cases = async () => [
  ['sections odd', await sections(['', '', 'oddPage', '']), true],
  ['sections even and odd', await sections(['', '', 'evenPage', 'oddPage']), true],
  ['sections all odd', await sections(['oddPage', 'oddPage', 'oddPage']), true],
  ['sections odd, numbering restarts, even headers', await sections(['', 'oddPage'], { evenAndOdd: true, extra: '<w:pgNumType w:start="1"/>' }), true],
  ['sections continuous with own headers', await sections(['', 'continuous']), true],
  ['sections next page', await sections(['', 'nextPage', '']), false],
  ['sections turned and back', await varied([['', '', { 'header default': '甲' }], ['', TURNED], ['', '']]), false],
  ['sections odd, one paragraph each', await varied([['oddPage', TURNED, { 'header default': '甲' }, 1], ['oddPage', TURNED, {}, 1], ['oddPage', TURNED, {}, 1]]), true],
  ['sections continuous on other paper', await varied([['', '', { 'header default': '甲' }], ['continuous', TURNED], ['continuous', '']]), true],
  ['sections continuous, numbers of their own', await varied([['', '', { 'footer default': '脚' }], ['continuous', numbered('w:fmt="lowerRoman" w:start="3"')], ['continuous', numbered('w:start="1"')]]), true],
  ['sections continuous after a first page', await varied([['', FIRST, { 'header default': '常', 'header first': '首' }], ['continuous', ''], ['', '']]), true],
  ['sections continuous with a first page', await varied([['', '', { 'header default': '常' }], ['continuous', FIRST]]), true],
  // Known: the engine itself moves a text box one character forward each time a file is opened and saved, so its paragraph holds nothing else here.
  ['sections text box where a section ends', await varied([['', FIRST, { 'header default': '常', 'header first': '首' }, 0, BOX, p(r('第1节第1段'))], ['continuous', ''], ['', '']]), true],
  ['sections table first after a continuous one', await varied([['', '', { 'header default': '甲' }], ['continuous', ''], ['', '', {}, 2, '', TABLE], ['continuous', ''], ['oddPage', '', {}, 2, '', TABLE]]), true],
  ['sections first page used later', await varied([['', FIRST, { 'header default': '常', 'header first': '首' }], ['', ''], ['', FIRST]]), true],
  ['sections cover with a header and no footer', await varied([['', FIRST, { 'footer default': '脚', 'header first': '首' }]]), true],
  ['sections cover with a header and no footer, more sections', await varied([['', FIRST, { 'footer default': '脚', 'header first': '首' }], ['', FIRST]]), true],
  ['sections cover with a footer and no header', await varied([['', FIRST, { 'footer first': '首', 'header default': '眉' }]]), true],
  ['sections first page left blank later', await varied([['', '', { 'header default': '常', 'footer default': '脚' }], ['', ''], ['', FIRST]]), true],
  // The header or footer there is has no words (dev-board#3235): the engine puts that of the section before on the first page.
  ['sections first page after a header of a drawn line', await varied([['', '', { 'header default': '甲' }], ['', FIRST, { 'header default': LINE }]]), true],
  ['sections first page after an empty header', await varied([['', '', { 'header default': '甲' }], ['', FIRST, { 'header default': '' }]]), true],
  ['sections first page after an empty header and footer', await varied([['', '', { 'header default': '甲', 'footer default': '脚' }], ['', FIRST, { 'header default': '', 'footer default': '' }]]), true],
  ['sections first pages in both, an empty header in the later one', await varied([['', FIRST, { 'header default': '甲' }], ['', FIRST, { 'header default': '' }]]), false],
  ['sections first page after a header with words of its own', await varied([['', '', { 'header default': '甲' }], ['', FIRST, { 'header default': '乙' }]]), true],
  ['sections cover with a header and a drawn line for a footer', await varied([['', FIRST, { 'footer default': LINE, 'header first': '封面' }]]), true],
  ['sections first page after an empty header, then one more', await varied([['', '', { 'header default': '甲', 'footer default': '脚' }], ['', FIRST, { 'header default': '' }], ['', '']]), true],
  ['sections number formats', await varied([['', numbered('w:fmt="numberInDash"')], ['', numbered('w:fmt="chineseCounting"')], ['', numbered('w:start="1" w:chapStyle="1" w:chapSep="hyphen"')]]), true],
  ['sections next column', await varied([['', '<w:cols w:num="2" w:space="425"/>'], ['nextColumn', '<w:cols w:num="2" w:space="425"/>'], ['', '']]), true],
  ['sections with a page setup of their own', await setUp(), true],
  ['sections with a page setup of their own, running on', await varied([['', margins(720) + BORDERS, {}, 2], ['continuous', margins(1800, 1440, 283) + TWO], ['continuous', margins(720) + BORDERS]]), true],
  ['sections page break where a section ends, then one running on', await docx(p(r('第一段') + PAGE_BREAK, sect()) + p(r('第二段') + PAGE_BREAK, sect({ type: 'continuous' })) + p(r('第三段')) + sect({ type: 'continuous' })), true],
  ['sections one with borders and a gutter', await varied([['', margins(1440, -1700, 567) + BORDERS]], { mirrored: true }), true],
  ['sections with borders, a picture in a tracked change and a header', await varied([['', margins(1440, -1700, 567) + BORDERS, { 'header default': '甲' }, 2, tracked('ins', PICTURE)], ['', margins(1800, -1440)]]), true],
  ...await userMade(),
  ['header ends with a floating table', await docx(p(r('正文第一段')) + sect({ refs: [['header', 'default', 'header1']] }), { headers: {
    header1: `<w:tbl><w:tblPr><w:tblpPr w:vertAnchor="page" w:horzAnchor="page" w:tblpX="500" w:tblpY="400"/><w:tblW w:w="9000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4500"/><w:gridCol w:w="4500"/></w:tblGrid><w:tr>${cell(p(r('标志')))}${cell(p(r('某某律师事务所')) + p(r('地址一行')) + p(r('电话末行')))}</w:tr></w:tbl>` } }), true],
  ['deleted text around a floating picture', await one(sentence(tracked('del', d('删掉的前半') + PICTURE + d('删掉的后半')))), true],
  ['inserted text after a floating picture', await one(sentence(tracked('ins', PICTURE + r('新加的一句话')))), true],
  ['deleted text left outside its deletion', await one(sentence(tracked('del', PICTURE + d('删掉的前半')) + d('删掉的后半'))), true],
  ['special controls around footnotes', await one(p(r('正文') + cite(1) + r('中间') + cite(2) + r('结尾')),
    { footnotes: { 1: control(PART, 3, p(FOOT + r('注一'))), 2: control(PART, 4, p(FOOT + r('注二'))) } }), true],
  ['special controls around endnotes', await one(p(r('正文') + cite(1, 'endnote') + r('中间') + cite(2, 'endnote') + r('结尾')),
    { endnotes: { 1: control(LIST, 3, p(END + r('尾一'))), 2: control(LIST, 4, p(END + r('尾二'))) } }), true],
  ['footnote number, line break and text in one run', await sameRun('<w:br/><w:t>紧跟的文字</w:t>'), true],
  ['footnote number and text in one run', await sameRun('<w:t>紧跟的文字。</w:t>'), true],
  ['endnote number and text in one run', await sameRun('<w:t>紧跟的文字。</w:t>', 'endnote'), true],
  ['deletion that starts a realigned paragraph', await manyTimes(() => realigned(tracked('del', d('删掉的')) + r('留下的'))), true],
  ['realigned paragraphs deleted whole', await one(realigned(tracked('del', d('删掉的一段'))) + realigned(tracked('del', d('删掉的又一段'))) + p(r('最后一段'))), true],
  ['paragraphs in a row added or deleted whole and formatted', await one(['del', 'ins'].map(kind => [1, 2, 3].map(n => whole(kind, `${kind}第${n}段`)).join('') + p(r('没动的一段'))).join('')), true],
  ['insertion that starts a realigned paragraph', await manyTimes(() => realigned(tracked('ins', r('加上的')) + r('原来的'))), true],
  ['deletion of another person\'s insertion in a realigned paragraph', await manyTimes(() => realigned(tracked('ins', tracked('del', d('先加后删'), '李四')) + r('留下的'))), true],
  ['large table of realigned cells with deletions', await one(table(Array.from({ length: 40 }, (_, i) => [realigned(tracked('del', d(`删${i}`)) + r(`留${i}`)), realigned(r(`价${i}`))])) + p(r('最后一段'))), true],
  ['paragraph realigned and its start deleted here', await one(manyDeleted() + p(r('要删的字留下的字')) + p(r('最后一段'))), true,
    [['set_track_changes', { on: true }], ['set_paragraph_format', { paragraphIndex: 8, alignment: 'center' }], ['delete_text', { text: '要删的字' }]],
    await one(manyDeleted() + realigned(tracked('del', d('要删的字')) + r('留下的字')) + p(r('最后一段')))],
  ['deletion of the same person\'s insertion', await one(sentence(tracked('ins', r('加') + tracked('del', d('先加后删')) + r('留')))), true],
  ['floating picture before a deletion', await beside(PICTURE + tracked('del', d('删掉的'))), true],
  ['floating picture after a deletion', await beside(tracked('del', d('删掉的')) + PICTURE), false],
  ['floating picture between deletions', await beside(tracked('del', d('删一')) + PICTURE + tracked('del', d('删二'))), true],
  ['floating picture before an insertion', await beside(PICTURE + tracked('ins', r('加上的'))), true],
  ...await Promise.all([['added whole', x => tracked('ins', x), n => p(tracked('ins', n + r('注文')), INS_END())], ['with an end added and deleted', x => x, n => p(n + tracked('ins', r('加的字')), BOTH()) + p(r('第二段'))]].map(async ([said, cited, note]) => {
    const sign = (inner = '') => `<w:r><w:rPr><w:rFonts w:ascii="Symbol" w:hAnsi="Symbol" w:eastAsia="Symbol" w:cs="Symbol"/></w:rPr>${inner}<w:sym w:font="Symbol" w:char="F0A7"/></w:r>`
    return [`footnote with a sign of its own, ${said}`, await one(p(r('前文') + cited(sign('<w:footnoteReference w:customMarkFollows="1" w:id="1"/>')) + r('后文')), { footnotes: { 1: note(sign()) } }), true]
  })),
  ...await Promise.all(['(1)', '注a'].map(async sign => [`footnote added whole with the sign ${sign} of its own`, await one(p(r('前文') + tracked('ins', `<w:r><w:footnoteReference w:customMarkFollows="1" w:id="1"/><w:t>${sign}</w:t></w:r>`) + r('后文')),
    { footnotes: { 1: p(tracked('ins', r(sign) + r(' 注文')), INS_END()) } }), true])),
  ...await hollow(),
  ['footnote number before a deletion', await one(p(r('前文') + cite(1) + r('后文')), { footnotes: { 1: p(FOOT + tracked('del', d('删掉的')) + r('留下的')) } }), true],
  // The paragraph ends that are changes themselves stay so when a picture is taken out of a change next to them.
  ['paragraphs split and joined, floating picture before a deletion', await one(p(r('前半'), INS_END()) + p(r('后半')) + p(r('甲段') + PICTURE + tracked('del', d('甲段的尾巴')), DEL_END()) + p(r('乙段')) + p(r('最后一段'))), true],
  ['frame in a table cell, changes after it', await one(table([[p(r('甲方'), FRAME), p(r('乙方'), FRAME)]]) + changed()), true],
  ['frame opening the file, a table of frames, changes after it', await docx(p(r('信头'), FRAME) + table([[p(r('甲方'), FRAME), p(r('乙方'), FRAME)]]) + changed() + sect()), true],
  ['dropped capital, changes after it', await one(p(r('首'), '<w:keepNext/>' + DROPPED) + p(r('字下沉')) + changed()), true],
  ['frame with changes in it and right after it', await one(p(r('边注') + tracked('ins', r('框里加的')) + tracked('del', d('框里删的')), FRAME) + changed()), true],
  ...await Promise.all([0, 1, 2, 3].map(async before => [`added and deleted whole and formatted, ${before} changes before`, await formatted(before), true])),
  ...await Promise.all([['ins', 'added'], ['del', 'deleted']].flatMap(([kind, said]) => [['footnote', FOOT], ['endnote', END]].map(async ([note, number]) => [`${note}s ${said} whole`, await notes(kind, note, number), true]))),
  ...await resolved('accept', r('加上的')), ...await resolved('reject', ''),
  ['paragraphs added or deleted whole before a table', await beforeTable(INSERTED('加的一段'), DELETED('删的一段'), INSERTED('加一') + INSERTED('加二'), DELETED('删一') + DELETED('删二')), true],
  ['paragraph deleted whole before a table, opening the file', await docx(DELETED('删的一段') + GRID() + sect()), true],
  ['paragraph deleted whole before a table, no other change in the file', await beforeTable(DELETED('删的一段')), true],
  ['empty paragraphs added or deleted before a table', await beforeTable(p('', INS_END()), p('', DEL_END())), true],
  ['paragraph ends deleted before a table, words left', await beforeTable(p(r('留下的') + tracked('del', d('删掉的')), DEL_END()), p(tracked('del', d('删掉的')) + r('留下的'), DEL_END())), true],
  ['paragraphs formatted and deleted whole before a table', await beforeTable(whole('del', '删的一段'), whole('ins', '加的一段')), true],
  ['paragraph deleted whole before a table in a cell', await one(table([[DELETED('格里删的') + GRID() + p(r('格尾')), p(r('乙'))]]) + p(r('最后一段'))), true],
  ['paragraph moved away from before a table', await one(movedWhole('moveFrom', 9001) + GRID() + p(r('隔开')) + movedWhole('moveTo', 9002) + p(r('最后一段'))), true],
  ['paragraphs deleted whole before a table, content controls', await one(DELETED('删的一段') + controlled(GRID()) + controlled(DELETED('控件里删的')) + GRID() + p(r('最后一段'))), true],
  ...await settled('accept', ''), ...await settled('reject', r('删掉的一段')),
  ['insertion deleted again, ending a paragraph', await one(p(r('前文') + again('先加后删')) + p(r('前文') + again('自己删的', '张三')) + p(r('最后一段'))), true],
  ['part of an insertion deleted again, ending a paragraph', await one(p(r('前文') + tracked('ins', r('留着的') + tracked('del', d('删掉的'), '李四'))) + p(tracked('ins', tracked('del', d('先删的'), '李四') + r('中间留的') + tracked('del', d('后删的'), '王五'))) + p(r('最后一段'))), true],
  ['insertion deleted again, ending the file', await docx(p(r('正文第一段')) + p(r('前文') + again('先加后删')) + sect()), true],
  ['paragraphs added and deleted again whole', await one(WHOLE('一人加一人删') + p(r('隔开')) + WHOLE('自己加自己删', '张三') + p(r('隔开')) + WHOLE('连着一') + WHOLE('连着二') + p(r('最后一段'))), true],
  ['insertion deleted again, the paragraph end only added or only deleted', await one(p(r('前文') + again('先加后删'), INS_END()) + p(r('隔开')) + p(r('前文') + again('又加又删'), DEL_END()) + p(r('最后一段'))), true],
  ['empty paragraph added and deleted again', await one(p(r('前一段')) + p('', BOTH()) + p(r('最后一段'))), true],
  ['insertion deleted again in a table cell', await one(table([[p(r('甲方') + again('格尾')), p(r('乙方') + again('段尾')) + p(r('格里又一段'))], [WHOLE('整段') + p(r('丙')), p(r('丁'))]]) + p(r('最后一段'))), true],
  ['insertion deleted again in a header, a footer and notes', await docx(p(r('正文') + cite(1) + r('后文') + cite(1, 'endnote') + r('完')) + sect({ refs: [['header', 'default', 'header1'], ['footer', 'default', 'footer1']] }),
    { headers: { header1: p(r('页眉') + again('页眉里的')), footer1: p(r('页脚') + again('页脚里的')) }, footnotes: { 1: p(FOOT + r('注') + again('脚注里的')) }, endnotes: { 1: p(END + r('注') + again('尾注里的')) } }), true],
  ['insertion deleted again beside tracked formatting', await one(realigned(r('前文') + again('先加后删')) + p(r('隔开')) + realigned(again('整段')).replace('<w:pPrChange', () => BOTH() + '<w:pPrChange') + p(r('最后一段'))), true],
  // The engine renames such a paragraph's end bookmark on an AI read, and slides it into the next paragraph: past the
  // change that one opens with.
  ['paragraph added and deleted again, the next one opening with an insertion made with it', await one(WHOLE('自己加自己删', '张三') + p(tracked('ins', r('同时加的')) + r('原来就有')) + p(r('最后一段'))), true],
  ['paragraphs added and deleted again in a row, and before paragraphs opening with a change', await one(WHOLE('连着一', '张三') + WHOLE('连着二') + WHOLE('连着三') + p(r('隔开'))
    + WHOLE('又一段', '张三') + p(tracked('ins', r('别人加的'), '李四') + r('原来就有')) + p(r('隔开')) + WHOLE('再一段', '张三') + p(tracked('del', d('删掉的')) + r('原来就有')) + p(r('最后一段'))), true],
  ['paragraphs added and deleted again before a table', await beforeTable(WHOLE('先加后删'), p(r('前文') + again('段尾')), p('', BOTH())), true],
  ['insertion with a note number, a tab and a break deleted again', await one(p(r('前文') + tracked('ins', tracked('del', d('注号') + cite(1), '李四'))) + p(r('前文') + tracked('ins', tracked('del', '<w:r><w:delText>制表</w:delText><w:tab/></w:r>', '李四'))) + p(r('前文') + tracked('ins', tracked('del', '<w:r><w:delText>换行</w:delText><w:br/></w:r>', '李四'))) + p(r('最后一段')), { footnotes: { 1: p(tracked('ins', tracked('del', FOOT + d('注一'), '李四'))) } }), true],
  ['added and moved away, one author', await moved(tracked('moveFrom', tracked('ins', r('加了又挪')))), true],
  ['added and moved away, the whole paragraph', await moved(tracked('moveFrom', tracked('ins', r('加了又挪'))), ''), true],
  ['added and moved away by someone else', await moved(tracked('moveFrom', tracked('ins', r('加了又挪')), '李四')), true],
  ['moved here and deleted, the deletion outside', await moved(tracked('del', tracked('moveTo', d('移来又删')), '李四')), true],
  ['moved here and moved away again', await moved(tracked('moveFrom', tracked('moveTo', r('移来又挪')), '李四')), true],
  ['added and moved away, a > in the name', await moved(tracked('moveFrom', tracked('ins', r('加了又挪'), '张>三'), '李四')), true],
  ['added at the end of one paragraph, and moved away at the start of the next', await one(p(r('前文') + tracked('ins', r('段尾加的'))) + p(tracked('moveFrom', tracked('ins', r('加了又挪'))) + r('后文')) + p(tracked('moveTo', r('加了又挪'))) + p(r('最后一段'))), true],
  ['added and moved away in a cell and a footnote', await one(p(r('前文') + cite(1)) + table([[p(tracked('moveFrom', tracked('ins', r('格里加了又挪')), '李四') + r('留下')), p(r('乙'))]]) + sentence(tracked('moveTo', r('格里加了又挪'), '李四')) + p(r('最后一段')), { footnotes: { 1: p(FOOT + r('注') + tracked('moveFrom', tracked('ins', r('注里加了又挪')), '李四')) } }), true],
  // With the move marked between the two insertions: the end of the first paragraph must not count as added.
  ['added at the end of one paragraph, and moved away at the start of the next, marked', await one(p(r('前文') + tracked('ins', r('段尾加的'))) + p(marked('moveFrom', tracked('moveFrom', tracked('ins', r('加了又挪')))) + r('后文')) + p(marked('moveTo', tracked('moveTo', r('加了又挪')))) + p(r('最后一段'))), true],
  ['added and moved away, marked', await one(p(r('前文') + marked('moveFrom', tracked('moveFrom', tracked('ins', r('加了又挪')), '李四')) + r('后文')) + p(r('到') + marked('moveTo', tracked('moveTo', r('加了又挪'), '李四')) + r('尾')) + p(r('最后一段'))), true],
  ['moved away and deleted there', await one(p(r('前文') + came('挪走的话') + r('后文')) + p(r('到') + wentAndGone('挪走的话') + r('尾')) + p(r('最后一段'))), true],
  ['moved away and deleted there by someone else', await one(p(r('前文') + came('挪走的话') + r('后文')) + p(r('到') + wentAndGone('挪走的话', 'move7', '李四') + r('尾')) + p(r('最后一段'))), true],
  ['two moved away and deleted there', await one(p(r('前文') + came('第一句', 'move1') + r('中间') + came('第二句', 'move2') + r('后文')) + p(r('到') + wentAndGone('第一句', 'move1') + r('间') + wentAndGone('第二句', 'move2') + r('尾')) + p(r('最后一段'))), true],
  ['moved away and partly deleted there', await one(p(r('前文') + came('挪走的一整句') + r('后文')) + p(r('到') + marked('moveTo', tracked('moveTo', r('挪走的')) + tracked('moveTo', tracked('del', d('一整句')))) + r('尾')) + p(r('最后一段'))), true],
  ['moved away and deleted there, words taken out since', await one(p(r('前文') + came('挪走的一整句话') + r('后文')) + p(r('到') + wentAndGone('挪走的一整句话', 'move7', '李四') + r('尾')) + p(r('最后一段'))), true,
    [UNTRACKED, ['find_navigate', { keyword: '一整', occurrence: 2 }], ['delete_selection', {}]], await one(p(r('前文') + came('挪走的一整句话') + r('后文')) + p(r('到') + marked('moveTo', tracked('moveTo', tracked('del', d('挪走的句话'), '李四'))) + r('尾')) + p(r('最后一段')))],
  ['moved away and deleted there, typed in between and words taken out since', await one(p(r('前文') + came('挪走的一整句话') + r('后文')) + p(r('到') + wentAndGone('挪走的一整句话', 'move7', '李四') + r('尾')) + p(r('最后一段'))), true,
    [UNTRACKED, ['find_navigate', { keyword: '一整', occurrence: 2 }], ['collapse_selection', { to: 'end' }], ['insert_at_cursor', { text: '新' }],
      ['find_navigate', { keyword: '走的', occurrence: 2 }], ['delete_selection', {}]], await one(p(r('前文') + came('挪走的一整句话') + r('后文')) + p(r('到') + marked('moveTo', tracked('moveTo', tracked('del', d('挪一整'), '李四')) + r('新') + tracked('moveTo', tracked('del', d('句话'), '李四'))) + r('尾')) + p(r('最后一段')))],
  ['row of a table moved down', await one(rowsMoved() + p(r('最后一段'))), true],
  ['added and moved away, three paragraphs in one range', await one(acrossParagraphs('moveFrom', words => tracked('ins', r(words))).map(([inner, end], i) => p((i ? '' : r('前')) + inner + (i < 2 ? '' : r('留')), end)).join('')
    + p(r('隔')) + acrossParagraphs('moveTo').map(([inner, end], i) => p(inner + (i < 2 ? '' : r('处')), end)).join('') + p(r('最后一段'))), true],
  ['added and moved away, other words deleted where it went', await one(p(tracked('del', d('删一')) + wentAndGone('。')) + p(marked('moveFrom', tracked('moveFrom', tracked('ins', r('加了又挪'))))) + p(r('最后一段'))), true],
  ...await settledMove('accept', () => ''), ...await settledMove('reject', () => tracked('ins', r('加了又挪'))),
  ...await settledAgain('accept', () => ''), ...await settledAgain('reject', () => tracked('ins', r('先加后删'))),
  ['rows deleted whole, words in pieces and formatted', await withRows(markedRow(DEL, PIECES('删甲', '粗甲'), DELETED('删乙方')), markedRow(DEL, DELETED('删丙方'), DELETED('删丁方')), markedRow(DEL, PIECES('删戊', '粗戊'), DELETED('删己方'))), true],
  ['row deleted whole, cells of two paragraphs and a tab', await withRows(markedRow(DEL, whole('del', '一段') + whole('del', '二段'), p(tracked('del', '<w:r><w:delText>前</w:delText><w:tab/><w:delText>后</w:delText></w:r>')))), true],
  ['rows marked as added or deleted, words in them not', await withRows(markedRow(DEL, p(r('没标删的')), DELETED('删乙方')), markedRow(INS, p(r('没标加的')), p(r('没标加的二')))), true],
  ['row added, words in it deleted again', await withRows(markedRow(INS, p(again('先加后删')), INSERTED('加的'))), true],
  ['row added and deleted again whole', await withRows(markedRow([['ins'], ['del', '李四']], WHOLE('先加后删'), WHOLE('又一格'))), true],
  ['row deleted whole with a table in it', await withRows(markedRow(DEL, DELETED('外层') + gridOf(markedRow(DEL, PIECES('内甲', '粗内'), DELETED('内乙'))) + p(''), DELETED('删乙方'))), true],
  ['empty rows added or deleted', await withRows(markedRow(INS, p(''), p('')), markedRow(DEL, p('', DEL_END()), p('', DEL_END()))), true],
  ['row deleted by one person, words in it by another', await withRows(markedRow(DEL, p(tracked('del', d('他人删的'), '李四')), DELETED('删乙方'))), true],
  ['rows added or deleted with nothing beside it', await withRows(markedRow(INS, INSERTED('加甲方'), INSERTED('加乙方')), markedRow(DEL, DELETED('删甲方'), DELETED('删乙方'))), true],
  await settledRow('another change accepted', [['resolve', { text: '别处加的', action: 'accept' }]], [markedRow(DEL, PIECES('删甲', '粗甲'), DELETED('删乙')), r('别处加的')]),
  await settledRow('one cell rejected', [['resolve', { text: '删乙', action: 'reject' }]], [markedRow([], PIECES('删甲', '粗甲'), p(r('删乙'))), tracked('ins', r('别处加的'))], undefined, true, { unplaced: 1 }),
  await settledRow('all accepted', [['resolve_all_revisions', { action: 'accept' }]], ['', r('别处加的')], [DELETED('删甲'), DELETED('删乙')], true),
  ['paragraph ends added or deleted, last in a cell', await one(table([[INSERTED('加的一格'), DELETED('删的一格')], [p('', INS_END()), p(r('留下的') + tracked('del', d('删掉的')), DEL_END())]]) + p(r('最后一段'))), true],
  ['paragraph deleted whole, the last one of the file', await one(p(r('前文')) + DELETED('删的末段')), true],
  ['paragraphs before a table, in cells and rows, in a header, a footer and notes', await everywhere((said, number) => p(number + r(said)) + DELETED(said + '删的一段')
    + gridOf(markedRow(DEL, PIECES('删甲', '粗甲'), DELETED('删乙')), markedRow(INS, INSERTED('加甲'), INSERTED('加乙'))) + INSERTED(said + '加的一段') + GRID() + p(r(said + '最后一段'))), true, [], undefined, { floats: true }],
  ['paragraphs changed before a table in a content control that says nothing of itself', await one(['<w:sdtPr/>', '<w:sdtPr><w:alias w:val="表"/></w:sdtPr>'].map(own => INSERTED('加上的一段') + `<w:sdt>${own}<w:sdtContent>${GRID()}</w:sdtContent></w:sdt>` + DELETED('删掉的一段') + `<w:sdt>${own}<w:sdtContent>${GRID()}</w:sdtContent></w:sdt>`).join(p(r('隔开'))) + p(r('最后一段'))), true],
  ...await twoStretches(),
  ['paragraph deleted before a table, another one put between them', await beforeTable(DELETED('删掉的一段')), true,
    [['new paragraph after', { text: '删掉的一段', words: '新的一段' }]], await beforeTable(DELETED('删掉的一段') + p(r('新的一段')))],
  ['last paragraph deleted or added whole in a header, a footer and notes', await everywhere((said, number) => p(number + r(said)) + (said.startsWith('页') ? DELETED : INSERTED)(said + '的末段')), true],
  ['former formatting of a deleted paragraph end, the deletion in it', await one(p(tracked('del', d('删的一段')), FORMER()) + p(r('最后一段'))), true],
  ['empty deleted paragraph that ends a section before a table', await one(p('', DEL_END() + sect()) + GRID() + p(r('最后一段'))), true],
  ['empty deleted paragraphs that end sections one after the other', await one(p('', DEL_END() + sect()) + p('', DEL_END() + CONTINUOUS()) + p(r('隔开')) + p('', DEL_END() + CONTINUOUS()) + p('', DEL_END() + CONTINUOUS()) + p(r('最后一段'))), true],
  ['sections with nothing but deleted text', await one([sect(), CONTINUOUS()].map(own => p(tracked('del', d('删的一节')), DEL_END() + own) + p(tracked('del', d('又删的一节')), DEL_END() + own)
    + p(r('隔开')) + p(tracked('del', d('删的末段')), DEL_END() + own)).join('') + p(r('最后一段'))), true],
  ['empty deleted paragraph between a table and the one that ends the section', await one(GRID() + p('', DEL_END()) + p('', DEL_END() + sect()) + DELETED('删的一段') + p(r('最后一段'))), true],
  ['empty paragraphs added or deleted that end sections, words after them', await one(['ins', 'del'].map(kind => [sect(), CONTINUOUS()].map(own =>
    p('', (kind === 'ins' ? INS_END() : DEL_END()) + own) + p(r('隔开')) + p('', (kind === 'ins' ? INS_END() : DEL_END()) + own) + (kind === 'ins' ? INSERTED : DELETED)('整段') + p(r('又隔开'))).join('')).join('') + p(r('最后一段'))), true],
  ['paragraphs added on both sides of an empty one', await one([p(''), p('<w:bookmarkStart w:id="77" w:name="B"/><w:bookmarkEnd w:id="77"/>')].map(empty =>
    INSERTED('前一段') + empty + INSERTED('后一段') + p(r('隔开')) + INSERTED('前一段') + empty + p('', INS_END()) + p(r('又隔开')) + p('', INS_END()) + empty + INSERTED('后一段') + p(r('再隔开'))).join('') + p(r('最后一段'))), true],
  ...await closeTimes(),
  ['empty cells added or deleted', await one(emptyCells('Ins', 'Del') + p(r('最后一段'))), true],
  ['blanks to sign on, Word 2007 layout', await signature(12), true],
  ['blanks to sign on, Word 2010 layout', await signature(14), true],
  ['blanks to sign on, current layout', await signature(15), false],
]

/**
 * A move of words of which only some were added. The file holds one mark for the words moved away; the engine, and every
 * save, holds one for each stretch. So where such a move is settled before the first save, more marks are told of than are
 * gone from the file it was opened from: "gone" and "told" are how many, held to by docx-settled-changes.mjs.
 */
export const partlyMoved = async () => [
  ['partly added, moved away whole', await moved(tracked('moveFrom', r('原有的') + tracked('ins', r('加的')) + r('也是原有的'), '李四')), true, [], undefined, { gone: 3, told: 5 }],
  ['added and moved away inside a content control', await moved(tracked('moveFrom', r('原有的') + controlled(tracked('ins', r('控件里加的'))), '李四')), true, [], undefined, { gone: 3, told: 4 }],
]

/** Files with one paragraph changed as a whole, to be accepted or rejected alone: its words, and how many marks go with it. */
export const changedWhole = async () => {
  const made = [], front = `<w:tbl><w:tblPr><w:tblW w:w="9000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4500"/><w:gridCol w:w="4500"/></w:tblGrid><w:tr>${cell(p(r('格一')))}${cell(p(r('格二')))}</w:tr></w:tbl>`
  for (const kind of ['ins', 'del']) {
    const words = kind === 'ins' ? r : d, whole = t => p(tracked(kind, words(t)), `<w:rPr><w:${kind} ${by()}/></w:rPr>`), said = kind === 'ins' ? 'added' : 'deleted'
    // Another one elsewhere, by the same person at the same time, stays.
    const file = (...parts) => docx(p(r('开头的一段')) + parts.join('') + p(r('中间')) + whole('别处的整段') + p(r('末尾的一段')) + sect())
    made.push([`a paragraph ${said} in the text`, await file(whole('这一整段')), '这一整段', 2])
    made.push([`a paragraph ${said} before a table`, await file(whole('这一整段'), front), '这一整段', 2])
    made.push([`two paragraphs ${said} in the text`, await file(whole('这一整段'), whole('下一整段')), '这一整段', 4])
    made.push([`two paragraphs ${said} before a table`, await file(whole('这一整段'), whole('下一整段'), front), '这一整段', 4])
    made.push([`two paragraphs ${said} on both sides of an empty one`, await file(whole('这一整段'), p(''), whole('下一整段')), '这一整段', 2])
    for (const [where, own] of [['a section', sect()], ['a continuous section', CONTINUOUS()]]) made.push([`a paragraph ${said} that ends ${where}`, await file(whole('这一整段').replace('</w:pPr>', () => own + '</w:pPr>')), '这一整段', 2])
    // One paragraph fewer before it, and one more where the engine ends the section in a paragraph of its own.
    for (const [where, own] of [['a section', sect()], ['a continuous section', CONTINUOUS()]]) for (const [after, end] of [['deleted', DEL_END()], ['added', INS_END()]])
      made.push([`a paragraph ${said} with an empty one ${after} further on that ends ${where}`, await file(whole('这一整段'), p(''), p('', end + own)), '这一整段', 2])
    // Nothing but the mark at its end: it is found by its place among the changes, not by its words.
    made.push([`an empty paragraph ${said}`, await file(whole('这一整段').replace(/(<\/w:pPr>)[^]*(?=<\/w:p>)/, '$1')), '\n', 1])
    made.push([`words ${said} with a line break`, await file(p(r('前') + tracked(kind, words('这一整段') + '<w:r><w:br/></w:r>' + words('后半')) + r('后'))), '这一整段', 1])
  }
  return made
}

const decode = t => t.replace(/&(lt|gt|quot|apos|amp);/g, (_, n) => ({ lt: '<', gt: '>', quot: '"', apos: "'", amp: '&' })[n])
const attr = (tag, name) => tag.match(new RegExp(`\\s${name}="([^"]*)"`))?.[1]

/** Paragraph properties that hold rPr twice: Word takes that for a damaged file, and the text alone does not show it. */
export async function doubled(bytes) {
  const xml = await (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')
  const own = xml.replace(/<w:pPrChange [^>]*(?:\/>|>(?:<w:pPr>[^]*?<\/w:pPr>|<w:pPr\/>)?<\/w:pPrChange>)|<w:rPrChange [^]*?<\/w:rPrChange>/g, '')
  return (own.match(/<w:pPr>[^]*?<\/w:pPr>/g) || []).filter(part => part.split(/<w:rPr\/?>/).length > 2)
}

/** The bookmarks of ours left in a file. */
export async function ours(bytes) {
  const zip = await JSZip.loadAsync(bytes)
  return (await Promise.all(zip.file(/^word\/[^/]*\.xml$/).map(part => part.async('string')))).flatMap(xml => xml.match(/_awd(?:sec|frame|end|row)_[^"]*/g) || [])
}

/** The moves a file marks, each by the words at its two ends: the engine may give them other names. */
export async function movesIn(bytes) {
  const xml = await (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')
  const ends = {}, ranges = new Map(), inside = []
  for (const [tag, close, kind, side, edge, words] of xml.matchAll(/<(\/?)w:(moveFrom|moveTo)(?:\s(?:[^>]*[^/>])?)?>|<w:move(From|To)Range(Start|End)\s[^>]*>|<w:(?:t|delText)(?:\s[^>]*)?>([^<]+)</g)) {
    const named = name => tag.match(new RegExp(` w:${name}="([^"]*)"`))?.[1]
    if (kind) { if (close) inside.pop(); else inside.push(kind.slice(4)) }
    else if (edge === 'Start') { const range = (ends[named('name')] ||= {}); range[side] = ''; ranges.set(side + named('id'), [range, side]) }
    else if (edge) ranges.delete(side + named('id'))
    else for (const [range, at] of ranges.values()) if (inside.includes(at)) range[at] += words
  }
  for (const [range, at] of ranges.values()) range[at] += ' (no end)'
  return Object.values(ends).map(({ From = '(nowhere)', To = '(nowhere)' }) => From + ' > ' + To).sort()
}

/** The file as text, for exact comparison; what is written differently but means the same reads the same. */
export async function story(bytes) {
  const zip = await JSZip.loadAsync(bytes), read = async name => (await zip.file(name)?.async('string')) || ''
  const rels = Object.fromEntries([...(await read('word/_rels/document.xml.rels')).matchAll(/<Relationship\s[^>]*>/g)].map(([rel]) => [attr(rel, 'Id'), 'word/' + attr(rel, 'Target')]))
  const notes = {}
  const text = xml => {
    xml = xml.replace(/<w:(ins|del)( [^>]*)><w:r>(?:<w:rPr\/>|<w:rPr><\/w:rPr>)?<\/w:r><\/w:\1>/g, '<w:nothing w:kind="$1"$2/>')
    // A text box holds paragraphs inside one: the section ends with the outer one.
    const ends = []
    let out = '', kind = ''
    const say = (words, next = within.at(-1) || '') => { if (kind !== next) out += (kind && '}') + (next && next + '{'); kind = next; out += words }
    const within = [], who = tag => attr(tag, 'w:author').replaceAll('&gt;', '>') + ' ' + attr(tag, 'w:date')
    let rowOf = ''
    let mark = ''
    const read = xml.replace(/<w:pPrChange [^>]*(?:\/>|>(?:<w:pPr>[^]*?<\/w:pPr>|<w:pPr\/>)?<\/w:pPrChange>)/g, '').replace(/<mc:Fallback>[^]*?<\/mc:Fallback>|<w:pPr>[^]*?<\/w:pPr>|<w:rPr>[^]*?<\/w:rPr>|<w:sectPr[ >][^]*?<\/w:sectPr>/g, part => part.startsWith('<w:pPr') ? (part.match(/<w:framePr [^>]*>/)?.[0].replace('w:framePr', 'w:framed') || '') + (part.match(/<w:(?:ins|del|moveFrom|moveTo) [^>]*>/g) || []).join('').replace(/w:(?:ins|moveTo) /g, 'w:markOf w:kind="ins" ').replace(/w:(?:del|moveFrom) /g, 'w:markOf w:kind="del" ') + (part.includes('<w:sectPr') ? '<w:lastOfSection/>' : '') : '')
    for (const found of read.matchAll(/<(\/?[\w:]+)[^>]*>([^<]*)/g)) {
      const [tag, name, words] = found
      if (name === 'w:trPr') { rowOf = '-'; continue }
      if (name === '/w:trPr') { rowOf = ''; continue }
      if (rowOf) { if (/^w:(?:ins|del)$/.test(name)) say(`(row ${name.slice(2)} ${who(tag)})`, ''); continue }
      const change = name.match(/^(\/?)w:(ins|del|moveFrom|moveTo)$/)
      if (change?.[1]) within.pop()
      else if (change) {
        const around = within.at(-1) || '', gone = /^(?:del|moveFrom)$/.test(change[2])
        // Added and then deleted reads the same whichever of the two stands inside the other.
        if (!tag.includes('/>')) within.push(!gone && around.startsWith('del ') ? 'ins ' + who(tag) + around : around + (gone ? 'del ' : 'ins ') + who(tag))
      }
      else if (name === 'w:t' || name === 'w:delText') { if (words) say(decode(words), name === 'w:delText' ? within.at(-1) || kind : undefined) }
      else if (name === 'pic:pic') say('[picture]')
      else if (/^w:(?:foot|end)noteRef$/.test(name)) say('#')
      else if (name === 'w:tab') say('\t')
      else if (name === 'w:br') say('\v')
      else if (/^w:(foot|end)noteReference$/.test(name)) say('[' + notes[name[2] + attr(tag, 'w:id')] + ']')
      else if (name === 'w:framed') say(`(frame ${tag.match(/w:[a-zA-Z]+="[^"]*"/g).sort().join(' ')})`, '')
      else if (name === 'w:nothing') say(`(${attr(tag, 'w:kind')} around nothing ${who(tag)})`, '')
      else if (name === 'w:tblpPr') say(`(table at ${attr(tag, 'w:tblpX')} ${attr(tag, 'w:tblpY')})`, '')
      else if (name === 'w:p') { if (!tag.endsWith('/>')) ends.push('') }
      else if (name === 'w:lastOfSection') ends[ends.length - 1] = '§'
      else if (name === 'w:markOf') mark += `(${attr(tag, 'w:kind')} ${who(tag)})`
      else if (name === '/w:p') {
        say('¶' + mark + (ends.pop() || ''), '')
        mark = ''
      }
    }
    return out
  }
  for (const kind of ['footnote', 'endnote']) {
    for (const [, id, xml] of (await read(`word/${kind}s.xml`)).matchAll(new RegExp(`<w:${kind} [^>]*w:id="(-?\\d+)"[^>]*>([^]*?)</w:${kind}>`, 'g'))) notes[kind[0] + id] = text(xml).trim()
  }
  const xml = await read('word/document.xml'), evenAndOdd = /<w:evenAndOddHeaders\/>/.test(await read('word/settings.xml')), shown = {}, sections = []
  const saidIn = async name => { const part = await read(name); return text(part).replace(/¶+$/, '') + (part.includes('w:val="double"') ? '(line)' : '') }
  // The first section has nothing to run on from.
  // Word itself puts an empty paragraph after a table that ends a header, so empty ones at the end do not count.
  for (const [, properties] of xml.matchAll(/<w:sectPr[ >]([^]*?)<\/w:sectPr>/g)) {
    for (const [ref, kind] of properties.matchAll(/<w:(header|footer)Reference\s[^>]*>/g)) shown[`${kind} ${attr(ref, 'w:type')}`] = await saidIn(rels[attr(ref, 'r:id')])
    const inUse = key => key.endsWith('default') || (key.endsWith('even') ? evenAndOdd : /<w:titlePg\/>/.test(properties))
    const [paper, numbers] = ['pgSz', 'pgNumType'].map(name => properties.match(new RegExp(`<w:${name} [^>]*>`))?.[0] || '')
    const own = { paper: `${attr(paper, 'w:w')} ${attr(paper, 'w:h')}`, first: /<w:titlePg\/>/.test(properties), numbers: [attr(numbers, 'w:start'), attr(numbers, 'w:fmt') || 'decimal', attr(numbers, 'w:chapStyle')].join(' ') }
    const tag = name => properties.match(new RegExp(`<w:${name} [^>]*>`))?.[0] || '', borders = properties.match(/<w:pgBorders[ >][^]*?<\/w:pgBorders>/)?.[0] || ''
    const setup = [
      ...['top', 'left', 'bottom', 'right'].map(side => attr(borders.match(new RegExp(`<w:${side} [^>]*>`))?.[0] || '', 'w:val') || '-'), +attr(tag('cols'), 'w:num') || 1, attr(tag('vAlign'), 'w:val') || 'top',
      attr(tag('textDirection'), 'w:val') || 'lrTb', attr(tag('docGrid'), 'w:type') || 'default'].join(' ')
    // To a twentieth of a point or two, as the engine rounds; what the file does not say it need not say.
    // How far a header or footer is from the edge the engine only writes where there is one.
    const sides = ['top', 'right', 'bottom', 'left', 'gutter', ...['header', 'footer'].filter(part => Object.keys(shown).some(key => shown[key] && key.startsWith(part)))]
    const edges = Object.fromEntries(sides.map(side => [side, Math.round(+attr(tag('pgMar'), 'w:' + side) / 20)]))
    sections.push({ ...own, setup, ...tag('pgMar') && { edges }, starts: sections.length || !/"continuous"/.test(properties) ? properties.match(/<w:type w:val="(\w+)"/)?.[1] || 'nextPage' : 'nextPage', ...Object.fromEntries(Object.entries(shown).filter(([key, words]) => words && inUse(key)).sort()) })
  }
  // Known: before a section that runs on, the engine writes the break in an empty paragraph of its own, once.
  const body = text(xml.replace(/<\/w:p>(?=<w:p><w:pPr><w:sectPr>(?:(?!<\/w:sectPr>)[^])*<\/w:sectPr><\/w:pPr><\/w:p>)/g, ''))
  return { body, sections, mirrored: /<w:mirrorMargins\/>/.test(await read('word/settings.xml')), mode: (await read('word/settings.xml')).match(/"compatibilityMode"[^>]*w:val="(\d+)"/)?.[1] }
}

/** The pieces the files above are built from. */
export const parts = { r, d, p, tracked, table, one, cite, sect, docx, DEL_END, PICTURE, FOOT, END }
