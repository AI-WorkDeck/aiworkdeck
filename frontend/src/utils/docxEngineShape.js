// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Word files the engine reads wrongly: it drops or changes words nobody touched while OPENING them, so nothing is
// left to repair when the file is saved (dev-board#3141). The bytes handed to the engine are therefore reworded
// first — same meaning, in a form it reads correctly — and its export is put back. The file on disk is not touched.
//
//   sections   A section starting on an odd/even page, or a continuous one with its own header or footer, is merged
//              into the section before it (SectionPropertyMap::CloseSectionGroup). Opened as "next page"; a hidden
//              bookmark keeps the real start and travels with the text through every edit. So is a continuous section on
//              other paper, or with a first page of its own. The same bookmark keeps what the engine does not write back
//              for a section it does not give a page style (page number start and format, no first page of its own), a
//              page number format it does not have, a start in the next column. The rest of
//              the page setup (columns, borders, margins, grid...) goes by the export made right after opening: what is
//              still as it was there was not touched and gets its own value back, anything else is the user's
//              (layoutOf, asLaidOut). A first-page header taken over from
//              a section that does not use it comes back as the ordinary one: opened with the reference written out.
//   notes      Text after a note number in the same run becomes the note's label. Opened as two runs.
//              A note whose own number stands in a tracked change loses all its changes, so a note added with changes
//              tracked reads as plain text. Opened with the number before the change, and put back into it.
//              A content control of a special kind around a note's paragraphs is written crossed or damaged.
//              Opened as an ordinary control.
//   headers    A floating table that ends a header loses the end of its last cell. Opened with a paragraph after it.
//   revisions  Deleted text left outside its <w:del> comes back as text. Opened inside the deletion it follows.
//              An insertion ending a paragraph and one starting the next become a single one. The second is opened
//              under a name of its own.
//              A tracked floating picture gets a U+200B on each side on opening; the export drops them again.
//              Next to tracked paragraph formatting the export leaves deletions and insertions out: the engine marks
//              those places with bookmarks (markRevisions in office_thread.js) and the change is written back there.
//              A deletion by the author of the insertion around it comes back as text. Opened under a slightly
//              different author name.
//              Text one person inserted and another deleted loses the insertion where it ends a paragraph, so rejecting the
//              deletion makes it plain text. An invisible character (U+2063) goes after it, inside the same deletion.
//              A floating object or a note's own number that stands right beside a change is saved as part of it, so
//              accepting a deletion would delete the picture. Taken out of the change again.
//   mode       A file in an older Word's compatibility mode (11-14) loses the spaces and tabs that end a paragraph in
//              a table cell, such as an underlined blank to sign on. Opened without the mode, which the engine treats
//              the same but for that; the export gets its own mode back.
//   bookmarks  Files saved before office_thread.js settled the bookmarks the engine copies (settleCopiedBookmarks) can hold
//              thousands of copies of Word's own _GoBack, which make every view switch slow. Opened with one.
//   frames     Once it has read a paragraph's frame position (framePr) the engine registers no tracked change until it
//              has made a frame of it: those in the frame and in the paragraph after it are opened as plain text. In a
//              table cell or for a dropped capital it never makes one, and the rest of the file loses them all; in a
//              text box the paragraph itself is lost, in a cell its position. Opened without the position where that
//              matters; a hidden bookmark keeps its place.
//   ends       The end of a paragraph right before a table loses that it was added or deleted: a paragraph deleted
//              whole would leave an empty line behind. Any other end that was both added and deleted keeps the deletion
//              only. A hidden bookmark at that end keeps it for the export.
//   marks      Notes with a sign of their own: see docxNoteSign.js.
//   shapes     The engine puts text boxes behind pictures, turns gradients round and makes plain text of WordArt. Negative
//              gradient angles are opened as the positive ones that mean the same. The opened file is compared with the
//              export made on opening: boxes are put back in front and words bent again in each save, and one that
//              still has what opening did is refused with a copy (utils/docxShapeLook.js).
//
// Anything not recognised is left alone, and a file without these forms passes as the very same bytes, both ways.
import { addZipPart, MISSING_PART, readZipEntryText, rewriteZipPart } from './docxAppProps.js'
import { boxesOf, worthWatching, turnedBoxes, stillTurned, positiveGradients, liftBoxes, bendsOf, bendAgain, withoutComments } from './docxShapeLook.js'
import { dropDoubled, dropMarks, hasOwnMarks, marksOf, restoreMarks, restoreSigns } from './docxNoteSign.js'

const DOCUMENT = 'word/document.xml'
const MARK = '_awdsec_', MARK_ID = 990000000, REVISION_ID = 980000000
const STARTS = { oddPage: 'odd', evenPage: 'even', continuous: 'cont', nextColumn: 'col' }
const ZWSP = '\u200b', GONE = '\u0001'   // no XML file can hold this one
const FLOATING = /<w:drawing>\s*<wp:anchor(?=\s)/g

const attr = (tag, name) => tag.match(new RegExp('\\s' + name + '="([^"]*)"'))?.[1]

/** End of the element starting at `at`; -1 when its end is missing. */
function elementEnd(xml, at, name) {
  const tags = new RegExp('<(/?)' + name + '(?=[\\s/>])[^>]*>', 'g')
  tags.lastIndex = at
  let depth = 0, m
  while ((m = tags.exec(xml))) {
    if (m[1]) depth--
    else if (!m[0].endsWith('/>')) depth++
    if (depth <= 0) return tags.lastIndex
  }
  return -1
}
function lastStart(xml, before, name) {
  return Math.max(xml.lastIndexOf('<' + name + '>', before), xml.lastIndexOf('<' + name + ' ', before))
}
const tagEnd = (xml, at) => xml.indexOf('>', at) + 1
/** End of the properties that follow the start tag of a paragraph or run at `at`. */
function propertiesEnd(xml, at, name) {
  const inside = tagEnd(xml, at), first = inside + xml.slice(inside, inside + 500).search(/\S|$/)
  if (!new RegExp('^<' + name + '[\\s/>]').test(xml.slice(first, first + name.length + 2))) return inside
  return elementEnd(xml, first, name)
}
/** Applies [from, to, text] edits given in document order. */
function applied(xml, edits) {
  if (!edits.length) return xml
  let out = '', at = 0
  for (const [from, to, text] of edits) {
    if (from < at) throw Error('overlapping edits')
    out += xml.slice(at, from) + text
    at = to
  }
  return out + xml.slice(at)
}

// ---- bookmarks

/** Only the engine makes such a name: Word keeps _GoBack for itself, and lets nobody type a name that starts with "_". */
const COPIED = /^_GoBack(?:[ _](?:Copy|副本)[ _]\d+)+$/
/** The engine cuts a name off at 40 characters, and puts a number in base 36 over the end where two are then the same. */
const CUT_OFF = /^_GoBack(?:[ _](?:Copy|副本)[ _]\d+){3,}[ _]?(?:Copy|Cop|Co|C|副本|副)?[ _]?[0-9a-z]*$/
const isCopied = name => COPIED.test(name) || (name.length === 40 && CUT_OFF.test(name))
/**
 * One _GoBack for all the copies of it: the original, or the first copy under its name where the original is gone. Every
 * other bookmark stays, as does a copy that something points to or whose start and end are not one clear pair.
 */
function dropCopiedGoBacks(xml) {
  if (!/"_GoBack[ _](?:Copy|副本)[ _]\d/.test(xml)) return xml
  const pairs = new Map()
  let kept = false
  for (const m of xml.matchAll(/<w:bookmark(Start|End)\s[^>]*>/g)) {
    const id = attr(m[0], 'w:id'), pair = pairs.get(id) || { Start: [], End: [] }
    pair[m[1]].push([m.index, m.index + m[0].length, ''])
    pairs.set(id, pair)
    if (m[1] === 'Start') { pair.name = attr(m[0], 'w:name') || ''; kept ||= pair.name === '_GoBack' }
  }
  if (/_GoBack[ _](?:Copy|副本)/.test(xml.replace(/<w:bookmarkStart\s[^>]*>/g, ''))) return xml
  const edits = []
  for (const { Start, End, name } of pairs.values()) {
    if (Start.length !== 1 || End.length !== 1 || !isCopied(name)) continue
    const [from, to] = Start[0], tag = xml.slice(from, to)
    if (!tag.endsWith('/>') || !xml.slice(End[0][0], End[0][1]).endsWith('/>')) continue
    if (kept) edits.push(Start[0], End[0])
    else { kept = true; edits.push([from, to, tag.replace(name, '_GoBack')]) }
  }
  return applied(xml, edits.sort((a, b) => a[0] - b[0]))
}

// ---- sections

/** Section properties in document order; the earlier ones a tracked change keeps (sectPrChange) are not sections. */
function sectionsOf(xml) {
  const found = []
  for (let m, tags = /<w:sectPr(?=[\s/>])/g; (m = tags.exec(xml));) {
    const end = elementEnd(xml, m.index, 'w:sectPr')
    if (end < 0) return []
    found.push({ start: m.index, end })
    tags.lastIndex = end
  }
  return found
}
const ownPart = sect => sect.split('<w:sectPrChange')[0]
const typeOf = sect => attr(ownPart(sect).match(/<w:type\s[^>]*>/)?.[0] || '', 'w:val') || 'nextPage'
/** What may stand in section properties behind the headers and footers, in schema order. */
const ORDER = ['footnotePr', 'endnotePr', 'type', 'pgSz', 'pgMar', 'paperSrc', 'pgBorders', 'lnNumType', 'pgNumType', 'cols', 'formProt', 'vAlign', 'noEndnote', 'titlePg', 'textDirection', 'bidi', 'rtlGutter', 'docGrid', 'printerSettings', 'sectPrChange']
const partOf = (sect, name) => ownPart(sect).match(new RegExp('<w:' + name + '(?:\\s[^>]*?)?(?:/>|>[^]*?</w:' + name + '>)'))?.[0] || ''
/** The section properties with `tag` in place of their own `name`, or in its place in the order. */
function withPart(sect, name, tag) {
  const old = partOf(sect, name)
  if (old || !tag) return old ? sect.replace(old, () => tag) : sect
  if (/^<w:sectPr[^>]*\/>$/.test(sect)) return sect.slice(0, -2).trimEnd() + '>' + tag + '</w:sectPr>'
  const at = sect.search(new RegExp('<w:(?:' + ORDER.slice(ORDER.indexOf(name) + 1).join('|') + ')[\\s/>]|</w:sectPr>'))
  return sect.slice(0, at) + tag + sect.slice(at)
}
const withType = (sect, type) => withPart(sect, 'type', '<w:type w:val="' + type + '"/>')
/**
 * What a header says: words, field codes and pictures. Field results are left out — two footers that only hold
 * another page number say the same. `targets`: the part's relationships, so equal ids of two parts are not mixed up.
 */
function visible(xml, targets) {
  const fields = [], out = []
  let simple = 0
  for (const m of xml.matchAll(/<w:(t|instrText)(?:\s[^>]*)?>([^<]*)|<w:fldChar\s[^>]*w:fldCharType="(\w+)"|<w:fldSimple\s([^>]*[^/])>|(<\/w:fldSimple>)|(?:r:embed|r:id)="([^"]*)"|<w:(tab|ptab|sym)\b[^>]*>/g)) {
    if (m[3] === 'begin') fields.push(false)
    else if (m[3] === 'separate') fields[fields.length - 1] = true
    else if (m[3] === 'end') fields.pop()
    else if (m[4]) { if (!simple++) out.push(attr(' ' + m[4], 'w:instr') || '') }
    else if (m[5]) simple--
    else if (simple || fields.includes(true)) continue
    else if (m[1]) out.push(m[2])
    else if (m[6]) out.push('[' + (targets.get(m[6]) || '') + ']')
    else if (m[7]) out.push(m[7] === 'sym' ? m[0] : '\t')
  }
  return out.join('').trim()
}
const on = (xml, name) => { const tag = xml.match(new RegExp('<' + name + '(?:\\s[^>]*)?/>'))?.[0]; return !!tag && !/w:val="(?:0|false|off)"/.test(tag) }

