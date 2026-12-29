// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Run after `npm run build:h5` with the same AWD_BRAND_DIR (dev-board#2640). The tests of the brand plugin set it up
// themselves; this reads what the app's own vite.config.js built: every lazily loaded language is there, names the
// brand and has no token such as [[brand]] left, which users would otherwise read on screen.
import fs from 'node:fs'
import path from 'node:path'
import { listTokens, loadBrand, tokenValues } from '../../brand/tools/lib/brand.mjs'

const dir = path.resolve(process.argv[2] || 'dist/build/h5', 'assets')
if (!fs.existsSync(dir)) { console.error(`check-dist-brand: ${dir} not found; build first`); process.exit(2) }
const files = fs.readdirSync(dir)
const loaded = loadBrand()
const problems = []
// zh-CN and en-US are part of the main bundle (manualChunks in vite.config.js).
const lazy = loaded.brand.features.locales.filter((code) => !['zh-CN', 'en-US'].includes(code))
for (const code of lazy) {
  const chunks = files.filter((f) => f.startsWith(`locale-${code}`) && f.endsWith('.js'))
  const text = chunks.map((f) => fs.readFileSync(path.join(dir, f), 'utf8')).join('\n')
  if (!text) { problems.push(`${code}: no locale-${code}*.js`); continue }
  const left = [...new Set(listTokens(text))]
  if (left.length) problems.push(`${code}: tokens left: ${left.map((t) => `[[${t}]]`).join(' ')}`)
  // Quotes and message syntax are written differently in the output, so compare the longest plain part of the name.
  const name = tokenValues(loaded, code).brand.split(/[^\p{L}\p{N}\p{M} ]/u).sort((a, b) => b.length - a.length)[0]
  if (!text.includes(name)) problems.push(`${code}: does not name "${name}"`)
}
if (problems.length) {
  console.error(`The built app does not carry the brand "${loaded.id}" (is brand/tools/vite-plugin-brand.mjs in vite.config.js?):\n  ${problems.join('\n  ')}`)
  process.exit(1)
}
console.log(`Dist brand check passed: ${lazy.length} lazily loaded languages name "${loaded.id}" and have no tokens left`)
