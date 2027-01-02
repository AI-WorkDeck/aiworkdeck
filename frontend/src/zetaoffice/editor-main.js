// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// editor-main.js — entry for the embedded LibreOffice editor page that runs
// INSIDE the isolated <webview>. Epic #43.
//
// Bundled by the dedicated Vite build (frontend/vite.zetaoffice.config.js), NOT
// by uni-app: uni-app's h5 build won't let a static/ page import src/ modules,
// so this page is its own self-contained bundle that pulls in the verified
// product composables (startEditorEndpoint -> bootZetaOffice + executor +
// serveExecutor). The build output (dist/zetaoffice/) ships in the desktop app
// and is loaded by <webview partition="persist:zetaoffice"> (isolated by
// desktop/main/zetaoffice-session.js).
//
// Transport auto-detect keeps the page verifiable OUTSIDE Electron too: in an
// Electron <webview> it talks to the host over ipcRenderer; in a plain browser /
// iframe it falls back to window.parent.postMessage, so the Phase 0 spike (and a
// browser) can drive it the same way the host will.

import { attachReviewBalloons } from '../composables/zetaOfficeReviewBalloons.js'
import { bundledFontsFor } from './bundled-fonts.js'
import { attachReviewHover } from '../composables/zetaOfficeReviewHover.js'
import { attachCommentShading } from '../composables/zetaOfficeCommentShading.js'
let reviewBalloons = null
let reviewHover = null
let commentShading = null

import { startEditorEndpoint } from '../composables/zetaOfficeEditorEndpoint.js'
import { attachDocumentLinkClicks } from '../composables/zetaOfficeLinkClick.js'
import { placeCaretAtDrop } from '../composables/zetaOfficeEvidenceDrop.js'
import { createInputOrder, isOrderedInput, movesCaret } from '../composables/zetaOfficeInputOrder.js'
import { attachSelectionDrag } from '../composables/zetaOfficeSelectionDrag.js'
import { installFocusGuard } from '../composables/zetaOfficeFocusGuard.js'
import { attachImeOverlay } from '../composables/zetaOfficeImeOverlay.js'
import { attachWritingAssistance } from '../composables/zetaOfficeCompletion.js'
import { attachSemanticWritingPanel } from '../composables/semanticWritingPanel.js'
import { loadGuestEditorDictionary } from './guestLocale.js'
import { attachInlineReview } from '../composables/zetaOfficeInlineReview.js'
// 光标邻域半径的单一出处：宿主侧 matchEntityAt 用同一个默认值做窗口截取，
// 两边不一致会让「实体名明明就在光标上却匹配不到」（纯数据模块，不带 Vue/uni）。
import { CURSOR_RADIUS } from '../utils/insightMatch.js'
import { keyMayChangeText, charactersOf } from '../utils/unsavedTyping.js'

// Electron renderer require is a runtime property access (NOT a static import),
// so the bundler leaves it alone and the browser fallback path stays clean.
function getIpcRenderer() {
  try {
    if (typeof window !== 'undefined' && typeof window.require === 'function') {
      return window.require('electron').ipcRenderer
    }
  } catch (e) { /* not Electron */ }
  return null
}

// {send, subscribe} over the host boundary — Electron <webview> IPC if present,
// else postMessage to the parent (browser/iframe/spike harness).
function pickTransport() {
  // Preferred Electron <webview> path: the webview preload
  // (desktop/preload/zetaoffice-webview-preload.js) exposes a fixed-shape bridge
  // over contextBridge (contextIsolation stays ON). Already {send, subscribe}.
  if (typeof window !== 'undefined' && window.zetaHostBridge) {
    return window.zetaHostBridge
  }
  // Legacy fallback: nodeIntegration webview where window.require is available.
  const ipc = getIpcRenderer()
  if (ipc) {
    return {
      send: (m) => ipc.sendToHost('lo-relay', m),
      subscribe: (h) => {
        const f = (_e, m) => h(m)
        ipc.on('lo-relay', f)
        return () => ipc.removeListener('lo-relay', f)
      },
    }
  }
  // <iframe> 路径（Web 服务器版 / 鸿蒙浏览器）。宿主与本页同源是部署硬前提
  // （deploy/web/nginx.conf.example：站点与 /zetaoffice/ 同 origin + 全站 COOP/COEP），
  // 所以收发都钉死在 location.origin：'*' 会把文档内容和编辑器指令暴露给任何把
  // 本页嵌进去的第三方页面，也会让任何页面能伪造 lo-relay 指令改用户的文档。
  const target = window.parent && window.parent !== window ? window.parent : window
  const origin = window.location.origin
  return {
    send: (m) => target.postMessage(m, origin),
    subscribe: (h) => {
      const f = (e) => {
        if (e.source !== target) return
        if (e.origin !== origin) return
        h(e.data)
      }
      window.addEventListener('message', f)
      return () => window.removeEventListener('message', f)
    },
  }
}

// Runtime-configurable asset locations (query string), so the same bundle works
// against the CDN LOWA in dev and a self-hosted bundle in the packaged app.
const q = new URLSearchParams(location.search)
// Tab-switch activation gate (dev-board#3089): background keep-alive tabs and
// pre-warmed spares start inactive (or receive set-active:false) and must never
// accept keyboard input or steal focus until activated by the host.
let editorActive = q.get('active') !== '0'
let editorActiveEpoch = 0
let editorMaxEpoch = 0
let editorActivatedAtWallMs = 0
let editorDeactivatedAtWallMs = 0
const guestHasFocus = () => (typeof document.hasFocus === 'function' ? !!document.hasFocus() : true)
const isGuestControlVisible = (el) => {
  if (!el || el.isConnected === false || el.hidden === true) return false
  if (typeof el.closest === 'function' && el.closest('[hidden], [aria-hidden="true"]')) return false
  try {
    const style = typeof window !== 'undefined' && typeof window.getComputedStyle === 'function' ? window.getComputedStyle(el) : null
    if (style && (style.display === 'none' || style.visibility === 'hidden')) return false
  } catch (_) {}
  return true
}
const hasGuestSubControlFocus = (overlayInput) => {
  const a = document.activeElement
  if (!a || a === document.body || a === document.documentElement) return false
  if (overlayInput && a === overlayInput) return false
  if (!isGuestControlVisible(a)) return false
  const tag = String(a.tagName || '').toUpperCase()
  if (tag === 'CANVAS') return false
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || tag === 'OPTION' || a.isContentEditable) return true
  const role = typeof a.getAttribute === 'function' ? String(a.getAttribute('role') || '').toLowerCase() : ''
  if (role === 'textbox' || role === 'searchbox' || role === 'combobox' || role === 'spinbutton') return true
  if (typeof a.closest === 'function' && a.closest('.awd-rb-card, .awd-rb-editor, .awd-rb-list')) return true
  return false
}
const guestEventWallMs = (e) => {
  const ts = Number(e?.timeStamp)
  if (!Number.isFinite(ts) || ts <= 0) return null
  const cur = (typeof performance !== 'undefined' && Number.isFinite(performance.timeOrigin) && performance.timeOrigin > 1e12)
    ? performance.timeOrigin + performance.now()
    : Date.now()
  if (ts > 1e12) return Math.abs(ts - cur) <= 60000 ? ts : null
  const origin = (typeof performance !== 'undefined' && Number.isFinite(performance.timeOrigin) && performance.timeOrigin > 1e12)
    ? performance.timeOrigin
    : 0
  if (!origin) return null
  const wall = origin + ts
  return Math.abs(wall - cur) <= 60000 ? wall : null
}
for (const evName of ['keydown', 'keypress', 'keyup', 'beforeinput', 'compositionstart', 'compositionupdate', 'compositionend']) {
  window.addEventListener(evName, (e) => {
    if (editorActive) return
    if (editorDeactivatedAtWallMs) {
      const wall = guestEventWallMs(e)
      if (wall != null && wall <= editorDeactivatedAtWallMs + 5) return
    }
    // Typed after this file was left, but the keyboard was still here: name the character instead of dropping it silently.
    if (e.type === 'keydown' && !e.ctrlKey && !e.metaKey && !e.altKey && typeof e.key === 'string' && Array.from(e.key).length === 1) {
      try { hostTransport.send({ __lo: 'lo-relay', type: 'stale-input', text: e.key, late: true }) } catch (_) {}
    }
    e.preventDefault()
    e.stopPropagation()
    if (typeof e.stopImmediatePropagation === 'function') e.stopImmediatePropagation()
  }, true)
}
window.addEventListener('pointerdown', (e) => {
  if (editorActive || !e.isTrusted) return
  editorActive = true
  editorDeactivatedAtWallMs = 0
  // A stalled page handles the click late: keys typed after the click itself belong to this document (dev-board#3089).
  editorActivatedAtWallMs = guestEventWallMs(e) || 0
  try { activeOverlay?.setActive?.(true, { epoch: editorActiveEpoch, focus: false, activatedAtWallMs: editorActivatedAtWallMs }) } catch (_) {}
  try { hostTransport.send({ __lo: 'lo-relay', type: 'active-recovered', epoch: editorActiveEpoch }) } catch (_) {}
}, true)
const notifyHostGuestFocused = () => {
  if (!editorActive) return
  try { hostTransport.send({ __lo: 'lo-relay', type: 'guest-focused', epoch: editorActiveEpoch }) } catch (_) {}
}
window.addEventListener('focus', notifyHostGuestFocused)
document.addEventListener('focusin', notifyHostGuestFocused, true)
// The app locale's editor dictionary for self-drawn panels; resolves long before the engine boots and they attach.
let guestEditorDictionary = null
if (q.get('applang')) loadGuestEditorDictionary(q.get('applang')).then(d => { guestEditorDictionary = d })
const VERIFY = q.get('verify') === '1'

