// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览里对案件信息的全部写入：存一个字段、完成 / 撤销手填的下一步（dev-board#2641）。
//
// 有没有被别人改过、有没有权限，由后端在写入的那一刻判断（请求带上打开编辑时的原值 expected）。
// 这里只负责发请求、把结果说清楚，和替用户留着没存成的字；不依赖任何页面还在不在。
import { ref } from 'vue'
import { getProjectProfile, saveProjectProfileField, completeProjectNextStep, restoreProjectNextStep } from '@/services/api.js'
import { t } from '@/i18n'
import { getCurrentUser, onSessionChanged } from '@/utils/auth.js'
import { errorText } from '@/utils/errorToast.js'
import { showActionToast } from '@/utils/toast.js'
import { registerQuitSave } from '@/utils/desktopQuitGuard.js'
import { toUserMessage } from '@/utils/userMessage.js'
import { SLOW_MS, loadOverviewPart, onProfileWritten, putOverviewPart, putProfileField } from '@/utils/projectOverviewStore.js'
import { noteTasksChangedElsewhere } from '@/utils/taskStore.js'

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
const keyOf = (projectId, fieldKey, who = owner()) => `${who}|${projectId}|${fieldKey}`

// ---- 没存成的字：只在内存里（刷新、关掉就没有了），按用户编号分 ----
// 会话过期不清：同一个人重新登录后还给他。他自己退出、或换了另一个人登录，就清掉。
// 不写本机存储、不放剪贴板、不在后台重试（dev-board#2954）：只有他点「再存一次」、或离开前补存一次。
const drafts = new Map()
/** 留下的字有变化就加一：面板据此重画「未保存」 */
export const draftVersion = ref(0)
const changedDrafts = () => { draftVersion.value++ }
let seqNow = 0
const nextSeq = () => ++seqNow
/** 每一格最近存成的是第几段：比它早的不再收，免得早先卡住的那次晚回来失败，又把旧字塞给他 */
const savedSeq = new Map()
/**
 * { value 他写的, expected 他打开时库里的值, changed 已知被别人改过、但没读到现在的内容, refused 没有写权限而没存成 }
 * who：会话刚过期时已经读不到当前用户，由调用方给出过期前的那个编号。
 * seq：这段字是什么时候写下的（nextSeq）。请求回来得晚，不许拿早先的那段盖掉后来留下的。
 * 已经换了另一个人登录：不收，谁的名下都不留。
 */
