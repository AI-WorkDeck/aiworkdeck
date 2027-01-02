// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// editorInputHandoff.js — tab-switch keyboard ownership & pre-focus input handoff
// for embedded Office editors (dev-board#3089).
//
// Guarantees:
// 1. Keystrokes pressed during a tab switch before the target editor takes focus
//    are bound to the target (fileId, epoch) and replayed strictly in order into
//    that file (Word via shared executor primitives; non-Writer editors alert
//    clearly if keys arrived before focus instead of silently dropping).
// 2. Switching away again invalidates any un-replayed keys and notifies the user
//    instead of ever writing into another file.
// 3. Cross-process late/queued keystrokes are compared using wall-clock ms
//    (`performance.timeOrigin + event.timeStamp`), never raw per-process timeStamp.
// 4. External interactive controls (dialogs, find/search boxes, AI chat inputs,
//    filename rename inputs, contenteditable elements) are never stolen from or captured.
// 5. Shortcuts (Ctrl/Cmd/Alt combos), IME composition events, and navigation keys
//    are never buffered for delayed replay.

import { activeModalLayer } from './modalFocusGuard.js'

let switchEpochSeq = 0
// Single host-side record of which embedded editor last actually acquired keyboard focus
// (split-pane P1 protection: clicking right-pane C's canvas moves keyboard into C without
// firing a host click, so a background script switch in left pane must yield to C).
let lastFocusedEditor = null // { frameEl, isStillActive }
const pointerClearWindows = new WeakSet()

function ensureHostPointerClearListener(win) {
  if (!win || typeof win.addEventListener !== 'function' || pointerClearWindows.has(win)) return
  pointerClearWindows.add(win)
  const clear = () => { lastFocusedEditor = null }
  win.addEventListener('mousedown', clear, true)
  win.addEventListener('pointerdown', clear, true)
}

export function noteEditorKeyboardFocused(frameEl, isStillActive = null, win = typeof window !== 'undefined' ? window : null) {
  ensureHostPointerClearListener(win || frameEl?.ownerDocument?.defaultView || null)
  if (!frameEl) return
  lastFocusedEditor = {
    frameEl,
    isStillActive: typeof isStillActive === 'function' ? isStillActive : () => true,
  }
}

export function clearEditorKeyboardFocused(frameEl = null) {
  if (!frameEl || (lastFocusedEditor && lastFocusedEditor.frameEl === frameEl)) {
    lastFocusedEditor = null
  }
}

export function nextInputSwitchEpoch() {
  switchEpochSeq += 1
  return switchEpochSeq
}

/**
 * Current wall-clock timestamp in ms using monotonic performance.timeOrigin + performance.now()
 * when available (matches Chromium/Electron cross-process KeyboardEvent wall-clock conversion).
 */
export function nowWallMs() {
  if (typeof performance !== 'undefined' && typeof performance.now === 'function'
    && Number.isFinite(performance.timeOrigin) && performance.timeOrigin > 1e12) {
    return performance.timeOrigin + performance.now()
  }
  return Date.now()
}

/**
 * Convert a DOM Event's `timeStamp` to unified wall-clock ms across host and guest
 * processes via `performance.timeOrigin + event.timeStamp`.
 * Returns null if the timestamp cannot be reliably mapped to wall-clock time.
 */
export function eventWallTimeMs(e, currentWallMs = nowWallMs(), perf = typeof performance !== 'undefined' ? performance : null) {
  const ts = Number(e?.timeStamp)
  if (!Number.isFinite(ts) || ts <= 0) return null
  if (ts > 1e12) {
    return Math.abs(ts - currentWallMs) <= 60000 ? ts : null
  }
  const origin = perf && Number.isFinite(perf.timeOrigin) && perf.timeOrigin > 1e12 ? perf.timeOrigin : 0
  if (!origin) return null
  const wall = origin + ts
  if (Math.abs(wall - currentWallMs) > 60000) return null
  return wall
}

const STALE_WALL_TOLERANCE_MS = 5

/**
 * True when an event's wall-clock creation time strictly predates an activation wall time.
 */
