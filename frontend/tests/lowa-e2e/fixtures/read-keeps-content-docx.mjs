// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Small made-up .docx files with floating pictures and notes in, beside and between tracked deletions (dev-board#3162),
// where reading the final text used to drop the picture or the changes inside a deleted note. [name, file].
import { cases, parts } from './untouched-text-docx.mjs'

const { r, d, p, tracked, table, one, cite, sect, docx, DEL_END, PICTURE, FOOT, END } = parts
const del = (inner, author) => tracked('del', inner, author), ins = (inner, author) => tracked('ins', inner, author)
const kept = inner => p(r('保留的开头') + inner + r('保留的结尾'))
const last = p(r('最后一段'))
const notes = (kind, ref, whole) => one(p(r('前文') + cite(1, kind) + r('中间') + del(cite(2, kind)) + r('后面') + cite(3, kind) + r('完')) + last,
  { [kind + 's']: { 1: p(ref + r('注一')), 2: whole(ref), 3: p(ref + r('注三') + ins(r('注三新加的'))) } })
/** Notes with the same words: [kind, deleted, inner] each, cited one after the other. */
const same = (...list) => {
  const parts = { footnotes: {}, endnotes: {} }
  const cited = list.map(([kind, gone, inner], i) => { parts[kind + 's'][i + 1] = inner(kind === 'footnote' ? FOOT : END); return (gone ? del(cite(i + 1, kind)) : cite(i + 1, kind)) + r('隔' + i) }).join('')
  return one(p(r('前文') + cited) + last, parts)
}
const plain = ref => p(ref + r('同上，见附件一。')), marked = ref => p(ref + r('同上，') + del(d('见附件一。')))
const INLINE = PICTURE.replace(/<wp:anchor[^>]*>/, '<wp:inline distT="0" distB="0" distL="0" distR="0">').replace('</wp:anchor>', '</wp:inline>')
  .replace(/<wp:simplePos[^>]*>|<wp:position([HV]).*?<\/wp:position\1>|<wp:wrapSquare[^>]*>/g, '')
const FROM = '<w:commentRangeStart w:id="5"/>', TO = '<w:commentRangeEnd w:id="5"/><w:r><w:commentReference w:id="5"/></w:r>'
const MARKED = '<w:bookmarkStart w:id="9" w:name="b"/>' + r('书签') + '<w:bookmarkEnd w:id="9"/>'
const FIELD = '<w:r><w:tab/><w:br/></w:r><w:fldSimple w:instr=" PAGE "><w:r><w:t>1</w:t></w:r></w:fldSimple>'
const SHARED = ['deleted text around a floating picture', 'deleted text left outside its deletion', 'floating picture after a deletion', 'floating picture between deletions',
  'footnotes deleted whole', 'endnotes deleted whole', 'insertion with a note number, a tab and a break deleted again', 'floating picture before a deletion']

