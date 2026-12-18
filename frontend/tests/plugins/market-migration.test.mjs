// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { isAiWorkflowSkill } from '../../src/utils/chatSelectableSkills.mjs'
import { isPluginUpdateAvailable } from '../../src/utils/marketUpdates.js'
import { isNewlyAuthored } from '../../src/utils/authoredSkills.mjs'
const source = readFileSync(new URL('../../src/components/MarketSidebarPanel.vue', import.meta.url), 'utf8')
const start = source.indexOf('    installedRows() {') + '    installedRows() {'.length
const end = source.indexOf('\n    },', start)
const computeRows = new Function('isAiWorkflowSkill', 'isPluginUpdateAvailable', 'isNewlyAuthored', `return function(isPanelSkill, isVoiceGroupMember, ICONS, CATEGORY_GLYPHS, ACTIVATION_STATE) {${source.slice(start, end)}}`)(isAiWorkflowSkill, isPluginUpdateAvailable, isNewlyAuthored)
// dev-board#2034: installedRows reads the update plan (empty here: no registry entries)
const compute = { call: (ctx, ...args) => computeRows.call({ updatePlanById: {}, ...ctx }, ...args) }
test('voice has one plugin switch; only its real meeting workflow appears as a Skill', () => {
  for (const plugins of [[{ id: 'voice', name: 'Voice', enabled: false }], []]) {
    const rows = compute.call({ plugins, skills: [{ id: 'text-to-speech', enabled: true }, { id: 'meeting-recorder', enabled: true }], searchText: '', $t: value => value }, () => true, id => ['text-to-speech', 'meeting-recorder'].includes(id), {}, {}, {})
    assert.equal(rows.filter(row => row.kind === 'plugin' || row.panel).length, plugins.length)
    assert.equal(rows.filter(row => row.kind === 'skill' && !row.panel).length, 1)
    assert.equal(rows.some(row => row.id === 'text-to-speech'), false)
    assert.equal(rows.some(row => row.group), false)
  }
})

test('builtinWorkflow skills are hidden from installedRows in lazy mode', () => {
  const rows = compute.call(
    {
      plugins: [],
      skills: [
        { id: 'contract-review', name: '合同审查', enabled: true, builtinWorkflow: true },
        { id: 'evidence-linked-report', name: '证据整理与核查闭环', enabled: true, builtinWorkflow: true },
        { id: 'custom-skill', name: 'Custom Skill', enabled: true, builtinWorkflow: false },
      ],
      searchText: '',
      $t: value => value,
    },
    () => false,
    () => false,
    {},
    {},
    {},
  )
  assert.deepEqual(rows.map(r => r.id), ['custom-skill'])
})

test('ChatInterface builtin workflows fold like Jev with Advanced settings, more button, right-click menu, and workspace version manager', () => {
  const chatSource = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  // 第一屏的「审合同并修订」就是合同审查工作流，右键照样切版本；其余版本入口在技能下拉的工作流药丸（dev-board#2460）
  assert.ok(chatSource.includes('@contextmenu.prevent.stop="task.workflow && openBuiltinWorkflowContextMenu($event, task.workflow)"'))
  assert.ok(chatSource.includes("builtinQuickWorkflows.value.find(w => w.id === 'contract-review')"))
  assert.ok(chatSource.includes('skill-builtin-pill-more'))
  // 「编辑规则」收进右上角「⋯」
  assert.ok(chatSource.includes('@edit-rules="showMoreMenu = false; openBuiltinWorkflowEditor('))
  assert.ok(chatSource.includes('@contextmenu.prevent.stop="openBuiltinWorkflowContextMenu($event, bw)"'))
  assert.ok(chatSource.includes('bw-context-menu'))
  const editorSource = readFileSync(new URL('../../src/components/BuiltinWorkflowEditor.vue', import.meta.url), 'utf8')
  assert.ok(chatSource.includes('openWorkflowEditorTab'))
  assert.ok(chatSource.includes('data-bw-actions'))
  assert.ok(editorSource.includes('bw-editor-dialog'))
  assert.ok(editorSource.includes('bw-workflow-tabs'))
  assert.ok(editorSource.includes('is-new-draft'))
  assert.ok(editorSource.includes('.awd-btn-primary'))
  assert.ok(editorSource.includes('.awd-btn-secondary'))
  assert.ok(editorSource.includes('submitBuiltinWorkflowVersion'))
  const adminSource = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  assert.ok(adminSource.includes("key: 'workflows'"))
  assert.ok(adminSource.includes('<BuiltinWorkflowEditor'))
})

test('a skill authored on this computer in the last 24h is labelled new; installed ones are not', () => {
  const rows = compute.call(
    {
      plugins: [],
      skills: [
        { id: 'contract-red', name: 'Red', enabled: true },
        { id: 'signature-pages', name: '股东会签字页', enabled: true, authoredLocally: true, createdAt: new Date().toISOString() },
        { id: 'old-own', name: 'Old', enabled: true, authoredLocally: true, createdAt: '2020-01-01T00:00:00Z' },
      ],
      searchText: '',
      $t: value => value,
    },
    () => false, () => false, {}, {}, { auto: 'market.activationStateAuto' })
  const byId = Object.fromEntries(rows.map(r => [r.id, r]))
  assert.equal(byId['signature-pages'].isNew, true)
  assert.equal(byId['signature-pages'].stateLabel, 'market.newlyCreatedTag')
  assert.equal(byId['signature-pages'].stateClass, 'new')
  assert.equal(byId['old-own'].isNew, false)
  assert.equal(byId['contract-red'].isNew, false)
})
