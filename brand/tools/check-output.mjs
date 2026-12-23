#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Fails when a build of another brand still holds a value of the default brand.
//
//   node brand/tools/check-output.mjs [--brand <folder>] <file or folder>...
//   --brand       the brand that was built; default AWD_BRAND_DIR
//   --extra-art   folder with further icons made from the default brand's art, forbidden too (may be repeated);
//                 the finished icons of our own releases are known already (brand/allow/default-art.json)
//   --list        print every place, not only the first 200
//
// Text is searched as UTF-8 and UTF-16, in file names, in files, and in zip, jar, apk, ipa, docx, asar, tar, gzip,
// brotli and PDF inside each other. What cannot be opened (7z, dmg, an NSIS installer, xz) fails too: unpack it first and
// check the unpacked folder. Not found: a logo that was redrawn or saved again, and text drawn in a picture.

import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { Worker, isMainThread, parentPort, workerData } from 'node:worker_threads'
import { DEFAULT_BRAND_DIR, KIT_DIR, brandDir, listTokens, loadBrand } from './lib/brand.mjs'
import { createScanner, readAllowList } from './lib/scan.mjs'

/** Nothing runs in these files, so a token in them is shown as it is. Scripts replace theirs when they load a language. */
const FINISHED_PAGE = /\.(html?|plist)$/i
const ALLOW_FILE = path.join(KIT_DIR, 'allow/output-allow.json')

/** Everything below the targets: files to search, and names and link targets as texts. */
function listOutput(targets) {
  const files = []
  const names = []
  const visit = (abs, rel) => {
    const stat = fs.lstatSync(abs)
    // A folder name is searched once, not again for every file below it.
    names.push({ file: rel, text: path.basename(rel), encoding: 'file name' })
    if (stat.isSymbolicLink()) names.push({ file: rel, text: fs.readlinkSync(abs), encoding: 'link target' })
    else if (stat.isDirectory()) for (const name of fs.readdirSync(abs).sort()) visit(path.join(abs, name), `${rel}/${name}`)
    else if (stat.isFile()) files.push({ abs, rel, size: stat.size })
  }
  for (const t of targets) visit(path.resolve(t), path.basename(path.resolve(t)))
  return { files, names }
}

function scan({ files, names }, { brand, extraArt = [], allowFile = ALLOW_FILE }) {
  const def = loadBrand({ dir: DEFAULT_BRAND_DIR, env: {} })
  if (brand.isDefault) throw new Error('this is the default brand; there is nothing to check. Pass --brand or set AWD_BRAND_DIR')
  const scanner = createScanner(def, { built: brand, extraArt })
  const allow = readAllowList(allowFile)
  const out = { files: files.length, bytes: files.reduce((n, f) => n + f.size, 0), found: [], allowed: new Map(), sealed: [] }
  const take = (hits) => {
    for (const { line, ...hit } of hits) {
      const reason = allow.allows(hit)
      if (reason) out.allowed.set(reason, (out.allowed.get(reason) || 0) + 1)
      else out.found.push(hit)
    }
  }
  for (const { file, text, encoding } of names) take(scanner.scanText(text).map((h) => ({ ...h, file, encoding })))
  for (const { abs, rel } of files) {
    const buf = fs.readFileSync(abs)
    const { found, sealed } = scanner.scanFile(rel, buf)
    take(found)
    if (FINISHED_PAGE.test(rel) && !/(^|\/)templates\/email\//.test(rel)) take(listTokens(buf.toString('utf8')).map((t) => ({ file: rel, key: 'unreplaced token', value: t, text: `[[${t}]]`, word: `[[${t}]]`, encoding: 'utf8' })))
    out.sealed.push(...sealed.filter((s) => !allow.allowsSealed(s.file)))
  }
  return out
}

/** Returns { files, bytes, found: [hit], allowed: Map(reason -> count), sealed: [{file, kind}] }. */
export function checkOutput(targets, options) {
  return scan(listOutput(targets), options)
}

/** The same with the files shared out over a few threads. */
export async function checkOutputParallel(targets, options, threads = Math.max(1, Math.min(6, os.availableParallelism() - 2))) {
  const { files, names } = listOutput(targets)
  const parts = Array.from({ length: Math.min(threads, files.length) || 1 }, () => ({ files: [], names: [], size: 0 }))
  parts[0].names = names
  // The largest files first, each to the thread with the least work so far.
  for (const f of [...files].sort((a, b) => b.size - a.size)) {
    const part = parts.reduce((a, b) => (b.size < a.size ? b : a))
    part.files.push(f)
    part.size += f.size
  }
  const results = await Promise.all(parts.map((part) => new Promise((resolve, reject) => {
    const worker = new Worker(new URL(import.meta.url), { workerData: { checkOutputPart: part, options } })
    worker.once('message', resolve)
    worker.once('error', reject)
    worker.once('exit', (code) => { if (code) reject(new Error(`a search thread ended with code ${code}`)) })
  })))
  const out = { files: 0, bytes: 0, found: [], allowed: new Map(), sealed: [] }
  for (const r of results) {
    out.files += r.files
    out.bytes += r.bytes
    for (const h of r.found) out.found.push(h)
    out.sealed.push(...r.sealed)
    for (const [reason, n] of r.allowed) out.allowed.set(reason, (out.allowed.get(reason) || 0) + n)
  }
  const byFile = (a, b) => (a.file < b.file ? -1 : a.file > b.file ? 1 : 0)
  out.found.sort(byFile)
  out.sealed.sort(byFile)
  return out
}

if (!isMainThread && workerData?.checkOutputPart) parentPort.postMessage(scan(workerData.checkOutputPart, workerData.options))

async function main() {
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
  const { files, bytes, found, allowed, sealed } = await checkOutputParallel(targets, { brand, extraArt })
  if (!files) usage('the build output holds no files')

  const places = new Map()
  for (const h of found) {
    const line = `${h.file}: ${h.text}   (${h.key}${h.key === 'unreplaced token' ? '' : ' in the default brand'}${h.encoding === 'utf8' ? '' : `, ${h.encoding}`})`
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

if (isMainThread && process.argv[1] && import.meta.url === pathToFileURL(fs.realpathSync(process.argv[1])).href) await main()
