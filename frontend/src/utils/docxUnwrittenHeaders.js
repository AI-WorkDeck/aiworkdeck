// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Headers and footers the opened file does not have (dev-board#3235). Writer has all three kinds (default, first page,
// even pages) for every page style and writes them into each save: as an empty paragraph, or as a copy of the default
// one. Word shows nothing where a file has none, so a save added a line to every even page (the "header" style of WPS
// has one) or a whole header to a first page. Here the references to those Writer made go out of word/document.xml
// again; the parts stay in the file without one. What somebody put there since stays.
// The other way round: the page colour of a file whose settings do not show it. Writer does not read it and writes none,
// and with it Word draws the line of the "header" style on pages without a header, and keeps the room for it.
import { readZipEntryText, rewriteEntry } from './docxAppProps.js'

const DOCUMENT = 'word/document.xml', GIVEN = 'awdBlank_' // GIVEN: the empty ones docxEngineShape.js opens a file with
const KINDS = ['header', 'footer'].flatMap(part => ['default', 'first', 'even'].map(type => part + ' ' + type))
const on = tag => !!tag && !/\sw:val="(?:0|false|off)"/.test(tag)
const attribute = (tag, name) => tag.match(new RegExp('\\s' + name + '="([^"]*)"'))?.[1]
const alternating = settings => on(settings?.match(/<w:evenAndOddHeaders(?=[\s/>])[^>]*>/)?.[0])

// What a save has to know of the opened file, by its baseline (readDocxBaseline): which kinds each section shows, its
// own or those of the section before. Kept beside the baseline, whose names are the damage the file had.
const known = new WeakMap()

/** Keeps that for `baseline`; `sections` come from pageWatch (docxPageFormats.js). True if a save without it could change the pages. */
export async function watchUnwritten(baseline, zip, sections) {
  const current = {}
  const shown = (sections.length ? sections : [{ refs: {} }]).map(({ refs, titlePg }) => {
    for (const [kind, id] of Object.entries(refs)) current[kind] = id?.startsWith(GIVEN) ? 'given' : 'own'
    return { titlePg: !!titlePg, ...current }
  })
  const settings = await zip.file('word/settings.xml')?.async('string')
  const was = { alternating: alternating(settings), sections: shown, ...(sections.background && !on(settings?.match(/<w:displayBackgroundShape(?=[\s/>])[^>]*>/)?.[0]) && { background: `<w:background${sections.background}/>` }) }
  known.set(baseline, JSON.stringify(was))
  return !!was.background || was.alternating || shown.some(one => one.titlePg || ['header', 'footer'].some(part => !one[part + ' default'] && (one[part + ' first'] || one[part + ' even'])))
}
/** One baseline for several files knows it only if they are all alike in this. */
export function shareUnwritten(baseline, baselines) {
  const [one, ...others] = baselines.map(each => known.get(each))
  if (one && others.every(other => other === one)) known.set(baseline, one)
  return baseline
}

function sectionsOf(xml) {
  const sections = []
  let earlier = false // in the section properties a tracked change keeps
  for (const m of xml.matchAll(/<\/?w:(sectPrChange|sectPr|headerReference|footerReference|titlePg|type)(?=[\s/>])[^>]*>/g)) {
    const [tag, name] = m, section = sections.at(-1)
    if (name === 'sectPrChange') earlier = !tag.startsWith('</') && !tag.endsWith('/>')
    else if (earlier) continue
    else if (name === 'sectPr') { if (!tag.startsWith('</')) sections.push({ refs: [], at: !tag.endsWith('/>') && m.index + tag.length }) }
    else if (!section || tag.startsWith('</')) continue
    else if (name === 'titlePg') section.titlePg = on(tag)
    else if (name === 'type') section.continuous = tag.includes('"continuous"')
    else section.refs.push({ kind: name.slice(0, 6) + ' ' + (attribute(tag, 'w:type') || 'default'), id: attribute(tag, 'r:id'), at: m.index, to: m.index + tag.length })
  }
  return sections
}

