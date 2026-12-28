// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览里对案件信息的全部写入：存一个字段、完成 / 撤销手填的下一步（dev-board#2641）。
//
// 有没有被别人改过、有没有权限，由后端在写入的那一刻判断（请求带上打开编辑时的原值 expected）。
// 这里只负责发请求、把结果说清楚，和替用户留着没存成的字；不依赖任何页面还在不在。
import { getProjectProfile, saveProjectProfileField, completeProjectNextStep, restoreProjectNextStep } from '@/services/api.js'
import { t } from '@/i18n'
import { getCurrentUser, onSessionChanged } from '@/utils/auth.js'
import { errorText } from '@/utils/errorToast.js'
import { showActionToast } from '@/utils/toast.js'
import { registerQuitSave } from '@/utils/desktopQuitGuard.js'
import { toUserMessage } from '@/utils/userMessage.js'
import { SLOW_MS, loadOverviewPart, onProfileWritten, putOverviewPart, putProfileField } from '@/utils/projectOverviewStore.js'
import { noteTasksChangedElsewhere } from '@/utils/taskStore.js'
import { ref } from 'vue'

/** 与后端同一套：没有、空串、只有空白都是「空」（null）；其余去掉首尾空白后逐字比较，中间的不动 */
export function normalizeField(value) {
  const text = value == null ? '' : String(value).trim()
  return text === '' ? null : text
}
export const sameValue = (a, b) => normalizeField(a) === normalizeField(b)

/** 库里存的值。系统推算的立项时间（source='default'）库里没有这一行 */
export const storedValue = (field) => (!field || field.source === 'default' || field.fieldValue == null ? null : field.fieldValue)

/** 后端说会话已失效 */
const EXPIRED = 4010

/**
 * 没存成时说的话。用全局的 t，不用组件的 this.$t：请求回来时面板可能已经不在了，vue-i18n 卸载时把 $t 从组件上删掉，
 * 再用它会报错，这一声就没了。超时不照搬通用的那句（说的是文件太大）。
 */
export function saveErrorText(error) {
  const text = t('projects.saveFailed')
  if (toUserMessage(error).key === 'timeout') return text
  // errorText 会把整个错误写进控制台：里面带着这一项现在的内容（客户名、下一步原文），先去掉
  const { message, name, code, status, reason, errMsg } = error
  return errorText(error.data == null ? error : { message, name, code, status, reason, errMsg }, text)
}
/** 说一声没存成。登录过期时把「没保存」与「不会丢」一起说清（services/api.js 随后送他去登录页，这一条还在） */
export function saySaveFailed(error) {
  if (error && error.code === EXPIRED) showActionToast({ title: t('projects.saveFailed'), subtitle: t('errors.sessionExpired') })
  else uni.showToast({ title: saveErrorText(error), icon: 'none' })
}

const NEXT_STEP = 'nextStep'
let session = 0
/** 最近一次会话变更是过期：人没换，字要留着 */
let expiredLast = false
const owner = () => { const user = getCurrentUser(); return (user && user.id) || '' }
/** 一格：账号|项目|字段。在途的保存、排队、存成到第几段都按格记 */
const keyOf = (projectId, fieldKey, who = owner()) => `${who}|${projectId}|${fieldKey}`
/** 一条留下的字：格#写下它的窗口。几个窗口同一格各写各的，各留一条，删也只删那一条（dev-board#2954） */
const recKey = (slot, id) => (id ? `${slot}#${id}` : slot)
const slotOf = (key) => key.split('#')[0]
/** 这个项目里的一条记录是哪一格：key 去掉「账号|项目|」前缀和「#窗口」 */
const fieldOf = (key, mine) => slotOf(key).slice(mine.length)

