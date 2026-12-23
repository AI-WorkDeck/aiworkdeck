#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Makes the smaller sizes of a brand's PNG pictures. Plain Node, no image tools needed.
//   node brand/tools/icons.mjs <picture.png> <output folder> <size>...    writes <folder>/<name>-<size>.png
import fs from 'node:fs'
import path from 'node:path'
import zlib from 'node:zlib'
import { fileURLToPath } from 'node:url'

const SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])
const CHANNELS = { 0: 1, 2: 3, 3: 1, 4: 2, 6: 4 } // PNG colour type -> values per pixel

/** Reads a PNG as { width, height, data }, data being 8-bit RGBA. */
export function readPng(file) {
  const buf = fs.readFileSync(file)
  const fail = (why) => { throw new Error(`${file}: ${why}. Save it as a normal PNG without interlacing.`) }
  if (!buf.subarray(0, 8).equals(SIGNATURE)) fail('this is not a PNG')
  let header, palette, transparency
  const parts = []
  for (let at = 8; at + 8 <= buf.length;) {
    const length = buf.readUInt32BE(at)
    const type = buf.toString('latin1', at + 4, at + 8)
    const body = buf.subarray(at + 8, at + 8 + length)
    if (type === 'IHDR') header = body
    else if (type === 'PLTE') palette = body
    else if (type === 'tRNS') transparency = body
    else if (type === 'IDAT') parts.push(body)
    at += length + 12
  }
  if (!header || !parts.length) fail('the file is damaged')
  const [width, height] = [header.readUInt32BE(0), header.readUInt32BE(4)]
  const [depth, colour, , , interlace] = header.subarray(8)
  if (interlace) fail('it is interlaced')
  const n = CHANNELS[colour]
  const raw = zlib.inflateSync(Buffer.concat(parts))
  const stride = Math.ceil(width * n * depth / 8)
  const back = Math.max(1, n * depth / 8) // bytes to the same value of the pixel before
  if (raw.length < (stride + 1) * height) fail('the file is damaged')
  const px = Buffer.alloc(stride * height)
  for (let y = 0; y < height; y++) {
    const filter = raw[y * (stride + 1)]
    for (let x = 0; x < stride; x++) {
      const at = y * stride + x
      const a = x >= back ? px[at - back] : 0
      const b = y ? px[at - stride] : 0
      const c = x >= back && y ? px[at - stride - back] : 0
      px[at] = raw[y * (stride + 1) + 1 + x] + [0, a, b, (a + b) >> 1, paeth(a, b, c)][filter]
    }
  }
  // The k-th value of a row as stored, 0 to 2^depth - 1
  const value = (y, k) => {
    if (depth === 16) return px.readUInt16BE(y * stride + k * 2)
    if (depth === 8) return px[y * stride + k]
    return (px[y * stride + (k * depth >> 3)] >> (8 - depth - (k * depth) % 8)) & ((1 << depth) - 1)
  }
  const to8 = (v) => Math.round(v * 255 / (2 ** depth - 1))
  const data = Buffer.alloc(width * height * 4)
  for (let i = 0; i < width * height; i++) {
    const p = Array.from({ length: n }, (_, k) => value(Math.floor(i / width), (i % width) * n + k))
    const seeThrough = transparency && colour !== 3 && p.every((v, k) => transparency.readUInt16BE(k * 2) === v)
    if (colour === 3) data.set([...palette.subarray(p[0] * 3, p[0] * 3 + 3), transparency && p[0] < transparency.length ? transparency[p[0]] : 255], i * 4)
    else if (colour === 0 || colour === 4) data.set([to8(p[0]), to8(p[0]), to8(p[0]), colour === 4 ? to8(p[1]) : seeThrough ? 0 : 255], i * 4)
    else data.set([to8(p[0]), to8(p[1]), to8(p[2]), colour === 6 ? to8(p[3]) : seeThrough ? 0 : 255], i * 4)
  }
  return { width, height, data }
}

