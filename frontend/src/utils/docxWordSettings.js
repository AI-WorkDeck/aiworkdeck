// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

/**
 * The layout settings of word/settings.xml that the engine does not write (dev-board#2775). Without them Word breaks the
 * lines of a contract written in WPS elsewhere, draws its blanks shorter, and may give it another number of pages.
 * What the opened file had and the saved one lacks goes back as it was written, `w:val="0"` included. What the saved one
 * has too stays as saved; what the opened file lacks is not added. Anything that cannot be read leaves the save as it was.
 */
import { MISSING_PART, readZipEntryText, rewriteZipPart } from './docxAppProps.js'

const SETTINGS = 'word/settings.xml'
const WORD = new Set(['http://schemas.openxmlformats.org/wordprocessingml/2006/main', 'http://purl.oclc.org/ooxml/wordprocessingml/main'])
const KEPT = ['noPunctuationKerning', 'characterSpacingControl', 'noLineBreaksAfter', 'noLineBreaksBefore']

// The order the schema gives (ECMA-376, CT_Settings up to w:compat, and CT_Compat). Everything else comes after these.
const SETTINGS_ORDER = `writeProtection view zoom removePersonalInformation removeDateAndTime doNotDisplayPageBoundaries
  displayBackgroundShape printPostScriptOverText printFractionalCharacterWidth printFormsData embedTrueTypeFonts embedSystemFonts
  saveSubsetFonts saveFormsData mirrorMargins alignBordersAndEdges bordersDoNotSurroundHeader bordersDoNotSurroundFooter gutterAtTop
  hideSpellingErrors hideGrammaticalErrors activeWritingStyle proofState formsDesign attachedTemplate linkStyles stylePaneFormatFilter
  stylePaneSortMethod documentType mailMerge revisionView trackRevisions doNotTrackMoves doNotTrackFormatting documentProtection
  autoFormatOverride styleLockTheme styleLockQFSet defaultTabStop autoHyphenation consecutiveHyphenLimit hyphenationZone
  doNotHyphenateCaps showEnvelope summaryLength clickAndTypeStyle defaultTableStyle evenAndOddHeaders bookFoldRevPrinting
  bookFoldPrinting bookFoldPrintingSheets drawingGridHorizontalSpacing drawingGridVerticalSpacing displayHorizontalDrawingGridEvery
  displayVerticalDrawingGridEvery doNotUseMarginsForDrawingGridOrigin drawingGridHorizontalOrigin drawingGridVerticalOrigin
  doNotShadeFormData noPunctuationKerning characterSpacingControl printTwoOnOne strictFirstAndLastChars noLineBreaksAfter
  noLineBreaksBefore savePreviewPicture doNotValidateAgainstSchema saveInvalidXml ignoreMixedContent alwaysShowPlaceholderText
  doNotDemarcateInvalidXml saveXmlDataOnly useXSLTWhenSaving saveThroughXslt showXMLTags alwaysMergeEmptyNamespace updateFields
  hdrShapeDefaults footnotePr endnotePr compat`.split(/\s+/)