// ---- 没存成的字：留在本机存储里（关掉应用、服务一直不恢复也不丢，下次打开补存），按用户编号分 ----
// 会话过期不清：同一个人重新登录后还给他。他自己退出、或换了另一个人登录，就清掉。
// 每次保存先记下再发（存成了才删）：请求在路上时退出、崩溃，字也还在（dev-board#2954）。
// 浏览器里可以开几个标签页，共用这一份：每次都重读，按格合并后再写，别的窗口留下的、删掉的都不盖掉。
const STORE_KEY = 'awd_profile_drafts_v1'
/** 这个窗口：记录是不是这里写下的（只有这里写下的，才知道是不是在某次保存之后写的） */
const WIN = Math.random().toString(36).slice(2) + Date.now().toString(36)
/** 这个窗口改了、还没写进本机存储的：key → 记录，null = 删掉。写不进（空间满等）时留在这里，下次再写 */
const overlay = new Map()
let lastDisk = null
let seqNow = 0
/** 读本机存储。读不出来时用上次读到的 */
function readDisk() {
  try {
    const raw = uni.getStorageSync(STORE_KEY)
    const list = typeof raw === 'string' ? (raw ? JSON.parse(raw) : []) : raw
    const map = new Map()
    if (Array.isArray(list)) {
      for (const [key, kept] of list) if (typeof key === 'string' && kept && kept.draft) map.set(key, kept)
    }
    lastDisk = map
  } catch (e) {
    console.warn('[profileWrites] 读取没存上的案件信息失败', e && e.message)
    if (!lastDisk) lastDisk = new Map()
  }
  return new Map(lastDisk)
}
/** 现在留着的全部：本机存储，加上这里还没写进去的。记录只整条替换，不原地改 */
function all() {
  const map = readDisk()
  for (const [key, kept] of overlay) kept ? map.set(key, kept) : map.delete(key)
  for (const kept of map.values()) seqNow = Math.max(seqNow, Number(kept.seq) || 0)
  return map
}
/** 没存上的字变了就加一：界面据此重画「未保存」标记 */
export const draftVersion = ref(0)
/** 把这里的改动按格合并进本机存储。写不进返回 false，改动留在这里 */
function flushOverlay() {
  if (!overlay.size) return true
  try {
    const map = readDisk()
    for (const [key, kept] of overlay) kept ? map.set(key, kept) : map.delete(key)
    if (map.size) uni.setStorageSync(STORE_KEY, [...map])
    else uni.removeStorageSync(STORE_KEY)
    lastDisk = map
    overlay.clear()
    return true
  } catch (e) {
    console.warn('[profileWrites] 保存没存上的案件信息失败', e && e.message)
    return false
  }
}
function write(changes) {
  for (const [key, kept] of changes) overlay.set(key, kept)
  draftVersion.value++
  return flushOverlay()
}
// 别的窗口改了：重画
if (typeof window !== 'undefined' && window.addEventListener) {
  window.addEventListener('storage', (e) => { if (!e || !e.key || e.key === STORE_KEY) draftVersion.value++ })
}
/** 下一个顺序号。编辑框打开时取一个，记下它看到的原值是在哪次写入之后 */
export const nextSeq = () => { all(); return ++seqNow }
/** 每一格最近存成的是第几段：比它早的不再收，免得早先卡住的那次晚回来失败，又把旧字塞给他 */
const savedSeq = new Map()
/**
 * { value 他写的, expected 他打开时库里的值, changed 已知被别人改过、但没读到现在的内容, refused 没有写权限而没存成,
 *   conflict 被别人改过、等他选, expired 登录过期留下的 }
 * who：会话刚过期时已经读不到当前用户，由调用方给出过期前的那个编号。已经换了另一个人登录：不收。
 *
 * 不给 seq：他新写下的一段（一次新的意图），在这个窗口的那一条里留下，换一个新的 seq。
 *   baseSeq = 他看到的原值是在第几次写入之后（不给就是现在）：只有在某次写入之后才写下的，那次落库后原值才跟上。
 *   replaces = { id, seq }：他接着改的是哪一条（别的窗口留下、还给他的），seq 还对得上就一并删掉。
 * 给了 seq：只是给 id 那一条补标记（没存成的原因），seq 对不上（已经换成更新的、或已删）就不动，不复活。
 * 返回 false：本机存储写不进，字只在这个窗口里（离开前会如实说，并让他复制走）。
 */
