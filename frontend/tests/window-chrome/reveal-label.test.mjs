// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2610：文件树 / 预览 / 导出提示里的「在访达中显示」按平台选文案键。
import test from 'node:test'
import assert from 'node:assert/strict'

import { readFileSync } from 'node:fs'

// windowChrome.js 顶部用 vite 的 '@' 别名 import host，纯 node --test 解析不了；
// 照 maximize-outline.test.mjs 的老办法，从源码里摘出这三个函数，host 换成桩。
const source = readFileSync(new URL('../../src/utils/windowChrome.js', import.meta.url), 'utf8')
const pick = (name) => {
  const m = source.match(new RegExp(`export function ${name}\\([^{]*\\{[\\s\\S]*?\\n\\}`))
  assert.ok(m, name + ' 的函数体没找到——签名或导出方式变了？同步改这里的正则')
  return m[0].replace(/^export /, '')
}
const { revealInFolderKey, revealFailedKey } = new Function('host', `
${pick('hostPlatform')}
${pick('revealInFolderKey')}
${pick('revealFailedKey')}
return { revealInFolderKey, revealFailedKey }`)({ chrome: null })

test('revealInFolderKey：mac 访达、Windows 资源管理器、Linux 文件管理器', () => {
  assert.equal(revealInFolderKey('darwin'), 'fileTree.revealInFinder')
  assert.equal(revealInFolderKey('win32'), 'fileTree.revealInExplorer')
  assert.equal(revealInFolderKey('linux'), 'fileTree.revealInFileManager')
})

test('revealFailedKey：失败提示同样不在 Windows / Linux 上说访达', () => {
  assert.equal(revealFailedKey('darwin'), 'workbench.revealFailed')
  assert.equal(revealFailedKey('win32'), 'workbench.revealFailedExplorer')
  assert.equal(revealFailedKey('linux'), 'workbench.revealFailedFileManager')
})
