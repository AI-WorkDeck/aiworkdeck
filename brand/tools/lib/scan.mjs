// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Finds values of the default brand in files. Used by check-output.mjs (a build) and check-source.mjs (our source).
// The list of values comes from the default brand folder; nobody keeps it by hand.

import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { KIT_DIR, TOKEN_RE, enabledSites, hashTree, isTodo, leaves } from './brand.mjs'
import { registrableDomain } from '../validate.mjs'
import { openContainer, unpackSealed } from './archive.mjs'

/** Our copyright line in a file header names the holder of the code, not the product. */
const HEADER_LINE = /SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司(?: \(BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED\))? and AI WorkDeck contributors/g
export const blankHeaders = (text) => text.replaceAll(HEADER_LINE, (m) => ' '.repeat(m.length))
/** How much text around a candidate the full rules see; more than the longest value and a line with a comment. */
const MARGIN = 4096
const MAX_DEPTH = 10

const esc = (s) => s.replace(/[.*+?^${}()|[\]\\/]/g, '\\$&')

/** One character, also in the escaped spellings that JavaScript, XML and URLs use. */
function charPattern(c) {
  if (/\s/.test(c)) return '(?:[ \\u00a0\\u202f]|&nbsp;|&#160;|%20|\\\\u00a0|\\\\xa0|\\\\u0020|\\\\x20)'
  const n = c.codePointAt(0)
  if (n < 128) return esc(c)
  const hex = n.toString(16).padStart(4, '0')
  return `(?:${c}|\\\\u${hex}|&#${n};|&#x${hex};|${encodeURIComponent(c)})`
}
const phrase = (s) => [...s].map(charPattern).join('')

// How each kind of value is recognised. before/after keep a value from matching inside a longer word or address.
const KINDS = {
  text: (v) => phrase(v),
  // Names of people and short names: whole words only.
  word: (v) => `(?<![A-Za-z])${phrase(v)}(?![A-Za-z])`,
  // Sub-domains belong to the brand, longer domains (aiworkdeck.com.evil.test, workdeck.ai-x.example) do not. A hyphen
  // with a word behind it is a compound (workdeck.ai-Konto) and counts.
  domain: (v) => `(?:(?<![A-Za-z0-9-])|(?<=\\\\[nrt]))${esc(v)}(?![A-Za-z0-9]|\\.[A-Za-z0-9]|-[A-Za-z0-9-]*\\.[A-Za-z0-9])`,
  id: (v) => `(?:(?<![A-Za-z0-9_.-])|(?<=\\\\[nrt]))${esc(v)}(?![A-Za-z0-9_-])`,
  // A bare lower-case word such as the WPS registration name.
  bare: (v) => `(?:(?<![A-Za-z0-9_.@-])|(?<=\\\\[nrt]))${esc(v)}(?![A-Za-z0-9_-]|[./][A-Za-z0-9])`,
  folder: (v) => `(?<![A-Za-z0-9_])${esc(v)}(?![A-Za-z0-9_]|\\.[A-Za-z0-9])`,
  repo: (v) => `${esc(v)}(?![A-Za-z0-9_-])`,
  artifact: (v) => `(?<![A-Za-z0-9_/-])${esc(v)}(?![A-Za-z0-9/])`,
  ports: (v) => v.split(',').map((p) => `${p}`).join('\\s*,\\s*'),
  // A bare number says nothing; behind a host or the word port it does.
  port: (v) => `(?<=(?:localhost|127\\.0\\.0\\.1|\\[::1\\]):|(?<!re|sup|ex|im|trans|pass|air|view)port["']?\\s{0,3}[:=]\\s{0,3}["']?)${v}(?![0-9])`,
  key: (v) => esc(v),
}
const CASE_MATTERS = new Set(['bare', 'key', 'word'])

