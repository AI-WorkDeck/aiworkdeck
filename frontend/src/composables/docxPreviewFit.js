// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// docx-preview 画出来的页面是原大，窗格比纸窄时左边会被切掉。这里照编辑引擎的「适合页宽」收一次：
// 只缩不放，窗格变宽变窄时跟着变，引擎接手时版面大小不跳。

const PAGE_GAP = 40 // 纸两边一共留的空；611px 宽的窗格算出来是 70%，和引擎实测一致
const TAB_STOPS_MS = 500 // docx-preview refreshTabStops 的延时

const watched = new WeakSet()

export function pageScale(hostWidth, pageWidth) {
  if (!(hostWidth > PAGE_GAP) || !(pageWidth > 0)) return 1
  return Math.min(1, (hostWidth - PAGE_GAP) / pageWidth)
}

/** 紧跟在 await renderAsync(…) 后面调用。 */
export function fitDocxPreview(host) {
  const wrapper = () => host.querySelector('.docx-wrapper')
  const reset = () => { const el = wrapper(); if (el) el.style.zoom = '' }
  const fit = () => {
    const el = wrapper()
    if (!el || !host.offsetWidth) return
    el.style.zoom = ''
    const pages = [...el.querySelectorAll('section.docx')].map((page) => page.offsetWidth)
    const scale = pageScale(host.offsetWidth, Math.max(0, ...pages))
    if (scale < 1) el.style.zoom = String(scale)
  }
  fit()
  // 制表位是它画完 500ms 后按屏幕坐标量的，缩着量会排错：量之前放回原大，量完立刻再收
  setTimeout(reset, TAB_STOPS_MS - 1)
  setTimeout(fit, TAB_STOPS_MS)
  if (watched.has(host)) return
  watched.add(host)
  new ResizeObserver(fit).observe(host)
}
