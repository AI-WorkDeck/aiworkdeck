// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const SCSS_PATH = path.resolve(HERE, '../../src/pages/project-overview/project-overview.scss')
const APP_VUE_PATH = path.resolve(HERE, '../../src/App.vue')

function stripComments(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, '\n').replace(/^\s*\/\/.*$/gm, '')
}

function getTopLevelBlock(css, selector, { includeNested = false } = {}) {
  const clean = stripComments(css)
  const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  const re = new RegExp(`^${escaped}\\s*\\{`, 'm')
  const match = re.exec(clean)
  assert.ok(match, `Missing top-level CSS block for ${selector}`)
  let depth = 0
  const start = match.index + match[0].length - 1
  let topBody = ''
  for (let i = start; i < clean.length; i++) {
    const ch = clean[i]
    if (ch === '{') {
      depth++
      if (depth === 1) continue
    } else if (ch === '}') {
      depth--
      if (depth === 0) break
    }
    if (depth === 1 || includeNested) topBody += ch
  }
  return topBody
}

test('dev-board#1370: non-Windows .header-left bounds width before centered brand logo without clipping switcher dropdown', () => {
  const scss = fs.readFileSync(SCSS_PATH, 'utf8')
  const headerBlock = getTopLevelBlock(scss, '.project-header')
  assert.match(headerBlock, /--awd-header-pad-start:\s*max\(18px,\s*var\(--awd-titlebar-safe-inline-start\)\)/)
  assert.match(headerBlock, /--awd-header-pad-end:\s*max\(18px,\s*var\(--awd-titlebar-safe-inline-end\)\)/)

  const compactBlock = getTopLevelBlock(scss, '.page-project-overview', { includeNested: true })
  assert.match(compactBlock, /--awd-header-pad-start:\s*max\(16px,\s*var\(--awd-titlebar-safe-inline-start\)\)/)
  assert.match(compactBlock, /--awd-header-pad-end:\s*max\(16px,\s*var\(--awd-titlebar-safe-inline-end\)\)/)

  const leftBlock = getTopLevelBlock(scss, '.header-left')
  assert.match(leftBlock, /min-width:\s*0/)
  assert.match(
    leftBlock,
    /max-width:\s*calc\(50%\s*-\s*\(var\(--awd-header-pad-start\)\s*-\s*var\(--awd-header-pad-end\)\)\s*\/\s*2\s*-\s*64px\)/,
    '.header-left must stop before the centered 100px brand logo across Mac traffic-light and web paddings'
  )
  assert.doesNotMatch(leftBlock, /overflow\s*:\s*hidden/, '.header-left must not clip .switcher-menu dropdown')

  const infoBlock = getTopLevelBlock(scss, '.project-info')
  assert.match(infoBlock, /min-width:\s*0/)
  assert.doesNotMatch(infoBlock, /overflow\s*:\s*hidden/, '.project-info must not clip .switcher-menu dropdown')

  const titleRowBlock = getTopLevelBlock(scss, '.project-title-row')
  // C43 follow-up: above compact width the row gives way only by its chip (min-content = case name + badge + one
  // chip character); in compact mode (no meta) it shrinks freely as before
  assert.doesNotMatch(titleRowBlock, /min-width:\s*0/)
  assert.match(scss, /\.compact-mode \.project-title-row \{ min-width: 0; \}/)
  assert.doesNotMatch(titleRowBlock, /overflow\s*:\s*hidden/, '.project-title-row must not clip .switcher-menu dropdown')
})

test('dev-board#1370: collaboration chip and project meta shrink and ellipsize on 1440px English layout', () => {
  const scss = fs.readFileSync(SCSS_PATH, 'utf8')
  const chipBlock = getTopLevelBlock(scss, '.collab-chip')
  // C43 follow-up 2: a readable floor; fitHeaderChip lifts it (inline 0) only when the lead label would drop
  assert.match(chipBlock, /min-width:\s*120px/)
  assert.match(chipBlock, /max-width:\s*220px/)
  assert.doesNotMatch(chipBlock, /flex-shrink:\s*0/)

  const chipTextBlock = getTopLevelBlock(scss, '.collab-chip-text')
  assert.match(chipTextBlock, /min-width:\s*0/)
  // C43 follow-up: one-line clamp (still ends in …) whose min-content is one character
  assert.match(chipTextBlock, /-webkit-line-clamp:\s*1/)
  assert.match(chipTextBlock, /overflow:\s*hidden/)

  const metaBlock = getTopLevelBlock(scss, '.project-meta')
  assert.match(metaBlock, /min-width:\s*0/)
  assert.match(metaBlock, /overflow:\s*hidden/)
  assert.match(metaBlock, /text-overflow:\s*ellipsis/)

  const metaItemBlock = getTopLevelBlock(scss, '.meta-item')
  assert.match(metaItemBlock, /min-width:\s*0/)
  assert.match(metaItemBlock, /overflow:\s*hidden/)
  assert.match(metaItemBlock, /text-overflow:\s*ellipsis/)
})

test('dev-board#1370: Windows overrides .header-left max-width for its two-row header', () => {
  const appVue = fs.readFileSync(APP_VUE_PATH, 'utf8')
  assert.match(
    appVue,
    /html\.is-win\s+\.project-header\s+\.header-left,\s*html\.is-win\s+\.project-header\s+\.project-info\s*\{[^}]*max-width:\s*none;/
  )
})

test('Windows keeps the chat/workbench switch (.header-center) visible', () => {
  // The center section holds .mode-switch-capsule, the only direct chat <-> workbench toggle.
  // A Windows-only display:none on it (added when the center held only a logo) hid the switch on every Windows build.
  const appVue = stripComments(fs.readFileSync(APP_VUE_PATH, 'utf8'))
  const winRules = [...appVue.matchAll(/([^{}]*html\.is-win[^{}]*)\{([^{}]*)\}/g)]
  for (const [, selector, body] of winRules) {
    if (!/\.header-center|\.mode-switch-capsule|\.mode-switch-item/.test(selector)) continue
    assert.doesNotMatch(body, /display\s*:\s*none|visibility\s*:\s*hidden/, `${selector.trim()} must not hide the mode switch on Windows`)
  }
  // When the left section overflows (RTL + temporary project at 760px), the switch stays on top.
  const scss = fs.readFileSync(SCSS_PATH, 'utf8')
  assert.match(scss, /\.project-header \.header-center \{[^}]*position:\s*relative;[^}]*z-index:\s*1;/)
  // It sits in the header's drag area, so it must stay clickable.
  assert.match(appVue, /html\.is-desktop \.project-header \.mode-switch-capsule,/)
  assert.match(appVue, /html\.is-desktop \.project-header \.mode-switch-item,/)
})