export function keepDraft(projectId, fieldKey, draft, { who = owner(), seq, id = WIN, baseSeq, replaces } = {}) {
  if (owner() && owner() !== who) return true
  const slot = keyOf(projectId, fieldKey, who)
  const map = all()
  if (seq != null) {
    const key = recKey(slot, id)
    const kept = map.get(key)
    if (!kept || kept.seq !== seq) return true
    return write([[key, { ...kept, draft }]])
  }
  const mine = nextSeq()
  const changes = [[recKey(slot, WIN), { seq: mine, baseSeq: baseSeq == null ? mine : baseSeq, draft, win: WIN }]]
  if (replaces && replaces.id !== WIN) {
    const old = map.get(recKey(slot, replaces.id))
    if (old && old.seq === replaces.seq) changes.push([recKey(slot, replaces.id), null])
  }
  return write(changes)
}
/** 一格里留着的几条：[[key, 记录]] */
const recordsOf = (slot, map = all()) => [...map].filter(([key]) => slotOf(key) === slot)
const intentOf = ([key, kept]) => ({ key, id: key.includes('#') ? key.slice(key.indexOf('#') + 1) : '', seq: kept.seq, baseSeq: kept.baseSeq == null ? kept.seq : kept.baseSeq, draft: kept.draft })
/** 没有写权限而没存成的字：[{ key, fieldKey, value, id, seq }]。字段已经打不开了，由面板原样摆出来让他复制走 */
export function refusedDrafts(projectId) {
  const mine = keyOf(projectId, '')
  return [...all()].filter(([key, { draft }]) => key.startsWith(mine) && draft.refused).map((entry) => {
    const intent = intentOf(entry)
    return { key: intent.key, fieldKey: fieldOf(intent.key, mine), value: intent.draft.value, id: intent.id, seq: intent.seq }
  })
}
/** 打开一格时还给他的那一条：这个窗口留下的优先，否则最近写下的。{ key, id, seq, baseSeq, draft } */
export function peekIntent(projectId, fieldKey) {
  const list = recordsOf(keyOf(projectId, fieldKey))
  if (!list.length) return null
  const own = list.find(([, kept]) => kept.win === WIN)
  return intentOf(own || list.reduce((a, b) => (b[1].seq > a[1].seq ? b : a)))
}
export const peekDraft = (projectId, fieldKey) => (peekIntent(projectId, fieldKey) || {}).draft
/** 取走一条（给了 { id, seq } 就是那一条，seq 对不上不动；不给就是 peekIntent 那一条） */
export function takeDraft(projectId, fieldKey, which) {
  const slot = keyOf(projectId, fieldKey)
  if (which) {
    const key = recKey(slot, which.id)
    const kept = all().get(key)
    if (!kept || (which.seq != null && kept.seq !== which.seq)) return undefined
    write([[key, null]])
    return kept.draft
  }
  const intent = peekIntent(projectId, fieldKey)
  if (intent) write([[intent.key, null]])
  return intent ? intent.draft : undefined
}
/**
 * 他放弃了一条（Esc、选了保留现在的）：不给 which 是这个窗口那一条，给了 { id, seq } 是那一条（seq 对上才删）。
 * 正在存的不动：存成了自然没有，没存成还要还给他
 */
export function dropDraft(projectId, fieldKey, which = {}) {
  const { id = WIN, seq, since } = which
  const slot = keyOf(projectId, fieldKey)
  if (saves.has(slot)) return
  const key = recKey(slot, id)
  const kept = all().get(key)
  // since：只删这之后写下的（编辑框打开之后他自己留的），打开之前就留着、没还给他的那条不碰
  if (kept && (seq == null || kept.seq === seq) && (since == null || kept.seq > since)) write([[key, null]])
}
/** 这一格有没有正在路上的保存 */
export const saving = (projectId, fieldKey) => saves.has(keyOf(projectId, fieldKey))
/**
 * 没存上、要在界面上写明的字：[{ fieldKey, value, conflict }]。不含没有写权限的（面板另外摆着）
 * 和正在存的（存的途中不说「没保存」）。读 draftVersion，计算属性据此重算。
 */
export function unsavedDrafts(projectId) {
  void draftVersion.value
  const mine = keyOf(projectId, '')
  return [...all()]
    .filter(([key, { draft }]) => key.startsWith(mine) && !draft.refused && !saves.has(slotOf(key)))
    .map(([key, { draft }]) => ({ key, fieldKey: fieldOf(key, mine), value: draft.value, conflict: !!draft.conflict }))
}

// ---- 退出应用（Cmd+Q、关窗口）：先把写到一半的存下来 ----
/** 等在途写入的上限。请求已经发出，超过了也不丢：后端停之前会把手上的请求做完 */
const QUIT_WAIT_MS = 1500
const running = new Set()
const tracked = (write) => (...args) => {
  const run = write(...args)
  running.add(run)
  const off = () => running.delete(run)
  run.then(off, off)
  return run
}
const editors = new Set()
/** 正开着的编辑框登记在这里：退出前叫它提交；返回 true 表示有字存不了、要他自己决定。返回取消登记 */
export function onQuitCommit(commit) {
  editors.add(commit)
  return () => editors.delete(commit)
}
/**
 * 退出守卫（utils/desktopQuitGuard.js）来问：先把写到一半的提交、在途的等一会儿。这里不拦退出：
 * 没存上的字都已经留在本机，由退出确认（confirmQuitWithDrafts）点名问他；被别人改过的也不能把人困在应用里。
 */