const COMPAT_ORDER = `useSingleBorderforContiguousCells wpJustification noTabHangInd noLeading spaceForUL noColumnBalance
  balanceSingleByteDoubleByteWidth noExtraLineSpacing doNotLeaveBackslashAlone ulTrailSpace doNotExpandShiftReturn
  spacingInWholePoints lineWrapLikeWord6 printBodyTextBeforeHeader printColBlack wpSpaceWidth showBreaksInFrames subFontBySize
  suppressBottomSpacing suppressTopSpacing suppressSpacingAtTopOfPage suppressTopSpacingWP suppressSpBfAfterPgBrk
  swapBordersFacingPages convMailMergeEsc truncateFontHeightsLikeWP6 mwSmallCaps usePrinterMetrics doNotSuppressParagraphBorders
  wrapTrailSpaces footnoteLayoutLikeWW8 shapeLayoutLikeWW8 alignTablesRowByRow forgetLastTabAlignment adjustLineHeightInTable
  autoSpaceLikeWord95 noSpaceRaiseLower doNotUseHTMLParagraphAutoSpacing layoutRawTableWidth layoutTableRowsApart
  useWord97LineBreakRules doNotBreakWrappedTables doNotSnapToGridInCell selectFldWithFirstOrLastChar applyBreakingRules
  doNotWrapTextWithPunct doNotUseEastAsianBreakRules useWord2002TableStyleRules growAutofit useFELayout useNormalStyleForList
  doNotUseIndentAsNumberingTabStop useAltKinsokuLineBreakRules allowSpaceOfSameStyleInTable doNotSuppressIndentation
  doNotAutofitConstrainedTables autofitToFirstFixedWidthCell underlineTabInNumList displayHangulFixedWidth splitPgBreakAndParaMark
  doNotVertAlignCellWithSp doNotBreakConstrainedForcedTable doNotVertAlignInTxbx useAnsiKerningPairs cachedColBalance`.split(/\s+/)
// The engine has already split the paragraphs this one stands for: back in the file, it would split them again at every opening.
const DONE = new Set(['splitPgBreakAndParaMark'])
const rank = (order, name) => { const at = order.indexOf(name); return at < 0 ? order.length : at }

