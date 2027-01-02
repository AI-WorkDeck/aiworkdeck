// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「事务所」顶栏的后退 / 前进：去过的助理、案件和对话按先后记着。
// 位置写成一串字：助理 a:<id>，案件里还没说话的新对话 p:<案件>，对话 c:<案件>:<对话>。

const MAX = 50
/** 自己走回去时，换案件要重新打开页面；这段时间里经过的中间位置不算去过 */
const TRAVEL_MS = 6000

export function parsePlace(place) {
  const [kind, id, ...rest] = String(place || '').split(':')
  if (kind === 'a' && id) return { assistantId: id }
  if (kind === 'p' && id) return { projectId: id }
  if (kind === 'c' && id && rest.length) return { projectId: id, conversationId: rest.join(':') }
  return null
}

export function createTrail(now = Date.now) {
  let list = []
  let at = -1
  let goal = null
  let until = 0
  return {
    state: () => ({ back: at > 0, forward: at < list.length - 1 }),
    visit(place) {
      if (!place) return
      if (goal && now() < until) {
        if (place === goal) goal = null
        return
      }
      goal = null
      if (place === list[at]) return
      // 新对话说了第一句才有编号：还是同一个地方，换个写法，不多记一步
      const same = list[at]?.startsWith('p:') && place.startsWith(`c:${list[at].slice(2)}:`)
      list = [...list.slice(0, same ? at : at + 1), place].slice(-MAX)
      at = list.length - 1
    },
    step(delta) {
      const next = at + delta
      if (next < 0 || next >= list.length) return null
      at = next
      goal = list[at]
      until = now() + TRAVEL_MS
      return parsePlace(goal)
    },
    clear() { list = []; at = -1; goal = null },
  }
}

/** 换案件会重建页面，模块不重载，所以记在这里 */
export const firmTrail = createTrail()
