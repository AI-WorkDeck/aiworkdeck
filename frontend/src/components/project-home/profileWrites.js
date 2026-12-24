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

/**
 * 没存成时说的话。用全局的 t，不用组件的 this.$t：请求回来时面板可能已经不在了，vue-i18n 卸载时把 $t 从组件上删掉，
 * 再用它会报错，这一声就没了。超时不照搬通用的那句（说的是文件太大）。
 */
export function saveErrorText(error) {
  const text = t('projects.saveFailed')
  return toUserMessage(error).key === 'timeout' ? text : errorText(error, text)
}

const NEXT_STEP = 'nextStep'
let session = 0
const owner = () => { const user = getCurrentUser(); return (user && user.id) || '' }
const keyOf = (projectId, fieldKey) => `${owner()}|${projectId}|${fieldKey}`

// ---- 没存成的字：只在内存里；换账号、退出就清掉 ----
const drafts = new Map()
/** { value 他写的, expected 他打开时库里的值, changed 已知被别人改过、但没读到现在的内容 } */
export function keepDraft(projectId, fieldKey, draft) {
  drafts.set(keyOf(projectId, fieldKey), draft)
}
export const peekDraft = (projectId, fieldKey) => drafts.get(keyOf(projectId, fieldKey))
export function takeDraft(projectId, fieldKey) {
  const draft = peekDraft(projectId, fieldKey)
  drafts.delete(keyOf(projectId, fieldKey))
  return draft
}

// ---- 同一个字段的写一个接一个：后一次要拿前一次存成的值作原值 ----
const lines = new Map()
const gone = () => Object.assign(new Error('session changed'), { gone: true })
/**
 * send({ last, expired, land })：last = 前一次存成的 { from, value }，没有或没存成为 null；expired() = 已经按超时算失败了，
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
      return await Promise.race([send({ last, land, expired: () => late || mine !== session }), limit])
    } catch (e) {
      throw mine === session ? e : gone() // 在途时退出或换了账号：上一个人的字不留、不说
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

/** 失败说清楚是哪一种；被别人改过的话顺便把现在的内容写进缓存（拿不到就 known=false） */
async function failure(projectId, fieldKey, error) {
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
      putOverviewPart(projectId, 'profile', fields)
    } catch (e) {
      known = false
    }
    clearTimeout(timer)
  }
  return { state: 'changed', known, error }
}

/** 每个字段最近一次保存：之前那次没存成也不必再说，他已经写了更新的 */
const saves = new Map()

/**
 * 存一个字段。expected = 打开编辑时库里的值。
 * 返回 { state, expected, error, known }；state：saved | changed 被别人改过 | forbidden | failed |
 * superseded 他又存了更新的，这次不必再说 | gone 换了身份。
 */
export async function saveField(projectId, fieldKey, value, expected) {
  let sent = expected
  const key = keyOf(projectId, fieldKey)
  const mine = {}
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
    drafts.delete(key)
    return { state: 'saved' }
  } catch (e) {
    if (!e.gone && saves.get(key) !== mine) return { state: 'superseded', error: e }
    return { ...(await failure(projectId, fieldKey, e)), expected: sent }
  } finally {
    if (saves.get(key) === mine) saves.delete(key)
  }
}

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
export async function completeNextStep(projectId, text) {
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
    return { from: text, value: storedValue(field) }
  })
  try {
    await run
    if (attempts.get(key) === attempt) attempts.delete(key)
    return { state: 'done', taskUid: attempt.uid, oldServer }
  } catch (e) {
    return failure(projectId, NEXT_STEP, e)
  }
}

/** 撤销完成：写回原文、删掉那条任务。那条任务已经被改过就留着（taskKept）；这一句已有新内容就什么都不动 */
export async function restoreNextStep(projectId, { taskUid, text }) {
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
    return failure(projectId, NEXT_STEP, e)
  }
}

onSessionChanged(() => {
  session++
  drafts.clear()
  lines.clear()
  attempts.clear()
  saves.clear()
})
