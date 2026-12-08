// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// dev-board#2034: Update all (button in the Plugins panel's Installed header) and automatic updates
// (Settings › 自动更新插件, default ON; runs after each background registry check, never blocks the UI).
// Every item goes through the single-item path (utils/pluginUpdateFlow.js / skill install), so signature,
// minHostVersion and declared-tool checks are the same as a one-by-one update. Held items stay as 有更新.
import { pluginUpdates } from './usePluginUpdates.js'
import { getPlugins, getSkills, getSkillMarket, installMarketPlugin, installBundledPlugin, installMarketSkill, setPluginEnabled } from '@/services/api.js'
import { planMarketUpdates, runMarketUpdates, isMarketAutoUpdateOn } from '@/utils/marketAutoUpdate.js'
import { applyPluginUpdate } from '@/utils/pluginUpdateFlow.js'
import { t } from '@/i18n'

const asList = res => Array.isArray(res) ? res : (Array.isArray(res?.data) ? res.data : [])
let running = null
// An automatic attempt that failed is not retried for the same version in this session (no toast every 5 min).
const failedAuto = new Set()

export async function loadMarketUpdatePlan() {
  const [plugins, skills, market] = await Promise.allSettled([getPlugins(), getSkills(), getSkillMarket()])
  return planMarketUpdates({
    pluginCatalog: pluginUpdates.catalog,
    installedPlugins: plugins.status === 'fulfilled' ? asList(plugins.value) : pluginUpdates.installed,
    skillMarket: market.status === 'fulfilled' ? (market.value?.skills || []) : [],
    installedSkills: skills.status === 'fulfilled' ? asList(skills.value) : [],
  })
}

const pluginApi = {
  install: market => (market.bundled ? installBundledPlugin(market.id) : installMarketPlugin(market.id)),
  getPlugins,
  setEnabled: setPluginEnabled,
}

/** Runs ready updates (all of them, or the automatic subset). One summary toast; returns the run result. */
export function updateAllMarketItems({ auto = false } = {}) {
  if (running) return running
  running = (async () => {
    let plan = await loadMarketUpdatePlan()
    if (auto) plan = plan.filter(item => item.status !== 'ready' || !failedAuto.has(item.id + '@' + item.to))
    const needsLook = []
    const result = await runMarketUpdates(plan, {
      updatePlugin: async (market, local) => {
        const { hint } = await applyPluginUpdate(market, local, pluginApi)
        if (hint) needsLook.push(market.id)
      },
      updateSkill: market => installMarketSkill(market.id),
    })
    if (auto) for (const { item } of result.failed) failedAuto.add(item.id + '@' + item.to)
    if (result.updated.length || result.failed.length) {
      uni.$emit('awd:market-changed')
      uni.showToast({ title: summaryText(result, needsLook.length), icon: 'none', duration: 3500 })
    }
    return { ...result, needsLook }
  })().finally(() => { running = null })
  return running
}

export function summaryText(result, needsLook = 0) {
  const parts = []
  if (result.updated.length) parts.push(t('market.updateAllUpdated', { n: result.updated.length }))
  if (result.failed.length) parts.push(t('market.updateAllFailed', { n: result.failed.length }))
  if (needsLook) parts.push(t('market.updateAllNeedsLook', { n: needsLook }))
  if (result.held.length) parts.push(t('market.updateAllHeld', { n: result.held.length }))
  return parts.join(t('market.listSeparator'))
}

function onChecked() {
  if (!isMarketAutoUpdateOn() || running) return
  updateAllMarketItems({ auto: true }).catch(error => console.warn('[market] automatic update failed', error))
}

/** Started next to startPluginUpdateChecks (project-overview); returns the stop function. */
export function startMarketAutoUpdates() {
  uni.$on('awd:market-update-checked', onChecked)
  return () => uni.$off('awd:market-update-checked', onChecked)
}
