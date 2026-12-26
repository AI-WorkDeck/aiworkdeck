// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 owner floor: the host looks for the text typed last in the exported bytes (savedInputCheck.js).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { deflateRawSync } from 'node:zlib'
import { exportHasLatestInput } from '../../src/utils/savedInputCheck.js'
import { storedZip } from '../_lib/stored-zip.mjs'

const slide = (...runs) => storedZip({ 'ppt/slides/slide2.xml': '<p:sld><p:sp><a:p>' + runs.map(r => '<a:r><a:t xml:space="preserve">' + r + '</a:t></a:r>').join('') +
  '</a:p></p:sp><p:sp><a:p><a:fld type="slidenum"><a:t>‹#›</a:t></a:fld></a:p></p:sp></p:sld>' })

test('PPT: every worded text of the slide must be in it (paragraph breaks and spaces do not matter)', async () => {
  const v = { kind: 'impress', slide: 1, texts: ['Hello World\nsecond', '2'] } // '2': a slide number, read as ‹#› in the file
  assert.equal(await exportHasLatestInput(slide('Hello ', 'World'), v), false)
  assert.equal(await exportHasLatestInput(slide('Hello ', 'World', 'second'), v), true)
  assert.equal(await exportHasLatestInput(slide('A &amp; B &lt;c&gt;'), { kind: 'impress', slide: 1, texts: ['A & B <c>'] }), true)
  assert.equal(await exportHasLatestInput(slide('测试'), { kind: 'impress', slide: 1, texts: ['测试版'] }), false)
})

test('PPT: nothing worded to look for, or the slide part missing: no verdict', async () => {
  assert.equal(await exportHasLatestInput(slide('x'), { kind: 'impress', slide: 1, texts: ['12'] }), null)
  assert.equal(await exportHasLatestInput(slide('x'), { kind: 'impress', slide: 5, texts: ['x'] }), null)
  assert.equal(await exportHasLatestInput(new Uint8Array([1, 2, 3]), { kind: 'impress', slide: 1, texts: ['x'] }), null)
  assert.equal(await exportHasLatestInput(slide('x'), null), null)
})

const sheet = (cells, shared) => storedZip({ 'xl/worksheets/sheet1.xml': '<worksheet><sheetData><row r="3">' + cells + '</row></sheetData></worksheet>',
  ...(shared ? { 'xl/sharedStrings.xml': '<sst>' + shared.map(t => '<si><t>' + t + '</t></si>').join('') + '</sst>' } : {}) })

test('Excel: a number, a shared string, an inline string', async () => {
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" s="0" t="n"><v>123</v></c>'), { kind: 'calc', sheet: 0, cell: 'B3', value: 123 }), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" s="0" t="n"><v>12</v></c>'), { kind: 'calc', sheet: 0, cell: 'B3', value: 123 }), false)
  assert.equal(await exportHasLatestInput(sheet('<c r="B30"><v>123</v></c>'), { kind: 'calc', sheet: 0, cell: 'B3', value: 123 }), false, 'B30 is not B3')
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" s="1"/>'), { kind: 'calc', sheet: 0, cell: 'B3', value: 123 }), false)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="s"><v>1</v></c>', ['x', 'abc测试']), { kind: 'calc', sheet: 0, cell: 'B3', text: 'abc测试' }), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="s"><v>0</v></c>', ['x', 'abc测试']), { kind: 'calc', sheet: 0, cell: 'B3', text: 'abc测试' }), false)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="inlineStr"><is><t>a&amp;b</t></is></c>'), { kind: 'calc', sheet: 0, cell: 'B3', text: 'a&b' }), true)
})

test('reads deflated parts, as the engine writes them', async () => {
  const xml = '<p:sld><a:t>Deflated</a:t></p:sld>'
  const data = deflateRawSync(Buffer.from(xml))
  const name = Buffer.from('ppt/slides/slide1.xml')
  const lh = Buffer.alloc(30); lh.writeUInt32LE(0x04034b50, 0); lh.writeUInt16LE(8, 8); lh.writeUInt32LE(data.length, 18); lh.writeUInt32LE(xml.length, 22); lh.writeUInt16LE(name.length, 26)
  const ch = Buffer.alloc(46); ch.writeUInt32LE(0x02014b50, 0); ch.writeUInt16LE(8, 10); ch.writeUInt32LE(data.length, 20); ch.writeUInt32LE(xml.length, 24); ch.writeUInt16LE(name.length, 28); ch.writeUInt32LE(0, 42)
  const cd = Buffer.concat([ch, name])
  const eo = Buffer.alloc(22); eo.writeUInt32LE(0x06054b50, 0); eo.writeUInt16LE(1, 8); eo.writeUInt16LE(1, 10); eo.writeUInt32LE(cd.length, 12); eo.writeUInt32LE(30 + name.length + data.length, 16)
  const bytes = new Uint8Array(Buffer.concat([lh, name, data, cd, eo]))
  assert.equal(await exportHasLatestInput(bytes, { kind: 'impress', slide: 0, texts: ['Deflated'] }), true)
})
