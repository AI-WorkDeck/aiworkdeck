// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// An indent switched off in characters (leftChars="0" and the like, without the same side in twips) is read by the engine
// and never written: the paragraph falls back to the indent of its style. Hidden bookmarks around such paragraphs keep
// what the file says, for its paragraphs and styles, and an export gets it back wherever the indent, the style and the
// list are those the engine itself wrote right after opening. A paragraph changed since then keeps what it has.
const MARK = '_awdind_', MARK_ID = 993000000
const SIDES = [['left', 'start'], ['right', 'end'], ['firstLine', 'hanging']]
const has = (tag, names, end) => new RegExp('\\sw:(?:' + names.join('|') + ')' + end).test(tag)
/** Whether a side is 0 characters with nothing in twips beside it. */
const switchedOff = ind => ind.endsWith('/>') && SIDES.some(names => has(ind, names, 'Chars="0"') && !has(ind, names, '="'))
const AFTER = /<w:(?:contextualSpacing|mirrorIndents|suppressOverlap|jc|textDirection|textAlignment|textboxTightWrap|outlineLvl|divId|cnfStyle|rPr|sectPr|pPrChange)[\s/>]|<\/w:pPr>/

export const noIndents = token => ({ token, kept: new Map(), styles: new Map(), elsewhere: false })

/** Paragraphs in order of their end: { start, inside, end, depth, whole, bare }, `whole` = no field reaches over their borders, `bare` = <w:p/>, with nothing in it. */
function paragraphsOf(xml) {
  const found = [], open = []
  let fields = 0
  for (const m of xml.matchAll(/<(\/?)w:p(?=[\s/>])[^>]*>|<w:fldChar\s[^>]*?w:fldCharType="(begin|end)"/g)) {
    if (m[2]) { fields = Math.max(0, fields + (m[2] === 'begin' ? 1 : -1)); continue }
    if (m[1]) {
      const { fieldsBefore, ...paragraph } = open.pop() || {}
      if (paragraph.inside) found.push({ ...paragraph, end: m.index, depth: open.length, whole: !fieldsBefore && !fields })
    } else if (m[0].endsWith('/>')) {
      const at = m.index + m[0].length - 2
      found.push({ start: m.index, inside: at, end: at, depth: open.length, whole: !fields, bare: true })
    } else {
      const after = m.index + m[0].length
      open.push({ start: m.index, inside: after + xml.slice(after, after + 200).search(/\S|$/), fieldsBefore: fields })
    }
  }
  return found
}
/** The paragraph's own properties, without those a tracked change remembers. */
function ownProperties(xml, at) {
  if (!xml.startsWith('<w:pPr>', at)) return ''
  const close = xml.indexOf('</w:pPr>', at), former = xml.indexOf('<w:pPrChange', at)
  return xml.slice(at, former >= 0 && former < close ? former : close)
}
/** Where the text of a paragraph starts. */
function textAt(xml, { inside, end }) {
  if (!xml.startsWith('<w:pPr>', inside)) return xml.startsWith('<w:pPr/>', inside) ? inside + 8 : inside
  const former = ownProperties(xml, inside), rest = inside + former.length
  const from = xml.startsWith('<w:pPrChange', rest) ? xml.indexOf('</w:pPrChange>', rest) : rest
  return Math.min(xml.indexOf('</w:pPr>', from) + 8, end)
}
const indOf = properties => properties.match(/<w:ind\s[^>]*>/)?.[0] || ''
const applied = (xml, edits) => {
  let out = '', at = 0
  for (const [from, to, value] of edits.sort((a, b) => a[0] - b[0] || a[1] - b[1])) { out += xml.slice(at, from) + value; at = to }
  return out + xml.slice(at)
}

export function markIndents(xml, indents, main) {
  if (!/<w:ind\s[^>]*Chars="0"/.test(xml)) return xml
  const marks = new Map(), paragraphs = paragraphsOf(xml)
  paragraphs.forEach((paragraph, i) => {
    const ind = indOf(ownProperties(xml, paragraph.inside)), before = paragraphs[i - 1]
    if (!paragraph.whole || !switchedOff(ind)) return
    marks.set(paragraph, ind)
    // The one before gets a mark that says nothing: joined to it, this paragraph is no longer the one it was.
    if (before?.whole && !marks.has(before) && /^(?:<\/w:p>|\/>)\s*$/.test(xml.slice(before.end, paragraph.start))) marks.set(before, null)
  })
  if (!main && marks.size) indents.elsewhere = true
  return applied(xml, [...marks].flatMap(([paragraph, ind]) => {
    const n = indents.kept.size, name = MARK + indents.token + '_' + n + '_is', at = textAt(xml, paragraph)
    const from = '<w:bookmarkStart w:id="' + (MARK_ID + n) + '" w:name="' + name + '"/>', to = '<w:bookmarkEnd w:id="' + (MARK_ID + n) + '"/>'
    indents.kept.set(name, { ind })
    return paragraph.bare ? [[at, at + 2, '>' + from + to + '</w:p>']] : [[at, at, from], [paragraph.end, paragraph.end, to]]
  }))
}

