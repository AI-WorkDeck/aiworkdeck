// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Page number formats Writer does not have (dev-board#3158). It opens "- 1 -" and Chinese page numbers as "1" or as
// another Chinese format, and every save writes that into the file, touched or not:
//   the format of a section  <w:pgNumType w:fmt="numberInDash"/>  ->  decimal; chapter numbers (chapStyle) are gone
//   the format of a field    PAGE \* ArabicDash                   ->  PAGE
// So a save puts back what the opened file had, where it is certain which of its sections and fields that was. Page
// numbers stay live: only their format is put back, never a number.
import { fieldsOf, groupsOf } from './docxFieldNames.js'

const DOCUMENT = 'word/document.xml', RELS = 'word/_rels/document.xml.rels'
const PLACE = 'pages\0'
export const isPageName = name => name.startsWith(PLACE)
const PAGED = /^word\/(?:document|footnotes|endnotes|comments|header\d*|footer\d*)\.xml$/

// What Writer makes of a section's format; those not listed stay as they are.
const FORMATS = { iroha: 'irohaFullWidth', irohaFullWidth: 'iroha', decimalFullWidth2: 'decimalFullWidth', decimalEnclosedCircleChinese: 'decimalEnclosedCircle', ideographEnclosedCircle: 'decimalEnclosedCircle' }
for (const name of ['ideographDigital', 'japaneseCounting', 'taiwaneseCounting', 'chineseCounting', 'chineseCountingThousand']) FORMATS[name] = 'taiwaneseCountingThousand'
for (const name of ['hex', 'decimalHalfWidth', 'japaneseDigitalTenThousand', 'decimalEnclosedFullstop', 'decimalEnclosedParen', 'ideographZodiacTraditional', 'taiwaneseDigital', 'vietnameseCounting', 'numberInDash', 'hindiConsonants', 'hindiNumbers', 'hindiCounting', 'thaiNumbers', 'thaiCounting']) FORMATS[name] = 'decimal'
const written = format => FORMATS[format] || format

// A page field by its code as Writer writes it: the field, and one of four formats or Arabic.
const savedKey = code => {
  const [, name, rest] = code.match(/^\s*(PAGE|NUMPAGES)(?![^\s\\])([\s\S]*)$/i) || []
  return name && name.toUpperCase() + ' ' + (rest.match(/^\s+\\\*\s+(roman|ROMAN|alphabetic|ALPHABETIC|ARABIC)(?![^\s\\])/)?.[1] || '')
}
// The same for a code of the opened file, by what Writer makes of it: it writes Arabic in capitals, and ARABIC not at all.
const openedKey = code => /^\s*\w+\s+\\\*\s+Arabic(?![^\s\\])/.test(code) ? savedKey(code) && savedKey(code) + 'ARABIC' : savedKey(code)?.replace(/ARABIC$/, '')
const attribute = (tag, name) => tag.match(new RegExp('\\s' + name + '="([^"]*)"'))?.[1]

/** Reads the sections of a file as its tags come by, and whether a part has page fields. */
export function pageWatch() {
  const sections = []
  let earlier = false, reading = false, code = '', paged = false // earlier: in the section properties a tracked change keeps
  const value = (tag, name) => Object.values(tag.attributes).find(a => a.local === name)?.value
  return {
    sections,
    paged: () => paged,
    onText(text) { if (reading && !paged) paged = /PAGE/i.test(code = (code + text).slice(-200)) },
    onTag(tag) {
      const name = tag.local
      reading = name === 'instrText' || name === 'delInstrText'
      if (name === 'fldSimple') paged ||= /PAGE/i.test(value(tag, 'instr') || '')
      else if (name === 'sectPrChange') earlier = true
      else if (earlier) return
      else if (name === 'sectPr') sections.push({ refs: {} })
      else if (name === 'background') sections.background ??= ['color', 'themeColor', 'themeTint', 'themeShade'].filter(key => /^\w+$/.test(value(tag, key) || '')).map(key => ` w:${key}="${value(tag, key)}"`).join('')
      else if (!sections.length) return
      else if (name === 'headerReference' || name === 'footerReference') sections.at(-1).refs[name.slice(0, 6) + ' ' + (value(tag, 'type') || 'default')] = value(tag, 'id')
      else if (name === 'titlePg') sections.at(-1).titlePg = !/^(?:0|false|off)$/.test(value(tag, 'val') || '')
      else if (name === 'pgNumType') Object.assign(sections.at(-1), { format: value(tag, 'fmt'), chapStyle: value(tag, 'chapStyle'), chapSep: value(tag, 'chapSep') })
    },
    onClose(tag) { if (tag.local === 'sectPrChange') earlier = false },
  }
}
/** The same for a saved file: Writer's own tags, with the place of each page number format. */
function sectionsOf(xml) {
  const sections = []
  let earlier = false
  for (const m of xml.matchAll(/<\/?w:(sectPrChange|sectPr|headerReference|footerReference|pgNumType)(?=[\s/>])[^>]*>/g)) {
    const [tag, name] = m
    if (name === 'sectPrChange') earlier = !tag.startsWith('</') && !tag.endsWith('/>')
    else if (earlier || tag.startsWith('</')) continue
    else if (name === 'sectPr') sections.push({ refs: {} })
    else if (!sections.length) continue
    else if (name === 'pgNumType') Object.assign(sections.at(-1), { tag, at: m.index, format: attribute(tag, 'w:fmt') })
    else sections.at(-1).refs[name.slice(0, 6) + ' ' + (attribute(tag, 'w:type') || 'default')] = attribute(tag, 'r:id')
  }
  return sections
}
async function partNames(zip) {
  const names = new Map()
  for (const [tag] of (await zip.file(RELS)?.async('string') || '').matchAll(/<Relationship\s[^>]*>/g)) {
    const target = attribute(tag, 'Target') || ''
    names.set(attribute(tag, 'Id'), target.startsWith('/') ? target.slice(1) : 'word/' + target)
  }
  return names
}
/** The part each section shows for each kind of header and footer: its own or the one of the section before. */
function partsShown(sections, names) {
  let current = {}
  return sections.map(({ refs }) => {
    current = { ...current }
    for (const [kind, id] of Object.entries(refs)) if (names.has(id)) current[kind] = names.get(id)
    return current
  })
}