registerQuitSave('profile-writes', async () => {
  for (const commit of [...editors]) commit()
  if (running.size) {
    let timer
    const limit = new Promise((resolve) => { timer = setTimeout(resolve, QUIT_WAIT_MS) })
    await Promise.race([Promise.all(running), limit])
    clearTimeout(timer)
  }
  return { failed: 0 }
}, { profile: true })

// ---- 同一个字段的写一个接一个：后一次要拿前一次存成的值作原值 ----
const lines = new Map()
const gone = (cause) => Object.assign(new Error('session changed'), { gone: true, cause })

const savedListeners = new Set()
/**
 * 我自己的一次写入落库了：fn({ projectId, fieldKey, from, value })。正开着这一格的编辑框据此把原值换成刚存进去的，
 * 否则下一次保存会把自己写的当成别人改的。返回取消订阅。
 */
export function onFieldSaved(fn) {
  savedListeners.add(fn)
  return () => savedListeners.delete(fn)
}
/**
 * writeSeq 这次写入落库了（原值 from → value）。别的留下的字原值也是 from：
 * 这个窗口在这次写入之后写下的，原值跟上（它本来就接在这次后面）；写入之前、或别的窗口留下的，基线已经变了，
 * 和现在一样就不用了，否则标成冲突等他选，绝不自动重放（dev-board#2954）。
 */
function fieldSaved(projectId, fieldKey, writeSeq, { from, value }) {
  const changes = []
  for (const [key, kept] of recordsOf(keyOf(projectId, fieldKey))) {
    if (kept.seq === writeSeq || kept.draft.refused || !sameValue(kept.draft.expected, from)) continue
    const { draft } = kept
    // 只有这个窗口在这次写入发出之后才看到原值、才写下的，原值跟上；补存、重新留存都不算新写的（baseSeq 不变）
    const baseSeq = kept.baseSeq == null ? kept.seq : kept.baseSeq
    if (kept.win === WIN && baseSeq > writeSeq && !draft.conflict) changes.push([key, { ...kept, draft: { ...draft, expected: value } }])
    else if (sameValue(draft.value, value)) changes.push([key, null])
    else changes.push([key, { ...kept, draft: { ...draft, conflict: true } }])
  }
  if (changes.length) write(changes)
  for (const fn of [...savedListeners]) fn({ projectId, fieldKey, from, value, seq: writeSeq })
}
/**
 * send({ last, expired, land })：last = 前一次存成的 { from, value }，没有或没存成为 null；expired() = 已经按超时算失败了，
 * 还没发出去的写不许再发；land(field) 把存成的这一项写进缓存。没有前一次在途时，请求在调用的当下就发出
 * （离开页面前的最后一下也赶得上）。
 */
function inLine(projectId, fieldKey, writeSeq, send) {
  const key = keyOf(projectId, fieldKey)
  const mine = session
  const before = lines.get(key)
  const run = (async () => {
    const last = before ? await before : null
    if (mine !== session) throw gone()
    let late = false
    let timer
    const land = (field, { tasks = false } = {}) => {
      if (mine !== session) return
      // 已经按超时算失败、后来又存过别的：这份回包可能是旧的，整份重取
      if (late) loadOverviewPart(projectId, 'profile', { restart: true })
      else putProfileField(projectId, field)
      if (tasks) noteTasksChangedElsewhere()
    }
    const limit = new Promise((_, reject) => { timer = setTimeout(() => { late = true; reject(new Error('timeout')) }, SLOW_MS) })
    try {
      const done = await Promise.race([send({ last, land, expired: () => late || mine !== session }), limit])
      if (mine === session) fieldSaved(projectId, fieldKey, writeSeq, done)
      return { ...done, seq: writeSeq }
    } catch (e) {
      throw mine === session ? e : gone(e) // 在途时会话变了：是过期还是换人，由 saveField 分
    } finally {
      clearTimeout(timer)
    }
  })()
  const settled = run.catch(() => null)
  lines.set(key, settled)
  settled.then(() => { if (lines.get(key) === settled) lines.delete(key) })
  return run
}