const inner = xml => xml.replace(/^[\s\S]*?<w:(?:hdr|ftr)(?=[\s/>])[^>]*>/, '').replace(/<\/w:(?:hdr|ftr)>\s*$/, '')
/** The elements right in `xml`, by name. */
function childrenOf(xml) {
  const found = {}
  let depth = 0, from = 0
  for (const m of (xml || '').matchAll(/<(\/?)(w:\w+)[^>]*?(\/?)>/g)) {
    if (m[1]) depth--
    else if (!depth) from = m.index
    if (!m[1] && !m[3]) depth++
    if (!depth) found[m[2]] = xml.slice(from, m.index + m[0].length)
  }
  return found
}
/** The attributes of an element; one without any is switched on. */
const valuesOf = xml => {
  const all = [...xml.match(/^<[^>]*>/)[0].matchAll(/\s(w:\w+)="([^"]*)"/g)].map(([, name, value]) => [name, value])
  return Object.fromEntries(all.length ? all : [['w:val', 'true']])
}
/** The paragraph properties of a style of the saved file, with those of the styles it is based on. */
function styleOf(styles, id) {
  const chain = []
  for (let next = id; next && chain.length < 20;) {
    const style = styles.match(new RegExp('<w:style\\s[^>]*w:styleId="' + next.replace(/[^\w-]/g, '\\$&') + '"[^>]*>([\\s\\S]*?)</w:style>'))?.[1]
    if (style === undefined) break
    chain.unshift(style)
    next = style.match(/<w:basedOn\s+w:val="([^"]*)"/)?.[1]
  }
  const own = {}
  for (const text of [styles.match(/<w:pPrDefault>([\s\S]*?)<\/w:pPrDefault>/)?.[1], ...chain]) {
    for (const [name, xml] of Object.entries(childrenOf(text?.match(/<w:pPr>([\s\S]*?)<\/w:pPr>/)?.[1]))) own[name] = { xml, values: { ...own[name]?.values, ...valuesOf(xml) } }
  }
  return own
}
const PLAIN = { 'w:bidi': ['0', 'false'], 'w:jc': ['start', 'left'], 'w:spacing': ['0'], 'w:ind': ['0'], 'w:suppressLineNumbers': ['0', 'false'], 'w:widowControl': ['1', 'true'] }
/** An empty paragraph as Writer makes it: nothing is set but what its style has, which Writer writes out again. */
function isBlank(part, styles) {
  const own = inner(part).trim()
  if (own === '<w:p/>') return true
  const [, properties] = own.match(/^<w:p><w:pPr>([\s\S]*?)<\/w:pPr>(?:<w:r><w:rPr>(?:<w:rtl w:val="\w+"\/>)?<\/w:rPr><\/w:r>)?<\/w:p>$/) || []
  if (properties === undefined) return false
  const { 'w:pStyle': style, 'w:rPr': marks, ...set } = childrenOf(properties), id = style && attribute(style, 'w:val')
  if (marks && !/^<w:rPr>(?:<\/w:rPr>)?$|^<w:rPr\/>$/.test(marks) || id && !['Header', 'Footer', 'Normal'].includes(id)) return false
  const like = styleOf(styles, id || 'Normal')
  return Object.entries(set).every(([name, xml]) => xml === like[name]?.xml ||
    /^<[^>]*\/>$/.test(xml) && (like[name] || PLAIN[name]) && Object.entries(valuesOf(xml)).every(([key, value]) => value === like[name]?.values[key] || like[name]?.values[key] === undefined && PLAIN[name]?.includes(value)))
}
/** A header or footer without what differs between two that are the same: ids, and the numbers its fields show. */
function plain(part, rels) {
  const targets = new Map([...(rels || '').matchAll(/<Relationship\s[^>]*>/g)].map(([tag]) => [attribute(tag, 'Id'), attribute(tag, 'Target')]))
  let field = 0
  return inner(part)
    .replace(/<v:shapetype\s[\s\S]*?<\/v:shapetype>/g, '').replace(/<w:ins\s[^>]*><\/w:ins>/g, '') // only the first of two has them
    .replace(/<w:fldChar\s[^>]*w:fldCharType="(\w+)"|(<w:t(?=[\s>])[^>]*>)[^<]*/g, (all, type, text) => {
      if (type) field += type === 'begin' ? 1 : type === 'end' ? -1 : 0
      return text && field > 0 ? text : all
    })
    .replace(/\s(r:\w+)="([^"]*)"/g, (all, name, id) => ` ${name}="${targets.get(id)}"`)
    .replace(/\s(?:w:id|id|name|w:name|relativeHeight|o:spid|w14:\w+|wp14:\w+)="[^"]*"/g, '')
}

