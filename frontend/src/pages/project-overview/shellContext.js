// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Workbench shell model (dev-board#2055, spec readiness/specs/S1-shell-model.md).
// The focused pane's active tab is the single source of truth. A plugin tab whose plugin has a workspace view is the
// "context": the side panel shows that plugin's side view, or collapses when it has none, and the rail highlights it.
// Any other tab (file, welcome, settings…) puts a stale context panel back to the last core panel. Core panels
// (files, search, version, market, staging…) and side-only plugins are tools: tab switches never move them.
// Zero Vue/uni dependencies so node --test can run it (tests/project-home/shell-context.test.mjs).
import { canOpenPluginWorkspace, hasPluginPanel } from '../../utils/pluginViews.js'

// Has a workspace: a declared workspace view, or a legacy plugin (summary card + workspace) with no side view of its own.
export const isContextPlugin = (plugin) => !!plugin && canOpenPluginWorkspace(plugin, true) && (!!plugin.workspaceView || !plugin.sidebarView)

/** The plugin whose context this tab is, or null. */
export function contextPluginOf(tab, plugins) {
  if (!tab || tab.tabType !== 'plugin') return null
  const plugin = (plugins || []).find((p) => p.pluginId === tab.pluginId)
  return isContextPlugin(plugin) ? plugin : null
}

/** True when the side-panel key belongs to a context plugin (its panel must follow its tab). */
export function isContextPaneKey(key, plugins) {
  return !!key && isContextPlugin((plugins || []).find((p) => p.key === key))
}

/**
 * What the side panel should show for this active tab.
 * @returns {null | { paneKey: string|null }} null = leave the panel as it is; paneKey null = collapse it.
 */
export function shellSideFor(tab, plugins, { leftPaneKey, lastCorePaneKey }) {
  const plugin = contextPluginOf(tab, plugins)
  if (plugin) return { paneKey: hasPluginPanel(plugin) ? plugin.key : null }
  if (isContextPaneKey(leftPaneKey, plugins)) return { paneKey: lastCorePaneKey || null }
  return null
}

/** The one rail item to highlight: an open core panel, else the active context (even with the panel collapsed). */
export function railActiveKey({ plugins, contextKey, leftPaneKey, sidebarCollapsed }) {
  if (!sidebarCollapsed && leftPaneKey && !isContextPaneKey(leftPaneKey, plugins)) {
    return leftPaneKey === 'plugin-search' ? 'files' : leftPaneKey
  }
  return contextKey || null
}

/** Plugin side views kept alive (S1b): switching or collapsing the panel must not rebuild the iframe. */
export const SIDE_POOL_MAX = 4

/** Move key to the front of the most-recently-used list; returns the same array when nothing changes. */
export function touchSidePool(lru, key, max = SIDE_POOL_MAX) {
  if (!key || lru[0] === key) return lru
  return [key, ...lru.filter((k) => k !== key)].slice(0, max)
}