export function isStaleWallEvent(e, activatedAtWallMs, currentWallMs = nowWallMs(), perf = typeof performance !== 'undefined' ? performance : null) {
  if (!Number.isFinite(activatedAtWallMs) || activatedAtWallMs <= 0) return false
  const wall = eventWallTimeMs(e, currentWallMs, perf)
  if (wall == null) return false
  return wall < activatedAtWallMs - STALE_WALL_TOLERANCE_MS
}

const EXTERNAL_CONTAINER_SELECTOR = [
  '[role="dialog"]',
  '[role="alertdialog"]',
  '[role="menu"]',
  '[role="listbox"]',
  '[role="combobox"]',
  '[role="tree"]',
  '[role="treeitem"]',
  '[aria-modal="true"]',
  '.file-tree',
  '.libre-review-overview',
  '.awd-mask',
  '.modal-mask',
  '.awd-dlg-mask',
  '.awd-dialog-mask',
  '.awd-dialog',
  '.as-dialog-mask',
  '.compare-dialog-mask',
  '.compare-dialog',
  '.cp-mask',
  '.dlp-card',
  '.awdfb-mask',
  '.chat-input',
  '.chat-input-rich',
  '.chat-composer',
  '.etb-find-layer',
  '.etb-find-box',
  '.etb-find',
  '.file-rename-input',
  '.rename-input',
].join(', ')

const BUTTON_CONTROL_SELECTOR = [
  '[role="button"]',
  '[role="menuitem"]',
  '[role="menuitemcheckbox"]',
  '[role="menuitemradio"]',
  '[role="checkbox"]',
  '[role="radio"]',
  '[role="switch"]',
  '[role="tab"]',
  '[role="slider"]',
  '[role="toolbar"]',
  '.etb',
  '.editor-toolbar',
].join(', ')

function isVisibleFrame(el, win) {
  if (!el || el.isConnected === false || el.inert || el.hidden) return false
  try {
    if (typeof el.getAttribute === 'function') {
      if (el.getAttribute('inert') != null || el.getAttribute('tabindex') === '-1') return false
    }
    if (typeof el.closest === 'function' && el.closest('[inert], [hidden], [aria-hidden="true"], .libre-standby')) return false
    if (typeof el.getClientRects === 'function' && !el.getClientRects().length) return false
    if (win && typeof win.getComputedStyle === 'function') {
      let cur = el
      while (cur && cur.nodeType === 1) {
        if (cur.inert || cur.hidden) return false
        const st = win.getComputedStyle(cur)
        if (st && (st.display === 'none' || st.visibility === 'hidden')) return false
        cur = cur.parentElement
      }
    }
  } catch (_) { /* ignore */ }
  return true
}

/**
 * Returns true if `el` (or an active modal layer) represents an interactive UI
 * control outside this editor canvas that must keep keyboard focus and never have
 * its keystrokes captured into the document.
 */
export function isInteractiveFocusOutsideEditor(el, editorFrameEl = null, opts = {}) {
  const doc = opts.document || (typeof document !== 'undefined' ? document : null)
  const win = opts.window || (typeof window !== 'undefined' ? window : null)
  ensureHostPointerClearListener(win)
  if (opts.modalOpen === true) return true
  if (opts.checkModal !== false && doc && win) {
    try {
      if (activeModalLayer(doc, win)) return true
    } catch (_) { /* ignore */ }
  }
  // In split view, another visible, active, non-inert editor that actually owns keyboard
  // focus must keep focus even when host `document.activeElement` is stale or BODY.
  if (opts.respectSiblingFrame && lastFocusedEditor && lastFocusedEditor.frameEl && lastFocusedEditor.frameEl !== editorFrameEl) {
    const sameDoc = !doc || !lastFocusedEditor.frameEl.ownerDocument || lastFocusedEditor.frameEl.ownerDocument === doc
    if (sameDoc && lastFocusedEditor.isStillActive() && isVisibleFrame(lastFocusedEditor.frameEl, win)) {
      return true
    }
  }
  if (!el || (doc && (el === doc.body || el === doc.documentElement))) return false
  if (editorFrameEl && el === editorFrameEl) return false
  if (el.isConnected === false || el.hidden === true) return false
  if (typeof el.closest === 'function' && el.closest('[hidden], [aria-hidden="true"]')) return false
  try {
    if (win && typeof win.getComputedStyle === 'function' && typeof el.nodeType === 'number') {
      const style = win.getComputedStyle(el)
      if (style && (style.display === 'none' || style.visibility === 'hidden')) return false
    }
  } catch (_) { /* ignore */ }
  const tag = String(el.tagName || '').toUpperCase()
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || tag === 'OPTION'
    || tag === 'UNI-INPUT' || tag === 'UNI-TEXTAREA') return true
  if (opts.includeButtons !== false) {
    if (tag === 'BUTTON' || tag === 'A' || tag === 'SUMMARY' || tag === 'UNI-BUTTON') return true
    if (typeof el.closest === 'function' && el.closest(BUTTON_CONTROL_SELECTOR)) return true
  }
  if (el.isContentEditable) return true
  // In split view, another visible, non-inert editor frame holds live focus.
  if (opts.respectSiblingFrame && (tag === 'WEBVIEW' || tag === 'IFRAME') && isVisibleFrame(el, win)) return true
  if (typeof el.closest === 'function' && el.closest(EXTERNAL_CONTAINER_SELECTOR)) return true
  return false
}

