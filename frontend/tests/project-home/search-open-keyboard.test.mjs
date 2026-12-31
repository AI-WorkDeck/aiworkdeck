// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A click on a search result opens the document; what is typed next belongs to the document (dev-board#3089).
// The search panel is a plugin page of its own: while it has the keyboard the editor does not take it.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = (p) => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')

function openFromSearch({ focused }) {
  const src = read('components/PluginPane.vue')
  const body = src.slice(src.indexOf('<script>') + 8, src.indexOf('</script>'))
    .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export\s+default/, 'return')
  let given
  const log = []
  const frame = { blur: () => log.push('frame lets go') }
  const names = ['createPluginVoiceServices', 'createPluginCollectionServices', 'createPluginInsightServices', 'createPluginBusinessServices', 'uni', 'document',
    'searchProjectContent', 'getProjectTags', 'getSensitiveOptions', 'previewSensitiveFile', 'desensitizeFile', 'restoreSensitiveFile', 'getSensitiveRecovery', 'getSensitiveMapping',
    'saveSensitiveMapping', 'getLitigationVisualStatus', 'getLitigationDiagrams', 'getLitigationKickoffPrompt', 'restyleLitigationDiagram', 'packStatus', 'packInstall']
  const values = [() => ({}), () => ({}), () => ({}), (options) => { given = options; return {} },
    { $emit: (name, data) => log.push([name, data]) }, { activeElement: focused ? frame : { tagName: 'TEXTAREA' } }]
  const options = new Function(...names, body)(...values)
  options.methods.businessServices.call({ businessActions: {}, sessionGeneration: 1, $refs: { pluginFrame: frame } })
  given.openFile({ id: 12 })
  return log
}
const opened = ['awd:open-evidence-target', { fileId: 12, locator: null, linkKey: null, takeKeyboard: true }]

test('search result: the panel lets go of the keyboard before the document opens', () => {
  assert.deepEqual(openFromSearch({ focused: true }), ['frame lets go', opened])
})

test('search result: a keyboard that is somewhere else is left there', () => {
  assert.deepEqual(openFromSearch({ focused: false }), [opened])
})

test('open-evidence-target: only takeKeyboard hands the keyboard to the document', async () => {
  const src = read('pages/project-overview/evidenceLinkActions.js')
  const at = src.indexOf('  async openFileLinkTarget(')
  const method = src.slice(at, src.indexOf('\n  },', at) + 4)
  const { openFileLinkTarget } = new Function('getFileDetail', 'uni', 'errorText', `return {${method}}`)(async () => ({ id: 12 }), { showToast: (t) => assert.fail(t.title) }, (e) => e.message)
  for (const takeKeyboard of [true, undefined]) {
    const log = []
    await openFileLinkTarget.call({ projectId: 42, fileLinkPicker: {}, closeFileLinkPicker() {}, $t: (k) => k, focusedPane: 'left',
      openFile: () => log.push('open'), giveKeyboardToShownEditor: (f) => log.push('keyboard ' + f.id) }, { fileId: 12, takeKeyboard })
    assert.deepEqual(log, takeKeyboard ? ['open', 'keyboard 12'] : ['open'])
  }
})
