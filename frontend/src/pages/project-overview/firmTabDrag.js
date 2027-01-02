// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 拖对话标签时落在哪儿。做法照 Orca 的 tab-drop-zone.ts：标签排里是排次序，一栏左右各两成宽是在那一边新开一栏，
// 中间是并进那一栏。Orca 还能上下分，我们只左右分。零 import，单测直接载入。

const EDGE = 0.2
/** 从自己这一栏往下拖，离开标签排这么多才算，免得点的时候手一抖就分栏 */
const PULL_OUT = 18

const inside = (rect, point) => point.x >= rect.left && point.x < rect.right && point.y >= rect.top && point.y < rect.bottom

/**
 * columns：[{ key, matter, rect, strip: { bottom }, tabs: [rect] }]，key 'main' 是中间那条，它左边不能再开。
 * from：{ column, matter, count }，count 是原来那排有几个标签。
 * 返回 { kind: 'order' | 'split' | 'into', column, index | before }，不能放是 null。
 */
export function dropTarget(columns, point, from, { canSplit = true, rtl = false } = {}) {
  const at = columns.find(column => inside(column.rect, point))
  if (!at) return null
  const own = at.key === from.column
  const accepts = at.matter === from.matter // 对话不换案件：别的案件那一栏不收
  if (point.y < at.strip.bottom + (own ? PULL_OUT : 0)) {
    if (!accepts) return null
    const passed = at.tabs.filter(tab => (rtl ? point.x < (tab.left + tab.right) / 2 : point.x > (tab.left + tab.right) / 2)).length
    return { kind: 'order', column: at.key, index: passed }
  }
  const across = (point.x - at.rect.left) / (at.rect.right - at.rect.left)
  const before = rtl ? across > 1 - EDGE : across < EDGE
  const after = rtl ? across < EDGE : across > 1 - EDGE
  const alone = from.count < 2
  // 只有它一条的那格挪走就空出一栏，满了也能拖
  const room = canSplit || (alone && from.column !== 'main')
  if (room && !(own && alone) && (after || (before && at.key !== 'main'))) return { kind: 'split', column: at.key, before }
  return accepts && !own ? { kind: 'into', column: at.key } : null
}

/** 把 id 放到第 index 个之前；index 按拿走之前的位置数 */
export function placeTab(ids, id, index) {
  const at = ids.indexOf(id)
  const rest = ids.filter(item => item !== id)
  rest.splice(at >= 0 && at < index ? index - 1 : index, 0, id)
  return rest
}