/** A checked save without the headers and footers only Writer knows of, and with the page colour it does not; the same bytes if it has none, or if that is not certain. */
export async function withoutUnwritten(bytes, opened) {
  if (!known.has(opened)) return bytes
  try {
    const was = JSON.parse(known.get(opened)), read = async name => { const text = await readZipEntryText(bytes, name); return typeof text === 'string' ? text : '' }
    const xml = await read(DOCUMENT), sections = sectionsOf(xml), aligned = sections.length === was.sections.length
    const names = new Map([...(await read('word/_rels/document.xml.rels')).matchAll(/<Relationship\s[^>]*>/g)].map(([tag]) => [attribute(tag, 'Id'), ('word/' + attribute(tag, 'Target')).replace(/^word\/\//, '')]))
    const settings = await read('word/settings.xml'), styles = await read('word/styles.xml')
    const parts = new Map(), defaults = {}, stays = new Set(), early = {}, out = []
    const text = async name => parts.get(name) ?? parts.set(name, await read(name)).get(name)
    const compared = async name => plain(await text(name), await read(name.replace(/^word\//, 'word/_rels/') + '.rels'))
    const same = async (one, other) => one && other && await text(one) && await compared(one) === await compared(other)
    const body = xml.indexOf('<w:body>')
    if (was.background && body > 0 && !/<w:background[\s/>]/.test(xml.slice(0, body))) out.push([body, body, was.background])
    // Even pages of their own since: what they show is what the user saw there.
    if (!was.alternating && alternating(settings)) stays.add('header even').add('footer even')
    for (const [i, section] of sections.entries()) {
      // With other sections than before nobody knows which was which: a kind counts only if no section had it.
      const before = aligned ? [was.sections[i]] : was.sections
      // A first page of its own since, too. Writer gives one to a section that only goes on after one that has it.
      if (section.titlePg && !before.some(one => one.titlePg) && !(section.continuous && was.sections[i - 1]?.titlePg)) stays.add('header first').add('footer first')
      for (const { kind, id } of section.refs) if (kind.endsWith('default')) defaults[kind.slice(0, 6)] = names.get(id)
      // Writer also writes the empty one of a later section a section too early: there it goes back in.
      for (const kind of KINDS) if (aligned && section.at && early[kind] && before[0][kind] === 'own' && !section.refs.some(one => one.kind === kind)) { out.push([section.at, section.at, early[kind]]); delete early[kind] }
      for (const { kind, id, at, to } of section.refs) {
        delete early[kind]
        // Once one stays, so do those after it: without its own a section would show that one.
        if (stays.has(kind) || before.some(one => one[kind] === 'own')) continue
        const name = names.get(id), copied = !kind.endsWith('default') && !before.some(one => one[kind] === 'given')
        if (name && (isBlank(await text(name), styles) || copied && await same(name, defaults[kind.slice(0, 6)]))) { out.push([at, to, '']); early[kind] = xml.slice(at, to) }
        else stays.add(kind)
      }
    }
    if (!out.length) return bytes
    let left = '', from = 0
    for (const [at, to, instead] of out) { left += xml.slice(from, at) + instead; from = to }
    return await rewriteEntry(bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes), DOCUMENT, () => left + xml.slice(from))
  } catch (error) { console.warn('[docx-headers] Left as they are:', error); return bytes }
}
