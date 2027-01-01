// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Changing the pane width must not show a cleared (black) editor canvas before the engine repaints.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
import { keepCanvasPictureOnResize } from '../../src/composables/zetaOfficeCanvasResize.js'

// A worker scope whose canvas behaves like the browser's: assigning a size clears an opaque canvas to black.
// `quirk` is run before the install, to make a browser it cannot be installed in.
function workerScope(theme = 'light', quirk = '') {
  return vm.runInNewContext(`
    var self = globalThis, __awdAppTheme = '${theme}', __awdEditorColours = { lightCanvas: 0xDEE6E1, darkCanvas: 0x101413 }
    var OffscreenCanvas = class {
      constructor(w, h) { this._w = w; this._h = h; this.picture = 'blank' }
      get width() { return this._w }
      set width(v) { this._w = Math.trunc(v); this.picture = 'black' }
      get height() { return this._h }
      set height(v) { this._h = Math.trunc(v); this.picture = 'black' }
      getContext(type) { return this.context ??= type === '2d' ? {} : new WebGLRenderingContext(this) }
    }
    var WebGLRenderingContext = class {
      constructor(canvas) { this.canvas = canvas }
      clear() { this.canvas.picture = 'cleared' }
      drawArrays() { this.canvas.picture = 'page at ' + this.canvas._w + 'x' + this.canvas._h }
      drawElements() { this.drawArrays() }
      texImage2D() {}
      texSubImage2D(...args) { this.uploaded = args }
    }
    ;${quirk}
    ;(${keepCanvasPictureOnResize})(globalThis)
    globalThis`)
}
function drawn() {
  const scope = workerScope()
  const canvas = new scope.OffscreenCanvas(1500, 1242)
  const gl = canvas.getContext('webgl')
  gl.drawArrays()
  assert.equal(canvas.picture, 'page at 1500x1242')
  return { scope, canvas, gl }
}

test('the last picture stays up through any number of resizes until the next draw', () => {
  const { canvas, gl } = drawn()
  for (const width of [1390, 1280, 1178]) {
    canvas.width = width
    canvas.height = 1250
    assert.equal(canvas.picture, 'page at 1500x1242')
    assert.deepEqual([canvas.width, canvas.height], [width, 1250], 'the engine reads back the size it set')
  }
  gl.clear()
  gl.drawArrays()
  assert.equal(canvas.picture, 'page at 1178x1250')
})

test('assigning the size it already has does not blank the canvas either', () => {
  const { canvas } = drawn()
  canvas.width = 1500
  canvas.height = 1242
  assert.equal(canvas.picture, 'page at 1500x1242')
})

// Qt's picture is BGRA; painted pixels are opaque, the strip a wider pane exposes is still all zero.
const PAPER = 0xffffffff
function upload(gl, w, h, pixels) {
  const heap = new Uint8Array(16 + w * h * 4)
  const view = new Uint32Array(heap.buffer, 16, w * h)
  view.set(pixels)
  gl.texSubImage2D(3553, 0, 0, 0, w, h, 6408, 5121, heap.subarray(16))
  const data = gl.uploaded[8]
  return { own: view, sent: [...new Uint32Array(data.buffer, data.byteOffset, w * h)], copied: data.buffer !== heap.buffer }
}
function widened(theme) {
  const scope = workerScope(theme)
  const canvas = new scope.OffscreenCanvas(2, 1)
  const gl = canvas.getContext('webgl')
  canvas.width = 4
  gl.clear()
  gl.texImage2D(3553, 0, 6408, 4, 1, 0, 6408, 5121, null)
  return { scope, gl }
}

test('the strip a wider pane exposes shows the workspace colour, not black, until it is painted', () => {
  for (const [theme, colour] of [['light', 0xffdee6e1], ['dark', 0xff101413]]) {
    const { gl } = widened(theme)
    const { own, sent } = upload(gl, 4, 1, [PAPER, 0xff000000, 0, 0])
    assert.deepEqual(sent, [PAPER, 0xff000000, colour, colour], 'black text stays black')
    assert.deepEqual([...own], [PAPER, 0xff000000, 0, 0], 'the engine memory is not touched')
  }
})

test('a theme switched after boot is followed', () => {
  const { scope, gl } = widened('light')
  scope.__awdAppTheme = 'dark'
  assert.equal(upload(gl, 4, 1, [PAPER, 0, 0, 0]).sent[3], 0xff101413)
  const worker = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
  assert.match(worker, /appThemeMode = mode;\s*self\.__awdAppTheme = mode;/)
})

test('once the whole pane is painted, uploads go straight through', () => {
  const { gl } = widened()
  // Qt first sends an opaque RGBA copy (unpainted = opaque black), then the real picture.
  assert.equal(upload(gl, 4, 1, [PAPER, PAPER, PAPER, 0xff000000]).copied, false)
  assert.equal(upload(gl, 4, 1, [PAPER, PAPER, PAPER, 0]).copied, true)
  assert.equal(upload(gl, 4, 1, [PAPER, PAPER, PAPER, PAPER]).copied, false)
  assert.equal(upload(gl, 4, 1, [PAPER, 0, 0, 0]).copied, false)
})

