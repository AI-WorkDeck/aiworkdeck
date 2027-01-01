// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
'use strict'
// Loads a brand folder. No dependencies. brand.mjs exports the same functions for ES modules.
// The exported names, their arguments and the fields of resolveBrand() only ever grow (brand/README.md, "Interface").

const fs = require('node:fs')
const path = require('node:path')
const crypto = require('node:crypto')
const { TOKEN_RE, resolveTokens, resolveDeep, listTokens } = require('./tokens.cjs')

const KIT_DIR = path.resolve(__dirname, '..', '..')
const DEFAULT_BRAND_ID = 'aiworkdeck'
const DEFAULT_BRAND_DIR = path.join(KIT_DIR, DEFAULT_BRAND_ID)
const SCHEMA_VERSION = 1
const SITE_IDS = ['cn', 'intl']
const UNLOCKS = ['clipboard.unlimited', 'stage.unlimited']
/** The original project. The licence and notice pages of every other brand show this line word for word. */
const UPSTREAM_NOTICE = 'Based on AI WorkDeck. Copyright 2026 北京公富信息技术有限公司 and AI WorkDeck contributors. Licensed under AGPL-3.0-or-later. Source: https://github.com/AI-WorkDeck/aiworkdeck'

const readJson = (file) => JSON.parse(fs.readFileSync(file, 'utf8'))
const LOCALES = readJson(path.join(KIT_DIR, 'locales.json')).locales
const isObject = (v) => v !== null && typeof v === 'object' && !Array.isArray(v)
const isTodo = (v) => typeof v === 'string' && v.startsWith('TODO')

/** The brand folder a build uses: AWD_BRAND_DIR when set (absolute path), else the default brand. */
function brandDir(env = process.env) {
  const dir = String((env && env.AWD_BRAND_DIR) || '').trim()
  if (!dir) return DEFAULT_BRAND_DIR
  if (!path.isAbsolute(dir)) throw new Error(`AWD_BRAND_DIR must be an absolute path, got "${dir}"`)
  return path.resolve(dir)
}

/** Any locale code of the three repos (zh-CN, zh, zh-Hans, pt, ...) to the desktop code; null when unknown. */
function canonicalLocale(code) {
  const c = String(code || '').toLowerCase().replace(/_/g, '-')
  const hit = LOCALES.find((l) => [l.code, l.website, l.mobile].some((x) => x.toLowerCase() === c))
  return hit ? hit.code : null
}

/** Joins a path from a brand file to the brand folder and refuses to leave it. */
function inside(dir, rel) {
  const abs = path.resolve(dir, rel)
  if (abs !== path.resolve(dir) && !abs.startsWith(path.resolve(dir) + path.sep)) throw new Error(`"${rel}" points outside the brand folder`)
  return abs
}

function getPath(obj, dotted) {
  return String(dotted).split('.').reduce((o, k) => (o === null || o === undefined ? undefined : o[k]), obj)
}

/** Every leaf value as [dotted path, value]; array items use their index. */
function leaves(value, prefix = '') {
  if (value !== null && typeof value === 'object') {
    return Object.entries(value).flatMap(([k, v]) => leaves(v, prefix ? `${prefix}.${k}` : k))
  }
  return [[prefix, value]]
}

/**
 * An unlock without a price means that its limit does not apply. The default brand sells every unlock on every site, so
 * a gap in its pricing.json is a mistake that would lift our own limits. Returns the problems; [] for other brands.
 */
function missingUnlocks(brand, pricing) {
  if (brand.id !== DEFAULT_BRAND_ID) return []
  return SITE_IDS.filter((id) => brand.sites[id] && brand.sites[id].enabled).flatMap((id) => UNLOCKS
    .filter((name) => !(Number.isInteger(getPath(pricing, `${id}.unlocks`)?.[name]) && pricing[id].unlocks[name] > 0))
    .map((name) => `pricing.json ${id}.unlocks.${name}: is ${getPath(pricing, `${id}.unlocks`)?.[name] === undefined ? 'missing' : 'not a price'}; without it the default brand would lose this limit`))
}

function draftValue(value) {
  if (isTodo(value)) return 'TODO'
  if (Array.isArray(value)) return value.map(draftValue)
  if (isObject(value)) return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, draftValue(v)]))
  return value
}

