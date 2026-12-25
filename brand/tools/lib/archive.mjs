// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Opens the containers a build can hold. Node only, no dependencies, everything in memory.
//
// openContainer(name, buf) returns
//   null                         not a container
//   { members: [{name, data}] }  its files (data is a Buffer, or a function that returns one)
//   { sealed: 'kind' }           a container this code cannot open; the caller must report it, never skip it
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import zlib from 'node:zlib'

const at = (buf, offset, hex) => buf.length >= offset + hex.length / 2 && buf.toString('hex', offset, offset + hex.length / 2) === hex
const SEALED = [['377abcaf271c', '7z'], ['fd377a585a00', 'xz'], ['425a68', 'bzip2'], ['526172211a07', 'rar'], ['4d534346', 'cab'], ['68737173', 'squashfs'], ['213c617263683e0a64656269616e2d62696e617279', 'deb'], ['edabeedb', 'rpm']]

export function openContainer(name, buf) {
  if (at(buf, 0, '504b0304') || at(buf, 0, '504b0506')) return { members: zip(buf) }
  if (at(buf, 0, '1f8b08')) return { members: [{ name: name.replace(/^.*\//, '').replace(/\.t?gz$/i, '') || 'data', data: zlib.gunzipSync(buf) }] }
  if (at(buf, 257, '7573746172')) return { members: tar(buf) }
  if (/\.asar$/i.test(name)) return { members: asar(buf) }
  if (/\.br$/i.test(name)) return { members: [{ name: name.replace(/^.*\//, '').slice(0, -3), data: zlib.brotliDecompressSync(buf) }] }
  if (at(buf, 0, '28b52ffd')) return zlib.zstdDecompressSync ? { members: [{ name: 'data', data: zlib.zstdDecompressSync(buf) }] } : { sealed: 'zstd' }
  if (at(buf, 0, '25504446')) return { members: pdfStreams(buf) }
  for (const [magic, kind] of SEALED) if (at(buf, 0, magic) && (kind !== 'bzip2' || at(buf, 4, '314159265359'))) return { sealed: kind }
  if (buf.length > 512 && at(buf, buf.length - 512, '6b6f6c79')) return { sealed: 'dmg' }
  if (at(buf, 0, '4d5a')) {
    // An NSIS installer: its header starts on a 512-byte border with 0xDEADBEEF and "NullsoftInst".
    const i = buf.indexOf('\xEF\xBE\xAD\xDENullsoftInst', 0, 'latin1')
    if (i >= 0 && (i - 4) % 512 === 0) return { sealed: 'NSIS installer' }
  }
  // An executable jar or a self-extracting archive: other bytes in front, the directory of the zip at the end.
  if (zipEnd(buf) >= 0) return { members: zip(buf) }
  return null
}

/** Place of the end record of a zip whose directory really is where the record says; -1 when there is none. */
function zipEnd(buf) {
  for (let end = buf.lastIndexOf('PK\x05\x06', buf.length - 22, 'latin1'); end >= 0 && end >= buf.length - 22 - 0xffff; end = end ? buf.lastIndexOf('PK\x05\x06', end - 1, 'latin1') : -1) {
    const count = buf.readUInt16LE(end + 10)
    const directory = end - buf.readUInt32LE(end + 12)
    if (count === 0xffff || (count > 0 && directory >= 0 && at(buf, directory, '504b0102'))) return end
  }
  return -1
}

function zip(buf) {
  let end = buf.length - 22
  while (end >= 0 && !at(buf, end, '504b0506')) end -= 1
  if (end < 0) throw new Error('zip without a central directory')
  let count = buf.readUInt16LE(end + 10)
  let pos = buf.readUInt32LE(end + 16)
  let size = buf.readUInt32LE(end + 12)
  if (count === 0xffff || pos === 0xffffffff) {
    if (!at(buf, end - 20, '504b0607')) throw new Error('zip64 without a locator')
    const end64 = Number(buf.readBigUInt64LE(end - 12))
    count = Number(buf.readBigUInt64LE(end64 + 32))
    size = Number(buf.readBigUInt64LE(end64 + 40))
    pos = Number(buf.readBigUInt64LE(end64 + 48))
    end = end64
  }
  // Bytes in front of the archive (a self-extracting or executable jar) shift every offset.
  const shift = end - size - pos
  pos += shift
  const members = []
  for (let i = 0; i < count; i += 1) {
    if (!at(buf, pos, '504b0102')) throw new Error(`zip entry ${i} is damaged`)
    const flags = buf.readUInt16LE(pos + 8)
    const method = buf.readUInt16LE(pos + 10)
    let packed = buf.readUInt32LE(pos + 20)
    const plain = buf.readUInt32LE(pos + 24)
    const [n, x, c] = [28, 30, 32].map((o) => buf.readUInt16LE(pos + o))
    let local = buf.readUInt32LE(pos + 42)
    const name = buf.toString('utf8', pos + 46, pos + 46 + n)
    for (let e = pos + 46 + n; e < pos + 46 + n + x; e += 4 + buf.readUInt16LE(e + 2)) {
      if (buf.readUInt16LE(e) !== 1) continue
      let f = e + 4
      if (plain === 0xffffffff) f += 8
      if (packed === 0xffffffff) { packed = Number(buf.readBigUInt64LE(f)); f += 8 }
      if (local === 0xffffffff) local = Number(buf.readBigUInt64LE(f))
    }
    pos += 46 + n + x + c
    if (name.endsWith('/')) continue
    local += shift
    members.push({
      name,
      data() {
        if (flags & 1) throw new Error(`${name}: encrypted zip entry`)
        const start = local + 30 + buf.readUInt16LE(local + 26) + buf.readUInt16LE(local + 28)
        const raw = buf.subarray(start, start + packed)
        if (method === 0) return raw
        if (method === 8) return zlib.inflateRawSync(raw)
        throw new Error(`${name}: zip method ${method} is not supported`)
      },
    })
  }
  return members
}

function tar(buf) {
  const members = []
  const text = (o, n) => buf.toString('utf8', o, o + n).replace(/\0.*$/s, '')
  let longName = null
  for (let pos = 0; pos + 512 <= buf.length && buf[pos] !== 0;) {
    const size = buf[pos + 124] & 0x80 ? Number(buf.readBigUInt64BE(pos + 128)) : parseInt(text(pos + 124, 12).trim() || '0', 8)
    const type = String.fromCharCode(buf[pos + 156])
    const data = buf.subarray(pos + 512, pos + 512 + size)
    const prefix = text(pos + 345, 155)
    const name = longName || (prefix ? `${prefix}/` : '') + text(pos, 100)
    longName = null
    if (type === 'L') longName = data.toString('utf8').replace(/\0.*$/s, '')
    else if (type === 'x') longName = /\d+ path=(.*)\n/.exec(data.toString('utf8'))?.[1] || null
    else if (type === '0' || type === '\0') members.push({ name, data })
    pos += 512 + Math.ceil(size / 512) * 512
  }
  return members
}

function asar(buf) {
  const base = 8 + buf.readUInt32LE(4)
  const header = JSON.parse(buf.toString('utf8', 16, 16 + buf.readUInt32LE(12)))
  const members = []
  const walk = (node, prefix) => {
    for (const [name, e] of Object.entries(node.files)) {
      if (e.files) walk(e, `${prefix}${name}/`)
      else if (e.link === undefined && !e.unpacked) members.push({ name: prefix + name, data: buf.subarray(base + Number(e.offset), base + Number(e.offset) + e.size) })
    }
  }
  walk(header, '')
  return members
}

/** The Flate streams of a PDF that hold text or objects. The raw file is searched as well. */
function pdfStreams(buf) {
  const members = []
  for (let pos = 0; (pos = buf.indexOf('stream', pos)) >= 0; pos += 6) {
    if (buf.toString('latin1', pos - 3, pos) === 'end') continue
    const start = pos + 6 + (buf[pos + 6] === 13 ? 2 : 1)
    const end = buf.indexOf('endstream', start)
    if (end < 0) break
    if ((buf[start] & 0x0f) === 8) {
      try { members.push({ name: `stream@${pos}`, data: zlib.inflateSync(buf.subarray(start, end), { finishFlush: zlib.constants.Z_SYNC_FLUSH }) }) } catch { /* not Flate; the raw bytes are searched */ }
    }
    pos = end
  }
  return members
}

let sevenZip
/** The 7-Zip program of this computer, or null. */
export function find7z(candidates = ['7zz', '7z', '7za', 'C:\\Program Files\\7-Zip\\7z.exe']) {
  return candidates.find((name) => !spawnSync(name, ['i'], { stdio: 'ignore' }).error) || null
}

/**
 * Unpacks a sealed container with 7-Zip into a temporary folder. Returns { members, close }, or { problem } when that
 * did not work: 7-Zip is not there, or it reports anything else than complete success.
 */
export function unpackSealed(buf, program = (sevenZip ??= find7z())) {
  if (!program) return { problem: '7-Zip is not installed' }
  const dir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'brand-unpack-')))
  const close = () => fs.rmSync(dir, { recursive: true, force: true })
  try {
    const packed = path.join(dir, 'container')
    const out = path.join(dir, 'out')
    fs.writeFileSync(packed, buf)
    const run = spawnSync(program, ['x', '-y', '-p-', `-o${out}`, packed], { encoding: 'utf8', maxBuffer: 1 << 28 })
    fs.rmSync(packed)
    if (run.status !== 0) { close(); return { problem: `7-Zip cannot unpack it (${(run.stderr || run.error?.message || `code ${run.status}`).trim().split('\n').pop()})` } }
    const members = []
    const visit = (abs, rel) => {
      const stat = fs.lstatSync(abs)
      if (stat.isSymbolicLink()) members.push({ name: rel, data: Buffer.from(fs.readlinkSync(abs)) })
      else if (stat.isDirectory()) for (const name of fs.readdirSync(abs).sort()) visit(path.join(abs, name), rel ? `${rel}/${name}` : name)
      else if (stat.isFile()) members.push({ name: rel, data: () => fs.readFileSync(abs) })
    }
    if (fs.existsSync(out)) visit(out, '')
    if (!members.length) { close(); return { problem: '7-Zip found no files in it' } }
    return { members, close }
  } catch (e) { close(); throw e }
}