const BLANK = 'awdBlank_'
/**
 * For each section whether it has a header or footer the one before it does not show (a first-page one counts only when in
 * use), whether there is any, and the references to first-page ones taken over from sections that do not use them. Where
 * there is none to take over, Word leaves the first page blank and the engine repeats the usual one: it gets a blank one.
 * So it does where the usual one has no words: the engine then repeats that of the section before.
 * `early`: a first-page one is named before another, or the first-page footer before the header. The engine drops its
 * words when it comes to the other one, and fills a blank one with the usual words.
 */
function headersOf(sections, headerText) {
  const current = {}, ids = {}
  let shown = {}, title = false
  return sections.map(({ sect, title: own }, i) => {
    const previous = shown, before = title, missing = []
    const taken = { ...ids }
    for (const [ref, kind] of sect.matchAll(/<w:(header|footer)Reference\s[^>]*>/g)) {
      const key = kind + ' ' + (attr(ref, 'w:type') || 'default')
      ids[key] = attr(ref, 'r:id')
      delete taken[key]
      current[key] = headerText.get(ids[key]) || ''
    }
    if (own && !before) {
      for (const kind of ['header', 'footer']) if (taken[kind + ' first']) missing.push('<w:' + kind + 'Reference w:type="first" r:id="' + taken[kind + ' first'] + '"/>')
    }
    // On the first page of the file it does so only when one of the two is there.
    if (own && (i > 0 || ids['header first'] || ids['footer first'])) {
      for (const kind of ['header', 'footer']) if (!ids[kind + ' first'] && ids[kind + ' default']) missing.push('<w:' + kind + 'Reference w:type="first" r:id="' + (ids[kind + ' first'] = BLANK + kind) + '"/>')
    }
    shown = {}
    title = own
    for (const [key, text] of Object.entries(current)) {
      if (!key.endsWith('first') || own) shown[key] = text
    }
    return { own: Object.keys(shown).some(key => shown[key] !== (previous[key] || '')), any: Object.values(current).some(Boolean), missing: missing.join(''), early: own && /"first"[^]*Reference\s[^>]*w:type="(?:default|even)"|footerReference\s[^>]*w:type="first"[^]*headerReference\s/.test(sect) }
  })
}

// The page number formats the engine writes as another one; the rest stay as they are.
const FORMATS = { iroha: 'irohaFullWidth', irohaFullWidth: 'iroha', decimalFullWidth2: 'decimalFullWidth', decimalEnclosedCircleChinese: 'decimalEnclosedCircle', ideographEnclosedCircle: 'decimalEnclosedCircle' }
for (const name of ['ideographDigital', 'japaneseCounting', 'taiwaneseCounting', 'chineseCounting', 'chineseCountingThousand']) FORMATS[name] = 'taiwaneseCountingThousand'
for (const name of ['hex', 'decimalHalfWidth', 'japaneseDigitalTenThousand', 'decimalEnclosedFullstop', 'decimalEnclosedParen', 'ideographZodiacTraditional', 'taiwaneseDigital', 'vietnameseCounting', 'numberInDash', 'hindiConsonants', 'hindiNumbers', 'hindiCounting', 'thaiNumbers', 'thaiCounting']) FORMATS[name] = 'decimal'
const written = format => FORMATS[format] || format

/** What a section says of itself. */
function readSection(source) {
  const sect = ownPart(source), numbers = sect.match(/<w:pgNumType\s[^>]*>/)?.[0] || '', paper = sect.match(/<w:pgSz\s[^>]*>/)?.[0] || ''
  return {
    sect, type: typeOf(sect), title: on(sect, 'w:titlePg'), paper: (attr(paper, 'w:w') || 12240) + ' ' + (attr(paper, 'w:h') || 15840),
    start: attr(numbers, 'w:start'), format: attr(numbers, 'w:fmt') || 'decimal', chapStyle: attr(numbers, 'w:chapStyle'), chapSep: attr(numbers, 'w:chapSep'),
  }
}

// A page break as the last thing in the paragraph that ends a section, itself not added or deleted while changes were tracked.
const PAGE_BREAK = /<w:br\s[^>]*w:type="page"[^>]*>/, ENDS_IN_BREAK = new RegExp(PAGE_BREAK.source + '(?!(?:(?!<w:(?:ins|del|moveFrom|moveTo) )[^])*</w:(?:ins|del|moveFrom|moveTo)>)(?![^]*<w:(?:t|tab|br|sym|drawing|pict|object)[\\s/>])')

const pageBreaks = xml => xml.split(PAGE_BREAK).length - 1

const NO_BREAK_BEFORE = /<w:pageBreakBefore\s+w:val="(?:0|false|off)"\s*\/>/
/**
 * The engine takes a page break for a property of the paragraph, and drops it where that one says it has none before it,
 * as WPS writes in every paragraph. Left out it says the same, but for a style (`styles`) that puts one there.
 */
