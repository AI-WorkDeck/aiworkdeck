// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { readPng, resizePng, writePng } from '../icons.mjs'
import { DEFAULT_BRAND_DIR, KIT_DIR } from '../lib/brand.mjs'

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-icons-'))
test.after(() => fs.rmSync(tmp, { recursive: true, force: true }))
const file = (name, bytes) => { const f = path.join(tmp, name); fs.writeFileSync(f, bytes); return f }
const pixels = (...rgba) => Buffer.from(rgba.flat())
const [red, blue, clear] = [[255, 0, 0, 255], [0, 0, 255, 255], [0, 255, 0, 0]]

test('every new pixel is the average of its area, and transparent pixels add no colour', () => {
  const src = file('a.png', writePng({ width: 4, height: 4, data: pixels(red, red, blue, blue, red, red, blue, blue, red, clear, clear, clear, clear, clear, clear, clear) }))
  assert.deepEqual([...readPng(file('b.png', resizePng(src, 2))).data], [...red, ...blue, 255, 0, 0, 64, 0, 0, 0, 0])
})

test('a size that does not divide evenly keeps a flat colour flat', () => {
  const src = file('c.png', writePng({ width: 5, height: 5, data: pixels(...Array(25).fill(blue)) }))
  const { width, height, data } = readPng(file('d.png', resizePng(src, 3)))
  assert.deepEqual([width, height, [...data]], [3, 3, Array(9).fill(blue).flat()])
})

test('the pictures of the kit can be read and made small', () => {
  for (const dir of [DEFAULT_BRAND_DIR, path.join(KIT_DIR, 'fixtures/acme'), path.join(KIT_DIR, 'fixtures/onesite')]) {
    for (const size of [16, 80]) {
      const icon = readPng(file('icon.png', resizePng(path.join(dir, 'logo/app-icon-office.png'), size)))
      assert.equal(icon.width, size, dir)
      assert.ok(icon.data.some((v, i) => i % 4 === 3 && v > 0), `${dir}: not empty`)
    }
  }
})

test('a picture that cannot be used is named, with what to do about it', () => {
  const small = file('small.png', writePng({ width: 2, height: 2, data: Buffer.alloc(16) }))
  assert.throws(() => resizePng(small, 16), /small\.png: cannot make 16 px from a picture of 2 px; supply a larger one/)
  assert.throws(() => resizePng(file('wide.png', writePng({ width: 2, height: 1, data: Buffer.alloc(8) })), 1), /must be square, this picture is 2x1/)
  assert.throws(() => resizePng(file('x.png', Buffer.from('GIF89a..')), 1), /not a PNG\. Save it as a normal PNG without interlacing/)
})
