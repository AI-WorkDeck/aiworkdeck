#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Fails when a build of another brand still holds a value of the default brand.
//
//   node brand/tools/check-output.mjs [--brand <folder>] <file or folder>...
//   --brand       the brand that was built; default AWD_BRAND_DIR
//   --extra-art   folder with icons generated from the default brand's art; they are forbidden too (may be repeated)
//   --list        print every place, not only the first 200
//
// Text is searched as UTF-8 and UTF-16, in file names, in files, and in zip, jar, apk, ipa, docx, asar, tar, gzip,
// brotli and PDF inside each other. What cannot be opened (7z, dmg, an NSIS installer, xz) fails too: unpack it first and
// check the unpacked folder. Not found: a logo that was redrawn or saved again, and text drawn in a picture.

import fs from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { DEFAULT_BRAND_DIR, KIT_DIR, brandDir, loadBrand } from './lib/brand.mjs'
import { createScanner, readAllowList } from './lib/scan.mjs'

/** Returns { files, bytes, found: [hit], allowed: Map(reason -> count), sealed: [{file, kind}] }. */
export function checkOutput(targets, { brand, extraArt = [], allowFile = path.join(KIT_DIR, 'allow/output-allow.json') }) {
  const def = loadBrand({ dir: DEFAULT_BRAND_DIR, env: {} })
  if (brand.isDefault) throw new Error('this is the default brand; there is nothing to check. Pass --brand or set AWD_BRAND_DIR')
  const scanner = createScanner(def, { built: brand, extraArt })
  const allow = readAllowList(allowFile)
  const out = { files: 0, bytes: 0, found: [], allowed: new Map(), sealed: [] }
  const take = (hits) => {
    for (const hit of hits) {
      const reason = allow.allows(hit)
      if (reason) out.allowed.set(reason, (out.allowed.get(reason) || 0) + 1)
      else out.found.push(hit)
    }
  }
  const visit = (abs, rel) => {
    const stat = fs.lstatSync(abs)
    // A folder name is reported once, not again for every file below it.
    take(scanner.scanText(path.basename(rel)).map((h) => ({ ...h, file: rel, encoding: 'file name' })))
    if (stat.isSymbolicLink()) take(scanner.scanText(fs.readlinkSync(abs)).map((h) => ({ ...h, file: rel, encoding: 'link target' })))
    else if (stat.isDirectory()) for (const name of fs.readdirSync(abs).sort()) visit(path.join(abs, name), `${rel}/${name}`)
    else if (stat.isFile()) {
      const { found, sealed } = scanner.scanFile(rel, fs.readFileSync(abs))
      out.files += 1
      out.bytes += stat.size
      take(found)
      out.sealed.push(...sealed.filter((s) => !allow.allowsSealed(s.file)))
    }
  }
  for (const t of targets) visit(path.resolve(t), path.basename(path.resolve(t)))
  return out
}

function main() {
  const args = process.argv.slice(2)
  const extraArt = []
  const targets = []
  let dir = null
  let all = false
  while (args.length) {
    const a = args.shift()
    if (a === '--brand' || a === '--extra-art') {
      const v = args.shift()
      if (!v || v.startsWith('--')) usage(`${a} needs a value`)
      if (a === '--brand') dir = path.resolve(v)
      else extraArt.push(path.resolve(v))
    } else if (a === '--list') all = true
    else if (a.startsWith('--')) usage(`unknown option ${a}`)
    else targets.push(a)
  }
  if (!targets.length) usage('no build output given')
  for (const t of [...targets, ...extraArt]) if (!fs.existsSync(t)) usage(`${t} does not exist`)
  const brand = loadBrand({ dir: dir || brandDir() })
  const { files, bytes, found, allowed, sealed } = checkOutput(targets, { brand, extraArt })
  if (!files) usage('the build output holds no files')

  const places = new Map()
  for (const h of found) {
    const line = `${h.file}: ${h.text}   (${h.key} in the default brand${h.encoding === 'utf8' ? '' : `, ${h.encoding}`})`
    places.set(line, (places.get(line) || 0) + 1)
  }
  const lines = [...places].map(([l, n]) => `FAIL  ${l}${n > 1 ? ` x${n}` : ''}`)
  for (const l of all ? lines : lines.slice(0, 200)) console.error(l)
  if (!all && lines.length > 200) console.error(`... and ${lines.length - 200} more; --list prints them all`)
  for (const s of sealed) console.error(`FAIL  ${s.file}: cannot be searched (${s.kind}); unpack it and check the result`)
  for (const [reason, n] of allowed) console.log(`allowed ${n}: ${reason}`)
  console.log(`${brand.id}: ${files} files, ${(bytes / 1048576).toFixed(1)} MB searched; ${found.length} value(s) of the default brand, ${sealed.length} unopened container(s)`)
  if (found.length || sealed.length) process.exit(1)
}

function usage(problem) {
  console.error(`${problem}\nusage: node brand/tools/check-output.mjs [--brand <folder>] [--extra-art <folder>] [--list] <file or folder>...`)
  process.exit(2)
}

if (process.argv[1] && import.meta.url === pathToFileURL(fs.realpathSync(process.argv[1])).href) main()
