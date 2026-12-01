// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

const sleep = ms => new Promise(r => setTimeout(r, ms))
const caretKey = r => (r && r.pos ? r.pos.X + ',' + r.pos.Y : '')

/**
 * 拖证据到正文、且没有选中文字时，先把光标挪到松手处（dev-board#1887）。
 * 像素 → 文档位置只有 Qt 的命中测试会算：与 zetaOfficeSelectionDrag 同法，向画布派发一次
 * 合成单击，由 Qt 把视图光标放到松手的字符上。已有选区（或不是 Writer）时什么都不做——
 * 选区建链的语义不变。合成事件 isTrusted=false，zetaOfficeLinkClick 不会把它当成点开证据。
 * 返回是否挪了光标。
 */
export async function placeCaretAtDrop({ canvas, execute, clientX, clientY, wait = sleep }) {
  if (!canvas || !execute || !Number.isFinite(clientX) || !Number.isFinite(clientY)) return false
  const box = canvas.getBoundingClientRect()
  if (clientX < box.left || clientX > box.right || clientY < box.top || clientY > box.bottom) return false
  let before = null
  try { before = await execute('get_cursor_rect', {}) } catch (e) { return false }
  // 非 Writer 回 success:false；collapsed:false = 有选区
  if (!before || before.success === false || before.collapsed !== true) return false
  const win = canvas.ownerDocument.defaultView
  for (const [type, buttons] of [['mousedown', 1], ['mouseup', 0]]) {
    canvas.dispatchEvent(new win.MouseEvent(type, {
      bubbles: true, cancelable: true, clientX, clientY, button: 0, buttons, detail: 1, view: win,
    }))
  }
  // Qt 处理单击与 worker 命令不保证先后：等到光标位置变了再放行（落点恰是原位置时等满约 200ms 照常继续）。
  for (let i = 0; i < 5; i++) {
    await wait(40)
    try { if (caretKey(await execute('get_cursor_rect', {})) !== caretKey(before)) break } catch (e) { break }
  }
  return true
}
