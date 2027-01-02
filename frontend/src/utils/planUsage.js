// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 正在用的套餐用了多少：官方 Codex 程序报什么就显示什么，只在这台电脑上看。
// 没有数字时一律不显示，不放空条。
export const USAGE_PLAN = 'chatgpt-plan'
/** 用到这个数，恢复时间就一直写在旁边 */
export const USAGE_NEAR_PERCENT = 80
const MINUTE = 60_000, HOUR = 60 * MINUTE, DAY = 24 * HOUR
const EVERY = 10 * MINUTE

/** `ask()` 是桌面端的 host.ownAi.planUsage；每分钟叫一次 tick，读到后 10 分钟才再问，没读到就隔得越来越久。 */
export function createPlanUsage({ ask, now = Date.now, wrap = value => value }) {
  const state = wrap({ windows: null })
  let run = 0, asking = false, next = 0, fails = 0
  return {
    state,
    async tick(inUse) {
      if (!inUse) { run++; asking = false; next = 0; fails = 0; state.windows = null; return }
      if (asking || now() < next) return
      const mine = ++run
      asking = true
      const reply = await Promise.resolve().then(ask).catch(() => null)
      if (mine !== run) return // 途中换了账户，或已经没人看
      asking = false
      const windows = reply && reply.ok && reply.usage ? reply.usage[USAGE_PLAN] : null
      state.windows = Array.isArray(windows) && windows.length ? windows : null
      fails = state.windows ? 0 : fails + 1
      next = now() + (state.windows ? EVERY : Math.min(EVERY, 2 ** (fails - 1) * MINUTE))
    },
  }
}

const unit = (value, name, locale, display) => new Intl.NumberFormat(locale, { style: 'unit', unit: name, unitDisplay: display }).format(value)

/** 「3小时 35分钟」：只写最大的两档，不足一分钟算一分钟 */
export function shortDuration(ms, locale) {
  const minutes = Math.max(1, Math.ceil(ms / MINUTE)), display = String(locale).startsWith('en') ? 'narrow' : 'short'
  const days = Math.floor(minutes / 1440), hours = Math.floor(minutes / 60) % 24, rest = minutes % 60
  const parts = days ? [[days, 'day'], [hours, 'hour']] : [[hours, 'hour'], [rest, 'minute']]
  return parts.filter(([value]) => value).map(([value, name]) => unit(value, name, locale, display)).join(' ')
}

function windowName(minutes, locale) {
  const [size, name] = [[10080, 'week'], [1440, 'day'], [60, 'hour'], [1, 'minute']].find(([each]) => minutes % each === 0) || [1, 'minute']
  return unit(minutes / size, name, locale, 'long')
}

/** 界面要的：条上画用得最多的那一段；已经过了恢复时间的是旧数，不算。 */
export function describePlanUsage(windows, { now = Date.now(), locale = 'zh-CN' } = {}) {
  const percent = value => new Intl.NumberFormat(locale, { style: 'percent', maximumFractionDigits: 0 }).format(value / 100)
  const rows = (windows || []).filter(row => !row.resetsAt || row.resetsAt > now).map(row => ({
    used: row.usedPercent, percent: percent(row.usedPercent),
    name: row.minutes ? windowName(row.minutes, locale) : '',
    left: row.resetsAt ? shortDuration(row.resetsAt - now, locale) : '',
  }))
  if (!rows.length) return null
  const top = rows.reduce((most, row) => row.used > most.used ? row : most)
  return { ...top, near: top.used >= USAGE_NEAR_PERCENT, rows }
}
