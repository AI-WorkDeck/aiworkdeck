// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Gives a Vite build (frontend, editor page, Office add-in) the brand of AWD_BRAND_DIR:
//
//   - `virtual:brand` (also `#brand`, which plain Node can resolve through package.json "imports"): resolveBrand(),
//     one named export per field, so a bundle keeps only the fields it reads, plus `mark`, the logo
//     mark as a data: URL, `colours`, the roles of palette.json, and `lockups`, the addresses of the logo with the name;
//   - the AWD-TOKENS blocks of App.vue, uni.scss, editor.html and the add-in's styles.css, plus @font-face rules;
//   - brand tokens ([[brand]], ...) in HTML pages, in uni-app's pages.json and manifest.json, and in every
//     src/locales/<locale>/<file>.js, so nothing is left to replace when the program runs;
//   - the languages of features.locales only;
//   - the sign-in panel texts (onboarding.unlock.brand) from copy.json;
//   - pictures: options.assets maps a public path to a key of brand.json `assets`.
//
// No tracked file is written. For the default brand the token blocks stay as committed.
//
//   import brand from '../brand/tools/vite-plugin-brand.mjs'
//   plugins: [brand({ assets: { 'static/logo.png': 'logo.lockup' } }), vue()]     // put it first

import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { renderText } from '../../scripts/generate-tokens.mjs'
import { readPng, resizePng, writePng } from './icons.mjs'
import { DEFAULT_BRAND_DIR, KIT_DIR, LOCALES, assetPath, listTokens, loadBrand, resolveBrand, resolveDeep, resolveTokens, tokenValues } from './lib/brand.mjs'

