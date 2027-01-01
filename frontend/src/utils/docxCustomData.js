// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { addEntry, rewriteEntry } from './docxAppProps.js'

// Content controls bound to data (w:dataBinding: a date, title or company on a cover page and the like). Word shows
// what the data says, whatever words the control holds, and the engine (r17) does three things to them on a save:
//  - it leaves out customXml/_rels/itemN.xml.rels, without which Word shows "[Pick the date]" for the data of a cover page;
//  - it writes the words it shows into the data: a date in its display form, a placeholder as if it were a value;
//  - it counts words of a tracked deletion as still there, and writes nothing to a document property, so Word shows the old words.
// So the data goes out as it was in the opened file, with the words of the controls the user has changed. The engine also
// puts the data in place of the words a control held; those come back too when nobody typed there.
// Tracked changes among those words would not: a control that has any is opened with a path the engine finds nowhere.

const DATA = 'custom data\0'
const R = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const PROPS_TYPE = 'application/vnd.openxmlformats-officedocument.customXmlProperties+xml'
// Data stores of Word's own: the document properties.
const PROPERTIES = {
  '{6C3C8BC8-F283-45AE-878A-BAB7291924A1}': 'docProps/core.xml',
  '{6668398D-A668-4E3E-A5EB-62B293D839F1}': 'docProps/app.xml',
}
const STORY = /^word\/(?:document|header\d*|footer\d*|footnotes|endnotes)\.xml$/

