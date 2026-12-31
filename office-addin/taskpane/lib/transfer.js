// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { ref } from 'vue'
import { maintenanceFetch } from './maintenance.js'
import { normalizeBaseUrl } from './settings.js'
import { t, getLangTag } from './i18n.js'

/**
 * 跨设备文件传输（dev-board#251）：A 侧（插件）发起，云后端 /api/mobile/transfer 转达
 * 给 B 侧（桌面）。契约见 docs/superpowers/specs/2026-08-28-cross-device-transfer.md 2.2。
 *
 * 与 chatSession.js 同一个模式：面板开关是模块级单例状态，不放进组件——
 * ChatView「+」菜单与 App.vue 的 remote:: 下拉两个入口都要能打开同一个面板并各自预选参数。
 */

// ==================== 面板开关（模块级单例） ====================

export const transferOpen = ref(false)
/** 打开面板时的预选参数：{deviceId, projectKey} 或 null（未预选，从零开始挑设备） */
export const transferPreset = ref(null)

export function openTransfer(preset) {
  transferPreset.value = preset || null
  transferOpen.value = true
}

export function closeTransfer() {
  transferOpen.value = false
  transferPreset.value = null
}

// ==================== 常量 ====================

/** 单文件上限（服务端 MAX_TRANSFER_BYTES 同款，nginx 单请求上限同款） */
export const MAX_TRANSFER_BYTES = 200 * 1024 * 1024

// ==================== 请求 ID ====================

/**
 * client 生成的幂等键。优先 crypto.randomUUID；不可用环境（旧 webview）回退
 * 时间戳+随机 hex，仍要落在服务端围栏 `^[A-Fa-f0-9-]{8,64}$` 之内。
 */
export function newRequestId() {
  try {
    if (typeof crypto !== 'undefined' && crypto.randomUUID) return crypto.randomUUID()
  } catch (e) {
    // 回退拼接
  }
  let tail = ''
  for (let i = 0; i < 16; i++) tail += Math.floor(Math.random() * 16).toString(16)
  return `${Date.now().toString(16)}-${tail}`
}

// ==================== API 封装 ====================

function headers(token) {
  return { 'Content-Type': 'application/json', 'X-Session-Id': token || '', 'X-App-Language': getLangTag() }
}

/** 没拿到服务端的答复（断网、网关报错、回应不完整）：那边可能已经办成了，也可能没有。 */
function unanswered(message) {
  return Object.assign(new Error(message), { unanswered: true })
}

const RESEND_DELAYS_MS = [500, 1500]

/** 没拿到答复就把同一个请求再发一遍，只用于服务端按编号认得出是同一件事的请求；服务端明确拒绝的不重发。 */
async function resendUnanswered(send) {
  for (const delay of RESEND_DELAYS_MS) {
    try {
      return await send()
    } catch (e) {
      if (!e.unanswered) throw e
      await sleep(delay)
    }
  }
  return send()
}

/**
 * 信封解析：服务端错误一律 HTTP 200 + {code:1,message}（现网中转约定），
 * message 是给用户看的文案（余额不足/设备不在线/未开通等），原样抛出即可。
 */
async function readEnvelope(resp) {
  if (!resp.ok) {
    const message = t('transferHttpFailed', { status: resp.status })
    // 502 不重发，不管是谁答的（dev-board#3198）
    throw resp.status >= 500 && resp.status !== 502 ? unanswered(message) : new Error(message)
  }
  let data
  try {
    data = await resp.json()
  } catch (e) {
    throw unanswered(t('transferBadResponse'))
  }
  if (!data || data.code !== 0) {
    // 存不进云项目的两种原因：服务端那句是含计费与扩容的通用文案，这里只说原因和用户能做什么。
    if (data?.reason === 'NO_CLOUD_SPACE') throw new Error(t('transferNoCloudSpace'))
    if (data?.reason === 'QUOTA_FULL') throw new Error(t('transferCloudSpaceFull'))
    const message = data && data.message ? String(data.message) : ''
    throw new Error(message || t('transferBadResponse'))
  }
  return data
}

async function getJson(base, path, token) {
  let resp
  try {
    resp = await maintenanceFetch(`${base}${path}`, { headers: headers(token) })
  } catch (e) {
    if (e?.maintenance || e?.maybeProcessed) throw e
    throw unanswered(t('transferBackendUnreachable'))
  }
  return readEnvelope(resp)
}

async function postJson(base, path, token, body) {
  let resp
  try {
    resp = await maintenanceFetch(`${base}${path}`, {
      method: 'POST',
      headers: headers(token),
      body: JSON.stringify(body || {})
    })
  } catch (e) {
    if (e?.maintenance || e?.maybeProcessed) throw e
    throw unanswered(t('transferBackendUnreachable'))
  }
  return readEnvelope(resp)
}

function requireBase(serverUrl) {
  const base = normalizeBaseUrl(serverUrl)
  if (!base) throw new Error(t('apiServerUrlEmpty'))
  return base
}

/**
 * 价钱（分，可带小数）→ 金额数字（不带货币符号），按界面语言写数字；没有价、不是数或超出 0、1e-10 到 1e11 分给 null。
 * 与桌面端 frontend/src/utils/paidTranscribeConfirm.js 的 exactCentsToCreditsText 同一算法，两处一起改。
 */
export function creditsText(cents, locale = getLangTag()) {
  if (typeof cents !== 'number' || !(cents === 0 || (cents >= 1e-10 && cents <= 1e11))) return null
  const credits = cents / 100
  const digits = cents === 0 ? 2 : Math.max(2, 1 - Math.floor(Math.log10(credits)))
  return new Intl.NumberFormat(locale, { minimumFractionDigits: 2, maximumFractionDigits: digits }).format(credits)
}

