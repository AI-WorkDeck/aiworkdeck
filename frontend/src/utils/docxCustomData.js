// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { SaxesParser } from 'saxes'
import { addEntry, rewriteEntry } from './docxAppProps.js'

// Content controls bound to data (w:dataBinding: a date, title or company on a cover page and the like). Word shows
// what the data says, whatever words the control holds, and the engine (r17) does three things to them on a save:
//  - it leaves out customXml/_rels/itemN.xml.rels, without which Word shows "[Pick the date]" for the data of a cover page;
//  - it writes the words it shows into the data: a date in its display form, a placeholder as if it were a value;
//  - it counts words of a tracked deletion as still there, and writes nothing to a document property, so Word shows the old words.
// So the data goes out as it was in the opened file, with the words of the controls the user has changed. The engine also
// puts the data in place of the words a control held; those come back too when nobody typed there.
// Tracked changes among those words would not: a control that has any is opened with a path the engine finds nowhere.
// Where it cannot be said which data a changed control means, or that data cannot be read, nothing is written: the save is
// refused, and the user gets a copy in which the control has its words and no data.

const DATA = 'custom data\0'
const R = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const PROPS_TYPE = 'application/vnd.openxmlformats-officedocument.customXmlProperties+xml'
// Data stores of Word's own: the document properties.
const PROPERTIES = {
  '{6C3C8BC8-F283-45AE-878A-BAB7291924A1}': 'docProps/core.xml',
  '{6668398D-A668-4E3E-A5EB-62B293D839F1}': 'docProps/app.xml',
}
const STORY = /^word\/(?:document|header\d*|footer\d*|footnotes|endnotes)\.xml$/