const TOKEN = /<!--[\s\S]*?-->|<!\[CDATA\[([\s\S]*?)\]\]>|<\?[\s\S]*?\?>|<(\/?)([^\s/<>!?]+)((?:[^"'<>]|"[^"]*"|'[^']*')*?)(\/?)>|[^<]+/g
const unescaped = text => text.replace(/&(?:#x([0-9a-f]+)|#(\d+)|(\w+));/gi, (all, hex, dec, name) =>
  name ? { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" }[name] ?? all : String.fromCodePoint(hex ? parseInt(hex, 16) : +dec))
const escaped = text => text.replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c])
const attributes = text => Object.fromEntries([...text.matchAll(/([^\s=]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g)].map(([, name, a, b]) => [name, unescaped(a ?? b)]))
const local = name => name.slice(name.indexOf(':') + 1)

/** The bound controls of one part: what they are bound to, their words, and where their w:dataBinding stands. */
export function boundControls(xml) {
  const controls = []
  let at = xml.indexOf('dataBinding '), last = -1
  for (; at >= 0; at = xml.indexOf('dataBinding ', at + 1)) {
    const start = xml.lastIndexOf('<w:sdtPr>', at)
    if (start < 0 || start === last || xml.lastIndexOf('</w:sdtPr>', at) > start) continue
    last = start
    const one = { kind: '', text: '', cuts: [], items: [] }
    let depth = 0, inside = false, content = 0, fallback = 0
    TOKEN.lastIndex = start
    for (let m; (m = TOKEN.exec(xml));) {
      const [all, , close, tag, rest, empty] = m
      if (!tag) { if (inside === 't') one.text += unescaped(all); continue }
      const name = local(tag)
      if (name === 'sdt') { depth += close ? -1 : 1; if (depth < 0) { one.to = m.index; break } continue }
      if (!depth && !content) {
        const a = attributes(rest)
        if (name === 'dataBinding') {
          if (close) one.cuts.at(-1)[1] = m.index + all.length
          else one.cuts.push([m.index, m.index + all.length])
          if (!close && (tag === 'w:dataBinding' || !one.path)) Object.assign(one, { store: (a['w:storeItemID'] || '').toUpperCase(), path: a['w:xpath'] || '', names: a['w:prefixMappings'] || '', rich: tag !== 'w:dataBinding' })
        } else if (/^(?:date|text|dropDownList|comboBox|picture|checkbox)$/.test(name) && !close) {
          one.kind = name
          if (name === 'date') Object.assign(one, { date: a['w:fullDate'] || '', day: [m.index, m.index + all.length] })
        } else if (name === 'storeMappedDataAs') one.as = a['w:val']
        else if (name === 'dateFormat') one.format = a['w:val'] || ''
        else if (name === 'listItem') one.items.push([a['w:displayText'] ?? a['w:value'], a['w:value']])
        else if (name === 'checked') one.checked = /^(?:1|true|on)$/.test(a['w14:val'])
        else if (name === 'sdtContent' && !empty) { content = 1; one.from = m.index + all.length }
        else if (name === 'sdtContent') break
        continue
      }
      if (name === 'Fallback') fallback += close ? -1 : 1
      if (fallback) continue
      if (name === 't') inside = !close && !empty && 't'
      else if (close) { if (name === 'p') one.text += '\n' }
      else if (name === 'tab' && !/w:(?:pos|val)=/.test(rest)) one.text += '\t'
      else if (name === 'br' || name === 'cr') one.text += '\n'
      else if (name === 'noBreakHyphen') one.text += '\u2011'
      else if (name === 'softHyphen') one.text += '\u00ad'
    }
    one.text = one.text.replace(/[\u2060-\u2064]/g, '').replace(/\n+$/, '')
    if (one.path) controls.push(one)
  }
  return controls
}

const HELD = /(<(?:w|w15):dataBinding\s[^>]*?w:xpath=["'])\/awd_held(?=\/)/g
/**
 * A part for the editor: bound controls with tracked changes in them do not find their data, so the engine leaves their
 * words alone. The mark stands in the path: with an id it does not know, the engine tries the path on every data store.
 */
export function holdBindings(xml) {
  const cuts = boundControls(xml).filter(({ from, to }) => from && /<w:(?:ins|del|moveFrom|moveTo)\s/.test(xml.slice(from, to))).flatMap(control => control.cuts)
  for (const [from, to] of cuts.sort((a, b) => b[0] - a[0])) xml = xml.slice(0, from) + xml.slice(from, to).replace(/(\sw:xpath\s*=\s*["'])(?=\/)/, '$1/awd_held') + xml.slice(to)
  return xml
}
export const releaseBindings = xml => xml.replace(HELD, '$1')

/**
 * Where the value stands that a binding names: { value, put(text) }, null when there is none, or undefined when the
 * path is not a plain one: elements by name, attribute values or position, and an attribute at the end.
 */
export function dataAt(xml, path, mappings) {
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
  const attribute = wanted.at(-1).attribute && wanted.pop()
  // One entry for each open element: its namespaces, whether it lies on the path, how many of the next step it has had.
  const stack = [{ ns: {}, on: true, seen: 0 }]
  let found = null
  TOKEN.lastIndex = 0
  for (let m; (m = TOKEN.exec(xml));) {
    const [all, data, close, tag, rest, empty] = m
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
  return null
}

// A document property the file does not have yet, such as a subject.
const added = (xml, { path, names }, text) => {
  const m = /^\/\w+:\w+(?:\[1\])?\/(\w+):(\w+)(?:\[1\])?$/.exec(path)
  const uri = m && new RegExp('xmlns:' + m[1] + '\\s*=\\s*["\']([^"\']*)').exec(names)?.[1], end = xml.lastIndexOf('</')
  return uri && end >= 0 ? xml.slice(0, end) + `<${m[1]}:${m[2]} xmlns:${m[1]}="${escaped(uri)}">${escaped(text)}</${m[1]}:${m[2]}>` + xml.slice(end) : null
}

// A carried part as text. It goes out again as UTF-8, so it must say so.
async function dataText(entry) {
  const bytes = await entry.async('uint8array')
  const label = bytes[0] === 0xff && bytes[1] === 0xfe || bytes[0] === 0x3c && bytes[1] === 0 ? 'utf-16le' : bytes[0] === 0xfe && bytes[1] === 0xff || bytes[0] === 0 ? 'utf-16be'
    : /^\s*<\?xml\s[^?]*encoding=["']([^"']+)/.exec(new TextDecoder('latin1').decode(bytes.subarray(0, 200)))?.[1] || 'utf-8'
  return new TextDecoder(label).decode(bytes).replace(/^(\s*<\?xml\s[^?]*encoding=["'])(?!utf-8)[^"']+/i, '$1UTF-8')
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
  for (const [from, to] of cuts.sort((a, b) => b[0] - a[0])) xml = xml.slice(0, from) + xml.slice(to)
  return xml
}

// The data stores of a package by their id, `linked` when the relationship to the id is there.
async function stores(zip) {
  const all = new Map()
  for (const name of Object.keys(zip.files)) {
    const n = /^customXml\/item(\d+)\.xml$/.exec(name)?.[1]
    if (!n) continue
    const rels = zip.file(`customXml/_rels/item${n}.xml.rels`)
    const target = rels ? /Target\s*=\s*["'](?:\/customXml\/|\.\/)?([^"'/]+)["']/.exec(await rels.async('string'))?.[1] : `itemProps${n}.xml`
    const props = target && zip.file('customXml/' + target)
    const id = props && /itemID\s*=\s*["']([^"']+)["']/.exec(await dataText(props))?.[1]
    if (id) all.set(id.toUpperCase(), { n, name, linked: !!rels })
  }
  return all
}

// The stores that have the path of a binding which names none, as [id, value]; `items` gets their data.
async function placesOf({ path, names }, all, zip, items) {
  const places = []
  for (const id of new Set([...Object.keys(items || {}), ...all.keys()])) {
    const place = all.has(id) && dataAt(items?.[id] ?? await dataText(zip.file(all.get(id).name)), path, names)
    if (!place) continue
    places.push([id, place.value])
    if (items?.[id] === null) items[id] = await dataText(zip.file(all.get(id).name))
  }
  return places
}

const DAY = /^(\d{4})-(\d\d)-(\d\d)(?:T[\d:.]*Z?)?$/
export const isDataName = name => name.startsWith(DATA)

/** What readDocxBaseline keeps of the bound controls: their words, and the data they are bound to. */
export async function dataNames(zip) {
  const opened = { items: {}, words: {}, dates: {}, loose: {} }, all = await stores(zip)
  for (const [id, { linked }] of all) if (linked) opened.items[id] = null
  let bound = false
  const controls = []
  for (const part of Object.keys(zip.files).filter(name => STORY.test(name))) controls.push(...boundControls(await zip.file(part).async('string')))
  // Which of several stores Word takes for a binding that names none follows no rule to rely on: it is the one that says
  // what the control holds here. Without such a one the binding stays as it is, unless the user types there.
  for (const control of controls.filter(({ store }) => !store)) {
    const { text, kind, date, path } = control, places = await placesOf(control, all, zip, opened.items)
    const own = places.length > 1 ? places.find(([, value]) => value.trim() === text.trim() || (kind === 'date' && DAY.test(value) && value.slice(0, 10) === date.slice(0, 10))) : places[0]
    if (places.length && !opened.loose[path]?.sure) opened.loose[path] = { id: (own || places[0])[0], sure: !!own }
  }
  for (const control of controls) {
    bound = true
    control.store ||= opened.loose[control.path]?.id || ''
    const { store, path, text, kind, date } = control
    const key = store + '\n' + path
    ;(opened.words[key] ||= []).push(text)
    if (kind === 'date') (opened.dates[key] ||= []).push(DAY.test(date) ? date : '')
    if (all.get(store)?.linked) opened.items[store] ??= await dataText(zip.file(all.get(store).name))
  }
  return !bound && [...all.values()].every(({ linked }) => linked) ? [] : [DATA + JSON.stringify(opened)]
}

// The day that words name in a date format of numbers, as "2027-01-09"; undefined when Word would not show that day in these very words.
function dayIn(text, format = '') {
  const order = [], number = { yyyy: '(\\d{4})', MM: '(\\d\\d)', dd: '(\\d\\d)', M: '([1-9]\\d?)', d: '([1-9]\\d?)' }
  const pattern = format.replace(/'([^']*)'|y+|M+|d+|[\s\S]/g, (token, quoted) => {
    if (!/^[yMd]/.test(token)) return (quoted ?? token).replace(/[\\^$.*+?()[\]{}|]/g, '\\$&')
    order.push(number[token] ? token[0] : '?')
    return number[token]
  })
  const numbers = [...order].sort().join('') === 'Mdy' && new RegExp(`^${pattern}$`).exec(text.trim())?.slice(1)
  if (!numbers) return undefined
  const [y, m, d] = ['y', 'M', 'd'].map(part => numbers[order.indexOf(part)].padStart(2, '0')), day = `${y}-${m}-${d}`, real = new Date(day + 'T00:00:00Z')
  return !isNaN(real) && real.toISOString().startsWith(day) ? day : undefined
}

// What stands in the data for the words of a control the user has changed; null when that cannot be said.
function valueOf(control, was, dates) {
  const { kind, text, date, as, format, items, checked, rich } = control
  // Data that is no date: the engine takes a number for a day counted from 30 December 1899 ("2011" is in 1905), and the rest for day zero.
  if (kind === 'date' && was && !DAY.test(was) && !DAY.test(date)) {
    const shown = new Date(Date.UTC(1899, 11, 30 + (/^\s*\d{1,6}\s*$/.test(was) ? +was : 0))).toISOString().slice(0, 10).split('-').flatMap(part => [part, String(+part), part.slice(-2)])
    if (text.match(/\d+/g)?.every(number => shown.includes(number))) return was
  }
  if (rich || /^\s*<(?:\?xml|pkg:)/.test(was)) return null
  if (kind === 'checkbox') return /^(?:true|false)$/.test(was) ? String(checked) : checked ? '1' : '0'
  if (kind === 'dropDownList' || kind === 'comboBox') return items.find(([shown]) => shown === text)?.[1] ?? text
  // Without Z: Word would move the day by the time zone.
  const stored = day => as === 'date' ? day : day + 'T00:00:00'
  const named = kind === 'date' && as !== 'text' && dayIn(text, format)
  if (named) return stored(named)
  // A day picked in the editor, unless something else was typed over it.
  const day = kind === 'date' && as !== 'text' && !dates.some(one => one.slice(0, 10) === date.slice(0, 10)) && DAY.exec(date)
  if (day) {
    const parts = day.slice(1).flatMap(part => [part, String(+part), part.slice(-2)]), numbers = text.match(/\d+/g)
    if (numbers?.every(number => parts.includes(number))) return stored(date.slice(0, 10))
  }
  return text
}

// The words of a control in place of the ones the engine showed for them; null for anything but plain words.
function wordsBack(xml, words) {
  if (/[\n\t]/.test(words) || !xml.includes('<w:t') || /<w:(?:ins|del|sdt|fldChar|fldSimple|tab|br|cr|sym|noBreakHyphen|softHyphen|drawing|pict|object)[\s/>]|<mc:/.test(xml)) return null
  let first = true
  return xml.replace(/<w:t(?:\s[^>]*)?(?:\/>|>[^<]*<\/w:t>)/g, () => first ? (first = false, `<w:t xml:space="preserve">${escaped(words)}</w:t>`) : '<w:t/>')
}

/**
 * Makes the bound controls of an export show in Word what they show here; `opened` is the baseline of the opened file.
 * `zip` is the export and is brought along. Returns the parts written, by name. Throws when the data of a control is gone.
 */
export async function connectData(zip, opened) {
  const written = new Map(), known = [...opened || []].find(isDataName)
  const put = (name, text) => { written.set(name, text); zip.file(name, text) }
  const all = await stores(zip)
  // The engine drops the relationships only of a file with bound controls.
  if (!known && ![...all.values()].some(store => !store.linked)) return written
  const { items, words, dates, loose } = known ? JSON.parse(known.slice(DATA.length)) : { items: null, words: {}, dates: {}, loose: {} }

  const controls = new Map(), parts = new Map()
  for (const name of Object.keys(zip.files).filter(name => STORY.test(name))) {
    const raw = await zip.file(name).async('string'), xml = unnested(raw)
    if (xml !== raw) put(name, xml)
    for (const control of boundControls(xml)) {
      if (!control.store) {
        const places = await placesOf(control, all, zip, items), known = loose[control.path]
        // The engine may have shown any of them.
        Object.assign(control, { shown: places.map(([, value]) => value), store: known?.id || places[0]?.[0] || '', sure: known?.sure })
      }
      const key = control.store + '\n' + control.path
      controls.set(key, [...controls.get(key) || [], { ...control, part: name }])
      parts.set(name, xml)
    }
  }
  const data = new Map(), cuts = [], typed = new Set()
  for (const [id, xml] of Object.entries(items || {})) if (xml && all.has(id)) data.set(all.get(id).name, xml)
  const same = (a, b) => a.trim() === b.trim()
  for (const [key, group] of controls) {
    const { store, path, names } = group[0], name = PROPERTIES[store] || all.get(store)?.name
    if (!name || !zip.file(name)) {
      if (items && store in items) throw Error('The data of a bound control is gone')
      continue
    }
    if (!data.has(name)) data.set(name, items?.[store] ?? await dataText(zip.file(name)))
    const xml = data.get(name), place = dataAt(xml, path, names), was = place?.value ?? ''
    const other = group.filter(({ kind, text }) => kind !== 'picture' && !(words[key] || []).some(one => same(one, text)))
    const changed = other.filter(control => !place || (!control.shown?.some(value => same(control.text, value)) && !same(control.text, was) && valueOf(control, was, dates[key] || []) !== was))
    for (const control of changed) typed.add(control)
    if (changed.length) for (const control of group) control.sure = true
    if (new Set(words[key]).size === 1) for (const { part, from, to } of other.filter(control => !changed.includes(control))) {
      const back = from && wordsBack(parts.get(part).slice(from, to), words[key][0])
      if (back) cuts.push([part, from, to, back])
    }
    if (!changed.length || (place === null && !PROPERTIES[store])) continue // without a value, Word shows the control's own words
    const values = new Set(changed.map(control => valueOf(control, was, dates[key] || [])))
    const value = values.size === 1 ? [...values][0] : null
    const now = value === null || place === undefined ? null : place ? place.put(value) : added(xml, group[0], value)
    // Nothing the data could say would show every word: these controls keep theirs without it.
    if (now === null) {
      for (const { part, cuts: own } of changed) cuts.push(...own.map(cut => [part, ...cut]))
      for (const control of changed) control.cut = true
    }
    else {
      data.set(name, now)
      if (DAY.test(value)) for (const control of changed) control.now = value.slice(0, 10) + 'T00:00:00Z'
    }
  }
  // The day of a date control: the engine makes one up from the data, and Word does not open a file where it is no date.
  for (const [key, group] of controls) for (const control of group) {
    if (control.kind !== 'date') continue
    const { part, date, now, day: [from, to] } = control, was = new Set(dates[key]), day = now || (!typed.has(control) && was.size === 1 ? [...was][0] : DAY.test(date) ? date : '')
    if (day !== date) cuts.push([part, from, to, parts.get(part).slice(from, to).replace(/\sw:fullDate\s*=\s*(?:"[^"]*"|'[^']*')/, '').replace(/^<w:date/, day ? `$& w:fullDate="${day}"` : '$&')])
  }
  // The engine numbers the data anew: from now on the binding has to say which it means. And it writes w:prefixMappings=""
  // where there were none, with which Word no longer finds the data.
  for (const { part, store, shown, sure, cut, cuts: own } of [...controls.values()].flat()) if (!cut) for (const [from, to] of own) {
    const tag = parts.get(part).slice(from, to)
    let now = tag.replace(/\sw:prefixMappings\s*=\s*(?:""|'')/, '')
    if (shown && sure) now = now.replace(/\sw:storeItemID\s*=\s*(?:""|'')/, '').replace(/(?=\s*\/?>)/, ` w:storeItemID="${store}"`)
    if (now !== tag) cuts.push([part, from, to, now])
  }
  for (const [part, from, to, instead = ''] of cuts.sort((a, b) => b[1] - a[1])) parts.set(part, parts.get(part).slice(0, from) + instead + parts.get(part).slice(to))
  for (const part of new Set(cuts.map(([part]) => part))) put(part, parts.get(part))
  for (const [name, xml] of data) if (xml !== await dataText(zip.file(name))) put(name, xml)

  for (const [id, { n, linked }] of all) {
    if (linked || (items && !(id in items))) continue
    put(`customXml/_rels/item${n}.xml.rels`, `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\r\n<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="${R}/customXmlProps" Target="itemProps${n}.xml"/></Relationships>`)
    const types = await zip.file('[Content_Types].xml').async('string')
    if (!types.includes(`"/customXml/itemProps${n}.xml"`)) put('[Content_Types].xml', types.replace(/(?=<\/Types>\s*$)/, `<Override PartName="/customXml/itemProps${n}.xml" ContentType="${PROPS_TYPE}"/>`))
  }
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