const dataOf = (res) => (res && res.data) || {}

async function readField(projectId, fieldKey) {
  const { fields } = dataOf(await getProjectProfile(projectId))
  const field = Array.isArray(fields) && fields.find((f) => f && f.fieldKey === fieldKey)
  if (!field) throw new Error('project profile: no such field')
  return { field, fields }
}

const changedTo = (field) => Object.assign(new Error('profile changed'), { reason: 'PROFILE_CHANGED', data: { field } })

/** 请求被拒或没等到结果，是因为他自己的会话过期（人没换，或已经重新登录回来），不是换了人 */
const onlyExpired = (error, who) => !!error.gone && (owner() ? owner() === who : expiredLast)
const sessionExpired = () => Object.assign(new Error('session expired'), { code: EXPIRED, session: true })

/** 失败说清楚是哪一种；被别人改过的话顺便把现在的内容写进缓存（拿不到就 known=false） */
async function failure(projectId, fieldKey, error, who) {
  const mine = session
  if (onlyExpired(error, who)) return { state: 'failed', error: sessionExpired() }
  if (error.gone) return { state: 'gone', error }
  if (error.reason === 'FORBIDDEN') return { state: 'forbidden', error }
  if (error.reason !== 'PROFILE_CHANGED') return { state: 'failed', error }
  let known = true
  if (error.data && error.data.field) putProfileField(projectId, error.data.field)
  else {
    // 通道没把现在的内容带回来：再读一次；读也失败就只说被改过
    let timer
    const limit = new Promise((_, reject) => { timer = setTimeout(() => reject(new Error('timeout')), SLOW_MS) })
    try {
      const { fields } = await Promise.race([readField(projectId, fieldKey), limit])
      if (mine === session) putOverviewPart(projectId, 'profile', fields)
    } catch (e) {
      known = false
    }
    clearTimeout(timer)
    // 读的这几秒里会话变了：按那时的身份重新判断，上一个人的字不能留到下一个人名下
    if (mine !== session) return failure(projectId, fieldKey, gone(error), who)
  }
  return { state: 'changed', known, error }
}

/** 每个字段最近一次保存：之前那次没存成也不必再说，他已经写了更新的 */
const saves = new Map()

/**
 * 存一个字段。expected = 打开编辑时库里的值。
 * 他新写的一次（默认）：先在这个窗口的那一条里记下（新的 seq）再发。baseSeq = 他看到 expected 时已经发出的写入之后
 * （编辑框打开时取的 nextSeq；不给就是现在），replaces = 他接着改的那一条。
 * retry = { id, seq, baseSeq }：补存留着的那一条，不是新写的：不换 seq、不改 baseSeq、不拿前一次存成的值顶替原值。
 * 返回 { state, expected, error, known, who, id, seq }；state：saved | changed 被别人改过 | forbidden | failed |
 * superseded 他又存了更新的，这次不必再说 | gone 换了身份 | expired 登录过期（字已经在这里留好）。
 */
