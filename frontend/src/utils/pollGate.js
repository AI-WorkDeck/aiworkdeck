// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 5 秒一拍的重读（dev-board#2588）：上一次还没回来就跳过这一拍；连着出错就放慢（5 秒 → 15 秒 → 60 秒），成功一次即恢复。

// 连错一次、两次及以上之后，各跳过几拍
const SKIPPED_BEATS = [2, 11]

/** 返回 beat(run)：run 抛错或给出 false 算失败。always：不受放慢影响（本来就慢的节拍用），在途时照样跳过。 */
export function createPollGate() {
  let busy = false, failures = 0, skip = 0
  return async function beat(run, { always = false } = {}) {
    if (busy) return
    if (skip > 0 && !always) { skip--; return }
    busy = true
    let ok = false
    try { ok = await run() !== false } catch (_) { /* 算失败 */ }
    busy = false
    failures = ok ? 0 : failures + 1
    skip = failures ? SKIPPED_BEATS[Math.min(failures, SKIPPED_BEATS.length) - 1] : 0
  }
}