/** What a save has to know of the opened file, as one name for the set of such things; none if Writer keeps it all. */
export async function pageNames(zip, sections, paged) {
  const codes = {}
  let changed = sections.some(({ format, chapStyle }) => chapStyle || written(format) !== format)
  for (const part of paged) {
    const list = fieldsOf(await zip.file(part).async('string'), openedKey).map(({ key, code }) => [key, code])
    if (list.length) codes[part] = list
    changed ||= list.some(([key, code]) => code.trim() !== key.trim().replace(' ', ' \\* '))
  }
  if (!changed) return []
  const shown = partsShown(sections, await partNames(zip))
  return [PLACE + JSON.stringify({ codes, sections: sections.map(({ format, chapStyle, chapSep }, i) => ({ format, chapStyle, chapSep, shown: shown[i] })) })]
}

function restoreSections(xml, opened) {
  const now = sectionsOf(xml), key = section => written(section.format || 'decimal')
  const looks = ({ format, chapStyle, chapSep }) => JSON.stringify([format || 'decimal', chapStyle, chapSep])
  const fits = (section, i) => (section.format || 'decimal') === key(opened[i])
  const aligned = now.length === opened.length
  let out = '', at = 0
  now.forEach((section, i) => {
    if (!section.tag || aligned && !fits(section, i)) return
    const possible = aligned ? [opened[i]] : opened.filter(one => key(one) === (section.format || 'decimal'))
    if (new Set(possible.map(looks)).size !== 1) return
    const { format, chapStyle, chapSep } = possible[0]
    if (!chapStyle && (!format || format === section.format)) return
    const kept = section.tag.replace(/\sw:(?:fmt|chapStyle|chapSep)="[^"]*"/g, '')
    const own = Object.entries({ fmt: format || section.format, chapStyle, chapSep }).map(([name, value]) => value ? ` w:${name}="${value}"` : '').join('')
    out += xml.slice(at, section.at) + kept.replace(/^<w:pgNumType/, all => all + own)
    at = section.at + section.tag.length
  })
  return out + xml.slice(at)
}

// The codes for the fields `now` out of `was`, or null for one that is not certain. Fields someone added are not
// told apart from the others, so with more of them than before all stay as they are.
function codesFor(now, was) {
  const before = groupsOf(was, ([key]) => key), out = now.map(() => null)
  for (const [key, list] of groupsOf(now.map((field, i) => ({ key: field.key, i })), one => one.key)) {
    const codes = (before.get(key) || []).map(([, code]) => code)
    if (list.length === codes.length) list.forEach(({ i }, n) => { out[i] = codes[n] })
    else if (list.length < codes.length && new Set(codes).size === 1) for (const { i } of list) out[i] = codes[0]
  }
  return out
}
function restoreFields(xml, candidates) {
  if (!candidates.some(was => was.length)) return xml
  const now = fieldsOf(xml, savedKey)
  if (!now.length) return xml
  const found = new Map(candidates.map(was => codesFor(now, was)).map(codes => [JSON.stringify(codes), codes]))
  const whole = [...found.values()].filter(codes => !codes.includes(null))
  const codes = whole.length === 1 ? whole[0] : found.size === 1 ? [...found.values()][0] : []
  let out = '', at = 0
  now.map((field, i) => ({ ...field, own: codes[i] })).filter(field => field.at >= 0 && field.own != null).sort((a, b) => a.at - b.at).forEach(field => {
    out += xml.slice(at, field.at) + field.own
    at = field.to
  })
  return out + xml.slice(at)
}

/**
 * What puts the page number formats of the opened file back into the text of a part, or null if there are none;
 * `zip` is the export and is only read. Whoever writes the text has to check it first.
 */
export async function pageRestorer(zip, opened) {
  const places = [...opened || []].filter(isPageName)
  if (places.length !== 1) return null
  const was = JSON.parse(places[0].slice(PLACE.length)), sections = sectionsOf(await zip.file(DOCUMENT).async('string'))
  const shown = partsShown(sections, await partNames(zip)), aligned = shown.length === was.sections.length
  const candidates = part => {
    if (!/\/(?:header|footer)\d*\.xml$/.test(part)) return was.codes[part] ? [was.codes[part]] : []
    const parts = new Set()
    shown.forEach((kinds, i) => {
      for (const [kind, name] of Object.entries(kinds)) {
        if (name !== part) continue
        for (const from of aligned ? [was.sections[i].shown] : was.sections.map(one => one.shown)) {
          // Writer writes a copy of the default one where the file has none of this kind.
          const like = from[kind] || from[kind.split(' ')[0] + ' default']
          if (like) parts.add(like)
        }
      }
    })
    return [...parts].map(name => was.codes[name] || [])
  }
  return (part, xml) => PAGED.test(part) ? restoreFields(part === DOCUMENT ? restoreSections(xml, was.sections) : xml, candidates(part)) : xml
}