export function keepDraft(projectId, fieldKey, draft, { who = owner(), seq = nextSeq() } = {}) {
  const key = keyOf(projectId, fieldKey, who)
  if ((owner() && owner() !== who) || (savedSeq.get(key) || 0) > seq) return
  if (!drafts.has(key) || drafts.get(key).seq <= seq) {
    drafts.set(key, { seq, draft })
    changedDrafts()
  }
}
/** 没有写权限而没存成的字：[{ fieldKey, value }]。字段已经打不开了，由面板原样摆出来让他复制走 */
export function refusedDrafts(projectId) {
  const mine = keyOf(projectId, '')
  return [...drafts].filter(([key, { draft }]) => key.startsWith(mine) && draft.refused).map(([key, { draft }]) => ({ fieldKey: key.slice(mine.length), value: draft.value }))
}
export const peekDraft = (projectId, fieldKey) => (drafts.get(keyOf(projectId, fieldKey)) || {}).draft
export function takeDraft(projectId, fieldKey) {
  const draft = peekDraft(projectId, fieldKey)
  dropDraft(projectId, fieldKey)
  return draft
}
/** 不要了（他改回原样、按了 Esc、选了「不保存，离开」） */
export function dropDraft(projectId, fieldKey) {
  if (drafts.delete(keyOf(projectId, fieldKey))) changedDrafts()
}
/** 这个项目里没存上的字（无权写的另由面板摆出来）：[{ fieldKey, value, expected, changed }] */
export function unsavedDrafts(projectId) {
  const mine = keyOf(projectId, '')
  return [...drafts].filter(([key, { draft }]) => key.startsWith(mine) && !draft.refused)
    .map(([key, { draft }]) => ({ fieldKey: key.slice(mine.length), value: draft.value, expected: draft.expected, changed: !!draft.changed }))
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
 * 退出守卫（utils/desktopQuitGuard.js）来问：把正开着的提交、等在途的。第一道存不上的不在这里拦，
 * 由随后的退出确认（confirmQuitWithDrafts）点名问他「留在这里 / 不保存，离开」（dev-board#2954）。
 * final（确认之后的最后一道）：确认期间又写的、还在存的、存失败的，报 failed 拦下这次退出；他在确认里明确丢掉的不算（复审 A-1）。
 */
registerQuitSave('profile-writes', async ({ final = false } = {}) => {
  for (const commit of [...editors]) commit(final ? { fresh: true } : undefined)
  let timer
  const limit = new Promise((resolve) => { timer = setTimeout(resolve, QUIT_WAIT_MS) })
  await Promise.race([Promise.all(running), limit])
  clearTimeout(timer)
  if (!final) return { failed: 0 }
  const dropped = quitAttempt?.discarded || new Map()
  const left = [...leftOverValues(scopeOf(null))].filter(([key, value]) => !(dropped.has(key) && sameValue(dropped.get(key), value)))
  return { failed: left.length }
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
function fieldSaved(projectId, fieldKey, { from, value }) {
  const draft = peekDraft(projectId, fieldKey)
  if (draft && sameValue(draft.expected, from)) {
    draft.expected = value // 存的途中又写了、又留下的字同理
    changedDrafts() // 「未保存」那一行拿的是草稿的副本：不刷新的话，会把他自己刚做的事说成「别处已改过」（dev-board#2994）
  }
  for (const fn of [...savedListeners]) fn({ projectId, fieldKey, from, value })
}
/**
 * send({ last, expired, land })：last = 前一次存成的 { from, value }，没有、没存成或这次没有我们写进去的为 null；
 * send 返回 null 表示这次没有我们写进去的东西（只读到了别处的字），不通知、不推进后面的原值。expired() = 已经按超时算失败了，
 * 还没发出去的写不许再发；land(field) 把存成的这一项写进缓存。没有前一次在途时，请求在调用的当下就发出
 * （离开页面前的最后一下也赶得上）。
 */
function inLine(projectId, fieldKey, send) {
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
      if (mine === session && done) fieldSaved(projectId, fieldKey, done)
      return done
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
/** 这一格正在存 */
export const saving = (projectId, fieldKey) => saves.has(keyOf(projectId, fieldKey))

/**
 * 存一个字段。expected = 打开编辑时库里的值。
 * 返回 { state, expected, error, known }；state：saved | changed 被别人改过 | forbidden | failed |
 * superseded 他又存了更新的，这次不必再说 | gone 换了身份 | expired 登录过期（字已经在这里留好）。
 */
export const saveField = tracked(async function saveField(projectId, fieldKey, value, expected) {
  let sent = expected
  const key = keyOf(projectId, fieldKey)
  const who = owner() // 回来时可能已经读不到他是谁了
  const seq = nextSeq()
  const mine = { value }
  saves.set(key, mine)
  const run = inLine(projectId, fieldKey, async ({ last, land }) => {
    // 打开编辑时上一次还在路上：看到的是存之前的，现在库里是他自己上一次写的
    if (last && sameValue(last.from, expected)) sent = last.value
    const row = (await saveProjectProfileField(projectId, fieldKey, value, sent)).data
    land(row)
    return { from: sent, value: storedValue(row) }
  })
  try {
    await run
    savedSeq.set(key, Math.max(seq, savedSeq.get(key) || 0))
    // 更早留下的不用了；和刚存进去一样的也不用了，除非后面还排着别的保存（那次存完，库里就不是它了）
    const kept = drafts.get(key)
    if (kept && (kept.seq < seq || (saves.get(key) === mine && sameValue(kept.draft.value, value)))) {
      drafts.delete(key)
      changedDrafts()
    }
    return { state: 'saved' }
  } catch (e) {
    if ((!e.gone && saves.get(key) !== mine) || (savedSeq.get(key) || 0) > seq) return { state: 'superseded', error: e }
    const result = { ...(await failure(projectId, fieldKey, e, who)), expected: sent, seq, who }
    if (result.error.code !== EXPIRED || !result.error.session) return result
    keepDraft(projectId, fieldKey, { value, expected: sent }, { who, seq })
    return { ...result, state: 'expired' }
  } finally {
    if (saves.get(key) === mine) saves.delete(key)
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
  const run = inLine(projectId, NEXT_STEP, async ({ expired, land }) => {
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
    // 重复点完成（第一次的回包丢了）时，后端按已有的任务原样返回现在的内容，不比对；
    // 不是空的就是这期间别处写的新下一步，不是我们写的：只更新显示，不算我们存成的，
    // 草稿、开着的编辑框与后面排着的保存的原值都不跟着走（dev-board#2994）
    if (normalizeField(storedValue(field)) != null) return null
    return { from: text, value: null }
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
  const run = inLine(projectId, NEXT_STEP, async ({ expired, land }) => {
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
  for (const kept of [drafts, attempts, savedSeq]) for (const key of [...kept.keys()]) if (!mine || !key.startsWith(mine)) kept.delete(key)
  changedDrafts()
})

// ---- 离开之前（关项目、切项目、回欢迎页、关窗口 / 退出）：每一栏再存一次，存不上就点名问他（dev-board#2954） ----

/** 离开前等存的上限：服务没应答时不能让他一直等 */
const LEAVE_WAIT_MS = 5000
/**
 * 一次离开：一个等待期限、一个决定。欢迎页命令先落盘检查一次、随后 leaveWorkbench 再检查一次，两段共用同一个。
 * 他选的「不保存，离开」只管这一次：下一次离开是新的 attempt，从头再问。
 */
export function leaveAttempt() {
  return { deadline: Date.now() + LEAVE_WAIT_MS, decided: false }
}
/** 最多等到这次离开的期限 */
function within(run, attempt) {
  const left = attempt.deadline - Date.now()
  if (left <= 0) return Promise.resolve()
  let timer
  const limit = new Promise((resolve) => { timer = setTimeout(resolve, left) })
  return Promise.race([run, limit]).finally(() => clearTimeout(timer))
}
const projectOf = (key) => key.split('|')[1]
const fieldOf = (key) => key.split('|').slice(2).join('|')
/** 归这次离开管的键：某个项目的，或（退出时）当前用户名下全部的 */
const scopeOf = (projectId) => (projectId == null ? `${owner()}|` : keyOf(projectId, ''))

/** 留下的字各存一次（不重试；这次离开里已经存过、正在存的不重复发）。被别处改过的照旧带原值，不盖掉 */
function saveDraftsOnce(scope, tried) {
  const jobs = []
  for (const [key, { draft }] of [...drafts]) {
    if (!key.startsWith(scope) || tried.has(key)) continue
    const projectId = projectOf(key), fieldKey = fieldOf(key)
    const pid = Number(projectId) || projectId
    if (saving(pid, fieldKey)) continue
    jobs.push(saveField(pid, fieldKey, draft.value, draft.expected).then((result) => {
      if (result.state === 'changed') keepDraft(pid, fieldKey, { ...draft, changed: draft.changed || !result.known }, { who: result.who, seq: result.seq })
      else if (result.state === 'forbidden') keepDraft(pid, fieldKey, { ...draft, refused: true }, { who: result.who, seq: result.seq })
    }))
  }
  return Promise.all(jobs)
}

/** 还没存上的：留下的字，加上发出去还没回来的（键 → 字） */
function leftOverValues(scope) {
  const left = new Map()
  for (const [key, { draft }] of drafts) if (key.startsWith(scope)) left.set(key, draft.value)
  for (const [key, { value }] of saves) if (key.startsWith(scope) && !left.has(key)) left.set(key, value)
  return left
}
const leftOver = (scope) => [...leftOverValues(scope).keys()]

async function settleBeforeLeaving(scope, attempt) {
  const tried = new Set()
  // 等的这几秒里他可能又在别的栏里写了字（退出确认段已放开界面）：每轮再收一遍开着的框，
  // 收到新的就在期限内接着等；正开着的那一格刚提交、或本来就在存的，这一次就算它的「再存一次」（复审 A-1）
  for (let round = 0; ; round++) {
    for (const commit of [...editors]) commit(round ? { fresh: true } : undefined)
    const fresh = [...saves.keys()].filter((key) => key.startsWith(scope) && !tried.has(key))
    if (round && !fresh.length) break
    for (const key of fresh) tried.add(key)
    await within((async () => {
      await Promise.all([...running])
      await saveDraftsOnce(scope, tried)
    })(), attempt)
  }
  return leftOver(scope)
}

/** 点名问：「留在这里」返回 false；「不保存，离开」丢掉这些字、返回 true */
async function askAboutLeftovers(keys, scope, attempt) {
  const names = [...new Set(keys.map((key) => t('projects.profileField.' + fieldOf(key))))].join(t('projects.unsaved.listSep'))
  const leave = await new Promise((resolve) => {
    uni.showModal({
      title: t('projects.unsaved.leaveTitle'),
      content: t('projects.unsaved.leaveBody', { fields: names }),
      confirmText: t('projects.unsaved.discardLeave'),
      cancelText: t('projects.unsaved.stay'),
      success: (res) => resolve(!!(res && res.confirm)),
      fail: () => resolve(false),
    })
  })
  if (!leave) return false
  attempt.decided = true
  attempt.discarded = leftOverValues(scope) // 他丢掉的是这几份字：之后在途的那一笔失败回来，也不再拦他
  for (const commit of [...editors]) commit({ drop: true })
  for (const key of [...drafts.keys()]) if (key.startsWith(scope)) drafts.delete(key)
  changedDrafts()
  return true
}

/**
 * 关项目、切项目、回欢迎页之前：正开着的那一格、正在存的、留下的，都再存一次，一共最多等 5 秒。
 * 还有没存上的就点名问他：「留在这里」返回 false，原处不动；「不保存，离开」返回 true。
 * attempt：同一次离开的前后两段检查共用（leaveAttempt）。不给就是一次单独的离开。
 */
export async function confirmLeaveWithDrafts(projectId, attempt = leaveAttempt()) {
  if (attempt.decided) return true
  if (projectId == null || projectId === '') return true
  const scope = scopeOf(projectId)
  const left = await settleBeforeLeaving(scope, attempt)
  return left.length ? askAboutLeftovers(left, scope, attempt) : true
}

/** 这次退出的确认：最后一道保存据此认出他明确丢掉的字 */
let quitAttempt = null
/** 退出应用、关窗口前（退出守卫的确认段调用）：同上，管当前用户名下所有项目。返回 false 表示他选了留下 */
export async function confirmQuitWithDrafts() {
  const attempt = leaveAttempt()
  quitAttempt = attempt
  const scope = scopeOf(null)
  const left = await settleBeforeLeaving(scope, attempt)
  return left.length ? askAboutLeftovers(left, scope, attempt) : true
}
