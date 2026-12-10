// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// dev-board#2153: how Marketplace install/uninstall failures are judged and worded, shared by the detail page, the
// Marketplace list (incl. Update all / automatic updates via pluginUpdateFlow) and the sidebar.

/**
 * The request failed without a backend verdict: a timeout or dropped connection (uni rejects with a bare
 * `{ errMsg: 'request:fail …' }`). It says nothing about whether the action ran; the backend may have finished it.
 * A backend refusal carries an HTTP status or a business code (incl. the account prompt, 4011); an abort is ours.
 */
export function isVerdictless(e) {
  return !!e && !e.status && e.code === undefined && !e.aborted && e.name !== 'AbortError'
}

/**
 * 「需要管理员权限」 only for an actual refusal (HTTP 403). A timeout or a failure without a message used to fall back
 * to it, so a slow network read as a permissions problem. Everything else goes through the error catalogue.
 */
export function marketFailureText(e, { needAdminText, errorText, fallbackText }) {
  if (e?.status === 403) return e.message || needAdminText
  return errorText(e, fallbackText)
}

/** After a verdictless failure: is this plugin installed at the version that was being installed? */
export async function pluginLanded(getPlugins, id, version) {
  if (!version) return false
  try {
    const res = await getPlugins()
    const list = Array.isArray(res) ? res : res?.data
    return Array.isArray(list) && list.some(p => p.id === id && p.version === version)
  } catch (e) {
    return false
  }
}