const MODULE_IDS = ['virtual:brand', '#brand']
/** Our hue written as numbers in frontend/src. The default brand keeps these to the digit; another brand gets its roles. */
const mix = (role) => (_, alpha) => `color-mix(in srgb, var(--awd-${role}) ${+(alpha * 100).toFixed(2)}%, transparent)`
const OUR_HUES = [
  [/rgba\(46, ?90, ?80, ?([\d.]+)\)/g, mix('accent')],
  [/rgba\(137, ?168, ?160, ?([\d.]+)\)/g, mix('mint')],
  [/rgba\(230, ?249, ?240, ?([\d.]+)\)/g, mix('accent-soft')],
  [/#2D7A52\b/gi, 'var(--awd-accent-hover)'],
]
const MODULE = '\0awd-brand'
const FIELDS = Object.keys(JSON.parse(fs.readFileSync(path.join(KIT_DIR, 'schema/brand-schema.json'), 'utf8')).properties).filter((k) => /^\w+$/.test(k))
const PICTURE = '\0awd-brand-picture:'
const LOCALE_FILE = /\/src\/locales\/([a-z]{2}-[A-Z]{2})\/(\w+)\.js$/
const REGISTRY_FILE = /\/locales\/registry\.js$/
const MIME = { '.png': 'image/png', '.svg': 'image/svg+xml', '.ttf': 'font/ttf', '.otf': 'font/otf', '.woff2': 'font/woff2' }

/** The texts of the sign-in panel (onboarding.unlock.brand.*) from copy.json; lang is 'zh', 'zh-Hant' or 'en'. */
export function signInCopy(copy, name, lang) {
  const text = (value) => value[lang] ?? (lang === 'zh-Hant' ? value.zh : undefined)
  return {
    brand: name,
    edition: text(copy.edition),
    tagline: text(copy.tagline),
    taglineAccent: text(copy.tagline.accent),
    lead: text(copy.lead),
    sources: Object.fromEntries(copy.sources.flatMap((s) => [[s.key, text(s)], ...(s.intl ? [[`${s.key}Intl`, text(s.intl)]] : [])])),
    sourcesCaption: text(copy.sourcesCaption),
    valueStatement: text(copy.valueStatement),
  }
}

/** The mark as a small square data: URL, for panels that cannot load a file of the app. */
export function markDataUrl(loaded, size = 128) {
  const file = assetPath(loaded, 'logo.mark')
  if (path.extname(file) === '.svg') return `data:image/svg+xml;base64,${fs.readFileSync(file, 'base64')}`
  const { width, height, data } = readPng(file)
  const side = Math.max(width, height)
  const square = Buffer.alloc(side * side * 4)
  const [dx, dy] = [(side - width) >> 1, (side - height) >> 1]
  for (let y = 0; y < height; y++) data.copy(square, ((y + dy) * side + dx) * 4, y * width * 4, (y + 1) * width * 4)
  const tmp = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-mark-')), 'mark.png')
  try {
    fs.writeFileSync(tmp, writePng({ width: side, height: side, data: square }))
    return `data:image/png;base64,${resizePng(tmp, Math.min(size, side)).toString('base64')}`
  } finally { fs.rmSync(path.dirname(tmp), { recursive: true }) }
}

/**
 * Every value a brand puts into a message goes through here. For vue-i18n @ | { } are syntax and would cut the text on
 * screen; written as {'@'} they are plain characters.
 */
const asMessage = (value) => (typeof value === 'string' ? value.replace(/[@|{}]/g, (c) => `{'${c}'}`)
  : value && typeof value === 'object' ? Object.fromEntries(Object.entries(value).map(([k, v]) => [k, asMessage(v)])) : value)

/** The messages of one locale file (plain data) as a build of this brand shows them. */
export async function brandMessages(file, loaded) {
  const [, locale, name] = LOCALE_FILE.exec(file.split(path.sep).join('/'))
  const values = tokenValues(loaded, locale)
  const source = await import(`${pathToFileURL(file).href}?t=${fs.statSync(file).mtimeMs}`)
  const missing = listTokens(JSON.stringify(source.default)).find((token) => !values[token])
  if (missing) {
    const [, form] = missing.split(':')
    throw new Error(`${locale}/${name}.js uses [[${missing}]], which brand "${loaded.id}" does not have or leaves empty${form ? `: add name.locales.${locale}.forms.${form} to ${path.join(loaded.dir, 'brand.json')}, or take ${locale} out of features.locales` : ''}`)
  }
  const messages = resolveDeep(source.default, asMessage(values))
  // The files hold the default brand's own texts in 20 languages; copy.json of another brand has Chinese and English.
  if (!loaded.isDefault) {
    const lang = { 'zh-CN': 'zh', 'zh-TW': 'zh-Hant' }[locale] || 'en'
    if (name === 'onboarding') {
      messages.unlock.brand = asMessage(signInCopy(loaded.copy.copy, values.brand, lang))
      // Our notices name the AI providers of our two sites; the operator of another brand has its own.
      messages.unlock.crossBorderNoticeBody = messages.unlock.crossBorderNoticeBodyNeutral
      messages.unlock.crossBorderNoticeBodyDomestic = messages.unlock.crossBorderNoticeBodyDomesticNeutral
    }
    // Invite codes of partner firms are a program of ours; what another brand hands out are gift codes.
    if (name === 'admin') Object.assign(messages, { walletRedeemTitle: messages.giftCodeTitle, walletRedeemPlaceholder: messages.giftCodeTitle, walletRedeemBtn: messages.giftCodeBtn })
    if (name === 'account') {
      const texts = asMessage(signInCopy(loaded.copy.copy, values.brand, lang))
      Object.assign(messages, { footerTagline: texts.valueStatement, productSubtitle: texts.tagline })
    }
  }
  return messages
}

/** locales/registry.js with the languages of the brand only, so that the language menus and the matching follow. */
function offeredOnly(code, locales) {
  const list = /(export const LOCALE_REGISTRY = Object\.freeze\(\[[\s\S]*?\n\])\)/
  if (!list.test(code)) throw new Error('locales/registry.js no longer has the LOCALE_REGISTRY list that vite-plugin-brand.mjs filters')
  const codes = JSON.stringify(locales).replace(/[<>\u2028\u2029]/g, (c) => `\\u${c.charCodeAt(0).toString(16).padStart(4, '0')}`)
  return code.replace(list, (_, head) => `${head}.filter((entry) => ${codes}.includes(entry.code)))`)
}

/** zh-CN and en-US are always there: the other languages fall back to them. */
const offers = (loaded, file) => {
  const [, locale] = LOCALE_FILE.exec(file.split(path.sep).join('/'))
  return ['zh-CN', 'en-US', ...loaded.brand.features.locales].includes(locale)
}

export default function brandPlugin({ assets = {}, env = process.env } = {}) {
  const loaded = loadBrand({ env })
  // Without a dark mode the dark colours of the palette are never used, not even in the first frame.
  if (loaded.brand.features.darkMode === false) loaded.palette = { ...loaded.palette, roles: { light: loaded.palette.roles.light } }
  const files = new Map() // path in the output -> file in the brand folder
  const pictures = new Map() // path the source asks for -> path in the output (the extension follows the brand's file)
  for (const [publicPath, key] of Object.entries(assets)) {
    const file = assetPath(loaded, key)
    if (!file) throw new Error(`brand "${loaded.id}" has no picture for ${publicPath}: set assets.${key} in ${path.join(loaded.dir, 'brand.json')}`)
    const out = publicPath.replace(/\.\w+$/, path.extname(file))
    files.set(out, file)
    pictures.set(`/${publicPath}`, out)
  }
  // The lockup of single languages and the ones for dark backgrounds go next to the picture for logo.lockup.
  const lockups = {}
  const lockupFile = Object.entries(assets).find(([, key]) => key === 'logo.lockup')?.[0]
  if (lockupFile) {
    const { locales = {}, ...main } = loaded.brand.assets.logo
    for (const [name, lockup] of Object.entries({ main, ...locales })) {
      for (const [theme, key] of [['light', 'lockup'], ['dark', 'lockupOnDark']]) {
        if (!lockup[key]) continue
        const file = path.join(loaded.dir, lockup[key])
        const extra = [...(name === 'main' ? [] : [name]), ...(theme === 'dark' ? ['dark'] : [])].map((part) => `.${part}`).join('')
        const out = lockupFile.replace(/\.\w+$/, extra + path.extname(file))
        files.set(out, file);
        (lockups[name] ||= {})[theme] = out
      }
    }
  }
  const fonts = (loaded.theme.fonts.files || []).map((font) => {
    const out = `static/brand-fonts/${path.basename(font.src)}`
    files.set(out, path.join(loaded.dir, font.src))
    return { ...font, out }
  })
  let base = '/'

  const fontFaces = () => fonts.map((f) => `@font-face { font-family: '${f.family}'; src: url('${base}${f.out}'); font-weight: ${f.weight}; font-style: ${f.style || 'normal'}; font-display: swap;${f.unicodeRange ? ` unicode-range: ${f.unicodeRange};` : ''} }`).join('\n')

  // Pages and window titles have no language of their own: the first language of the brand names them.
  const names = tokenValues(loaded, loaded.brand.features.locales[0])
  const named = (text, escape) => resolveTokens(text, Object.fromEntries(Object.entries(names).map(([token, value]) => [token, escape(value)])))
  const inHtml = (value) => value.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;')
  const inJson = (value) => JSON.stringify(value).slice(1, -1)

  // The page background that shows before the style sheet arrives is a literal in index.html and pages.json.
  function pageBackground(text) {
    if (loaded.isDefault) return text
    const was = loadBrand({ dir: DEFAULT_BRAND_DIR, env: {} }).palette.roles
    const { light, dark = light } = loaded.palette.roles
    return text.replaceAll(was.light.bg, light.bg).replaceAll(was.dark.bg, dark.bg)
  }

  function html(text) {
    if (loaded.isDefault) return text
    text = renderText(text, loaded)
    text = pageBackground(text)
    return fonts.length ? text.replace('</head>', () => `<style>${fontFaces()}</style>\n</head>`) : text
  }

  return [{
    name: 'awd-brand',
    enforce: 'pre',
    configResolved(config) { base = config.base },
    resolveId(id) {
      if (MODULE_IDS.includes(id)) return MODULE
      return pictures.has(id) ? PICTURE + id : undefined
    },
    async load(id) {
      if (LOCALE_FILE.test(id)) return `export default ${JSON.stringify(offers(loaded, id) ? await brandMessages(id, loaded) : {})}`
      if (id === MODULE) {
        // An optional field the brand leaves out is exported as undefined, so a named import never breaks the build.
        const values = { ...Object.fromEntries(FIELDS.map((k) => [k, undefined])), ...resolveBrand(loaded), mark: markDataUrl(loaded), colours: loaded.palette.roles,
          lockups: Object.fromEntries(Object.entries(lockups).map(([name, of]) => [name, Object.fromEntries(Object.entries(of).map(([theme, out]) => [theme, base + out]))])) }
        return Object.entries(values).map(([k, v]) => `export const ${k} = ${JSON.stringify(v)}`).join('\n')
      }
      return id.startsWith(PICTURE) ? `export default ${JSON.stringify(base + pictures.get(id.slice(PICTURE.length)))}` : undefined
    },
    transform(code, id) {
      if (/(pages|manifest)-json-js$/.test(id)) return { code: pageBackground(named(code, inJson)), map: null }
      if (REGISTRY_FILE.test(id) && loaded.brand.features.locales.length < LOCALES.length) return { code: offeredOnly(code, loaded.brand.features.locales), map: null }
      if (loaded.isDefault) return undefined
      let out = code.includes('AWD-TOKENS:BEGIN') ? renderText(code, loaded) : code
      if (/\/frontend\/(src|plugin-app)\//.test(id)) for (const [hue, value] of OUR_HUES) out = out.replace(hue, value)
      return out === code ? undefined : { code: out, map: null }
    },
    transformIndexHtml: { order: 'pre', handler: html },
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        const file = files.get(decodeURIComponent((req.url || '').split('?')[0]).replace(/^\//, ''))
        if (!file) return next()
        res.setHeader('Content-Type', MIME[path.extname(file)] || 'application/octet-stream')
        return res.end(fs.readFileSync(file))
      })
    },
    generateBundle() {
      for (const [fileName, file] of files) this.emitFile({ type: 'asset', fileName, source: fs.readFileSync(file) })
    },
  }, {
    // uni-app reads uni.scss itself and hands it to Sass as a string, and it writes the page title from manifest.json;
    // this part runs after both.
    name: 'awd-brand-post',
    enforce: 'post',
    transformIndexHtml: { order: 'post', handler: (text) => named(text, inHtml) },
    config(config) {
      const scss = config.css?.preprocessorOptions?.scss
      if (loaded.isDefault || typeof scss?.additionalData !== 'string') return undefined
      return { css: { preprocessorOptions: { scss: { additionalData: renderText(scss.additionalData, loaded) } } } }
    },
  }]
}
