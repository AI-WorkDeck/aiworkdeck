// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Keep the last picture on the editor canvas until the engine has drawn the next one.
//
// Qt draws the editor through an opaque WebGL context on an OffscreenCanvas. Assigning the canvas
// width or height clears it to solid black at once, but Qt repaints in a later task; while the pane
// keeps changing size the repaint keeps being pushed back, so the whole document area stayed black
// for tens to hundreds of milliseconds. Here a new size is only noted, and is applied right before
// the next draw, in the same task, so a cleared canvas is never presented.
//
// The first picture Qt then uploads is only the old one on a bigger surface: LibreOffice paints the
// newly exposed strip a moment later, and until then its pixels are all zero, i.e. black. Those get
// the workspace colour in a copy of the upload. Painted pixels always have alpha 255.
//
// This function is stringified into the engine worker bootstrap: it must not close over anything.
export function keepCanvasPictureOnResize(scope) {
  const canvasProto = scope.OffscreenCanvas && scope.OffscreenCanvas.prototype
  const glTypes = [scope.WebGLRenderingContext, scope.WebGL2RenderingContext].filter(Boolean)
  if (!canvasProto || !glTypes.length) return
  // All or nothing: a size that is noted but never applied would be worse than the black flash.
  const replaceable = (target, name) => {
    const own = Object.getOwnPropertyDescriptor(target, name)
    return own?.configurable && (own.get && own.set || own.writable && typeof own.value === 'function')
  }
  if (!['width', 'height', 'getContext'].every((name) => replaceable(canvasProto, name))
    || !glTypes.every(({ prototype }) => ['texImage2D', 'texSubImage2D', 'clear', 'drawArrays', 'drawElements']
      .every((name) => replaceable(prototype, name)))) return
  const real = {
    width: Object.getOwnPropertyDescriptor(canvasProto, 'width'),
    height: Object.getOwnPropertyDescriptor(canvasProto, 'height'),
  }
  const waiting = new WeakMap() // WebGL canvas -> sizes not applied yet
  const getContext = canvasProto.getContext
  canvasProto.getContext = function (type, ...rest) {
    const context = getContext.call(this, type, ...rest)
    if (context && /webgl/.test(type) && !waiting.has(this)) waiting.set(this, {})
    return context
  }
  for (const side of ['width', 'height']) {
    Object.defineProperty(canvasProto, side, {
      ...real[side],
      get() {
        const sizes = waiting.get(this)
        return sizes && side in sizes ? sizes[side] : real[side].get.call(this)
      },
      set(value) {
        const sizes = waiting.get(this)
        if (sizes) sizes[side] = value
        else real[side].set.call(this, value)
      },
    })
  }
  const apply = (canvas) => {
    const sizes = waiting.get(canvas)
    if (!sizes) return
    for (const side of ['width', 'height']) {
      if (!(side in sizes)) continue
      const value = sizes[side]
      delete sizes[side]
      if (value !== real[side].get.call(canvas)) real[side].set.call(canvas, value)
    }
  }
  // Canvas -> what its new surface still gets checked for. `painted`: fully painted uploads to see
  // before it is done; two, because Qt uploads a new surface twice, first as an opaque RGBA copy it
  // then overwrites. `fills`: uploads to fill at most, so a surface that never gets fully painted
  // does not have every frame scanned.
  const unpainted = new WeakMap()
  // At a fractional display scale the canvas cuts its size off where Qt rounds: 1498 against 1499.
  const coversCanvas = (canvas, w, h) => waiting.has(canvas)
    && Math.abs(w - real.width.get.call(canvas)) <= 1 && Math.abs(h - real.height.get.call(canvas)) <= 1
  // Returns a filled copy, or null when every pixel is painted.
  const fillUnpainted = (data, count) => {
    const source = new Uint32Array(data.buffer, data.byteOffset, count)
    const first = source.indexOf(0)
    if (first < 0) return null
    const copy = new Uint32Array(count)
    copy.set(source)
    const colours = scope.__awdEditorColours || {}
    const canvasColour = scope.__awdAppTheme === 'dark' ? colours.darkCanvas : colours.lightCanvas
    const pixel = (0xff000000 | canvasColour) >>> 0 // Qt uploads BGRA, so this is 0xAARRGGBB
    for (let i = first; i < count; i++) if (copy[i] === 0) copy[i] = pixel
    return new Uint8Array(copy.buffer)
  }
  for (const { prototype } of glTypes) {
    const { texImage2D, texSubImage2D } = prototype
    prototype.texImage2D = function (...args) {
      // Qt allocates a window's texture without data whenever the window changes size.
      if (args.length === 9 && !args[8] && coversCanvas(this.canvas, args[3], args[4])) {
        unpainted.set(this.canvas, { painted: 2, fills: 8 })
      }
      return texImage2D.apply(this, args)
    }
    prototype.texSubImage2D = function (...args) {
      const [, , x, y, w, h, , , data, offset = 0] = args
      if (unpainted.has(this.canvas) && !x && !y && coversCanvas(this.canvas, w, h)
        && data?.BYTES_PER_ELEMENT === 1 && (data.byteOffset + offset) % 4 === 0 && data.length - offset >= w * h * 4) {
        const filled = fillUnpainted(offset ? data.subarray(offset) : data, w * h)
        const left = unpainted.get(this.canvas)
        if (!--left[filled ? 'fills' : 'painted']) unpainted.delete(this.canvas)
        if (filled) return texSubImage2D.call(this, ...args.slice(0, 8), filled)
      }
      return texSubImage2D.apply(this, args)
    }
    for (const name of ['clear', 'drawArrays', 'drawElements']) {
      const draw = prototype[name]
      prototype[name] = function (...args) {
        apply(this.canvas)
        return draw.apply(this, args)
      }
    }
  }
}