// ---- 深浅主题（dev-board#273）----------------------------------------------
// 初值来自 ?theme=（editor.html 头部内联脚本已抢先挂了 class，防白闪）；宿主
// 切换主题时经 lo-relay 推 {type:'set-theme'}。页面底色走 class，引擎的
// AppBackground 走 set_app_theme 命令——executor 就绪前先记账，ready 后补一发。
let currentTheme = q.get('theme') === 'dark' ? 'dark' : 'light'
// Theme skins (patrol 1205-1610): the host's set-theme carries the skin's --awd-* overrides for the current
// mode; they go inline on <html>, over this page's own token table. {} or none restores the defaults.
let skinTokenKeys = []
const SKIN_VALUE = /^[^;{}<>]{1,200}$/
function applySkinTokens(tokens) {
  const style = document.documentElement.style
  for (const key of skinTokenKeys) style.removeProperty(key)
  skinTokenKeys = []
  for (const [key, value] of Object.entries(tokens && typeof tokens === 'object' ? tokens : {})) {
    if (/^--awd-[a-z0-9-]+$/.test(key) && typeof value === 'string' && SKIN_VALUE.test(value)) { style.setProperty(key, value); skinTokenKeys.push(key) }
  }
}
let themeExecutor = null
function applyTheme(theme) {
  currentTheme = theme === 'dark' ? 'dark' : 'light'
  try { document.documentElement.classList.toggle('theme-dark', currentTheme === 'dark') } catch (e) { /* ignore */ }
  if (themeExecutor) {
    themeExecutor.executeCommand('set_app_theme', { mode: currentTheme })
      .catch((e) => console.warn('[zeta-editor] set_app_theme failed:', e))
  }
}

// Standalone verification panel (?verify=1): a few buttons + an IME field that
// drive the booted executor DIRECTLY (no host), so the editor can be exercised
// inside the dedicated verification window (desktop/main/zetaoffice-verify.js)
// of a packaged build. In normal (webview) mode the panel stays hidden and the
// endpoint just serves the host over the transport.
function vlog(m) {
  const el = document.getElementById('vlog')
  if (!el) return
  el.classList.add('on')
  el.textContent += m + '\n'
  el.scrollTop = el.scrollHeight
}