function paeth(a, b, c) {
  const [pa, pb, pc] = [Math.abs(b - c), Math.abs(a - c), Math.abs(a + b - 2 * c)]
  return pa <= pb && pa <= pc ? a : pb <= pc ? b : c
}

/** RGBA pixels as a PNG file. */
export function writePng({ width, height, data }) {
  const header = Buffer.alloc(13)
  header.writeUInt32BE(width, 0)
  header.writeUInt32BE(height, 4)
  header.set([8, 6, 0, 0, 0], 8)
  const raw = Buffer.alloc((width * 4 + 1) * height)
  for (let y = 0; y < height; y++) data.copy(raw, y * (width * 4 + 1) + 1, y * width * 4, (y + 1) * width * 4)
  const chunk = (type, body) => {
    const out = Buffer.alloc(body.length + 12)
    out.writeUInt32BE(body.length, 0)
    out.write(type, 4, 'latin1')
    body.copy(out, 8)
    out.writeUInt32BE(crc32(out.subarray(4, body.length + 8)), body.length + 8)
    return out
  }
  return Buffer.concat([SIGNATURE, chunk('IHDR', header), chunk('IDAT', zlib.deflateSync(raw, { level: 9 })), chunk('IEND', Buffer.alloc(0))])
}

const CRC = Array.from({ length: 256 }, (_, n) => { for (let k = 0; k < 8; k++) n = n & 1 ? 0xedb88320 ^ (n >>> 1) : n >>> 1; return n >>> 0 })
function crc32(buf) {
  let c = 0xffffffff
  for (const byte of buf) c = CRC[(c ^ byte) & 255] ^ (c >>> 8)
  return (c ^ 0xffffffff) >>> 0
}

/** The picture as a square PNG of `size` pixels. Every new pixel is the average of the area it covers. */
export function resizePng(file, size) {
  const src = readPng(file)
  if (src.width !== src.height) throw new Error(`${file}: icons must be square, this picture is ${src.width}x${src.height}`)
  if (!Number.isInteger(size) || size < 1 || size > src.width) throw new Error(`${file}: cannot make ${size} px from a picture of ${src.width} px; supply a larger one`)
  const step = src.width / size
  // Which source pixels a new pixel covers along one axis, and how much of each
  const spans = Array.from({ length: size }, (_, i) => {
    const [from, to] = [i * step, (i + 1) * step]
    const list = []
    for (let p = Math.floor(from); p < Math.min(Math.ceil(to), src.width); p++) list.push([p, Math.min(p + 1, to) - Math.max(p, from)])
    return list
  })
  const data = Buffer.alloc(size * size * 4)
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      let [r, g, b, a] = [0, 0, 0, 0]
      for (const [sy, wy] of spans[y]) {
        for (const [sx, wx] of spans[x]) {
          const at = (sy * src.width + sx) * 4
          const alpha = src.data[at + 3] * wx * wy // transparent pixels must not add their colour
          r += src.data[at] * alpha
          g += src.data[at + 1] * alpha
          b += src.data[at + 2] * alpha
          a += alpha
        }
      }
      if (a) data.set([r / a, g / a, b / a, a / (step * step)].map(Math.round), (y * size + x) * 4)
    }
  }
  return writePng({ width: size, height: size, data })
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [file, out, ...sizes] = process.argv.slice(2)
  if (!file || !out || !sizes.length) {
    console.error('usage: node brand/tools/icons.mjs <picture.png> <output folder> <size>...')
    process.exit(2)
  }
  try {
    fs.mkdirSync(out, { recursive: true })
    for (const size of sizes) {
      const target = path.join(out, `${path.basename(file, '.png')}-${size}.png`)
      fs.writeFileSync(target, resizePng(file, Number(size)))
      console.log(target)
    }
  } catch (e) {
    console.error(e.message)
    process.exit(1)
  }
}
