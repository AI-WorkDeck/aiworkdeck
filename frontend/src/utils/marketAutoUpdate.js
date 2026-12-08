// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// dev-board#2034: "Update all" and automatic updates for installed plugins and skills.
// Pure (no uni/api imports) so node --test can run it; the callers inject the single-item update path,
// so signature and integrity checks stay exactly those of a one-by-one update.
import { isNewerVersion } from './marketUpdates.js'
import { uniStorage } from './uniStorage.js'

const AUTO_UPDATE_KEY = 'awd_market_auto_update'

/** Settings › 自动更新插件. Default ON. */
export function isMarketAutoUpdateOn(storage = uniStorage) {
  try { return storage?.getStorageSync(AUTO_UPDATE_KEY) !== '0' } catch { return true }
}
export function setMarketAutoUpdate(enabled, storage = uniStorage) {
  storage?.setStorageSync(AUTO_UPDATE_KEY, enabled ? '1' : '0')
}

const asSet = list => new Set(Array.isArray(list) ? list.map(String) : [])
const added = (next, current) => { const have = asSet(current); return [...asSet(next)].filter(item => !have.has(item)).sort() }

/**
 * Every installed item with a newer registry version, as
 * { kind, id, name, from, to, status: 'ready' | 'held', reason?: 'permissions' | 'appVersion', added?: [] }.
 * Held (a click is needed): the new version asks for permissions (plugins) or tools (skills) the installed one
 * doesn't have, or needs a newer app (minHostVersion → requiresHostVersion). Revoked entries are never offered.
 */
export function planMarketUpdates({ pluginCatalog = [], installedPlugins = [], skillMarket = [], installedSkills = [] } = {}) {
  const plan = []
  const plugins = new Map(installedPlugins.map(item => [item.id, item]))
  for (const market of pluginCatalog) {
    const local = plugins.get(market?.id)
    if (!local || market.revokedReason || local.revokedReason) continue
    if (!isNewerVersion(market.version, local.version || market.installedVersion)) continue
    plan.push(classify('plugin', market, local, added(market.permissions, local.permissions)))
  }
  const skills = new Map(installedSkills.filter(item => !item.sourcePluginId && !item.builtinWorkflow).map(item => [item.id, item]))
  for (const market of skillMarket) {
    const local = skills.get(market?.id)
    if (!local || market.revokedReason) continue
    if (!isNewerVersion(market.version, local.version)) continue
    plan.push(classify('skill', market, local, added(market.allowedTools, local.allowedTools)))
  }
  return plan
}

function classify(kind, market, local, newGrants) {
  const item = { kind, id: market.id, name: market.name || local.name || market.id, from: local.version || '', to: market.version, market, local }
  if (market.requiresHostVersion) return { ...item, status: 'held', reason: 'appVersion' }
  if (newGrants.length) return { ...item, status: 'held', reason: 'permissions', added: newGrants }
  return { ...item, status: 'ready' }
}

/**
 * Runs the ready items one at a time through the injected single-item path. A failure keeps the old
 * version (the install paths stage before swapping) and does not stop the rest.
 * Returns { updated: [item], failed: [{ item, error }], held: [item] } for one summary toast.
 */
export async function runMarketUpdates(plan, { updatePlugin, updateSkill, isCurrent = () => true }) {
  const result = { updated: [], failed: [], held: plan.filter(item => item.status === 'held') }
  for (const item of plan.filter(entry => entry.status === 'ready')) {
    if (!isCurrent()) break
    try {
      await (item.kind === 'plugin' ? updatePlugin(item.market, item.local) : updateSkill(item.market, item.local))
      result.updated.push(item)
    } catch (error) {
      result.failed.push({ item, error: error?.message || String(error) })
    }
  }
  return result
}