/**
 * Reads the folder and checks what every build needs. The full check is validate.mjs.
 * options: dir (default: brandDir(env)), env, draft (default: AWD_BRAND_DRAFT=1; TODO values then read as "TODO").
 * Returns { dir, id, isDefault, draft, brand, palette, theme, copy, pricing }; pricing is null when the brand sells nothing.
 */
function loadBrand(options = {}) {
  const env = options.env || process.env
  const dir = options.dir ? path.resolve(options.dir) : brandDir(env)
  const draft = options.draft === undefined ? env.AWD_BRAND_DRAFT === '1' : !!options.draft
  const read = (name) => {
    const file = path.join(dir, name)
    if (!fs.existsSync(file)) throw new Error(`brand folder ${dir} has no ${name}`)
    try { return readJson(file) } catch (e) { throw new Error(`${file}: ${e.message}`) }
  }
  const files = { brand: read('brand.json'), palette: read('palette.json'), theme: read('theme.json'), copy: read('copy.json'), pricing: fs.existsSync(path.join(dir, 'pricing.json')) ? read('pricing.json') : null }
  const { brand } = files
  if (brand.schemaVersion !== SCHEMA_VERSION) {
    throw new Error(`brand "${brand.id}" uses schemaVersion ${brand.schemaVersion}; this kit reads ${SCHEMA_VERSION}. See brand/CHANGELOG.md`)
  }
  const required = readJson(path.join(KIT_DIR, 'schema', 'brand-schema.json')).required
  const missing = required.filter((k) => brand[k] === undefined)
  if (missing.length) throw new Error(`brand.json of ${dir} lacks: ${missing.join(', ')}`)
  const gaps = missingUnlocks(brand, files.pricing)
  if (gaps.length) throw new Error(`${dir}: ${gaps.join('; ')}`)
  if (!draft) {
    const open = Object.entries(files).flatMap(([name, json]) => leaves(json).filter(([, v]) => isTodo(v)).map(([p]) => `${name}.json ${p}`))
    if (open.length) throw new Error(`brand "${brand.id}" still has TODO values (set AWD_BRAND_DRAFT=1 for a development build): ${open.join(', ')}`)
  }
  const isDefault = brand.id === DEFAULT_BRAND_ID
  const out = draft ? draftValue(files) : files
  return { dir, id: brand.id, isDefault, draft, ...out }
}

/** Absolute path of a file named in brand.json, for example assetPath(b, 'logo.mark') or assetPath(b, 'art.og'). null when absent. */
function assetPath(loaded, key) {
  const rel = getPath(loaded.brand.assets, key)
  return typeof rel === 'string' && rel !== 'TODO' && !rel.startsWith('#') ? inside(loaded.dir, rel) : null
}

/** Absolute path of the lockup for a language: its own when the brand has one, for dark backgrounds the dark one when there is one. */
function lockupPath(loaded, locale, { onDark = false } = {}) {
  const { locales = {}, ...main } = loaded.brand.assets.logo
  const own = locales[canonicalLocale(locale)]
  const at = own ? `logo.locales.${canonicalLocale(locale)}.` : 'logo.'
  return assetPath(loaded, `${at}${onDark && (own || main).lockupOnDark ? 'lockupOnDark' : 'lockup'}`)
}

/** Public keys as PEM text: 'update', 'updateNext' and 'trial' give one or null, 'registry' and 'pack' give a list. */
function publicKeys(loaded, kind) {
  const { update, trust } = loaded.brand
  const pem = (rel) => (rel && rel !== 'TODO' ? fs.readFileSync(inside(loaded.dir, rel), 'utf8').trim() : null)
  const list = (rels) => (rels || []).map(pem).filter(Boolean)
  if (kind === 'update') return pem(update.publicKey)
  if (kind === 'updateNext') return pem(update.nextPublicKey)
  if (kind === 'trial') return pem(trust.trialCodeKey)
  if (kind === 'registry') return list(trust.registryKeys)
  if (kind === 'pack') return list(trust.packKeys || trust.registryKeys)
  throw new Error(`unknown key kind "${kind}"`)
}

/**
 * Token values for one language and one site: { brand, 'brand.short', 'brand:acc', company, ... }.
 * A value is '' when the brand has no such thing (one site only, no source address); the caller leaves that sentence out.
 */
