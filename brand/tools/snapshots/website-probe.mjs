// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Loads the website's TypeScript modules for one site (NEXT_PUBLIC_AWD_SITE) and prints their values, all read at one given
// time. Started by website.mjs: website-probe.mjs <website> <time>
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const root = process.argv[2]
// Before any module of the website is loaded: "now" is the given time, however it is asked for. Other dates stay as they are.
const now = Date.parse(process.argv[3])
if (Number.isNaN(now)) throw new Error('website-probe.mjs needs the time at which it reads the website')
Date.now = () => now
globalThis.Date = new Proxy(Date, {
  construct: (target, args, as) => Reflect.construct(target, args.length ? args : [now], as),
  apply: (target) => new target(now).toString(),
})
const candidates = (p) => [p, `${p}.ts`, `${p}.tsx`, `${p}.json`, path.join(p, 'index.ts')]
registerHooks({
  resolve(specifier, context, next) {
    if (specifier === 'server-only') return { url: 'data:text/javascript,', shortCircuit: true }
    const base = specifier.startsWith('@/') ? path.join(root, specifier.slice(2)) : specifier.startsWith('.') && context.parentURL ? path.resolve(path.dirname(fileURLToPath(context.parentURL)), specifier) : null
    const file = base && candidates(base).find((f) => fs.existsSync(f) && fs.statSync(f).isFile())
    return file ? { url: pathToFileURL(file).href, shortCircuit: true } : next(specifier, context)
  },
  load(url, context, next) {
    if (url.endsWith('.json')) return { format: 'module', source: `export default ${fs.readFileSync(fileURLToPath(url), 'utf8')}`, shortCircuit: true }
    return next(url, context)
  },
})
const load = (rel) => import(pathToFileURL(path.join(root, rel)).href)

const { siteConfig, siteOrigins, siteConfigOf, publicEntityForHost, SITE_LEGAL_EFFECTIVE_DATE, SITE_PRIVACY_EFFECTIVE_DATE, US_SITE_ORIGIN } = await load('lib/site-config.ts')
const { default: next } = await load('next.config.ts')
const legalModule = await load('content/legal/index.ts')
const { i18n } = await load('i18n-config.ts')

const { getDictionary } = await load('get-dictionary.ts')
const dictionaries = {}
for (const locale of i18n.locales) dictionaries[locale] = await getDictionary(locale)

const legal = {}
const record = async (kind, locale, load) => { legal[`${kind} ${locale}`] = createHash('sha256').update(JSON.stringify(await load())).digest('hex') }
for (const kind of ['terms', 'privacy']) for (const locale of i18n.locales) await record(kind, locale, () => legalModule.loadLegalDoc(kind, locale))
// The phone apps' privacy text had a module of its own before the legal texts moved to the brand folder.
const oldModule = fs.existsSync(path.join(root, 'content/legal/mobile-privacy.ts')) ? await load('content/legal/mobile-privacy.ts') : null
for (const locale of i18n.locales) await record('mobile-privacy', locale, async () => (oldModule ? oldModule.mobilePrivacy(locale, dictionaries[locale]) : (await legalModule.loadLegalDoc('mobile-privacy', locale)).doc))
process.stdout.write(JSON.stringify({
  siteConfig, siteOrigins, US_SITE_ORIGIN, SITE_LEGAL_EFFECTIVE_DATE, SITE_PRIVACY_EFFECTIVE_DATE,
  otherSite: siteConfigOf(siteConfig.otherSite.id),
  entityByHost: Object.fromEntries(['www.aiworkdeck.com', 'www.workdeck.ai', 'www.aiworkdeck.us'].map((h) => [h, publicEntityForHost(h)])),
  headers: await next.headers(), redirects: next.redirects ? await next.redirects() : [], rewrites: next.rewrites ? await next.rewrites() : [],
  legal, dictionaries,
}))