/** Every value of a brand that identifies it: [{ key, value, kind }]. */
export function brandValues(loaded) {
  const { brand: b } = loaded
  const out = []
  const add = (key, value, kind) => { if (value !== undefined && value !== null && value !== '' && !isTodo(value)) out.push({ key, value: String(value), kind }) }
  const all = (key, obj, kind) => { for (const [p, v] of leaves(obj || {})) if (typeof v === 'string') add(`${key}.${p}`, v, kind) }

  add('name.full', b.name.full, 'text')
  add('name.short', b.name.short, b.name.short.length > 5 ? 'text' : 'word')
  add('name.ascii', b.name.ascii, 'text')
  for (const [p, v] of leaves(b.name.locales)) {
    // The German compound form equals the first part of installer names, which has a rule of its own below.
    if (v !== b.ids.desktop.artifactBaseName) add(`name.locales.${p}`, v, 'text')
  }
  // registrationLabel and incorporatedOn say nothing about whose product it is.
  for (const [key, company] of [['company', b.company], ...Object.entries(b.sites).map(([id, s]) => [`sites.${id}.company`, s?.company])]) {
    const { legalName, shortName, copyrightHolder, registrationNo, registeredAddress, registrationAuthority, legalRepresentative } = company || {}
    all(key, { legalName, copyrightHolder, registrationNo, registeredAddress, registrationAuthority }, 'text')
    all(key, { shortName, legalRepresentative }, 'word')
  }
  all('contact', b.contact, 'text')
  const { tagline, lead, valueStatement, sourcesCaption } = loaded.copy.copy
  for (const [key, v] of Object.entries({ tagline, lead, valueStatement, sourcesCaption })) for (const l of ['zh', 'zh-Hant', 'en']) add(`copy.${key}.${l}`, v && v[l], 'text')

  const domains = new Map()
  // Websites before services, so that a hit is named after the address people know.
  const addresses = ['web', 'hosts'].flatMap((part) => enabledSites(loaded).flatMap((id) => leaves({ [part]: b.sites[id][part] }).map(([p, v]) => [id, p, v])))
  for (const [id, p, v] of addresses) {
    if ((/^https:/.test(v) || /^hosts\.(firmPortals|fileDownloads)\./.test(p)) && !domains.has(registrableDomain(v))) domains.set(registrableDomain(v), `sites.${id}.${p}`)
  }
  for (const id of enabledSites(loaded)) {
    const s = b.sites[id]
    all(`sites.${id}.filing`, s.filing, 'text')
    add(`sites.${id}.contactEmail`, s.contactEmail, 'text')
  }
  for (const [d, key] of domains) add(key, d, 'domain')

  // An address on a shared host such as github.com is ours through its path.
  const shared = [['source.url', b.source?.url], ...leaves(b.links || {}).map(([p, v]) => [`links.${p}`, v]), ...leaves(b.update.manifestUrls || {}).map(([p, v]) => [`update.manifestUrls.${p}`, v])]
  for (const [key, url] of shared) {
    if (!url || isTodo(url) || domains.has(registrableDomain(url))) continue
    const u = new URL(url)
    add(key, u.host + u.pathname.replace(/\/$/, ''), 'repo')
    if (key === 'source.url' && u.pathname.split('/').length > 2) add(key, `${u.host}/${u.pathname.split('/')[1]}`, 'repo')
  }

  const { ids } = b
  add('ids.dataDirName', ids.dataDirName, 'folder')
  add('ids.ports', ids.ports.join(','), 'ports')
  ids.ports.forEach((p, i) => add(`ids.ports.${i}`, p, 'port'))
  if (ids.urlScheme) add('ids.urlScheme', `${ids.urlScheme}://`, 'id')
  add('ids.documentAiAuthor', ids.documentAiAuthor, 'text')
  add('ids.totpIssuer', ids.totpIssuer, 'text')
  add('ids.desktop.artifactBaseName', ids.desktop.artifactBaseName, 'artifact')
  add('ids.miniprogram.projectName', ids.miniprogram?.projectName, 'text')
  const { artifactBaseName, ...desktop } = ids.desktop
  for (const [group, obj] of Object.entries({ desktop, office: ids.office, ios: ids.ios, android: ids.android, 'miniprogram.appId': ids.miniprogram?.appId, harmony: ids.harmony })) {
    for (const [p, v] of leaves(obj || {})) add(`ids.${group}${p ? `.${p}` : ''}`, v, /^[a-z]+$/.test(v) ? 'bare' : 'id')
  }
  add('messaging.sms.signName', b.messaging.sms?.signName, 'text')
  add('messaging.sms.templateCode', b.messaging.sms?.templateCode, 'id')
  add('messaging.mail.fromName', b.messaging.mail.fromName, 'text')

  // The last 44 characters of the PEM body are the raw key; they are found with or without the PEM frame.
  for (const rel of Object.keys(hashTree(path.join(loaded.dir, 'keys')))) {
    if (rel.endsWith('.pub.pem')) add(`keys/${rel}`, fs.readFileSync(path.join(loaded.dir, 'keys', rel), 'utf8').replace(/-----[^-]+-----|\s/g, '').slice(-44), 'key')
  }
  // Drawings that end up inside a script: the path data of vector art.
  for (const dir of ['logo', 'art']) {
    for (const rel of Object.keys(hashTree(path.join(loaded.dir, dir)))) {
      if (rel.endsWith('.svg')) for (const m of fs.readFileSync(path.join(loaded.dir, dir, rel), 'utf8').matchAll(/\sd="([^"]{20,})"/g)) add(`${dir}/${rel}`, m[1], 'key')
    }
  }
  return out
}