function wireVerifyPanel(executor) {
  const panel = document.getElementById('verify')
  if (panel) panel.classList.add('on')
  const status = document.getElementById('vstatus')
  const ime = document.getElementById('vime')
  const bIns = document.getElementById('vinsert')
  const bRep = document.getElementById('vreplace')
  const bSel = document.getElementById('vsel')
  const bExp = document.getElementById('vexport')
  if (status) status.textContent = '就绪 / ready ✓'
  for (const b of [ime, bIns, bRep, bSel, bExp]) if (b) b.disabled = false

  const run = async (label, action, params) => {
    vlog('▶ ' + label + ' …')
    try { vlog('  ← ' + JSON.stringify(await executor.executeCommand(action, params))) }
    catch (e) { vlog('  ✗ ' + (e && e.message ? e.message : e)) }
  }
  if (bIns) bIns.onclick = () => run('插入示例', 'insert_at_cursor',
    { text: '本协议由甲方与乙方于本日签订；协议自双方签署之日起生效。' })
  if (bRep) bRep.onclick = () => run('查找替换 协议→合同 (redline)', 'find_replace',
    { findText: '协议', replaceText: '合同', replaceAll: true })
  if (bSel) bSel.onclick = () => run('读选区', 'get_selection', {})
  // Track E save-pipeline verification: export the live document as .docx bytes
  // (the exact worker path the host's 保存 uses), assert the ZIP magic, and hand
  // the file to the browser so a human can open it in Word/LibreOffice.
  if (bExp) bExp.onclick = async () => {
    vlog('▶ export_document …')
    try {
      const res = await executor.executeCommand('export_document', { name: 'verify-export.docx' })
      if (!res || !res.success) throw new Error((res && res.message) || 'no success')
      const raw = res.bytes
      const u8 = raw instanceof Uint8Array ? raw
        : raw instanceof ArrayBuffer ? new Uint8Array(raw)
        : raw && raw.buffer instanceof ArrayBuffer ? new Uint8Array(raw.buffer, raw.byteOffset || 0, raw.byteLength)
        : Array.isArray(raw) ? new Uint8Array(raw) : null
      if (!u8 || !u8.length) throw new Error('no bytes in result')
      const magicOk = u8[0] === 0x50 && u8[1] === 0x4b // 'PK' — docx is a ZIP
      vlog('  ← ' + u8.length + ' bytes, ZIP magic ' + (magicOk ? 'OK (PK)' : 'BAD: ' + u8[0] + ',' + u8[1]))
      const a = document.createElement('a')
      a.href = URL.createObjectURL(new Blob([u8], { type: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document' }))
      a.download = 'verify-export.docx'
      a.click()
      setTimeout(() => URL.revokeObjectURL(a.href), 30000)
      vlog('  ← 已触发下载 verify-export.docx——请用 Word/LibreOffice 打开核对内容')
    } catch (e) { vlog('  ✗ ' + (e && e.message ? e.message : e)) }
  }

  // IME: commit composed/typed text into the document at the cursor.
  if (ime) {
    let composing = false, skipNext = false
    const commit = (t) => { if (t) run('IME 插入「' + t + '」', 'insert_at_cursor', { text: t }); ime.value = '' }
    ime.addEventListener('compositionstart', () => { composing = true })
    ime.addEventListener('compositionend', (e) => { composing = false; skipNext = true; commit(e.data) })
    ime.addEventListener('input', (e) => {
      if (composing) return
      if (skipNext) { skipNext = false; return }
      commit(e.data != null ? e.data : ime.value)
    })
  }
}

// One transport instance, reused to both serve the host AND signal readiness.
const hostTransport = pickTransport()

// Embedded only: opened on its own (dev harness) the page has no host whose keyboard it could take.
const focusGuard = window.zetaHostBridge || getIpcRenderer() || window.parent !== window ? installFocusGuard(window) : null

// (#79) Hyperlink clicks: when LO opens a document hyperlink it lands on the
// page's window.open. Inside the isolated <webview> a popup can't open anything
// useful anyway — forward the URL to the HOST over the same lo-relay transport,
// where project-overview routes it (checkba:// internal links → 关联文件/网核
// 定位, http(s) → workspace browser tab). Wrapped BEFORE boot so no click races.
try {
  const nativeOpen = window.open ? window.open.bind(window) : null
  window.open = (url, name, feats) => {
    const u = url ? String(url) : ''
    if (u) {
      try { hostTransport.send({ __lo: 'lo-relay', type: 'open-url', url: u }); return null } catch (e) { /* fall through */ }
    }
    return nativeOpen ? nativeOpen(url, name, feats) : null
  }
} catch (e) { console.error('[zeta-editor] window.open hook failed:', e) }

// (dev-board#171) 拖拽建链：原生拖拽的命中目标是本客体页（Electron 的 guest view
// 在原生 DnD 命中测试里先于宿主 DOM），宿主的 .libre-evidence-drop 对真实鼠标
// 拖拽永远收不到 dragover/drop——那条路只有合成事件能走到。本页过去没有任何
// 拖拽处理，drop 被浏览器默认拒绝：用户把文件拖到画布上松手，什么都不发生。
// 这里代收：dragover 放行（否则光标一直是「禁止」）、drop 把载荷经 lo-relay
// 转发给宿主。有选中文字时锚点仍是选区、与松手位置无关；没有选区时先把光标挪到
// 松手处再转发，宿主在那里插入可见锚点文字建链（dev-board#1887）。
let dropExecutor = null
try {
  document.addEventListener('dragover', (e) => {
    e.preventDefault()
    try {
      if (e.dataTransfer) {
        e.dataTransfer.dropEffect = e.dataTransfer.effectAllowed === 'copy' ? 'copy' : 'link'
      }
    } catch (err) { /* ignore */ }
  }, true)
  document.addEventListener('drop', (e) => {
    e.preventDefault()
    let payload = ''
    try {
      const dt = e.dataTransfer
      payload = dt ? (dt.getData('application/x-checkba-file') || dt.getData('text/checkba-file-json') || '') : ''
    } catch (err) { payload = '' }
    const relay = () => {
      try { hostTransport.send({ __lo: 'lo-relay', type: 'evidence-drop', payload }) }
      catch (err) { console.error('[zeta-editor] evidence-drop relay failed:', err) }
    }
    placeCaretAtDrop({
      canvas: document.getElementById('qtcanvas'), clientX: e.clientX, clientY: e.clientY,
      execute: dropExecutor ? (action, params) => dropExecutor.executeCommand(action, params) : null,
    }).catch(() => false).then(relay)
  }, true)
} catch (e) { console.error('[zeta-editor] drop hook failed:', e) }

// (autosave) The worker posts one 'modified' per document change (typed / IME /
// AI command — see installModifyListener in office_thread.js). The host only
// needs an edge to debounce-save on, so throttle the relay to 1/500ms.
let inlineReview = null
let selectionDrag = null
let lastModifiedRelay = 0
function relayCommentRequest(documentSeq) {
  try {
    hostTransport.send({ __lo: 'lo-relay', type: 'comment-request',
      ...(documentSeq != null ? { documentSeq } : {}) })
  } catch (e) { /* ignore */ }
}
function relayModified(d) {
  if (!d || !d.cmd) return
  if (d.cmd === 'structure_changed') {
    try { hostTransport.send({ __lo: 'lo-relay', type: 'structure-changed', documentSeq: d.documentSeq }) } catch (e) { /* ignore */ }
    return
  }
  if (d.cmd === 'doc-loaded') {
    if (relayModified._timer) { clearTimeout(relayModified._timer); relayModified._timer = 0 }
    lastModifiedRelay = 0
    return
  }
  if (d.cmd === 'save-snapshot') {
    // The first edit after this export must reach the host even if the previous
    // edit was within the ordinary 500 ms throttle window.
    if (relayModified._timer) { clearTimeout(relayModified._timer); relayModified._timer = 0 }
    lastModifiedRelay = 0
    try { hostTransport.send({ __lo: 'lo-relay', type: 'save-snapshot', saveSnapshotId: d.saveSnapshotId }) } catch (e) { /* ignore */ }
    return
  }
  // Ctrl+Z or "Reject Change" handled by the engine itself never passes the executor (dev-board#2793)
  if (d.cmd === 'undone') {
    try { hostTransport.send({ __lo: 'lo-relay', type: 'changes-withdrawn' }) } catch (e) { /* ignore */ }
    return
  }
  // it is not known in which revision view the step was recorded, so it was not undone (office_thread.js undoPlace)
  if (d.cmd === 'undo-refused') {
    try { hostTransport.send({ __lo: 'lo-relay', type: 'undo-refused' }) } catch (e) { /* ignore */ }
    return
  }
  // a Calc cell holds typed input the model does not have yet, or no longer does (dev-board#2825)
  if (d.cmd === 'cell-edit') {
    try { hostTransport.send({ __lo: 'lo-relay', type: 'cell-edit', editing: d.editing === true, documentSeq: d.documentSeq }) } catch (e) { /* ignore */ }
    return
  }
  // part of what was typed is not in the document (dev-board#3203)
  if (d.cmd === 'typed-short') {
    try { hostTransport.send({ __lo: 'lo-relay', type: 'typed-short', typed: d.typed, missing: d.missing, text: d.text }) } catch (e) { /* ignore */ }
    return
  }
  if (d.cmd === 'comment-request') { relayCommentRequest(d.documentSeq); return }
  // the caret could not be put back after a crash: typing is refused until a click in the document
  if (d.cmd === 'input-held') {
    try { hostTransport.send({ __lo: 'lo-relay', type: 'input-held', held: d.held === true }) } catch (e) { /* ignore */ }
    return
  }
  // 原生「导出为 PDF」入口被 worker 拦下（dev-board#886）：宿主取字节并下载
  if (d.cmd === 'export-pdf-request') {
    try { hostTransport.send({ __lo: 'lo-relay', type: 'export-pdf-request', source: d.source || '' }) } catch (e) { /* ignore */ }
    return
  }
  if (d.cmd === 'sel_changed') { selectionDrag?.refreshSelection(); relaySelection(); return }
  if (d.cmd !== 'modified') return
  reviewBalloons?.documentChanged()
  reviewHover?.documentChanged()
  commentShading?.documentChanged()
  inlineReview?.documentChanged()
  const now = Date.now()
  const since = now - lastModifiedRelay
  if (since < 500) {
    // Trailing send: never silently drop a cell commit / edit that falls inside the 500 ms window (dev-board#3081).
    if (!relayModified._timer) {
      relayModified._timer = setTimeout(() => {
        relayModified._timer = 0
        lastModifiedRelay = Date.now()
        try { hostTransport.send({ __lo: 'lo-relay', type: 'modified' }) } catch (e) { /* ignore */ }
      }, 500 - since)
    }
    return
  }
  if (relayModified._timer) { clearTimeout(relayModified._timer); relayModified._timer = 0 }
  lastModifiedRelay = now
  try { hostTransport.send({ __lo: 'lo-relay', type: 'modified' }) } catch (e) { /* ignore */ }
}

// A key that landed on the page around the document (dev-board#3203). Its time came from another process.
const tellKeyOwner = (ask, found) => hostTransport.send({ __lo: 'lo-relay', type: 'host-key-owner', ask, ...found })
let takeHostKey = (msg) => { if (msg.ask) tellKeyOwner(msg.ask, {}); else refuseTyped(msg.text, msg.documentGeneration) }
// The host replies on the same relay as its key and missed-press notifications.
// A timeout must refuse the key, not send it late when an old reply arrives.
let documentGeneration = ''
let loadAttempt = 0, loading = false, inputEpoch = 0
let invalidateWorkerInput = () => {}
const closedMasks = new Map()
const activeMasks = new Map()
let newestMask = 0
let pressQuery = 0
const pressAnswers = new Map()
let cancelInputChecks = () => {}
function cancelPressQueries() {
  for (const answer of pressAnswers.values()) answer(false)
  cancelInputChecks()
  invalidateWorkerInput(++inputEpoch)
}
function confirmPress(at) {
  const keyAt = Math.round(performance.timeOrigin + at)
  const ask = ++pressQuery
  return new Promise(resolve => {
    const timer = setTimeout(() => { pressAnswers.delete(ask); resolve(false) }, 1500)
    pressAnswers.set(ask, msg => {
      clearTimeout(timer)
      pressAnswers.delete(ask)
      const local = !focusGuard && msg?.type === 'check-press'
      const current = msg && !!documentGeneration && msg.documentGeneration === documentGeneration && msg.keyAt === keyAt
      if (current && msg.at) takeMissedPress(msg.at)
      // Protocol negotiation is not a press receipt. An armed host has to
      // lock this guest before exposing the mask; it cannot grant a key.
      if (current && msg.type === 'mask-managed') {
        resolve({ protectedByMask: !activeMasks.size })
      } else resolve({ ordered: !!current && (local || (msg.ordered === true && msg.at === 0)) })
    })
    try { hostTransport.send({ __lo: 'lo-relay', type: 'check-press', ask, keyAt, documentGeneration })?.catch?.(() => pressAnswers.get(ask)?.(false)) }
    catch (_) { pressAnswers.get(ask)?.(false) }
  })
}
let takeMissedPress = () => {} // a press on the document that a dialog over it took; 0: no longer
function refuseTyped(text, documentGeneration) {
  try { hostTransport.send({ __lo: 'lo-relay', type: 'input-error', documentGeneration, code: 'INPUT_NOT_TAKEN', refused: true, text }) } catch (_) { /* ignore */ }
}

// Only real input resets the save idle window; toolbar reads and thumbnails do not.
let lastInteractionRelay = 0
for (const event of ['keydown', 'pointerdown', 'wheel']) {
  document.addEventListener(event, e => {
    if (!e.isTrusted || (typeof editorActive !== 'undefined' && !editorActive)) return
    // moved: the caret may be somewhere else now, so the place noted for a crash is out of date
    const moved = event === 'pointerdown' || (event === 'keydown' && (e.ctrlKey || e.metaKey || /^(Arrow|Home$|End$|Page|Enter$|Tab$|Backspace$|Delete$)/.test(e.key || '')))
    // text: the character, when it was typed for the document and not into a card or a box of this page
    const text = event === 'keydown' && keyMayChangeText(e) && !e.isComposing && e.keyCode !== 229 && !e.ctrlKey && !e.metaKey && Array.from(e.key || '').length === 1 && !hasGuestSubControlFocus(activeOverlay?.element) ? e.key : ''
    try { hostTransport.send({ __lo: 'lo-relay', type: 'user-input', ...(event === 'keydown' && keyMayChangeText(e) ? { edit: true, characters: charactersOf(e) } : {}), ...(text ? { text } : {}), moved }) } catch (_) {}
    if (Date.now() - lastInteractionRelay < 100) return
    lastInteractionRelay = Date.now()
    try { hostTransport.send({ __lo: 'lo-relay', type: 'interaction' }) } catch (_) {}
  }, { capture: true, passive: true })
}
// Mouse button state for the host's autosave (dev-board#2196): the engine drops mouse moves while an
// export runs, so a drag that overlaps one loses its whole selection. Not throttled: one per press/release.
for (const event of ['pointerdown', 'pointerup', 'pointercancel']) {
  document.addEventListener(event, e => {
    if (!e.isTrusted) return
    try { hostTransport.send({ __lo: 'lo-relay', type: 'pointer', down: event === 'pointerdown' }) } catch (_) {}
  }, { capture: true, passive: true })
}

// (自建工具栏) 光标/选区动了 → 宿主重读 get_ui_state 刷新激活态。两个来源：
// worker 的 XSelectionChangeListener（盖选区类变化）与 IME 覆盖层的
// onCursorMoved（盖纯光标移动与画布点击，前者盖不住）。合流后节流 1/150ms，
// 免得连续方向键把通道打满。
let lastSelectionRelay = 0
let selectionTimer = 0
function relaySelection() {
  reviewBalloons?.cursorMoved()
  commentShading?.cursorMoved()
  const now = Date.now()
  const since = now - lastSelectionRelay
  if (since < 150) {
    // 尾随一发，保证最后一次移动的状态一定送到（否则连按方向键停下时是旧状态）
    if (!selectionTimer) selectionTimer = setTimeout(() => { selectionTimer = 0; relaySelection() }, 150 - since)
    return
  }
  lastSelectionRelay = now
  try { hostTransport.send({ __lo: 'lo-relay', type: 'selection' }) } catch (e) { /* ignore */ }
  relayCursorContext(null)
}

// (依据窗格, dev-board#182) 光标邻域上报。**默认不开**：宿主只有在「依据」窗格
// 真绑在这份文档上时才下发 {type:'insight-sub', enabled:true}，此前一次
// get_cursor_context 都不打——没开窗格的用户完全不受影响。
//
// 两个触发点：画布单击落定后（下面那段 link-click seam 里，带修饰键）与选区/光标
// 变化（relaySelection 里，不带修饰键）。后者再节流一层到 ≥400ms：光标移动比
// 工具栏激活态刷新贵得多（要过一次 worker 往返）。
let insightSub = false
let insightExecutor = null
let activeOverlay = null
let lastCursorRelay = 0
let cursorInFlight = false

// 宿主的审阅面板浮在画布右侧（dev-board#2533）：Writer 的右键菜单画在画布里，画布铺满时
// 靠近面板右键，菜单就画到面板底下去了。宿主告诉本页右侧被盖住多宽，画布让出这一条，
// 引擎按可见宽度摆菜单。改画布尺寸要等引擎空闲（导入导出或编辑途中不改，见下方 executeWithReview）。
let coverRight = 0
function setCoverRight(px) {
  const width = Math.max(0, Math.min(Math.round(Number(px) || 0), Math.max(0, window.innerWidth - 240)))
  coverRight = width
  const apply = () => {
    if (coverRight !== width) return
    document.documentElement.style.setProperty('--awd-cover-right', width + 'px')
  }
  const idle = insightExecutor && typeof insightExecutor.whenIdle === 'function' ? insightExecutor.whenIdle() : null
  if (idle && typeof idle.then === 'function') idle.then(apply, apply)
  else apply()
}
// Round-4 Bug #13: idle-gated bottom clearance so the floating 审 N pill sits below the canvas rather than over .docx text.
let coverBottom = 0
function setCoverBottom(px) {
  const height = Math.max(0, Math.min(Math.round(Number(px) || 0), 64))
  if (coverBottom === height) return
  coverBottom = height
  const apply = () => {
    if (coverBottom !== height) return
    document.documentElement.style.setProperty('--awd-cover-bottom', height + 'px')
  }
  const idle = insightExecutor && typeof insightExecutor.whenIdle === 'function' ? insightExecutor.whenIdle() : null
  if (idle && typeof idle.then === 'function') idle.then(apply, apply)
  else apply()
}

try {
  hostTransport.subscribe((msg) => {
    if (!msg || msg.__lo !== 'lo-relay') return
    if (msg.type === 'set-theme') { applyTheme(msg.theme); applySkinTokens(msg.tokens); return }
    if (msg.type === 'cover-right') { setCoverRight(msg.px); return }
    if (msg.type === 'press-checked' || msg.type === 'mask-managed' || (!focusGuard && msg.type === 'check-press')) {
      const answer = pressAnswers.get(msg.ask)
      if (!answer) return
      answer(msg)
      return
    }
    if ((msg.type === 'host-key' || msg.type === 'press-missed') &&
        (!editorActive || loading || !documentGeneration || msg.documentGeneration !== documentGeneration)) {
      if (msg.type === 'host-key') {
        if (msg.ask) tellKeyOwner(msg.ask, { written: false, lost: true, near: false })
        else refuseTyped(msg.text, msg.documentGeneration)
      }
      return
    }
    if (msg.type === 'host-key') { takeHostKey(msg); return }
    if (msg.type === 'press-missed') { takeMissedPress(msg.at); return }
    if (msg.type === 'set-active') {
      const nextActive = msg.active !== false
      const incomingEpoch = Number(msg.epoch) || 0
      if (nextActive && incomingEpoch > 0 && incomingEpoch < editorMaxEpoch) {
        try {
          hostTransport.send({
            __lo: 'lo-relay',
            type: 'active-ack',
            epoch: incomingEpoch,
            active: editorActive,
            focused: false,
            stale: true,
          })
        } catch (_) {}
        return
      }
      const wasActive = editorActive
      if (!nextActive) cancelPressQueries()
      editorActive = nextActive
      editorActiveEpoch = nextActive ? incomingEpoch : 0
      if (nextActive && incomingEpoch > editorMaxEpoch) editorMaxEpoch = incomingEpoch
      if (editorActive) {
        // Never back in time: a click may have activated this page after the switch this message is about.
        editorActivatedAtWallMs = Math.max(wasActive ? editorActivatedAtWallMs : 0, Number.isFinite(msg.activatedAtWallMs) ? msg.activatedAtWallMs : 0)
        editorDeactivatedAtWallMs = 0
      } else {
        editorDeactivatedAtWallMs = Number.isFinite(msg.deactivatedAtWallMs) ? msg.deactivatedAtWallMs : Date.now()
      }
      const subFocused = editorActive && hasGuestSubControlFocus(activeOverlay && activeOverlay.element)
      const shouldFocus = editorActive && msg.focus !== false && !subFocused
      const applyActive = () => {
        try {
          activeOverlay?.setActive?.(editorActive, {
            epoch: editorActiveEpoch,
            focus: shouldFocus,
            activatedAtWallMs: editorActivatedAtWallMs,
            deactivatedAtWallMs: editorDeactivatedAtWallMs,
          })
        } catch (_) {}
        if (shouldFocus) {
          try { window.focus() } catch (_) {}
          try { activeOverlay?.focus?.() } catch (_) {}
        }
      }
      if (shouldFocus && typeof focusGuard !== 'undefined' && focusGuard) focusGuard.allow(applyActive)
      else applyActive()
      if (!editorActive) {
        try { if (document.activeElement && document.activeElement.blur) document.activeElement.blur() } catch (_) {}
      }
      try {
        hostTransport.send({
          __lo: 'lo-relay',
          type: 'active-ack',
          epoch: editorActiveEpoch,
          active: editorActive,
          focused: editorActive && !!(activeOverlay && document.activeElement === activeOverlay.element) && guestHasFocus(),
          subControlFocused: subFocused,
        })
      } catch (_) {}
      return
    }
    if (msg.type === 'focus-editor') {
      const hasEpoch = msg.epoch != null && Number(msg.epoch) > 0
      const epoch = hasEpoch ? Number(msg.epoch) : editorActiveEpoch
      const epochStale = hasEpoch && ((editorActiveEpoch > 0 && epoch !== editorActiveEpoch) || epoch < editorMaxEpoch)
      if (!editorActive || epochStale) {
        try {
          hostTransport.send({
            __lo: 'lo-relay',
            type: 'focus-ack',
            epoch,
            active: editorActive,
            focused: false,
            stale: epochStale,
          })
        } catch (_) {}
        return
      }
      const subFocused = hasGuestSubControlFocus(activeOverlay && activeOverlay.element)
      if (!subFocused) {
        try { window.focus() } catch (_) {}
        const take = () => activeOverlay?.focus?.()
        try { typeof focusGuard !== 'undefined' && focusGuard ? focusGuard.allow(take) : take() } catch (_) {}
      }
      try {
        hostTransport.send({
          __lo: 'lo-relay',
          type: 'focus-ack',
          epoch,
          active: editorActive,
          focused: editorActive && !!(activeOverlay && document.activeElement === activeOverlay.element) && guestHasFocus(),
          subControlFocused: subFocused,
        })
      } catch (_) {}
      return
    }
    if (msg.type === 'paint-sync') {
      const id = msg.id
      const settleMs = Math.max(0, Math.min(180, Number(msg.settleMs) || 0))
      const reply = () => {
        try { hostTransport.send({ __lo: 'lo-relay', type: 'paint-sync-ack', id }) } catch (_) {}
      }
      const runFrames = () => {
        if (typeof requestAnimationFrame === 'function') {
          requestAnimationFrame(() => requestAnimationFrame(() => requestAnimationFrame(reply)))
        } else {
          setTimeout(reply, 0)
        }
      }
      if (settleMs > 0) setTimeout(runFrames, settleMs)
      else runFrames()
      return
    }
    if (msg.type !== 'insight-sub') return
    insightSub = !!msg.enabled
  })
} catch (e) { console.error('[zeta-editor] insight-sub subscribe failed:', e) }

function relayCursorContext(meta) {
  if (!insightSub || !insightExecutor) return
  // 点击那一路必须送到（用户刚点的就是它），光标移动那一路节流
  if (!meta) {
    const now = Date.now()
    if (now - lastCursorRelay < 400) return
    lastCursorRelay = now
  } else {
    lastCursorRelay = Date.now()
  }
  // 上一发还没回来时丢掉光标移动那一路（别把 worker 排满）；**点击那一路不丢**——
  // 用户刚点的就是它，丢了就是「Cmd+点击没反应」。
  if (cursorInFlight && !meta) return
  cursorInFlight = true
  insightExecutor.executeCommand('get_cursor_context', { radius: CURSOR_RADIUS })
    .then((r) => {
      if (!r || !r.success) return
      hostTransport.send({
        __lo: 'lo-relay',
        type: 'cursor-context',
        payload: {
          before: r.before || '', after: r.after || '', paragraph: r.paragraph || '',
          selectedText: r.selectedText || '', hasSelection: !!r.hasSelection,
          meta: meta || { metaKey: false, ctrlKey: false, clientX: null, clientY: null },
          at: Date.now(),
        },
      })
    })
    .catch(() => { /* 只读查询失败不打扰 */ })
    .then(() => { cursorInFlight = false }, () => { cursorInFlight = false })
}

let engineFailed = false
// 本机字体（仅桌面：desktop/main/zetaoffice-server.js 的 /sysfonts/enabled.json，
// 清单由用户在「编辑器字体」面板勾选）。短超时、任何失败都按「没有本机字体」处理，
// 绝不明显拖慢启动；Web 版没有这个路由（404）同样落空。
const SYSTEM_FONTS_TIMEOUT_MS = 1500
function loadSystemFonts() {
  const ctrl = typeof AbortController !== 'undefined' ? new AbortController() : null
  const timer = setTimeout(() => { try { ctrl && ctrl.abort() } catch (e) { /* ignore */ } }, SYSTEM_FONTS_TIMEOUT_MS)
  return fetch('./sysfonts/enabled.json', { cache: 'no-store', signal: ctrl ? ctrl.signal : undefined })
    .then((r) => (r.ok ? r.json() : { fonts: [] }))
    .then((j) => (Array.isArray(j && j.fonts) ? j.fonts : [])
      .filter((f) => f && typeof f.url === 'string' && Array.isArray(f.families) && f.families.length)
      .map((f) => ({ url: f.url, family: f.families[0], systemFamilies: f.families, fileName: f.file })))
    .catch(() => [])
    .finally(() => clearTimeout(timer))
}
loadSystemFonts().then((systemFonts) => startEditorEndpoint({
  canvas: document.getElementById('qtcanvas'),
  transport: hostTransport,
  onWorkerMessage: relayModified,
  onFatal(why) {
    if (engineFailed) return
    engineFailed = true
    try { hostTransport.send({ __lo: 'lo-relay', type: 'engine-failed', code: 'EDITOR_ENGINE_FAILED', ...(why?.resource ? { resource: true } : {}) }) } catch (e) { /* host already removed */ }
  },
  sofficeBaseUrl: q.get('lowa') || 'https://cdn.zetaoffice.net/zetaoffice_latest/',
  zetaJsUrl: q.get('zeta') || './zeta.js',
  workerScriptUrl: q.get('worker') || './office_thread.js',
  houseProfileUrl: q.get('house') || './house-default.js',
  initialDocument: q.get('initialDocument') === '1',
  // 首帧就用宿主主题，不先露 LibreOffice 默认灰底（dev-board#2363）
  appTheme: currentTheme,
  // Default to the CJK fonts served next to the page — one per Chinese typeface
  // category (黑体类 sans / 宋体类 serif / 楷体 / 仿宋), baked by
  // desktop/scripts/fetch-lowa-assets.js. bootZetaOffice skips any that 404
  // (its fontconfig alias chains then fall through to the next category font).
  // ?font= overrides/adds a single extra font (kept for the spike harness).
  fontUrl: q.get('font') || undefined,
  // family = the name LibreOffice registers (list_fonts diagnostic) — the
  // boot's fontconfig alias rules point 宋体/黑体/楷体/仿宋/… at these.
  fontUrls: [
    // Bundled fonts (see bundled-fonts.js); ?fonts= lets a host boot with only the categories a
    // document needs (web version). Absent = all of them, unchanged for desktop.
    ...bundledFontsFor(q.get('fonts')),
    // 本机字体排在随包字体之后（无 category，不参与别名目标；其族名会让 boot
    // 跳过同名别名规则，真字体不被 assign 劫持到随包字体上）。
    ...systemFonts,
  ],
  // Deterministic Chinese UI regardless of the browser/Electron language (the
  // engine follows navigator.languages otherwise — v0.3.1 shipped English on an
  // en-GB system). ?uilang=env follows the environment; ?uilang=xx-YY overrides.
  uiLang: q.get('uilang') === 'env' ? '' : (q.get('uilang') || 'zh-CN'),
  // (#79) The #66 runtime zh-CN langpack injection was removed: the self-built
  // engine ships zh-CN baked in, so injecting 38 files was pure boot overhead.
  onLog: (m) => {
    console.log('[zeta-editor]', m)
    if (VERIFY) vlog(m)
    // 启动里程碑同步给宿主：LibreOfficeEditor 的加载进度面板据此推进阶段
    // （引擎下载/字体/线程/文档就绪）。宿主在 dom-ready 前就订阅了 lo-relay。
    try { hostTransport.send({ __lo: 'lo-relay', type: 'boot-log', msg: String(m) }) } catch (e) { /* ignore */ }
  },
})).then((endpoint) => {
  if (engineFailed) { endpoint.dispose(); return }
  let semanticWriting = null
  let overlay = null
  reviewBalloons = attachReviewBalloons({ canvas: document.getElementById('qtcanvas'), execute: (a,p) => endpoint.executor.executeCommand(a,p), transport: hostTransport, locale: q.get('uilang') || 'zh', dictionary: guestEditorDictionary })
  reviewHover = attachReviewHover({ canvas: document.getElementById('qtcanvas'), execute: (a,p) => endpoint.executor.executeCommand(a,p), locale: q.get('uilang') || 'zh', dictionary: guestEditorDictionary })
  commentShading = attachCommentShading({ canvas: document.getElementById('qtcanvas'), execute: (a,p) => endpoint.executor.executeCommand(a,p) })
  // A layout result can arrive while the host has already started another UNO
  // command. Never resize the Qt canvas during import/export or an edit.
  const executeWithReview = endpoint.executor.executeCommand.bind(endpoint.executor)
  // 格式刷（dev-board#2165）：引擎不给画布设光标，开着时由本页换成刷子光标（editor.html
  // 的 .lo-format-painter 规则）。状态以 worker 回包为准：get_ui_state / ui_command 都带 formatPainter。
  const syncFormatPainterCursor = (res) => {
    if (res && typeof res.formatPainter === 'boolean') document.documentElement.classList.toggle('lo-format-painter', res.formatPainter)
    return res
  }
  let impress = false
  let inputRecoveryContext = null
  // Keys and clicks reach the engine on two queues; this keeps them in the order the user made them.
  let waitingGeneration
  const inputOrder = createInputOrder({
    canvas: document.getElementById('qtcanvas'),
    confirmKey: at => impress && confirmPress(at),
    clickSeen: (count, points) => executeWithReview('get_click_seen', { count, points }),
    onPressHeld: () => {
      if (overlay?.isComposing?.()) overlay.element.blur() // the open composition was typed before this click
      const take = () => { window.focus(); overlay?.focus() }
      if (focusGuard) focusGuard.allow(take) // the user pressed in the document: the keyboard belongs here
      else take()
      overlay?.expectKeys?.()
    },
    onWaiting: waiting => {
      if (!waitingGeneration) waitingGeneration = documentGeneration
      const generation = waitingGeneration
      if (!waiting.keys && !waiting.click) waitingGeneration = null
      hostTransport.send({ __lo: 'lo-relay', type: 'input-waiting', documentGeneration: generation, ...waiting })
    },
    onClickLost: () => hostTransport.send({ __lo: 'lo-relay', type: 'click-lost' }),
    takeBack: items => executeWithReview('take_back_typing', { items }),
    onTypedEarly: text => hostTransport.send({ __lo: 'lo-relay', type: 'typed-early', text }),
    onRefused: refuseTyped,
  })
  cancelInputChecks = inputOrder.cancelChecks
  invalidateWorkerInput = epoch => {
    try { endpoint.port.postMessage({ cmd: 'invalidate_input', epoch }) } catch (_) { /* closed worker cannot execute new input */ }
  }
  // Capture ownership before enqueueing, including clipboard and IME commands
  // without a preceding keydown. The worker checks again after sliced edits.
  const owned = (action, params, options) => {
    const generation = documentGeneration, epoch = inputEpoch
    const accepted = editorActive && !loading && !activeMasks.size
    return id => {
      if (!accepted || activeMasks.size || !editorActive || loading || epoch !== inputEpoch || generation !== documentGeneration)
        return Promise.resolve({ success: false, refused: true, code: 'INPUT_NOT_TAKEN' })
      return runCommand(action, { ...params, documentGeneration: generation, __inputEpoch: epoch, ...(id ? { __typed: id } : {}) }, options)
    }
  }
  const HOST_KEYS = { Enter: ['insert_paragraph', { replaceSelection: true }], Backspace: ['delete_backward', {}], Delete: ['delete_forward', {}] }
  const here = wall => wall ? performance.now() - (Date.now() - wall) : -Infinity
  takeHostKey = ({ ask, key, text, at, press, focus, box }) => {
    const [action, params] = text ? ['insert_at_cursor', { text, replaceSelection: true }] : HOST_KEYS[key] || []
    const write = action && { action, text, documentGeneration, run: owned(action, params) }
    const when = { at: here(at), press: press === undefined ? undefined : here(press) } // not given: the document's as it is
    if (ask) inputOrder.askKey({ ...when, focus: here(focus), write, box }, found => tellKeyOwner(ask, found))
    else inputOrder.hostKey({ ...write, ...when })
  }
  takeMissedPress = at => inputOrder.pressMissed(at ? here(at) : Infinity)
  endpoint.executor.executeCommand = (action, params, callOpts) => action === 'replace_selection' && params?.askedAt && inputOrder.movedSince(here(params.askedAt))
    ? Promise.resolve({ success: true, superseded: true }) // "Replace": the selection is not what the search found any more
    : isOrderedInput(action, params)
    ? inputOrder.run(owned(action, params, callOpts), { action, text: params?.text, documentGeneration })
    : movesCaret(action, params) ? inputOrder.moveCaret(() => runCommand(action, leaveCaret(params), callOpts)) : runCommand(action, params, callOpts)
  // "Replace all": a click made after the button can get here before the command does. The selection is that click's then.
  const leaveCaret = params => params?.askedAt && inputOrder.movedSince(here(params.askedAt)) ? { ...params, stay: true } : params
  const runCommand = async (action, params, callOpts) => {
    if (action === 'get_doc_kind' && params?.settle) { // saving or closing: first what has not reached the engine
      const until = Date.now() + 1500
      await overlay?.typedIn?.() // names what never arrived, 1.5 s at most
      if (!(await inputOrder.emptyBy(until))) return { success: true, settled: false }
    }
    if (action === 'editor_mask') {
      const { id, sequence, documentGeneration: generation, open, missed } = params
      if (!id || !Number.isSafeInteger(sequence) || !generation) return { success: false }
      // A physical cover can span a load. Only its exact original lease may
      // close it, even when the active document has since changed.
      const lease = activeMasks.get(id) || closedMasks.get(id)
      if (lease && (lease.generation !== generation || lease.sequence !== sequence)) return { success: false }
      if (generation !== documentGeneration && (open || !lease)) return { success: false }
      // Retire a cancelled request even when its close overtakes its open.
      if (open && sequence <= newestMask) return { success: false }
      newestMask = Math.max(newestMask, sequence)
      if (open) {
        if (!editorActive || loading) return { success: false }
        activeMasks.set(id, { generation, sequence })
        cancelPressQueries()
      } else if (activeMasks.has(id)) {
        activeMasks.delete(id)
        closedMasks.set(id, lease)
        if (closedMasks.size > 32) closedMasks.delete(closedMasks.keys().next().value)
        const hit = 'missedGeneration' in params ? params.missedGeneration : generation
        if (missed && hit === documentGeneration) inputOrder.requirePress()
      }
      return { success: true, id, documentGeneration: generation }
    }
    // A name-only author update also uses load_document, but keeps the current model.
    if (action === 'load_document' && params && 'documentGeneration' in params && !params.documentGeneration) return { success: false }
    const attempt = action === 'load_document' && (params?.bytes !== undefined || params?.blank) ? ++loadAttempt : 0
    if (attempt) {
      loading = true
      cancelPressQueries()
      params = { ...params, documentGeneration: params?.documentGeneration || params?.inputRecoveryContext || crypto.randomUUID(), __loadAttempt: attempt }
    }
    if (action === 'load_document' && params?.bytes !== undefined) inputRecoveryContext = params.inputRecoveryContext || null
    if (['capture_writing_context', 'accept_writing_suggestion'].includes(action) && semanticWriting?.isComposing())
      return { success: false, available: false, reason: 'composing', error: 'composing', message: '请先完成当前输入，再生成或采用建议。' }
    if (action === 'get_cursor_rect') {
      const r = await executeWithReview(action, params, callOpts)
      if (params?.selectionRects === true || r?.collapsed) selectionDrag?.updateFromCursorRaw(r)
      return r
    }
    if (action === 'set_review_balloons') {
      const r = await executeWithReview(action, params, callOpts)
      commentShading?.viewChanged()
      return syncFormatPainterCursor(r)
    }
    if (/^(get_|list_)/.test(action) || action === 'stash_selection_for_drag' || action === 'capture_writing_context' || (action === 'set_revision_view' && !params?.mode)) return syncFormatPainterCursor(await executeWithReview(action, params, callOpts))
    reviewBalloons.suspend(action)
    reviewHover.suspend()
    commentShading.suspend(action)
    try {
      const send = () => executeWithReview(action, params, callOpts)
      const res = action === 'find_navigate' && !params?.__agent
        ? await inputOrder.search(params?.askedAt ? here(params.askedAt) : performance.now(), send) : await send()
      if (!res && action === 'find_navigate') return { success: true, found: false, superseded: true }
      if (attempt && attempt !== loadAttempt) return { success: false, superseded: true }
      if (attempt && res?.success) {
        if (res.documentGeneration !== params.documentGeneration) return { success: false, superseded: true }
        cancelInputChecks()
        inputOrder.loaded()
        overlay?.documentChanged?.()
        documentGeneration = res.documentGeneration
        impress = res.kind === 'impress'
      }
      if ((attempt || action === 'set_selection' || action === 'select_paragraph') && !params?.__agent && res?.success !== false) inputOrder.caretPlaced()
      if (action === 'set_selection' || action === 'select_paragraph' || action === 'find_navigate') {
        selectionDrag?.refreshSelection(20)
      }
      return syncFormatPainterCursor(res)
    }
    finally { if (attempt && attempt === loadAttempt) loading = false; reviewBalloons.resume(); reviewHover.resume(); commentShading.resume() }
  }

  console.log('[zeta-editor] endpoint ready — serving host over transport')
  insightExecutor = endpoint.executor
  dropExecutor = endpoint.executor
  themeExecutor = endpoint.executor
  applyTheme(currentTheme)
  let writingAssistance = null
  selectionDrag = attachSelectionDrag({
    canvas: document.getElementById('qtcanvas'),
    execute: (action, params) => endpoint.executor.executeCommand(action, params),
    whenIdle: () => endpoint.executor.whenIdle(),
    hold: (move) => inputOrder.hold(move),
    onAfterDrop: () => {
      overlay?.focus()
      overlay?.reposition()
      relaySelection()
    },
    onLog: (m) => { console.log('[zeta-editor]', m); if (VERIFY) vlog(m) },
  })
  attachDocumentLinkClicks({
    canvas: document.getElementById('qtcanvas'),
    execute: (action, params) => endpoint.executor.executeCommand(action, params),
    send: message => hostTransport.send(message),
    cursorContext: meta => relayCursorContext(meta),
  })
  // Tell the host the office endpoint is booted and serving (serveExecutor is now
  // subscribed). The host (createRelayExecutor onReady) waits for this before
  // pushing load_document — sending it earlier would drop it (no subscriber yet,
  // office not booted). Track D's real-file load is gated on this handshake.
  try { hostTransport.send({ __lo: 'lo-relay', type: 'ready' }) } catch (e) { /* ignore */ }
  // Transparent IME overlay over the canvas, so users can type Chinese directly
  // in the document (Qt5-WASM gives the canvas no IME). Commits at the LO cursor
  // via the same verified path as agent commands. Attached in BOTH webview and
  // verify modes — local typing is a real-user need, not just a verification one.
  try {
    overlay = attachImeOverlay({
      canvas: document.getElementById('qtcanvas'),
      // replaceSelection：用户手打 = Word 语义，选中的文字被新输入覆盖（删掉选区、
      // 在原位置落字）。不带这个标记的 insert_at_cursor 仍是「塌到选区末尾追加」——
      // AI 与插件管线依赖那条语义（先 select 再 insert_at_cursor 表示「插在后面」）。
      commit: (text) => endpoint.executor.executeCommand('insert_at_cursor', { text, replaceSelection: true }),
      getCursorRaw: () => endpoint.executor.executeCommand('get_cursor_rect', {}),
      // Control keys: the overlay swallows keystrokes (it IS the focused input),
      // so Enter/Backspace/arrows must be forwarded to the worker explicitly.
      // The worker actions (insert_paragraph/delete_backward/move_cursor) have
      // existed since Track C and are whitelisted — this wiring was the missing
      // link (v0.3.1 real-machine report: Backspace did nothing).
      onEnter: () => endpoint.executor.executeCommand('insert_paragraph', { replaceSelection: true }),
      sendCommand: (action, params) => endpoint.executor.executeCommand(action, params),
      // 覆盖层每做完一个移动光标的动作就报一声，宿主据此刷新工具栏激活态
      onCursorMoved: (event) => { relaySelection(); writingAssistance?.cursorMoved(event); semanticWriting?.cursorMoved(event); inlineReview?.cursorMoved() },
      onInputCommitted: (text) => { if (text) hostTransport.send({ __lo: 'lo-relay', type: 'input-committed' }) },
      onCommitted: (text) => { writingAssistance?.committed(text); semanticWriting?.committed(text); inlineReview?.committed(text) },
      onAssistanceKey: (event) => writingAssistance?.keydown(event) || false,
      onCommentRequested: () => relayCommentRequest(),
      onSaveRequested: () => hostTransport.send({ __lo: 'lo-relay', type: 'save-request' }),
      onTabCycleRequested: (step) => hostTransport.send({ __lo: 'lo-relay', type: 'tab-cycle', step }),
      getRecoveryContext: () => inputRecoveryContext,
      getDocumentGeneration: () => documentGeneration,
      onRecovery: event => hostTransport.send({ __lo: 'lo-relay', type: 'input-recovery', event }),
      onError: (message, code, refused, text, documentGeneration) => hostTransport.send({ __lo: 'lo-relay', type: 'input-error', message, code, refused, text, documentGeneration }),
      initialActive: editorActive,
      onStaleInput: (info) => {
        try { hostTransport.send({ __lo: 'lo-relay', type: 'stale-input', ...(info || {}), epoch: editorActiveEpoch }) } catch (_) {}
      },
      onCompositionAborted: (info) => {
        try { hostTransport.send({ __lo: 'lo-relay', type: 'composition-aborted', ...(info || {}), epoch: editorActiveEpoch }) } catch (_) {}
      },
      onActiveRecovered: () => {
        editorActive = true
        editorDeactivatedAtWallMs = 0
        try { hostTransport.send({ __lo: 'lo-relay', type: 'active-recovered', epoch: editorActiveEpoch }) } catch (_) {}
      },
      onLog: (m) => { console.log('[zeta-editor]', m); if (VERIFY) vlog(m) },
    })
    activeOverlay = overlay
    activeOverlay.setActive(editorActive, {
      epoch: editorActiveEpoch,
      focus: false,
      activatedAtWallMs: editorActivatedAtWallMs,
      deactivatedAtWallMs: editorDeactivatedAtWallMs,
    })
    // 宿主只在输入法组字之外给引擎换新（R-086）：组字开合报给宿主，别把候选窗里的字连引擎一起丢了。
    overlay.element.addEventListener('compositionstart', () => hostTransport.send({ __lo: 'lo-relay', type: 'ime-composing', composing: true }))
    // each update says the composition is still open (#2657 finding 7: the host takes one silent for 15 s as ended)
    overlay.element.addEventListener('compositionupdate', () => hostTransport.send({ __lo: 'lo-relay', type: 'ime-composing', composing: true }))
    overlay.element.addEventListener('compositionend', () => hostTransport.send({ __lo: 'lo-relay', type: 'ime-composing', composing: false }))
    writingAssistance = attachWritingAssistance({
      canvas: document.getElementById('qtcanvas'), input: overlay.element,
      execute: (action, params) => endpoint.executor.executeCommand(action, params),
      transport: hostTransport, focus: overlay.focus, language: q.get('uilang') || 'zh-CN',
    })
    semanticWriting = attachSemanticWritingPanel({ canvas: document.getElementById('qtcanvas'), input: overlay.element,
      transport: hostTransport, focus: overlay.focus, language: q.get('uilang') || 'zh-CN', dictionary: guestEditorDictionary?.semanticWriting })
    inlineReview = attachInlineReview({ canvas: document.getElementById('qtcanvas'), input: overlay.element,
      execute: (action, params) => endpoint.executor.executeCommand(action, params), transport: hostTransport, language: q.get('uilang') || 'zh-CN', dictionary: guestEditorDictionary?.reviewBall, onReserveBottom: setCoverBottom })
    window.addEventListener('pagehide', () => { selectionDrag?.destroy(); writingAssistance.destroy(); semanticWriting.destroy(); inlineReview.destroy(); reviewBalloons?.destroy(); reviewHover?.destroy(); commentShading?.destroy() }, { once: true })
  } catch (e) { console.error('[zeta-editor] IME overlay failed:', e); if (VERIFY) vlog('IME overlay failed: ' + (e && e.message || e)) }
  // 触控板捏合缩放。Chromium 把捏合报成 ctrlKey + wheel；**不拦下来**浏览器就去
  // 缩放整个 webview 页面——LO 自己的工具栏跟着一起放大、画布重采样发糊，而且
  // IME 覆盖层的像素映射基准（CSS px per 1/100 mm）整个作废。拦下来改成缩放
  // 文档视图（ViewSettings.ZoomValue），这才是用户要的那种缩放。
  try {
    const canvas = document.getElementById('qtcanvas')
    let zoomPct = 100      // 本地镜像：捏合连发时以它为基准，引擎回值再校正
    let zoomTarget = null
    let zoomTimer = 0
    // 起始缩放问一次引擎（无参 set_zoom = 只读回当前值）
    endpoint.executor.executeCommand('set_zoom', {})
      .then((r) => { if (r && r.success && r.zoom) zoomPct = r.zoom })
      .catch(() => { /* 读不到就按 100% 起步 */ })
    const flushZoom = () => {
      zoomTimer = 0
      const v = zoomTarget
      zoomTarget = null
      if (v == null) return
      endpoint.executor.executeCommand('set_zoom', { value: v })
        .then((r) => {
          // 只有没有更新的目标在排队时才回写，否则会把连发中的中间值倒推回去
          if (zoomTarget == null && r && r.success && r.zoom) zoomPct = r.zoom
          if (overlay) overlay.reposition()   // 缩放后光标的像素位置变了
        })
        .catch((err) => console.warn('[zeta-editor] set_zoom failed:', err))
    }
    canvas.addEventListener('wheel', (ev) => {
      if (!ev.ctrlKey) return                 // 普通两指滚动照旧交给 Qt
      ev.preventDefault()
      const next = Math.max(20, Math.min(600, Math.round(zoomPct * Math.exp(-ev.deltaY / 100))))
      if (next === zoomPct) return
      zoomPct = next
      zoomTarget = next
      // 一次捏合会连发几十个 wheel：合并到 ~60ms 一发，否则每一步都要等引擎重排版
      if (!zoomTimer) zoomTimer = setTimeout(flushZoom, 60)
    }, { passive: false })
  } catch (e) { console.error('[zeta-editor] pinch-zoom wiring failed:', e) }
  if (VERIFY) {
    wireVerifyPanel(endpoint.executor)
    // Automation hook: lets a headless-browser test driver call the executor
    // directly (window.__loExecutor.executeCommand(...)) to exercise every
    // primitive against the real LOWA engine. Verify mode only.
    window.__loExecutor = endpoint.executor
  }
}).catch((e) => {
  if (engineFailed) return // The abort callback already sent the terminal failure.
  const reason = e && e.message ? e.message : String(e)
  console.error('[zeta-editor] boot failed:', e)
  if (VERIFY) vlog('boot failed: ' + reason)
  // boot 挂了（WASM/CDN 拉不到、防火墙拦截、字体加载失败）必须告诉宿主：
  // 否则 'ready' 永远不来，宿主的进度条会一直走下去，用户看不到任何原因。
  // code：没有 WebGL 时是 EDITOR_NO_WEBGL（dev-board#2491），宿主据此显示只读预览、封住保存。
  try { hostTransport.send({ __lo: 'lo-relay', type: 'boot-failed', message: reason, code: (e && e.code) || '', ...(e?.resource ? { resource: true } : {}) }) } catch (err) { /* ignore */ }
})