export async function readCases() {
  const shared = (await cases()).filter(([name]) => SHARED.includes(name)).map(([name, file]) => [name, file])
  if (shared.length !== SHARED.length) throw new Error('a shared file was renamed')
  return [...shared,
    ['two pictures in one deletion', await one(kept(del(d('删一') + PICTURE + d('删二') + PICTURE + d('删三'))) + last)],
    ['two pictures side by side in a deletion', await one(kept(del(d('删一') + PICTURE + PICTURE + d('删二'))) + last)],
    ['pictures between three deletions', await one(kept(del(d('删一')) + PICTURE + del(d('删二')) + PICTURE + del(d('删三'))) + last)],
    ['picture between deletions by two people', await one(kept(del(d('删一')) + PICTURE + del(d('删二'), '李四')) + last)],
    ['pictures in two paragraphs', await one(kept(del(d('甲前') + PICTURE + d('甲后'))) + p(r('隔开')) + kept(del(d('乙前') + PICTURE + d('乙后'))) + last)],
    ['picture deleted alone', await one(kept(del(PICTURE)) + last)],
    ['picture in a table', await one(table([[kept(del(d('格里前') + PICTURE + d('格里后'))), kept(del(d('格里删的')) + PICTURE)]]) + last)],
    ['picture in a table cell deleted whole', await one(table([[p(del(d('整格前') + PICTURE + d('整格后'))), p(r('乙方'))]]) + last)],
    ['picture between an insertion and a deletion', await one(kept(ins(r('新加的')) + PICTURE + del(d('删掉的'))) + kept(del(d('删掉的')) + PICTURE + ins(r('新加的'))) + last)],
    ['inserted picture beside a deletion', await one(kept(del(d('删掉的')) + ins(PICTURE + r('新加的'))) + last)],
    ['insertion with a picture deleted again', await one(kept(ins(del(d('先加') + PICTURE + d('后删'), '李四'))) + last)],
    ['picture in a deletion at the start of a paragraph', await one(p(del(d('段首前') + PICTURE + d('段首后')) + r('留着的')) + last)],
    ['picture in a paragraph deleted whole', await one(p(del(d('整段前') + PICTURE + d('整段后')), DEL_END()) + last)],
    ['picture in the middle of deleted paragraphs', await one(p(r('留着') + del(d('首段尾')), DEL_END()) + p(del(d('中段前') + PICTURE + d('中段后')), DEL_END()) + p(del(d('末段头')) + r('留下')) + last)],
    ['pictures at both ends of deleted paragraphs', await one(p(r('留着') + del(d('首段') + PICTURE + d('尾')), DEL_END()) + p(del(d('末段') + PICTURE + d('头')) + r('留下')) + last)],
    ['picture in deleted paragraphs behind another deletion', await one(p(r('留着') + del(d('首段尾'), '李四') + del(d('接着删')), DEL_END()) + p(del(d('末段') + PICTURE + d('头')) + r('留下')) + last)],
    ['picture in deleted paragraphs behind an empty one', await one(p(r('留着')) + p('', DEL_END()) + p(del(d('整段前') + PICTURE + d('整段后')), DEL_END()) + last)],
    ['picture in a deleted paragraph behind one that ends in a deletion', await one(p(r('留着') + del(d('段尾'))) + p(del(d('整段前') + PICTURE + d('整段后')), DEL_END()) + last)],
    ['picture in a header', await docx(p(r('正文')) + sect({ refs: [['header', 'default', 'header1']] }), { headers: { header1: kept(del(d('页眉前') + PICTURE + d('页眉后'))) } })],
    ['one footnote of three deleted', await notes('footnote', FOOT, ref => p(del(ref + d('注二'))))],
    ['one endnote of three deleted', await notes('endnote', END, ref => p(del(ref + d('注二'))))],
    ['deleted footnote changed by two people', await notes('footnote', FOOT, ref => p(ref + r('留着的') + del(d('张三删的')) + ins(r('张三加的')) + del(d('李四删的'), '李四') + ins(del(d('加了又删'), '李四')) + r('注尾')))],
    ['deleted footnote of two paragraphs', await notes('footnote', FOOT, ref => p(del(ref + d('注二第一段')), DEL_END()) + p(del(d('注二第二段'))))],
    ['deleted footnote without changes in it', await notes('footnote', FOOT, ref => p(ref + r('注二没有标记')))],
    ['footnotes with the same words, the second deleted', await same(['footnote', false, plain], ['footnote', true, marked])],
    ['footnotes with the same words, the first deleted', await same(['footnote', true, marked], ['footnote', false, plain])],
    ['footnotes with the same words, both deleted, one changed', await same(['footnote', true, plain], ['footnote', true, marked], ['footnote', false, plain])],
    ['footnote with the words of a deleted endnote', await same(['footnote', false, plain], ['endnote', true, marked])],
    ['endnote with the words of a deleted footnote', await same(['endnote', false, plain], ['footnote', true, marked], ['endnote', true, marked])],
    ['picture in a deletion behind a comment', await one(p(r('保留的') + FROM + r('批注处') + TO + r('隔开') + del(d('删一') + PICTURE + d('删二')) + r('结尾')) + last, { comment: '批注' })],
    ['picture in a deletion with a comment in it', await one(kept(del(d('删') + FROM + d('批注处') + TO + d('隔开') + PICTURE + d('删二'))) + last, { comment: '批注' })],
    ['picture in a deletion behind a picture in the line', await one(p(r('保留的') + INLINE + r('隔开') + del(d('删一') + PICTURE + d('删二')) + r('结尾')) + last)],
    ['picture in a deletion with a picture in the line', await one(kept(del(d('删一') + INLINE + d('隔开') + PICTURE + d('删二'))) + last)],
    ['picture in a deletion behind a bookmark, a tab, a field and a note', await one(kept(MARKED + FIELD + cite(1) + del(d('删一') + PICTURE + d('删二'))) + last, { footnotes: { 1: p(FOOT + r('注一')) } })],
    ['deleted footnote with a tab, a field and a bookmark in it', await notes('footnote', FOOT, ref => p(ref + MARKED + FIELD + del(d('注二')) + r('注尾')))],
    ['picture and footnote in one deletion', await one(kept(del(d('删一') + PICTURE + d('删二') + cite(1) + d('删三'))) + last, { footnotes: { 1: p(del(FOOT + d('注一'))) } })],
  ]
}
