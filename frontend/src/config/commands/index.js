// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 命令注册表汇总 + 「状态快照 → 菜单树」的纯函数。
//
// 本文件**不许 import Vue / uni / 任何浏览器 API**——它要能被 node --test 直接
// 导入做加速键冲突与 when 求值的断言（tests/commands/commands.test.mjs）。
// 副作用全部在 utils/appMenuBridge.js 那一侧。

import { APP_COMMANDS } from './app.js'
import { FILE_COMMANDS } from './file.js'
import { EDIT_COMMANDS } from './edit.js'
import { DOCUMENT_COMMANDS } from './document.js'
import { AI_COMMANDS } from './ai.js'
import { VIEW_COMMANDS } from './view.js'
import { GO_COMMANDS } from './go.js'
import { TOOLS_COMMANDS } from './tools.js'
import { HELP_COMMANDS } from './help.js'
import { LOCALE_REGISTRY } from '../../locales/registry.js'

export const COMMANDS = [
  ...APP_COMMANDS, ...FILE_COMMANDS, ...EDIT_COMMANDS, ...DOCUMENT_COMMANDS,
  ...AI_COMMANDS, ...VIEW_COMMANDS, ...GO_COMMANDS, ...TOOLS_COMMANDS, ...HELP_COMMANDS,
]

export const COMMAND_BY_ID = new Map(COMMANDS.map((c) => [c.id, c]))

/** 菜单栏从左到右的顺序与标题。'app' 由主进程用应用名渲染，这里不给 label。 */
export const MENU_ORDER = [
  { id: 'app' },
  { id: 'file', label: { zh: '文件', 'zh-TW': '檔案', en: 'File' } },
  { id: 'edit', label: { zh: '编辑', 'zh-TW': '編輯', en: 'Edit' } },
  { id: 'document', label: { zh: '文档', 'zh-TW': '文件', en: 'Document' } },
  { id: 'ai', label: { zh: 'AI', 'zh-TW': 'AI', en: 'AI' } },
  { id: 'view', label: { zh: '视图', 'zh-TW': '檢視', en: 'View' } },
  { id: 'go', label: { zh: '转到', 'zh-TW': '前往', en: 'Go' } },
  { id: 'tools', label: { zh: '工具', 'zh-TW': '工具', en: 'Tools' } },
  { id: 'help', label: { zh: '帮助', 'zh-TW': '說明', en: 'Help' } },
]

/**
 * 编辑器保留键：这些裸键在 LibreOffice Writer 里有既定语义，菜单不许征用
 * （macOS 上 NSMenu 的 key equivalent 先于响应链，挂上去等于永久抢走）。
 * 例外是 A 档「语义同构」的那几个——菜单项做的事就是编辑器里那个键做的事。
 * 口径见 spec §4，断言在 tests/commands/commands.test.mjs。
 */
export const EDITOR_RESERVED_EXCEPTIONS = new Set([
  'CmdOrCtrl+O', 'CmdOrCtrl+W', 'CmdOrCtrl+F', 'CmdOrCtrl+,',
])

const lang = (l) => (String(l || '').startsWith('zh') ? 'zh' : 'en')

/** 取本地化文案。label 是 {zh,'zh-TW',en}：繁体（zh-TW/zh-HK/zh-Hant）用 'zh-TW'（D28），其余中文用 zh，别的语言有自己的就用自己的，没有用 en。 */
export function labelOf(item, appLang) {
  const l = item && item.label
  if (!l) return ''
  if (lang(appLang) === 'en') return l[appLang] || l.en || l.zh || ''
  if (/^zh-(TW|HK|MO|Hant)/i.test(String(appLang || ''))) return l['zh-TW'] || l.zh || l.en || ''
  return l.zh || l.en || ''
}

/**
 * 快捷键提示文字（D16：顶栏图标按钮的悬停提示带上快捷键）。macOS 用 ⌥⌘B 这类符号，
 * 其他平台写成 Ctrl+Alt+B。没有快捷键的命令返回空串。
 * @param {string} id 命令 id
 * @param {boolean} [mac] 默认按 navigator.platform 判断
 */