/** 币种只认这次报价带的；没有或不认识就当查不到价格，不猜（dev-board#2827） */
const CURRENCY_SIGN = new Map([['CNY', '¥'], ['USD', '$']])

/**
 * GET /api/mobile/transfer/quote?bytes=N → {credits, balanceCents, priceText}；credits 是分，显示用 priceText（带币种）。查不到价格就抛错。
 * 拉取要存进云项目，带上 saveProjectId：存不进时服务端直接拒绝，不给报价。
 */
export async function fetchQuote({ serverUrl, token }, bytes, saveProjectId = null) {
  const base = requireBase(serverUrl)
  const target = saveProjectId == null ? '' : `&saveProjectId=${encodeURIComponent(saveProjectId)}`
  const data = await getJson(base, `/api/mobile/transfer/quote?bytes=${encodeURIComponent(bytes)}${target}`, token)
  const text = creditsText(data.exactCents != null ? data.exactCents : data.credits)
  const sign = CURRENCY_SIGN.get(data.currency)
  if (text === null || !sign) throw new Error(t('transferPriceUnavailable'))
  return { credits: data.credits, balanceCents: data.balanceCents != null ? data.balanceCents : null, priceText: sign + text }
}

/** POST /api/mobile/transfer/list {deviceId, projectKey, requestId} → id */
export async function createList({ serverUrl, token }, { deviceId, projectKey, requestId }) {
  const base = requireBase(serverUrl)
  const data = await postJson(base, '/api/mobile/transfer/list', token, { deviceId, projectKey, requestId })
  return data.id
}

/** GET /api/mobile/transfer/{id} → transfer 详情 */
export async function fetchTransfer({ serverUrl, token }, id) {
  const base = requireBase(serverUrl)
  const data = await getJson(base, `/api/mobile/transfer/${encodeURIComponent(id)}`, token)
  return data.transfer
}

/** POST /api/mobile/transfer/pull {...} → {id, credits}（撞既有 requestId 幂等回既有行；saveProjectId 存不进时扣费前拒绝） */
export async function createPull({ serverUrl, token }, { deviceId, projectKey, remoteFileId, fileName, fileSize, requestId, saveProjectId }) {
  const base = requireBase(serverUrl)
  const data = await resendUnanswered(() => postJson(base, '/api/mobile/transfer/pull', token, {
    deviceId, projectKey, remoteFileId, fileName, fileSize, requestId, saveProjectId
  }))
  return { id: data.id, credits: data.credits }
}

/** POST /api/mobile/transfer/{id}/save-to-project {projectId} → {fileId, name} */
export async function saveToProject({ serverUrl, token }, id, projectId) {
  const base = requireBase(serverUrl)
  const data = await resendUnanswered(() => postJson(base, `/api/mobile/transfer/${encodeURIComponent(id)}/save-to-project`, token, { projectId }))
  return { fileId: data.fileId, name: data.name }
}

/** POST /api/mobile/transfer/push {...} → {id, credits} */
export async function createPush({ serverUrl, token }, { targetDeviceId, projectKey, fileId, requestId }) {
  const base = requireBase(serverUrl)
  const data = await postJson(base, '/api/mobile/transfer/push', token, {
    targetDeviceId, projectKey, fileId, requestId
  })
  return { id: data.id, credits: data.credits }
}

/** POST /api/mobile/transfer/{id}/cancel（LIST/PULL 的 PENDING 态可取消，触发退款） */
export async function cancelTransfer({ serverUrl, token }, id) {
  const base = requireBase(serverUrl)
  await postJson(base, `/api/mobile/transfer/${encodeURIComponent(id)}/cancel`, token, {})
}

/**
 * 当前项目文件清单，供投送 tab 选源文件用（GET /api/projects/{pid}/files?tree=true）。
 * 与 api.js 的 fetchProjectFiles 同一个端点，但那份是给聊天附件场景拍平的，
 * 丢了 fileSize——投送报价要按字节数算，这里另起一份轻量拉取保留 size。
 * 失败静默回空数组，与 api.js 同款降级口径。
 */
export async function fetchLocalProjectFiles({ serverUrl, token }, projectId) {
  const base = normalizeBaseUrl(serverUrl)
  if (!base || !projectId) return []
  try {
    const resp = await maintenanceFetch(`${base}/api/projects/${encodeURIComponent(projectId)}/files?tree=true`, {
      headers: headers(token)
    })
    if (!resp.ok) return []
    let data = await resp.json()
    if (data && typeof data === 'object' && 'data' in data) data = data.data
    const flat = []
    const walk = (nodes) => {
      for (const n of (Array.isArray(nodes) ? nodes : [])) {
        if (!n) continue
        const isDir = n.isFolder || n.isDir || n.fileType === 'folder'
        if (!isDir && n.id != null) {
          flat.push({ id: n.id, name: n.name || String(n.id), size: Number(n.fileSize) || 0 })
        }
        if (Array.isArray(n.children)) walk(n.children)
      }
    }
    walk(data)
    return flat
  } catch (e) {
    return []
  }
}

// ==================== 轮询 ====================

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

/**
 * 轮询直到 fn() 返回真值（终态）或超时。
 * fn 自己判定「是否到终态」——不同流程（LIST 等 DONE/FAILED，PULL 等 STAGED/FAILED/EXPIRED）
 * 的终态集合不同，交给调用方在 fn 内部判断，pollUntil 只管节奏与超时。
 */
export async function pollUntil(fn, { intervalMs = 3000, timeoutMs } = {}) {
  const deadline = timeoutMs ? Date.now() + timeoutMs : 0
  for (;;) {
    const result = await fn()
    if (result) return result
    if (deadline && Date.now() >= deadline) throw new Error(t('transferPollTimeout'))
    await sleep(intervalMs)
  }
}
