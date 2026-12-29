// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Run after `npm run build:h5` with the same AWD_BRAND_DIR (dev-board#2640). The tests of the brand plugin set it up
// themselves; this reads what the app's own vite.config.js built: every language the brand offers is there, names the
// brand and has no token such as [[brand]] left, which users would otherwise read on screen.
import fs from 'node:fs'
import path from 'node:path'
import { listTokens, loadBrand, tokenValues } from '../../brand/tools/lib/brand.mjs'

const dir = path.resolve(process.argv[2] || 'dist/build/h5', 'assets')
if (!fs.existsSync(dir)) { console.error(`check-dist-brand: ${dir} not found; build first`); process.exit(2) }
const files = fs.readdirSync(dir).filter((f) => f.endsWith('.js'))
const loaded = loadBrand()
const problems = []
const checked = []
// zh-CN and en-US are part of the main bundle, every other language is a chunk of its own (manualChunks in vite.config.js).
const inMain = (code) => ['zh-CN', 'en-US'].includes(code)
const { locales } = loaded.brand.features
const check = (what, chunks, codes) => {
  const text = chunks.map((f) => fs.readFileSync(path.join(dir, f), 'utf8')).join('\n')
  if (!text.trim()) { problems.push(`${what}: missing or empty`); return }
  const left = [...new Set(listTokens(text))]
  if (left.length) problems.push(`${what}: tokens left: ${left.map((t) => `[[${t}]]`).join(' ')}`)
  for (const code of codes) {
    // Quotes and message syntax are written differently in the output, so compare the longest plain part of the name.
    const parts = tokenValues(loaded, code).brand.split(/[^\p{L}\p{N}\p{M} ]/u).map((s) => s.trim())
    const name = parts.sort((a, b) => b.length - a.length)[0]
    if (!name || !text.includes(name)) problems.push(`${what}: does not name "${name}" (${code})`)
    checked.push(code)
  }
}
check('main bundle', files.filter((f) => !f.startsWith('locale-')), locales.filter(inMain))
for (const code of locales.filter((c) => !inMain(c))) check(`locale-${code}`, files.filter((f) => f.startsWith(`locale-${code}.`)), [code])
if (!checked.length) problems.push('no language was checked')
if (problems.length) {
  console.error(`The built app does not carry the brand "${loaded.id}" (is brand/tools/vite-plugin-brand.mjs in vite.config.js?):\n  ${problems.join('\n  ')}`)
  process.exit(1)
}
console.log(`Dist brand check passed: ${checked.length} languages (main bundle included) name "${loaded.id}" and have no tokens left`)
