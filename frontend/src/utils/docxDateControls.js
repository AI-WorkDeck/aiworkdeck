// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Date content controls the engine reads and writes wrongly (dev-board#2775).
//
// For a control bound to data that is no standard date (「待定」, 「2027年  月  日」, or 「2027年1月1日」, as the engine itself
// writes that data) the engine takes the data for a date: the control then says 「1899年12月30日」, and w:fullDate, which may
// hold a standard date and time only, gets the data. Word does not open such a file. With no data it reads the control as
// it is and writes its words into the data when it saves. So a file is opened with that data left empty (holdDates).
//
// On save a value in w:fullDate that is no standard date goes: without one Word takes the control as it is. If the opened
// file had a date there, and the control still says what it said, that date comes back. Data still empty gets the words, and so does data
// with the words of a tracked deletion in it, which the engine writes there too.
import { MISSING_PART, readZipEntryText, rewriteZipPart } from './docxAppProps.js'

const NAME = 'date control:', STORY = /^word\/(?:document|header\d*|footer\d*|footnotes|endnotes)\.xml$/
const TAGS = /<w:dat(?:e|aBinding)(?=[\s/>])(?:"[^"]*"|'[^']*'|[^'">])*>|<(\/?)w:(sdt|sdtPr)(?=[\s/>])[^>]*>|<w:(?:id|showingPlcHdr)(?=[\s/>])[^>]*>|<w:(t|delText)(?:\s[^>]*)?>([^<]*)/g
const FULL = /\sw:fullDate\s*=\s*(?:"([^"]*)"|'([^']*)')/
const STANDARD = /^(\d{4})-(\d\d)-(\d\d)T(?:(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d(?:\.\d+)?|24:00:00(?:\.0+)?)(?:Z|[+-](?:0\d|1[0-4]):[0-5]\d)?$/

/** Also in DocxPlacementGuard.java, which holds back a save that has another value here. */
export function isStandardDate(value) {
  const [, year, month, day] = STANDARD.exec(value) || []
  return !!day && year !== '0000' && month >= 1 && month <= 12 && day >= 1 && day <= new Date(Date.UTC(2000 + year % 400, month, 0)).getUTCDate()
}

/**
 * The date controls and the bound ones of a part: { id, date, value, text, all, at, tag, store, xpath }, `all` being the text
 * with what a tracked change deleted, `at` where its w:date starts.
 */
function controlsOf(xml) {
  const open = [], found = []
  let properties = false
  for (const match of xml.matchAll(TAGS)) {
    const [tag, close, name, kind, words] = match, control = open.at(-1)
    if (name === 'sdt') { if (close) open.pop(); else open.push({ text: '', all: '' }) }
    else if (name === 'sdtPr') properties = !close && !tag.endsWith('/>')
    else if (words !== undefined) for (const one of open) { one.all += words; if (kind === 't') one.text += words }
    else if (!properties || !control) continue
    else if (tag.startsWith('<w:show')) control.placeholder = true
    else if (tag.startsWith('<w:id')) control.id = tag.match(/\sw:val="([^"]*)"/)?.[1]
    else {
      if (!control.date && !control.store) found.push(control)
      const full = FULL.exec(tag)
      if (tag.startsWith('<w:dataBinding')) Object.assign(control, { store: tag.match(/\sw:storeItemID="([^"]*)"/)?.[1] || '?', xpath: tag.match(/\sw:xpath="([^"]*)"/)?.[1] || '' })
      else Object.assign(control, { date: true, value: full ? full[1] ?? full[2] : null, at: match.index, tag })
    }
  }
  return found
}
// Without the marks our own field handling puts into the text (utils/docxFieldText.js).
const wordsOf = (control, text = control.text) => text.replace(/[\u2060-\u206f]/g, '')

/** For the baseline of an opened file: its date controls that have a standard date, by id. */
export const dateNames = xml => xml.includes('fullDate') ? controlsOf(xml).filter(c => c.date && c.id && isStandardDate(c.value)).map(c => NAME + JSON.stringify([c.id, c.value, wordsOf(c)])) : []

/** The element of an XML file that a binding names by a path such as /ns0:contract[1]/ns0:signDate[1], if it has no elements in it. */
function nodeAt(xml, xpath) {
  if (!/^(?:\/[^/@[\]()]+(?:\[\d+\])?)+$/.test(xpath) || /<!/.test(xml)) return null
  const steps = [...xpath.matchAll(/\/(?:[^/:[]+:)?([^/:[]+)(?:\[(\d+)\])?/g)].map(([, name, nth]) => [name, Number(nth || 1)]), seen = [0]
  let depth = 0, matched = 0
  for (const { 0: tag, 1: close, 2: name, index } of xml.matchAll(/<(\/?)([^\s/>?]+)(?:"[^"]*"|'[^']*'|[^'">])*>/g)) {
    const empty = tag.endsWith('/>')
    if (close) { matched = Math.min(matched, --depth); continue }
    if (matched === depth && depth < steps.length && name.split(':').at(-1) === steps[depth][0] && ++seen[depth] === steps[depth][1]) {
      if (depth === steps.length - 1) {
        const from = index + tag.length, text = empty ? '' : xml.slice(from, xml.indexOf('<', from))
        return empty ? { text, from: index, to: from, before: tag.slice(0, -2) + '>', after: `</${name}>` } : xml.startsWith('</', from + text.length) ? { text, from, to: from + text.length, before: '', after: '' } : null
      }
      seen[depth + 1] = 0
      if (!empty) matched++
    }
    if (!empty) depth++
  }
  return null
}