export const saveField = tracked(async function saveField(projectId, fieldKey, value, expected, { baseSeq, replaces, retry } = {}) {
  let sent = expected
  const slot = keyOf(projectId, fieldKey)
  const who = owner() // 回来时可能已经读不到他是谁了
  const mine = {}
  saves.set(slot, mine)
  let id = WIN, seq, base
  if (retry) ({ id, seq, baseSeq: base } = retry)
  else {
    keepDraft(projectId, fieldKey, { value, expected }, { who, baseSeq, replaces }) // 先记下再发
    const kept = all().get(recKey(slot, WIN))
    seq = kept ? kept.seq : nextSeq()
    base = kept ? kept.baseSeq : seq
  }
  const key = recKey(slot, id)
  const run = inLine(projectId, fieldKey, seq, async ({ last, land }) => {
    // 打开编辑时上一次还在路上：看到的是存之前的，现在库里是他自己上一次写的
    if (!retry && last && last.seq < base && sameValue(last.from, expected)) sent = last.value
    const row = (await saveProjectProfileField(projectId, fieldKey, value, sent)).data
    land(row)
    return { from: sent, value: storedValue(row) }
  })
  try {
    await run
    savedSeq.set(slot, Math.max(seq, savedSeq.get(slot) || 0))
    // 存成的就是这一条：删掉（只删 seq 对得上的那条，别的窗口、他后来写的都不碰）
    const kept = all().get(key)
    if (kept && kept.seq === seq) write([[key, null]])
    return { state: 'saved', who, id, seq }
  } catch (e) {
    if (!retry && ((!e.gone && saves.get(slot) !== mine) || (savedSeq.get(slot) || 0) > seq)) return { state: 'superseded', error: e }
    const result = { ...(await failure(projectId, fieldKey, e, who)), expected: sent, seq, who, id }
    const mark = (draft) => keepDraft(projectId, fieldKey, { value, expected: sent, ...draft }, { who, seq, id })
    // 后端答了没存：被别人改过的要他来选，没有权限的原样摆出来；没应答的照原样留着，服务恢复后补存
    if (result.state === 'changed') mark({ changed: !result.known, conflict: true })
    else if (result.state === 'forbidden') mark({ refused: true })
    if (result.error.code !== EXPIRED || !result.error.session) return result
    // 登录过期留下的：重新登录后由他打开那一格、按回车才存，不自动补存（dev-board#2641）
    mark({ expired: true })
    return { ...result, state: 'expired' }
  } finally {
    if (saves.get(slot) === mine) saves.delete(slot)
    draftVersion.value++ // 不在路上了：标记重算
  }
})

// ---- 手填的下一步 ----

/** 旧服务器没有这个接口。401、403、4010 是登录或权限问题，不算 */
const missing = (e) => e.status === 404 || e.status === 405

/** 没有 randomUUID 的环境（用 http 地址打开的自建服务器）自己拼一个 v4 */
export function newUid() {
  const c = globalThis.crypto
  if (typeof c.randomUUID === 'function') return c.randomUUID()
  const b = c.getRandomValues(new Uint8Array(16))
  b[6] = (b[6] & 0x0f) | 0x40
  b[8] = (b[8] & 0x3f) | 0x80
  const hex = Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}

/** 没等到结果的完成：{ [账号|项目|]: { text, uid } }。再点同一句时用同一个编号，后端据此不建第二条 */
const attempts = new Map()
const attemptKey = (projectId) => keyOf(projectId, 'complete')
onProfileWritten((projectId, fields) => {
  const attempt = attempts.get(attemptKey(projectId))
  if (attempt && !sameValue(storedValue(fields.find((f) => f && f.fieldKey === NEXT_STEP)), attempt.text)) attempts.delete(attemptKey(projectId))
})

/**
 * 标为完成：后端一次做完（记一条已完成的任务、清空这一句）。text = 他看到的那一句。
 * 旧服务器没有这个接口（HTTP 404 或 405）：确认没被改过再清空，不记任务，返回 oldServer。每次都先试新接口。
 */
export const completeNextStep = tracked(async function completeNextStep(projectId, text) {
  const who = owner()
  const key = attemptKey(projectId)
  let attempt = attempts.get(key)
  if (!attempt || !sameValue(attempt.text, text)) attempts.set(key, attempt = { text, uid: newUid() })
  let oldServer = false
  const seq = nextSeq()
  const run = inLine(projectId, NEXT_STEP, seq, async ({ expired, land }) => {
    let field
    try {
      field = dataOf(await completeProjectNextStep(projectId, { expected: text, taskUid: attempt.uid })).field
    } catch (e) {
      if (!missing(e)) throw e
      const now = (await readField(projectId, NEXT_STEP)).field
      if (!sameValue(storedValue(now), text)) throw changedTo(now)
      if (expired()) throw new Error('timeout')
      field = (await saveProjectProfileField(projectId, NEXT_STEP, '', text)).data
      oldServer = true
    }
    land(field, { tasks: !oldServer })
    return { from: text, value: storedValue(field) }
  })
  try {
    await run
    if (attempts.get(key) === attempt) attempts.delete(key)
    return { state: 'done', taskUid: attempt.uid, oldServer }
  } catch (e) {
    return failure(projectId, NEXT_STEP, e, who)
  }
})