const STYLES = /<w:style\s[^>]*w:type="paragraph"[^>]*>[\s\S]*?<\/w:style>/g
const nameOf = style => style.match(/<w:name\s+w:val="([^"]*)"/)?.[1].toLowerCase()
export function noteStyleIndents(xml, indents) {
  if (!/<w:ind\s[^>]*Chars="0"/.test(xml)) return
  for (const [style] of xml.matchAll(STYLES)) {
    const name = nameOf(style)
    if (name && switchedOff(indOf(style))) indents.styles.set(name, { ind: indOf(style) })
  }
}

/** What tells whether an indent is still the one of the opened file. */
const keyOf = properties => ['pStyle', 'ilvl', 'numId'].map(name => properties.match(new RegExp('<w:' + name + '\\s+w:val="([^"]*)"'))?.[1])
  .map((value, i) => i === 2 ? value !== undefined && value !== '0' : value).join('|') + indOf(properties)
/** Edits that put the kept indent into `properties`, which start at `at` of a part; `opening`: this is the engine's own export right after opening. */
function putBack(kept, properties, at, opening, broken) {
  const key = keyOf(properties), now = indOf(properties)
  if (opening) kept.was ??= key
  // Of a paragraph broken in two, the engine leaves out an indent equal to that of the style. In one paragraph alone the user has cleared it.
  const left = broken && !now && !SIDES.some(names => has(kept.ind, names, '="')) && kept.was?.split('<')[0] === key
  if (kept.was !== undefined && kept.was !== key && !left) return []
  let ind = kept.ind
  if (kept.was === undefined) {
    // Not known what the engine had written: only what was switched off, and is not set now.
    const zeros = SIDES.filter(names => has(ind, names, 'Chars="0"') && !has(ind, names, '="') && !has(now, names, '(?:Chars)?="'))
      .map(names => ind.match(new RegExp('\\sw:(?:' + names.join('|') + ')Chars="0"'))[0]).join('')
    if (!zeros) return []
    ind = (now || '<w:ind/>').replace('<w:ind', '<w:ind' + zeros)
  }
  if (now) { const from = at + properties.indexOf(now); return [[from, from + now.length, ind]] }
  const place = (properties + '</w:pPr>').search(AFTER)
  return properties ? [[at + place, at + place, ind]] : [[at, at, '<w:pPr>' + ind + '</w:pPr>']]
}

/** Without our bookmarks, and with the kept indents. */
export function restoreIndents(xml, indents, opening) {
  if (!xml.includes('w:name="' + MARK + indents.token)) return xml
  const edits = [], marks = [], paragraphs = paragraphsOf(xml).filter(paragraph => !paragraph.bare).sort((a, b) => a.start - b.start)
  for (const m of xml.matchAll(new RegExp('<w:bookmarkStart\\s[^>]*w:name="(' + MARK + indents.token + '_\\d+_is)[^"]*"[^>]*/>', 'g'))) {
    const id = m[0].match(/\sw:id="([^"]*)"/)[1], close = new RegExp('<w:bookmarkEnd\\s[^>]*w:id="' + id + '"[^>]*/>', 'g')
    close.lastIndex = m.index
    const end = close.exec(xml)
    edits.push([m.index, m.index + m[0].length, ''])
    if (end) edits.push([end.index, end.index + end[0].length, ''])
    marks.push({ at: m.index, to: end ? end.index : m.index, name: m[0].match(/w:name="([^"]*)"/)[1], kept: indents.kept.get(m[1]) })
  }
  const halves = marks.filter(({ name }, i) => name === marks[i - 1]?.name || name === marks[i + 1]?.name)
  let first = 0
  for (const paragraph of paragraphs) {
    while (first < marks.length && marks[first].to < paragraph.start) first++
    const near = []
    for (let i = first; i < marks.length && marks[i].at < paragraph.end; i++) if (marks[i].to >= paragraph.inside) near.push(marks[i])
    if (!near.length) continue
    // Words written in front of the bookmark leave it inside the paragraph; those of a paragraph joined to it have their own.
    // The bookmark of a copy (the engine numbers its name) behind other words came with pasted ones: not of this paragraph.
    const run = xml.slice(paragraph.inside, paragraph.end).search(/<w:(?:r|sdt|hyperlink)[\s>]/), text = run < 0 ? paragraph.end : paragraph.inside + run
    const mark = near.findLast(mark => mark.at <= text && mark.to >= text) || near.find(mark => mark.at > paragraph.start && mark.name.endsWith('_is')), kept = mark?.kept
    if (!kept?.ind || (paragraph.depth && near.every(mark => mark.at < paragraph.start && mark.to > paragraph.end))) continue
    edits.push(...putBack(kept, ownProperties(xml, paragraph.inside), paragraph.inside, opening, halves.includes(mark)))
  }
  return applied(xml, edits)
}

export function restoreStyleIndents(xml, indents, opening) {
  return xml.replace(STYLES, style => {
    const kept = indents.styles.get(nameOf(style))
    if (!kept) return style
    const at = style.indexOf('<w:pPr>')
    if (at >= 0) return applied(style, putBack(kept, ownProperties(style, at), at, opening))
    const bare = style.replace('<w:pPr/>', ''), from = bare.search(/<w:rPr[\s/>]|<\/w:style>/)
    return applied(bare, putBack(kept, '', from, opening))
  })
}
