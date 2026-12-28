// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Frosted glass (dev-board#2764): one place for its values, readable text in every theme, solid where people read.
// node --test tests/design-system/glass.test.mjs
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const read = (file) => readFileSync(join(root, file), 'utf8')
const css = read('frontend/src/styles/glass.css').replace(/\/\*[\s\S]*?\*\//g, '')
const { glass } = JSON.parse(read('brand/aiworkdeck/theme.json'))

const sources = []
;(function walk(dir) {
  for (const entry of readdirSync(join(root, dir), { withFileTypes: true })) {
    if (entry.isDirectory()) walk(`${dir}/${entry.name}`)
    else if (/\.(vue|scss|css)$/.test(entry.name)) sources.push(`${dir}/${entry.name}`)
  }
})('frontend/src')

test('no component has a blur or a glass colour of its own', () => {
  const own = []
  for (const file of sources) {
    for (const [, value] of read(file).replace(/\/\*[\s\S]*?\*\//g, '').matchAll(/backdrop-filter:\s*([^;}]+)/g)) {
      if (!/^(none|var\(--awd-glass-filter(-scrim)?\)|blur\(var\(--awd-(glass-)?blur-[a-z]+\)\)|blur\(0\))$/.test(value.trim())) own.push(`${file}: ${value}`)
    }
  }
  assert.deepEqual(own, [])
})

test('every rule depends on the setting, so Off changes nothing', () => {
  const selectors = css.replace(/@media[^{]+\{|@keyframes[^{]+\{[^}]*\{[^}]*\}\s*\}/g, '').match(/[^{}]+(?=\{)/g).flatMap((s) => s.split(',')).map((s) => s.trim()).filter(Boolean)
  assert.ok(selectors.length > 20)
  assert.deepEqual(selectors.filter((s) => !s.startsWith('html[data-glass')), [])
})

test('nothing that blurs its backdrop fades in: the sharp page would show through', () => {
  assert.match(css, /html\[data-glass\] \.awd-float\.awd-float \{\s*animation: none;\s*transition: none;/)
  const glide = css.match(/@keyframes awd-float-in \{([\s\S]*?\})\s*\}/)[1]
  assert.doesNotMatch(glide, /opacity/)
  assert.match(css, /html\[data-glass\] \.awd-float\.awd-float \{\s*animation: awd-float-in/)
  assert.doesNotMatch(css, /awd-float > \*/)
  for (const file of sources.filter((f) => f.endsWith('.vue'))) assert.doesNotMatch(read(file), /<[tT]ransition(?!-)[^>]*>\s*<[^>]*awd-float/, file)
})

test('in a see-through window every blur makes its copy opaque: the sharp page would show on top', () => {
  const blocks = [...css.matchAll(/([^{}]+)\{([^{}]*)\}/g)].filter((m) => m[1].includes('[data-glass-window]')).map((m) => m[2]).join('')
  for (const name of ['--awd-glass-filter', '--awd-glass-filter-scrim']) assert.match(blocks, new RegExp(`${name}: blur\\([^;]*url\\('#awd-glass-opaque'\\);`))
  assert.match(css, /\.awd-scrim:not\(\.awd-dlg-mask--clear\) \{[^}]*backdrop-filter: var\(--awd-glass-filter-scrim\)/)
})

test('the opening below a title bar fly-out has its size and corners', async () => {
  const source = read('frontend/src/utils/glassThrough.js').replace(/^import.*$/gm, '')
  const { openingPath } = await import('data:text/javascript,' + encodeURIComponent(source))
  assert.equal(openingPath({ width: 100, height: 80 }, { x: 10, y: 5, w: 40, h: 30, r: 8 }),
    'path(evenodd, "M0 0H100V80H0Z M18 5h24a8 8 0 0 1 8 8v14a8 8 0 0 1 -8 8h-24a8 8 0 0 1 -8 -8v-14a8 8 0 0 1 8 -8Z")')
})

test('documents, answers, forms and dialogs do not float on glass', () => {
  for (const file of sources.filter((f) => f.endsWith('.vue'))) {
    for (const [, names] of read(file).matchAll(/\bclass="([^"]*\bawd-float\b[^"]*)"/g)) {
      assert.doesNotMatch(names, /dialog|modal|etb-prop-card|editor|bubble|message-list|table|(^|\s)awd-dlg(\s|$)/, `${file}: ${names}`)
    }
  }
})

// ---- Contrast, WCAG 2.1. Text on a menu over the worst page behind it: black in light themes, white in dark ones.
const hex = (h) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16))
const mix = (a, b, share) => a.map((v, i) => v * share + b[i] * (1 - share))
const luminance = (c) => {
  const [r, g, b] = c.map((v) => ((v /= 255) <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4))
  return 0.2126 * r + 0.7152 * g + 0.0722 * b
}
const contrast = (a, b) => {
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x)
  return (hi + 0.05) / (lo + 0.05)
}
const share = (token) => {
  const m = css.match(new RegExp(`--awd-glass-${token}:\\s*color-mix\\(in srgb, var\\(--awd-([a-z0-9-]+)\\) (\\d+)%`))
  assert.ok(m, token)
  return Number(m[2]) / 100
}

const themes = [['Obsidian Pine', JSON.parse(read('brand/aiworkdeck/palette.json')).roles]]
for (const dir of readdirSync(join(root, 'official-plugins')).filter((d) => d.startsWith('theme-'))) {
  for (const file of readdirSync(join(root, 'official-plugins', dir, 'themes'))) themes.push([dir, JSON.parse(read(`official-plugins/${dir}/themes/${file}`)).roles])
}

/** Text, second and third level, and accent text as they are on glass. */
function glassText(r, mode) {
  const text = mode === 'light' ? hex(r.text) : mix(hex(r.text), [255, 255, 255], 0.3)
  return { text, second: mix(text, hex(r['text-2']), share('text-2')), third: mix(text, hex(r['text-2']), share('text-3')), accent: mix(hex(r['accent-text']), text, share('accent-text')) }
}
function check(r, mode, ground) {
  const { text, second, third, accent } = glassText(r, mode)
  const hover = mix(text, ground, share('hover'))
  const press = mix(text, ground, share('press'))
  for (const [what, fg, bg] of [['text', text, press], ['second text', second, hover], ['third text', third, hover], ['accent text', accent, press]]) {
    assert.ok(contrast(fg, bg) >= 4.5, `${what}: ${contrast(fg, bg).toFixed(2)}`)
  }
}

test('the mix for dark glass text is the one tested here', () => {
  assert.match(css, /--awd-glass-text: color-mix\(in srgb, var\(--awd-text\) 30%, white\)/)
  assert.match(css, /--awd-glass-float-ground: color-mix\(in srgb, var\(--awd-surface\) 92%, white\)/)
})

// What macOS draws behind the window over a white or a black wallpaper, sampled from screenshots of the materials that
// desktop/main/window-glass.js asks for (macOS 26, 2026-12-25). A system that draws them differently needs new numbers.
const MATERIAL = { frosted: { light: 141, dark: 132 }, clear: { light: 112, dark: 153 } }

for (const [name, roles] of themes) for (const mode of ['light', 'dark']) for (const level of ['frosted', 'clear']) {
  test(`readable on glass: ${name}, ${mode}, ${level}`, () => {
    const r = roles[mode]
    const ground = mode === 'light' ? hex(r.surface) : mix(hex(r.surface), [255, 255, 255], 0.92)
    check(r, mode, mix(ground, mode === 'light' ? [0, 0, 0] : [255, 255, 255], glass.tint.float[mode][level] / 100))
    const m = MATERIAL[level][mode]
    check(r, mode, mix(hex(r.surface), [m, m, m], glass.tint.mac[mode][level] / 100)) // fly-out of the title bar
    check(r, mode, mix(hex(r.bg), [m, m, m], glass.tint.mac[mode][level] / 100))
  })
}

test('the selected row is readable in every theme', () => {
  for (const [name, roles] of themes) {
    assert.ok(contrast(hex(roles.light.text), [255, 255, 255]) >= 4.5, name)
    assert.ok(contrast(hex(roles.dark.bg), hex(roles.dark.text)) >= 4.5, name)
  }
})