function keepPageBreaks(xml, styles) {
  const on = new Set(), all = [...styles.matchAll(/<w:style\s[^>]*[^/>]>[^]*?<\/w:style>/g)].map(([style]) => ({ style, id: attr(style, 'w:styleId'), base: style.match(/<w:basedOn\s[^>]*w:val="([^"]*)"/)?.[1] }))
  const breaks = part => /<w:pageBreakBefore[\s/>]/.test(part.replace(new RegExp(NO_BREAK_BEFORE, 'g'), ''))
  const everywhere = breaks(styles.match(/<w:docDefaults>[^]*?<\/w:docDefaults>/)?.[0] || '')
  for (let size = -1; size !== on.size;) { size = on.size; for (const { style, id, base } of all) if (breaks(style) || on.has(base)) on.add(id) }
  const usual = all.find(({ style }) => /^<w:style\s(?=[^>]*w:type="paragraph")[^>]*w:default="(?:1|true|on)"/.test(style))?.id
  return everywhere ? xml : xml.replace(/<w:pPr>(?:(?!<\/w:pPr>|<w:(?:rPr|sectPr|pPrChange)[\s>])[^])*/g, own =>
    NO_BREAK_BEFORE.test(own) && !on.has(own.match(/<w:pStyle\s[^>]*w:val="([^"]*)"/)?.[1] ?? usual) ? own.replace(NO_BREAK_BEFORE, '') : own)
}

/** `token` tells this opening's marks from ones pasted in from another document; `kept` gets what the marks stand for. */
function shapeSections(xml, headerText, token, kept) {
  const sections = sectionsOf(xml), read = sections.map(({ start, end }) => readSection(xml.slice(start, end))), headers = headersOf(read, headerText), edits = []
  // The rest of the paragraph holding a break is still the section before, with any text box anchored in it.
  const froms = sections.map((_, i) => { const before = sections[i - 1]; return before ? Math.max(before.end, elementEnd(xml, lastStart(xml, before.start, 'w:p'), 'w:p')) : 0 })
  let styled = read[0]
  const needs = read.map((was, i) => {
    const { own, any } = headers[i], continuous = was.type === 'continuous' && i > 0
    // Such a break and a section that runs on are one to the engine: a section on a new page, or none of its own when both
    // look the same. It gets the former to begin with, without the break.
    if (continuous && ENDS_IN_BREAK.test(xml.slice(sections[i - 1].end, froms[i]))) was.breaks = pageBreaks(xml.slice(sections[i - 1].end, froms[i]))
    // The engine gives a section a page style of its own, or lets it run on in the one before.
    const paged = continuous ? was.breaks || own || was.paper !== read[i - 1].paper || any && was.title && !styled.title : was.type === 'oddPage' || was.type === 'evenPage'
    if (!continuous || paged) styled = was
    // After a continuous section the engine lets one that starts with a table run on as well.
    was.table = i > 0 && !continuous && read[i - 1].type === 'continuous' && /<w:(?:p|tbl)[\s/>]/.exec(xml.slice(froms[i], froms[i] + 5000))?.[0].startsWith('<w:tbl')
    const lost = was.table || was.type === 'nextColumn' || was.chapStyle || (continuous && !paged ? was.title !== styled.title || was.start || was.format !== 'decimal' : written(was.format) !== was.format)
    return { paged, lost }
  })
  // Every section of several gets a mark: of two made one by deleting the break, the first says what it is.
  const marked = read.length > 1 || needs.some(({ paged, lost }) => paged || lost)
  sections.forEach(({ start, end }, i) => {
    const { sect, ...was } = read[i], own = [token + '_' + i, was], { missing, early } = headers[i], p = /<w:p(?=[\s>])[^>]*>/g
    let { paged } = needs[i], m = null
    p.lastIndex = froms[i]
    if (marked) do m = p.exec(xml); while (m?.[0].endsWith('/>'))
    if (m && m.index < start) {
      const at = propertiesEnd(xml, m.index, 'w:pPr'), id = MARK_ID + i
      edits.push([at, at, '<w:bookmarkStart w:id="' + id + '" w:name="' + MARK + token + '_' + i + '_' + (paged || was.type === 'nextColumn' ? STARTS[was.type] : 'is') + '"/><w:bookmarkEnd w:id="' + id + '"/>'])
      was.marked = true
    } else paged = false
    // Sizes with units, as the strict form has them, are left to the engine.
    if (!xml.includes('/purl.oclc.org/')) was.layout = layoutOf(sect)
    if (paged && was.breaks) {
      const at = xml.lastIndexOf('<w:br ', froms[i])
      edits.push([at, tagEnd(xml, at), ''])
    }
    if (was.marked || was.layout) kept.push(own)
    if (paged || missing || early) {
      const now = missing || early ? withReferences(xml.slice(start, end), missing) : xml.slice(start, end)
      edits.push([start, end, paged ? withType(now, 'nextPage') : now])
    }
  })
  return applied(xml, edits.sort((a, b) => a[0] - b[0]))
}
/** With `references` added, and those to first-page headers and footers behind the others, the header first, as Word writes them. */
function withReferences(sect, references) {
  const own = ownPart(sect), first = references.match(/<[^>]*>/g) || [], moved = own.replace(/<w:(?:header|footer)Reference\s[^>]*w:type="first"[^>]*\/>/g, one => { first.push(one); return '' }) + sect.slice(own.length)
  references = first.sort((a, b) => a.startsWith('<w:footer') - b.startsWith('<w:footer')).join('')
  const at = moved.search(new RegExp('<w:(?:' + ORDER.join('|') + ')[\\s/>]|</w:sectPr>'))
  return moved.slice(0, at) + references + moved.slice(at)
}

/**
 * The section properties of an export with what the opened file had; anything set differently since then stays. `was.raw`:
 * what the engine wrote right after opening. What a section no longer says the same way was set in the editor.
 */
function asOpened(sect, was) {
  const now = readSection(sect), { raw } = was, untouched = name => !raw || now[name] === raw[name]
  const numbered = untouched('start') && untouched('format') && untouched('chapStyle')
  if (untouched('type') && (was.type !== 'nextPage' && now.type === 'nextPage' || was.table && now.type === 'continuous')) { sect = withType(sect, was.type); now.type = was.type }
  // Nothing of these is written for a section that runs on in the page style of the one before.
  const runsOn = (was.type === 'continuous' || was.type === 'nextColumn' && now.type === 'continuous') && !/<w:pgNumType\s/.test(now.sect)
  const start = now.start || (runsOn && numbered ? was.start : undefined)
  const same = numbered && (runsOn || now.format === written(was.format))
  const format = same ? was.format : now.format, chapStyle = same ? was.chapStyle : now.chapStyle, chapSep = same ? was.chapSep : now.chapSep
  if (start !== now.start || format !== now.format || chapStyle !== now.chapStyle) {
    const own = Object.entries({ fmt: format === 'decimal' ? undefined : format, start, chapStyle, chapSep }).map(([name, value]) => value === undefined ? '' : ' w:' + name + '="' + value + '"').join('')
    sect = withPart(sect, 'pgNumType', '<w:pgNumType' + own + '/>')
  }
  return runsOn && untouched('title') && was.title !== now.title ? withPart(sect, 'titlePg', was.title ? '<w:titlePg/>' : '') : sect
}

// What else a section says of its pages, in the form it is compared in: '' for what a file need not write down.
const attributes = tag => [...tag.matchAll(/\sw:(\w+)="([^"]*)"/g)].map(([, name, value]) => name + '=' + value).sort().join(' ')
const parts = tag => (tag.match(/<w:[^>]*>/g) || []).map(one => one.match(/<w:(\w+)/)[1] + ' ' + attributes(one)).join(';')
const onOff = tag => tag && !/w:val="(?:0|false|off)"/.test(tag) ? 'on' : ''
const except = plain => tag => { const value = attr(tag, 'w:val') || ''; return value === plain ? '' : value }
const notes = plain => tag => parts(tag.replace(new RegExp('<w:(?:pos w:val="(?:pageBottom|docEnd)"|numFmt w:val="' + plain + '"|numStart w:val="1"|numRestart w:val="continuous")\\s*/>', 'g'), '')).replace(/^\w+ $|^\w+ ;/, '')
const LAYOUT = {
  footnotePr: notes('decimal'), endnotePr: notes('lowerRoman'),
  type: tag => attr(tag, 'w:val') || 'nextPage',
  pgSz: tag => (attr(tag, 'w:w') || 12240) + ' ' + (attr(tag, 'w:h') || 15840),
  paperSrc: tag => (+attr(tag, 'w:first') || 0) + ' ' + (+attr(tag, 'w:other') || 0),
  pgBorders: parts, lnNumType: parts,
  cols: tag => {
    const each = /w:equalWidth="(?:0|false|off)"/.test(tag) ? tag.match(/<w:col\s[^>]*>/g) || [] : [], number = each.length || +attr(tag, 'w:num') || 1
    return number < 2 ? '' : [number, /w:sep="(?:1|true|on)"/.test(tag), each.length ? each.map(attributes) : attr(tag, 'w:space') || 720].join(' ')
  },
  vAlign: except('top'), noEndnote: onOff, textDirection: except('lrTb'), bidi: onOff, rtlGutter: onOff,
  docGrid: tag => /w:type="(?!default")/.test(tag) ? [attr(tag, 'w:type'), attr(tag, 'w:linePitch') || 0, attr(tag, 'w:charSpace') || 0].join(' ') : '',
}
const SIDES = ['top', 'right', 'bottom', 'left', 'header', 'footer', 'gutter']
function layoutOf(sect) {
  const margins = partOf(sect, 'pgMar'), layout = { margins: {} }
  for (const [name, said] of Object.entries(LAYOUT)) { const tag = partOf(sect, name); layout[name] = { tag, says: said(tag) } }
  for (const side of SIDES) { const value = attr(margins, 'w:' + side); if (/^-?\d+$/.test(value)) layout.margins[side] = +value }
  return layout
}
const near = (a, b, by) => a.split(' ').every((n, i) => Math.abs(n - b.split(' ')[i]) <= by)
/** Whether the engine kept what was there. Paper it rounds is the same paper; its own notes are left where the file has none. */
const keeps = (name, was, seen) => was.says === seen.says || (name === 'pgSz' && near(was.says, seen.says, 30))
  || (name.endsWith('notePr') && !was.tag) || /\s(?!w:)\w+:\w+="/.test(was.tag)
/**
 * The section properties of an export with everything the engine changes by opening and saving alone as the file had it:
 * what a section still says as it did in the export made right after opening (`seen`), nobody has touched since.
 * `from`: the sections of the file that are in this one. The start is theirs only when it is `own`.
 */
function asLaidOut(sect, from, own) {
  const now = layoutOf(sect)
  for (const name in LAYOUT) {
    const was = name === 'type' && !own ? undefined : from.find(({ seen }) => seen[name].says === now[name].says)
    if (was && !keeps(name, was.layout[name], was.seen[name])) sect = withPart(sect, name, was.layout[name].tag)
  }
  let margins = partOf(sect, 'pgMar')
  for (const side in now.margins) {
    const was = from.find(({ seen }) => seen.margins[side] === now.margins[side]), value = was?.layout.margins[side]
    if (value !== undefined && Math.abs(value - now.margins[side]) > 2) margins = margins.replace(new RegExp('(\\sw:' + side + '=")[^"]*'), '$1' + value)
  }
  return margins ? withPart(sect, 'pgMar', margins) : sect
}
/**
 * After the first section the engine opens no file with a header or footer at a fixed height (a negative margin) that
 * also names one for a first page the section does not set apart. It names them itself, in every section it writes.
 */
function openable(sect) {
  if (!/\sw:(?:top|bottom)="-/.test(partOf(sect, 'pgMar')) || on(sect, 'w:titlePg')) return sect
  return sect.replace(/<w:(?:header|footer)Reference\s[^>]*w:type="first"[^>]*\/>/g, '')
}

/**
 * This opening's bookmarks in an export, as [position, name, renamed, position of its end], and the edits that remove them. `pattern`: their names.
 * A copied paragraph brings a second one, its name ending in a number: removed, but it says nothing. The engine also
 * renames one in deleted text, in the language of the program ("…_副本_1"), each time the revision view is switched, as an
 * AI read does: that one is still ours when no other has its name, or another change of it, elsewhere.
 */
function marksIn(xml, pattern) {
  const edits = [], found = new Map()
  for (const m of xml.matchAll(new RegExp('<w:bookmarkStart\\s[^>]*w:name="(' + pattern + ')([^"]*)"[^>]*/>', 'g'))) {
    edits.push([m.index, m.index + m[0].length, ''])
    const close = xml.slice(m.index).match(new RegExp('<w:bookmarkEnd\\s[^>]*w:id="' + attr(m[0], 'w:id') + '"[^>]*/>'))
    if (close) edits.push([m.index + close.index, m.index + close.index + close[0].length, ''])
    if (/^\d/.test(m[2])) continue
    const { own, renamed } = found.get(m[1]) || found.set(m[1], { own: [], renamed: [] }).get(m[1])
    ;(m[2] ? renamed : own).push([m.index, close ? m.index + close.index : m.index])
  }
  const marks = [...found].flatMap(([name, { own, renamed }]) => {
    if (own.length) return own.map(([at, end]) => [at, name, false, end])
    return new Set(renamed.map(([at]) => xml.indexOf('</w:p>', at))).size === 1 ? [[renamed[0][0], name, true, renamed[0][1]]] : []
  })
  return { marks: marks.sort((a, b) => a[0] - b[0]), edits }
}
/** The same for bookmarks something was kept under: [position, what was kept]. */
function keptMarks(xml, prefix, taken) {
  const kept = new Map(taken), { marks, edits } = marksIn(xml, prefix + '(?:' + [...new Set(taken.map(([name]) => name.slice(prefix.length).split('_')[0]))].join('|') + ')_\\d+_is')
  return { marks: marks.filter(([, name]) => kept.has(name)).map(([at, name, renamed]) => [at, kept.get(name), renamed]), edits }
}

const plainStart = sect => withType(sect, typeOf(sect).replace(/^(?:odd|even)/, 'next'))

/** `opening`: this is the export made right after opening, which shows what the engine changes by itself. */
function restoreSections(xml, kept, opening) {
  const opened = new Map(kept), tokens = [...new Set(kept.map(([key]) => key.split('_')[0]))]
  const { marks, edits } = marksIn(xml, MARK + '(?:' + tokens.join('|') + ')_\\d+_(?:odd|even|cont|col|is)')
  const sections = sectionsOf(xml), bare = !edits.length
  const placed = new Set(marks.map(([, name]) => opened.get(name.slice(MARK.length, name.lastIndexOf('_')))))
  if (opening) for (const [, was] of kept) was.seen = was.raw = null
  const file = kept.map(([, was]) => was).filter(was => was.seen !== undefined)   // the open file's, not a compared one's
  // Where a section starts, the engine puts the start of the mark at the end of the paragraph before: its end tells.
  const placedAt = marks.map(([, name, , at]) => ({ at, was: opened.get(name.slice(MARK.length, name.lastIndexOf('_'))) })).sort((a, b) => a.at - b.at)
  let to = 0, sources = [], changed = false
  const spans = sections.map(({ start, end }) => {
    // A paragraph carrying the section's properties, in any place among its own, holds its bookmark after them.
    const from = to, paragraph = lastStart(xml, start, 'w:p')
    to = paragraph >= from && paragraph >= 0 ? Math.max(end, elementEnd(xml, paragraph, 'w:p')) : end
    return { from, held: placedAt.filter(({ at, was }) => was && at >= from && at < to).map(({ was }) => was) }
  })
  // The engine drops the empty paragraph after a table that ends a section, and its mark goes to the next one.
  if (opening) spans.forEach(({ held }, i) => { for (const was of held) was.heldBy = i })
  const unmoved = spans.every(({ held }, i) => held.every(was => was.heldBy === i))
  sections.forEach(({ start, end }, i) => {
    const { from, held } = spans[i]
    // With as many sections as in the file, each is the one it was there. Unless a break was deleted and another added:
    // as with the start of a section moved into another one, two marks are in one section then and none is in another.
    const home = file.length === sections.length ? file[i] : undefined, before = xml.slice(start, end), same = home ? [home] : []
    const which = home?.raw && unmoved ? [same] : !home?.raw ? [held.length ? held : same] : held.includes(home) ? [same, held] : held.length ? [held] : placed.has(home) ? [[], same] : [same]
    // Without any: a part of the one before.
    const whole = own => own.length ? own : file.length === 1 ? file : sources
    const as = own => {
      const sect = own[0]?.marked ? asOpened(before, own[0]) : before
      if (opening) for (const was of own) { was.raw ||= readSection(before); if (was.layout && !was.seen) was.seen = layoutOf(sect) }
      const laidOut = asLaidOut(sect, whole(own).filter(was => was.seen), own.length && i > 0)
      return i ? openable(laidOut) : laidOut
    }
    const own = which[0], [next, other = next] = which.map(as)
    // Which of the two it is cannot be told. It matters, unless all there is to it is an odd or even page.
    if (plainStart(next) !== plainStart(other)) throw Error('Section not recognised: ' + i)
    sources = whole(own)
    if (next !== before) { edits.push([start, end, next]); changed = true }
    if (own[0]?.breaks && typeOf(before) === 'nextPage' && typeOf(next) === 'continuous' && xml.endsWith('</w:p>', from) && pageBreaks(xml.slice(sections[i - 1].end, from)) < own[0].breaks) {
      edits.push([from - 6, from - 6, '<w:r><w:br w:type="page"/></w:r>'])
    }
  })
  if (opening && bare && !changed) for (const was of file) was.seen = null
  return edits.length ? applied(xml, edits.sort((a, b) => a[0] - b[0])) : xml
}

// ---- frames

const FRAME = '_awdframe_', FRAME_ID = 991000000
const FRAME_TAGS = /<(\/?)w:(tc|txbxContent|p|pPrChange)(?=[ >])[^>]*>|<w:framePr [^>]*\/>|<w:(?:ins|del|moveFrom|moveTo|rPrChange|pPrChange) /g
const TRACKS = /<w:(?:ins|del|moveFrom|moveTo|rPrChange|pPrChange) /

/** `elsewhere`: headers, footers or notes hold tracked changes. Adds what it takes out to `taken`, as [bookmark, framePr]. */
function shapeFrames(xml, elsewhere, token, taken) {
  if (!xml.includes('<w:framePr ')) return xml
  const depth = { tc: 0, txbxContent: 0, pPrChange: 0 }, open = [], ends = [], changes = [], frames = []
  // A bookmark opening the first cell of a table loses the frame before it when that frame opens the document.
  let opening = true, beforeTable = false
  for (const m of xml.matchAll(FRAME_TAGS)) {
    const [tag, close, name] = m
    if (tag.startsWith('<w:framePr')) {
      if (open.length) frames.push({ at: m.index, end: m.index + tag.length, paragraph: open.at(-1), former: depth.pPrChange > 0, opening: opening && !depth.tc,
        unmade: depth.txbxContent > 0 || depth.tc > 0 || depth.pPrChange > 0 || /w:dropCap="(?:drop|margin)"/.test(tag) })
      beforeTable ||= opening && depth.tc > 0
      continue
    }
    if (tag.endsWith('/>')) continue
    if (name === 'p') {
      if (!close) { open.push(m.index); continue }
      if (open.pop() !== frames.at(-1)?.paragraph && !depth.tc) opening = false
      ends.push(m.index)
    }
    else if (name) depth[name] += close ? -1 : 1
    if (!close && (!name || name === 'pPrChange')) changes.push(m.index)
  }
  const last = changes.at(-1) ?? -1, edits = []
  let c = 0, e = 0
  for (const { at, end, paragraph, former, unmade, opening } of frames) {
    while (changes[c] < paragraph) c++
    while (ends[e] < end) e++
    if (!(unmade || opening && beforeTable ? elsewhere || last > paragraph : changes[c] < (ends[e + 1] ?? ends[e]))) continue
    // The position a tracked format change remembers: the engine does not write it back in any file.
    if (former) { edits.push([at, end, '']); continue }
    const name = FRAME + token + '_' + taken.length + '_is', id = FRAME_ID + taken.length
    const mark = propertiesEnd(xml, paragraph, 'w:pPr')
    if (mark < end) continue
    taken.push([name, xml.slice(at, end)])
    edits.push([at, end, ''], [mark, mark, '<w:bookmarkStart w:id="' + id + '" w:name="' + name + '"/><w:bookmarkEnd w:id="' + id + '"/>'])
  }
  return applied(xml, edits.sort((a, b) => a[0] - b[0]))
}

function restoreFrames(xml, taken) {
  const { marks, edits } = keptMarks(xml, FRAME, taken)
  for (const [mark, position] of marks) {
    const start = lastStart(xml, mark, 'w:p'), inside = tagEnd(xml, start), end = propertiesEnd(xml, start, 'w:pPr')
    // A paragraph since joined to the end of another one is not the one that had the position.
    if (start < 0 || end > mark || /<w:r[ >]/.test(xml.slice(end, mark))) continue
    const properties = end > inside ? xml.slice(inside, end) : '<w:pPr/>'
    const [head] = properties.match(/^<w:pPr>(?:\s*<w:(?:pStyle|keepNext|keepLines|pageBreakBefore)(?: [^>]*)?\/>)*/) || ['']
    // A paragraph given a position of its own since then keeps that one.
    if (!head) edits.push([inside, end, '<w:pPr>' + position + '</w:pPr>'])
    else if (!properties.startsWith('<w:framePr', head.length)) edits.push([inside + head.length, inside + head.length, position])
  }
  return applied(xml, edits.sort((a, b) => a[0] - b[0]))
}

// ---- paragraph ends before a table

const END = '_awdend_', END_ID = 992000000
const NO_CONTENT = /^(?:\s+|<w:(?:bookmark|commentRange|moveFromRange|moveToRange)(?:Start|End) [^>]*\/>|<w:proofErr [^>]*\/>|<\/?w:sdt(?:Content)?>|<w:sdtEndPr\/>)/
/** Whether the next thing in the text after `at` is a table, in a content control or not. */
function tableNext(xml, at) {
  for (let m; !xml.startsWith('<w:tbl>', at);) {
    const [properties] = xml.slice(at, at + 12).match(/^<w:sdt(?:End)?Pr>/) || []
    if (properties) { if ((at = elementEnd(xml, at, properties.slice(1, -1))) < 0) return false }
    else if ((m = xml.slice(at, at + 1000).match(NO_CONTENT))) at += m[0].length
    else return false
  }
  return true
}
/** The paragraphs of a part, as [start, position of the end tag, whether a table follows]. */
function paragraphs(xml) {
  const open = [], found = []
  for (const m of xml.matchAll(/<w:p(?: [^>]*)?>|<\/w:p>/g)) {
    if (m[0].endsWith('/>')) continue
    if (m[0][1] !== '/') { open.push(m.index); continue }
    const start = open.pop()
    if (start >= 0) found.push([start, m.index, tableNext(xml, m.index + m[0].length)])
  }
  return found
}
const kindOf = tag => changeOf(tag).split('|')[0]
/** A change as it reads in the file and in its export alike: a move is a deletion or an insertion, and a missing date is written as zero. */
const sameChange = tag => changeOf(tag).replace(/\|(?:undefined|(?:1970|0000)-[^|]*)$/, '|').replace(/(T\d\d:\d\d:\d\d)[^|]*$/, '$1')
/** How many separate stretches of a paragraph stand in `change`. */
function stretches(paragraph, change) {
  const inside = runsOf(paragraph).filter(run => run.tags && !run.beside).map(run => run.tags.some(tag => sameChange(tag) === change))
  return inside.filter((is, i) => is && !inside[i - 1]).length
}
const OWN_CHANGES = /<w:pPrChange [^]*<\/w:pPrChange>/
const endMarks = properties => properties.replace(OWN_CHANGES, '').match(/<w:rPr>(?:\s*<w:(?:ins|del|moveFrom|moveTo) [^>]*(?:\/>|><\/w:(?:ins|del|moveFrom|moveTo)>))+/)?.[0].match(/<w:(?:ins|del|moveFrom|moveTo) [^>]*>/g) || []

/** Adds what the paragraph ends say to `taken`, as [bookmark, [whether a table follows, [change tag, stretches of it in the paragraph], ...]]. */
function markEnds(xml, token, taken) {
  const edits = []
  for (const [start, end, table] of paragraphs(xml)) {
    const tags = endMarks(xml.slice(tagEnd(xml, start), propertiesEnd(xml, start, 'w:pPr')))
    if (!tags.length || !table && new Set(tags.map(kindOf)).size < 2) continue
    const name = END + token + '_' + taken.length + '_is', id = END_ID + taken.length
    taken.push([name, [table, ...tags.map(tag => [tag, stretches(xml.slice(start, end), sameChange(tag))])]])
    edits.push([end, end, '<w:bookmarkStart w:id="' + id + '" w:name="' + name + '"/><w:bookmarkEnd w:id="' + id + '"/>'])
  }
  return applied(xml, edits)
}
/** The changes in the text itself, those at paragraph ends left out. */
const changesIn = xml => new Set([...xml.replace(/<w:rPr>(?:(?!<\/w:rPr>)[^])*<\/w:rPr>/g, '').matchAll(TRACKED_TAG)].filter(([tag]) => tag[1] !== '/').map(([tag]) => sameChange(tag)))

/**
 * The end of the paragraph a paragraph end's bookmark stands for. One the engine renamed when the revision view was switched
 * (an AI read) can have slid over a deleted paragraph end to the start of the next paragraph: it stands for the one before.
 */
function endOfMark(xml, at, renamed) {
  const end = xml.indexOf('</w:p>', at)
  if (!renamed) return end
  const start = lastStart(xml, at, 'w:p'), before = start < 0 ? null : xml.slice(0, start).match(/<\/w:p>\s*$/)
  if (!before || !OPENING.test(xml.slice(propertiesEnd(xml, start, 'w:pPr'), at))) return end
  return start - before[0].length
}
/** Nothing but tags without content: the start of a change, the edge of a bookmark, comment or move range, a proofing mark. */
const OPENING = /^(?:\s|<\/?w:(?:ins|del|moveFrom|moveTo)(?:\s[^>]*[^/])?>|<w:(?:bookmark|commentRange|moveFromRange|moveToRange)(?:Start|End)\s[^>]*\/>|<w:proofErr\s[^>]*\/>)*$/
/** `changes`: those the opened file had in its text. With none of them left, all have been accepted or rejected. */
function restoreEnds(xml, taken, changes) {
  const { marks, edits } = keptMarks(xml, END, taken), ends = new Map(marks.map(([at, said, renamed]) => [endOfMark(xml, at, renamed), said]))
  let id = REVISION_ID + 9000000
  if (!ends.size) return applied(xml, edits)
  const left = changesIn(xml), open = !changes.size || [...changes].some(change => left.has(change))
  for (const [start, end, table] of paragraphs(xml)) {
    const [before, ...said] = ends.get(end) || []
    if (!said.length || before && !table) continue
    const inside = tagEnd(xml, start), after = propertiesEnd(xml, start, 'w:pPr'), properties = after > inside ? xml.slice(inside, after) : ''
    const there = endMarks(properties).map(kindOf), paragraph = xml.slice(start, end)
    // Elsewhere than before a table the engine keeps the deletion, so an empty paragraph without it has had it rejected.
    const back = said.filter(([tag, count]) => !there.includes(kindOf(tag)) && (count ? stretches(paragraph, sameChange(tag)) >= count : open && (before || there.includes('del'))))
      .map(([tag]) => tag.replace(/ w:id="[^"]*"/, () => ' w:id="' + id++ + '"').replace(/\/?>$/, '/>')).join('')
    if (!back) continue
    // Schema order: in the paragraph's properties rPr, sectPr, pPrChange; in rPr an insertion, a deletion, the rest.
    // The engine writes its rPr after pPrChange; a second one before it would make the file invalid.
    const own = properties.replace(OWN_CHANGES, part => GONE.repeat(part.length)), rPr = own.indexOf('<w:rPr>'), none = own.indexOf('<w:rPr/>')
    if (!/^<w:pPr>/.test(properties)) edits.push([inside, after, '<w:pPr><w:rPr>' + back + '</w:rPr></w:pPr>'])
    else if (rPr >= 0) {
      const first = inside + rPr + 7, at = first + (/^<w:ins /.test(back) ? 0 : (own.slice(rPr + 7).match(/^\s*<w:ins [^>]*(?:\/>|><\/w:ins>)/)?.[0].length || 0))
      edits.push([at, at, back])
    } else {
      const at = inside + (none >= 0 ? none : own.search(new RegExp('<w:sectPr[\\s/>]|' + GONE + '|</w:pPr>$')))
      edits.push([at, at + (none >= 0 ? 8 : 0), '<w:rPr>' + back + '</w:rPr>'])
    }
  }
  return applied(xml, edits.sort((a, b) => a[0] - b[0]))
}

// ---- insertions deleted again, at the end of a paragraph

const FILL = '\u2063'
/** Puts an invisible character after such text, deleted by the same change: with nothing after it the insertion is lost. */
function fillEnds(xml) {
  if (xml.includes(FILL)) return xml
  const open = [], paragraphs = [], edits = []
  let id = REVISION_ID + 11000000
  for (const m of xml.matchAll(new RegExp(TRACKED_TAG.source + '|<w:p(?: [^>]*)?>|</w:p>|<w:(?:t|delText|tab|br|cr|sym|noBreakHyphen|softHyphen|fldChar|footnoteReference|endnoteReference)(?=[ />])|<wp:inline(?=[ >])', 'g'))) {
    const [tag] = m
    if (/^<w:p[ >]/.test(tag)) { if (!tag.endsWith('/>')) paragraphs.push({ from: open.length, last: [] }) }
    else if (tag === '</w:p>') {
      const last = paragraphs.pop()?.last || [], deletion = last.findLast(change => kindOf(change) === 'del')
      if (!deletion || last.every(change => kindOf(change) === 'del')) continue
      const name = deletion.slice(1, deletion.indexOf(' '))
      // After it, a paragraph end's bookmark (markEnds) stays outside the deletion: inside one it is lost when the
      // revision view is switched, as an AI read does.
      const mark = xml.slice(0, m.index).match(new RegExp('<w:bookmarkStart w:id="\\d+" w:name="' + END + '[^"]*"/><w:bookmarkEnd w:id="\\d+"/>$'))
      const at = mark ? m.index - mark[0].length : m.index
      edits.push([at, at, deletion.replace(/ w:id="[^"]*"/, () => ' w:id="' + id++ + '"') + '<w:r><w:delText>' + FILL + '</w:delText></w:r></' + name + '>'])
    } else if (new RegExp('^</?w:' + TRACKED + '[ >]').test(tag)) { if (tag[1] === '/') open.pop(); else open.push(tag) }
    else if (paragraphs.length) paragraphs.at(-1).last = open.slice(paragraphs.at(-1).from)
  }
  return applied(xml, edits)
}
const dropFill = xml => withoutEmptied(withoutEmptyRuns(xml.replaceAll(FILL, GONE)))

// ---- notes

function splitNoteRuns(xml) {
  const edits = []
  for (const m of xml.matchAll(/<w:(?:footnote|endnote)Reference\s[^>]*\/>/g)) {
    if (/\sw:customMarkFollows="(?:1|true|on)"/.test(m[0])) continue
    const run = lastStart(xml, m.index, 'w:r'), next = m.index + m[0].length
    if (run < 0 || elementEnd(xml, run, 'w:r') < next || /^\s*<\/w:r>/.test(xml.slice(next, next + 500))) continue
    const open = xml.slice(run, propertiesEnd(xml, run, 'w:rPr'))
    edits.push([next, next, '</w:r>' + open])
  }
  return applied(xml, edits)
}

const SPECIAL_CONTROL = /<(w:docPartObj|w:docPartList|w:comboBox|w:dropDownList|w:picture|w14:checkbox|w15:repeatingSection|w15:repeatingSectionItem)(?=[\s/>])/
function plainNoteControls(xml) {
  const edits = []
  for (const m of xml.matchAll(/<w:sdtPr>/g)) {
    const end = elementEnd(xml, m.index, 'w:sdtPr')
    if (end < 0) return xml
    const paragraphs = /^\s*(?:<w:sdtEndPr>.*?<\/w:sdtEndPr>|<w:sdtEndPr\/>)?\s*<w:sdtContent>\s*<w:(?:p|tbl|sdt)[\s>]/s.test(xml.slice(end, end + 4000))
    const special = paragraphs && xml.slice(m.index, end).match(SPECIAL_CONTROL)
    if (special) edits.push([m.index + special.index, elementEnd(xml, m.index + special.index, special[1]), ''])
  }
  return applied(xml, edits)
}

// ---- headers

function closeFloatingTable(xml) {
  const tail = xml.match(/<\/w:tbl>\s*(<\/w:(?:hdr|ftr)>\s*)$/)
  if (!tail) return xml
  let at = -1, end = 0
  for (let m, tags = /<w:tbl>/g; (m = tags.exec(xml)); tags.lastIndex = end) {
    at = m.index
    if ((end = elementEnd(xml, at, 'w:tbl')) < 0) return xml
  }
  const properties = at < 0 ? '' : xml.slice(at, xml.indexOf('</w:tblPr>', at))
  const insert = xml.length - tail[1].length
  return /<w:tblpPr[\s/]/.test(properties) ? xml.slice(0, insert) + '<w:p/>' + xml.slice(insert) : xml
}

// ---- revisions

function gatherDeletedText(xml) {
  const edits = []
  for (const m of xml.matchAll(/<\/w:del>/g)) {
    let at = m.index + m[0].length, end = at
    while (/^\s*<w:r[\s>]/.test(xml.slice(end, end + 200))) {
      const next = elementEnd(xml, end, 'w:r'), run = next < 0 ? '' : xml.slice(end, next)
      if (!/<w:delText[\s>]/.test(run) || /<w:t[\s>]/.test(run)) break
      end = next
    }
    if (end > at) edits.push([m.index, at, ''], [end, end, '</w:del>'])
  }
  return applied(xml, edits)
}

const TRACKED = '(?:ins|del|moveFrom|moveTo)'
const TRACKED_TAG = new RegExp('<w:' + TRACKED + ' [^>]*[^/]>|</w:' + TRACKED + '>', 'g')
/** Whether the run starting at `run` stands inside a tracked insertion, deletion or move. */
function isTracked(xml, run) {
  let depth = 0
  for (const [tag] of xml.slice(lastStart(xml, run, 'w:p'), run).matchAll(TRACKED_TAG)) depth += tag[1] === '/' ? -1 : 1
  return depth > 0
}
/** Drops the changes left around nothing by edits that put GONE there; an empty one of the file's own marks a paragraph's end. */
function withoutEmptied(xml) {
  const empty = new RegExp('<w:(' + TRACKED.slice(3, -1) + ') [^>]*[^/]>' + GONE + '+</w:\\1>', 'g')
  for (let next; (next = xml.replace(empty, GONE)) !== xml;) xml = next
  return xml.replaceAll(GONE, '')
}
const withoutEmptyRuns = xml => xml.replace(new RegExp('<w:r(?: [^>]*)?>(?:<w:rPr/>|<w:rPr>(?:(?!</w:rPr>)[^])*</w:rPr>)?<w:(t|delText)(?: [^>]*)?>' + GONE + '+</w:\\1></w:r>', 'g'), GONE)
const escaped = text => String(text).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;')
/** A run's own text as deleted text; the text of a box it holds stays. */
const asDeleted = run => run.split(/(<mc:AlternateContent>[^]*<\/mc:AlternateContent>|<w:pict[ >][^]*<\/w:pict>)/)
  .map((part, i) => i % 2 ? part : part.replace(/<(\/?)w:t(?=[ >])/g, '<$1w:delText').replace(/<(\/?)w:instrText(?=[ >])/g, '<$1w:delInstrText')).join('')

/** Puts back the changes the export left out at the places the engine marked, and removes the marks. */
function restoreRevisions(xml, marks) {
  const edits = []
  let id = REVISION_ID
  const done = new Set()
  for (const { name, changes } of marks) {
    // A bookmark over several paragraphs is written with a start in the first and another start and the end in the last.
    const starts = [...xml.matchAll(new RegExp('<w:bookmarkStart\\s[^>]*w:name="' + name + '"[^>]*/>', 'g'))]
    if (!starts.length) continue
    const ids = starts.map(([tag]) => attr(tag, 'w:id')), from = starts[0].index + starts[0][0].length
    const ends = [...xml.matchAll(new RegExp('<w:bookmarkEnd\\s[^>]*w:id="(?:' + ids.join('|') + ')"[^>]*/>', 'g'))].filter(m => m.index >= from)
    for (const { index, 0: tag } of [...starts, ...ends]) edits.push([index, index + tag.length, ''])
    if (!ends.length) continue
    const to = ends.at(-1).index
    const open = changes.map(c => '<w:' + (c.type === 'Delete' ? 'del' : 'ins') + ' w:id="#" w:author="' + escaped(c.author) + '"' + (c.date ? ' w:date="' + c.date + '"' : '') + '>')
    const close = changes.map(c => '</w:' + (c.type === 'Delete' ? 'del' : 'ins') + '>').reverse().join('')
    const deleted = changes.some(c => c.type === 'Delete'), runs = /<w:r(?=[ >])/g
    runs.lastIndex = from
    for (let m; (m = runs.exec(xml)) && m.index < to;) {
      const next = elementEnd(xml, m.index, 'w:r')
      if (next < 0 || next > to) break
      runs.lastIndex = next
      if (done.has(m.index) || isTracked(xml, m.index)) continue
      done.add(m.index)
      const run = xml.slice(m.index, next)
      edits.push([m.index, next, open.map(tag => tag.replace('#', id++)).join('') + (deleted ? asDeleted(run) : run) + close])
    }
  }
  return applied(xml, edits.sort((a, b) => a[0] - b[0]))
}

// Not U+2060 or U+2061: a three-way merge marks its own changes with those. office_thread.js never shows these two.
const OTHER_AUTHOR = '\u2062'
/** Tells a change from the one it stands in when both have the same author. */
function nameNestedAuthors(xml) {
  const open = [], edits = []
  for (const m of xml.matchAll(TRACKED_TAG)) {
    if (m[0][1] === '/') { open.pop(); continue }
    const author = attr(m[0], 'w:author')
    if (author !== undefined && open.includes(author)) {
      const at = m.index + m[0].indexOf('w:author="') + 'w:author="'.length + author.length
      edits.push([at, at, OTHER_AUTHOR])
    }
    open.push(author)
  }
  return applied(xml, edits)
}

/**
 * Tells an insertion at the start of a paragraph from one by the same author at the end of the paragraph before:
 * the engine makes one of the two, and the paragraph break between them would count as inserted too.
 */
function nameNeighbourAuthors(xml) {
  const edits = []
  let renamed = -1
  for (const m of xml.matchAll(/<\/w:ins>(?:\s|<w:(?:bookmark|commentRange)(?:Start|End) [^>]*\/>)*<\/w:p>\s*(?=<w:p[ >])/g)) {
    const before = lastStart(xml, m.index, 'w:ins'), paragraph = lastStart(xml, m.index, 'w:p'), next = m.index + m[0].length
    if (/<w:(?:ins|moveTo) /.test(xml.slice(paragraph, propertiesEnd(xml, paragraph, 'w:pPr')))) continue
    const first = propertiesEnd(xml, next, 'w:pPr'), at = first + xml.slice(first, first + 2000).match(/^(?:\s|<w:(?:bookmark|commentRange)(?:Start|End) [^>]*\/>)*/)[0].length
    const tag = xml.startsWith('<w:ins ', at) ? xml.slice(at, tagEnd(xml, at)) : '', author = attr(tag, 'w:author')
    if (author === undefined || before === renamed || author !== attr(xml.slice(before, tagEnd(xml, before)), 'w:author')) continue
    const end = at + tag.indexOf('w:author="') + 'w:author="'.length + author.length
    edits.push([end, end, OTHER_AUTHOR])
    renamed = at
  }
  return applied(xml, edits)
}

/** The change a tag records: a move is a deletion here and an insertion there. */
const changeOf = tag => [/^<w:(?:del|moveFrom)[\s>]/.test(tag) ? 'del' : 'ins', attr(tag, 'w:author'), attr(tag, 'w:date')].join('|')
/**
 * The runs of a part and the ends of its paragraphs, in order, each with the changes it stands in. `beside` names
 * what the engine ties to a place in the text without a character of its own: a floating object, a note's own number.
 */
function runsOf(xml) {
  const found = [], open = [], tags = new RegExp(TRACKED_TAG.source + '|<w:r(?=[ >])|<w:pPr>|</w:p>', 'g')
  let mark = []
  for (let m; (m = tags.exec(xml));) {
    if (m[0] === '</w:p>') { found.push({ paragraph: true, changes: mark }); mark = []; continue }
    if (m[0] !== '<w:r' && m[0] !== '<w:pPr>') { if (m[0][1] === '/') open.pop(); else open.push(m[0]); continue }
    const name = m[0] === '<w:r' ? 'w:r' : 'w:pPr', end = elementEnd(xml, m.index, name)
    if (end < 0) return []
    tags.lastIndex = end
    const inside = xml.slice(m.index, end)
    if (name === 'w:pPr') { mark = [...inside.replace(/<w:pPrChange [^]*<\/w:pPrChange>/, '').matchAll(/<w:(?:ins|del|moveFrom|moveTo) [^>]*>/g)].map(([tag]) => changeOf(tag)); continue }
    const objects = inside.replace(/<w:rPr>[^]*?<\/w:rPr>/, '').replace(/^<w:r[^>]*>|<\/w:r>$/g, '')
    const rest = objects.replace(/<mc:AlternateContent>[^]*<\/mc:AlternateContent>|<w:drawing>[^]*<\/w:drawing>|<w:pict[ >][^]*<\/w:pict>|<w:(?:foot|end)noteRef\/>/, '')
    const floating = /<wp:anchor[ >]/.test(objects) || /^\s*<w:pict[ >]/.test(objects) && !/<wp:inline[ >]/.test(objects)
    const beside = /\S/.test(rest) ? '' : floating ? 'object ' + (attr(objects.match(/<wp:docPr\s[^>]*>/)?.[0] || '', 'name') || '') : /<w:(?:foot|end)noteRef\/>/.test(objects) ? 'number' : ''
    if (beside || /\S/.test(objects)) found.push({ at: m.index, end, tags: [...open], changes: open.map(changeOf), beside })
  }
  return found
}
const noneBeside = (from = []) => Object.fromEntries(['changes', 'holding', 'outside', 'inside'].map(key => [key, new Set(from.flatMap(b => [...b[key]]))]))
/** What a file says about such objects: the changes in it, those that hold one, and the objects outside and inside changes. */
function besideOf(xml, into) {
  for (const { changes, beside } of runsOf(xml)) {
    for (const change of changes) (beside ? into.holding : into.changes).add(change)
    if (beside) (changes.length ? into.inside : into.outside).add(beside)
  }
}
/** Takes such objects out of changes they only stand beside. */
function releaseNeighbours(xml, { changes, holding, outside, inside }) {
  const runs = runsOf(xml), edits = []
  let id = REVISION_ID + 5000000
  runs.forEach(({ at, end, tags, changes: around, beside }, i) => {
    if (!beside || !around.length) return
    const known = outside.has(beside) || inside.has(beside), loose = outside.has(beside) && !inside.has(beside)
    const reaches = (step, change) => {
      let j = i + step
      while (runs[j]?.beside) j += step
      return !!runs[j]?.changes.includes(change)
    }
    const leaves = change => changes.has(change) ? !holding.has(change) || loose : known && !(reaches(-1, change) && reaches(1, change))
    const kept = tags.filter((_, k) => !leaves(around[k]))
    if (kept.length === tags.length) return
    const close = list => list.map(tag => '</' + tag.slice(1, tag.indexOf(' ')) + '>').reverse().join('')
    const open = list => list.map(tag => tag.replace(/ w:id="[^"]*"/, () => ' w:id="' + id++ + '"')).join('')
    edits.push([at, end, GONE + close(tags) + open(kept) + xml.slice(at, end) + close(kept) + open(tags) + GONE])
  })
  return withoutEmptied(applied(xml, edits))
}

const OF_NUMBER = '\u2064'
/** Moves a note's own number out in front of the changes it stands in; their author's name tells they had it. */
function freeNumbers(xml) {
  const open = [], edits = []
  for (const m of xml.matchAll(new RegExp(TRACKED_TAG.source + '|<w:(?:foot|end)noteRef/>', 'g'))) {
    if (m[0][1] === '/') { open.pop(); continue }
    if (!m[0].includes('noteRef/>')) { open.push(m); continue }
    if (!open.length) continue
    const run = lastStart(xml, m.index, 'w:r'), end = run < 0 ? -1 : elementEnd(xml, run, 'w:r')
    if (end < m.index || run < open.at(-1).index) return xml
    const from = propertiesEnd(xml, run, 'w:rPr'), head = xml.slice(run, from), before = xml.slice(from, m.index), after = xml.slice(m.index + m[0].length, end - 6)
    const part = inner => inner && head + inner + '</w:r>'
    const close = open.map(([tag]) => '</' + tag.slice(1, tag.indexOf(' ')) + '>').reverse().join('')
    edits.push([run, end, GONE + part(before) + close + part(m[0]) + open.map(([tag]) => tag.replace(/( w:author="[^"]*)"/, '$1' + OF_NUMBER + '"')).join('') + part(after) + GONE])
  }
  if (!edits.length) return xml
  // A number tracked on its own, right before the same changes by the same authors, is told by those.
  const tag = '<w:' + TRACKED + ' [^>]*[^/]>', who = tag => tag.slice(0, tag.indexOf(' ')) + attr(tag, 'w:author')
  return withoutEmptied(applied(xml, edits).replace(new RegExp('((?:' + tag + ')+)' + GONE + '(?:</w:' + TRACKED + '>)+((?:' + tag + ')+)', 'g'), (all, own, next) => {
    const from = own.match(/<[^>]*>/g), to = next.match(/<[^>]*>/g)
    if (from.length > to.length || from.some((tag, k) => who(tag) !== who(to[k]) + OF_NUMBER)) return all
    return to.map((tag, k) => k < from.length ? tag.replace(/( w:author="[^"]*)"/, '$1' + OF_NUMBER + '"') : tag).join('')
  }))
}
/** Puts the numbers back into those changes, where they are still there. */
function returnNumbers(xml) {
  const edits = [], tags = new RegExp('^(?:<w:(?:ins|del|moveFrom|moveTo) [^>]*w:author="[^"]*' + OF_NUMBER + '"[^>]*>)+')
  let id = REVISION_ID + 7000000
  for (const m of xml.matchAll(/<w:(?:foot|end)noteRef\/>/g)) {
    const run = lastStart(xml, m.index, 'w:r'), end = run < 0 ? -1 : elementEnd(xml, run, 'w:r'), paragraph = xml.indexOf('</w:p>', end)
    const first = end < 0 ? -1 : xml.slice(end, paragraph).search(new RegExp('<w:' + TRACKED + ' [^>]*' + OF_NUMBER + '"'))
    if (first < 0 || isTracked(xml, run)) continue
    const open = xml.slice(end + first, paragraph).match(tags)?.[0].match(/<[^>]*>/g)
    if (!open) continue
    edits.push([run, run, open.map(tag => tag.replace(/ w:id="[^"]*"/, () => ' w:id="' + id++ + '"')).join('')],
      [end, end, open.map(tag => '</' + tag.slice(1, tag.indexOf(' ')) + '>').reverse().join('')])
  }
  return applied(xml, edits).replaceAll(OF_NUMBER + '"', '"')
}

const BETWEEN = '(?:\\s|<w:(?:ins|del|moveFrom|moveTo) [^>]*[^/]>|</w:(?:ins|del|moveFrom|moveTo)>|<w:(?:bookmark|commentRange)(?:Start|End) [^>]*/>)*'
const LEFT = new RegExp(ZWSP + '</w:(?:t|delText)>\\s*</w:r>' + BETWEEN + '$')
const RIGHT = new RegExp('^' + BETWEEN + '<w:r(?: [^>]*)?>\\s*(?:<w:rPr/>|<w:rPr>(?:(?!</w:rPr>)[^])*</w:rPr>)?<w:(?:t|delText)(?: [^>]*)?>' + ZWSP)

/** Floating pictures: whether each is inserted or deleted text, and where a U+200B stands right beside it. */
function floatingPictures(xml) {
  const found = []
  for (const { index: at } of xml.matchAll(FLOATING)) {
    const run = lastStart(xml, at, 'w:r'), end = run < 0 ? -1 : elementEnd(xml, run, 'w:r')
    if (end < at || !xml.slice(at, end).includes('<pic:pic')) continue
    const paragraph = lastStart(xml, run, 'w:p')
    const left = xml.slice(Math.max(paragraph, run - 2000), run).match(LEFT)
    const right = xml.slice(end, end + 4000).match(RIGHT)
    found.push({ tracked: isTracked(xml, run), left: left ? run - left[0].length : -1, right: right ? end + right[0].length - 1 : -1 })
  }
  return found
}

/** `known`: the opened file already had such marks, so only sure ones go — a pair around a still tracked picture. */
function dropPictureMarks(xml, known) {
  if (!xml.includes(ZWSP)) return xml
  const at = new Set()
  for (const { tracked, left, right } of floatingPictures(xml)) {
    if (known && !(tracked && left >= 0 && right >= 0)) continue
    if (left >= 0) at.add(left)
    if (right >= 0) at.add(right)
  }
  if (!at.size) return xml
  return withoutEmptied(withoutEmptyRuns(applied(xml, [...at].sort((a, b) => a - b).map(i => [i, i + 1, GONE])))
    .replace(new RegExp('<w:(t|delText)(?: [^>]*)?>([^<]*' + GONE + '[^<]*)', 'g'), '<w:$1 xml:space="preserve">$2'))
}

// ---- compatibility mode

const MODE = /<w:compatSetting(?=\s)(?=[^>]*\sw:name="compatibilityMode")[^>]*\/>/g
/** The settings that name an older Word's mode; '' for none, or for a current one. */
function olderMode(settings) {
  const tags = settings.match(MODE) || [], mode = Math.max(0, ...tags.map(tag => +attr(tag, 'w:val') || 0))
  return mode && mode <= 14 ? tags.join('') : ''
}
function restoreMode(settings, mode) {
  let first = true
  return settings.replace(MODE, () => { const tag = first ? mode : ''; first = false; return tag })
}

/** Margins mirrored on facing pages: the engine can leave the setting out. Written where Word has it. */
const MIRROR = 'w:mirrorMargins'
const withMirror = settings => on(settings, MIRROR) ? settings : settings.replace(new RegExp('<' + MIRROR + '\\s[^>]*/>'), '')
  .replace(/<w:settings[^>]*>(?:\s*<w:(?:writeProtection|view|zoom|removePersonalInformation|removeDateAndTime|doNotDisplayPageBoundaries|displayBackgroundShape|printPostScriptOverText|printFractionalCharacterWidth|printFormsData|embedTrueTypeFonts|embedSystemFonts|saveSubsetFonts|saveFormsData)(?:\s[^>]*)?\/>)*/, start => start + '<' + MIRROR + '/>')

// ---- the two directions

const asBytes = bytes => bytes instanceof Uint8Array && bytes.constructor === Uint8Array ? bytes
  : ArrayBuffer.isView(bytes) ? new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength) : new Uint8Array(bytes)
const isPackage = b => b?.length > 22 && b[0] === 0x50 && b[1] === 0x4b
const editable = xml => typeof xml === 'string' && xml.includes('<w:') && !xml.includes('<!--') && !xml.includes('<![CDATA[')
/** Relationship id -> target of one part of word/; `type` narrows it to headers and footers. */
async function targetsOf(bytes, part, type = /./) {
  const rels = await readZipEntryText(bytes, part.replace(/^word\//, 'word/_rels/') + '.rels'), found = new Map()
  if (typeof rels !== 'string') return found
  for (const [rel] of rels.matchAll(/<Relationship\s[^>]*>/g)) {
    const target = attr(rel, 'Target')
    if (target && type.test(attr(rel, 'Type') || '')) found.set(attr(rel, 'Id'), target.startsWith('/') ? target.slice(1) : 'word/' + target)
  }
  return found
}
const HEADERS = /\/(?:header|footer)$/, SETTINGS = /\/settings$/
/** The settings part as [name, text]; [] when there is none to read. */
async function settingsOf(bytes, read = name => readZipEntryText(bytes, name)) {
  const [name] = (await targetsOf(bytes, DOCUMENT, SETTINGS)).values(), xml = name && await read(name)
  return editable(xml) ? [name, xml] : []
}
/** The blank first-page headers and footers `xml` now points to, made parts of the file. */
async function addBlanks(bytes, xml) {
  const rels = 'word/_rels/document.xml.rels', space = attr(xml.match(/<w:document\s[^>]*>/)[0], 'xmlns:w')
  for (const [kind, root] of [['header', 'hdr'], ['footer', 'ftr']]) {
    if (!xml.includes('"' + BLANK + kind + '"')) continue
    const listed = await readZipEntryText(bytes, rels), type = [...listed.matchAll(/ Type="([^"]*)"/g)].map(m => m[1]).find(name => name.endsWith('/' + kind))
    bytes = addZipPart(bytes, 'word/' + BLANK + kind + '.xml', '<w:' + root + ' xmlns:w="' + space + '"><w:p/></w:' + root + '>')
    bytes = await rewritten(bytes, rels, listed, x => x.replace('</Relationships>', '<Relationship Id="' + BLANK + kind + '" Type="' + type + '" Target="' + BLANK + kind + '.xml"/></Relationships>'))
  }
  return bytes
}
const rewritten = async (bytes, name, xml, change, changed) => {
  const next = change(xml)
  if (next === xml) return bytes
  changed?.add(name)
  const made = await rewriteZipPart(bytes, name, () => next)
  if (made === bytes) throw Error('Not rewritten: ' + name)
  return made
}

/**
 * Before opening: { bytes, state }. `bytes` is the input itself when nothing needs rewording; `state` is what
 * restoreFromEngine needs for this document's exports (null = nothing to put back).
 */
export async function shapeForEngine(source) {
  try {
    let bytes = asBytes(source)
    if (!isPackage(bytes)) return { bytes: source, state: null }
    const given = bytes
    const xml = await readZipEntryText(bytes, DOCUMENT)
    if (!editable(xml)) {
      const looks = await looksOf(bytes)
      return { bytes: source, state: worthWatching(looks) ? { ...NOTHING(), shapes: { looks, bends: new Map() } } : null }
    }
    const headers = await targetsOf(bytes, DOCUMENT, HEADERS), text = new Map(), done = new Map()
    const sections = [], frames = [], ends = [], looks = [], bends = new Map()
    let changes = new Set()
    let pictures = 0, known = false, elsewhere = false, tables = xml.includes('</w:tbl>'), mode = '', nested = false, numbers = false, filled = false
    const beside = noneBeside()
    const count = part => {
      for (const p of floatingPictures(part)) { if (p.tracked) pictures++; if (p.left >= 0 || p.right >= 0) known = true }
      besideOf(part, beside)
    }
    const named = part => {
      const next = part.includes(OTHER_AUTHOR) ? part : nameNestedAuthors(nameNeighbourAuthors(part))
      if (next !== part) nested = true
      const full = fillEnds(next)
      if (full !== next) filled = true
      return full
    }
    for (const [id, name] of headers) {
      if (!done.has(name)) {
        const part = await readZipEntryText(bytes, name)
        done.set(name, editable(part) ? visible(part, /r:(?:embed|id)=/.test(part) ? await targetsOf(bytes, name) : new Map()) : '')
        looks.push(...looksIn(part, false))
        if (editable(part)) {
          count(part)
          bendsOf(part, bends)
          elsewhere ||= TRACKS.test(part)
          tables ||= part.includes('</w:tbl>')
          bytes = await rewritten(bytes, name, part, x => named(closeFloatingTable(positiveGradients(dropCopiedGoBacks(x)))))
        }
      }
      text.set(id, done.get(name))
    }
    looks.push(...boxesOf(xml, true))
    bendsOf(xml, bends)
    const shapes = worthWatching(looks) ? { looks, bends } : null
    const formatted = xml.includes('<w:pPrChange'), signs = hasOwnMarks(xml)
    let next = positiveGradients(dropCopiedGoBacks(xml))
    if (PAGE_BREAK.test(next) && NO_BREAK_BEFORE.test(next)) next = keepPageBreaks(next, await readZipEntryText(bytes, 'word/styles.xml'))
    if (/<w:(?:footnote|endnote)Reference\s/.test(next)) {
      next = splitNoteRuns(next)
      for (const name of ['word/footnotes.xml', 'word/endnotes.xml']) {
        const notes = await readZipEntryText(bytes, name)
        if (notes === MISSING_PART || !editable(notes)) continue
        const freed = notes.includes(OF_NUMBER) ? notes : freeNumbers(notes)
        numbers ||= freed !== notes
        besideOf(freed, beside)
        elsewhere ||= TRACKS.test(notes)
        bytes = await rewritten(bytes, name, notes, () => named(dropMarks(plainNoteControls(dropCopiedGoBacks(freed)), xml, name.slice(5, -5))))
      }
    }
    if (/<w:delText[\s>]/.test(next)) next = gatherDeletedText(next)
    next = shapeFrames(next, elsewhere, Math.random().toString(36).slice(2, 10), frames)
    next = markEnds(next, Math.random().toString(36).slice(2, 10), ends)
    if (ends.length) changes = changesIn(next)
    if (next.includes('<w:sectPr')) next = shapeSections(next, text, Math.random().toString(36).slice(2, 10), sections)
    count(next)
    next = restoreSigns(named(next))
    bytes = await rewritten(bytes, DOCUMENT, xml, () => next)
    if (next.includes(BLANK)) bytes = await addBlanks(bytes, next)
    const [name, settings] = await settingsOf(bytes), mirror = !!name && on(settings, MIRROR)
    if (tables && name && (mode = olderMode(settings))) bytes = await rewritten(bytes, name, settings, s => s.replace(MODE, ''))
    return { bytes: bytes === given ? source : bytes, state: sections.length || frames.length || ends.length || pictures || formatted || mode || mirror || nested || numbers || filled || signs || beside.outside.size || shapes ? { sections, frames, ends, changes, pictures, known, formatted, mode, mirror: mirror && {}, nested, numbers, filled, signs, beside, shapes } : null }
  } catch (error) {
    console.warn('[docx-shape] opened as is:', error)
    return { bytes: source, state: null }
  }
}

const STORIES = /\/(?:header|footer|footnotes|endnotes)$/
const storiesOf = async (bytes, type) => [DOCUMENT, ...new Set((await targetsOf(bytes, DOCUMENT, type)).values())]
/** Whether a file holds tracked paragraph formatting, next to which the engine's export can leave out other changes, and tracked formatting of text. */
async function trackedFormats(source) {
  const found = { paragraphs: false, text: false }
  try {
    const bytes = asBytes(source)
    if (!isPackage(bytes) || await readZipEntryText(bytes, DOCUMENT) === MISSING_PART) return found
    for (const name of await storiesOf(bytes, STORIES)) {
      const xml = await readZipEntryText(bytes, name)
      if (typeof xml !== 'string') continue
      found.paragraphs ||= xml.includes('<w:pPrChange')
      found.text ||= xml.includes('<w:rPrChange')
    }
  } catch (error) { console.warn('[docx-shape] not checked for tracked formatting:', error) }
  return found
}

/**
 * Of text formatted with changes recorded the engine writes the old font next to the new one in the run, the old one last,
 * and none in what it says the run had before: Word shows the old font, and the engine reads it again. So too the color,
 * the language and the East Asian layout, all of which it writes last. The old ones go where they belong. Only a run with
 * two is told apart from one that has no more than its own.
 */
const RECORDED = /<w:rPr>((?:(?!<\/w:rPr>|<w:rPrChange[ >])[^])*)(<w:rPrChange\s[^>]*>)(?:<w:rPr>(<w:rStyle\s[^>]*\/>)?|(?:<w:rPr\/>)?(?=<\/w:rPrChange>))/g
const placeOldFormats = xml => xml.replace(RECORDED, (all, own, change, style = '') => {
  const seen = new Set(), old = []
  const now = own.replace(/<w:(rFonts|color|lang|eastAsianLayout)\s[^>]*\/>/g, (format, name) => seen.has(name) ? (old.push(format), '') : (seen.add(name), format))
  return old.length ? '<w:rPr>' + now + change + '<w:rPr>' + style + old.join('') + (all.includes('<w:rPr>', 1) ? '' : '</w:rPr>') : all
})

/**
 * The export of a document opened from shapeForEngine's bytes, with its own section starts and without added marks.
 * `revisions`: the places the export marked where it may have left a tracked change out. `changed` gets the names of the
 * parts rewritten. `opening`: this is the export made right after opening; it shows what the engine changes by itself.
 * Throws when the added marks cannot all be taken out.
 */
export async function restoreFromEngine(exported, state, revisions = [], changed = new Set(), opening = false) {
  const all = revisions.length || state?.pictures || state?.nested || state?.numbers || state?.filled || state?.recorded || state?.beside.outside.size
  const laidOut = state?.sections.some(([, was]) => opening || was.marked || was.seen), mirror = opening || state?.mirror?.lost ? state?.mirror : null
  if (!all && !laidOut && !mirror && !state?.frames.length && !state?.ends.length && !state?.mode && !state?.signs) return exported
  let bytes = asBytes(exported)
  if (!isPackage(bytes)) return exported
  // A part that cannot be read may hold our marks.
  const read = async name => {
    const xml = await readZipEntryText(bytes, name)
    if (xml === null) throw Error('Not read: ' + name)
    return xml
  }
  for (const name of [DOCUMENT, 'word/_rels/document.xml.rels']) await read(name)
  const change = (xml, name) => {
    let next = revisions.length ? restoreRevisions(xml, revisions) : xml
    if (state?.nested) next = next.replace(new RegExp('( w:author="[^"]*)' + OTHER_AUTHOR + '"', 'g'), '$1"')
    if (state?.filled && next.includes(FILL)) next = dropFill(next)
    if (state?.beside.outside.size && next.includes(' w:author="')) next = releaseNeighbours(next, state.beside)
    if (state?.numbers && next.includes(OF_NUMBER)) next = returnNumbers(next)
    if (state?.pictures) next = dropPictureMarks(next, state.known)
    if (state?.recorded) next = placeOldFormats(next)
    if (state?.signs) next = restoreSigns(dropDoubled(next))
    if (state?.frames.length) next = restoreFrames(next, state.frames)
    if (state?.ends.length) next = restoreEnds(next, state.ends, state.changes)
    return laidOut ? restoreSections(next, state.sections, opening && name === DOCUMENT) : next
  }
  for (const name of all ? await storiesOf(bytes, STORIES) : [DOCUMENT]) {
    const xml = await read(name)
    if (editable(xml)) bytes = await rewritten(bytes, name, xml, x => change(x, name), changed)
  }
  for (const kind of state?.signs ? ['footnote', 'endnote'] : []) {
    const marks = marksOf(await read(DOCUMENT), kind), part = 'word/' + kind + 's.xml', xml = marks.size && await read(part)
    if (editable(xml)) bytes = await rewritten(bytes, part, xml, notes => restoreMarks(notes, kind, marks), changed)
  }
  const [name, settings] = state?.mode || mirror ? await settingsOf(bytes, read) : []
  if (mirror && opening) mirror.lost = !!name && !on(settings, MIRROR)
  if (name) bytes = await rewritten(bytes, name, settings, s => { s = state.mode ? restoreMode(s, state.mode) : s; return mirror ? withMirror(s) : s }, changed)
  return bytes
}

/** The text boxes and WordArt of one part. A part with comments is not reworded, but looked at all the same. */
const looksIn = (xml, body) => typeof xml === 'string' && !xml.includes('<![CDATA[') ? boxesOf(withoutComments(xml), body) : []
/** The text boxes and WordArt of a whole file, as shapeForEngine collects them. */
async function looksOf(bytes) {
  const looks = []
  for (const name of await storiesOf(bytes, HEADERS)) {
    looks.push(...looksIn(await readZipEntryText(bytes, name), name === DOCUMENT))
  }
  return looks
}
/** Keeps with `shapes` what opening alone did to them, for the saves to come, and which bent words to bend again in them. */
async function noteTurned(shapes, baseline) {
  try {
    const opened = await looksOf(asBytes(baseline)), turned = turnedBoxes(shapes.looks, opened)
    if (turned.length) Object.assign(shapes, { turned, opened, bent: new Map([...shapes.bends].filter(([words, bend]) => bend && turned.some(t => t.art === words))) })
  } catch (error) { console.warn('[docx-shape] shapes not compared:', error) }
}

/** An export with the boxes back in front and the words bent again, where opening alone changed that. */
async function putShapesRight(bytes, { turned, opened, bent } = {}, changed) {
  if (!turned) return bytes
  const lifts = turned.some(t => t.lift)
  for (const name of bent.size ? await storiesOf(bytes, HEADERS) : lifts ? [DOCUMENT] : []) {
    const xml = await readZipEntryText(bytes, name)
    if (editable(xml)) bytes = await rewritten(bytes, name, xml, x => bendAgain(lifts && name === DOCUMENT ? liftBoxes(x, turned, opened) : x, bent), changed)
  }
  return bytes
}

/** Whether a save still shows its shapes the way opening left them. One that cannot be compared is not held back. */
async function showsTurned({ turned, opened } = {}, bytes) {
  try { return !!turned && stillTurned(turned, opened, await looksOf(asBytes(bytes))) } catch (error) { console.warn('[docx-shape] shapes not compared:', error) }
  return false
}

// ---- the relay

const FILES = { load_document: ['bytes'], compare_document: ['baseBytes'],
  build_comparison_document: ['baseBytes', 'revisedBytes'], build_merge_draft: ['baseBytes', 'otherBytes', 'mainBytes'] }

const NOTHING = () => ({ sections: [], frames: [], ends: [], changes: new Set(), pictures: 0, known: false, formatted: false, mode: '', mirror: false, nested: false, numbers: false, filled: false, signs: false, beside: noneBeside(), shapes: null })

/** The host's executor with both directions applied. Commands sent while a file is being reworded go after it, in order. */
export function withEngineShape({ executeCommand, dispose }) {
  let state = NOTHING(), waiting = null, closed = false
  const run = async (action, params, callOpts, opened) => {
    const previous = state, exporting = state
    if (opened) state = opened
    const send = marked => executeCommand(action, marked ? { ...params, revisionMarks: true } : params, callOpts)
    let result = await send(action === 'export_document' && exporting.formatted)
    if (opened && result?.success === false && !result.outcomeUnknown && state === opened) state = previous
    // The open-time baseline (dev-board#2775) is an export of the document just opened: put back what this load reworded.
    // A baseline that cannot be put back, or comes out broken, is dropped: the file still opens, the save checks without it.
    if (action === 'load_document' && result?.success && result.baselineBytes) {
      const { baselineBytes, baselineRevisionMarks, ...rest } = result, changed = new Set()
      try {
        let bytes = await restoreFromEngine(baselineBytes, opened || state, baselineRevisionMarks || [], changed, true)
        if (state.shapes) {
          await noteTurned(state.shapes, bytes)
          bytes = await putShapesRight(asBytes(bytes), state.shapes, changed)
        }
        const refusal = changed.size && await (await import('./docxSaveGuard.js')).recheckRewritten({ success: true, bytes: baselineBytes }, bytes, changed)
        if (!refusal) return { ...rest, baselineBytes: bytes }
        return { ...rest, baselineError: refusal.code || 'baseline restore failed' }
      } catch (error) {
        console.warn('[docx-shape] baseline not put back:', error)
        return { ...rest, baselineError: 'baseline restore failed' }
      }
    }
    if (action !== 'export_document' || !result?.success || !result.bytes) return result
    // Paragraph formatting tracked since the file was opened: known from the first export that holds it, asked for again.
    const tracked = await trackedFormats(result.bytes)
    exporting.recorded ||= tracked.text
    if (!exporting.formatted && tracked.paragraphs) {
      exporting.formatted = true
      if (closed) return executeCommand(action)
      result = await send(true)
      if (!result?.success || !result.bytes) return result
    }
    const { revisionMarks, ...rest } = result
    // The save was checked before this: what is rewritten here is checked again, and never sent out broken or with a mark.
    const changed = new Set()
    const guard = () => import('./docxSaveGuard.js')
    let bytes, refusal
    try {
      bytes = await restoreFromEngine(result.bytes, exporting, revisionMarks, changed)
      if (exporting.shapes?.turned) bytes = await putShapesRight(asBytes(bytes), exporting.shapes, changed)
      if (changed.size) refusal = await (await guard()).recheckRewritten(result, bytes, changed)
      if (!refusal && await showsTurned(exporting.shapes || undefined, bytes)) refusal = await (await guard()).refusedWithCopy({ ...result, bytes }, { checked: true })
    } catch (error) {
      console.warn('[docx-shape] not saved:', error)
      refusal = await (await guard()).refusedWithCopy(result, { checked: true })
    }
    return closed ? executeCommand(action) : refusal || (bytes === result.bytes && !revisionMarks ? result : { ...rest, bytes })
  }
  return {
    dispose(...args) { closed = true; return dispose(...args) },
    executeCommand(action, params = {}, callOpts) {
      const files = (FILES[action] || []).filter(key => params?.[key]?.byteLength || params?.[key]?.length)
      const blank = action === 'load_document' && !files.length && (params?.blank || params?.bytes !== undefined) ? NOTHING() : undefined
      if (!files.length && !waiting) return run(action, params, callOpts, blank)
      let result
      const turn = waiting = Promise.all([waiting, ...files.map(key => shapeForEngine(params[key]))]).then(([, ...shaped]) => {
        if (waiting === turn) waiting = null
        const next = { ...params }
        files.forEach((key, i) => { next[key] = shaped[i].bytes })
        const states = shaped.map(s => s.state).filter(Boolean)
        // A comparison against an older version keeps the open document, and so what its export needs.
        if (action === 'compare_document') states.push(state)
        result = run(action, files.length ? next : params, callOpts, files.length ? {
          sections: states.flatMap(s => s.sections), frames: states.flatMap(s => s.frames), ends: states.flatMap(s => s.ends), changes: new Set(states.flatMap(s => [...s.changes])), pictures: states.reduce((n, s) => n + s.pictures, 0), known: states.some(s => s.known), formatted: states.some(s => s.formatted),
          nested: states.some(s => s.nested), numbers: states.some(s => s.numbers), filled: states.some(s => s.filled), signs: states.some(s => s.signs), beside: noneBeside(states.map(s => s.beside)),
          ...(action === 'compare_document' ? { mode: state.mode, mirror: state.mirror } : { mode: states[0]?.mode || '', mirror: states[0]?.mirror || false }),
          shapes: action === 'compare_document' ? state.shapes : action === 'load_document' ? states[0]?.shapes || null : null,
        } : blank)
      })
      return turn.then(() => result)
    },
  }
}
