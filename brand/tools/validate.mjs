#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Checks a brand folder. Usage: node brand/tools/validate.mjs [--draft | --release] [folder]
//   folder defaults to AWD_BRAND_DIR, then to the default brand. --release (default) fails on TODO values, --draft lists them.

import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { DEFAULT_BRAND_DIR, DEFAULT_BRAND_ID, KIT_DIR, SITE_IDS, brandDir, canonicalLocale, getPath, hashTree, isTodo, leaves, missingUnlocks, tokenValues } from './lib/brand.mjs'
import { checkSchema } from './lib/schema.mjs'
import { checkSkills } from './lib/skills.mjs'

const SECRET_EXTENSIONS = /\.(p12|pfx|jks|keystore|p8|mobileprovision|env)$/i
const MAIN_LANGUAGE = { cn: 'zh-CN', intl: 'en-US' }
const IMAGE_SIZES = { 'appIcon.desktop': [1024, 1024], 'appIcon.mobile': [1024, 1024], 'appIcon.androidForeground': [432, 432], 'appIcon.androidMonochrome': [432, 432] }
const STORES = {
  appstore: { has: (ids) => ids.ios, needs: ['name', 'subtitle', 'description', 'keywords'] },
  googleplay: { has: (ids) => ids.android?.applicationIdIntl, needs: ['title', 'short_description', 'full_description'] },
  harmony: { has: (ids) => ids.harmony, needs: ['name', 'short_description', 'full_description'] },
}
/** Parts of the default brand that another PR brings. That PR deletes its line; from then on a gap is an error. */
const PENDING = {}
/** Older than the rule that a mark is square (778x688). New brands follow the rule. */
const DEFAULT_MARK = 'logo/mark.png'
const COLOUR = /^(#[0-9A-Fa-f]{6}|rgba?\([^)]+\))$/
const readJson = (file) => JSON.parse(fs.readFileSync(file, 'utf8'))

/** Domains of a brand: the last two labels, or three below suffixes such as com.cn. Takes a URL, a host or host/path. */
export function registrableDomain(url) {
  let host
  try { host = new URL(/^[\w.-]+(\/|$)/.test(url) ? `https://${url}` : url).hostname } catch { return null }
  const parts = host.toLowerCase().replace(/\.+$/, '').split('.')
  const two = /^(com|net|org|gov|edu|co|ac)$/.test(parts.at(-2)) && parts.at(-1).length === 2
  return parts.slice(two ? -3 : -2).join('.')
}

export function pngSize(file) {
  const b = fs.readFileSync(file)
  return b.length > 24 && b.toString('latin1', 1, 4) === 'PNG' ? [b.readUInt32BE(16), b.readUInt32BE(20)] : null
}

/** Width and height of a PNG, or of the viewBox of an SVG. */
export function pictureSize(file) {
  if (!file.endsWith('.svg')) return pngSize(file)
  const box = /viewBox\s*=\s*["']\s*[-\d.]+[\s,]+[-\d.]+[\s,]+([\d.]+)[\s,]+([\d.]+)/.exec(fs.readFileSync(file, 'utf8'))
  if (box) return [Number(box[1]), Number(box[2])]
  const [tag = ''] = /<svg\b[^>]*>/.exec(fs.readFileSync(file, 'utf8')) || []
  const side = (name) => Number(new RegExp(`\\s${name}\\s*=\\s*["']\\s*([\\d.]+)(?:px)?\\s*["']`).exec(tag)?.[1])
  return side('width') && side('height') ? [side('width'), side('height')] : null
}

/** A folder named in brand.json, as it begins the path of its files: 'legal/cn' for './legal/cn/'. */
const folder = (rel) => path.posix.normalize(rel).replace(/\/$/, '')

const hashFile = (file) => crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex')
const keyBody = (file) => crypto.createPublicKey(fs.readFileSync(file, 'utf8')).export({ type: 'spki', format: 'der' }).toString('base64')
const brandDomains = (brand) => new Set(leaves(brand.sites).filter(([p, v]) => typeof v === 'string' && (v.startsWith('https://') || /\.(firmPortals|fileDownloads)\./.test(p))).map(([, v]) => registrableDomain(v)))

/** Declared contrast ratios against the real ones: 4.5 for text, 3.0 for controls. Same rules as scripts/check-palette.mjs. */
export function contrastErrors({ roles, contrast = {} }, where) {
  const light = (hex) => {
    const [r, g, b] = [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16) / 255).map((v) => (v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4))
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
  }
  const errors = []
  for (const [key, declared] of Object.entries(contrast)) {
    if (key.startsWith('_')) continue
    const [, theme, fg, bg] = /^(\w+)\/(.+)-on-(.+?)$/.exec(key) || []
    const colour = (n) => (n === 'white' ? '#FFFFFF' : n === 'black' ? '#000000' : roles[theme]?.[n?.replace(/([a-z0-9])([A-Z])/g, '$1-$2').toLowerCase()])
    const [a, b] = [colour(fg), colour(bg)]
    if (isTodo(a) || isTodo(b)) continue
    if (![a, b].every((c) => /^#[0-9A-Fa-f]{6}$/.test(c || ''))) { errors.push(`${where} ${key}: names no pair of solid colours`); continue }
    const [hi, lo] = [light(a), light(b)].sort((x, y) => y - x)
    const real = (hi + 0.05) / (lo + 0.05)
    const gate = /(^|\/)text-on-|(^|\/)text-[23]-on-|accent/i.test(key) ? 4.5 : 3
    if (Math.abs(real - declared) > 0.05) errors.push(`${where} ${key}: declared ${declared}, is ${real.toFixed(2)}`)
    else if (real < gate) errors.push(`${where} ${key}: ${real.toFixed(2)} is below ${gate}`)
  }
  return errors
}

/**
 * Marketplace keys of the default brand against the ones the backend trusts, while application.yml still holds them.
 * A key that is missing would refuse good plugins; one that stays would keep a withdrawn key trusted.
 */
export function registryKeyErrors(dir, registryKeys, ymlText) {
  const block = /^( *)registry-public-key:[^\n]*\n((?:\1 +[^\n]*\n|[ \t]*\n)*)/m.exec(ymlText)?.[2] || ''
  const trusted = Array.from(block.matchAll(/-----BEGIN PUBLIC KEY-----([\s\S]*?)-----END PUBLIC KEY-----/g), (m) => m[1].replace(/\s/g, ''))
  if (!trusted.length) return []
  const own = new Map(registryKeys.map((rel) => [fs.readFileSync(path.join(dir, rel), 'utf8').replace(/-----[^-]+-----|\s/g, ''), rel]))
  return [
    ...trusted.filter((k) => !own.has(k)).map((k) => `brand.json trust.registryKeys: lacks the key ${k} that backend/src/main/resources/application.yml trusts; add it under keys/`),
    ...[...own].filter(([k]) => !trusted.includes(k)).map(([, rel]) => `brand.json trust.registryKeys: ${rel} is not trusted by backend/src/main/resources/application.yml; remove it here or add it there`),
  ]
}

/** What the schema cannot say about pricing.json. */
export function priceErrors(pricing, sites) {
  const errors = emptyBlocks(pricing)
  for (const id of SITE_IDS.filter((s) => pricing?.[s])) {
    const { pro, topUp } = pricing[id]
    const at = `pricing.json ${id}`
    if (!sites.includes(id)) errors.push(`${at}: the site is not enabled in brand.json`)
    if (pro && pro.intro >= pro.monthly) errors.push(`${at}.pro.intro: must be below monthly`)
    if (pro && pro.credits.weekly > pro.credits.monthly) errors.push(`${at}.pro.credits.weekly: must not be above credits.monthly`)
    if (topUp?.amounts.some((n, i, all) => i && n <= all[i - 1])) errors.push(`${at}.topUp.amounts: must be in rising order`)
    const plan = pro?.products?.appstore
    if (plan && topUp?.products?.appstore?.[plan]) errors.push(`${at}: ${plan} is the plan and a top-up; each product needs an id of its own`)
  }
  return errors
}

/** Empty blocks: "nothing is sold" is said by leaving a block out, so an empty one is an accident. */
function emptyBlocks(pricing) {
  if (pricing && !SITE_IDS.some((id) => pricing[id])) return ['pricing.json: names no site; leave the file out when nothing is sold']
  const errors = []
  const visit = (value, at) => {
    if (value === null || typeof value !== 'object' || Array.isArray(value)) return
    if (!Object.keys(value).length) errors.push(`pricing.json ${at}: is empty; leave it out when nothing is sold there`)
    for (const [k, v] of Object.entries(value)) visit(v, at ? `${at}.${k}` : k)
  }
  visit(pricing, '')
  return errors
}

/** The default brand's prices against the recorded ones: a typing error there would be charged to our customers. */
function changedPrices(pricing) {
  const flat = (o) => new Map(leaves(o || {}).filter(([p]) => p !== '$schema'))
  const [now, recorded] = [flat(pricing), flat(readJson(path.join(KIT_DIR, 'fixtures/golden/pricing.json')))]
  const hint = 'if the change is wanted, change brand/fixtures/golden/pricing.json too'
  return [
    ...[...recorded].filter(([p, v]) => now.get(p) !== v).map(([p, v]) => `pricing.json ${p}: is ${now.has(p) ? JSON.stringify(now.get(p)) : 'missing'}, recorded is ${JSON.stringify(v)}; ${hint}`),
    ...[...now].filter(([p]) => !recorded.has(p)).map(([p, v]) => `pricing.json ${p}: is ${JSON.stringify(v)}, not recorded; ${hint}`),
  ]
}

const SHOP_NAMES = { appstore: 'App Store', wxvp: 'WeChat mini program', googleplay: 'Google Play' }

/** Every price in words, one a line, so that a forgotten pair of zeros is seen. */
export function priceLines(pricing) {
  const lines = SITE_IDS.filter((id) => pricing?.[id]).flatMap((id) => {
    const { pro, topUp, unlocks = {}, marketplace } = pricing[id]
    const money = (n) => `${id === 'cn' ? '¥' : '$'}${(n / 100).toFixed(2)}`
    const credits = (n) => String(n / 100)
    const own = id === 'cn' ? 'website, desktop app and Android' : 'website and desktop app'
    return [
      ...(pro ? [`${pro.name.en}, 30 days: ${money(pro.monthly)}${pro.intro ? `, each of the first three months ${money(pro.intro)}` : ''}; ${credits(pro.credits.monthly)} credits included, at most ${credits(pro.credits.weekly)} in a week`] : []),
      ...Object.entries(pro?.products || {}).map(([shop, product]) => `${pro.name.en}, ${SHOP_NAMES[shop]} ${product}: ${money(pro.monthly)}`),
      ...(topUp?.amounts || []).map((n) => `top-up, ${own}: ${money(n)} for ${credits(n)} credits`),
      ...Object.entries(topUp?.products || {}).flatMap(([shop, products]) => Object.entries(products).map(([product, n]) => `top-up, ${SHOP_NAMES[shop]} ${product}: ${money(n)} for ${credits(n)} credits`)),
      ...Object.entries(unlocks).map(([name, n]) => `unlock ${name}: ${money(n)}`),
      ...(marketplace ? [`marketplace: ${marketplace.authorPercent}% for the author, ${marketplace.paidSubmissions ? 'authors may hand in paid items' : 'no paid items from authors'}`] : []),
    ].map((line) => `${id.padEnd(4)}  ${line}`)
  })
  return lines.length ? lines : ['nothing; a pricing.json would hold prices']
}

/** Returns { errors: [text], todos: [text], notes: [text], prices: [text] }. */
export function validateBrand(dir, { draft = false, defaultDir = DEFAULT_BRAND_DIR } = {}) {
  const errors = []
  const todos = []
  const notes = []
  let texts = 0
  const json = {}
  for (const name of ['brand', 'palette', 'theme', 'copy']) {
    try { json[name] = readJson(path.join(dir, `${name}.json`)) } catch (e) { errors.push(`${name}.json: ${e.message}`) }
  }
  // The one optional file: without it the brand sells nothing.
  if (fs.existsSync(path.join(dir, 'pricing.json'))) try { json.pricing = readJson(path.join(dir, 'pricing.json')) } catch (e) { errors.push(`pricing.json: ${e.message}`) }
  const files = fs.existsSync(dir) ? Object.keys(hashTree(dir)) : []

  // Secrets first: they matter even when the JSON is broken.
  for (const rel of files) {
    const buf = fs.readFileSync(path.join(dir, rel))
    if (SECRET_EXTENSIONS.test(rel) || /(^|\/)\.env/.test(rel)) errors.push(`${rel}: this file type can hold a secret and must not be in a brand folder`)
    if (buf.includes('PRIVATE KEY') || buf.includes(Buffer.from('PRIVATE KEY', 'utf16le'))) errors.push(`${rel}: contains the words PRIVATE KEY`)
    if (rel.startsWith('keys/') && !rel.endsWith('.md')) {
      const text = buf.toString('utf8')
      if (!rel.endsWith('.pub.pem') || (text.match(/-----BEGIN /g) || []).length !== 1 || !text.includes('-----BEGIN PUBLIC KEY-----')) {
        errors.push(`${rel}: must be a .pub.pem file with exactly one public key`)
      } else {
        try { if (crypto.createPublicKey(text).asymmetricKeyType !== 'ed25519') errors.push(`${rel}: must be an Ed25519 key`) } catch (e) { errors.push(`${rel}: not a readable public key (${e.message})`) }
      }
    }
  }
  if (errors.length && ['brand', 'palette', 'theme', 'copy'].some((name) => !json[name])) return { errors, todos, notes }

  const { brand, theme, palette } = json
  if (brand.schemaVersion > 1) return { errors: [...errors, `schemaVersion ${brand.schemaVersion} is newer than this kit (1); update the brand kit`], todos, notes }
  const schema = readJson(path.join(KIT_DIR, 'schema', 'brand-schema.json'))
  for (const [name, value] of Object.entries(json)) {
    const at = (p) => `${name}.json ${p}`
    const sub = name === 'brand' ? schema : schema.$defs[name]
    for (const e of checkSchema(schema, sub, value, { skip: isTodo })) errors.push(`${at(e.path)}: ${e.message}`)
    for (const [p, v] of leaves(value)) if (isTodo(v)) todos.push(`${at(p)}: ${v}`)
  }
  // The checks below read these fields; they need the right shape first.
  if (errors.some((e) => /: (is missing|must be )/.test(e))) return finish()

  const exists = (rel, what) => {
    if (!rel || isTodo(rel)) return false
    const abs = path.resolve(dir, rel)
    if (!abs.startsWith(path.resolve(dir) + path.sep)) { errors.push(`${what}: "${rel}" points outside the brand folder`); return false }
    if (!fs.existsSync(abs)) { errors.push(`${what}: ${rel} does not exist`); return false }
    return true
  }
  const onesite = path.join(KIT_DIR, 'fixtures', 'onesite')
  const model = path.join(onesite, 'logo')   // new-brand.mjs starts a folder with these pictures
  // brand-desktop.yml checks out brand_repo into desktop/bundled/brand-repo, so a copy of fixtures/onesite is outside KIT_DIR/fixtures.
  const isFixture = path.resolve(dir).startsWith(path.join(KIT_DIR, 'fixtures') + path.sep)
    || (brand.id === 'onesite' && JSON.stringify(brand) === JSON.stringify(readJson(path.join(onesite, 'brand.json'))))
  const placeholders = new Set(isFixture ? [] : fs.readdirSync(model).map((f) => hashFile(path.join(model, f))))
  for (const [p, rel] of leaves(brand.assets)) {
    if (p === 'appIcon.androidBackground' && String(rel).startsWith('#')) continue
    if (!exists(rel, `brand.json assets.${p}`)) continue
    if (p === 'logo.mark' && !(brand.id === DEFAULT_BRAND_ID && rel === DEFAULT_MARK)) {
      const [w, h] = pictureSize(path.join(dir, rel)) || []
      if (!w || !h) errors.push(`brand.json assets.${p}: the size of ${rel} cannot be read; it must be a PNG, or an SVG with a viewBox or a width and height`)
      else if (w !== h || (rel.endsWith('.png') && w < 1024)) errors.push(`brand.json assets.${p}: ${rel} must be square${rel.endsWith('.png') ? ' and at least 1024 px' : ''}, is ${w}x${h}`)
    }
    const want = IMAGE_SIZES[p]
    const got = want && pngSize(path.join(dir, rel))
    if (placeholders.has(hashFile(path.join(dir, rel)))) todos.push(`${rel}: is still the placeholder picture; replace it with your own`)
    if (want && String(got) !== String(want)) errors.push(`brand.json assets.${p}: ${rel} must be a ${want.join('x')} PNG${got ? `, is ${got.join('x')}` : ''}`)
  }
  const { lockupOnDark, locales: lockups = {} } = brand.assets.logo
  for (const [l, own] of Object.entries(lockups)) {
    if (canonicalLocale(l) !== l) errors.push(`brand.json assets.logo.locales: "${l}" is not one of the languages in brand/locales.json`)
    if (lockupOnDark && !own.lockupOnDark) errors.push(`brand.json assets.logo.locales.${l}.lockupOnDark: is missing; the brand has a lockupOnDark, so ${l} needs one too`)
  }
  for (const f of theme.fonts.files || []) exists(f.src, 'theme.json fonts.files')
  const keyRefs = [['update.publicKey', brand.update.publicKey], ['update.nextPublicKey', brand.update.nextPublicKey], ...['registryKeys', 'packKeys'].flatMap((k) => (brand.trust[k] || []).map((v) => [`trust.${k}`, v])), ['trust.trialCodeKey', brand.trust.trialCodeKey]].filter(([, v]) => v)
  for (const [what, rel] of keyRefs) exists(rel, `brand.json ${what}`)

  // Languages, grammar forms and token use.
  const { locales, darkMode = true } = brand.features
  for (const l of [...locales, ...Object.keys(brand.name.locales)]) if (canonicalLocale(l) !== l) errors.push(`brand.json: "${l}" is not one of the languages in brand/locales.json`)
  if (!locales.includes('en-US') && !locales.includes('zh-CN')) errors.push('brand.json features.locales: must contain en-US or zh-CN')
  const formsFile = readJson(path.join(KIT_DIR, 'forms.json'))
  for (const l of locales) {
    const need = new Set([...(formsFile.forms[l] || []), ...Object.values(formsFile.usedElsewhere || {}).flatMap((f) => f[l] || [])])
    for (const form of need) if (!getPath(brand.name.locales, l)?.forms?.[form]) errors.push(`brand.json name.locales.${l}.forms.${form}: is missing; the texts in ${l} use it`)
  }
  if (darkMode && !palette.roles.dark) errors.push('palette.json roles.dark: is missing, and features.darkMode is on')

  // An optional group is complete or absent: the apps use every name in it, so a gap would break their build.
  if (darkMode) for (const [name, s] of Object.entries(theme.shadows || {})) if (!name.startsWith('_') && !s.dark) errors.push(`theme.json shadows.${name}.dark: is missing, and features.darkMode is on`)
  if (darkMode && theme.glass) {
    const groups = { edge: theme.glass.edge, shadow: theme.glass.shadow, dim: theme.glass.dim, 'tint.mac': theme.glass.tint?.mac, 'tint.windows': theme.glass.tint?.windows, 'tint.float': theme.glass.tint?.float }
    for (const [name, g] of Object.entries(groups)) if (g && !g.dark) errors.push(`theme.json glass.${name}.dark: is missing, and features.darkMode is on`)
  }
  // Role names and their number are in the schema; here only that a colour is a colour.
  for (const [where, roles] of [['roles', palette.roles], ['web.roles', palette.web?.roles || {}]]) {
    for (const [mode, set] of Object.entries(roles)) for (const [name, v] of Object.entries(set)) if (!/^(_|shadow-)/.test(name) && !isTodo(v) && !COLOUR.test(v)) errors.push(`palette.json ${where}.${mode}.${name}: "${v}" is not a colour`)
  }
  const { tagline } = json.copy.copy
  for (const l of ['zh', 'zh-Hant', 'en']) if (tagline[l] && !tagline.accent[l]) errors.push(`copy.json copy.tagline.accent.${l}: is missing`)
    else if (tagline[l] && !isTodo(tagline[l]) && !isTodo(tagline.accent[l]) && !tagline[l].endsWith(tagline.accent[l])) errors.push(`copy.json copy.tagline.accent.${l}: must be the end of the tagline`)
  errors.push(...contrastErrors(palette, 'palette.json contrast'))
  if (palette.web) errors.push(...contrastErrors(palette.web, 'palette.json web.contrast'))

  // Folders that brand.json names.
  for (const [what, rel] of [['messaging.mail.templatesDir', brand.messaging.mail.templatesDir], ['store.dir', brand.store?.dir], ...['cn', 'intl'].filter((id) => brand.sites[id]).map((id) => [`sites.${id}.legal.textsDir`, brand.sites[id].legal.textsDir])]) if (rel && !isTodo(rel) && (path.isAbsolute(rel) || folder(rel).startsWith('..'))) errors.push(`brand.json ${what}: "${rel}" points outside the brand folder`)

  // Sites.
  const sites = ['cn', 'intl'].filter((id) => brand.sites[id]?.enabled)
  if (!sites.includes(brand.sites.default)) errors.push(`brand.json sites.default: site "${brand.sites.default}" is not enabled`)
  for (const id of sites) {
    for (const doc of ['terms.md', 'privacy.md']) {
      const rel = `${folder(brand.sites[id].legal.textsDir)}/${MAIN_LANGUAGE[id]}/${doc}`
      if (fs.existsSync(path.join(dir, rel))) continue
      if (brand.id === DEFAULT_BRAND_ID && PENDING.legal) notes.push(`${rel}: not in the default brand yet; it comes with ${PENDING.legal}`)
      else (draft ? todos : errors).push(`${rel}: is missing; a brand must bring its own legal texts`)
    }
  }
  // Store texts, for every shop that the ids name an app for. Without them an app build would drop its listing in silence.
  const storeDir = folder(brand.store?.dir || 'store')
  for (const [channel, { has, needs }] of Object.entries(STORES)) {
    if (!has(brand.ids)) continue
    const languages = new Set(files.filter((f) => f.startsWith(`${storeDir}/${channel}/`)).map((f) => f.slice(storeDir.length + channel.length + 2)).filter((f) => f.includes('/')).map((f) => f.split('/')[0]))
    const problems = languages.size ? [...languages].flatMap((l) => needs.map((n) => `${storeDir}/${channel}/${l}/${n}.txt`)).filter((rel) => !files.includes(rel)).map((rel) => `${rel}: is missing`) : [`${storeDir}/${channel}/: has no store texts, but brand.json names an app for this shop`]
    if (brand.id !== DEFAULT_BRAND_ID) (languages.size ? (draft ? todos : errors) : notes).push(...problems)
    else if (PENDING[channel]) notes.push(...problems.map((p) => `${p}; they come with ${PENDING[channel]}`))
    else errors.push(...problems)
  }
  const skills = checkSkills(dir)
  errors.push(...skills.errors)
  todos.push(...skills.todos)
  errors.push(...textErrors(), ...priceErrors(json.pricing, sites), ...missingUnlocks(brand, json.pricing), ...(brand.id === DEFAULT_BRAND_ID ? changedPrices(json.pricing) : []))

  // Versions of a brand are X.Y.Z-<id>.<n> and newer than X.Y.Z; X.Y.Z-rc.1 is older (desktop/main/services/overlay.js).
  if (/^(alpha|beta|rc|pre|preview|dev|nightly|canary)\d*$/.test(brand.id)) errors.push(`brand.json id: "${brand.id}" is a word for test versions, and version numbers contain the id; choose another id`)

  if (brand.ids.urlScheme) errors.push('brand.json ids.urlScheme: reserved; the app does not register a scheme yet, write null')

  // Two brands on one computer: nothing of the default brand may come back.
  if (brand.id === DEFAULT_BRAND_ID) {
    if (fs.realpathSync(dir) !== fs.realpathSync(defaultDir)) errors.push(`brand.json id: "${DEFAULT_BRAND_ID}" is the default brand; choose another id`)
    const yml = path.join(KIT_DIR, '..', 'backend/src/main/resources/application.yml')
    if (!errors.length && fs.existsSync(yml)) errors.push(...registryKeyErrors(dir, brand.trust.registryKeys, fs.readFileSync(yml, 'utf8')))
  } else {
    const def = readJson(path.join(defaultDir, 'brand.json'))
    const mails = (b) => [...leaves(b.contact).map(([p, v]) => [`contact.${p}`, v]), ...['cn', 'intl'].flatMap((s) => leaves(b.sites[s] || {}).filter(([p]) => p.endsWith('contactEmail')).map(([p, v]) => [`sites.${s}.${p}`, v]))].map(([p, v]) => [p, String(v).split('@')[1] ? `https://${String(v).split('@')[1]}` : '', v])
    const pick = (b) => [...['cn', 'intl'].flatMap((s) => leaves(b.sites[s]?.web || {}).filter(([p]) => !p.endsWith('contactEmail')).map(([p, v]) => [`sites.${s}.web.${p}`, v])), ...leaves(b.ids).map(([p, v]) => [`ids.${p}`, v]), ...leaves(b.update).map(([p, v]) => [`update.${p}`, v]), ...['cn', 'intl'].flatMap((s) => leaves(b.sites[s]?.hosts || {}).map(([p, v]) => [`sites.${s}.hosts.${p}`, v]))]
    const comparable = ([p, v]) => !['update.publicKey', 'update.nextPublicKey'].includes(p) && v !== '' && !isTodo(v) && (typeof v === 'string' || typeof v === 'number')
    const taken = new Map(pick(def).filter(comparable).map(([p, v]) => [String(v).toLowerCase(), p]))
    const domains = brandDomains(def)
    for (const [p, v] of pick(brand).filter(comparable)) {
      const hit = taken.get(String(v).toLowerCase())
      if (hit) errors.push(`brand.json ${p}: "${v}" belongs to the default brand (${hit})`)
      else if (domains.has(registrableDomain(v))) errors.push(`brand.json ${p}: "${v}" is an address of the default brand`)
    }
    for (const [p, address, mail] of mails(brand)) if (domains.has(registrableDomain(address))) errors.push(`brand.json ${p}: "${mail}" is an address of the default brand`)
    const defaultKeys = new Map(Object.keys(hashTree(path.join(defaultDir, 'keys'))).map((f) => [keyBody(path.join(defaultDir, 'keys', f)), f]))
    for (const rel of files.filter((f) => /^keys\/.*\.pub\.pem$/.test(f))) {
      try { if (defaultKeys.has(keyBody(path.join(dir, rel)))) errors.push(`${rel}: is the default brand's key ${defaultKeys.get(keyBody(path.join(dir, rel)))}`) } catch { /* reported above */ }
    }
  }
  return finish()

  /** Texts of the folder, each with the tokens of its own site and language, and values that replace a token. */
  function textErrors() {
    const out = []
    const loaded = { dir, id: brand.id, isDefault: brand.id === DEFAULT_BRAND_ID, draft, brand, palette, theme, copy: json.copy }
    const tables = (rel) => {
      const parts = rel.replace(/\.\w+$/, '').split(/[/.]/)
      const locale = parts.map((p) => canonicalLocale(p)).filter(Boolean).pop()
      const own = sites.filter((id) => rel.startsWith(`${folder(brand.sites[id].legal.textsDir)}/`))
      const locales = locale ? [locale] : brand.features.locales.filter((l) => canonicalLocale(l))
      return (own.length ? own : sites).flatMap((s) => locales.map((l) => tokenValues(loaded, l, s)))
    }
    const check = (where, text, rows) => {
      for (const token of new Set(Array.from(text.matchAll(/\[\[([^\]]*)\]\]/g), (m) => m[1]))) {
        const values = rows.map((r) => r[token])
        if (values.some((v) => typeof v !== 'string')) out.push(token.startsWith('brand:') ? `${where}: [[${token}]] has no value; add forms.${token.slice(6)} for this language under name.locales in brand.json` : `${where}: unknown token [[${token}]]`)
        else if (values.includes('')) out.push(`${where}: [[${token}]] is empty for this brand; leave the sentence out`)
      }
    }
    for (const rel of files.filter((f) => /\.(md|html?|txt)$/i.test(f) && !/^(keys|fonts|logo|art|skills)\//.test(f) && !/(^|\/)README\.md$/.test(f))) {
      const text = fs.readFileSync(path.join(dir, rel), 'utf8')
      texts += 1
      if (!text.trim()) out.push(`${rel}: is empty`)
      else if (isTodo(text.trimStart())) todos.push(`${rel}: ${text.trim().split('\n')[0].slice(0, 100)}`)
      else check(rel, text, tables(rel))
      if (rel.startsWith(`${folder(brand.messaging.mail.templatesDir || 'templates/email')}/`) && /\.html?$/i.test(rel) && text.trim() && !/<title>[^<]*\S[^<]*<\/title>/i.test(text)) out.push(`${rel}: has no <title>; it is the subject of the email`)
    }
    const { sms } = brand.messaging
    if (sms?.intlTemplate) check('brand.json messaging.sms.intlTemplate', sms.intlTemplate, sites.map((s) => tokenValues(loaded, 'en-US', s)))
    for (const [name, value] of [['brand', brand], ['copy', { copy: json.copy.copy }]]) {
      for (const [p, v] of leaves(value)) if (typeof v === 'string' && p !== 'messaging.sms.intlTemplate' && !p.split('.').pop().startsWith('_') && /\[\[[^\]]*\]\]/.test(v)) out.push(`${name}.json ${p}: holds the token ${/\[\[[^\]]*\]\]/.exec(v)[0]}; tokens are replaced once, so a value must be plain text`)
    }
    return out
  }

  function finish() {
    if (!draft) for (const t of todos) errors.push(`open item: ${t}`)
    return { errors, todos, notes, prices: errors.length ? [] : priceLines(json.pricing), files: files.length, texts }
  }
}

function main() {
  const args = process.argv.slice(2)
  const unknown = args.filter((a) => a.startsWith('-') && !['--draft', '--release'].includes(a))
  const dirs = args.filter((a) => !a.startsWith('-'))
  if (unknown.length || dirs.length > 1 || (args.includes('--draft') && args.includes('--release'))) {
    console.error('usage: node brand/tools/validate.mjs [--draft | --release] [folder]')
    process.exit(2)
  }
  const dir = path.resolve(dirs[0] || brandDir())
  const draft = args.includes('--draft')
  const { errors, todos, notes, prices = [], files = 0, texts = 0 } = validateBrand(dir, { draft })
  for (const n of notes) console.log(`note  ${n}`)
  if (draft) for (const t of todos) console.log(`TODO  ${t}`)
  for (const p of prices) console.log(`sells ${p}`)
  for (const e of errors) console.error(`FAIL  ${e}`)
  console.log(`${dir}: ${errors.length ? `${errors.length} error(s)` : 'valid'} (${draft ? `draft, ${todos.length} open items` : 'release'}; ${files} files, ${texts} texts checked)`)
  if (errors.length) process.exit(1)
}

if (process.argv[1] && import.meta.url === pathToFileURL(fs.realpathSync(process.argv[1])).href) main()
