// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 「现在用哪个 AI 账户」的一份共用状态：左栏底部和输入框旁读的是同一份，只取一次。
// 取不到时一律当「不知道」，绝不显示成官方。换账户只在用户点了之后发生。
import { buildOwnAiRows } from './ownAiAccounts.js'

const statusOf = error => Number(error && (error.status || error.statusCode)) || 0

/** `bridge()` 返回桌面端的 host.ownAi；没有就是网页版。 */
export function createOwnAiSwitch({ bridge, getAccount, setActive, wrap = value => value, retryMs = 2500, setTimer = setTimeout, clearTimer = clearTimeout }) {
  const state = wrap({ supported: false, loaded: false, busy: false, known: false, ready: false, active: null, problem: '', local: false, desktop: {}, plans: null, backend: {}, delivered: true })
  let users = 0, timer = null, run = 0

  const apply = data => {
    state.known = true
    state.active = data.active || null
    state.problem = data.activeProblem || ''
    state.ready = data.ready !== false
    state.backend = data.accounts || {}
  }
  const stopTimer = () => { clearTimer(timer); timer = null }

  async function refresh() {
    stopTimer()
    const mine = ++run
    const desk = bridge()
    if (!desk || typeof desk.status !== 'function') { state.supported = false; state.loaded = true; return }
    const [local, remote] = await Promise.allSettled([Promise.resolve().then(() => desk.status()), getAccount()])
    // 途中又取了一次、或用户已经换了账户：这份是旧的
    if (mine !== run) return
    if (local.status === 'fulfilled' && local.value && local.value.ok) {
      state.local = true
      state.desktop = local.value.accounts || {}
      state.plans = local.value.plans && typeof local.value.plans === 'object' ? local.value.plans : null
      state.delivered = local.value.delivered !== false
    } else state.local = false
    if (remote.status === 'fulfilled' && remote.value) { state.supported = true; apply(remote.value) }
    // 连的是服务器版，或不是管理员：这里换不了
    else if ([403, 404].includes(statusOf(remote.reason))) { state.supported = false; state.loaded = true; return }
    else { state.supported = true; state.known = false }
    state.loaded = true
    if (users && !(state.local && state.known && state.ready && state.delivered)) timer = setTimer(refresh, retryMs)
  }

  return {
    state,
    refresh,
    /** 有人在看才接着重试 */
    use() { if (++users === 1) refresh() },
    release() { if (--users <= 0) { users = 0; stopTimer() } },
    /** 换成某个账户（null 是官方）。成功返回 true；正在换时再点不算；失败抛出，仍用原来的。 */
    async pick(provider) {
      if (state.busy) return false
      state.busy = true
      run++
      stopTimer()
      try {
        apply(await setActive(provider))
        return true
      } catch (error) {
        refresh()
        throw error
      } finally {
        state.busy = false
      }
    },
  }
}

/** 换到这一行之前还缺什么：'' 能直接换，'fix' 要先去设置里补，'wait' 本机还没准备好。 */
export function rowNeeds(row, ready) {
  if (row.isOfficial) return ''
  if (row.isPlan) {
    if (row.signingIn || row.program === 'checking') return 'wait'
    if (!row.signedIn || row.problem) return 'fix'
    return ready ? '' : 'wait'
  }
  if (row.problem || (row.provider === 'custom' && !row.model)) return 'fix'
  return ready ? '' : 'wait'
}

/**
 * 界面要的几样：能不能显示、有没有接过、现在用的是哪一行、菜单里有哪几行。
 * 传入 `override`（`'official'` 或某个服务商 id）时按当前对话解析，绝不改动全局状态；
 * 未识别或不可用的绑定绝不回退成官方 AI（fail-closed）。
 */
export function describeOwnAi(state, { override, overrideProblem = '' } = {}) {
  const hasOverride = override !== undefined && override !== ''
  const effectiveActive = hasOverride ? (override === 'official' ? null : override) : state.active
  const activeKnown = hasOverride ? true : state.known
  const all = buildOwnAiRows({
    desktopAccounts: state.desktop,
    desktopPlans: state.plans || null,
    backendAccounts: state.backend,
    activeProvider: effectiveActive,
    ready: state.ready,
    activeKnown,
  })
  const rows = all.filter(row => row.isOfficial || row.saved || row.active)
  const effectiveProblem = hasOverride ? overrideProblem : state.problem
  const unknownOverride = hasOverride && effectiveActive !== null && !all.some(row => row.provider === effectiveActive)
  const current = activeKnown && !unknownOverride && !(effectiveProblem === 'unknown_provider')
    ? rows.find(row => row.active) || null
    : null
  const isOfficial = Boolean(current && current.isOfficial)
  const isOwn = Boolean(current && !current.isOfficial)
  const broken = activeKnown && (
    unknownOverride
    || Boolean(effectiveProblem)
    || !current
    || (state.local && !current.isOfficial && (!current.saved || !!current.problem))
  )
  return {
    shown: state.loaded && state.supported,
    connected: rows.length > 1 || (activeKnown && !!effectiveActive),
    // 选着的账户这一版用不了，或钥匙已经不在、读不出、套餐已退出：要用户自己再选一个
    broken,
    isOfficial,
    isOwn,
    current,
    rows,
  }
}
