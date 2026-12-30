// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 知识库方案 A（dev-board#2472）：首页三栏、范围标签、回答第一行、存入按钮的门槛；以及界面接线。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { groupNotes, scopeLabel, orgLine, coverageLine, canSave, stripFrontMatter } from '../../src/components/vault/vaultHome.js'
import { stripLeadingBlankLines } from '../../src/components/vault/vaultTree.js'
import zh from '../../src/locales/zh-CN/vault.js'

const t = (key, args = {}) => {
  const raw = zh[key.replace(/^vault\./, '')]
  assert.ok(raw, `missing ${key}`)
  return raw.replace(/\{(\w+)\}/g, (_, k) => String(args[k]))
}
const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')

test('notes go into templates / guides / memos; "other" only appears when used', () => {
  const cols = groupNotes([
    { path: 'a', category: 'template' }, { path: 'b', category: 'memo' }, { path: 'c', category: 'guide' },
  ])
  assert.deepEqual(cols.map((c) => c.key), ['template', 'guide', 'memo'])
  const withOther = groupNotes([{ path: 'x', category: 'other' }, { path: 'y' }])
  assert.deepEqual(withOther.map((c) => [c.key, c.notes.length]), [['template', 0], ['guide', 0], ['memo', 0], ['other', 2]])
})

test('scope label says who can see the vault', () => {
  assert.equal(scopeLabel({ team: true, members: 12 }, t), '团队可见 · 12 人')
  assert.equal(scopeLabel({ team: true, members: 0 }, t), '团队可见')
  assert.equal(scopeLabel({ team: false }, t), '仅自己可见')
  assert.equal(orgLine({ team: true, firmName: '启衡律所', name: '争议解决组' }), '启衡律所 · 争议解决组')
  assert.equal(orgLine({ team: true, firmName: '', name: '争议解决组' }), '争议解决组')
})

test('the first answer line states what was actually read and used', () => {
  const sources = [{ checked: true }, { checked: false }]
  assert.equal(coverageLine({ total: 6, read: 6, readAll: true, sources }, t), '查了全部 6 篇，用到 2 篇，其中已核 1 篇。')
  assert.equal(coverageLine({ total: 6, read: 6, readAll: true, sources: [] }, t), '查了全部 6 篇，没有能回答这个问题的内容。')
  assert.equal(coverageLine({ total: 300, read: 8, readAll: false, sources }, t), '在 300 篇里检索，读了 8 篇，用到 2 篇，其中已核 1 篇。')
})

test('save needs a name, and a team save of a file with client names needs the replace box', () => {
  const team = { team: true }
  assert.equal(canSave({ name: '', team, names: [], replaceNames: true }), false)
  assert.equal(canSave({ name: ' ', team, names: [], replaceNames: true }), false)
  assert.equal(canSave({ name: 'NDA', team, names: ['东岳电子'], replaceNames: false }), false)
  assert.equal(canSave({ name: 'NDA', team, names: ['东岳电子'], replaceNames: true }), true)
  assert.equal(canSave({ name: 'NDA', team: { team: false }, names: ['东岳电子'], replaceNames: false }), true)
  assert.equal(canSave({ name: 'NDA', team, names: [], replaceNames: true, saving: true }), false)
})

test('the workspace opens on the home page, not on the "do you have a vault?" question', () => {
  const ws = read('../../src/components/vault/VaultWorkspace.vue')
  assert.match(ws, /<VaultHome/)
  assert.doesNotMatch(ws, /\(this\.loaded && !hasNotes\)/, 'an empty vault no longer auto-opens onboarding')
  assert.match(ws, /el\.setPreview\(true\)/, 'notes open in reading view')
  assert.match(ws, /v-if="asideShown"/, 'no empty backlinks column')
  assert.match(ws, /noteReview\.canCheck/, 'only people who may check see the button')
})

test('the save dialog shows the source, the client names and a category, and stays put after saving', () => {
  const dlg = read('../../src/components/vault/VaultSaveDialog.vue')
  assert.match(dlg, /vault\.saveFrom/)
  assert.match(dlg, /vault\.namesFound/)
  assert.match(dlg, /role="radiogroup"/)
  assert.match(dlg, /vault\.nameRequired/)
  assert.match(dlg, /class="vsd-bar"/)
  const host = read('../../src/pages/project-overview/project-overview.vue')
  assert.match(host, /@view="onVaultSavedView"/)
})

test('"save to vault" is the second item in the file menu, right after "add to AI chat"', () => {
  const tree = read('../../src/components/FileTree.vue')
  const ai = tree.indexOf("$t('fileTree.addToAiChat')")
  const vault = tree.indexOf("$t('vault.saveToVault')")
  const rename = tree.indexOf("$t('fileTree.rename')")
  assert.ok(ai > 0 && vault > ai && vault < rename, `${ai} ${vault} ${rename}`)
})

test('reading view hides the front-matter block', () => {
  assert.equal(stripFrontMatter('---\nawd-review: "pending"\n---\n# 标题\n'), '# 标题\n')
  assert.equal(stripFrontMatter('# 没有属性\n---\n'), '# 没有属性\n---\n')
  assert.equal(stripFrontMatter('---\nunterminated: 1\n# x'), '---\nunterminated: 1\n# x')
})

test('"open original file" in a team vault is only for the saver (the ids are local to their machine)', () => {
  const ws = read('../../src/components/vault/VaultWorkspace.vue')
  const line = ws.split('\n').find((l) => l.includes("$t('vault.openSource')"))
  assert.ok(line && line.includes('(!teamVault || noteReview.savedByMe)'), line)
})

test('a stale preview cannot end the loading state of a newer one', () => {
  const dlg = read('../../src/components/vault/VaultSaveDialog.vue')
  const fin = dlg.slice(dlg.indexOf('} finally {', dlg.indexOf('async load()')))
  assert.match(fin.slice(0, 400), /if \(source === this\.source\) \{\s*this\.loading = false/)
})

test('the home page says what a cloud AI receives, with or without notes (dev-board#3009)', () => {
  const home = read('../../src/components/vault/VaultHome.vue')
  assert.match(home, /<text class="vh-cloud-notice" data-vault-cloud-notice>\{\{ \$t\('vault\.cloudAiNotice'\) \}\}<\/text>/)
  assert.match(zh.cloudAiNotice, /笔记目录（含每篇的摘要或第一句）/, 'the list of notes goes out with a line of each, not only the related ones')
  assert.match(zh.cloudAiNotice, /可能发送全部笔记/, 'a small vault is sent whole')
})

test('db#2018: saving AI answers to vault strips leading blank lines on both matter and main chat paths', () => {
  assert.equal(stripLeadingBlankLines('\n\n# 诉讼流程\n1. 起诉\n'), '# 诉讼流程\n1. 起诉\n')
  assert.equal(stripLeadingBlankLines('  \r\n\t\n正文第一行\n\n第二段'), '正文第一行\n\n第二段')
  assert.equal(stripLeadingBlankLines('    indented code\n'), '    indented code\n')
  assert.equal(stripLeadingBlankLines('# 正常首行\n内容'), '# 正常首行\n内容')
  assert.equal(stripLeadingBlankLines('\n  \n'), '')
  const dlg = read('../../src/components/vault/VaultSaveDialog.vue')
  assert.match(dlg, /stripLeadingBlankLines\(this\.source\.markdown/)
  const host = read('../../src/pages/project-overview/project-overview.vue')
  assert.match(host, /type === 'save-vault'[\s\S]{0,200}stripLeadingBlankLines/)
})