// ---- First pass. The full rules are slow on large files, so one walk over the bytes looks for a fixed piece of every
// value in every encoding, and the rules then judge only the text around the pieces found.

const SPACES = [' ', '\u00a0', '\u202f', '&nbsp;', '&#160;', '%20', '\\u00a0', '\\xa0', '\\u0020', '\\x20']
const SPELLINGS = [(c) => c, (c) => `\\u${c.codePointAt(0).toString(16).padStart(4, '0')}`, (c) => `&#${c.codePointAt(0)};`, (c) => `&#x${c.codePointAt(0).toString(16)};`, (c) => encodeURIComponent(c)]

/** Texts of which at least one stands in every place that the rule matches (capital letters aside). */
function pieces({ kind, value }) {
  if (kind === 'ports') return [value.split(',')[0]]
  const run = value.match(/[!-~]+/g)?.sort((a, b) => b.length - a.length)[0] || ''
  if (run.length >= 4) return [run]
  return [...new Set(SPELLINGS.flatMap((spell) => SPACES.map((space) => [...value].map((c) => (c === ' ' ? space : c.charCodeAt(0) < 128 ? c : spell(c))).join(''))))]
}

const fold = Uint8Array.from({ length: 256 }, (_, b) => (b >= 65 && b <= 90 ? b + 32 : b))
const slot = (word) => Math.imul(word, 0x9e3779b1) >>> 10

function createFilter(rules, art) {
  const table = new Uint8Array(1 << 22)
  const buckets = new Map()
  const seen = new Set()
  const add = (bytes, tag, exact) => {
    if (bytes.length < 4) throw new Error(`a value of the default brand is too short to search for: ${bytes}`)
    const id = `${tag} ${bytes.toString('hex')}`
    if (seen.has(id)) return
    seen.add(id)
    const folded = bytes.map((b) => fold[b])
    const word = folded[0] * 0x1000000 + (folded[1] << 16) + (folded[2] << 8) + folded[3]
    table[slot(word)] = 1
    if (!buckets.has(word)) buckets.set(word, [])
    buckets.get(word).push({ bytes: exact ? bytes : folded, tag, exact })
  }
  for (const rule of rules) {
    for (const piece of pieces(rule)) {
      add(Buffer.from(piece), 'utf8', false)
      const le = Buffer.from(piece, 'utf16le')
      add(le, 'utf16le', false)
      add(Buffer.from(le).swap16(), 'utf16be', false)
    }
  }
  for (const { key, parts } of art.values()) for (const part of parts) add(Buffer.from(part), `picture ${key}`, true)

  return (buf) => {
    const found = { utf8: [], 'utf16le-0': [], 'utf16le-1': [], 'utf16be-0': [], 'utf16be-1': [] }
    const embedded = new Set()
    let word = 0
    for (let i = 0; i < buf.length; i += 1) {
      word = ((word << 8) | fold[buf[i]]) >>> 0
      if (table[slot(word)] === 0 || i < 3) continue
      for (const { bytes, tag, exact } of buckets.get(word) || []) {
        const at = i - 3
        if (at + bytes.length > buf.length) continue
        let n = 0
        while (n < bytes.length && (exact ? buf[at + n] : fold[buf[at + n]]) === bytes[n]) n += 1
        if (n < bytes.length) continue
        if (tag.startsWith('picture ')) embedded.add(tag.slice(8))
        else (tag === 'utf8' ? found.utf8 : found[`${tag}-${at & 1}`]).push(at)
      }
    }
    // Latin text reads the same in both byte orders, one byte apart. It counts once.
    for (const odd of [0, 1]) {
      const little = new Set(found[`utf16le-${1 - odd}`])
      found[`utf16be-${odd}`] = found[`utf16be-${odd}`].filter((at) => !little.has(at + 1))
    }
    return { places: Object.fromEntries(Object.entries(found).filter(([, l]) => l.length)), pictures: embedded }
  }
}

