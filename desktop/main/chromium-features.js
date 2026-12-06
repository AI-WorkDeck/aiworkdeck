// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 启动期 Chromium 特性开关（必须在 app ready 之前设）。
//
// PdfInk2（dev-board#1969）：内置 PDF 查看器的批注/签名墨迹工具。画上去的笔迹只存在于当前
// 查看器里，宿主没有把它写回项目文件的通路，关标签也不提示——律师在这里「签了字」再打开就没了。
// 宁可不给这个工具，也不让它静默丢数据；接通保存之前不要重新打开。
const DISABLED_FEATURES = ['PdfInk2']

function applyChromiumSwitches(app) {
  app.commandLine.appendSwitch('disable-features', DISABLED_FEATURES.join(','))
}

module.exports = { DISABLED_FEATURES, applyChromiumSwitches }
