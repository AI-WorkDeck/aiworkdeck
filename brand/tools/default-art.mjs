#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Keeps brand/allow/default-art.json: finished pictures of the default brand that are not in brand/aiworkdeck itself
// (icon sizes, store and launcher icons of all three repos). check-output and check-source look for all of them.
//
//   node brand/tools/default-art.mjs <name>=<picture>...    adds pictures; <name> says where the picture is used

import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { KIT_DIR } from './lib/brand.mjs'
import { distinctPart } from './lib/scan.mjs'

const FILE = path.join(KIT_DIR, 'allow/default-art.json')
const list = JSON.parse(fs.readFileSync(FILE, 'utf8'))
const args = process.argv.slice(2)
if (!args.length || args.some((a) => !a.includes('='))) {
  console.error('usage: node brand/tools/default-art.mjs <name>=<picture>...')
  process.exit(2)
}
for (const arg of args) {
  const [name, file] = [arg.slice(0, arg.indexOf('=')), arg.slice(arg.indexOf('=') + 1)]
  const data = fs.readFileSync(file)
  const sha256 = `sha256:${crypto.createHash('sha256').update(data).digest('hex')}`
  if (list.pictures.some((p) => p.sha256 === sha256)) continue
  list.pictures.push({ name, sha256, part: distinctPart(data)?.toString('base64') ?? null })
}
list.pictures.sort((a, b) => (a.name < b.name ? -1 : 1))
fs.writeFileSync(FILE, `${JSON.stringify(list, null, 1)}\n`)
console.log(`${list.pictures.length} pictures`)
