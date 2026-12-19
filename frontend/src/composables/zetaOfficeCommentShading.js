// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Comment range shading (dev-board#2199). The product hides Writer's own comment
// windows, and Writer only shades a comment's text from those windows, so no
// range was ever shaded. The r14+ engine reports each ranged comment's line
// rectangles (twips) through the worker's get_comment_shading; this page draws
// them as a non-interactive layer over the canvas.
//
// Same twips -> pixel mapping as the hover card (hoverViewportMetrics). On an
// engine without the rects (r12/r13) or a non-Writer document the layer stays
// empty and stops asking until another document loads in this page.

import { hoverViewportMetrics } from './zetaOfficeReviewHover.js'

// Visible rectangles in client pixels for the given comments; rects outside the
// viewport are dropped (the layer clips the rest).
export function commentShadingBoxes(comments, metrics, view) {
  if (!metrics || !Array.isArray(comments)) return []
  const boxes = []
  for (const c of comments) {
    for (const [x, y, w, h] of c.rects || []) {
      if (!(w > 0 && h > 0) || x + w < view.left || x > view.right || y + h < view.top || y > view.bottom) continue
      boxes.push({
        id: c.id,
        left: metrics.originX + (x - metrics.viewLeft) * metrics.scale,
        top: metrics.originY + (y - metrics.viewTop) * metrics.scale,
        width: w * metrics.scale,
        height: h * metrics.scale,
      })
    }
  }
  return boxes
}

// Commands that move the page under the layer without editing: redraw after them.
const VIEW_ACTIONS = new Set(['set_zoom', 'set_revision_view', 'set_review_balloons', 'set_view_options'])

export function attachCommentShading({ canvas, execute }) {
  const doc = canvas.ownerDocument, win = doc.defaultView
  let disposed = false, unsupported = false, suspended = 0, timer = 0, inFlight = false, again = false, wanted = false, editPending = false
  const layer = doc.createElement('div'); layer.className = 'awd-comment-shading'
  const style = doc.createElement('style'); style.textContent = `
    .awd-comment-shading { position:fixed;z-index:1;pointer-events:none;overflow:hidden;mix-blend-mode:multiply; }
    .awd-comment-shading > div { position:absolute;background:var(--awd-gold);opacity:.45; }
    html.theme-dark .awd-comment-shading { mix-blend-mode:screen; }
    html.theme-dark .awd-comment-shading > div { opacity:.22; }
  `
  doc.head.append(style); doc.body.append(layer)

  function clear() { layer.replaceChildren() }
  async function refresh() {
    if (disposed || unsupported) return
    if (suspended) { wanted = true; return }
    if (inFlight) { again = true; return }
    inFlight = true
    try {
      const data = await execute('get_comment_shading', {})
      if (disposed) return
      if (data?.success && (data.available === false || data.supported === false)) { unsupported = true; clear(); return }
      if (!data?.success || suspended) { clear(); return }
      const rect = canvas.getBoundingClientRect()
      const metrics = hoverViewportMetrics(rect, data.view)
      if (!metrics) { clear(); return }
      const vp = data.view.viewport
      Object.assign(layer.style, {
        left: metrics.originX + 'px', top: metrics.originY + 'px',
        width: vp.width * metrics.nativeScale + 'px', height: vp.height * metrics.nativeScale + 'px',
      })
      layer.replaceChildren(...commentShadingBoxes(data.comments, metrics, data.view).map(b => {
        const el = doc.createElement('div')
        el.style.left = b.left - metrics.originX + 'px'; el.style.top = b.top - metrics.originY + 'px'
        el.style.width = b.width + 'px'; el.style.height = b.height + 'px'
        return el
      }))
    } catch { clear() /* Shading never interrupts editing. */ }
    finally {
      inFlight = false
      if (again && !disposed) { again = false; refresh() }
    }
  }
  function schedule(ms) {
    if (disposed || unsupported) return
    clearTimeout(timer)
    timer = setTimeout(() => { timer = 0; editPending = false; refresh() }, ms)
  }
  // Scrolling and zoom move the page under the layer: hide until it settles.
  function onMove() { clear(); schedule(40) }
  const onSettle = () => schedule(40)
  canvas.addEventListener('wheel', onMove, { passive: true })
  canvas.addEventListener('pointerup', onSettle)
  win.addEventListener('resize', onMove)
  function destroy() {
    disposed = true; clearTimeout(timer)
    canvas.removeEventListener('wheel', onMove); canvas.removeEventListener('pointerup', onSettle)
    win.removeEventListener('resize', onMove)
    layer.remove(); style.remove()
  }
  schedule(0)
  return {
    // An edit waits for the typing pause: the caret move each key also reports must not shorten it
    // (the edit is what makes the worker read the geometry again).
    documentChanged() { editPending = true; schedule(300) },
    cursorMoved() { if (!(editPending && timer)) schedule(40) },
    // Zoom, revision view or balloon changes move the text without an edit.
    viewChanged() { clear(); schedule(40) },
    // Same document-change set as the balloons: a new document may support shading.
    suspend(action) {
      suspended++
      if (['load_document', 'compare_document', 'build_comparison_document', 'build_merge_draft'].includes(action)) {
        unsupported = false; wanted = true; clear()
      } else if (VIEW_ACTIONS.has(action)) { wanted = true; clear() }
    },
    resume() {
      suspended = Math.max(0, suspended - 1)
      if (!suspended && wanted) { wanted = false; schedule(0) }
    },
    destroy,
  }
}
