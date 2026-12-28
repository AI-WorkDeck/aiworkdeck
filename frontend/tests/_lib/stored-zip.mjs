// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A minimal zip (every entry STORED, CRC left 0: the readers under test do not check it) for package-reading tests.
export function storedZip(files) {
  const enc = new TextEncoder()
  const locals = [], centrals = []
  let offset = 0
  for (const [name, text] of Object.entries(files)) {
    const n = enc.encode(name), d = enc.encode(text)
    const lh = new Uint8Array(30 + n.length); const lv = new DataView(lh.buffer)
    lv.setUint32(0, 0x04034b50, true); lv.setUint16(4, 20, true); lv.setUint32(18, d.length, true); lv.setUint32(22, d.length, true); lv.setUint16(26, n.length, true)
    lh.set(n, 30)
    const ch = new Uint8Array(46 + n.length); const cv = new DataView(ch.buffer)
    cv.setUint32(0, 0x02014b50, true); cv.setUint16(4, 20, true); cv.setUint16(6, 20, true); cv.setUint32(20, d.length, true); cv.setUint32(24, d.length, true)
    cv.setUint16(28, n.length, true); cv.setUint32(42, offset, true); ch.set(n, 46)
    locals.push(lh, d); centrals.push(ch); offset += lh.length + d.length
  }
  const cdSize = centrals.reduce((a, c) => a + c.length, 0)
  const eocd = new Uint8Array(22); const ev = new DataView(eocd.buffer)
  ev.setUint32(0, 0x06054b50, true); ev.setUint16(8, centrals.length, true); ev.setUint16(10, centrals.length, true)
  ev.setUint32(12, cdSize, true); ev.setUint32(16, offset, true)
  const parts = [...locals, ...centrals, eocd]
  const out = new Uint8Array(parts.reduce((a, p) => a + p.length, 0))
  let o = 0; for (const p of parts) { out.set(p, o); o += p.length }
  return out
}