/** Joins the surroundings of all candidates into separate stretches of the file. */
function windows(positions, length, margin) {
  const out = []
  for (const p of positions) {
    const from = Math.max(0, p - margin)
    const to = Math.min(length, p + 2 * margin)
    if (out.length && from <= out.at(-1)[1]) out.at(-1)[1] = Math.max(out.at(-1)[1], to)
    else out.push([from, to])
  }
  return out
}

const charStart = (buf, at) => { let p = at; while (p > 0 && p < buf.length && (buf[p] & 0xc0) === 0x80) p -= 1; return p }

/** A stretch of a picture that is found again when the file is embedded (in an .ico, an .icns, or as base64). */
export function distinctPart(buf) {
  for (let pos = Math.floor(buf.length / 2); pos + 48 <= buf.length; pos += 48) if (new Set(buf.subarray(pos, pos + 48)).size >= 32) return buf.subarray(pos, pos + 48)
  return null
}
const spellings = (part) => (part ? [part, ...[0, 1, 2].map((i) => Buffer.from(part.subarray(i, i + 45).toString('base64')))] : [])

function pictures(dirs) {
  const out = new Map()
  for (const dir of dirs) {
    for (const [rel, sha] of Object.entries(hashTree(dir))) if (/\.(png|bmp|ico|icns|svg|webp|jpe?g|gif)$/i.test(rel)) out.set(sha, { key: `${path.basename(dir)}/${rel}`, parts: spellings(distinctPart(fs.readFileSync(path.join(dir, rel)))) })
  }
  return out
}

/**
 * Prepares the search for values of `def` that `built` does not have itself.
 * extraArt: folders with icons that were generated from the default art.
 */
/** Nothing runs in these files, so a token in them is shown as it is. Scripts replace theirs when they load a language. */
const FINISHED_PAGE = /\.(html?|plist)$/i

/** The text of a page by encoding; UTF-16 only when the file has zero bytes. */
function pageTexts(buf) {
  const texts = { utf8: buf.toString('utf8') }
  if (!buf.includes(0)) return texts
  const even = buf.subarray(0, buf.length & ~1)
  return { ...texts, utf16le: even.toString('utf16le'), utf16be: Buffer.from(even).swap16().toString('utf16le') }
}