export function accelHint(id, mac = typeof navigator !== 'undefined' && /Mac/i.test(navigator.platform || '')) {
  const cmd = COMMANDS.find((c) => c.id === id)
  const a = cmd && cmd.accel
  if (!a) return ''
  if (mac) {
    return String(a).replace(/CmdOrCtrl|Command|Cmd/g, '⌘').replace(/Alt|Option/g, '⌥')
      .replace(/Shift/g, '⇧').replace(/Control|Ctrl/g, '⌃').replace(/\+/g, '')
  }
  const parts = String(a).replace(/CmdOrCtrl|Command|Cmd/g, 'Ctrl').split('+')
  const order = ['Ctrl', 'Alt', 'Shift']
  const mods = order.filter((m) => parts.includes(m))
  const keys = parts.filter((p) => !order.includes(p))
  return [...mods, ...keys].join('+')
}

/**
 * when 求值：枚举全部满足才通过。不做表达式引擎（YAGNI，见 README）。
 * 同一个判定同时决定「菜单项是否 enabled」和「命令是否允许执行」——
 * 客户视图下按加速键必须什么都不发生，不能只是菜单项不渲染（spec §6.3）。
 */
export function isEnabled(cmd, state) {
  const tokens = (cmd && cmd.when) || []
  if (!tokens.length) return true
  const s = state || {}
  const f = s.flags || {}
  for (const t of tokens) {
    switch (t) {
      case 'workbench': if (s.page !== 'workbench') return false; break
      case 'project': if (!f.hasProject) return false; break
      case 'tab': if (!f.hasTab) return false; break
      case 'docTab': if (!f.isDocTab) return false; break
      // Word or a .txt/.md tab (Find works in both; patrol 20261204-1540)
      case 'findTab': if (!f.isDocTab && !f.isTextTab) return false; break
      case 'split': if (!f.splitMode) return false; break
      case 'notClient': if (s.role === 'CLIENT') return false; break
      case 'aiRunning': if (!f.aiRunning) return false; break
      // 助理的对话没有「问答 / 计划」可选（dev-board#2588）
      case 'aiModes': if (f.aiModeFixed) return false; break
      case 'notAiRunning': if (f.aiRunning) return false; break
      // Brands without optional ids.office hide and disable Office add-in commands (dev-board#71)
      case 'officeAddin': if (f.hasOfficeAddin === false) return false; break
      // 未知 token 一律判否：写错了要立刻看得见，而不是悄悄放行
      default: return false
    }
  }
  return true
}

/** 一条命令的名字：有分平台说法的按 state.platform 取。菜单与命令面板共用。 */
export function commandLabel(cmd, state, appLang) {
  const own = cmd.labelByPlatform && state && cmd.labelByPlatform[state.platform]
  return labelOf(own ? { label: own } : cmd, appLang)
}

function toItem(cmd, state, appLang) {
  const item = {
    id: cmd.id,
    label: commandLabel(cmd, state, appLang),
    enabled: isEnabled(cmd, state),
  }
  if (cmd.accel) item.accel = cmd.accel
  if (cmd.type === 'checkbox') {
    item.type = 'checkbox'
    item.checked = !!((state && state.flags) || {})[cmd.checked]
  }
  if (cmd.id === 'app.language') {
    const currentPref = (state && state.langPref) || appLang || 'zh-CN'
    const followLabel = labelOf({ label: { zh: '跟随系统', 'zh-TW': '跟隨系統', en: 'Follow System' } }, appLang)
    item.submenu = [
      {
        id: 'app.lang.system',
        label: followLabel,
        type: 'checkbox',
        checked: currentPref === 'system',
        enabled: true,
      },
      ...LOCALE_REGISTRY.map((entry) => ({
        id: `app.lang.${entry.code}`,
        label: entry.nativeName,
        type: 'checkbox',
        checked: currentPref === 'system' ? false : appLang === entry.code,
        enabled: true,
      })),
    ]
  }
  return item
}

