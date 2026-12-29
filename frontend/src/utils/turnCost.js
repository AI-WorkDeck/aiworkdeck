// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Q24：一轮对话的实扣金额（国内站平台通道）。规则（CEO：要么精确，要么不显示）：
// - 轮次结束后按 0.5 / 1.5 / 4 / 15 秒查官网账；pending 归零才显示金额，之后不再变；
// - 查询期间显示「结算中…」；还有未结算的调用、端点不可用或失败 → 回到「查看用量」。

/** 每次查询前的等待（毫秒），从轮次结束算起的相对间隔。 */
export const TURN_COST_DELAYS = [500, 1000, 2500, 11000]

/**
 * D36：国际站按次结算要等 OpenRouter 记录就绪（实测 6 s 到约 60 s），官网在上报后 5/15/30/60 s 重试。
 * 15 s 时还在结算就在约 35 s、约 75 s 各再看一次（盖住 60 s 那次重试和它的查询），然后才回落。
 */
export const INTL_TAIL_DELAYS = [20000, 40000]

/**
 * D36：OpenRouter 偶尔要几分钟才出账（W 实测约 4 分钟）。75 s 仍在结算就先回落「查看用量」，
 * 只要这段对话还在屏幕上，约 3 分钟、6 分钟各静默再查一次，结清了就换成实扣金额。
 */
export const INTL_LATE_DELAYS = [105000, 180000]

/**
 * 百万分之一币种单位 → { amount, exactAmount }：两位小数，不足半分写 <$0.01；四位小数放在 exactAmount 供悬停查看。
 * 对话页脚与设置页「最近用量」共用。
 */
export function formatMicros(micros, currency) {
  const sym = currency === 'USD' ? '$' : '¥'
  const value = micros / 1e6
  if (micros === 0) return { amount: sym + '0.00', exactAmount: '' }
  if (value < 0.005) return { amount: '<' + sym + '0.01', exactAmount: sym + value.toFixed(4) }
  const amount = sym + value.toFixed(2)
  const precise = value < 0.1 ? sym + value.toFixed(4) : ''
  return { amount, exactAmount: precise !== amount + '00' ? precise : '' }
}

/** 金额文案参数：只认分为整数、币种 CNY/USD。 */
export function formatTurnCost(data) {
  if (!data || data.available !== true || data.pending !== 0) return null
  // D36：官网拒收了本轮某个 id（落到汇总兜底），这一轮没有精确数
  if (Number(data.rejected) > 0) return null
  const cents = Number(data.cents)
  if (!Number.isInteger(cents) || cents < 0) return null
  let amount
  let exactAmount = ''
  if (data.currency === 'USD' && Number.isInteger(data.micros) && data.micros >= 0) {
    // 国际站：官网按次结算的实扣金额（百万分之一美元，从不是厂商价）。
    // Round-8 P1 #1：前台展示统一保留 2 位小数（<$0.01 用于非零不足半分的极小额），与消息中心/交办的 $0.13 / $5.00 一致；
    // 精确 4 位小数保留在 exactAmount 供悬停 tooltip 查看（原 D36 PR #1859 的 4 位小数属于内部会话工程选择，非本人强制指令）。
    ;({ amount, exactAmount } = formatMicros(data.micros, 'USD'))
  } else {
    amount = (data.currency === 'USD' ? '$' : '¥') + (cents / 100).toFixed(2)
  }
  let source = ''
  if (cents > 0 && Number(data.subscriptionCents) === cents) source = 'subscription'
  else if (cents > 0 && Number(data.bqtCents) === cents) source = 'bqt'
  // 这一轮还生成了演示文稿（pptx-service 的调用带不上标记）：金额只是其余部分，页脚注明并给「查看用量」
  const out = { amount, source }
  if (exactAmount) out.exactAmount = exactAmount
  if (data.excludesPresentation === true) out.partial = true
  return out
}

/**
 * 依次查询直到有确定结果。lookup() 返回接口 data；sleep 可注入以便测试。
 * 返回 { amount, source } 或 null（回退「查看用量」）。stillCurrent() 为假时立刻放弃。
 */
export async function pollTurnCost(lookup, { sleep = ms => new Promise(r => setTimeout(r, ms)), stillCurrent = () => true, onLate = null } = {}) {
  let last = null
  for (const delay of TURN_COST_DELAYS) {
    await sleep(delay)
    if (!stillCurrent()) return null
    let data
    try { data = await lookup() } catch (e) { return null }
    if (!stillCurrent()) return null
    if (!data || data.available !== true) return null
    const shown = formatTurnCost(data)
    if (shown) return shown
    last = data
  }
  // D36：国际站还在结算（ids 尚未就绪）就再看一次，然后才回落「查看用量」
  if (last && last.currency === 'USD' && last.available === true && last.pending > 0) {
    for (const delay of INTL_TAIL_DELAYS) {
      await sleep(delay)
      if (!stillCurrent()) return null
      let data
      try { data = await lookup() } catch (e) { return null }
      if (!stillCurrent()) return null
      if (!data || data.available !== true) return null
      const shown = formatTurnCost(data)
      if (shown) return shown
      last = data
    }
    if (onLate && last && last.available === true && last.pending > 0) lateReads(lookup, { sleep, stillCurrent, onLate })
  }
  return null
}

/** D36：回落「查看用量」之后的静默补查（不阻塞调用方）；查到确定金额就交给 onLate，之后不再查。 */
async function lateReads(lookup, { sleep, stillCurrent, onLate }) {
  for (const delay of INTL_LATE_DELAYS) {
    await sleep(delay)
    if (!stillCurrent()) return
    let data
    try { data = await lookup() } catch (e) { return }
    if (!stillCurrent() || !data || data.available !== true) return
    const shown = formatTurnCost(data)
    if (shown) { onLate(shown); return }
  }
}
