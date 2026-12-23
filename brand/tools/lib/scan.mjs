// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Finds values of the default brand in files. Used by check-output.mjs (a build) and check-source.mjs (our source).
// The list of values comes from the default brand folder; nobody keeps it by hand.

import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { enabledSites, hashTree, isTodo, leaves } from './brand.mjs'
import { registrableDomain } from '../validate.mjs'
import { openContainer } from './archive.mjs'

/** Our copyright line in a file header names the holder of the code, not the product. */
const HEADER_LINE = 'SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors'
export const blankHeaders = (text) => text.replaceAll(HEADER_LINE, (m) => ' '.repeat(m.length))
const CHUNK = 8 * 1024 * 1024
const MARGIN = 4096
const MAX_DEPTH = 10

const esc = (s) => s.replace(/[.*+?^${}()|[\]\\/]/g, '\\$&')

/** One character, also in the escaped spellings that JavaScript, XML and URLs use. */
function charPattern(c) {
  if (/\s/.test(c)) return '(?:[ \\u00a0\\u202f]|&nbsp;|&#160;|%20|\\\\u00a0|\\\\xa0)'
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
  // Sub-domains belong to the brand, longer domains (aiworkdeck.com.evil.test) do not.
  domain: (v) => `(?:(?<![A-Za-z0-9-])|(?<=\\\\[nrt]))${esc(v)}(?![A-Za-z0-9-]|\\.[A-Za-z0-9])`,
  id: (v) => `(?:(?<![A-Za-z0-9_.-])|(?<=\\\\[nrt]))${esc(v)}(?![A-Za-z0-9_-])`,
  // A bare lower-case word such as the WPS registration name.
  bare: (v) => `(?:(?<![A-Za-z0-9_.@-])|(?<=\\\\[nrt]))${esc(v)}(?![A-Za-z0-9_-]|[./][A-Za-z0-9])`,
  folder: (v) => `(?<![A-Za-z0-9_])${esc(v)}(?![A-Za-z0-9_-]|\\.[A-Za-z0-9])`,
  repo: (v) => `${esc(v)}(?![A-Za-z0-9_-])`,
  artifact: (v) => `(?<![A-Za-z0-9_/-])${esc(v)}(?![A-Za-z0-9/])`,
  ports: (v) => v.split(',').map((p) => `${p}`).join('\\s*,\\s*'),
  port: (v) => `(?<=(?:localhost|127\\.0\\.0\\.1|\\[::1\\]):)${v}(?![0-9])`,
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
  all('name.locales', b.name.locales, 'text')
  // registrationLabel and incorporatedOn say nothing about whose product it is.
  const { legalName, shortName, copyrightHolder, registrationNo, registeredAddress, registrationAuthority, legalRepresentative } = b.company
  all('company', { legalName, copyrightHolder, registrationNo, registeredAddress, registrationAuthority }, 'text')
  all('company', { shortName, legalRepresentative }, 'word')
  all('contact', b.contact, 'text')
  const { tagline, lead, valueStatement, sourcesCaption } = loaded.copy.copy
  for (const [key, v] of Object.entries({ tagline, lead, valueStatement, sourcesCaption })) for (const l of ['zh', 'en']) add(`copy.${key}.${l}`, v && v[l], 'text')

  const domains = new Map()
  for (const id of enabledSites(loaded)) {
    const s = b.sites[id]
    for (const [p, v] of leaves({ web: s.web, hosts: s.hosts })) if ((/^https:/.test(v) || p.startsWith('hosts.firmPortals.')) && !domains.has(registrableDomain(v))) domains.set(registrableDomain(v), `sites.${id}.${p}`)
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

/** Two Chinese characters are 4 bytes in UTF-16; large binary files contain them by chance. UTF-8 (6 bytes) is searched. */
const isNoise = (text) => [...text].length < 3

/** A stretch of a picture that is found again when the file is embedded (in an .ico, an .icns, or as base64). */
function fingerprint(buf) {
  for (let pos = Math.floor(buf.length / 2); pos + 48 <= buf.length; pos += 48) {
    const w = buf.subarray(pos, pos + 48)
    if (new Set(w).size >= 32) return [w, ...[0, 1, 2].map((i) => Buffer.from(w.subarray(i, i + 45).toString('base64')))]
  }
  return []
}

function pictures(dirs) {
  const out = new Map()
  for (const dir of dirs) {
    for (const [rel, sha] of Object.entries(hashTree(dir))) if (/\.(png|bmp|ico|icns|svg|webp|jpe?g|gif)$/i.test(rel)) out.set(sha, { key: `${path.basename(dir)}/${rel}`, parts: fingerprint(fs.readFileSync(path.join(dir, rel))) })
  }
  return out
}

/**
 * Prepares the search for values of `def` that `built` does not have itself.
 * extraArt: folders with icons that were generated from the default art.
 */
export function createScanner(def, { built = null, extraArt = [] } = {}) {
  const ownValues = built ? brandValues(built) : []
  const own = new Set(ownValues.map((v) => v.value.toLowerCase()))
  // An address that the built brand names itself is its own in full, whatever words it contains.
  const ownAddresses = ownValues.filter((v) => v.kind === 'repo').sort((a, b) => b.value.length - a.value.length).map((v) => KINDS.repo(v.value)).join('|')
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
        hits.push({ key: rule.key, value: rule.value, text: m[0], index: m.index, word: wordAround(text, m.index, m[0].length), line: lineAround(text, m.index) })
      }
    }
    // One place counts once: 公富 inside the full company name is not a second hit.
    hits.sort((a, b) => a.index - b.index || b.text.length - a.text.length)
    let end = -1
    return hits.filter((h) => { const outside = h.index + h.text.length > end; if (outside) end = h.index + h.text.length; return outside })
  }

  function scanEncoding(buf, encoding, offset = 0) {
    const hits = []
    const unit = encoding === 'utf8' ? 1 : 2
    const cut = (p) => { while (unit === 1 && p > 0 && p < buf.length && (buf[p] & 0xc0) === 0x80) p -= 1; return p }
    const decode = (a, b) => buf.toString(encoding, a, b)
    for (let pos = offset; pos < buf.length;) {
      const end = pos + CHUNK >= buf.length ? buf.length : cut(pos + CHUNK)
      const lead = decode(Math.max(offset, cut(pos - 256 * unit)), pos)
      const core = decode(pos, end)
      const tail = decode(end, Math.min(buf.length, cut(end + MARGIN)))
      const text = blankHeaders(lead + core + tail)
      hits.push(...scanText(text, lead.length, lead.length + core.length))
      pos = end
    }
    return hits
  }

  /** Hits in the bytes of one file, without opening it. */
  function scanBytes(buf) {
    const picture = art.get(crypto.createHash('sha256').update(buf).digest('hex'))
    if (picture) return [{ key: picture.key, value: picture.key, text: 'the picture itself', word: '', line: '', encoding: 'file' }]
    const hits = scanEncoding(buf, 'utf8').map((h) => ({ ...h, encoding: 'utf8' }))
    if (buf.includes(0)) {
      for (const o of [0, 1]) {
        hits.push(...scanEncoding(buf, 'utf16le', o).filter((h) => !isNoise(h.text)).map((h) => ({ ...h, encoding: 'utf16le' })))
        // Latin text in the other byte order was found above, one byte further on; only other scripts need the swap.
        const swapped = Buffer.from(buf.subarray(o, o + ((buf.length - o) & ~1))).swap16()
        hits.push(...scanEncoding(swapped, 'utf16le').filter((h) => !isNoise(h.text) && /[^\x00-\xff]/.test(h.text)).map((h) => ({ ...h, encoding: 'utf16be' })))
      }
    }
    for (const { key, parts } of art.values()) if (parts.some((p) => buf.includes(p))) hits.push({ key, value: key, text: 'the picture inside this file', word: '', line: '', encoding: 'embedded' })
    return hits
  }

  /** Hits in a file and in everything packed inside it. Also returns containers that could not be opened. */
  function scanFile(name, buf, depth = 0) {
    const found = scanBytes(buf).map((h) => ({ file: name, ...h }))
    const sealed = []
    let box
    try {
      box = depth < MAX_DEPTH ? openContainer(name, buf) : { sealed: 'too many archives inside each other' }
      for (const m of box?.members || []) {
        const sub = scanFile(`${name}!/${m.name}`, typeof m.data === 'function' ? m.data() : m.data, depth + 1)
        found.push(...sub.found)
        sealed.push(...sub.sealed)
      }
    } catch (e) { box = { sealed: `damaged archive (${e.message})` } }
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
  return text.slice(a, b)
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
  const byValue = values.map((e) => ({ path: globToRegExp(e.path || '**'), re: new RegExp(e.value), reason: e.reason }))
  const find = (list, name) => list.find((e) => e.re.test(name))?.reason ?? null
  return {
    allowsPath: (name) => find(byPath[0], name),
    allowsSealed: (name) => find(byPath[0], name) ?? find(byPath[1], name),
    allows: (hit) => find(byPath[0], hit.file) ?? byValue.find((e) => e.path.test(hit.file) && e.re.test(hit.word || hit.text))?.reason ?? null,
  }
}

/** Path pattern of the allow lists: ** any folders, * inside one name, {a,b} either. */
export function globToRegExp(glob) {
  const parts = { '**/': '(?:.*/)?', '**': '.*', '*': '[^/]*', '{': '(?:', '}': ')', ',': '|' }
  return new RegExp(`^${glob.split(/(\*\*\/|\*\*|\*|\{|\}|,)/).map((p) => parts[p] ?? esc(p)).join('')}$`)
}