/** 同一 group 的连成一块，跨 group 之间插分隔线。 */
function withSeparators(entries) {
  const out = []
  let prev = null
  for (const e of entries) {
    if (prev !== null && e.group !== prev) out.push({ type: 'separator' })
    out.push(e.item)
    prev = e.group
  }
  return out
}

/**
 * 把状态快照渲染成可 JSON 序列化的菜单树，交给主进程变成 NSMenu。
 *
 * 动态子菜单（最近打开 / 切换项目 / 打开视图）在这里现场生成——它们的条目数
 * 随用户与运行时（角色、已启用 skill、动态插件）变化，写不进静态表。
 */
export function buildMenuPayload(state, appLang) {
  const s = state || {}
  const menus = []
  for (const m of MENU_ORDER) {
    const entries = COMMANDS
      .filter((c) => c.menu === m.id && c.inMenu !== false && !(c.hideWhen && !isEnabled({ when: [c.hideWhen] }, s)))
      .map((c) => ({ group: c.group || 0, item: toItem(c, s, appLang) }))

    // 文件 → 打开最近（group 2，夹在打开动作与导入之间）
    if (m.id === 'file') {
      const recent = (s.recent || []).map((r) => ({
        id: 'file.openRecent:' + r.id,
        label: String(r.name || r.id),
        enabled: true,
      }))
      entries.push({
        group: 2,
        item: {
          id: 'file.openRecent',
          label: labelOf({ label: { zh: '打开最近', 'zh-TW': '開啟最近使用', en: 'Open Recent' } }, appLang),
          enabled: recent.length > 0,
          submenu: recent.length ? recent : [{
            id: 'file.openRecent.empty',
            label: labelOf({ label: { zh: '暂无最近项目', 'zh-TW': '尚無最近專案', en: 'No Recent Projects' } }, appLang),
            enabled: false,
          }],
        },
      })
    }

    // 视图 → 打开视图（rail 全量，含 skill 门控与动态插件）
    if (m.id === 'view') {
      const views = (s.views || []).map((v) => ({
        id: 'view.open:' + v.key,
        label: String(v.label || v.key),
        enabled: true,
        type: 'checkbox',
        checked: s.activeView === v.key,
      }))
      if (views.length) {
        entries.push({
          group: 2,
          item: {
            id: 'view.openView',
            label: labelOf({ label: { zh: '打开视图', 'zh-TW': '開啟檢視', en: 'Open View' } }, appLang),
            enabled: s.page === 'workbench',
            submenu: views,
          },
        })
      }
    }

    // 转到 → 切换项目（最近项目里排除当前这个）
    if (m.id === 'go') {
      const others = (s.recent || []).filter((r) => String(r.id) !== String(s.projectId))
      if (others.length) {
        entries.push({
          group: 3,
          item: {
            id: 'go.switchProject',
            label: labelOf({ label: { zh: '切换项目', 'zh-TW': '切換專案', en: 'Switch Project' } }, appLang),
            enabled: true,
            submenu: others.map((r) => ({
              id: 'go.switchProject:' + r.id,
              label: String(r.name || r.id),
              enabled: true,
            })),
          },
        })
      }
    }

    if (!entries.length) continue
    entries.sort((a, b) => a.group - b.group)
    menus.push({
      id: m.id,
      label: m.label ? labelOf(m, appLang) : undefined,
      items: withSeparators(entries),
    })
  }
  // BUG-30：主进程的「编辑 > 撤销/重做」要知道当前是不是在文档标签上——LOWA
  // 引擎是画布渲染，Electron 的 role:'undo' 只认浏览器原生编辑历史，对它没用，
  // 文档标签激活时得转发给渲染层走跟工具栏撤销同一条命令通道（见 app-menu.js）。
  // 只给这一个布尔，不是整份 flags：菜单树以外的运行时细节不该越过这条边界。
  // isOfficeTab（dev-board#1977）：任一 LOWA 文档（Word/Excel/PPT），撤销/重做按它转发；
  // isDocTab 仍只表示 Writer，修订类命令照旧按它点亮。
  return { menus, flags: { isDocTab: !!(s.flags && s.flags.isDocTab), isOfficeTab: !!(s.flags && s.flags.isOfficeTab) } }
}