/**
 * Classify a host-level keydown event for tab-switch handoff buffering.
 * Returns null for non-editing shortcuts (Ctrl+S/W/F/Alt combos), IME composition
 * events, modifiers, and navigation keys.
 * When `allowEditShortcuts` is true (either keys are already buffered/replaying, or
 * the target editor is ready during the brief pre-focus window on host BODY),
 * editing shortcuts Ctrl/Cmd+Z/Y/X/V are queued in exact order so they act on the
 * newly typed text / target file instead of firing out-of-order or hitting the host.
 */
export function classifyHandoffKeyEvent(e, { allowEditShortcuts = false } = {}) {
  if (!e || e.defaultPrevented) return null
  if (e.isComposing || e.keyCode === 229 || e.key === 'Process' || e.key === 'Dead') return null
  const key = e.key
  if (typeof key !== 'string' || !key) return null
  if (e.altKey) return null
  if (e.ctrlKey || e.metaKey) {
    if (!allowEditShortcuts) return null
    const k = key.toLowerCase()
    if (k === 'z') return e.shiftKey ? { type: 'redo', label: '' } : { type: 'undo', label: '' }
    if (k === 'y' && !e.shiftKey) return { type: 'redo', label: '' }
    if (k === 'x' && !e.shiftKey) return { type: 'cut', label: '' }
    if (k === 'v' && !e.shiftKey) return { type: 'paste', label: '' }
    return null
  }
  if (key === 'Enter') {
    return e.shiftKey ? { type: 'line_break', label: '\n' } : { type: 'enter', label: '\n' }
  }
  if (key === 'Backspace') return { type: 'backspace', label: '' }
  if (key === 'Delete') return { type: 'delete', label: '' }
  if (key === 'Tab') return { type: 'tab', shift: !!e.shiftKey, label: '\t' }
  if (Array.from(key).length === 1) {
    return { type: 'text', text: key, label: key }
  }
  return null
}

function summarizeDroppedText(items) {
  let out = ''
  for (const item of items) {
    if (item && item.type === 'text' && item.text) out += item.text
  }
  return out
}

/**
 * State machine for one LibreOfficeEditor instance's tab-switch input handoff.
 */
