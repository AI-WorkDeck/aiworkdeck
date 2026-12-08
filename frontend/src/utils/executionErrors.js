// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 一轮里的过程卡要不要标红「需要注意」（dev-board#2086）。
// 工具调用失败后模型常换个参数或先查一下工具再重试，随后同一个工具成功了——目标已经达成，
// 整轮还标红，用户会以为任务失败。所以：失败的工具调用若之后同名工具成功过，就算已恢复；
// 没有后续成功的失败、以及非工具项的失败，照旧标红。展开后那条失败记录仍原样显示。

/** 从 tool item 的 code（`name(args)` 或裸名）取工具名；wps_ 灰度别名归一成 doc_，与 toolDisplayName 一致。 */
export function toolNameOf(code) {
  const s = String(code || '')
  const m = s.match(/^\s*([\w.]+)\s*\(/)
  const name = m ? m[1] : s.trim()
  return name.startsWith('wps_') ? 'doc_' + name.slice(4) : name
}

/** procs: 过程卡数组（每个有 items）。按出现顺序判断：有没有「之后没被同名工具成功挽回」的失败。 */
export function hasUnrecoveredError(procs) {
  const items = (procs || []).flatMap(proc => (proc && proc.items) || [])
  return items.some((item, i) => {
    if (!item || item.status !== 'error') return false
    if (item.type !== 'tool') return true
    const name = toolNameOf(item.code)
    return !name || !items.slice(i + 1).some(later => later && later.type === 'tool'
      && later.status === 'success' && toolNameOf(later.code) === name)
  })
}
