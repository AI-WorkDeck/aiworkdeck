// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Downloads the pinned editor engine (+ fonts) into frontend/dist/zetaoffice with mirror fallback and
// checksum verification. Wraps desktop/scripts/fetch-lowa-assets.js (which validates the bytes and the fonts).
//   1. sources, in order: $LOWA_BASE_URL (if set), a Beijing OSS copy of the pinned engine in the public-read
//      awd-gf-demo-image bucket (demo/lowa/<engine-version>/ and demo/fonts/; reachable from mainland China
//      without ICP; dev-board#1940), the pinned host (www.aiworkdeck.com), the intl mirror www.workdeck.ai.
//      (Measured from a GitHub runner on 2026-12-04: pinned host ~8 s for engine + fonts, intl mirror 144 s.)
//      A source is abandoned for the next one when the downloader gives up on it: no data for LOWA_FETCH_IDLE_MS
//      (60 s) after its retries. There is no total time limit by default: on a mainland line (dev-board#1940,
//      2026-12-10) the engine flowed at ~160 KB/s and a fixed 240 s limit killed both sources mid-download.
//      DEMO_ENGINE_TIMEOUT=<seconds> sets a per-source cap if you want one. Validated fonts are kept across sources.
//   2. the result is compared strictly with demo/lowa-engine.sha256.json in this repository (never trusting
//      any .sha256 file in the bucket). A pin that is not listed warns, or fails when DEMO_STRICT_ENGINE=1,
//      so an engine bump cannot ship an unchecked engine into the demo or quickstart.
// usage: node demo/tools/fetch-lowa.mjs [--print-pins]
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const LOWA_DIR = path.join(ROOT, 'frontend/dist/zetaoffice/lowa')
export const ENGINE_FILES = ['soffice.js', 'soffice.wasm', 'soffice.data', 'soffice.data.js.metadata', '.encodings.json']

// Public-read Beijing OSS bucket for quickstart & demo assets (dev-board#1940).
// Every downloaded byte is still verified strictly against demo/lowa-engine.sha256.json and
// desktop/scripts/fetch-lowa-assets.js FONT_PINS/METRIC_FONT_PINS — bucket .sha256 files are never trusted.
export const DEFAULT_OSS_BASE = 'https://awd-gf-demo-image.oss-cn-beijing.aliyuncs.com/demo'

export function ossFontBase(ossBase = DEFAULT_OSS_BASE) {
  return `${ossBase.replace(/\/+$/, '')}/fonts/`
}

export function engineVersionFromPinPath(pinPath) {
  const parts = String(pinPath || '').replace(/^\/+|\/+$/g, '').split('/').filter(Boolean)
  const version = parts[parts.length - 1]
  if (!version) throw new Error(`invalid engine pinPath: ${pinPath}`)
  return version
}

export function buildEngineSources({ pin, pinPath, env = process.env, ossBase = DEFAULT_OSS_BASE }) {
  const version = engineVersionFromPinPath(pinPath)
  const cleanOss = ossBase.replace(/\/+$/, '')
  const sources = [
    env.LOWA_BASE_URL,
    `${cleanOss}/lowa/${version}/`,
    pin,
    `https://www.workdeck.ai/${pinPath}/`,
  ].filter(Boolean)
  return [...new Set(sources)]
}

function shaFile(dir, file) {
  return createHash('sha256').update(fs.readFileSync(path.join(dir, file))).digest('hex')
}

export function verifyEngineDir({ lowaDir = LOWA_DIR, pinPath, pins, strict = process.env.DEMO_STRICT_ENGINE === '1' }) {
  const want = pins?.[pinPath]
  if (!want) {
    const msg = `no checksum pinned for ${pinPath} in demo/lowa-engine.sha256.json (run with --print-pins and commit them)`
    if (strict) throw new Error(msg)
    console.warn('WARNING: ' + msg)
    return
  }
  for (const f of ENGINE_FILES) {
    const filePath = path.join(lowaDir, f)
    if (!fs.existsSync(filePath)) throw new Error(`missing engine file ${f}`)
    const got = shaFile(lowaDir, f)
    if (got !== want[f]) throw new Error(`checksum mismatch for ${f}: ${got} != pinned ${want[f]}`)
  }
  console.log('engine checksums OK')
}

// Per-source time limit for the downloader: none unless DEMO_ENGINE_TIMEOUT is set (dev-board#1940).
export function engineSourceTimeoutMs(env) {
  return Number(env.DEMO_ENGINE_TIMEOUT) * 1000 || undefined
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const pinRes = spawnSync(path.join(ROOT, 'demo/tools/lowa-pin.sh'), { encoding: 'utf8' })
  const pin = (pinRes.stdout || '').trim()
  if (pinRes.status !== 0 || !pin) {
    console.error(pinRes.stderr || 'failed to resolve pinned LOWA engine URL')
    process.exit(1)
  }
  const pinUrl = new URL(pin)
  const pinPath = pinUrl.pathname.replace(/^\/|\/$/g, '') // lowa-engine/24.2.8-zh-r16-1g
  const pins = JSON.parse(fs.readFileSync(path.join(ROOT, 'demo/lowa-engine.sha256.json'), 'utf8'))

  if (process.argv.includes('--print-pins')) {
    console.log(JSON.stringify({ [pinPath]: Object.fromEntries(ENGINE_FILES.map((f) => [f, shaFile(LOWA_DIR, f)])) }, null, 2))
    process.exit(0)
  }

  const sources = buildEngineSources({ pin, pinPath, env: process.env })
  const budget = engineSourceTimeoutMs(process.env)
  fs.mkdirSync(path.join(ROOT, 'frontend/dist/zetaoffice'), { recursive: true })
  let ok = false
  for (const base of sources) {
    const t0 = Date.now()
    console.log(`engine: trying ${base}`)
    const r = spawnSync('node', [path.join(ROOT, 'desktop/scripts/fetch-lowa-assets.js')], {
      stdio: 'inherit',
      timeout: budget,
      env: { LOWA_FONT_BASE: ossFontBase(), ...process.env, LOWA_BASE_URL: base },
    })
    const secs = ((Date.now() - t0) / 1000).toFixed(0)
    if (r.status === 0) {
      try {
        verifyEngineDir({ lowaDir: LOWA_DIR, pinPath, pins })
        console.log(`engine: ${base} done in ${secs}s`)
        ok = true
        break
      } catch (e) {
        console.error(`engine: ${base} failed verification: ${e.message}`)
      }
    } else {
      console.error(`engine: ${base} failed or timed out after ${secs}s`)
    }
    fs.rmSync(LOWA_DIR, { recursive: true, force: true }) // never keep unverified bytes
  }
  if (!ok) {
    console.error('engine: no source worked')
    process.exit(1)
  }
}