function tokenValues(loaded, locale, site) {
  const b = loaded.brand
  const code = canonicalLocale(locale)
  if (!code) throw new Error(`unknown locale "${locale}"`)
  const name = b.name.locales[code] || {}
  const siteId = site || b.sites.default
  const s = b.sites[siteId] || {}
  const inLanguage = (v) => (code === 'zh-TW' && v['zh-Hant']) || (code.startsWith('zh') ? v.zh : v.en)
  const own = s.company || b.company
  const company = (v) => inLanguage(v) || v.en   // a company abroad may have no Chinese name
  const origin = (s.web && s.web.origin) || ''
  const { cn, intl } = Object.fromEntries(SITE_IDS.map((id) => [id, b.sites[id] && b.sites[id].enabled ? b.sites[id] : null]))
  const host = (url) => (url || '').replace(/^https:\/\/(www\.)?/, '')
  return {
    brand: name.full || b.name.full,
    'brand.short': name.short || b.name.short,
    'brand.tagline': inLanguage((loaded.copy.copy && loaded.copy.copy.tagline) || {}) || '',
    'brand.edition': inLanguage((loaded.copy.copy && loaded.copy.copy.edition) || {}) || '',
    ...Object.fromEntries(Object.entries(name.forms || {}).map(([form, text]) => [`brand:${form}`, text])),
    company: company(own.legalName),
    'company.short': company(own.shortName || own.legalName),
    'support.email': s.contactEmail || b.contact.supportEmail,
    'web.origin': origin,
    'web.host': origin.replace(/^https:\/\//, ''),
    'web.cn': host(cn && cn.web.origin),
    'web.intl': host(intl && intl.web.origin),
    'web.us': host(intl && intl.web.altHosts && intl.web.altHosts[0] && intl.web.altHosts[0].origin),
    'web.backends': [cn, intl].filter(Boolean).map((x) => host(x.hosts.cloudBackend)).filter(Boolean).join(' / '),
    'support.main': b.contact.supportEmail,
    'data.dir': b.ids.dataDirName,
    'desktop.port': String(b.ids.ports[0]),
    'source.url': (b.source && b.source.url) || '',
  }
}

/** The sites this brand offers, default site first. */
function enabledSites(loaded) {
  const { sites } = loaded.brand
  return SITE_IDS.filter((id) => sites[id] && sites[id].enabled).sort((a, b) => (b === sites.default) - (a === sites.default))
}

/**
 * One plain JSON object with everything a running program needs, so that it never touches the folder:
 * brand.json as it is, plus isDefault, draft, copy, theme, pricing (or null), upstreamNotice, keys (PEM text) and
 * tokens[<site>][<locale>] = tokenValues for every enabled site and offered language.
 */
function resolveBrand(loaded) {
  const locales = loaded.brand.features.locales
  const { $schema, ...brand } = loaded.brand
  return {
    ...brand,
    isDefault: loaded.isDefault,
    draft: loaded.draft,
    copy: loaded.copy.copy,
    theme: loaded.theme,
    pricing: loaded.pricing || null,
    upstreamNotice: UPSTREAM_NOTICE,
    keys: Object.fromEntries(['update', 'updateNext', 'registry', 'pack', 'trial'].map((k) => [k, publicKeys(loaded, k)])),
    tokens: Object.fromEntries(enabledSites(loaded).map((site) => [site, Object.fromEntries(locales.map((l) => [l, tokenValues(loaded, l, site)]))])),
  }
}

/** SHA-256 of every file below a folder: { relative path: hex }. */
function hashTree(dir) {
  const out = {}
  const walk = (d) => {
    for (const e of fs.readdirSync(d, { withFileTypes: true }).sort((a, b) => (a.name < b.name ? -1 : 1))) {
      const abs = path.join(d, e.name)
      if (e.isDirectory()) walk(abs)
      else if (e.name !== '.DS_Store') out[path.relative(dir, abs).split(path.sep).join('/')] = crypto.createHash('sha256').update(fs.readFileSync(abs)).digest('hex')
    }
  }
  if (fs.existsSync(dir)) walk(dir)
  return out
}

module.exports = {
  KIT_DIR, DEFAULT_BRAND_ID, DEFAULT_BRAND_DIR, SCHEMA_VERSION, SITE_IDS, UPSTREAM_NOTICE, LOCALES,
  brandDir, loadBrand, resolveBrand, tokenValues, enabledSites, assetPath, lockupPath, missingUnlocks, publicKeys, canonicalLocale,
  TOKEN_RE, resolveTokens, resolveDeep, listTokens,
  isTodo, leaves, getPath, hashTree,
}
