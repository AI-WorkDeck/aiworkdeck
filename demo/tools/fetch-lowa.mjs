// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Downloads the pinned editor engine (+ fonts) into frontend/dist/zetaoffice with mirror fallback and
// checksum verification. Wraps desktop/scripts/fetch-lowa-assets.js (which validates the bytes and the fonts).
//   1. sources, in order: $LOWA_BASE_URL (if set), a Beijing OSS copy of the pinned engine (reachable from mainland
//      China without ICP; dev-board#1940), the pinned host (www.aiworkdeck.com),
//      the intl mirror www.workdeck.ai. (Measured from a GitHub runner on 2026-12-04: pinned host ~8 s for engine + fonts, intl mirror 144 s.)
//      A source is abandoned for the next one when the downloader gives up on it: no data for LOWA_FETCH_IDLE_MS
//      (60 s) after its retries. There is no total time limit by default: on a mainland line (dev-board#1940,
//      2026-12-10) the engine flowed at ~160 KB/s and a fixed 240 s limit killed both sources mid-download.
//      DEMO_ENGINE_TIMEOUT=<seconds> sets a per-source cap if you want one. Validated fonts are kept across sources.
//   2. the result is compared with demo/lowa-engine.sha256.json. A pin that is not listed warns, or fails
//      when DEMO_STRICT_ENGINE=1 (CI), so an engine bump cannot ship an unchecked engine into the demo.
// usage: node demo/tools/fetch-lowa.mjs [--print-pins]
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const LOWA_DIR = path.join(ROOT, 'frontend/dist/zetaoffice/lowa')
const FILES = ['soffice.js', 'soffice.wasm', 'soffice.data', 'soffice.data.js.metadata', '.encodings.json']
const pin = spawnSync(path.join(ROOT, 'demo/tools/lowa-pin.sh'), { encoding: 'utf8' }).stdout.trim()
const pinUrl = new URL(pin)
const pinPath = pinUrl.pathname.replace(/^\/|\/$/g, '') // lowa-engine/24.2.8-zh-r11
const sha = (f) => createHash('sha256').update(fs.readFileSync(path.join(LOWA_DIR, f))).digest('hex')
const pins = JSON.parse(fs.readFileSync(path.join(ROOT, 'demo/lowa-engine.sha256.json'), 'utf8'))

function verify() {
  const want = pins[pinPath]
  if (!want) {
    const msg = `no checksum pinned for ${pinPath} in demo/lowa-engine.sha256.json (run with --print-pins and commit them)`
    if (process.env.DEMO_STRICT_ENGINE === '1') throw new Error(msg)
    console.warn('WARNING: ' + msg); return
  }
  for (const f of FILES) if (sha(f) !== want[f]) throw new Error(`checksum mismatch for ${f}: ${sha(f)} != pinned ${want[f]}`)
  console.log('engine checksums OK')
}

// Beijing OSS copies of the pinned engine and fonts (sha-checked like every other source). GitHub, jsDelivr and our
// own hosts stall or crawl from mainland China during the ICP transfer; OSS answers there at MB/s (dev-board#1940).
const OSS = 'https://awd-downloads.oss-cn-beijing.aliyuncs.com/demo'

// Per-source time limit for the downloader: none unless DEMO_ENGINE_TIMEOUT is set (dev-board#1940).
export function engineSourceTimeoutMs(env) {
  return Number(env.DEMO_ENGINE_TIMEOUT) * 1000 || undefined
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  if (process.argv.includes('--print-pins')) {
    console.log(JSON.stringify({ [pinPath]: Object.fromEntries(FILES.map((f) => [f, sha(f)])) }, null, 2)); process.exit(0)
  }

  const sources = [process.env.LOWA_BASE_URL, `${OSS}/${pinPath}/`, pin, `https://www.workdeck.ai/${pinPath}/`].filter(Boolean)
  const budget = engineSourceTimeoutMs(process.env)
  fs.mkdirSync(path.join(ROOT, 'frontend/dist/zetaoffice'), { recursive: true })
  let ok = false
  for (const base of [...new Set(sources)]) {
    const t0 = Date.now()
    console.log(`engine: trying ${base}`)
    const r = spawnSync('node', [path.join(ROOT, 'desktop/scripts/fetch-lowa-assets.js')], {
      stdio: 'inherit', timeout: budget, env: { LOWA_FONT_BASE: `${OSS}/fonts/`, ...process.env, LOWA_BASE_URL: base },
    })
    const secs = ((Date.now() - t0) / 1000).toFixed(0)
    if (r.status === 0) {
      try { verify(); console.log(`engine: ${base} done in ${secs}s`); ok = true; break }
      catch (e) { console.error(`engine: ${base} failed verification: ${e.message}`) }
    } else console.error(`engine: ${base} failed or timed out after ${secs}s`)
    fs.rmSync(LOWA_DIR, { recursive: true, force: true }) // never keep unverified bytes
  }
  if (!ok) { console.error('engine: no source worked'); process.exit(1) }
}