const TAG = /<(\/?)(?:([\w.-]+):)?([\w.-]+)((?:\s+[\w.:-]+\s*=\s*(?:"[^"<]*"|'[^'<]*'))*)\s*(\/?)>/g

/** The w:settings element with its children, and those of w:compat; null when it is not one we can read. */
function readSettings(xml) {
  if (typeof xml !== 'string' || /<!|\uFFFD/.test(xml)) return null
  const open = []
  let root = null, last = xml.startsWith('<?') ? xml.indexOf('?>') + 1 : 0
  for (const match of xml.matchAll(TAG)) {
    const [tag, closing, prefix, name, attributes, empty] = match, start = match.index, end = start + tag.length
    if (xml.slice(last, start).includes('<')) return null
    last = end
    if (closing) {
      const node = open.pop()
      if (!node || node.name !== name || node.prefix !== prefix) return null
      node.inner = start
      node.end = end
      if (!open.length) return /\S/.test(xml.slice(end)) ? null : root
      continue
    }
    const node = { name, prefix, attributes, start, end, children: [], empty: !!empty }
    if (!open.length) {
      const space = prefix && new RegExp(`\\sxmlns:${prefix.replace(/[\\.-]/g, '\\$&')}\\s*=\\s*["']([^"']*)`).exec(attributes)
      if (root || name !== 'settings' || empty || !space || !WORD.has(space[1])) return null
      root = node
    } else open.at(-1).children.push(node)
    if (!empty) open.push(node)
  }
  return null
}

/** `saved` with the settings of `opened` it lacks, or null when there is nothing to put back. */
export function mergeWordSettings(opened, saved) {
  const from = readSettings(opened), to = from && readSettings(saved)
  if (!to) return null
  const edits = []
  const own = (parent, root) => parent ? parent.children.filter(child => child.prefix === root.prefix) : []
  // As it was written, under the prefix of the saved file. One that holds more than its own w: attributes is left out.
  const written = ({ name, attributes, children }) => {
    const names = [...attributes.matchAll(/([\w.:-]+)\s*=\s*(?:"[^"]*"|'[^']*')/g)].map(m => m[1])
    if (children.length || names.some(one => !one.startsWith(from.prefix + ':'))) return ''
    return `<${to.prefix}:${name}${attributes.replace(/(\s)[\w.-]+:([\w.-]+\s*=\s*(?:"[^"]*"|'[^']*'))/g, `$1${to.prefix}:$2`)}/>`
  }
  const lacking = (source, target, wanted) => {
    const has = new Set(own(target, to).map(child => child.name)), out = []
    for (const child of own(source, from)) {
      if (!wanted(child.name) || has.has(child.name)) continue
      const text = written(child)
      if (text) { has.add(child.name); out.push({ name: child.name, text }) }
    }
    return out
  }
  const place = (parent, order, found) => {
    for (const { name, text } of found) {
      const next = parent.children.find(child => child.prefix !== to.prefix || rank(order, child.name) > rank(order, name))
      edits.push({ at: next ? next.start : parent.inner, rank: rank(order, name), until: 0, text })
    }
  }
  const settings = lacking(from, to, name => KEPT.includes(name))
  const [compat, savedCompat] = [[from, from], [to, to]].map(([parent, root]) => own(parent, root).find(child => child.name === 'compat'))
  const switches = lacking(compat, savedCompat, name => COMPAT_ORDER.includes(name) && !DONE.has(name))
  if (switches.length) {
    if (savedCompat && !savedCompat.empty) place(savedCompat, COMPAT_ORDER, switches)
    else {
      const text = `<${to.prefix}:compat>${switches.sort((a, b) => rank(COMPAT_ORDER, a.name) - rank(COMPAT_ORDER, b.name)).map(one => one.text).join('')}</${to.prefix}:compat>`
      if (savedCompat) edits.push({ at: savedCompat.start, rank: rank(SETTINGS_ORDER, 'compat'), until: savedCompat.end, text })
      else settings.push({ name: 'compat', text })
    }
  }
  place(to, SETTINGS_ORDER, settings)
  if (!edits.length) return null
  let out = '', at = 0
  for (const edit of edits.sort((a, b) => a.at - b.at || a.rank - b.rank)) {
    out += saved.slice(at, edit.at) + edit.text
    at = Math.max(edit.at, edit.until)
  }
  return out + saved.slice(at)
}

// The commands that put another document into the editor. A comparison against an older version keeps the open one.
const OPENS = new Set(['load_document', 'build_comparison_document', 'build_merge_draft'])

/** An editor executor whose saved docx files keep the layout settings of the file that was opened. */
export function withWordSettings({ executeCommand, dispose }) {
  let open = { settings: null }, closed = false
  const settingsOf = async doc => {
    while (doc.failed) doc = doc.previous
    return doc.settings
  }
  return {
    dispose(...args) { closed = true; return dispose(...args) },
    executeCommand(action, params = {}, callOpts) {
      // load_document without bytes only changes who signs the revisions: the same document stays open.
      if (OPENS.has(action) && (action !== 'load_document' || params?.blank || params?.bytes !== undefined)) {
        const bytes = action === 'load_document' && (params?.bytes?.byteLength || params?.bytes?.length) ? params.bytes : null
        // Read from the bytes at once: the engine may be handed them for good.
        const doc = { settings: bytes && readZipEntryText(bytes, SETTINGS), previous: open }
        open = doc
        return Promise.resolve(executeCommand(action, params, callOpts)).then(result => {
          if (result?.success === false && !result.outcomeUnknown) {
            doc.failed = true
            if (open === doc) open = doc.previous
          } else doc.previous = null
          return result
        })
      }
      const sent = executeCommand(action, params, callOpts)
      if (action !== 'export_document') return sent
      const doc = open
      return Promise.resolve(sent).then(async result => {
        const key = result?.bytes ? 'bytes' : result?.copy ? 'copy' : null, settings = key && await settingsOf(doc)
        if (!settings || settings === MISSING_PART) return result
        const raw = result[key], given = raw instanceof ArrayBuffer ? new Uint8Array(raw) : raw
        const bytes = await rewriteZipPart(given, SETTINGS, text => mergeWordSettings(settings, text))
        if (closed) return executeCommand(action)
        return bytes === given ? result : { ...result, [key]: bytes, ...(key === 'bytes' && result.size != null && { size: bytes.length }) }
      })
    },
  }
}
