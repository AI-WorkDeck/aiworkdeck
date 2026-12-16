// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A per-pane, source/origin-bound text-only bridge. Never relay backend URLs or host commands.
export function createDesktopDiffFrame(container, { url, source, target, side, lang, title, onChange, onError }) {
  const address = new URL(url)
  if (address.protocol !== 'http:' || address.hostname !== '127.0.0.1' ||
      address.pathname !== '/monaco-diff/index.html' || address.search || address.hash) throw new Error('Invalid comparison canvas')
  const frame = document.createElement('iframe')
  frame.title = title
  frame.setAttribute('sandbox', 'allow-scripts allow-same-origin')
  frame.style.cssText = 'width:100%;height:100%;border:0;display:block'
  let id, revision = 0, ready = false, disposed = false, dirty = false, timer
  let values = { source, target, side, lang }
  let resolveReady, rejectReady
  const started = new Promise((resolve, reject) => { resolveReady = resolve; rejectReady = reject })
  const post = data => frame.contentWindow?.postMessage({ id, revision, ...data }, address.origin)
  function loaded() {
    if (disposed) return
    ready = false; dirty = false; id = crypto.randomUUID(); revision++
    clearTimeout(timer)
    timer = setTimeout(() => { rejectReady(new Error('Comparison canvas unavailable')); onError() }, 15000)
    post({ type: 'init', ...values })
  }
  function message(event) {
    const data = event.data
    if (disposed || event.source !== frame.contentWindow || event.origin !== address.origin || !data ||
        Array.isArray(data) || data.id !== id || data.revision !== revision) return
    if (data.type === 'ready' && Object.keys(data).every(k => ['type','id','revision'].includes(k))) {
      ready = true; clearTimeout(timer); resolveReady()
      if (dirty) { dirty = false; revision++; post({ type: 'update', ...values }) }
    } else if (data.type === 'result' && Object.keys(data).every(k => ['type','id','revision','count'].includes(k)) &&
        Number.isSafeInteger(data.count) && data.count >= 0 && data.count <= 2147483647) onChange(data.count)
    else if (data.type === 'error' && Object.keys(data).every(k => ['type','id','revision'].includes(k))) {
      clearTimeout(timer); rejectReady(new Error('Comparison canvas unavailable')); onError()
    }
  }
  window.addEventListener('message', message); frame.addEventListener('load', loaded)
  frame.src = address.href; container.appendChild(frame)
  return {
    started,
    update(next) { if (disposed) return; values = { ...values, ...next }; if (ready) { revision++; post({ type: 'update', ...values }) } else dirty = true },
    navigate(index) { if (!disposed && ready && Number.isSafeInteger(index) && index >= 0) post({ type: 'navigate', index }) },
    dispose() {
      if (disposed) return
      disposed = true; clearTimeout(timer)
      window.removeEventListener('message', message); frame.removeEventListener('load', loaded); frame.remove()
      resolveReady()
      values = null
    }
  }
}
