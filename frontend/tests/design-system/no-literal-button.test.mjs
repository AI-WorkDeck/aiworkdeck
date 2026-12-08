// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Ratchet (dev-board#2059): no new literal <button> in host .vue templates.
// uni-h5 compiles a literal <button> into <uni-button>, which brings its own styles (display:block,
// font-size 18px, line-height 2.56, margin-left/right auto, a ::after border). That broke the AI Firm pass
// dialog (unequal cards, blob badge, split footer, #2048) and the Pro dialog footer. Use
// <component :is="'button'"> (a real button, untouched by the compiler) or a div with a role.
// The allowlist is today's files; it may only shrink. Fixing a file means deleting its line.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync, statSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const SRC = fileURLToPath(new URL('../../src/', import.meta.url))
const ALLOW = new Set(JSON.parse(readFileSync(new URL('./literal-button.allowlist.json', import.meta.url), 'utf8')))
// Strip HTML comments until none are left (a single pass can leave a re-formed '<!--').
const stripComments = (s) => { let prev; do { prev = s; s = s.replace(/<!--[\s\S]*?-->/g, '') } while (s !== prev); return s }
const walk = (d) => readdirSync(d).flatMap((f) => { const p = path.join(d, f); return statSync(p).isDirectory() ? walk(p) : [p] })
const withLiteralButton = walk(SRC).filter((f) => f.endsWith('.vue')).filter((f) => {
  const src = readFileSync(f, 'utf8')
  const end = src.search(/<script[\s>]/)
  const template = stripComments(end < 0 ? src : src.slice(0, end))
  return /<button[\s>]/.test(template)
}).map((f) => path.relative(SRC, f).split(path.sep).join('/')).sort()

test('no new .vue template uses a literal <button> (uni-h5 turns it into a styled uni-button)', () => {
  const added = withLiteralButton.filter((f) => !ALLOW.has(f))
  assert.deepEqual(added, [], `Literal <button> in ${added.join(', ')}: uni-h5 compiles it to uni-button `
    + `(block, 18px, line-height 2.56, auto side margins). Use <component :is="'button'"> or a div with role="button"/"radio".`)
})

test('the allowlist only shrinks: fixed files must be removed from it', () => {
  const stale = [...ALLOW].filter((f) => !withLiteralButton.includes(f))
  assert.deepEqual(stale, [], `No literal <button> left in ${stale.join(', ')}: delete them from literal-button.allowlist.json`)
})
