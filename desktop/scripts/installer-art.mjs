// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Shared by render-installer-art.mjs and render-oneclick-art.mjs: a page of desktop/build as a picture of the brand.
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { assetPath, loadBrand, tokenValues } from '../../brand/tools/lib/brand.mjs'
import brandModule from '../main/brand.js'

export const desktopDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
export const brand = loadBrand()
export const iconFile = assetPath(brand, 'appIcon.desktop')

const { channels } = brandModule
const roles = brand.palette.roles.light
/** "r, g, b" of a role; a role with transparency is laid over the surface, and that over white. */
const over = ([r, g, b, alpha], below) => [r, g, b].map((c, i) => Math.round(c * alpha + below[i] * (1 - alpha)))
const surface = over(channels(roles.surface), [255, 255, 255])
const solid = (role) => (role === 'surface' ? surface : over(channels(roles[role]), surface))
const colours = {
  ...Object.fromEntries(['bg', 'surface', 'surface-2', 'text', 'text-2', 'text-3', 'border', 'accent', 'accent-hover', 'accent-soft', 'mint'].map((r) => [r, solid(r).join(', ')])),
  // Light end of the button gradient. The default brand's was picked by hand; others get their accent, a little lighter.
  'accent-light': brand.isDefault ? '42, 106, 93' : solid('accent').map((c) => Math.round(c + (255 - c) * 0.12)).join(', '),
}

/**
 * Writes a copy of a page of desktop/build with the brand in it and returns its address. The default brand keeps the
 * taglines written in the pages; another brand shows its own (copy.json), except in the add-in installer, whose line
 * says what is being installed.
 */
export function writePage(file, lang, params = {}) {
  const source = path.join(desktopDir, 'build', file)
  const art = {
    name: tokenValues(brand, lang).brand,
    icon: pathToFileURL(iconFile).href,
    tagline: brand.isDefault || params.product === 'addin' ? '' : brand.copy.copy.tagline[lang],
    colours,
  }
  const data = JSON.stringify(art).replace(/</g, '\\u003c')
  const html = fs.readFileSync(source, 'utf8').replace('<head>', () => `<head><base href="${pathToFileURL(source).href}"><script>const brandArt = ${data}</script>`)
  const page = path.join(pages, `${path.basename(file, '.html')}-${lang}.html`)
  fs.writeFileSync(page, html)
  return `${pathToFileURL(page).href}?${new URLSearchParams({ lang, ...params })}`
}
const pages = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-installer-pages-'))
process.on('exit', () => fs.rmSync(pages, { recursive: true, force: true }))

/** Changes whenever the pictures would. */
export const artStamp = JSON.stringify([brand.id, brand.brand.name, brand.copy.copy.tagline, colours])

/** What Windows itself paints in the one-click installer, for awd-oneclick-ui.nsh (COLORREF is 0x00BBGGRR). */
export function nativeColours() {
  const bgr = (rgb) => `0x00${[...rgb].reverse().map((c) => c.toString(16).padStart(2, '0')).join('').toUpperCase()}`
  // The default brand's were picked by hand
  const [bar, track, frame] = brand.isDefault ? [[0x1e, 0x7a, 0x4c], [0xec, 0xf2, 0xee], [0xdc, 0xe5, 0xdf]] : [solid('accent'), solid('surface-2'), solid('border')]
  return `!define AWD_UI_BAR_BGR ${bgr(bar)}\n!define AWD_UI_TRACK_BGR ${bgr(track)}\n!define AWD_UI_FRAME_BGR ${bgr(frame)}\n`
}

let chrome
function findChrome() {
  const candidates = [process.env.CHROME_PATH, ...(process.platform === 'darwin'
    ? ['/Applications/Google Chrome.app/Contents/MacOS/Google Chrome']
    : process.platform === 'win32'
      ? ['C:/Program Files/Google/Chrome/Application/chrome.exe', 'C:/Program Files (x86)/Google/Chrome/Application/chrome.exe']
      : ['/usr/bin/google-chrome', '/usr/bin/chromium-browser', '/usr/bin/chromium'])]
  const hit = candidates.find((p) => p && fs.existsSync(p))
  if (hit) return hit
  console.error('[installer-art] Chrome was not found. Install Google Chrome or set CHROME_PATH to its program file.')
  process.exit(1)
}

export function screenshot(url, { w, h, scale = 1 }, png) {
  chrome ||= findChrome()
  const run = () => execFileSync(chrome, [
    '--headless=new', '--disable-gpu', '--hide-scrollbars',
    // 直接起 Chrome 不带 Puppeteer/Playwright 的默认参数：不加这两项，macOS 上每次启动都会弹
    // 「Chrome Safe Storage」钥匙串授权框，无人应答时会把系统钥匙串服务堵死（2026-12-17 事故）
    '--use-mock-keychain', '--password-store=basic',
    `--force-device-scale-factor=${scale}`, `--window-size=${w},${h}`,
    `--screenshot=${png}`, url,
  ], { stdio: 'ignore' })
  // On a very busy machine Chrome sometimes ends with code 2, with or without the picture: the file decides, twice at most
  fs.rmSync(png, { force: true })
  for (let attempt = 0; attempt < 2; attempt++) {
    let error
    try { run() } catch (e) { error = e }
    if (fs.existsSync(png) && fs.readFileSync(png).subarray(-8, -4).toString() === 'IEND') return
    if (attempt) throw error || new Error(`Chrome wrote no picture: ${png}`)
  }
}

/** NSIS/MUI2 only takes a classic 24-bit BMP without alpha; sips writes 32 bits, so this needs ImageMagick. */
export function toBmp(png, bmp, w, h) {
  execFileSync('magick', [png, '-alpha', 'off', '-type', 'TrueColor', `BMP3:${bmp}`], { stdio: 'inherit' })
  const buf = fs.readFileSync(bmp)
  const size = [buf.readInt32LE(18), Math.abs(buf.readInt32LE(22))]
  if (buf.toString('ascii', 0, 2) !== 'BM' || buf.readUInt16LE(28) !== 24 || size[0] !== w || size[1] !== h) {
    console.error(`[installer-art] ${path.basename(bmp)}: expected a 24-bit BMP of ${w}x${h}, got ${buf.readUInt16LE(28)} bits, ${size.join('x')}`)
    process.exit(1)
  }
}