test('popups smaller than the pane keep their transparent pixels', () => {
  const { gl } = widened()
  gl.texImage2D(3553, 0, 6408, 2, 1, 0, 6408, 5121, null)
  assert.equal(upload(gl, 2, 1, [0, PAPER]).copied, false)
})

// 1199 x 703 at 125 % is 1498.75 x 878.75: the canvas cuts that off, Qt rounds its texture.
test('at a fractional display scale the pane is still recognised, one pixel off either way', () => {
  for (const [w, h] of [[5, 5], [5, 4], [4, 5], [4, 4], [3, 3]]) {
    const scope = workerScope()
    const canvas = new scope.OffscreenCanvas(2, 2)
    const gl = canvas.getContext('webgl')
    canvas.width = 4.75
    canvas.height = 4.75
    gl.clear()
    assert.deepEqual([canvas.width, canvas.height], [4, 4])
    gl.texImage2D(3553, 0, 6408, w, h, 0, 6408, 5121, null)
    const pixels = Array(w * h).fill(PAPER)
    pixels[w - 1] = 0
    assert.equal(upload(gl, w, h, pixels).sent[w - 1], 0xffdee6e1, `${w}x${h}`)
  }
})

test('a popup two pixels smaller, or matching the pane on one side only, is not taken for the pane', () => {
  for (const [w, h] of [[8, 8], [10, 8], [8, 10], [10, 3], [3, 10]]) {
    const scope = workerScope()
    const canvas = new scope.OffscreenCanvas(5, 5)
    const gl = canvas.getContext('webgl')
    canvas.width = 10
    canvas.height = 10
    gl.clear()
    gl.texImage2D(3553, 0, 6408, w, h, 0, 6408, 5121, null)
    assert.equal(upload(gl, w, h, Array(w * h).fill(0)).copied, false, `${w}x${h}, pane not armed`)
    gl.texImage2D(3553, 0, 6408, 10, 10, 0, 6408, 5121, null)
    assert.equal(upload(gl, w, h, Array(w * h).fill(0)).copied, false, `${w}x${h}, pane armed`)
  }
})

test('a pane that never gets fully painted is given up after a few uploads, until the next resize', () => {
  const { gl } = widened()
  const copied = () => Array.from({ length: 12 }, () => upload(gl, 4, 1, [PAPER, 0, 0, 0]).copied)
  const expected = Array.from({ length: 12 }, (_, i) => i < 8)
  assert.deepEqual(copied(), expected)
  gl.texImage2D(3553, 0, 6408, 4, 1, 0, 6408, 5121, null)
  assert.deepEqual(copied(), expected)
})

test('where it cannot be installed, the browser is left exactly as it was', () => {
  const members = `() => [OffscreenCanvas, WebGLRenderingContext].flatMap((type) =>
    Object.values(Object.getOwnPropertyDescriptors(type.prototype)).flatMap((d) => [d.value, d.get, d.set]))`
  for (const quirk of [
    "Object.defineProperty(OffscreenCanvas.prototype, 'width', { configurable: false })",
    "Object.defineProperty(OffscreenCanvas.prototype, 'height', { configurable: false })",
    'delete OffscreenCanvas.prototype.height',
    'delete OffscreenCanvas.prototype.getContext',
    'Object.freeze(OffscreenCanvas.prototype)',
    'Object.freeze(WebGLRenderingContext.prototype)',
    "Object.defineProperty(WebGLRenderingContext.prototype, 'drawArrays', { writable: false })",
    'delete WebGLRenderingContext.prototype.texSubImage2D',
  ]) {
    const scope = workerScope('light', `${quirk}; var members = ${members}; var before = members()`)
    const after = scope.members()
    assert.equal(after.length, scope.before.length, quirk)
    assert.ok(after.every((member, i) => member === scope.before[i]), quirk)
    const canvas = new scope.OffscreenCanvas(300, 150)
    canvas.width = 800
    assert.equal(canvas._w, 800, quirk)
  }
})

test('canvases without a WebGL context are resized at once', () => {
  const { scope } = drawn()
  const canvas = new scope.OffscreenCanvas(300, 150)
  canvas.width = 1500
  assert.equal(canvas._w, 1500)
  canvas.getContext('2d')
  canvas.width = 800
  assert.equal(canvas._w, 800)
})

test('a browser without OffscreenCanvas or WebGL is left alone', () => {
  assert.doesNotThrow(() => keepCanvasPictureOnResize({}))
})

test('the engine workers install it before the engine script runs', () => {
  const boot = fs.readFileSync(new URL('../../src/composables/zetaOfficeBoot.js', import.meta.url), 'utf8')
  const bootstrap = boot.slice(boot.indexOf('Module.mainScriptUrlOrBlob = new Blob('), boot.indexOf("soffice.js');\"]"))
  assert.ok(bootstrap.includes('keepCanvasPictureOnResize'), 'missing from the worker bootstrap')
  assert.ok(bootstrap.indexOf('keepCanvasPictureOnResize') < bootstrap.indexOf('importScripts('))
  assert.match(bootstrap, /'try\{\(' \+ keepCanvasPictureOnResize \+ '\)\(self\);\}catch\(e\)\{\}'/, 'must not stop the engine from loading')
})
