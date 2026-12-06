// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A3（dev-board#1998）：AI 回答里引用团队知识库笔记的 [[笔记名]]——渲染成可点链接、汇总成出处条、点开在知识库标签里打开。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { renderMarkdown, vaultCitations } from '../../src/utils/markdownRenderer.js'
import { vaultTabMethods } from '../../src/pages/project-overview/vaultTab.js'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')

test('[[note]] renders as a vault link only where the caller asks for it', () => {
  const answer = '落款写律所全称 [[律师函模板]]。\n\n参考团队知识库：[[律师函模板]]、[[AI Memory/律师函审核与落款规范|审核规范]]'
  const on = renderMarkdown(answer, { vaultLinks: true })
  assert.match(on, /<a class="vault-link" href="#" data-vault-target="律师函模板">律师函模板<\/a>/)
  assert.match(on, /data-vault-target="AI Memory\/律师函审核与落款规范">审核规范<\/a>/)
  // 其余 Markdown 预览（项目里的 .md 文件、计划卡）保持原样文字
  const off = renderMarkdown(answer, {})
  assert.ok(!off.includes('vault-link'), off)
  assert.ok(off.includes('[[律师函模板]]'), off)
  assert.ok(renderMarkdown('![[logo.png]] [[<b>x</b>]]', {}).includes('![[logo.png]] [[&lt;b&gt;x&lt;/b&gt;]]'))
})

test('citations are unique, in order, and skip code and embeds', () => {
  const text = [
    '按 [[律师函模板]] 办，另见 [[诉前保全]]。',
    '```\n[[代码里的不算]]\n```',
    '行内 `[[也不算]]`，图片 ![[logo.png]] 不算。',
    '参考团队知识库：[[律师函模板]]、[[诉前保全#担保|担保]]',
  ].join('\n\n')
  assert.deepEqual(vaultCitations(text), ['律师函模板', '诉前保全'])
  assert.deepEqual(vaultCitations('没有引用'), [])
  assert.deepEqual(vaultCitations(''), [])
})

test('clicking a citation resolves it and opens the note; unknown notes only toast', async () => {
  const opened = []
  const toasts = []
  globalThis.uni = { showToast: (o) => toasts.push(o.title) }
  const host = {
    ...vaultTabMethods,
    isChatMode: true,
    chatCanvasOpen: false,
    $t: (k) => k,
    openVaultTab(target) { opened.push(target) },
  }
  const resolve = async (target) => ({ path: target === '律师函模板' ? '范本/律师函模板.md' : null })
  assert.equal(await host.openVaultLinkFromChat('律师函模板', resolve), true)
  assert.deepEqual(opened, [{ path: '范本/律师函模板.md' }])
  assert.equal(host.chatCanvasOpen, true, 'chat mode shows the canvas the tab lives in')
  assert.equal(await host.openVaultLinkFromChat('不存在', resolve), false)
  assert.equal(await host.openVaultLinkFromChat('x', async () => { throw new Error('offline') }), false)
  assert.deepEqual(toasts, ['vault.aiSourceMissing', 'vault.aiSourceMissing'])
  assert.equal(opened.length, 1, 'never creates an empty note from a chat citation')
  delete globalThis.uni
})

test('the chat bubble wires links and the sources row to the workbench', () => {
  const bubble = read('../../src/components/AgentMessage/RootBubble.vue')
  assert.match(bubble, /<MarkdownPreview v-else[^>]*:vault-links="vaultEnabled"[^>]*@vault-link="openVaultNote"/)
  assert.match(bubble, /v-if="vaultSources\.length" class="vault-sources"/)
  assert.match(bubble, /class="vault-source-chip"[^>]*@click.stop="openVaultNote\(source\)"/)
  assert.match(bubble, /inject\('openVaultNote', null\)/)
  const preview = read('../../src/components/MarkdownPreview.vue')
  assert.match(preview, /closest\('a\.vault-link'\)/)
  // 外链处理跳过知识库链接（href="#" 不能被当成外链打开）
  const ext = read('../../src/utils/externalLink.js')
  assert.match(ext, /closest\('a\[href\]:not\(\.vault-link\)'\)/)
  const shell = read('../../src/pages/project-overview/project-overview.vue')
  assert.match(shell, /openVaultNote: \(target\) => this\.openVaultLinkFromChat\(target, resolveVaultLink\)/)
})