const TOKEN = /<!--[\s\S]*?-->|<!\[CDATA\[([\s\S]*?)\]\]>|<\?[\s\S]*?\?>|<(\/?)([^\s/<>!?]+)((?:[^"'<>]|"[^"]*"|'[^']*')*?)(\/?)>|[^<]+/y
const unescaped = text => text.replace(/&(?:#x([0-9a-f]+)|#(\d+)|(\w+));/gi, (all, hex, dec, name) => {
  if (name) return { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" }[name] ?? all
  const code = hex ? parseInt(hex, 16) : +dec
  return code <= 0x10ffff ? String.fromCodePoint(code) : all
})
const escaped = text => text.replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c])
const attributes = text => Object.fromEntries([...text.matchAll(/([^\s=]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g)].map(([, name, a, b]) => [name, unescaped(a ?? b)]))
const local = name => name.slice(name.indexOf(':') + 1)
// Tag by tag, in one pass. It ends where the text is no XML any more: nothing is looked for twice.
function* tokens(xml, from = 0) {
  for (let m; from < xml.length; from += m[0].length) {
    TOKEN.lastIndex = from
    if (!(m = TOKEN.exec(xml))) return
    yield m
  }
}
// `cuts`: [from, to, instead], none of which overlap.
function spliced(xml, cuts) {
  const pieces = []
  let at = 0
  for (const [from, to, instead = ''] of [...cuts].sort((a, b) => a[0] - b[0])) { pieces.push(xml.slice(at, from), instead); at = to }
  return pieces.join('') + xml.slice(at)
}
function readable(xml) {
  let sound = true
  const parser = new SaxesParser({ xmlns: true, position: false })
  parser.on('error', () => { sound = false })
  parser.on('doctype', () => { sound = false })
  parser.write(xml).close()
  return sound
}

/** The bound controls of one part: what they are bound to, their words, and where their w:dataBinding stands. Outer ones come first. */
export function boundControls(xml) {
  const controls = [], skip = /<!--|<!\[CDATA\[|<\?|<w:sdtPr>/g
  if (!xml.includes('dataBinding')) return controls
  for (let m; (m = skip.exec(xml));) {
    if (m[0] === '<w:sdtPr>') skip.lastIndex = controlsFrom(xml, m.index, controls)
    else {
      const end = xml.indexOf({ '<!--': '-->', '<?': '?>' }[m[0]] || ']]>', skip.lastIndex)
      if (end < 0) break
      skip.lastIndex = end
    }
  }
  const bound = controls.filter(({ to }) => to !== undefined)
  for (const one of bound) one.text = one.text.replace(/[\u2060-\u2064]/g, '').replace(/\n+$/, '')
  return bound
}
// From the <w:sdtPr> at `start` to the end of that control, with those inside it. Returns where it ends.
function controlsFrom(xml, start, controls) {
  const open = [] // the controls around a place; the last one may still be in its properties
  let level = 0, inside = false, fallback = 0
  const add = text => { for (const one of open) if (one.from !== undefined && one.fallback === fallback) one.text += text }
  for (const m of tokens(xml, start)) {
    const [all, data, close, tag, rest, empty] = m, end = m.index + all.length
    if (!tag) { if (inside) add(data ?? (all[0] === '<' ? '' : unescaped(all))); continue }
    const name = local(tag), one = open.at(-1)
    if (tag === 'w:sdtPr' && !close && !empty) { open.push({ kind: '', text: '', cuts: [], items: [], level, fallback }); continue }
    if (name === 'sdt') {
      if (!empty) level += close ? -1 : 1
      while (open.length && open.at(-1).level > level) {
        const ended = open.pop()
        if (ended.from !== undefined) ended.to = m.index
      }
      if (!open.length) return end
      continue
    }
    if (one.from === undefined) { // its properties
      const a = attributes(rest)
      if (name === 'dataBinding') {
        if (close) one.cuts.at(-1)[1] = end
        else one.cuts.push([m.index, end])
        if (!close && (tag === 'w:dataBinding' || !one.path)) Object.assign(one, { store: (a['w:storeItemID'] || '').toUpperCase(), empty: a['w:storeItemID'] === '', path: a['w:xpath'] || '', names: a['w:prefixMappings'] || '', rich: tag !== 'w:dataBinding' })
      } else if (/^(?:date|text|dropDownList|comboBox|picture|checkbox)$/.test(name) && !close) {
        one.kind = name
        if (name === 'date') Object.assign(one, { date: a['w:fullDate'] || '', day: [m.index, end] })
      } else if (name === 'storeMappedDataAs') one.as = a['w:val']
      else if (name === 'showingPlcHdr') one.placeholder = !/^(?:0|false|off)$/.test(a['w:val'])
      else if (name === 'dateFormat') one.format = a['w:val'] || ''
      else if (name === 'listItem') one.items.push([a['w:displayText'] ?? a['w:value'], a['w:value']])
      else if (name === 'checked') one.checked = /^(?:1|true|on)$/.test(a['w14:val'])
      else if (name === 'sdtContent') {
        if (!one.path) open.pop()
        else {
          one.from = end
          controls.push(one)
          if (empty) { open.pop(); one.to = end }
        }
        if (!open.length) return end
      }
      continue
    }
    if (name === 'Fallback' && !empty) fallback += close ? -1 : 1
    else if (name === 't') inside = !close && !empty
    else if (close) { if (name === 'p') add('\n') }
    else if (name === 'tab' && !/w:(?:pos|val)=/.test(rest)) add('\t')
    else if (name === 'br' || name === 'cr') add('\n')
    else if (name === 'noBreakHyphen') add('\u2011')
    else if (name === 'softHyphen') add('\u00ad')
  }
  return xml.length
}

// Tracked changes among the words of a control.
const tracked = (xml, { from, to }) => /<w:(?:ins|del|moveFrom|moveTo)\s/.test(xml.slice(from, to))
const HELD = /(<(?:w|w15):dataBinding\s[^>]*?w:xpath=["'])\/awd_held(?=\/)/g
/**
 * A part for the editor: bound controls with tracked changes in them do not find their data, so the engine leaves their
 * words alone. The mark stands in the path: with an id it does not know, the engine tries the path on every data store.
 */
export function holdBindings(xml) {
  const cuts = boundControls(xml).filter(control => tracked(xml, control)).flatMap(control => control.cuts)
  return spliced(xml, cuts.map(([from, to]) => [from, to, xml.slice(from, to).replace(/(\sw:xpath\s*=\s*["'])(?=\/)/, '$1/awd_held')]))
}
export const releaseBindings = xml => xml.replace(HELD, '$1')

// The steps of a path, with the namespaces its prefixes stand for; undefined when it is not a plain one.
function stepsOf(path, mappings) {
  const names = Object.fromEntries([...mappings.matchAll(/xmlns:([^\s=]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g)].map(([, prefix, a, b]) => [prefix, a ?? b]))
  const steps = path.replace(/\/text\(\)(?:\[1\])?$/, '').match(/\/(?:[^/[\]]|\[(?:[^\]'"]|'[^']*'|"[^"]*")*\])*/g)?.map(step => step.slice(1)) || []
  if (path[0] !== '/' || !steps.length) return undefined
  const wanted = []
  for (const step of steps) {
    const m = /^(@?)(?:([\w.-]+):)?(\*|[\p{L}_][\p{L}\p{N}_.-]*)((?:\[(?:[^\]'"]|'[^']*'|"[^"]*")*\])*)$/u.exec(step)
    if (!m || wanted.at(-1)?.attribute || (m[2] && names[m[2]] === undefined)) return undefined
    const one = { attribute: !!m[1], uri: m[2] ? names[m[2]] : '', name: m[3], nth: 1, having: [] }
    const tests = m[4] ? m[4].slice(1, -1).split(/\]\s*\[|\s+and\s+/) : []
    if (/^\d+$/.test(tests.at(-1)) && /(?:^|\])\[\d+\]$/.test(m[4])) one.nth = +tests.pop()
    for (const test of tests) {
      const [, what, value, other] = /^\s*(@[\w.-]+|(?:local-)?name\(\)|namespace-uri\(\))\s*=\s*(?:'([^']*)'|"([^"]*)")\s*$/.exec(test) || []
      if (!what) return undefined
      one.having.push([what, value ?? other])
    }
    if (one.attribute && (one.having.length || one.name === '*')) return undefined
    wanted.push(one)
  }
  return wanted
}
// What a control is bound to: the same for two paths that differ in their prefixes only.
const keyOf = ({ path, names }) => JSON.stringify(stepsOf(path, names) || [path, names])

/**
 * Where the value stands that a binding names: { value, put(text) }, null when there is none, or undefined when the
 * path is not a plain one: elements by name, attribute values or position, and an attribute at the end.
 */
export function dataAt(xml, path, mappings) {
  const wanted = stepsOf(path, mappings)
  if (!wanted) return undefined
  const attribute = wanted.at(-1).attribute && wanted.pop()
  // One entry for each open element: its namespaces, whether it lies on the path, how many of the next step it has had.
  const stack = [{ ns: {}, on: true, seen: 0 }]
  let found = null, read = 0
  for (const m of tokens(xml)) {
    const [all, data, close, tag, rest, empty] = m
    read = m.index + all.length
    if (!tag) { if (found) found.value += data ?? (all[0] === '<' ? '' : unescaped(all)); continue }
    if (close) {
      if (found && stack.length === found.depth) {
        const { from, value } = found, to = m.index
        return { value, put: text => xml.slice(0, from) + escaped(text) + xml.slice(to) }
      }
      stack.pop()
      continue
    }
    if (found) return undefined // elements in it: not a plain value
    const own = attributes(rest), up = stack.at(-1), ns = { ...up.ns }
    for (const [name, value] of Object.entries(own)) if (name === 'xmlns' || name.startsWith('xmlns:')) ns[name.slice(6)] = value
    const step = wanted[stack.length - 1], prefix = tag.includes(':') ? tag.slice(0, tag.indexOf(':')) : ''
    const is = { 'name()': tag, 'local-name()': local(tag), 'namespace-uri()': ns[prefix] || '' }
    const on = up.on && !!step && (step.name === '*' || (local(tag) === step.name && (ns[prefix] || '') === step.uri)) && step.having.every(([what, value]) => (what[0] === '@' ? own[what.slice(1)] : is[what]) === value) && ++up.seen === step.nth
    if (on && stack.length === wanted.length) {
      const end = m.index + all.length
      if (attribute) {
        const hit = Object.keys(own).find(name => local(name) === attribute.name && !name.startsWith('xmlns') && (name.includes(':') ? ns[name.slice(0, name.indexOf(':'))] : '') === attribute.uri)
        if (!hit) return null
        return { value: own[hit], put: text => xml.slice(0, m.index) + all.replace(/([^\s=]+)(\s*=\s*)(?:"[^"]*"|'[^']*')/g, (one, name, is) => name === hit ? name + is + '"' + escaped(text) + '"' : one) + xml.slice(end) }
      }
      if (empty) return { value: '', put: text => xml.slice(0, m.index) + '<' + tag + rest + '>' + escaped(text) + '</' + tag + '>' + xml.slice(end) }
      found = { from: end, value: '', depth: stack.length + 1 }
    }
    if (!empty) stack.push({ ns, on, seen: 0 })
  }
  return xml && read === xml.length && stack.length === 1 ? null : undefined
}

// Puts one more element at the end of the root element; null when that has no end tag.
function withChild(xml, child) {
  let depth = 0
  for (const { index, 2: close, 3: tag, 5: empty } of tokens(xml)) {
    if (!tag || empty) continue
    depth += close ? -1 : 1
    if (!depth) return xml.slice(0, index) + child(tag.slice(0, -local(tag).length)) + xml.slice(index)
  }
  return null
}

// A document property the file does not have yet, such as a subject.
const added = (xml, { path, names }, text) => {
  const m = /^\/\w+:\w+(?:\[1\])?\/(\w+):(\w+)(?:\[1\])?$/.exec(path)
  const uri = m && new RegExp('xmlns:' + m[1] + '\\s*=\\s*["\']([^"\']*)').exec(names)?.[1]
  return uri ? withChild(xml, () => `<${m[1]}:${m[2]} xmlns:${m[1]}="${escaped(uri)}">${escaped(text)}</${m[1]}:${m[2]}>`) : null
}

// A carried part as text, '' when it is none or does not unpack: a broken one must not cost the rest of the file its
// checks. It goes out again as UTF-8, so it must say so.
async function dataText(entry) {
  const bytes = await entry.async('uint8array').catch(() => new Uint8Array())
  const label = bytes[0] === 0xff && bytes[1] === 0xfe || bytes[0] === 0x3c && bytes[1] === 0 ? 'utf-16le' : bytes[0] === 0xfe && bytes[1] === 0xff || bytes[0] === 0 ? 'utf-16be'
    : /^\s*<\?xml\s[^?]*encoding=["']([^"']+)/.exec(new TextDecoder('latin1').decode(bytes.subarray(0, 200)))?.[1] || 'utf-8'
  try { return new TextDecoder(label, { fatal: true }).decode(bytes).replace(/^(\s*<\?xml\s[^?]*encoding=["'])(?!utf-8)[^"']+/i, '$1UTF-8') }
  catch { return '' }
}

// The engine may write a bound control as two, one inside the other, and Word does not open such a file. The inner one
// says nothing but the binding of the outer one: its words go to the outer one.
function unnested(xml) {
  const controls = boundControls(xml), cuts = []
  for (const { from, to, store, path } of controls) {
    const start = from ? xml.lastIndexOf('<w:sdt>', from) : -1, end = '</w:sdtContent>'
    if (start < 0 || !/^<w:sdt><w:sdtPr><w:dataBinding\s[^>]*\/><\/w:sdtPr><w:sdtContent>$/.test(xml.slice(start, from)) || !xml.startsWith(end, to - end.length)) continue
    if (controls.some(outer => outer.from <= start && outer.to > to && outer.store === store && outer.path === path)) cuts.push([start, from], [to - end.length, to + '</w:sdt>'.length])
  }
  return spliced(xml, cuts)
}

// The tags `name` of a part, as their attributes.
function* tagsOf(xml, name) {
  for (const [, , close, tag, rest] of tokens(xml)) if (tag && !close && local(tag) === name) yield attributes(rest)
}

// The data stores of a package by their id, each with its parts: more than one when an id is there twice. A part is
// `linked` when the relationship to the id is there.
async function stores(zip) {
  const all = new Map()
  for (const name of Object.keys(zip.files)) {
    const n = /^customXml\/item(\d+)\.xml$/.exec(name)?.[1]
    if (!n) continue
    const rels = zip.file(`customXml/_rels/item${n}.xml.rels`)
    let props = `customXml/itemProps${n}.xml`
    if (rels) {
      const target = [...tagsOf(await dataText(rels), 'Relationship')].find(({ Type }) => Type?.endsWith('/customXmlProps'))?.Target
      try { props = target ? decodeURI(new URL(target, 'http://x/customXml/').pathname).slice(1) : '' } catch { props = '' }
    }
    const [root] = props && zip.file(props) ? tagsOf(await dataText(zip.file(props)), 'datastoreItem') : []
    const id = root && Object.entries(root).find(([name]) => local(name) === 'itemID')?.[1].toUpperCase()
    if (id) all.set(id, [...all.get(id) || [], { n, name, linked: !!rels, xml: await dataText(zip.file(name)) }])
  }
  return all
}

// The stores that have the path of a binding which names none, as [id, value].
const placesOf = ({ path, names }, data) => [...data].map(([id, { xml }]) => [id, dataAt(xml, path, names)?.value]).filter(([, value]) => value !== undefined)

// A day of the calendar. Word does not open a file with a w:fullDate that is none.
const isDay = text => /^(?!0000)\d{4}-\d\d-\d\d(?:T(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d(?:\.\d+)?Z?)?$/.test(text) && isCalendar(text.slice(0, 10))
const isCalendar = day => { const real = new Date(day + 'T00:00:00Z'); return !isNaN(real) && real.toISOString().startsWith(day) }
const sameDay = (a, b) => a.slice(0, 10) === b.slice(0, 10)
const same = (a, b) => a.trim() === b.trim()
export const isDataName = name => name.startsWith(DATA)

/** What readDocxBaseline keeps of the bound controls: their words, and the data they are bound to. */
export async function dataNames(zip) {
  // held: by store and path, [words, day, whether the engine leaves those words alone] of each control.
  // empty: the paths with an empty store id in the file itself.
  const opened = { items: {}, held: {}, loose: {}, empty: [] }, all = await stores(zip), data = new Map(), ids = {}
  for (const [id, parts] of all) {
    if (parts.some(({ linked }) => linked)) opened.items[id] = null
    data.set(id, parts[0])
  }
  const controls = []
  for (const part of Object.keys(zip.files).filter(name => STORY.test(name))) {
    const xml = await zip.file(part).async('string')
    for (const control of boundControls(xml)) controls.push({ ...control, mixed: tracked(xml, control) || control.text.includes('\n') || xml.slice(control.from, control.to).includes('<w:sdt>') })
  }
  const keep = id => { if (id in opened.items) opened.items[id] ??= new Set(all.get(id).map(({ xml }) => xml)).size > 1 ? all.get(id).map(({ xml }) => xml).sort() : all.get(id)[0].xml }
  // Which of several stores Word takes for a binding that names none follows no rule to rely on: it is the one that says
  // what the control holds here, when there is only one such. Else the binding stays as it is.
  for (const control of controls.filter(({ store }) => !store)) {
    const key = keyOf(control), { text, kind, date } = control, places = placesOf(control, data)
    if (!places.length) continue
    ids[key] ||= places.map(([id]) => id)
    const says = places.filter(([, value]) => same(value, text) || (kind === 'date' && isDay(value) && sameDay(value, date))).map(([id]) => id)
    if (says.length) ids[key] = ids[key].filter(id => says.includes(id))
    for (const [id] of places) keep(id)
    opened.loose[key] = { id: ids[key][0] || places[0][0], sure: ids[key].length === 1 }
  }
  const own = {} // the document properties, if a control shows one
  for (const [id, name] of Object.entries(PROPERTIES)) if (zip.file(name) && controls.some(({ store }) => store === id)) own[id] = await dataText(zip.file(name))
  for (const control of controls) {
    if (control.empty) opened.empty.push(keyOf(control))
    const key = keyOf(control), store = control.store || opened.loose[key]?.id || '', { text, kind, date, path, names, rich } = control
    const value = dataAt(data.get(store)?.xml ?? own[store] ?? '', path, names)?.value
    const left = !value?.trim() || control.mixed || (!control.store && !opened.loose[key].sure) || rich || OTHERWISE.test(kind)
    ;(opened.held[store + '\n' + key] ||= []).push([text, kind === 'date' && isDay(date) ? date : '', left])
    if (data.has(store)) keep(store)
  }
  return !controls.length && [...all.values()].flat().every(({ linked }) => linked) ? [] : [DATA + JSON.stringify(opened)]
}

// The engine (r17) shows the data, whatever words the control holds. Not known to for these, nor for several
// paragraphs, or other controls, in one (`mixed`), and it leaves tracked changes alone.
const OTHERWISE = /^(?:picture|checkbox)$/

// The numbers a date format writes, as it writes them: for "d MMMM yyyy" those of the day and the year.
const numbersIn = format => (format.replace(/'[^']*'/g, '').match(/y+|M+|d+|E+/g) || []).filter(token => !/MMM|ddd/.test(token))
// Whether words may be the ones the engine shows for a day, in a format with the names of months, say.
function shows(text, day, format) {
  // Of the formats in Chinese numerals, such as EEEE年O月A日, the engine knows the year only, and writes it twice.
  if (/E/.test(format)) text = text.replace(/(\d{4})\1/g, '$1')
  const parts = day.slice(0, 10).split('-').flatMap(part => [part, String(+part), part.slice(-2)]), numbers = text.match(/\d+/g)
  return !!numbers && numbers.every(number => parts.includes(number)) && (format === undefined || numbers.length === numbersIn(format).length)
}
// The day that words name in a date format of numbers, as "2027-01-09": '' when Word would not show a day in these very
// words, undefined for another format.
function dayIn(text, format = '') {
  const order = [], number = { yyyy: '(\\d{4})', MM: '(\\d\\d)', dd: '(\\d\\d)', M: '([1-9]\\d?)', d: '([1-9]\\d?)' }
  const pattern = format.replace(/'([^']*)'|y+|M+|d+|[\s\S]/g, (token, quoted) => {
    if (!/^[yMd]/.test(token)) return (quoted ?? token).replace(/[\\^$.*+?()[\]{}|]/g, '\\$&')
    order.push(number[token] ? token[0] : '?')
    return number[token]
  })
  if ([...order].sort().join('') !== 'Mdy') return undefined
  const numbers = new RegExp(`^${pattern}$`).exec(text.trim())?.slice(1)
  const day = numbers && ['y', 'M', 'd'].map(part => numbers[order.indexOf(part)].padStart(2, '0')).join('-')
  return day && isDay(day) ? day : ''
}
// The day a changed date control now has: the one its words name, or one picked in the editor, unless something else was
// typed over it.
function dayOf({ text, date, format, held }) {
  const typed = dayIn(text, format) || (isDay(text.trim()) && text.trim())
  const picked = !typed && isDay(date) && !held.some(([, day]) => sameDay(day, date)) && shows(text, date, format) && date
  return (typed || picked || '').slice(0, 10)
}

// What stands in the data for the words of a control: `was` when they are what the engine shows for it, null when that
// cannot be said.
function valueOf(control, was) {
  const { kind, text, date, as, format, items, checked, rich } = control
  if (kind === 'date') {
    if (isDay(was)) {
      const named = dayIn(text, format)
      if (named ? sameDay(named, was) : named === undefined && (!isDay(date) || sameDay(date, was)) && shows(text, was, format)) return was
    } else {
      const loose = /^\s*(\d{4})[-/.](\d\d?)[-/.](\d\d?)\s*$/.exec(was)?.slice(1).map(part => part.padStart(2, '0')).join('-')
      if (loose && isDay(loose) && shows(text, loose, format)) return was
      // Data that is no date: the engine takes a number for a day counted from 30 December 1899 ("2011" is in 1905), and the rest for day zero.
      const shown = new Date(Date.UTC(1899, 11, 30 + (/^\s*\d{1,6}\s*$/.test(was) ? +was : 0))).toISOString()
      if ((!isDay(date) || sameDay(date, shown)) && shows(text, shown, format)) return was
    }
  }
  if (rich || /^\s*<(?:\?xml|pkg:)/.test(was)) return null
  if (kind === 'checkbox') return /^(?:true|false)$/.test(was) ? String(checked) : checked ? '1' : '0'
  if (kind === 'dropDownList' || kind === 'comboBox') return items.find(([shown]) => shown === text)?.[1] ?? text
  const day = kind === 'date' && as !== 'text' && dayOf(control)
  // Without Z: Word would move the day by the time zone.
  return !day ? text : as === 'date' ? day : day + 'T00:00:00'
}

// The words of a control in place of the ones the engine showed for them; null for anything but plain words.
function wordsBack(xml, words) {
  if (/[\n\t]/.test(words) || !xml.includes('<w:t') || /<w:(?:ins|del|sdt|fldChar|fldSimple|tab|br|cr|sym|noBreakHyphen|softHyphen|drawing|pict|object)[\s/>]|<mc:|<!/.test(xml)) return null
  let first = true
  return xml.replace(/<w:t(?:\s[^>]*)?(?:\/>|>[^<]*<\/w:t>)/g, () => first ? (first = false, `<w:t xml:space="preserve">${escaped(words)}</w:t>`) : '<w:t/>')
}

// The controls of a group the user has changed. One that holds what a control held in the opened file is not, if the
// engine left those words there: of each such, as many as there were.
function changedIn(group, place, was) {
  const left = group[0].held.filter(([, , left]) => left || !place).map(([text]) => text.trim()), once = group.length === group[0].held.length
  return group.filter(control => {
    const { kind, text, shown } = control
    if (kind === 'picture' || (place && (same(text, was) || shown?.some(value => same(text, value))))) return false
    const i = left.indexOf(text.trim())
    if (i >= 0) { if (once) left.splice(i, 1); return false }
    return !place || valueOf(control, was) !== was
  })
}

/**
 * Makes the bound controls of an export show in Word what they show here; `opened` is the baseline of the opened file.
 * `zip` is the export and is brought along. Returns the parts written, by name. Throws when the data of a control is gone,
 * cannot be read or is not certain. For a `copy` it does not: a control it cannot write the data of keeps its words without it.
 */
export async function connectData(zip, opened, { copy = false } = {}) {
  const written = new Map(), known = [...opened || []].find(isDataName), all = await stores(zip)
  // The engine drops the relationships only of a file with bound controls.
  if (!known && [...all.values()].flat().every(({ linked }) => linked)) return written
  const { items, held, loose, empty } = known ? JSON.parse(known.slice(DATA.length)) : { items: null, held: {}, loose: {}, empty: [] }
  const fail = message => { if (!copy) throw Error(message) }

  // The data by store: as it was in the opened file, or as the export has it. `twice`: two parts that differ.
  const data = new Map()
  for (const [id, parts] of all) {
    const kept = items?.[id], now = parts.map(({ xml }) => xml), twice = Array.isArray(kept) || (typeof kept !== 'string' && new Set(now).size > 1)
    if (Array.isArray(kept) && kept.join('\0') !== now.sort().join('\0')) fail('Two parts of bound data have the same id')
    data.set(id, { xml: twice ? now[0] : kept ?? now[0], twice, files: parts })
  }

  const controls = new Map(), parts = new Map()
  for (const name of Object.keys(zip.files).filter(name => STORY.test(name))) {
    const raw = await zip.file(name).async('string'), xml = unnested(raw)
    if (xml !== raw) written.set(name, xml)
    for (const one of boundControls(xml)) {
      const path = keyOf(one), control = { ...one, part: name }
      if (!control.store) {
        const places = placesOf(control, data)
        // The engine may have shown any of them.
        Object.assign(control, { shown: places.map(([, value]) => value), store: loose[path]?.id || places[0]?.[0] || '', sure: loose[path] ? loose[path].sure : places.length === 1 })
      }
      const key = control.store + '\n' + path
      control.held = held[key] || []
      controls.set(key, [...controls.get(key) || [], control])
      parts.set(name, xml)
    }
  }
  for (const [id, name] of Object.entries(PROPERTIES)) if (zip.file(name) && [...controls.values()].some(([{ store }]) => store === id)) {
    const xml = await dataText(zip.file(name))
    data.set(id, { xml, files: [{ name, xml }] })
  }
  const cuts = [], typed = new Set()
  for (const group of controls.values()) {
    const [{ store, path, names, shown, sure, held }] = group, source = data.get(store)
    if (!source && items && store in items) fail('The data of a bound control is gone')
    const place = source && dataAt(source.xml, path, names), was = place?.value ?? '', changed = changedIn(group, place, was)
    for (const control of changed) if (held.length || place) {
      typed.add(control)
      if (control.kind === 'date') control.now = dayOf(control)
    }
    let value = null
    // Without a value, Word shows the control's own words.
    if (changed.length && source && (place !== null || PROPERTIES[store])) {
      const doubt = (shown && !sure) || source.twice || !readable(source.xml)
      if (doubt) fail('The data of a changed control cannot be told or read')
      const values = new Set(doubt ? [] : changed.map(control => valueOf(control, was)))
      if (values.size === 1) [value] = values
      const now = value === null || place === undefined ? null : place ? place.put(value) : added(source.xml, group[0], value)
      if (now === null) {
        value = null
        // Nothing the data could say would show every word: these controls keep theirs without it.
        for (const control of changed) { cuts.push(...control.cuts.map(cut => [control.part, ...cut])); control.cut = true }
      } else source.xml = now
    }
    const day = value !== null && (changed.find(({ now }) => now)?.now || (isDay(value) ? value.slice(0, 10) : ''))
    for (const control of group) if (!changed.includes(control) && control.kind !== 'picture') {
      const { part, kind, format, from, to, text, placeholder } = control, words = new Set(held.map(([text]) => text))
      // The others show what the data says from now on; where nothing has changed, a control gets back the words it held.
      const shows = value === null ? words.size === 1 ? [...words][0] : text
        : kind === 'checkbox' || placeholder ? text : changed.find(one => one.kind === kind && one.format === format)?.text ?? text
      if (value !== null && kind === 'date') { typed.add(control); control.now = day }
      const back = !same(shows, text) && wordsBack(parts.get(part).slice(from, to), shows)
      if (back) cuts.push([part, from, to, back])
    }
  }
  // The day of a date control: the engine makes one up from the data, and Word does not open a file where it is no date.
  for (const control of [...controls.values()].flat()) {
    if (control.kind !== 'date') continue
    const { part, date, now, held, day: [from, to] } = control, was = new Set(held.map(([, day]) => day))
    const day = typed.has(control) ? now && now + 'T00:00:00Z' : was.size === 1 ? [...was][0] : isDay(date) ? date : ''
    if (day !== date) cuts.push([part, from, to, parts.get(part).slice(from, to).replace(/\sw:fullDate\s*=\s*(?:"[^"]*"|'[^']*')/, '').replace(/^<w:date/, day ? `$& w:fullDate="${day}"` : '$&')])
  }
  // The engine numbers the data anew: from now on the binding has to say which it means. And it writes w:prefixMappings=""
  // where there were none, with which Word no longer finds the data, and w:storeItemID="", with which it does not open the
  // file. An empty id of the opened file itself stays when the data is not certain.
  for (const control of [...controls.values()].flat()) if (!control.cut) for (const [from, to] of control.cuts) {
    const { part, store, shown, sure } = control, tag = parts.get(part).slice(from, to), named = shown && sure
    let now = tag.replace(/\sw:prefixMappings\s*=\s*(?:""|'')/, '')
    if (named || !empty.includes(keyOf(control))) now = now.replace(/\sw:storeItemID\s*=\s*(?:""|'')/, '')
    if (named) now = now.replace(/(?=\s*\/?>)/, ` w:storeItemID="${store}"`)
    if (now !== tag) cuts.push([part, from, to, now])
  }
  for (const part of new Set(cuts.map(([part]) => part))) written.set(part, spliced(parts.get(part), cuts.filter(([name]) => name === part).map(([, ...cut]) => cut)))
  for (const { xml, twice, files } of data.values()) for (const { name, xml: now } of files) {
    if (twice || !xml || xml === now) continue
    if (readable(xml)) written.set(name, xml)
    else fail('The data of the bound controls cannot be read')
  }

  const types = '[Content_Types].xml'
  for (const [id, files] of all) for (const { n, linked } of files) {
    if (linked || (items && !(id in items))) continue
    written.set(`customXml/_rels/item${n}.xml.rels`, `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\r\n<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="${R}/customXmlProps" Target="itemProps${n}.xml"/></Relationships>`)
    const xml = written.get(types) ?? await zip.file(types).async('string'), part = `/customXml/itemProps${n}.xml`
    if ([...tagsOf(xml, 'Override')].some(({ PartName }) => PartName === part)) continue
    const now = withChild(xml, prefix => `<${prefix}Override PartName="${part}" ContentType="${PROPS_TYPE}"/>`)
    if (now) written.set(types, now)
    else fail('The type of the bound data could not be written')
  }
  for (const [name, text] of written) zip.file(name, text)
  return written
}

/** connectData for the bytes of an export: they come back with those parts, which are added to `rewritten` for the checks. */
export async function connectDataIn(zip, bytes, opened, rewritten) {
  const existing = new Set(Object.keys(zip.files))
  for (const [name, text] of await connectData(zip, opened)) {
    const before = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes)
    bytes = existing.has(name) ? await rewriteEntry(before, name, () => text) : await addEntry(before, name, text)
    if (bytes === before) throw Error('The data of the bound controls could not be put back')
    rewritten.add(name)
  }
  return bytes
}
