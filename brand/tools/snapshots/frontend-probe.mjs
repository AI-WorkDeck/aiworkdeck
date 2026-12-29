// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Prints the messages as the client gets them: the locale files, through the Vite plugin when the frontend uses it, and
// then through the client's own buildMessages(). No token is replaced here. Started by frontend.mjs.
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import path from 'node:path'
import { pathToFileURL } from 'node:url'

const [root, brandDir] = process.argv.slice(2)
const url = (rel) => pathToFileURL(path.join(root, rel)).href
registerHooks({
  resolve: (specifier, context, next) => (specifier === 'vue-i18n' ? { url: 'data:text/javascript,export const createI18n=(o)=>({global:{locale:o.locale,t:(k)=>k,setLocaleMessage(){}}})', shortCircuit: true } : next(specifier, context)),
})
const plugin = path.join(root, 'brand/tools/vite-plugin-brand.mjs')
const config = path.join(root, 'frontend/vite.config.js')
const usesPlugin = fs.existsSync(plugin) && fs.existsSync(config) && fs.readFileSync(config, 'utf8').includes('vite-plugin-brand')
const source = async (file) => (await import(pathToFileURL(file).href)).default
let load = source
if (usesPlugin) {
  // Through the hook Vite calls. A file the hook leaves alone reaches the client as it is, tokens included.
  const { default: brandPlugin } = await import(url('brand/tools/vite-plugin-brand.mjs'))
  const [main] = brandPlugin({ env: { AWD_BRAND_DIR: path.resolve(brandDir) } })
  load = async (file) => {
    const code = await main.load(file.split(path.sep).join('/'))
    return code === undefined || code === null ? source(file) : JSON.parse(code.replace(/^export default /, ''))
  }
}
const modules = {}
const dir = path.join(root, 'frontend/src/locales')
for (const locale of fs.readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d)).sort()) {
  for (const file of fs.readdirSync(path.join(dir, locale)).filter((f) => f.endsWith('.js')).sort()) modules[`../locales/${locale}/${file}`] = { default: await load(path.join(dir, locale, file)) }
}
const { buildMessages } = await import(url('frontend/src/i18n/index.js'))
process.stdout.write(JSON.stringify(buildMessages(modules), (k, v) => (typeof v === 'function' ? String(v) : v)))
