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
//              under a name of its own. So are two changes of one kind by one author within a minute, one after the other
//              however far apart in the layout: the engine makes them one, with the time of either.
//              A tracked floating picture gets a U+200B on each side on opening; the export drops them again.
//              Next to tracked paragraph formatting the export leaves deletions and insertions out: the engine marks
//              those places with bookmarks (markRevisions in office_thread.js) and the change is written back there.
//              A deletion by the author of the insertion around it comes back as text. Opened under a slightly
//              different author name.
//              Text inserted and then moved away comes back as inserted text where the insertion stands inside the move.
//              Opened with the move inside the insertion (utils/docxMovedInserts.js).
//              Moved text that was deleted again loses the mark of where it went. Put back in the save, which is refused
//              with a copy where the place cannot be told (utils/docxMoveRanges.js).
//              Text one person inserted and another deleted loses the insertion where it ends a paragraph, so rejecting the
//              deletion makes it plain text. An invisible character (U+2063) goes after it, inside the same deletion.
//              A floating object or a note's own number that stands right beside a change is saved as part of it, so
//              accepting a deletion would delete the picture. Taken out of the change again.
//   mode       A file in an older Word's compatibility mode (11-14) loses the spaces and tabs that end a paragraph in
//              a table cell, such as an underlined blank to sign on. Opened without the mode if it has such, and its
//              tables moved left by what the engine then adds (docxTableIndent.js); the export gets its own mode back.
//   indents    What the engine still makes of the left indent of a table nobody touched is put back: docxTableIndent.js.
//   bookmarks  Files saved before office_thread.js settled the bookmarks the engine copies (settleCopiedBookmarks) can hold
//              thousands of copies of Word's own _GoBack, which make every view switch slow. Opened with one.
//   frames     Once it has read a paragraph's frame position (framePr) the engine registers no tracked change until it
//              has made a frame of it: those in the frame and in the paragraph after it are opened as plain text. In a
//              table cell or for a dropped capital it never makes one, and the rest of the file loses them all; in a
//              text box the paragraph itself is lost, in a cell its position. Opened without the position where that
//              matters; a hidden bookmark keeps its place.
//   marks      The end of a paragraph loses that it was added or deleted before a table, as the last one of a cell, a box
//              or the text, and where a section ends: a paragraph deleted whole would leave an empty line behind. Any other
//              end that was both added and deleted keeps the deletion only. A table row loses that it was added or
//              deleted, or gets it from the author of its first cell. What the opened file says of them is kept aside, and
//              found again in the export by the text around it: a bookmark in deleted text does not keep its name.
//              Where a section ends such a mark would reach into the next one: hiding the changes, as reading for the
//              AI does, then moves the section's end or drops it. Opened without the mark, and with the invisible
//              character above behind a deletion, outside it; an empty paragraph gets one in its change as well.
//              Next to a continuous section the engine ends it in an empty paragraph of its own: joined again.
//              An empty cell that is tracked itself gets a U+200D, added; the export drops it again.
//   hollow     Into a paragraph with nothing but a tracked end the engine writes a second change, around no text at all.
//              The export goes without: accepting the paragraph would take two marks out of the file and the editor
//              knows of one, and elsewhere such a change would stand in for a mark that was lost.
//              Those a file came with are taken out before the engine reads it and put back into their paragraphs.
//   looks      Vertical text boxes and letters in old groups: see docxBoxLook.js.
//   gaps       A table row that starts or ends short of the table's edge gets real empty cells there. Not put right: a save
//              that still holds such a row is refused with a copy (utils/docxGridGaps.js).
//   leaders    The engine writes a line that names no width as one of width 0, and the leader of an old callout into the
//              wrong place. The width is written out before opening, the leader put right in the export
//              (utils/docxShapeLines.js).
//   sizes      Some old shapes come out many times their size, up to one Word cannot take. A shape that only lacks the
//              measure or the type of its outline is opened with it. The rest is not put right: a save that still
//              has a drawing opening made many times as large is refused with a copy, and with a reason of its own
//              ("hugeDrawing") when Word cannot open it. What the user makes larger is saved.
//   signs      Notes with a sign of their own: see docxNoteSign.js.
//   shapes     The engine puts text boxes behind pictures, turns gradients round and makes plain text of WordArt. Negative
//              gradient angles are opened as the positive ones that mean the same. The opened file is compared with the
//              export made on opening: boxes are put back in front and words bent again in each save, and one that
//              still has what opening did is refused with a copy (utils/docxShapeLook.js).
//   layers     What floats in a header or footer, and an old group in the body, is written as lying behind the text, where
//              the shading of a table covers it. Found and put back in front the same way (utils/docxShapeLayers.js).
//   formulas   Words, a leading "=" and brackets inside a formula written in Word are dropped or changed. Every formula is
//              opened with a number, and put back as it was unless it was edited: see docxFormulas.js.
//
// Anything not recognised is left alone, and a file without these forms passes as the very same bytes, both ways.
import { addZipPart, MISSING_PART, readZipEntryText, rewriteZipPart } from './docxAppProps.js'
import { looksOf as boxLettersOf, looksOtherwise, nameDirections, restoreDirections, restoreLetters, restoreMargins, restorePlace } from './docxBoxLook.js'
import { boxesOf, worthWatching, turnedBoxes, stillTurned, positiveGradients, liftBoxes, bendsOf, bendAgain, withoutComments } from './docxShapeLook.js'
import { layersOf, placesOf, sentBehind, stillBehind, bringForward } from './docxShapeLayers.js'
import { usualWeight, widenLines, leadersOf, turnLeaders, sizesOf, joinSizes, beyondWord, beyondInside, outgrown, blownUp, stillBlown, measureOutlines, plain } from './docxShapeLines.js'
import { dropDoubled, dropMarks, hasOwnMarks, marksOf as signsOf, restoreMarks as restoreNoteSigns, restoreSigns } from './docxNoteSign.js'
import { markGaps, gapLost } from './docxGridGaps.js'
import { endsInBlank, indentsOf, keepIndents, learnIndents, outdent } from './docxTableIndent.js'
import { formulaStore, markFormulas, restoreFormulas } from './docxFormulas.js'
import { insertsOutside } from './docxMovedInserts.js'
import { noteMoves, pairMoves } from './docxMoveRanges.js'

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
const sectPart = (sect, name) => ownPart(sect).match(new RegExp('<w:' + name + '(?:\\s[^>]*?)?(?:/>|>[^]*?</w:' + name + '>)'))?.[0] || ''
/** The section properties with `tag` in place of their own `name`, or in its place in the order. */
function withPart(sect, name, tag) {
  const old = sectPart(sect, name)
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
 * `runsOn` says of a section, by its first two, whether the engine lets it run on in the one before: it has no first page,
 * and the engine would make two sections of one with a blank one. The next section that has one gets it instead.
 */
function headersOf(sections, headerText, runsOn) {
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
    shown = {}
    title = own
    for (const [key, text] of Object.entries(current)) {
      if (!key.endsWith('first') || own) shown[key] = text
    }
    const has = { own: Object.keys(shown).some(key => shown[key] !== (previous[key] || '')), any: Object.values(current).some(Boolean) }
    // On the first page of the file it does so only when one of the two is there.
    if (!runsOn(i, has) && own && (i > 0 || ids['header first'] || ids['footer first'])) {
      for (const kind of ['header', 'footer']) if (!ids[kind + ' first'] && ids[kind + ' default']) missing.push('<w:' + kind + 'Reference w:type="first" r:id="' + (ids[kind + ' first'] = BLANK + kind) + '"/>')
    }
    return { missing: missing.join(''), early: own && /"first"[^]*Reference\s[^>]*w:type="(?:default|even)"|footerReference\s[^>]*w:type="first"[^]*headerReference\s/.test(sect) }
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
  const sections = sectionsOf(xml), read = sections.map(({ start, end }) => readSection(xml.slice(start, end))), edits = [], needs = []
  // The rest of the paragraph holding a break is still the section before, with any text box anchored in it.
  const froms = sections.map((_, i) => { const before = sections[i - 1]; return before ? Math.max(before.end, elementEnd(xml, lastStart(xml, before.start, 'w:p'), 'w:p')) : 0 })
  let styled = read[0]
  const headers = headersOf(read, headerText, (i, { own, any }) => {
    const was = read[i], continuous = was.type === 'continuous' && i > 0
    // Such a break and a section that runs on are one to the engine: a section on a new page, or none of its own when both
    // look the same. It gets the former to begin with, without the break.
    if (continuous && ENDS_IN_BREAK.test(xml.slice(sections[i - 1].end, froms[i]))) was.breaks = pageBreaks(xml.slice(sections[i - 1].end, froms[i]))
    // The engine gives a section a page style of its own, or lets it run on in the one before.
    const paged = continuous ? was.breaks || own || was.paper !== read[i - 1].paper || any && was.title && !styled.title : was.type === 'oddPage' || was.type === 'evenPage'
    if (!continuous || paged) styled = was
    // After a continuous section the engine lets one that starts with a table run on as well.
    was.table = i > 0 && !continuous && read[i - 1].type === 'continuous' && /<w:(?:p|tbl)[\s/>]/.exec(xml.slice(froms[i], froms[i] + 5000))?.[0].startsWith('<w:tbl')
    const lost = was.table || was.type === 'nextColumn' || was.chapStyle || (continuous && !paged ? was.title !== styled.title || was.start || was.format !== 'decimal' : written(was.format) !== was.format)
    needs.push({ paged, lost })
    return continuous && !paged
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
  const margins = sectPart(sect, 'pgMar'), layout = { margins: {} }
  for (const [name, said] of Object.entries(LAYOUT)) { const tag = sectPart(sect, name); layout[name] = { tag, says: said(tag) } }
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
  let margins = sectPart(sect, 'pgMar')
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
  if (!/\sw:(?:top|bottom)="-/.test(sectPart(sect, 'pgMar')) || on(sect, 'w:titlePg')) return sect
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
  return { marks: marks.filter(([, name]) => kept.has(name)).map(([at, name]) => [at, kept.get(name)]), edits }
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
  // The mark of a section of one paragraph can be at the end of the one before as well: it is not of that one.
  const later = new Set()
  for (let i = spans.length; i--;) {
    const { held } = spans[i]
    spans[i].held = held.filter(was => !later.has(was))
    for (const was of held) later.add(was)
  }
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

// ---- table rows that start or end short of the table's edge

const GRID = '_awdgrid_', GRID_ID = 993000000
const shapeGaps = (xml, token, taken) => markGaps(xml, gaps => {
  const name = GRID + token + '_' + taken.length + '_is', id = GRID_ID + taken.length
  taken.push([name, gaps])
  return '<w:bookmarkStart w:id="' + id + '" w:name="' + name + '"/><w:bookmarkEnd w:id="' + id + '"/>'
})
/** Takes the marks out, and notes in `state` when a row has lost its gap. */
function dropGapMarks(xml, state) {
  if (!xml.includes('"' + GRID)) return xml
  const { marks, edits } = keptMarks(xml, GRID, state.gaps)
  state.gapLost ||= gapLost(xml, marks)
  return applied(xml, edits.sort((a, b) => a[0] - b[0]))
}

// ---- paragraph ends and table rows

const NO_CONTENT = /^(?:\s+|<w:(?:bookmark|commentRange|moveFromRange|moveToRange)(?:Start|End) [^>]*\/>|<w:proofErr [^>]*\/>|<\/?w:sdt(?:Content)?>|<w:sdt(?:End)?Pr ?\/>)/
/** What comes next in the text after `at`, in a content control or not: a table, the end of a cell, a box, a note or the whole part, or ''. */
function followedBy(xml, at) {
  for (let m; !xml.startsWith('<w:tbl>', at);) {
    const [properties] = xml.slice(at, at + 12).match(/^<w:sdt(?:End)?Pr>/) || []
    if (properties) { if ((at = elementEnd(xml, at, properties.slice(1, -1))) < 0) return '' }
    else if ((m = xml.slice(at, at + 1000).match(NO_CONTENT))) at += m[0].length
    else return /^(?:<\/w:(?:tc|txbxContent|body|footnote|endnote|hdr|ftr)>|<w:sectPr[ >/])/.test(xml.slice(at, at + 20)) ? 'end' : ''
  }
  return 'table'
}
const kindOf = tag => changeOf(tag).split('|')[0]
/** A change as it reads in the file and in its export alike: a move is a deletion or an insertion, and a missing date is written as zero. */
const sameChange = tag => changeOf(tag).replace(/\|(?:undefined|(?:1970|0000)-[^|]*)$/, '|').replace(/(T\d\d:\d\d:\d\d)[^|]*$/, '$1')
/** How many separate stretches of a paragraph stand in `change`. */
function stretches(paragraph, change) {
  const inside = runsOf(paragraph).filter(run => run.tags && !run.beside).map(run => run.tags.some(tag => sameChange(tag) === change))
  return inside.filter((is, i) => is && !inside[i - 1]).length
}
/** The words of the last stretch of a paragraph when that stands in `change`; null when something else ends it. */
function lastStretch(paragraph, change) {
  const runs = runsOf(paragraph).filter(run => run.tags && !run.beside)
  let i = runs.length
  while (i && runs[i - 1].tags.some(tag => sameChange(tag) === change)) i--
  return i === runs.length ? null : runs.slice(i).map(({ at, end }) => wordsIn(paragraph.slice(at, end))).join('')
}
/** The words of a paragraph that are not an insertion still open. */
const settledWords = paragraph => runsOf(paragraph).filter(run => run.tags && !run.tags.some(tag => kindOf(tag) === 'ins')).map(({ at, end }) => wordsIn(paragraph.slice(at, end))).join('')
const OWN_CHANGES = /<w:pPrChange [^]*<\/w:pPrChange>/, FORMER = /<w:rPrChange [^]*<\/w:rPrChange>/
/** The changes at the end of a paragraph, from its properties; the engine writes them after the other run properties. */
const endMarks = properties => properties.replace(OWN_CHANGES, '').replace(FORMER, '').match(/<w:rPr>[^]*<\/w:rPr>/)?.[0].match(/<w:(?:ins|del|moveFrom|moveTo) [^>]*>/g) || []
/** The changes in the text itself, those at paragraph ends left out. */
const changesIn = xml => new Set([...xml.replace(/<w:rPr>(?:(?!<\/w:rPr>)[^])*<\/w:rPr>/g, '').matchAll(TRACKED_TAG)].filter(([tag]) => tag[1] !== '/').map(([tag]) => sameChange(tag)))
/**
 * Whether a change that `held` does not know stands in `xml` in place of `change`: the same kind by the same author,
 * less than two minutes away. The engine makes one change of two like that, so this one is not accepted or rejected.
 */
const retimed = (xml, change, held) => {
  const at = change.lastIndexOf('|') + 1, time = Date.parse(change.slice(at))
  return [...changesIn(xml)].some(other => other !== change && !held.has(other) && other.startsWith(change.slice(0, at)) && Math.abs(Date.parse(other.slice(at)) - time) < 120000)
}

/** Where a row's own properties stand, as [start, end]; both the same where it has none. */
function rowProperties(xml, row) {
  const own = propertiesEnd(xml, row, 'w:tblPrEx'), at = own + xml.slice(own, own + 500).search(/\S|$/)
  return [at, xml.startsWith('<w:trPr', at) ? elementEnd(xml, at, 'w:trPr') : at]
}
const rowMarks = properties => properties.split('<w:trPrChange')[0].match(/<w:(?:ins|del) [^>]*>/g) || []
/** The characters of a run that can be seen, those put in by the engine or for it left out. */
const wordsIn = run => [...run.matchAll(/<w:(?:t|delText)(?: [^>]*)?>([^<]*)/g)].map(m => m[1]).join('').replace(/[\s\u200d\u2063]/g, '')
/** The words of a paragraph that stand in `change`. */
const wordsUnder = (paragraph, change) => runsOf(paragraph).filter(run => run.tags?.some(tag => sameChange(tag) === change)).map(({ at, end }) => wordsIn(paragraph.slice(at, end))).join('')
/** The words of a row with the changes each of them stands in, however they are cut into runs, and those sets of changes. */
function wordsOf(row) {
  const under = new Set()
  let words = '', before = ''
  for (const { paragraph, tags, at, end, beside } of runsOf(row)) {
    if (paragraph) { words += '\n'; continue }
    if (beside) continue
    const key = [...new Set(tags.map(sameChange))].sort().join('\n'), said = wordsIn(row.slice(at, end))
    if (key) under.add(key)
    if (said) { words += (key === before ? '' : '\u0001' + key + '\u0001') + said; before = key }
  }
  return { words, under }
}

/**
 * The paragraphs of a part in order, in three lists: the text, its boxes, and the copies of the boxes for older programs.
 * Each: { start, end: position of the end tag (-1: none), key: its letters and digits and what follows it, next, row }.
 */
function outline(xml) {
  const lists = [[], [], []], open = [], rows = [], within = []
  let fallback = 0
  for (const m of xml.matchAll(/<w:p(?=[ />])[^>]*>|<\/w:p>|<w:(?:t|delText)(?: [^>]*)?>([^<]*)|<(\/?)(w:tr|w:txbxContent|mc:Fallback)(?: [^>]*)?>|<w:sectPr(?=[ />])/g)) {
    const [tag, words, close, name] = m
    if (words !== undefined) { if (open.length) open.at(-1).key += words }
    else if (tag === '<w:sectPr') { if (open.length) Object.assign(open.at(-1), { breaks: true, continuous: typeOf(xml.slice(m.index, elementEnd(xml, m.index, 'w:sectPr'))) === 'continuous' }) }
    else if (name === 'mc:Fallback') fallback += close ? -1 : 1
    else if (name === 'w:txbxContent') { if (close) within.pop(); else within.push({}) }
    else if (name) {
      if (!close) { within.push({ start: m.index }); continue }
      const row = within.pop()
      if (row) { row.end = m.index + tag.length; rows.push(row) }
    } else if (tag === '</w:p>') { const paragraph = open.pop(); if (paragraph) paragraph.end = m.index }
    else {
      const boxed = within.some(part => part.start === undefined), row = within.at(-1), paragraph = { start: m.index, end: -1, key: '', row: row?.start === undefined ? undefined : row }
      lists[boxed ? fallback ? 2 : 1 : 0].push(paragraph)
      if (!tag.endsWith('/>')) open.push(paragraph)
    }
  }
  for (const paragraph of lists.flat()) {
    paragraph.next = followedBy(xml, paragraph.end < 0 ? tagEnd(xml, paragraph.start) : paragraph.end + 6)
    paragraph.key = paragraph.next + '|' + paragraph.key.replace(/[^\p{L}\p{N}]/gu, '')
    if (paragraph.end < 0 || !paragraph.key.endsWith('|')) continue
    const inside = tagEnd(xml, paragraph.start), after = propertiesEnd(xml, paragraph.start, 'w:pPr')
    const properties = after > inside ? xml.slice(inside, after).replace(OWN_CHANGES, '') : '', rest = xml.slice(after, paragraph.end).trim()
    paragraph.empty = !(rest.includes(FILL) ? dropFill(rest) : rest)
    // One the engine wrote for the section alone: it says nothing else.
    paragraph.bare = !rest && /^<w:pPr><w:sectPr[ >](?:(?!<\/w:sectPr>)[^])*<\/w:sectPr><\/w:pPr>$/.test(properties)
  }
  return { lists, rows, continuous: typeOf(xml.slice(xml.lastIndexOf('</w:p>') + 1)) === 'continuous' }
}

/** What the paragraph ends and the rows of an opened file say, or null when they say nothing the engine loses. */
function marksOf(xml, always = false) {
  if (!always && !/<w:(?:ins|del|moveFrom|moveTo) /.test(xml)) return null
  const { lists, rows } = outline(xml)
  let some = false
  for (const paragraph of lists.flat()) {
    const { start, end, next } = paragraph
    if (end < 0) continue
    const properties = xml.slice(tagEnd(xml, start), propertiesEnd(xml, start, 'w:pPr')), tags = endMarks(properties)
    // The formatting such an end had before, with the changes named in it a second time: the engine drops it whole.
    const former = tags.length ? properties.replace(OWN_CHANGES, '').match(FORMER)?.[0] : ''
    if (former && /<w:(?:ins|del|moveFrom|moveTo) /.test(former)) { some = true; Object.assign(paragraph, { former, kinds: tags.map(kindOf) }) }
    // The engine keeps no mark at the end of a paragraph before a table, in the last one of a cell, nor where a section ends.
    const breaks = properties.replace(OWN_CHANGES, '').includes('<w:sectPr'), lost = !!next || breaks
    if (!tags.length || !lost && !paragraph.empty && new Set(tags.map(kindOf)).size < 2) continue
    some = true
    // `outer`: an insertion deleted again. The engine keeps the deletion alone, so elsewhere too only this one is counted here.
    // `kept`: where a section ends the file is opened without the mark; only an insertion that the engine joins to a change
    // in the paragraph after it still reaches over the end there, and the editor tells of it itself.
    Object.assign(paragraph, { lost, kept: breaks && !next && tags.some(tag => kindOf(tag) === 'ins') && new RegExp(TRACKED_TAG.source).test(xml.slice(end + 6, xml.indexOf('</w:p>', end + 6))), held: changesIn(xml.slice(start, end)), said: tags.map(tag => {
      const own = xml.slice(start, end), change = sameChange(tag)
      return { tag, count: stretches(own, change), had: wordsUnder(own, change), last: lastStretch(own, change), settled: settledWords(own), outer: tags.length > 1 && kindOf(tag) === 'ins' }
    }) })
  }
  for (const row of rows) {
    Object.assign(row, wordsOf(xml.slice(row.start, row.end)), { held: changesIn(xml.slice(row.start, row.end)), tags: rowMarks(xml.slice(...rowProperties(xml, row.start))) })
    some ||= row.tags.length > 0
  }
  return some || always ? { lists, changes: changesIn(xml), some } : null
}

/**
 * How a part is read for its marks: a note without the sign of its own it starts with, which the engine writes by itself,
 * in another form or inside the change next to it. Nothing moves, so what is found stands in the part as it is.
 */
const unsigned = (name, document) => /^(?:foot|end)notes$/.test(partOfFile(name)) ? part => dropMarks(part, document, partOfFile(name).slice(0, -1), JOINER) : part => part

const lettersOf = ({ key }) => key.slice(key.indexOf('|') + 1)

/**
 * Pairs the paragraphs of the opened file with those of its export: by what they say, in order ('same'), and one in
 * between two pairs by its place: alone there ('same'), one of as many as there were ('place'), or the last of more
 * ('more') or of fewer ('end'). Whichever of several equal ones could be meant is left out, and goes to `loose` with those it could be: none when it is gone.
 * One that the engine added only to end a section, after the empty paragraph that ended it, goes to `split`.
 */
function paired(from, to, split = [], loose = []) {
  const pairs = [], gaps = [[0, from.length, 0, to.length]]
  while (gaps.length) {
    let [a, aEnd, b, bEnd] = gaps.pop()
    if (a >= aEnd || b >= bEnd) { loose.push(...from.slice(a, aEnd).map(one => [one, []])); continue }
    // Said once on both sides, and in the same order: with the same next to it, or else with something put in after it.
    const once = said => {
      const seen = new Map(), chains = [], note = (list, i, side) => { const key = said(list[i]), at = seen.get(key) || [[], []]; at[side].push(i); if (key) seen.set(key, at) }
      for (let i = a; i < aEnd; i++) note(from, i, 0)
      for (let i = b; i < bEnd; i++) note(to, i, 1)
      for (const [mine, its] of seen.values()) {
        if (mine.length !== 1 || its.length !== 1) continue
        let low = 0, high = chains.length
        while (low < high) { const mid = (low + high) >> 1; if (chains[mid].at < its[0]) low = mid + 1; else high = mid }
        chains[low] = { i: mine[0], at: its[0], before: chains[low - 1] }
      }
      return chains
    }
    let chains = once(one => one.key)
    if (!chains.length) chains = once(lettersOf)
    if (chains.length) {
      for (let link = chains.at(-1); link; link = link.before) {
        pairs.push([from[link.i], to[link.at], 'same'])
        gaps.push([link.i + 1, aEnd, link.at + 1, bEnd])
        aEnd = link.i; bEnd = link.at
      }
      gaps.push([a, aEnd, b, bEnd])
      continue
    }
    const mine = from.slice(a, aEnd), added = []
    let its = to.slice(b, bEnd)
    if (its.length > mine.length) {
      const kept = its.filter((one, k) => {
        const before = its[k - 1], alone = one.bare && before && before.key.endsWith('|') && !before.breaks && mine[k - 1 - added.length]?.breaks
        if (alone) added.push([before, one])
        return !alone
      })
      if (kept.length === mine.length) { its = kept; split.push(...added) }
    }
    const least = Math.min(mine.length, its.length)
    let head = 0, tail = 0
    while (head < least && mine[head].key === its[head].key) head++
    while (tail < least && mine.at(-1 - tail).key === its.at(-1 - tail).key) tail++
    // Fewer or more equal ones than there were: only those are sure that the same one is reached from both sides.
    const both = mine.length === its.length ? 0 : Math.max(0, head + tail - least)
    if (head === least && !both) tail = 0
    for (let k = 0; k < head - both; k++) pairs.push([mine[k], its[k], 'same'])
    for (let k = 1; k <= tail - both; k++) pairs.push([mine.at(-k), its.at(-k), 'same'])
    if (both) {
      const could = its.slice(head - both, its.length - tail + both)
      loose.push(...mine.slice(head - both, mine.length - tail + both).map(one => [one, could]))
      continue
    }
    const left = mine.length - head - tail, right = its.length - head - tail, could = its.slice(head, head + right)
    if (left === right) for (let k = head; k < head + left; k++) pairs.push([mine[k], its[k], left === 1 ? 'same' : 'place'])
    else {
      if (left && right) pairs.push([mine.at(-1 - tail), its.at(-1 - tail), right > left ? 'more' : 'end'])
      loose.push(...mine.slice(head, head + left - (right ? 1 : 0)).map(one => [one, could]))
    }
  }
  return pairs
}

/**
 * The paragraphs with words whose section the engine ends in an empty one of its own after them, as it does next to a
 * continuous section: [the paragraph, the one to go]. Only with as many sections as there were, and the same words before each.
 */
function splitBreaks(from, to, last) {
  const were = from.filter(p => p.breaks), are = to.flatMap((p, i) => p.breaks ? [i] : [])
  if (were.length !== are.length) return []
  return are.flatMap((at, k) => {
    const its = to[at], before = to[at - 1], letters = lettersOf(were[k])
    return its.bare && before && !before.breaks && before.end >= 0 && letters && lettersOf(before) === letters && (were[k].continuous || its.continuous || (are[k + 1] === undefined ? last : to[are[k + 1]].continuous)) ? [[before, its]] : []
  })
}

/**
 * The empty paragraphs whose section the engine ends in one of its own after them, told by our character in them however
 * many paragraphs there are by now: twice in one that ended a section deleted, since a deletion rejected elsewhere leaves
 * it once; else in a change that no other empty paragraph of the opened file has.
 */
function splitEmpty(xml, from, to) {
  return to.flatMap((its, k) => {
    const before = to[k - 1]
    if (!its.bare || !before?.empty || before.breaks || before.end < 0) return []
    const words = xml.slice(before.start, before.end), held = changesIn(words)
    const were = from.filter(one => one.empty && one.said?.some(({ tag }) => held.has(sameChange(tag))))
    return words.split(FILL).length > 2 || words.includes(FILL) && were.length && were.every(one => one.breaks) ? [[before, its]] : []
  })
}

/** Gives the end of a section back to the empty paragraph before the one the engine wrote for it. */
function joinBreaks(xml, split) {
  return applied(xml, split.flatMap(([{ start, end: closed }, { start: from, end: to }]) => {
    const inside = tagEnd(xml, start), end = propertiesEnd(xml, start, 'w:pPr')
    const section = xml.slice(tagEnd(xml, from) + '<w:pPr>'.length, to - '</w:pPr>'.length), removed = [from, to + '</w:p>'.length, '']
    if (closed < 0) return [[start, inside, xml.slice(start, inside).replace(/ ?\/>$/, '>') + '<w:pPr>' + section + '</w:pPr></w:p>'], removed]
    if (end <= inside || xml.startsWith('<w:pPr/>', inside)) return [[inside, Math.max(inside, end), '<w:pPr>' + section + '</w:pPr>'], removed]
    const own = xml.slice(inside, end).replace(OWN_CHANGES, part => GONE.repeat(part.length)), rPr = own.lastIndexOf('</w:rPr>')
    const at = inside + (rPr >= 0 ? rPr + '</w:rPr>'.length : own.search(new RegExp(GONE + '|</w:pPr>$')))
    return [[at, at, section], removed]
  }).sort((a, b) => a[0] - b[0]))
}

/** Whether all of `some` is found in `all`, in that order: what is left of words since then cut down. */
function partOf(some, all) {
  let i = 0
  for (const c of all) if (c === some[i]) i++
  return i >= some.length
}

/**
 * Puts back what the export does not say of the paragraph ends and rows of the opened file, only where the changes they
 * had are still there. Nothing is added to the text for it: a bookmark in deleted text is renamed or copied by the engine.
 * `tell` gets how many of them it had to leave out although their changes may still be there: the save must not pass
 * for complete then, and the count of all changes alone does not show it once others were made. And how many went for
 * certain with the change they belong to, accepted, rejected or taken out: the editor never knew of those marks.
 * `seen`: the part as it was read when it was opened, see unsigned.
 */
function restoreMarks(xml, { lists, changes }, nth = 0, tell = () => {}, seen = part => part) {
  const read = seen(xml), now = outline(read), joined = [...splitBreaks(lists[0], now.lists[0], now.continuous), ...splitEmpty(xml, lists[0], now.lists[0])]
  if (joined.length) return restoreMarks(joinBreaks(xml, joined), { lists, changes }, nth, tell, seen)
  const left = changesIn(xml), open = !changes.size || [...changes].some(change => left.has(change))
  const split = [], loose = [], pairs = [], copied = new Set()
  lists.forEach((list, i) => {
    // A box written for older programs only: the engine writes both, and each gets the marks.
    const both = i === 2 && !list.length && now.lists[2].length > 0, nearby = []
    for (const pair of paired(both ? lists[1] : list, now.lists[i], split, nearby)) { pairs.push(pair); if (both) copied.add(pair) }
    for (const one of nearby) { loose.push(one); if (both) copied.add(one) }
  })
  if (split.length) return restoreMarks(joinBreaks(xml, split), { lists, changes }, nth, tell, seen)
  const edits = [], rows = new Map(), copies = new Map(), unsure = new Map(), putBack = new Map()
  let id = REVISION_ID + 9000000 + nth * 300000, missed = 0, settled = 0
  const numbered = tag => tag.replace(/ w:id="[^"]*"/, () => ' w:id="' + id++ + '"').replace(/\/?>$/, '/>')
  for (const pair of pairs) {
    const [{ row }, its, how] = pair, into = how === 'end' ? unsure : copied.has(pair) ? copies : rows
    if (row?.tags.length && its.row) (into.get(row) || into.set(row, new Set()).get(row)).add(its.row)
  }
  const wordsNow = row => (row.under ? row : Object.assign(row, wordsOf(read.slice(row.start, row.end))))
  /** An end without words of its own in its change follows those of its row in that change, or else those of the file. */
  const stands = (change, row, its) => {
    const keys = row ? [...row.under].filter(key => key.split('\n').includes(change)) : []
    return keys.length ? !!its && keys.every(key => wordsNow(its).under.has(key)) : changes.has(change) ? left.has(change) : open
  }
  const words = p => (p.words ??= p.end < 0 ? '' : read.slice(p.start, p.end))
  const under = (its, { tag }) => wordsUnder(words(its), sameChange(tag))
  /** Whether a paragraph still holds all that the opened one had in a change; `count` 0: it had nothing in it. */
  const holds = (its, one) => one.count > 0 && stretches(words(its), sameChange(one.tag)) >= one.count && under(its, one) === one.had
  const ended = (its, one) => one.last !== null && lastStretch(words(its), sameChange(one.tag)) === one.last
  /** Whether what the end of a paragraph belonged to, the last stretch of its change, is no longer in this one. */
  const without = (its, one) => one.last ? partOf(under(its, one), one.had.slice(0, one.had.length - one.last.length))
    : !left.has(sameChange(one.tag)) || one.count > 0 && !stretches(words(its), sameChange(one.tag))
  const unmarkedNow = (its, { tag }) => its.end >= 0 && !endMarks(xml.slice(tagEnd(xml, its.start), propertiesEnd(xml, its.start, 'w:pPr'))).some(other => kindOf(other) === kindOf(tag))
  const owners = new Map(pairs.map(([one, its]) => [its, one]))
  const taken = new Set(pairs.filter(([one, its, how]) => how === 'same' && lettersOf(one) === lettersOf(its)).map(([, its]) => its)), everywhere = now.lists.flat()
  /** Whether a paragraph that is none of the others may be this one, moved to another place without its mark. */
  const moved = (paragraph, one) => {
    const letters = lettersOf(paragraph), change = sameChange(one.tag)
    // An empty one is told by our character in its change, where no other one of that change is.
    if (!letters) return paragraph.empty && everywhere.some(its => its.empty && words(its).includes(FILL) && stretches(words(its), change) > 0
      && !owners.get(its)?.said?.some(other => sameChange(other.tag) === change) && unmarkedNow(its, one))
    return everywhere.some(its => !taken.has(its) && lettersOf(its) === letters && (one.count ? holds(its, one) : true) && unmarkedNow(its, one))
  }
  for (const pair of pairs) {
    const [paragraph, its, how] = pair, { said = [], former, kinds, lost: gone, next, row, empty } = paragraph
    const { start, end, next: nextNow, bare } = its, lost = gone || bare
    if (!said.length && !former || !lost && !former && said.length < 2) continue
    const inside = tagEnd(xml, start), after = end < 0 ? inside : propertiesEnd(xml, start, 'w:pPr'), properties = after > inside ? xml.slice(inside, after) : ''
    const there = endMarks(properties).map(kindOf)
    // Split since then, the last part ends as the whole did; joined to another one, or one of several, it must say the same.
    const text = lettersOf(its), whole = lettersOf(paragraph), tail = !!text && text !== whole && whole.endsWith(text)
    // An empty one may hold a character of ours, in its change as long as that is there.
    const stillStands = ({ tag }) => empty && words(its).includes(FILL) ? stretches(words(its), sameChange(tag)) > 0 : stands(sameChange(tag), row, its.row)
    const same = one => {
      const { tag, count, had, settled: before } = one, change = sameChange(tag)
      if (!count) {
        if (how !== 'same' || !lost) return how === 'same' && there.includes('del')
        // Words put in or taken out leave it the same paragraph; others in their place do not.
        const is = settledWords(words(its))
        return stillStands(one) && (before && is ? partOf(is, before) || partOf(before, is) : is === before)
      }
      const has = under(its, one), last = ended(its, one)
      if (stretches(words(its), change) < (tail ? 1 : count) && !last || has !== had && !tail && one.last !== null && !last) return false
      return how === 'same' ? !had || !!has && partOf(has, had) : how === 'end' || tail ? tail && had.endsWith(has) : has === had
    }
    // Something else follows by now: only one that says and ends all the same is still sure to be this one.
    const sure = one => next === nextNow || how === 'same' && !!text && text === whole && (!one.count || ended(its, one))
    // Elsewhere the engine keeps the deletion, so a paragraph without it has had it rejected.
    const missing = said.filter(({ tag }) => !there.includes(kindOf(tag))), put = end < 0 ? [] : missing.filter(one => sure(one) && same(one)), ends = put.map(({ tag }) => tag)
    putBack.set(its, ends.map(kindOf))
    for (const one of missing) {
      if (put.includes(one) || !lost && !one.outer) continue
      if ((one.count ? !without(its, one) : stillStands(one)) || retimed(words(its), sameChange(one.tag), paragraph.held) || moved(paragraph, one)) missed++
      else if (!copied.has(pair) && (!paragraph.kept || one.outer)) settled++
    }
    const own = properties.replace(OWN_CHANGES, part => GONE.repeat(part.length)), back = ends.map(numbered).join('')
    const old = former && how === 'same' && next === nextNow && !own.includes('<w:rPrChange ') && kinds.every(kind => there.includes(kind) || ends.some(tag => kindOf(tag) === kind))
      ? former.replace(/ w:id="[^"]*"/g, () => ' w:id="' + id++ + '"') : ''
    if (!back && !old) continue
    // Schema order: in the paragraph's properties rPr, sectPr, pPrChange; in rPr an insertion, a deletion, the rest.
    // The engine writes its rPr after pPrChange; a second one before it would make the file invalid.
    const rPr = own.indexOf('<w:rPr>'), none = own.indexOf('<w:rPr/>')
    if (!/^<w:pPr>/.test(properties)) edits.push([inside, after, '<w:pPr><w:rPr>' + back + old + '</w:rPr></w:pPr>'])
    else if (rPr >= 0) {
      const first = inside + rPr + 7, at = first + (/^<w:ins /.test(back) ? 0 : (own.slice(rPr + 7).match(/^\s*<w:ins [^>]*(?:\/>|><\/w:ins>)/)?.[0].length || 0))
      const last = inside + own.lastIndexOf('</w:rPr>')
      edits.push([at, at, back], [last, last, old])
    } else {
      const at = inside + (none >= 0 ? none : own.search(new RegExp('<w:sectPr[\\s/>]|' + GONE + '|</w:pPr>$')))
      edits.push([at, at + (none >= 0 ? 8 : 0), '<w:rPr>' + back + old + '</w:rPr>'])
    }
  }
  // The hollow changes the file came with: back into a paragraph that is still empty and still ends as it did. Others went,
  // each a change fewer; those on both sides are one change by now only when no more of them are found than without it.
  for (const pair of pairs) {
    const [{ hollow, empty, said = [] }, its, how] = pair
    if (!hollow) continue
    const from = its.end < 0 ? 0 : propertiesEnd(xml, its.start, 'w:pPr'), ends = its.end < 0 ? [] : [...endMarks(xml.slice(tagEnd(xml, its.start), from)).map(kindOf), ...(putBack.get(its) || [])]
    if (empty && its.end >= 0 && holdsNothing(xml.slice(from, its.end)) && (how === 'same' || how === 'place') && said.every(({ tag }) => ends.includes(kindOf(tag)))) edits.push([from, its.end, hollow.kept.replace(/ w:id="[^"]*"/g, () => ' w:id="' + id++ + '"')])
    else if (!copied.has(pair)) settled += hollow.own + (how === 'same' ? Math.max(0, hollow.joined - Math.max(0, countedChanges(xml.slice(from, Math.max(from, its.end))) - hollow.rest)) : 0)
  }
  for (const pair of loose) if (pair[0].hollow && !copied.has(pair)) settled += pair[0].hollow.own + (pair[1].length ? 0 : pair[0].hollow.joined)
  // One of several that say the same, or without a place of its own: left out, and told of when one of them has its change.
  for (const pair of loose) {
    const [paragraph, could] = pair, { said = [], lost, key, row } = paragraph
    for (const one of said) {
      if (!lost && !one.outer) continue
      const change = sameChange(one.tag)
      if (could.some(its => unmarkedNow(its, one) && (one.count ? holds(its, one) : its.key === key && stands(change, row, its.row)) || retimed(words(its), change, paragraph.held)) || moved(paragraph, one)) missed++
      else if (!copied.has(pair) && (!paragraph.kept || one.outer) && (could.length ? !left.has(change) || one.count > 0 && !could.some(its => stretches(words(its), change)) : true)) settled++
    }
  }
  // A row: the engine loses the mark, or gives it the author of the first cell. Only for a row with every word in its place.
  const marked = [...new Set(lists.flat().map(p => p.row).filter(row => row?.tags.length))]
  for (const [row, into] of [...marked.map(row => [row, rows]), ...[...copies.keys()].map(row => [row, copies])]) {
    const could = into.get(row) || new Set(loose.filter(one => one[0].row === row && copied.has(one) === (into === copies)).flatMap(([, its]) => its.map(p => p.row).filter(Boolean)).concat(...(unsure.get(row) || [])))
    const [its] = could, missingIn = its => row.tags.filter(tag => !rowMarks(xml.slice(...rowProperties(xml, its.start))).some(other => sameChange(other) === sameChange(tag)))
    const intact = its => wordsNow(its).words === row.words && row.tags.every(tag => [...row.under].some(key => key.split('\n').includes(sameChange(tag))) || stands(sameChange(tag)))
    if (!into.has(row) || could.size > 1 || !intact(its)) {
      // Something of its change is still there, in one of the rows it may be now, or in one that says the same elsewhere.
      const still = its => missingIn(its).filter(tag => (row.under.size ? [...wordsNow(its).under].some(key => key.split('\n').includes(sameChange(tag))) : wordsNow(its).words === row.words && stands(sameChange(tag))) || retimed(xml.slice(its.start, its.end), sameChange(tag), row.held)).length
      const others = could.size || !left.size ? [] : now.rows.filter(other => wordsNow(other).words === row.words && ![...rows.values()].some(set => set.has(other)))
      const lost = Math.max(0, ...[...could, ...others].map(still))
      missed += lost
      if (!lost && into === rows) settled += Math.min(row.tags.length, ...[...could].map(its => missingIn(its).length))
      continue
    }
    const [from, to] = rowProperties(xml, its.start), properties = xml.slice(from, to), there = rowMarks(properties), missing = missingIn(its)
    if (!missing.length) continue
    const text = kind => {
      const tag = missing.find(tag => kindOf(tag) === kind)
      return tag ? numbered(tag) : (there.find(tag => kindOf(tag) === kind) || '').replace(/\/?>$/, '/>')
    }
    // Schema order at the end of the properties: the insertion, the deletion, the former properties.
    const inner = properties.replace(/^<w:trPr ?\/>$|^<w:trPr>|<\/w:trPr>$/g, ''), former = inner.indexOf('<w:trPrChange'), own = former < 0 ? inner : inner.slice(0, former)
    edits.push([from, to, '<w:trPr>' + own.replace(/<w:(ins|del) [^>]*(?:\/>|><\/w:\1>)/g, '') + text('ins') + text('del') + inner.slice(own.length) + '</w:trPr>'])
  }
  tell(missed, settled)
  return applied(xml, edits.sort((a, b) => a[0] - b[0]))
}

/** How many marks of an opened part the engine may lose, only those whose change is in `left` when that is given. */
const marksCount = ({ lists }, left) => {
  const paragraphs = lists.flat(), rows = new Set(paragraphs.map(p => p.row).filter(Boolean))
  return [...paragraphs.flatMap(p => p.lost ? p.said.map(({ tag }) => tag) : []), ...[...rows].flatMap(row => row.tags)].filter(tag => !left || left.has(sameChange(tag))).length
}
/**
 * The marks that belong to an exported part. The engine names headers and footers anew and writes one for each section,
 * so such a part must say what one of the opened file says from end to end. Of two of those with other marks it is the one
 * with the same changes in its text, and with both alike it is left open: null.
 */
function marksFor(name, xml, marks) {
  const kind = partOfFile(name)
  if (kind !== 'header') return marks.filter(one => one.part === kind)
  const saying = ({ lists }) => lists.map(list => list.map(p => p.key).join('\n')).join('\n\n')
  const marked = ({ lists }) => JSON.stringify(lists.map(list => list.map(p => [p.said?.map(({ tag }) => sameChange(tag)), p.row?.tags.map(sameChange)])))
  const headers = marks.filter(one => one.part === kind), own = headers.length && saying(outline(xml)), said = headers.filter(one => saying(one) === own)
  const alike = could => could.every(one => marked(one) === marked(could[0])), changes = [...changesIn(xml)].sort().join('\n')
  const could = alike(said) ? said : said.filter(one => [...one.changes].sort().join('\n') === changes)
  return !headers.length ? [] : could.length && alike(could) ? could.slice(0, 1) : null
}
const partOfFile = name => name.match(/(document|footnotes|endnotes)\.xml$/)?.[1] || 'header'

// ---- cells and rows added or deleted empty

const JOINER = '\u200d', EMPTY_CELLS = /<w:cell(?:Ins|Del) |<w:trPr>(?:(?!<\/w:trPr>)[^])*<w:(?:ins|del) /
/** The engine puts such a character, added, into an empty cell that is tracked itself, and dates the cell 0-00-00. */
const dropJoiners = xml => withoutEmptied(withoutEmptyRuns(xml.replace(new RegExp('>' + JOINER + '(?=</w:(?:t|delText)>)', 'g'), '>' + GONE)))
  .replace(/ w:date="0-00-00T00:00:00Z"/g, '')

// ---- insertions deleted again, at the end of a paragraph

const FILL = '\u2063'
/** Whether an empty paragraph that ends a section starts at `at`. */
function endsSection(xml, at) {
  const start = at + xml.slice(at, at + 500).search(/\S|$/)
  if (!/^<w:p[ >]/.test(xml.slice(start, start + 5))) return false
  const end = propertiesEnd(xml, start, 'w:pPr')
  return xml.slice(start, end).replace(OWN_CHANGES, '').includes('<w:sectPr') && /^\s*<\/w:p>/.test(xml.slice(end, end + 200))
}
/**
 * Puts an invisible character after such text, deleted by the same change: with nothing after it the insertion is lost.
 * And into an empty tracked paragraph that the engine drops with its change: one that ends a section, and one that comes
 * right before an empty paragraph that ends a section.
 * `bare`: where a section ends the paragraph goes to the engine without the mark at its end, which reaches into what
 * follows: hiding the changes, as reading for the AI does, would move the section's end, or the paragraph into the first
 * cell of a table. After a deletion one more character stays outside of it, so that the section is never left with
 * nothing. restoreMarks puts the mark back. And an empty paragraph nobody changed, alone between one that was added and
 * another insertion, gets the character too: the engine would make one insertion of all three.
 */
function fillEnds(xml, bare = false) {
  if (xml.includes(FILL)) return xml
  const open = [], paragraphs = [], edits = []
  let id = REVISION_ID + 11000000
  for (const m of xml.matchAll(new RegExp(TRACKED_TAG.source + '|<w:p(?: [^>]*)?>|</w:p>|<w:(?:t|delText|tab|br|cr|sym|noBreakHyphen|softHyphen|fldChar|footnoteReference|endnoteReference)(?=[ />])|<wp:inline(?=[ >])', 'g'))) {
    const [tag] = m
    if (/^<w:p[ >]/.test(tag)) { if (!tag.endsWith('/>')) paragraphs.push({ at: m.index, from: open.length, last: [] }) }
    else if (tag === '</w:p>') {
      const { at, last } = paragraphs.pop() || { last: [] }
      const end = at === undefined ? -1 : propertiesEnd(xml, at, 'w:pPr'), properties = xml.slice(tagEnd(xml, at), end), tags = end < 0 ? [] : endMarks(properties)
      const breaks = tags.length > 0 && properties.replace(OWN_CHANGES, '').includes('<w:sectPr')
      if (bare && breaks) {
        // The former formatting too when it names the changes a second time: the engine would take the mark from there.
        const own = properties.replace(OWN_CHANGES, part => GONE.repeat(part.length))
        for (const mark of own.matchAll(new RegExp((/<w:(?:ins|del|moveFrom|moveTo) /.test(own.match(FORMER)?.[0]) ? FORMER.source + '|' : '') + '<w:(ins|del|moveFrom|moveTo) [^>]*(?:/>|></w:\\1>)', 'g'))) edits.push([tagEnd(xml, at) + mark.index, tagEnd(xml, at) + mark.index + mark[0].length, ''])
      }
      if (bare && tags.some(tag => kindOf(tag) === 'ins')) edits.push(...holdApart(xml, m.index + 6))
      const stay = bare && breaks && tags.some(tag => kindOf(tag) === 'del') ? '<w:r><w:t>' + FILL + '</w:t></w:r>' : ''
      if (end >= 0 && !last.length) {
        if (!tags.length || /<w:r[ >]/.test(xml.slice(end, m.index)) || !(breaks || endsSection(xml, m.index + 6))) continue
        const words = tags.some(tag => kindOf(tag) === 'del') ? 'delText' : 't'
        edits.push([m.index, m.index, tags.map(tag => tag.replace(/ w:id="[^"]*"/, () => ' w:id="' + id++ + '"').replace(/\/?>$/, '>')).join('')
          + '<w:r><w:' + words + '>' + FILL + '</w:' + words + '></w:r>' + tags.map(tag => '</' + tag.slice(1, tag.indexOf(' ')) + '>').reverse().join('') + stay])
        continue
      }
      const deletion = last.findLast(change => kindOf(change) === 'del')
      if (!deletion || last.every(change => kindOf(change) === 'del')) { if (stay) edits.push([m.index, m.index, stay]); continue }
      const name = deletion.slice(1, deletion.indexOf(' '))
      edits.push([m.index, m.index, deletion.replace(/ w:id="[^"]*"/, () => ' w:id="' + id++ + '"') + '<w:r><w:delText>' + FILL + '</w:delText></w:r></' + name + '>' + stay])
    } else if (new RegExp('^</?w:' + TRACKED + '[ >]').test(tag)) { if (tag[1] === '/') open.pop(); else open.push(tag) }
    else if (paragraphs.length) paragraphs.at(-1).last = open.slice(paragraphs.at(-1).from)
  }
  return applied(xml, edits.sort((a, b) => a[0] - b[0]))
}
/** The edit that puts the character into such a paragraph when it starts at `at`, outside of any change. */
function holdApart(xml, at) {
  at += xml.slice(at, at + 500).search(/\S|$/)
  if (!/^<w:p[ >\/]/.test(xml.slice(at, at + 5))) return []
  const inside = tagEnd(xml, at), closed = xml[inside - 2] === '/', from = closed ? inside : propertiesEnd(xml, at, 'w:pPr'), own = xml.slice(inside, from)
  const nothing = closed ? '' : xml.slice(from, from + 2000).match(/^(?:\s|<w:(?:bookmark|commentRange)(?:Start|End) [^>]*\/>|<w:proofErr [^>]*\/>)*(?=<\/w:p>)/)?.[0]
  if (nothing === undefined || endMarks(own).length || own.replace(OWN_CHANGES, '').includes('<w:sectPr')) return []
  const end = from + nothing.length, next = xml.slice(end + (closed ? 0 : 6)).trimStart(), held = '<w:r><w:t>' + FILL + '</w:t></w:r>'
  if (!/^<w:p(?: [^>]*[^>\/])?>/.test(next) || !/<w:(?:ins|moveTo) /.test(next.slice(0, next.indexOf('</w:p>')))) return []
  return [closed ? [inside - 2, inside, '>' + held + '</w:p>'] : [end, end, held]]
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

// Stands in a hollow change that is put back, until those of the engine are gone.
const KEPT = '\u0002'
/** Whether what stands in a paragraph is nothing but runs without anything in them, as the engine writes into an empty one before a table. */
const holdsNothing = inner => !dropFill(inner).replace(/<w:r(?: [^>]*)?(?:\/>|>(?:<w:rPr\/>|<w:rPr>(?:(?!<\/w:rPr>)[^])*<\/w:rPr>)?<\/w:r>)/g, '').trim()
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
const HOLLOW = new RegExp('<w:(' + TRACKED.slice(3, -1) + ') [^>]*[^/]>(?:' + GONE + '|<w:r(?: [^>]*)?>(?:<w:rPr/>|<w:rPr>(?:(?!</w:rPr>|<w:rPrChange[ >])[^])*</w:rPr>)?</w:r>)+</w:\\1>', 'g')
/** The same part with GONE all over the changes around runs that hold nothing: nothing moves. */
function hollowed(xml) {
  if (!TRACKS.test(xml) || xml.includes(GONE)) return xml
  for (let next; (next = xml.replace(HOLLOW, part => GONE.repeat(part.length))) !== xml;) xml = next
  return xml
}
/** Drops those changes with their runs, but for the ones put back with KEPT in them. */
const withoutHollow = xml => xml.includes(GONE) ? xml : hollowed(xml).replaceAll(GONE, '').replaceAll(KEPT, '')
/** The changes in a part as the server counts them (OfficePackageLoss): one next to another of its kind by the same person is the same. */
function countedChanges(xml) {
  const previous = ['']
  let count = 0
  for (const [tag, close, name] of xml.matchAll(/<(\/?)([\w:]+)(?:"[^"]*"|[^">])*>/g)) {
    if (close) { previous.pop(); continue }
    const said = /^w:(?:ins|del|moveFrom|moveTo)$/.test(name) ? name + ' ' + attr(tag, 'w:author') : ''
    if (said && said !== previous.at(-1)) count++
    previous[previous.length - 1] = said
    if (!tag.endsWith('/>')) previous.push('')
  }
  return count
}
/**
 * The hollow changes a file came with, by paragraph: [list, place in it, { kept: as they are put back, own: how many the
 * server counts in them, joined: how many fewer it finds because what stands on both sides of one is then the same change,
 * rest: how many it finds in the text without them }]. The file is opened without them: the engine drops one next to text,
 * and makes a tracked paragraph end of one that stands alone.
 */
function hollowsOf(xml) {
  const blank = hollowed(xml), found = []
  if (blank === xml) return found
  const { lists } = outline(xml), all = lists.flat().filter(one => one.end >= 0), own = new Map()
  for (const { 0: { length }, index } of blank.matchAll(new RegExp(GONE + '+', 'g'))) {
    // The last one that starts before it and ends after it: a box stands in a paragraph of its own.
    const holder = all.reduce((last, one) => one.start < index && one.end > index && !(last?.start > one.start) ? one : last, undefined)
    if (holder) own.set(holder, [...(own.get(holder) || []), [index, index + length]])
  }
  lists.forEach((list, i) => list.forEach((one, k) => {
    const spans = own.get(one)
    if (!spans) return
    const from = propertiesEnd(xml, one.start, 'w:pPr'), text = spans.map(([start, end]) => xml.slice(start, end))
    const rest = countedChanges(applied(xml.slice(from, one.end), spans.map(([start, end]) => [start - from, end - from, '']))), fewer = countedChanges(xml.slice(from, one.end)) - rest
    const alone = Math.min(fewer, text.reduce((sum, part) => sum + countedChanges(part), 0))
    found.push([i, k, { kept: text.join('').replaceAll('</w:r>', KEPT + '</w:r>'), own: alone, joined: fewer - alone, rest }])
  }))
  return found
}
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
      // A run without content only holds the place where the change ended, at the start of the next paragraph.
      if (/^<w:r(?: [^>]*)?>\s*(?:<w:rPr\/>|<w:rPr>(?:(?!<\/w:rPr>)[^])*<\/w:rPr>)?\s*<\/w:r>$/.test(run)) continue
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
  for (const m of xml.matchAll(/<\/w:ins>(?:\s|<w:(?:bookmark|(?:comment|moveFrom|moveTo)Range)(?:Start|End) [^>]*\/>)*<\/w:p>\s*(?=<w:p[ >])/g)) {
    const before = lastStart(xml, m.index, 'w:ins'), paragraph = lastStart(xml, m.index, 'w:p'), next = m.index + m[0].length
    if (/<w:(?:ins|moveTo) /.test(xml.slice(paragraph, propertiesEnd(xml, paragraph, 'w:pPr')))) continue
    const first = propertiesEnd(xml, next, 'w:pPr'), at = first + xml.slice(first, first + 2000).match(/^(?:\s|<w:(?:bookmark|(?:comment|moveFrom|moveTo)Range)(?:Start|End) [^>]*\/>)*/)[0].length
    const tag = xml.startsWith('<w:ins ', at) ? xml.slice(at, tagEnd(xml, at)) : '', author = attr(tag, 'w:author')
    if (author === undefined || before === renamed || author !== attr(xml.slice(before, tagEnd(xml, before)), 'w:author')) continue
    const end = at + tag.indexOf('w:author="') + 'w:author="'.length + author.length
    edits.push([end, end, OTHER_AUTHOR])
    renamed = at
  }
  return applied(xml, edits)
}

/**
 * Tells two changes next to each other apart that one author made within a minute: the engine makes one of the two and
 * writes the time of one for both, so a mark that belongs to the other is not found again. Neither cells, rows, the end
 * of a section nor any paragraph end keeps them apart for it. Done after the names above, and with two characters, so
 * that none of those comes out twice.
 */
function nameCloseTimes(xml) {
  const open = [], edits = []
  let last = new Map(), mark = []
  const change = (tag, at) => {
    const author = attr(tag, 'w:author')
    return { key: tag.slice(0, tag.indexOf(' ')) + '|' + author, time: Date.parse(attr(tag, 'w:date')), at: at + tag.indexOf('w:author="') + 'w:author="'.length + author?.length }
  }
  const next = changes => {
    const now = new Map()
    for (const one of changes) {
      const before = last.get(one.key)
      if (one.other === undefined) {
        one.other = !!before && before.other !== (before.time !== one.time && Math.abs(before.time - one.time) <= 60000)
        if (one.other && one.at) edits.push([one.at, one.at, OTHER_AUTHOR + OTHER_AUTHOR])
      }
      now.set(one.key, one)
    }
    last = now
  }
  const tags = new RegExp(TRACKED_TAG.source + '|<w:r(?=[ >])|<w:pPr>|</w:p>', 'g')
  for (let m; (m = tags.exec(xml));) {
    const [tag] = m
    if (tag === '</w:p>') { if (mark.length) next(mark); mark = [] }
    else if (tag === '<w:r') next(open)
    else if (tag === '<w:pPr>') {
      const end = elementEnd(xml, m.index, 'w:pPr')
      if (end < 0) return xml
      const own = [OWN_CHANGES, FORMER].reduce((rest, former) => rest.replace(former, part => GONE.repeat(part.length)), xml.slice(m.index, end))
      mark = [...own.matchAll(/<w:(?:ins|del|moveFrom|moveTo) [^>]*>/g)].map(found => change(found[0], m.index + found.index))
      tags.lastIndex = end
    } else if (tag[1] === '/') open.pop()
    else open.push(change(tag, m.index))
  }
  return applied(xml, edits.sort((a, b) => a[0] - b[0]))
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
const DRAWN = /<w:(?:pict|object|drawing)[\s>]/, HEADERS = /\/(?:header|footer)$/, SETTINGS = /\/settings$/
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
 * restoreFromEngine needs for this document's exports (null = nothing to put back). `formulas`: number the formulas too.
 */
export async function shapeForEngine(source, { formulas = true } = {}) {
  try {
    let bytes = asBytes(source)
    if (!isPackage(bytes)) return { bytes: source, state: null }
    const given = bytes
    const xml = await readZipEntryText(bytes, DOCUMENT)
    if (xml === MISSING_PART) return { bytes: source, state: null }
    if (!editable(xml)) {
      // Opened as it is; what the engine makes of its drawings is looked at all the same.
      const shapes = watched(await looksOf(bytes), new Map(), await layersOfAll(bytes)), leaders = []
      let sizes = null
      for (const name of await storiesOf(bytes, HEADERS)) {
        const part = await readZipEntryText(bytes, name)
        if (typeof part === 'string' && DRAWN.test(part)) { sizes = sizesOf(plain(part), sizes || undefined); leadersOf(plain(part), leaders) }
      }
      return { bytes: source, state: shapes || sizes ? { ...NOTHING(), shapes, sizes, leaders } : null }
    }
    const headers = await targetsOf(bytes, DOCUMENT, HEADERS), text = new Map(), done = new Map()
    const sections = [], frames = [], marks = [], gaps = [], gapToken = Math.random().toString(36).slice(2, 10), leaders = [], looks = [], bends = new Map()
    const store = formulaStore(), numbered = part => formulas ? markFormulas(insertsOutside(part), store) : insertsOutside(part)
    let sizes = null, joined = false
    let pictures = 0, known = false, elsewhere = false, tables = xml.includes('</w:tbl>'), mode = '', nested = false, numbers = false, filled = false
    const beside = noneBeside(), letters = new Map(), moves = []
    let weights
    const drawnIn = part => { if (DRAWN.test(part)) { sizes = sizesOf(part, sizes || undefined); leadersOf(part, leaders) } }
    const lined = async (source, kind) => {
      const part = measureOutlines(source)
      drawnIn(part)
      if (part.includes('<v:')) weights ??= (await settingsOf(bytes))[1] || ''
      return widenLines(part, usualWeight(weights, kind))
    }
    const count = part => {
      for (const [text, look] of boxLettersOf(part)) letters.set(text, look)
      for (const p of floatingPictures(part)) { if (p.tracked) pictures++; if (p.left >= 0 || p.right >= 0) known = true }
      besideOf(part, beside)
    }
    // Read with the characters fillEnds puts in, so that an empty paragraph can be told from one whose change was accepted.
    const noteMarks = (part, name) => {
      const kind = partOfFile(name), hollows = hollowsOf(part), own = marksOf(unsigned(name, xml)(fillEnds(withoutHollow(part))), kind === 'header' || hollows.length > 0)
      for (const [list, place, hollow] of hollows) own.lists[list][place].hollow = hollow
      if (own) own.some ||= hollows.length > 0
      if (own) marks.push({ ...own, part: kind })
      if (EMPTY_CELLS.test(part) && !part.includes(JOINER)) joined = true
    }
    // With the signs written as change writes them: a sign is no word, its letter would be one.
    noteMarks(restoreSigns(xml), DOCUMENT)
    const named = part => {
      const next = part.includes(OTHER_AUTHOR) ? part : nameCloseTimes(nameNestedAuthors(nameNeighbourAuthors(part)))
      if (next !== part) nested = true
      const full = fillEnds(next, true)
      if (full !== next) filled = true
      return nameDirections(full)
    }
    for (const [id, name] of headers) {
      if (!done.has(name)) {
        const part = await readZipEntryText(bytes, name)
        done.set(name, editable(part) ? visible(part, /r:(?:embed|id)=/.test(part) ? await targetsOf(bytes, name) : new Map()) : '')
        looks.push(...looksIn(part, false))
        if (editable(part)) {
          count(part)
          noteMoves(part, moves)
          bendsOf(part, bends)
          elsewhere ||= TRACKS.test(part)
          tables ||= part.includes('</w:tbl>')
          noteMarks(closeFloatingTable(part), name)
          const drawn = await lined(part, 'w:hdrShapeDefaults')
          bytes = await rewritten(bytes, name, part, () => named(shapeGaps(closeFloatingTable(positiveGradients(dropCopiedGoBacks(numbered(withoutHollow(drawn))))), gapToken, gaps)))
        } else if (typeof part === 'string') drawnIn(plain(part))
      }
      text.set(id, done.get(name))
    }
    noteMoves(xml, moves)
    // One without marks matters only beside one that has some: it may say the same.
    if (!marks.some(one => one.part === 'header' && one.some)) marks.splice(0, Infinity, ...marks.filter(one => one.part !== 'header'))
    looks.push(...boxesOf(xml, true))
    bendsOf(xml, bends)
    const shapes = watched(looks, bends, await layersOfAll(given))
    const formatted = xml.includes('<w:pPrChange'), signs = hasOwnMarks(xml)
    let next = positiveGradients(dropCopiedGoBacks(numbered(withoutHollow(await lined(xml, 'w:shapeDefaults')))))
    if (PAGE_BREAK.test(next) && NO_BREAK_BEFORE.test(next)) next = keepPageBreaks(next, await readZipEntryText(bytes, 'word/styles.xml'))
    if (/<w:(?:footnote|endnote)Reference\s/.test(next)) {
      next = splitNoteRuns(next)
      for (const name of ['word/footnotes.xml', 'word/endnotes.xml']) {
        const notes = await readZipEntryText(bytes, name)
        if (typeof notes === 'string') drawnIn(plain(notes))
        if (notes === MISSING_PART || !editable(notes)) continue
        const freed = notes.includes(OF_NUMBER) ? notes : freeNumbers(notes)
        numbers ||= freed !== notes
        besideOf(freed, beside)
        noteMoves(notes, moves)
        elsewhere ||= TRACKS.test(notes)
        noteMarks(notes, name)
        bytes = await rewritten(bytes, name, notes, () => named(shapeGaps(dropMarks(plainNoteControls(dropCopiedGoBacks(numbered(withoutHollow(freed)))), xml, name.slice(5, -5)), gapToken, gaps)))
      }
    }
    if (/<w:delText[\s>]/.test(next)) next = gatherDeletedText(next)
    next = shapeFrames(next, elsewhere, Math.random().toString(36).slice(2, 10), frames)
    next = shapeGaps(next, gapToken, gaps)
    if (next.includes('<w:sectPr')) next = shapeSections(next, text, Math.random().toString(36).slice(2, 10), sections)
    count(next)
    next = restoreSigns(named(next))
    bytes = await rewritten(bytes, DOCUMENT, xml, () => next)
    if (next.includes(BLANK)) bytes = await addBlanks(bytes, next)
    const [name, settings] = await settingsOf(bytes), mirror = !!name && on(settings, MIRROR)
    const parts = tables ? await partsOf(bytes) : new Map(), look = tables && await readZipEntryText(bytes, STYLES), styles = typeof look === 'string' ? look : '', indents = indentsOf(parts, styles)
    if (tables && name && (mode = olderMode(settings)) && ![...parts.values()].some(endsInBlank)) mode = ''
    if (mode) {
      bytes = await rewritten(bytes, name, settings, s => s.replace(MODE, ''))
      for (const [part, text] of parts) bytes = await rewritten(bytes, part, text, x => outdent(x, styles))
    }
    return { bytes: bytes === given ? source : bytes, state: sections.length || frames.length || marks.length || joined || gaps.length || pictures || formatted || mode || mirror || nested || numbers || filled || signs || leaders.length || sizes || beside.outside.size || letters.size || shapes || indents || moves.length || store.kept.size ? { formulas: store.kept.size ? [store] : [], sections, frames, marks, joined, gaps, pictures, known, formatted, mode, mirror: mirror && {}, nested, numbers, filled, signs, leaders, sizes, beside, letters, shapes, indents, moves } : null }
  } catch (error) {
    console.warn('[docx-shape] opened as is:', error)
    return { bytes: source, state: null }
  }
}

const STYLES = 'word/styles.xml', STORIES = /\/(?:header|footer|footnotes|endnotes)$/
const storiesOf = async (bytes, type) => [DOCUMENT, ...new Set((await targetsOf(bytes, DOCUMENT, type)).values())]
/** The text of each part with words that can be reworded, by name. */
async function partsOf(bytes) {
  const parts = new Map()
  for (const name of await storiesOf(bytes, STORIES)) {
    const xml = await readZipEntryText(bytes, name)
    if (editable(xml)) parts.set(name, xml)
  }
  return parts
}
/**
 * Whether an export holds tracked paragraph formatting, next to which the engine can leave out other changes, and whether it
 * holds something Word would show otherwise (docxBoxLook.js, placeOldFormats).
 */
async function lookThrough(source) {
  const found = { formatted: false, looks: false }
  try {
    const bytes = asBytes(source)
    if (!isPackage(bytes) || await readZipEntryText(bytes, DOCUMENT) === MISSING_PART) return found
    for (const name of await storiesOf(bytes, STORIES)) {
      const xml = await readZipEntryText(bytes, name)
      if (typeof xml !== 'string') continue
      found.formatted ||= xml.includes('<w:pPrChange')
      found.looks ||= xml.includes('<w:rPrChange') || looksOtherwise(xml)
      if (found.formatted) break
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
 * parts rewritten; `tell` the number of marks of paragraph ends and rows that could not be put back for certain, and of those
 * that went with their change, and is not called when there is none. `opening`: this is the export made right after opening;
 * it shows what the engine changes by itself. Throws when the added marks cannot all be taken out.
 */
export async function restoreFromEngine(exported, state, revisions = [], changed = new Set(), tell = () => {}, opening = false) {
  if (state) state.gapLost = state.moveLost = false
  const sizes = state?.sizes ? sizesOf('') : null
  let unturned = false
  const all = revisions.length || state?.gaps.length || state?.pictures || state?.nested || state?.numbers || state?.filled || state?.leaders.length || state?.sizes || state?.beside.outside.size || state?.letters.size || state?.formatted || state?.looks || state?.moves.length || state?.formulas.length || state?.joined || state?.marks.some(one => one.part !== 'document')
  const headers = (state?.marks || []).filter(one => one.part === 'header')
  const settled = new Map()
  let missed = 0
  const laidOut = state?.sections.some(([, was]) => opening || was.marked || was.seen), mirror = opening || state?.mirror?.lost ? state?.mirror : null
  let bytes = asBytes(exported)
  if (!isPackage(bytes)) return exported
  // A part that cannot be read may hold our marks.
  const read = async name => {
    const xml = await readZipEntryText(bytes, name)
    if (xml === null) throw Error('Not read: ' + name)
    return xml
  }
  // With nothing to put back a part that cannot be read stays as the engine wrote it. What is kept of the sections and the
  // mirrored margins is in the document alone.
  const lenient = !all && !state?.frames.length && !state?.marks.length && !state?.joined && !state?.mode && !state?.signs, own = !lenient || laidOut || !!mirror
  if (own) for (const name of [DOCUMENT, 'word/_rels/document.xml.rels']) await read(name)
  const change = (xml, name) => {
    let next = revisions.length ? restoreRevisions(xml, revisions) : xml
    if (state?.nested) next = next.replace(new RegExp('( w:author="[^"]*?)' + OTHER_AUTHOR + '+"', 'g'), '$1"')
    if (state?.beside.outside.size && next.includes(' w:author="')) next = releaseNeighbours(next, state.beside)
    if (state?.numbers && next.includes(OF_NUMBER)) next = returnNumbers(next)
    if (state?.leaders.length) next = turnLeaders(next, state.leaders)
    if (state?.pictures) next = dropPictureMarks(next, state.known)
    if (state?.letters.size) next = restorePlace(restoreLetters(next, state.letters), state.letters)
    next = restoreDirections(restoreMargins(next), state?.letters)
    next = placeOldFormats(next)
    if (state?.signs) next = restoreSigns(dropDoubled(next))
    if (state?.frames.length) next = restoreFrames(next, state.frames)
    if (state?.gaps.length) next = dropGapMarks(next, state)
    return laidOut ? restoreSections(next, state.sections, opening && name === DOCUMENT) : next
  }
  for (const name of await storiesOf(bytes, STORIES)) {
    const xml = lenient && !(own && name === DOCUMENT) ? await readZipEntryText(bytes, name) : await read(name)
    const seen = state?.signs ? unsigned(name, await read(DOCUMENT)) : undefined
    if (editable(xml)) bytes = await rewritten(bytes, name, xml, text => {
      let next = change(state?.joined ? dropJoiners(text) : text, name)
      if (state?.marks.length) {
        // Those the engine wrote would keep an empty paragraph from being told as one.
        next = withoutHollow(next)
        const own = marksFor(name, next, state.marks)
        // None of the opened headers for certain: any of them may be meant whose changes are still in it.
        if (!own) missed += Math.max(...headers.map(marks => marksCount(marks, changesIn(next))))
        own?.forEach((marks, nth) => {
          // Without these marks the rest of the export is still right, and none of ours is in it, so only they stay out.
          try { next = restoreMarks(next, marks, nth, (left, gone) => { missed += left; settled.set(marks, Math.max(gone, settled.get(marks) || 0)) }, seen) } catch (error) {
            console.warn('[docx-shape] tracked paragraph ends and rows left out:', error)
            missed += marksCount(marks)
          }
        })
      }
      next = withoutHollow(state?.filled && next.includes(FILL) ? dropFill(next) : next)
      if (state?.moves.length) next = pairMoves(next, state.moves, () => { state.moveLost = true })
      // Last: a formula of the file may hold FILL itself.
      return state?.formulas.length ? restoreFormulas(next, state.formulas) : next
    }, changed)
    if (typeof xml === 'string' && DRAWN.test(xml)) {
      // A part that is not reworded is measured all the same, and holds the save back when it has a leader to turn.
      const clean = plain(xml)
      if (sizes) sizesOf(clean, sizes)
      unturned ||= !editable(xml) && !!state?.leaders.length && turnLeaders(clean, state.leaders) !== clean
    }
  }
  if (state) Object.assign(state, { measured: sizes, unturned })
  // Of a header written several times only one is counted.
  const gone = [...settled.values()].reduce((sum, n) => sum + n, 0)
  if (missed || gone) tell(missed, gone)
  for (const kind of state?.signs ? ['footnote', 'endnote'] : []) {
    const marks = signsOf(await read(DOCUMENT), kind), part = 'word/' + kind + 's.xml', xml = marks.size && await read(part)
    if (editable(xml)) bytes = await rewritten(bytes, part, xml, notes => restoreNoteSigns(notes, kind, marks), changed)
  }
  const [name, settings] = state?.mode || mirror ? await settingsOf(bytes, read) : []
  if (mirror && opening) mirror.lost = !!name && !on(settings, MIRROR)
  if (name) bytes = await rewritten(bytes, name, settings, s => { s = state.mode ? restoreMode(s, state.mode) : s; return mirror ? withMirror(s) : s }, changed)
  return bytes
}

/** The text boxes and WordArt of one part. A part with comments is not reworded, but looked at all the same. */
const looksIn = (xml, body) => typeof xml === 'string' ? boxesOf(plain(xml), body) : []
/** The text boxes and WordArt of a whole file, as shapeForEngine collects them. */
async function looksOf(bytes) {
  const looks = []
  for (const name of await storiesOf(bytes, HEADERS)) {
    looks.push(...looksIn(await readZipEntryText(bytes, name), name === DOCUMENT))
  }
  return looks
}
/** What floats in a file, part by part, and where its headers and footers stand, as utils/docxShapeLayers.js compares them. */
async function layersOfAll(bytes) {
  const xml = await readZipEntryText(bytes, DOCUMENT), ids = await targetsOf(bytes, DOCUMENT, HEADERS)
  const { count, at } = ids.size && typeof xml === 'string' ? placesOf(plain(xml)) : { count: 0, at: new Map() }, parts = new Map()
  for (const [id, name] of [['', DOCUMENT], ...ids]) {
    if (!parts.has(name)) {
      const part = name === DOCUMENT ? xml : await readZipEntryText(bytes, name), text = typeof part === 'string' && /<(?:wp:anchor|w:pict|w:object)[\s>]/.test(part) ? plain(part) : ''
      const places = new Set()
      parts.set(name, { name, kind: name === DOCUMENT ? 'body' : typeof part === 'string' && /<w:ftr[\s>]/.test(part) ? 'footer' : 'header', places, layers: layersOf(text) })
    }
    for (const place of at.get(id) || []) parts.get(name).places.add(place)
  }
  return { count, parts: [...parts.values()] }
}
/** What to compare with the export made on opening; null when nothing in the file can go wrong. */
const watched = (looks, bends, layers) => {
  const inFront = layers.parts.some(p => p.layers.some(l => !l.behind))
  return worthWatching(looks) || inFront ? { looks: worthWatching(looks) ? looks : [], bends, layers: inFront ? layers : null } : null
}
/** Keeps with `shapes` what opening alone did to them, for the saves to come, and which bent words to bend again in them. */
async function noteTurned(shapes, baseline) {
  try {
    if (shapes.layers) shapes.sent = sentBehind(shapes.layers, await layersOfAll(asBytes(baseline)))
    if (!shapes.looks.length) return
    const opened = await looksOf(asBytes(baseline)), turned = turnedBoxes(shapes.looks, opened)
    if (turned.length) Object.assign(shapes, { turned, opened, bent: new Map([...shapes.bends].filter(([words, bend]) => bend && turned.some(t => t.art === words))) })
  } catch (error) { console.warn('[docx-shape] shapes not compared:', error) }
}

/** An export with the boxes back in front and the words bent again, where opening alone changed that; `shapes.left`: whether one is in a part that is not reworded. */
async function putShapesRight(bytes, shapes, changed) {
  const { turned, opened, bent, sent } = shapes, behind = sent ? stillBehind(await layersOfAll(bytes), sent) : new Map()
  shapes.left = false
  const lifts = turned?.some(t => t.lift), all = bent?.size || behind.size
  for (const name of all ? await storiesOf(bytes, HEADERS) : lifts ? [DOCUMENT] : []) {
    const xml = await readZipEntryText(bytes, name), layers = behind.get(name) || []
    if (editable(xml)) bytes = await rewritten(bytes, name, xml, x => {
      // Bending moves what comes after it, so the places found are used first.
      const next = bringForward(lifts && name === DOCUMENT ? liftBoxes(x, turned, opened) : x, layers)
      return bent ? bendAgain(next, bent) : next
    }, changed)
    else shapes.left ||= layers.length > 0
  }
  return bytes
}

/** An export with the indents back that opening alone changed; `learn`: it is the one made on opening. */
async function putIndentsRight(bytes, indents, changed, learn) {
  if (!indents || !learn && !indents.learned) return bytes
  const parts = await partsOf(bytes)
  if (learn) learnIndents(indents, parts)
  for (const [name, xml] of keepIndents(indents, parts)) bytes = await rewritten(bytes, name, parts.get(name), () => xml, changed)
  return bytes
}

/** Whether a save still shows its shapes the way opening left them. One that cannot be compared is not held back. */
async function showsTurned({ turned, opened, left } = {}, bytes) {
  try {
    return !!left || !!turned && stillTurned(turned, opened, await looksOf(asBytes(bytes)))
  } catch (error) { console.warn('[docx-shape] shapes not compared:', error) }
  return false
}
/** Whether a save has drawings many times as large as in the file, by the engine's doing: '' for not, 'huge' for a size that Word cannot open, else 'large'. */
function grownOf({ sizes, measured, blown, compared }) {
  if (!sizes || !measured) return ''
  if (beyondWord(measured, sizes)) return 'huge'
  return beyondInside(measured, sizes) || blown && stillBlown(measured, blown) || (compared || !blown) && outgrown(measured, sizes) ? 'large' : ''
}

// ---- the relay

const FILES = { load_document: ['bytes'], compare_document: ['baseBytes'],
  build_comparison_document: ['baseBytes', 'revisedBytes'], build_merge_draft: ['baseBytes', 'otherBytes', 'mainBytes'] }

const NOTHING = () => ({ own: false, formulas: [], sections: [], frames: [], marks: [], joined: false, gaps: [], pictures: 0, known: false, formatted: false, mode: '', mirror: false, nested: false, numbers: false, filled: false, signs: false, leaders: [], sizes: null, beside: noneBeside(), letters: new Map(), looks: false, shapes: null, indents: null, moves: [] })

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
      const learn = on => { for (const store of (opened || state).formulas) store.learning = on }
      try {
        learn(true)
        const own = opened || state, found = await lookThrough(baselineBytes)
        const arg = { ...own, looks: found.looks || found.formatted }
        let bytes = await restoreFromEngine(baselineBytes, arg, baselineRevisionMarks || [], changed, undefined, true)
        if (own.sizes) own.blown = blownUp(arg.measured, own.sizes)
        if (state.shapes) {
          await noteTurned(state.shapes, bytes)
          bytes = await putShapesRight(asBytes(bytes), state.shapes, changed)
        }
        if (state.indents) bytes = await putIndentsRight(asBytes(bytes), state.indents, changed, true)
        const refusal = changed.size && await (await import('./docxSaveGuard.js')).recheckRewritten({ success: true, bytes: baselineBytes }, bytes, changed)
        if (!refusal) return { ...rest, baselineBytes: bytes }
        return { ...rest, baselineError: refusal.code || 'baseline restore failed' }
      } catch (error) {
        console.warn('[docx-shape] baseline not put back:', error)
        return { ...rest, baselineError: 'baseline restore failed' }
      } finally { learn(false) }
    }
    if (action !== 'export_document' || !result?.success || !result.bytes) return result
    // Paragraph formatting tracked since the file was opened: known from the first export that holds it, asked for again.
    const { formatted, looks } = exporting.formatted ? {} : await lookThrough(result.bytes)
    if (looks) exporting.looks = true
    if (formatted) {
      exporting.formatted = true
      if (closed) return executeCommand(action)
      result = await send(true)
      if (!result?.success || !result.bytes) return result
    }
    const { revisionMarks, ...rest } = result
    // The save was checked before this: what is rewritten here is checked again, and never sent out broken or with a mark.
    const changed = new Set()
    const guard = () => import('./docxSaveGuard.js')
    let bytes, refusal, unplaced = 0, settled = 0
    for (const store of exporting.formulas) store.lost = false
    try {
      bytes = await restoreFromEngine(result.bytes, exporting, revisionMarks, changed, (left, gone) => { unplaced = left; settled = gone })
      const lost = exporting.gapLost || exporting.moveLost, grown = grownOf(exporting), { unturned } = exporting
      if (exporting.shapes) bytes = await putShapesRight(asBytes(bytes), exporting.shapes, changed)
      if (exporting.indents?.learned) bytes = await putIndentsRight(asBytes(bytes), exporting.indents, changed)
      if (changed.size) refusal = await (await guard()).recheckRewritten(result, bytes, changed)
      if (!refusal && (lost || grown || unturned || await showsTurned(exporting.shapes || undefined, bytes))) refusal = { ...await (await guard()).refusedWithCopy({ ...result, bytes }, { checked: true }), ...(grown === 'huge' && { reason: 'hugeDrawing' }) }
    } catch (error) {
      console.warn('[docx-shape] not saved:', error)
      refusal = await (await guard()).refusedWithCopy(result, { checked: true })
    }
    if (closed || refusal) return closed ? executeCommand(action) : refusal
    const more = { ...(exporting.formulas.some(store => store.lost) ? { formulasLost: true } : {}), ...(rest.size != null && bytes !== result.bytes ? { size: bytes.length } : {}) }
    // Told only of a document as it was opened: one built from several is compared with none of them when it is saved.
    if ((unplaced || settled) && exporting.own) return { ...rest, bytes, ...more, ...(unplaced && { unplacedRevisions: unplaced }), ...(settled && { settledRevisions: settled }) }
    return bytes === result.bytes && !revisionMarks ? result : { ...rest, bytes, ...more }
  }
  return {
    dispose(...args) { closed = true; return dispose(...args) },
    executeCommand(action, params = {}, callOpts) {
      const files = (FILES[action] || []).filter(key => params?.[key]?.byteLength || params?.[key]?.length)
      const blank = action === 'load_document' && !files.length && (params?.blank || params?.bytes !== undefined) ? NOTHING() : undefined
      if (!files.length && !waiting) return run(action, params, callOpts, blank)
      let result
      const turn = waiting = Promise.all([waiting, ...files.map(key => shapeForEngine(params[key], { formulas: action === 'load_document' }))]).then(([, ...shaped]) => {
        if (waiting === turn) waiting = null
        const next = { ...params }
        files.forEach((key, i) => { next[key] = shaped[i].bytes })
        const states = shaped.map(s => s.state).filter(Boolean)
        // Only the file that is being edited is held to its gaps, not one it is compared with or made from.
        if (action !== 'load_document') for (const s of states) Object.assign(s, { gaps: s.gaps.map(([name]) => [name, []]), moves: s.moves.map(move => ({ ...move, held: false })) })
        // A comparison against an older version keeps the open document, and so what its export needs.
        if (action === 'compare_document') states.push(state)
        result = run(action, files.length ? next : params, callOpts, files.length ? {
          own: action === 'load_document' || action === 'compare_document' && state.own,
          formulas: states.flatMap(s => s.formulas), sections: states.flatMap(s => s.sections), frames: states.flatMap(s => s.frames), marks: action === 'compare_document' ? state.marks : states.flatMap(s => s.marks), gaps: states.flatMap(s => s.gaps), joined: states.some(s => s.joined), pictures: states.reduce((n, s) => n + s.pictures, 0), known: states.some(s => s.known), formatted: states.some(s => s.formatted),
          nested: states.some(s => s.nested), numbers: states.some(s => s.numbers), filled: states.some(s => s.filled), signs: states.some(s => s.signs), leaders: states.flatMap(s => s.leaders), sizes: joinSizes(states.map(s => s.sizes).filter(Boolean)), blown: action === 'compare_document' ? state.blown : undefined, compared: action === 'compare_document', beside: noneBeside(states.map(s => s.beside)), letters: new Map(states.flatMap(s => [...s.letters])), moves: states.flatMap(s => s.moves),
          ...(action === 'compare_document' ? { mode: state.mode, mirror: state.mirror } : { mode: states[0]?.mode || '', mirror: states[0]?.mirror || false }),
          indents: action === 'compare_document' ? state.indents : action === 'load_document' ? states[0]?.indents || null : null,
          shapes: action === 'compare_document' ? state.shapes : action === 'load_document' ? states[0]?.shapes || null : null,
        } : blank)
      })
      return turn.then(() => result)
    },
  }
}
