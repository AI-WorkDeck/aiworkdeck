// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 插件专属视觉标识（左侧栏 rail、主工作区标签栏、插件市场列表与详情页统一复用）。
//
// 设计原则：
// 1. 品牌型插件（如「包晴天 · 案源与笔记」）优先使用高辨识度的专属头像图片（avatarUrl）。
// 2. 工具/协作型插件（如「尽调报告」「项目沟通」「腾讯会议」）使用各自语义鲜明的线性 SVG 路径，
//    严禁让多个插件回退到同一把默认拼图/积木图标（dev-board#1276）。

import { reactive } from 'vue'
import { ICONS } from './icons.js'

export const PLUGIN_AVATAR_URLS = Object.freeze({
  baoqingtian: '/static/icons/plugin-baoqingtian.png',
})

export const PLUGIN_GLYPH_MAP = Object.freeze({
  'lawfirm-management': ICONS.lawfirm,
  lawfirm: ICONS.lawfirm,
  'project-im': ICONS.projectIm,
  'due-diligence': ICONS.dueDiligence,
  'tencent-meeting': ICONS.tmeet,
  tmeet: ICONS.tmeet,
  baoqingtian: ICONS.baoqingtian,
  voice: ICONS.audioLines,
  search: ICONS.search,
  calendar: ICONS.calendar,
  favorites: ICONS.star,
  clipboard: ICONS.copyDoc,
  insight: ICONS.bookSearch,
  desensitize: ICONS.catCompliance,
  'litigation-visual': [
    'M3 17h18',
    'M7 17v-4',
    'M12 17V8',
    'M17 17v-7',
    'M7 11a2 2 0 1 0 0-4 2 2 0 0 0 0 4Z',
    'M17 8a2 2 0 1 0 0-4 2 2 0 0 0 0 4Z',
  ],
  'plugin-dev': ['M9 8l-5 4 5 4', 'M15 8l5 4-5 4', 'M13 5l-2 14'],
  'tabular-review': ['M4 5h16v14H4z', 'M4 10h16', 'M4 15h16', 'M10 5v14'],
  'theme-inkwash-zen': [
    'M12 3a9 9 0 1 0 8.5 6.1',
    'M18 3c-2.5 1.5-4.5 4.2-5 7.5 2.8-.4 5.3-2.2 6.8-4.7',
    'M12 13.5a1.5 1.5 0 1 0 0-3 1.5 1.5 0 0 0 0 3Z',
  ],
  'theme-anime-twilight': [
    'M12 3l1.9 4.6L18.5 9l-4.6 1.9L12 15.5l-1.9-4.6L5.5 9l4.6-1.4L12 3Z',
    'M18.5 14.5l.9 2.1 2.1.9-2.1.9-.9 2.1-.9-2.1-2.1-.9 2.1-.9.9-2.1Z',
    'M4 19c4-3 9-4.5 16-5',
  ],
  'theme-aurora-glass': [
    'M12 2L4.5 9.5 12 22l7.5-12.5L12 2Z',
    'M4.5 9.5h15',
    'M12 2v20',
  ],
})

export function normalizePluginKey(rawId) {
  const s = String(rawId || '').trim().toLowerCase()
  if (!s) return ''
  return s.startsWith('plugin-') ? s.slice('plugin-'.length) : s
}

/**
 * 获取插件的专属头像 URL（若该插件以品牌头像呈现，如包晴天）。
 * @param {string} pluginId
 * @returns {string|null}
 */
export function getPluginAvatarUrl(pluginId) {
  const id = normalizePluginKey(pluginId)
  return PLUGIN_AVATAR_URLS[id] || null
}

/**
 * 获取插件的专属 SVG 路径数组（string[]）。
 * @param {string} pluginId
 * @returns {string[]}
 */
export function getPluginGlyphPaths(pluginId) {
  const id = normalizePluginKey(pluginId)
  return PLUGIN_GLYPH_MAP[id] || ICONS.blocks
}

/**
 * 获取供 left-rail 使用的 `{ d }[]` 结构。
 * @param {string} pluginId
 * @returns {{ d: string }[]}
 */
export function getPluginRailSvgPaths(pluginId) {
  return getPluginGlyphPaths(pluginId).map((d) => ({ d }))
}

// dev-board#2134: plugins without an entry above fall back to their own manifest `icon`, served from inside the
// plugin package by GET /api/plugin-web/<id>/__icon and shown with <image>/<img> (never inline SVG markup).
// Older registry manifests put an emoji in `icon`; only a relative image path inside the package counts.
const PACKAGE_ICON_PATH = /^(?!\/)(?!.*\.\.)[A-Za-z0-9_./-]{1,200}\.(png|jpe?g|webp|gif|svg)$/i

export function isPackageIconPath(icon) {
  return typeof icon === 'string' && PACKAGE_ICON_PATH.test(icon)
}

/** Icon URLs that failed to load this session; templates drop back to the glyph for them. */
export const brokenPluginIcons = reactive(new Set())

export function markPluginIconBroken(url) {
  if (url) brokenPluginIcons.add(url)
}

/** The avatar to render: null when absent or known broken, so the glyph (generic grid at worst) shows instead. */
export function usablePluginAvatar(url) {
  return url && !brokenPluginIcons.has(url) ? url : null
}