/** 撤销完成：写回原文、删掉那条任务。那条任务已经被改过就留着（taskKept）；这一句已有新内容就什么都不动 */
export const restoreNextStep = tracked(async function restoreNextStep(projectId, { taskUid, text }) {
  const who = owner()
  let taskKept = false
  const seq = nextSeq()
  const run = inLine(projectId, NEXT_STEP, seq, async ({ expired, land }) => {
    let field
    try {
      const data = dataOf(await restoreProjectNextStep(projectId, { taskUid, value: text }))
      field = data.field
      taskKept = !!data.taskKept
    } catch (e) {
      if (!missing(e)) throw e
      field = (await readField(projectId, NEXT_STEP)).field
      if (!sameValue(storedValue(field), text)) {
        if (storedValue(field) !== null) throw changedTo(field)
        if (expired()) throw new Error('timeout')
        field = (await saveProjectProfileField(projectId, NEXT_STEP, text, null)).data
      }
    }
    land(field, { tasks: true })
    return { from: null, value: storedValue(field) }
  })
  try {
    await run
    return { state: 'done', taskKept }
  } catch (e) {
    return failure(projectId, NEXT_STEP, e, who)
  }
})

onSessionChanged((event) => {
  session++
  expiredLast = !!(event && event.expired)
  lines.clear()
  saves.clear()
  if (expiredLast) return
  // 重新登录的是同一个人：他的留着。退出（没有当前用户）或换了人：别人的一概清掉
  const mine = owner() && `${owner()}|`
  const others = (key) => !mine || !key.startsWith(mine)
  for (const kept of [attempts, savedSeq]) for (const key of [...kept.keys()]) if (others(key)) kept.delete(key)
  const theirs = [...all().keys()].filter(others).map((key) => [key, null]) // 记录 key 以「账号|」开头
  if (theirs.length) write(theirs)
  else draftVersion.value++
})

// ---- 服务恢复后补存、离开前确认 ----

/**
 * 把这个项目里没存上的字再存一次（服务恢复、面板打开、离开前）。被别人改过的、没有权限的、登录过期留下的、正在存的不碰；
 * skip = 正在编辑、已经改过的那一格（由他自己失焦或回车来存）。被别人改过的结果由 saveField 标成冲突，等他选。
 * 返回每一格的结果 [{ fieldKey, state, ... }]：面板据此知道哪一格刚被拒（无权）。
 */
export function retryDrafts(projectId, { skip = '' } = {}) {
  const mine = keyOf(projectId, '')
  const jobs = []
  const busy = new Set()
  for (const entry of [...all()]) {
    const [key, { draft }] = entry
    const slot = slotOf(key)
    const fieldKey = fieldOf(key, mine)
    // 这一格有写入在路上（保存、补存、完成、撤销完成）：不排在它后面重放，等它落库判过冲突再说（dev-board#2954 N1）。
    // 同一格几个窗口各留一条：一轮只补存一条，下一条等这条落库、判过冲突之后再说
    if (!key.startsWith(mine) || draft.refused || draft.conflict || draft.expired || busy.has(slot) || lines.has(slot) || saves.has(slot) || fieldKey === skip) continue
    busy.add(slot)
    const intent = intentOf(entry)
    jobs.push(saveField(projectId, fieldKey, draft.value, draft.expected, { retry: intent }).then((result) => ({ fieldKey, ...result })))
  }
  return Promise.all(jobs)
}

/** 离开前等存的上限：服务没应答时不能让他一直等。保存和补存共用这一个 */
const LEAVE_WAIT_MS = 3000
/**
 * 一次离开（一次导航、一次退出）：一个等待期限、一个决定（dev-board#2954 N4/N5）。
 * 欢迎页的命令先落盘检查一次，导航到别处时 leaveWorkbench 再检查一次：把同一个 attempt 交下去，两段共用。
 * 这次离开结束（走了、取消了、失败了）就丢掉；下一次离开是新的 attempt，从头再问、再复制。
 */
export function leaveAttempt() {
  return { deadline: Date.now() + LEAVE_WAIT_MS, decided: null }
}
/** 最多等到这次离开的期限；过了期限不再等 */
function within(run, attempt) {
  const left = attempt.deadline - Date.now()
  if (left <= 0) return Promise.resolve()
  let timer
  const limit = new Promise((resolve) => { timer = setTimeout(resolve, left) })
  return Promise.race([run, limit]).finally(() => clearTimeout(timer))
}

/** 复制给他的一行：「栏名：内容」 */
export const copyLine = ({ fieldKey, value }) => t('projects.unsaved.copyLine', { field: t('projects.profileField.' + fieldKey), value })
/** 放进剪贴板，成了返回 true */
export function copyText(data) {
  return new Promise((resolve) => {
    try {
      uni.setClipboardData({ data, showToast: false, success: () => resolve(true), fail: () => resolve(false) })
    } catch (e) {
      resolve(false)
    }
  })
}

