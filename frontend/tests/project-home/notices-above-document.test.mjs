// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 编辑器上方只许有高度固定的东西：一条提示出现或消失就把文档推动，单击会变成拖选，接着打的字换掉原文。
// 新加的提示条放进 LibreOfficeEditor 的 EditorNoticeRow，不要加进这里的名单。
// 真页面里逐条开关、逐帧量位置的是 tests/lowa-e2e/notices-do-not-move-document.mjs。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { baseParse } from '@vue/compiler-dom'
import { parse } from '@vue/compiler-sfc'

const read = file => readFileSync(new URL('../../src/' + file, import.meta.url), 'utf8')
const template = file => baseParse(parse(read(file)).descriptor.template.content)
const nodes = node => [node, ...(node.children || []).flatMap(nodes)]
const elements = node => node.children.filter(n => n.type === 1)
const classes = node => node.props?.find(p => p.name === 'class' && p.value)?.value.content || ''
const condition = (node, name) => node.props.find(p => p.type === 7 && p.name === name)?.exp?.content
const name = node => node.tag === 'view' ? classes(node) : node.tag
const before = (list, name) => list.slice(0, list.findIndex(n => classes(n).split(' ').includes(name)))

test('between the toolbar and the document there is one row, always there', () => {
  const root = elements(template('components/LibreOfficeEditor.vue'))[0]
  const above = before(elements(root), 'libre-body')
  // the loading cover is laid over the editor; the reserve is the toolbar's own height while it loads
  assert.deepEqual(above.map(name), ['libre-loading', 'EditorToolbar', 'libre-toolbar-reserve', 'EditorNoticeRow'])
  assert.ok(!above.at(-1).props.some(p => p.type === 7 && ['if', 'else', 'else-if', 'show'].includes(p.name)), 'the row does not come and go')
})

test('the row keeps its height whatever is in it', () => {
  const style = parse(read('components/EditorNoticeRow.vue')).descriptor.styles[0].content
  const rule = selector => style.match(new RegExp('(?:^|\\n)' + selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + ' \\{([^}]*)\\}'))[1]
  assert.match(rule('.enr'), /flex: none;[^}]*height: 28px;/)
  assert.match(rule('.enr .enr-body.is-line'), /height: 27px; overflow: clip;/)
  assert.match(rule('.enr .enr-body.is-panel'), /position: absolute;/)
})

test('what was not saved, and what changed next to a linked passage, is in that row and not laid over the document', () => {
  const root = nodes(template('components/LibreOfficeEditor.vue'))
  const all = list => list.filter(n => n.type === 1 && (classes(n).split(' ').includes('libre-not-applied') || n.tag === 'EvidenceStaleBar')).length
  assert.equal(all(nodes(root.find(n => n.tag === 'EditorNoticeRow'))), 5)
  assert.equal(all(root), 5)
  for (const n of root.filter(n => n.type === 1 && classes(n).split(' ').includes('libre-not-applied'))) assert.ok(n.props.some(p => p.name === 'if'), 'each on its own: one never hides another')
  const css = (file, selector) => read(file).match(new RegExp('\\n\\' + selector + ' \\{([^}]*)\\}'))[1]
  assert.doesNotMatch(css('components/LibreOfficeEditor.vue', '.libre-not-applied'), /position:/)
  assert.doesNotMatch(css('components/EvidenceStaleBar.vue', '.esb'), /position:/)
})

test('above the workbench body only what is there from the start of a page', () => {
  const page = elements(template('pages/project-overview/project-overview.vue'))[0]
  assert.deepEqual(before(elements(page), 'main-layout').map(name), [
    'project-header',
    'restart-recovery shell-slow-start', // the application itself is still starting: no document is open yet
    'restart-recovery quickstart-editor-degraded', 'restart-recovery quickstart-sample-notice', // decided when the project opens
  ])
})

test('the strip above a file an assistant wrote has its height kept while it is away', () => {
  const page = template('pages/project-overview/project-overview.vue')
  for (const side of ['Left', 'Right']) {
    const pane = nodes(page).find(n => n.type === 1 && classes(n).split(' ').includes('pane-' + side.toLowerCase()) && n.tag === 'view')
    const [bar, space] = elements(pane)
    assert.equal(bar.tag, 'AssistantFileBar')
    assert.equal(condition(space, 'else-if'), `assistantBarSpace(activeFile${side})`)
  }
  const height = (file, selector) => read(file).match(new RegExp('\\' + selector + ' \\{[^}]*?[^-]height: (\\d+px)'))[1]
  assert.equal(height('pages/project-overview/project-overview.scss', '.assistant-bar-space'), height('components/assistants/AssistantFileBar.vue', '.afb'))
})
