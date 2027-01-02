// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「工具」菜单：动作类小工具。与「视图」的分工是——视图管面板显隐，工具管做事。
//
// 截图取词用 Alt+CmdOrCtrl+4 而不是 Shift+Cmd+4：后者是 macOS 系统截图，
// 系统快捷键优先级高于应用菜单，我们根本收不到（spec §4.2）。

export const TOOLS_COMMANDS = [
  {
    id: 'tools.ocrCapture',
    label: { zh: '截图取词', 'zh-TW': '截圖取詞', en: 'Screen Capture OCR' },
    accel: 'Alt+CmdOrCtrl+4',
    menu: 'tools', group: 1,
    when: ['workbench', 'notClient'],
    run: 'wb:ocrCapture',
  },
  {
    id: 'tools.newBrowserTab',
    label: { zh: '新建浏览器标签', 'zh-TW': '新增瀏覽器分頁', en: 'New Browser Tab' },
    menu: 'tools', group: 1,
    when: ['workbench', 'notClient'],
    run: 'wb:openBrowserTab',
  },
  {
    id: 'tools.activityRecord',
    label: { zh: '工作记录', 'zh-TW': '工作記錄', en: 'Activity Log' },
    menu: 'tools', group: 1,
    type: 'checkbox', checked: 'recording',
    when: ['workbench', 'notClient'],
    run: 'wb:toggleRecording',
  },

  {
    id: 'tools.officeAddin',
    label: { zh: '安装 Office 插件…', 'zh-TW': '安裝 Office 外掛…', en: 'Install Office Add-in…' },
    menu: 'tools', group: 2,
    when: ['notClient', 'officeAddin'],
    hideWhen: 'officeAddin',
    run: 'app:openSettings:components',
  },

  {
    id: 'tools.feedback',
    label: { zh: '反馈…', 'zh-TW': '意見回饋…', en: 'Send Feedback…' },
    menu: 'tools', group: 3,
    run: 'app:openFeedback',
  },
]
