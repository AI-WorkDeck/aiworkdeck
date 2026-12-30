// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Changing the pane width must not show a cleared (black) editor canvas before the engine repaints.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
import { keepCanvasPictureOnResize } from '../../src/composables/zetaOfficeCanvasResize.js'

// A worker scope whose canvas behaves like the browser's: assigning a size clears an opaque canvas to black.
function workerScope(theme = 'light') {
  return vm.runInNewContext(`
    var self = globalThis, __awdAppTheme = '${theme}', __awdEditorColours = { lightCanvas: 0xDEE6E1, darkCanvas: 0x101413 }
    var OffscreenCanvas = class {
      constructor(w, h) { this._w = w; this._h = h; this.picture = 'blank' }
      get width() { return this._w }
      set width(v) { this._w = v; this.picture = 'black' }
      get height() { return this._h }
      set height(v) { this._h = v; this.picture = 'black' }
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
})
