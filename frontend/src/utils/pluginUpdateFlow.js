// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// The single-plugin update path, shared by the Marketplace page's Update button, Update all and automatic
// updates (dev-board#2034). The backend install stages, verifies the signature/minHostVersion/declared tools and
// swaps with rollback, so a failed update keeps the old version. After an update of an enabled plugin we re-read
// what actually got installed and only re-enable it when it is exactly the version and permissions that were
// approved (by the user's click, or by the auto-update rule that the permissions did not grow).
import { isVerdictless, pluginLanded } from './marketActionFailure.js'

const permissionKey = list => [...new Set(Array.isArray(list) ? list : [])].sort().join('\n')

/**
 * @param market   registry/bundled entry being installed ({ id, version, permissions, bundled })
 * @param installed the installed plugin record before the update, or null for a fresh install
 * @param api      { install(market), getPlugins(), setEnabled(id, enabled) }
 * @returns { actual, hint: '' | { key, detail } } — hint means updated but left disabled (needs a look)
 */
export async function applyPluginUpdate(market, installed, api) {
  const wasEnabled = installed?.enabled === true
  try {
    await api.install(market)
  } catch (e) {
    // dev-board#2153: a timeout says nothing about the install; continue if the approved version is there
    if (!isVerdictless(e) || !await pluginLanded(api.getPlugins, market.id, market.version)) throw e
  }
  if (!installed || !wasEnabled) return { actual: null, hint: '' }
  let actual = null
  try {
    const res = await api.getPlugins()
    const list = Array.isArray(res) ? res : res?.data
    actual = Array.isArray(list) ? list.find(p => p.id === market.id) || null : null
  } catch (e) {
    return { actual: null, hint: { key: 'market.updateVerificationFailedHint', detail: e?.message || '' } }
  }
  if (!actual || actual.version !== market.version || permissionKey(actual.permissions) !== permissionKey(market.permissions)) {
    return { actual, hint: { key: 'market.updateConfirmationChangedHint', detail: '' } }
  }
  try {
    await api.setEnabled(market.id, true)
    actual.enabled = true
  } catch (e) {
    return { actual, hint: { key: 'market.updatedDisabledHint', detail: e?.message || '' } }
  }
  return { actual, hint: '' }
}
