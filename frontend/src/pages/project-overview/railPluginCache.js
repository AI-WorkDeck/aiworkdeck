// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Last known rail plugins (dev-board#2055 S2a). Lets the rail paint its plugin items while the bundled backend is
// still starting. Cached items are inert: they only ever feed the rail, render with a pending look, and a click is
// replayed only after the live plugin list confirms the plugin — a disabled or revoked plugin can never open from here.
// Nothing executable is cached (no entry URLs, permissions or tools); only what the rail needs to draw the button.
// Zero Vue/uni dependencies so node --test can run it (tests/project-home/rail-plugin-cache.test.mjs).

export const RAIL_PLUGIN_CACHE_KEY = 'awd_rail_plugin_cache'

const strip = (view) => (view ? { id: view.id, placement: view.placement, scope: view.scope } : null)

/** Remember the live rail plugins (call after every successful plugin list load). */
export function saveRailPluginCache(storage, plugins) {
  try {
    const items = (plugins || []).map((p) => ({
      key: p.key, pluginId: p.pluginId, labelKey: p.labelKey || '', label: p.label || '',
      hasDeclaredViews: !!p.hasDeclaredViews, legacyThemeGallery: !!p.legacyThemeGallery,
      views: (p.views || []).map(strip),
    }))
    storage.setStorageSync(RAIL_PLUGIN_CACHE_KEY, { v: 1, items })
  } catch (e) { /* storage unavailable: the next launch simply waits for the live list */ }
}

/** True when this machine has shown the workbench before (the shell-first launch needs something to show). */
export function hasRailPluginCache(storage) {
  try {
    const saved = storage.getStorageSync(RAIL_PLUGIN_CACHE_KEY)
    return !!saved && saved.v === 1 && Array.isArray(saved.items)
  } catch (e) {
    return false
  }
}

/** Cached rail items, marked pending. `decorate(item)` may add host-side presentation (icons). */
export function loadRailPluginCache(storage, decorate = (item) => item) {
  try {
    const saved = storage.getStorageSync(RAIL_PLUGIN_CACHE_KEY)
    if (!saved || saved.v !== 1 || !Array.isArray(saved.items)) return []
    return saved.items
      .filter((p) => p && typeof p.key === 'string' && p.key.startsWith('plugin-') && typeof p.pluginId === 'string')
      .map((p) => {
        const views = Array.isArray(p.views) ? p.views.filter(Boolean) : []
        return decorate({
          ...p, views, pending: true, isDynamic: true,
          sidebarView: views.find((v) => v.placement === 'sidebar') || null,
          workspaceView: views.find((v) => v.placement === 'workspace') || null,
        })
      })
  } catch (e) {
    return []
  }
}