/**
 * 还有没存上的字：点名问他。entries = [{ key, fieldKey, value }]。
 * 都已留在本机：「仍然离开」/「留在这里」。有写不进本机存储的：如实说没留下，「复制后离开」先把那几栏复制走，
 * 复制失败就不走。走返回 true。同一次离开里、同一批字已经同意过就不再问（只认这一次 attempt）。
 */
async function askAboutDrafts(entries, attempt) {
  const lost = entries.filter((entry) => overlay.get(entry.key))
  const signature = JSON.stringify(entries.map((entry) => [entry.key, entry.value, !!overlay.get(entry.key)]).sort())
  if (attempt.decided === signature) return true
  const leave = await askOnce(entries, lost)
  attempt.decided = leave ? signature : null
  return leave
}
async function askOnce(entries, lost) {
  const names = (list) => [...new Set(list.map((entry) => t('projects.profileField.' + entry.fieldKey)))].join(t('projects.unsaved.listSep'))
  const leave = await new Promise((resolve) => {
    uni.showModal({
      title: t(lost.length ? 'projects.unsaved.leaveTitleNotKept' : 'projects.unsaved.leaveTitle'),
      content: lost.length ? t('projects.unsaved.leaveBodyNotKept', { fields: names(lost) }) : t('projects.unsaved.leaveBody', { fields: names(entries) }),
      confirmText: t(lost.length ? 'projects.unsaved.copyAndLeave' : 'projects.unsaved.leaveAnyway'),
      cancelText: t('projects.unsaved.stay'),
      success: (res) => resolve(!!(res && res.confirm)),
      fail: () => resolve(false),
    })
  })
  if (!leave || !lost.length) return leave
  if (await copyText(lost.map(copyLine).join('\n'))) return true
  uni.showToast({ title: t('projects.unsaved.copyFailed'), icon: 'none' })
  return false
}

/**
 * 这次离开要过问的字：所有没存上的，只有「无权留下、而且已经留在本机」的不问（面板一直摆着，离开不会让它们更难找）。
 * 只在这个窗口内存里的（本机存储写不进），不管是什么状态都要问，并让他复制走（dev-board#2954 N3）。
 */
const toAsk = ([key, { draft }]) => !draft.refused || !!overlay.get(key)

/**
 * 关项目、切项目、回欢迎页之前：先存（保存与补存一共最多等到这次离开的期限，3 秒）。还有没存上的就问他（点名是哪几栏）：
 * 「留在这里」返回 false，原页不动；「仍然离开」返回 true，字留在本机，下次打开这个项目时还在。
 * attempt：同一次离开的前后两段检查共用（leaveAttempt）。不给就是一次单独的离开。
 */
export async function confirmLeaveWithDrafts(projectId, attempt = leaveAttempt()) {
  if (projectId == null || projectId === '') return true
  for (const commit of [...editors]) commit()
  // 在途的先落库（判过冲突），再补存留下的
  await within((async () => { await Promise.all([...running]); await retryDrafts(projectId) })(), attempt)
  flushOverlay()
  const mine = keyOf(projectId, '')
  const left = [...all()]
    .filter((entry) => entry[0].startsWith(mine) && toAsk(entry))
    .map(([key, { draft }]) => ({ key, fieldKey: fieldOf(key, mine), value: draft.value }))
  return left.length ? askAboutDrafts(left, attempt) : true
}

/**
 * 退出应用（Cmd+Q、关窗口）前的确认，由退出守卫调用（在文档都存好之后）：还留着没存上的字就点名问他，
 * 选「仍然离开」就退出，字留到下次。冲突不拦：拦了他就退不出去。返回 false 表示他选了留下。
 * 每次退出都是新的一次：之前离开时同意过、复制过的都不算。
 */
export async function confirmQuitWithDrafts() {
  flushOverlay()
  const mine = owner() && `${owner()}|`
  const left = [...all()]
    .filter((entry) => (!mine || entry[0].startsWith(mine)) && toAsk(entry))
    .map(([key, { draft }]) => ({ key, fieldKey: slotOf(key).split('|').slice(2).join('|'), value: draft.value }))
  return left.length ? askAboutDrafts(left, leaveAttempt()) : true
}