const plain = text => text.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/\s+/g, '')
const read = async (bytes, name) => { const text = await readZipEntryText(bytes, name); return text === MISSING_PART ? null : text }

/** The data that date controls are bound to: { item, node, controls }, `controls` being all that are bound to it. */
async function dataOf(bytes, names, controls) {
  const found = new Map()
  for (const { store, xpath } of controls.filter(c => c.date && c.store)) {
    const key = store + xpath
    if (found.has(key)) continue
    found.set(key, null)
    for (const properties of names) {
      const number = /^customXml\/itemProps(\d+)\.xml$/.exec(properties)?.[1]
      if (!number || !(await read(bytes, properties))?.toLowerCase().includes(store.toLowerCase())) continue
      let item = `customXml/item${number}.xml`
      for (const rels of names) if (/^customXml\/_rels\/[^/]+\.rels$/.test(rels) && (await read(bytes, rels))?.includes(`itemProps${number}.xml"`)) item = 'customXml/' + rels.slice('customXml/_rels/'.length, -'.rels'.length)
      const node = nodeAt(await read(bytes, item) || '', xpath)
      if (node) found.set(key, { item, node, controls: controls.filter(c => c.store + c.xpath === key) })
      break
    }
  }
  return [...found.values()].filter(Boolean)
}
const withData = (bytes, { item, controls }, text) => rewriteZipPart(bytes, item, xml => {
  const { from, to, before, after } = nodeAt(xml, controls[0].xpath)
  return xml.slice(0, from) + before + text + after + xml.slice(to)
})

/** A Word file as the engine should open it, or the very same bytes. */
export async function holdDates(source) {
  let bytes = source instanceof Uint8Array ? source : new Uint8Array(source)
  const types = await read(bytes, '[Content_Types].xml')
  if (!types?.includes('customXmlProperties')) return source
  const names = [...types.matchAll(/\sPartName="\/([^"]*)"/g)].map(m => m[1]), controls = []
  // Only the document says which items there are; an item and its properties may have different numbers.
  const items = [...(await read(bytes, 'word/_rels/document.xml.rels') || '').matchAll(/customXml\/(item\d+\.xml)"/g)].map(m => `customXml/_rels/${m[1]}.rels`)
  for (const name of names.filter(n => STORY.test(n))) {
    const xml = await read(bytes, name)
    if (xml?.includes('<w:dataBinding')) controls.push(...controlsOf(xml))
  }
  // Only data every control bound to it shows as it is: Word would show the data, so nothing else may take its place.
  for (const data of await dataOf(bytes, [...names, ...items], controls)) {
    const { text } = data.node
    if (text.trim() && !isStandardDate(text.trim()) && data.controls.every(c => c.date && !c.placeholder && plain(wordsOf(c)) === plain(text))) bytes = await withData(bytes, data, '')
  }
  return bytes === source || bytes.buffer === source ? source : bytes
}

/** An export (`names`: all its parts) with standard dates only, or the very same bytes. */
export async function standardDates(source, names, baseline) {
  try {
    const parts = []
    let bytes = source instanceof Uint8Array ? source : new Uint8Array(source)
    for (const name of names) {
      if (!STORY.test(name)) continue
      const xml = await readZipEntryText(bytes, name)
      if (typeof xml === 'string' && xml.includes('<w:date')) parts.push({ name, xml, controls: controlsOf(xml) })
    }
    const all = parts.flatMap(p => p.controls), bad = c => c.date && c.value !== null && !isStandardDate(c.value)
    for (const data of await dataOf(bytes, names, all)) {
      const words = new Set(data.controls.map(c => wordsOf(c)))
      const wrong = !data.node.text || data.controls.every(c => c.date && c.all !== c.text && plain(wordsOf(c, c.all)) === plain(data.node.text))
      if (wrong && words.size === 1 && !data.controls.some(c => c.placeholder)) bytes = await withData(bytes, data, [...words][0])
    }
    if (!all.some(bad)) return bytes === source || bytes.buffer === source ? source : bytes
    const had = [...baseline || []].filter(n => n.startsWith(NAME)).map(n => JSON.parse(n.slice(NAME.length)))
    // Only a control that cannot be mistaken for another one, in the opened file or in this one.
    const own = c => {
      const same = had.filter(([id]) => id === c.id)
      return same.length === 1 && all.filter(o => o.id === c.id).length === 1 && same[0][2] === wordsOf(c) ? same[0][1] : null
    }
    for (const { name, xml, controls } of parts) {
      let next = '', copied = 0
      for (const c of controls.filter(bad).sort((a, b) => a.at - b.at)) {
        const date = own(c)
        next += xml.slice(copied, c.at) + c.tag.replace(FULL, () => date ? ` w:fullDate="${date}"` : '')
        copied = c.at + c.tag.length
      }
      if (copied) bytes = await rewriteZipPart(bytes, name, () => next + xml.slice(copied))
    }
    return bytes
  } catch (error) {
    console.warn('[docx-dates] not checked:', error)   // the backend looks at them too
    return source
  }
}
