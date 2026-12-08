// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1203-0530：Markdown 预览里 `- [ ] 事项` 显示成字面的「[ ]」。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { renderMarkdown } from '../../src/utils/markdownRenderer.js'

test('task list items render a read-only checkbox, checked for [x]', () => {
  const html = renderMarkdown('- 事项一：**提交答辩状**\n- [ ] 事项三：12月5日前提交答辩状\n- [x] 已完成')
  assert.equal((html.match(/<input type="checkbox" class="md-task-check" disabled>/g) || []).length, 1)
  assert.equal((html.match(/<input type="checkbox" class="md-task-check" disabled checked>/g) || []).length, 1)
  assert.doesNotMatch(html, /\[ \]|\[x\]/)
  assert.match(html, /<li class="md-task-item" style="list-style:none"><input[^>]*> 事项三：12月5日前提交答辩状<\/li>/)
  assert.match(html, /<li>事项一：<strong>提交答辩状<\/strong><\/li>/)
})

test('brackets outside a list item, or without the space, stay text; html stays escaped', () => {
  assert.match(renderMarkdown('[ ] 不是列表'), /<p>\[ \] 不是列表<\/p>/)
  assert.match(renderMarkdown('- [x]没有空格'), /\[x\]没有空格/)
  assert.match(renderMarkdown('- [ ] <img src=x onerror=alert(1)>'), /&lt;img src=x onerror=alert\(1\)&gt;/)
})

test('the file preview and the vault use the same plugin', () => {
  for (const file of ['PlainTextEditor.vue', 'vault/VaultOnboarding.vue', 'vault/VaultWorkspace.vue']) {
    const src = readFileSync(new URL(`../../src/components/${file}`, import.meta.url), 'utf8')
    assert.match(src, /new MarkdownIt\(\{[^}]*\}\)\)\.use\(taskListPlugin\)/, file)
  }
})