export function createScanner(def, { built = null, extraArt = [] } = {}) {
  const ownValues = built ? brandValues(built) : []
  // The brand's email templates are pages too, but the program fills them in when it sends one.
  const mailFolder = `/${path.posix.normalize(built?.brand.messaging.mail.templatesDir || 'templates/email').replace(/\/$/, '')}/`
  // A whole domain of ours never becomes free because a brand names one address in it.
  const own = new Set(ownValues.filter((v) => v.kind !== 'domain').map((v) => v.value.toLowerCase()))
  // Only as its source address or a link may a brand name an address of ours on purpose; validate refuses it elsewhere.
  // That address and, when it has a path, what lies below it are free. Other addresses of the same domain are not.
  const ownAddresses = built ? [...new Set(leaves({ source: built.brand.source, links: built.brand.links }).map(([, v]) => v).filter((v) => /^https:\/\//.test(v)))]
    .map((v) => v.replace(/^https:\/\//, '').replace(/\/$/, '')).sort((a, b) => b.length - a.length)
    .map((v) => `(?<![A-Za-z0-9.-])${esc(v)}(?![A-Za-z0-9_-]|\\.[A-Za-z0-9]${v.includes('/') ? '' : '|/[A-Za-z0-9]'})`).join('|') : ''
  const blankOwn = ownAddresses ? (text) => text.replace(new RegExp(ownAddresses, 'gi'), (m) => ' '.repeat(m.length)) : (text) => text
  const seen = new Set()
  const rules = brandValues(def)
    .filter((v) => !own.has(v.value.toLowerCase()) && !seen.has(v.value) && seen.add(v.value))
    .sort((a, b) => b.value.length - a.value.length)
    .map((v) => ({ ...v, source: KINDS[v.kind](v.value) }))
  const compile = (list, flags) => (list.length ? { list, re: new RegExp(list.map((r) => r.source).join('|'), flags), each: list.map((r) => new RegExp(r.source, `${flags}y`.replace('g', ''))) } : null)
  const sets = [compile(rules.filter((r) => !CASE_MATTERS.has(r.kind)), 'gi'), compile(rules.filter((r) => CASE_MATTERS.has(r.kind)), 'g')].filter(Boolean)
  const ascii = def.brand.name.ascii
  const art = pictures([...['logo', 'art'].map((d) => path.join(def.dir, d)), ...extraArt])
  for (const { name, sha256, part } of JSON.parse(fs.readFileSync(path.join(KIT_DIR, 'allow/default-art.json'), 'utf8')).pictures) {
    const sha = sha256.replace('sha256:', '')
    if (!art.has(sha)) art.set(sha, { key: name, parts: spellings(part && Buffer.from(part, 'base64')) })
  }
  if (built) for (const d of ['logo', 'art']) for (const sha of Object.values(hashTree(path.join(built.dir, d)))) art.delete(sha)

  /** Hits in one decoded text: { key, value, text, index }. */
  function scanText(original, from = 0, to = original.length) {
    const text = blankOwn(original)
    const hits = []
    for (const { list, re, each } of sets) {
      re.lastIndex = 0
      for (let m; (m = re.exec(text));) {
        if (m.index < from || m.index >= to) continue
        const i = each.findIndex((r) => { r.lastIndex = m.index; return r.test(text) })
        const rule = list[i]
        // The ASCII name in one case only (aiworkdeck, AIWORKDECK) is an identifier; the id rules judge those.
        if (rule.value === ascii && (m[0] === m[0].toLowerCase() || m[0] === m[0].toUpperCase())) { re.lastIndex = m.index + 1; continue }
        hits.push({ key: rule.key, value: rule.value, text: m[0], index: m.index, ...wordAround(text, m.index, m[0].length), line: lineAround(text, m.index), before: text.slice(Math.max(0, m.index - 60), m.index) })
      }
    }
    // One place counts once: 公富 inside the full company name is not a second hit.
    hits.sort((a, b) => a.index - b.index || b.text.length - a.text.length)
    let end = -1
    return hits.filter((h) => { const outside = h.index + h.text.length > end; if (outside) end = h.index + h.text.length; return outside })
  }

  const findCandidates = createFilter(rules, art)

  /** Two Chinese characters are only 4 bytes in UTF-16, which large binary files contain by chance; there they must stand alone. */
  const isNoise = (h, text) => [...h.text].length < 3 && [text[h.index - 1], text[h.index + h.text.length]].some((c) => c !== undefined && c > '\x7f' && c !== '\ufeff')

  /** Hits in the bytes of one file, without opening it. */
  function scanBytes(buf) {
    const picture = art.get(crypto.createHash('sha256').update(buf).digest('hex'))
    if (picture) return [{ key: picture.key, value: picture.key, text: 'the picture itself', word: '', line: '', encoding: 'file' }]
    const { places, pictures: embedded } = findCandidates(buf)
    const hits = [...embedded].map((key) => ({ key, value: key, text: 'the picture inside this file', word: '', line: '', encoding: 'embedded' }))
    for (const [name, positions] of Object.entries(places)) {
      const encoding = name.slice(0, 7).replace(/-$/, '')
      for (const [from, to] of windows(positions, buf.length, encoding === 'utf8' ? MARGIN : 2 * MARGIN)) {
        const [a, b] = encoding === 'utf8' ? [charStart(buf, from), charStart(buf, to)] : [from + ((positions[0] - from) & 1), to - ((to - positions[0]) & 1)]
        const text = encoding === 'utf16be' ? Buffer.from(buf.subarray(a, b)).swap16().toString('utf16le') : buf.toString(encoding, a, b)
        hits.push(...scanText(blankHeaders(text)).filter((h) => encoding === 'utf8' || !isNoise(h, text)).map((h) => ({ ...h, encoding })))
      }
    }
    return hits
  }

  /** Hits in a file and in everything packed inside it. Also returns containers that could not be opened. */
  function scanFile(name, buf, depth = 0) {
    const found = scanBytes(buf).map((h) => ({ file: name, ...h }))
    if (built && FINISHED_PAGE.test(name) && !name.includes(mailFolder)) for (const [encoding, text] of Object.entries(pageTexts(buf))) for (const m of text.matchAll(TOKEN_RE)) found.push({ file: name, key: 'unreplaced token', value: m[1], text: m[0], word: m[0], line: '', before: text.slice(Math.max(0, m.index - 60), m.index), encoding })
    const sealed = []
    let box
    try {
      box = depth < MAX_DEPTH ? openContainer(name, buf) : { sealed: 'too many archives inside each other' }
      if (built && box?.sealed) {
        const unpacked = unpackSealed(buf)
        box = unpacked.problem ? { sealed: `${box.sealed}; ${unpacked.problem}` } : unpacked
        // The list of names is packed as well, so a name shows only here.
        for (const { name: member } of box.members || []) found.push(...scanText(member).map((h) => ({ file: `${name}!/${member}`, ...h, encoding: 'file name' })))
      }
      for (const m of box?.members || []) {
        const sub = scanFile(`${name}!/${m.name}`, typeof m.data === 'function' ? m.data() : m.data, depth + 1)
        found.push(...sub.found)
        sealed.push(...sub.sealed)
      }
    } catch (e) {
      box?.close?.()
      box = { sealed: `damaged archive (${e.message})` }
    }
    box?.close?.()
    if (box?.sealed) sealed.push({ file: name, kind: box.sealed })
    return { found, sealed }
  }

  return { rules, scanText, scanBytes, scanFile }
}

/** The unbroken run of name and path characters around a hit: com.example.Foo, https://host/path. */
function wordAround(text, index, length) {
  let a = index
  let b = index + length
  while (a > 0 && index - a < 120 && /[\w.$:/@-]/.test(text[a - 1])) a -= 1
  while (b < text.length && b - index - length < 120 && /[\w.$:/@-]/.test(text[b])) b += 1
  return { word: text.slice(a, b), at: index - a }
}

function lineAround(text, index) {
  const a = text.lastIndexOf('\n', index) + 1
  const b = text.indexOf('\n', index)
  return text.slice(Math.max(a, index - 400), Math.min(b < 0 ? text.length : b, index + 400))
}

/** The rules of an allow list file. allows(hit) and allowsSealed(file) return the reason or null. */
export function readAllowList(file) {
  const { paths = [], values = [], unopened = [] } = JSON.parse(fs.readFileSync(file, 'utf8'))
  for (const e of [...paths, ...values, ...unopened]) if (!e.reason) throw new Error(`${file}: every entry needs a reason`)
  const byPath = [paths, unopened].map((l) => l.map((e) => ({ re: globToRegExp(e.path), reason: e.reason })))
  const byValue = values.map((e) => ({ path: globToRegExp(e.path || '**'), re: new RegExp(e.value, 'g'), before: e.before ? new RegExp(e.before) : null, reason: e.reason }))
  // The expression must match at the hit itself, not at a harmless name next to it.
  const covers = (re, { word, text, at = 0 }) => Array.from((word || text).matchAll(re)).some((m) => m.index <= at && at + text.length <= m.index + m[0].length)
  // An archive that is allowed is allowed with everything in it.
  const outer = (name) => name.split('!/').map((_, i, parts) => parts.slice(0, i + 1).join('!/'))
  const find = (list, name) => list.find((e) => outer(name).some((n) => e.re.test(n)))?.reason ?? null
  return {
    allowsPath: (name) => find(byPath[0], name),
    allowsSealed: (name) => find(byPath[0], name) ?? find(byPath[1], name),
    allows: (hit) => find(byPath[0], hit.file) ?? byValue.find((e) => e.path.test(hit.file) && covers(e.re, hit) && (!e.before || e.before.test(hit.before || '')))?.reason ?? null,
  }
}

/** Path pattern of the allow lists: ** any folders, * inside one name, {a,b} either. */
export function globToRegExp(glob) {
  const parts = { '**/': '(?:.*/)?', '**': '.*', '*': '[^/]*', '{': '(?:', '}': ')', ',': '|' }
  return new RegExp(`^${glob.split(/(\*\*\/|\*\*|\*|\{|\}|,)/).map((p) => parts[p] ?? esc(p)).join('')}$`)
}