export function createTabInputHandoff({ onDropped, now = nowWallMs, perf = typeof performance !== 'undefined' ? performance : null } = {}) {
  let active = false
  let fileId = null
  let epoch = 0
  let armed = false
  let guestFocused = false
  let activatedAtWallMs = 0
  let replayingEpoch = 0
  let drainPromise = null
  let drainPromiseEpoch = 0
  let queue = []
  const isReplayingNow = () => active && replayingEpoch !== 0 && replayingEpoch === epoch

  const emitDropped = (reason, items, meta = {}) => {
    if (!items.length && reason !== 'stale') return
    if (typeof onDropped !== 'function') return
    const text = meta.text != null ? meta.text : summarizeDroppedText(items)
    onDropped({
      reason,
      text,
      count: items.length || (reason === 'stale' ? 1 : 0),
      fileId: meta.fileId !== undefined ? meta.fileId : fileId,
      epoch: meta.epoch !== undefined ? meta.epoch : epoch,
      ...(meta.key ? { key: meta.key } : {}),
      ...(meta.error ? { error: meta.error } : {}),
    })
  }

  return {
    activate({ fileId: nextFileId, epoch: nextEpoch, armed: nextArmed = true, activatedAtWallMs: at } = {}) {
      if (queue.length > 0 && (String(fileId) !== String(nextFileId) || epoch !== nextEpoch)) {
        const staleItems = queue
        const prevFileId = fileId
        const prevEpoch = epoch
        queue = []
        emitDropped('switched', staleItems, { fileId: prevFileId, epoch: prevEpoch })
      }
      active = true
      fileId = nextFileId != null ? nextFileId : null
      epoch = Number(nextEpoch) || 0
      armed = !!nextArmed
      guestFocused = false
      activatedAtWallMs = Number.isFinite(at) ? at : now()
    },

    captureKeyEvent(e, { isExternalFocus = false, editorReady = false } = {}) {
      const replaying = isReplayingNow()
      if (!active || (!armed && !replaying) || isExternalFocus) return { handled: false }
      const allowEditShortcuts = !!(editorReady || queue.length > 0 || replaying)
      const item = classifyHandoffKeyEvent(e, { allowEditShortcuts })
      if (!item) return { handled: false }
      if (isStaleWallEvent(e, activatedAtWallMs, now(), perf)) {
        emitDropped('stale', [], { text: item.text || '', key: e.key, fileId, epoch })
        return { handled: true, stale: true }
      }
      queue.push(item)
      return { handled: true, queued: true, item }
    },

    enqueueCommand(item) {
      if (!active || !item || !item.type) return false
      queue.push(item)
      return true
    },

    arm() {
      if (!active) return
      armed = true
      guestFocused = false
    },

    noteEditorFocused(frameEl, isStillActive = null, win = typeof window !== 'undefined' ? window : null) {
      noteEditorKeyboardFocused(frameEl, isStillActive, win)
    },

    clearEditorFocused(frameEl = null) {
      clearEditorKeyboardFocused(frameEl)
    },

    markGuestFocused(ackEpoch) {
      if (!active) return
      if (ackEpoch != null && Number(ackEpoch) !== epoch) return
      guestFocused = true
      if (queue.length === 0 && !isReplayingNow()) armed = false
    },

    isReplaying() {
      return isReplayingNow()
    },

    pendingCount() {
      return queue.length
    },

    getState() {
      return {
        active,
        fileId,
        epoch,
        armed,
        guestFocused,
        replaying: isReplayingNow(),
        activatedAtWallMs,
        pendingCount: queue.length,
      }
    },

    drainTo(executor, { isStillValid, onApplied, clipboard } = {}) {
      if (drainPromise && drainPromiseEpoch === epoch) return drainPromise
      if (!queue.length) return Promise.resolve({ ok: true, appliedCount: 0 })
      const startFileId = fileId
      const startEpoch = epoch
      const valid = () => active && epoch === startEpoch && String(fileId) === String(startFileId)
        && (typeof isStillValid !== 'function' || isStillValid(startFileId, startEpoch))
      const clip = clipboard || (typeof navigator !== 'undefined' ? navigator.clipboard : null)

      replayingEpoch = startEpoch
      drainPromiseEpoch = startEpoch
      let appliedCount = 0
      let myPromise = null
      myPromise = (async () => {
        try {
          while (queue.length > 0) {
            if (!valid()) {
              if (epoch === startEpoch) {
                const leftover = queue
                queue = []
                emitDropped('switched', leftover, { fileId: startFileId, epoch: startEpoch })
              }
              return { ok: false, reason: 'switched', appliedCount }
            }
            if (!executor || typeof executor.executeCommand !== 'function') {
              if (epoch === startEpoch) {
                const leftover = queue
                queue = []
                emitDropped('unavailable', leftover, { fileId: startFileId, epoch: startEpoch })
              }
              return { ok: false, reason: 'unavailable', appliedCount }
            }

            let batchItems = []
            let action = ''
            let params = {}
            let special = null
            if (queue[0].type === 'text') {
              let text = ''
              while (queue.length > 0 && queue[0].type === 'text') {
                const it = queue.shift()
                batchItems.push(it)
                text += it.text
              }
              action = 'insert_at_cursor'
              params = { text, replaceSelection: true }
            } else {
              const it = queue.shift()
              batchItems = [it]
              if (it.type === 'enter') {
                action = 'insert_paragraph'
                params = { replaceSelection: true }
              } else if (it.type === 'line_break') {
                action = 'ui_command'
                params = { name: 'line_break' }
              } else if (it.type === 'backspace') {
                action = 'delete_backward'
                params = {}
              } else if (it.type === 'delete') {
                action = 'delete_forward'
                params = {}
              } else if (it.type === 'tab') {
                action = 'tab_key'
                params = { shift: !!it.shift }
              } else if (it.type === 'undo') {
                action = 'undo'
                params = {}
              } else if (it.type === 'redo') {
                action = 'redo'
                params = {}
              } else if (it.type === 'cut' || it.type === 'paste') {
                special = it.type
              } else {
                continue
              }
            }

            let result
            try {
              if (special === 'cut') {
                const sel = await executor.executeCommand('get_selection', { clipboard: true })
                if (sel?.success === false) {
                  result = sel
                } else if (sel && sel.text) {
                  if (clip && typeof clip.writeText === 'function') await clip.writeText(sel.text)
                  result = await executor.executeCommand('delete_backward', { clipboard: true })
                } else {
                  result = { success: true }
                }
                action = 'cut'
              } else if (special === 'paste') {
                if (!clip || typeof clip.readText !== 'function') {
                  result = { success: false, message: 'clipboard unavailable' }
                } else {
                  const text = await clip.readText()
                  result = text
                    ? await executor.executeCommand('replace_selection', { text, clipboard: true })
                    : { success: true }
                }
                action = 'paste'
              } else {
                result = await executor.executeCommand(action, params)
              }
            } catch (error) {
              const leftover = epoch === startEpoch ? batchItems.concat(queue) : batchItems
              if (epoch === startEpoch) queue = []
              emitDropped('failed', leftover, { fileId: startFileId, epoch: startEpoch, error })
              return { ok: false, reason: 'failed', appliedCount }
            }

            if ((result?.success === false && result?.undone !== 0 && result?.redone !== 0) || result?.truncated) {
              const leftover = epoch === startEpoch ? batchItems.concat(queue) : batchItems
              if (epoch === startEpoch) queue = []
              emitDropped('failed', leftover, { fileId: startFileId, epoch: startEpoch, error: result })
              return { ok: false, reason: 'failed', appliedCount }
            }

            appliedCount += batchItems.length
            if (typeof onApplied === 'function') {
              try { onApplied({ action, params, result, count: batchItems.length }) } catch (_) { /* ignore */ }
            }
          }
          if (!valid()) return { ok: false, reason: 'switched', appliedCount }
          return { ok: true, appliedCount }
        } finally {
          if (replayingEpoch === startEpoch) replayingEpoch = 0
          if (drainPromise === myPromise) {
            drainPromise = null
            drainPromiseEpoch = 0
          }
        }
      })()
      drainPromise = myPromise
      return myPromise
    },

    deactivate(reason = 'switched') {
      const leftover = queue
      const prevFileId = fileId
      const prevEpoch = epoch
      queue = []
      active = false
      armed = false
      guestFocused = false
      epoch = 0
      activatedAtWallMs = 0
      if (leftover.length > 0) {
        emitDropped(reason, leftover, { fileId: prevFileId, epoch: prevEpoch })
      }
    },

    failAndDrop(reason = 'unavailable', { keepArmed = false } = {}) {
      if (!keepArmed) armed = false
      const leftover = queue
      queue = []
      if (leftover.length > 0) {
        emitDropped(reason, leftover, { fileId, epoch })
      }
    },
  }
}
