// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

/**
 * Keeps the embedded editor page from taking the keyboard on its own (dev-board#2750).
 *
 * While a document opens, the engine focuses its canvas and the IME overlay focuses its input. Inside an
 * <iframe>/<webview> that pulls the cursor out of the host's text box, and what the user is typing there goes
 * into the document. An element here may take focus only when this page already has the keyboard (the user
 * clicked into it) or the host hands it over (allow()). A skipped focus is not lost: when the page does get
 * the keyboard with nothing focused, the IME overlay's onWindowFocus picks it up.
 */
export function installFocusGuard(win) {
  const proto = win.HTMLElement.prototype
  const doc = win.document
  const nativeFocus = proto.focus
  let allowed = false
  proto.focus = function (...args) {
    if (!allowed && !doc.hasFocus()) return
    return nativeFocus.apply(this, args)
  }
  return {
    allow(fn) {
      allowed = true
      try { return fn() } finally { allowed = false }
    },
  }
}
