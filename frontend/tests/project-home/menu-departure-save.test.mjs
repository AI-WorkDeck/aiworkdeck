// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { flushDirtyEditors } from '../../src/pages/project-overview/flushDirtyEditors.js'
import { FILE_COMMANDS } from '../../src/config/commands/file.js'
import { createLocalOpenCoordinator } from '../../src/utils/localOpenCoordinator.js'
const read = name => readFileSync(new URL('../../src/' + name, import.meta.url), 'utf8')
const bridge = read('utils/appMenuBridge.js').replace(/^import .*$/gm, '').replace(/export /g, '')
const menu = read('pages/project-overview/menuCommands.js').replace(/^import .*$/gm, '').replace('export const menuCommandsMethods =', 'return')
const page = read('pages/project-overview/project-overview.vue')
const method = (name, end) => page.slice(page.indexOf('    async ' + name + '('), page.indexOf(end, page.indexOf('    async ' + name + '(')))

function setup({ failed, workbench = true }) {
  const effects = { navigations: [], dialogs: [], saved: 0, reloads: 0, replies: [] }, pending = []
  const editor = { ready: true, dirty: true, file: { id: 1 }, text: 'Unsaved contract text', localSaveReason: failed ? 'DOCX_INVALID_XML' : null,
    async flushSave() { effects.saved++; if (failed) return false; this.dirty = false; return true } }
  const uni = {
    showModal: options => effects.dialogs.push(options), showToast: () => {},
    reLaunch: options => { effects.navigations.push(options.url); options.success?.() },
    $emit: (_event, payload) => { pending.push(vm.runMenuCommand(payload)) },
  }
  const host = { menu: { replyReload: (id, status) => { effects.replies.push([id, status]); if (status === 'saved') effects.reloads++ } } }
  const vm = { _libreRefs: { editor }, $t: k => k, $nextTick() {} }
  const methods = new Function('flushDirtyEditors', 'uni', 'return {' + method('leaveWorkbench', '    goAllProjects()') + method('flushBeforeLeaving', '    async deleteWorkspaceProject(') + '}')(flushDirtyEditors, uni)
  for (const [name, fn] of Object.entries({ ...methods, ...new Function(menu)() })) vm[name] = fn.bind(vm)
  const runtime = new Function('uni', 'host', 'COMMAND_BY_ID', 'isEnabled', bridge + ';state.page = ' + JSON.stringify(workbench ? 'workbench' : 'project-list') + ';return { handleAction };')(uni, host, new Map(FILE_COMMANDS.map(c => [c.id, c])), () => true)
  return { effects, editor, vm, uni, async run(action) { await runtime.handleAction(action); await Promise.all(pending) } }
}

const commands = ['file.newProject', 'file.openRecent:27', 'go.switchProject:27', 'file.closeProject', 'view.reload:7']
for (const action of commands) for (const failed of [true, false]) {
  test(action + (failed ? ' refused save keeps text and shows a message' : ' saves once before leaving once'), async () => {
    const h = setup({ failed })
    await h.run(action)
    assert.equal(h.effects.saved, 1)
    assert.equal(h.effects.navigations.length + h.effects.reloads, failed ? 0 : 1)
    assert.equal(h.editor.text, 'Unsaved contract text')
    assert.equal(h.editor.dirty, failed)
    assert.equal(h.effects.dialogs.length, failed ? 1 : 0)
  })
}
for (const action of commands.filter(x => !x.startsWith('view.reload'))) {
  test(action + ' outside workbench retains its navigation', async () => {
    const h = setup({ failed: true, workbench: false })
    await h.run(action)
    assert.equal(h.effects.saved, 0); assert.equal(h.effects.navigations.length, 1)
  })
}
test('New Project shortcut resolves to the same protected command', () => {
  const command = FILE_COMMANDS.find(c => c.id === 'file.newProject')
  assert.equal(command.accel, 'Shift+CmdOrCtrl+N'); assert.equal(command.run, 'app:newProject')
})
// Open Folder / Open File already use this coordinator before navigation.
for (const kind of ['folder', 'file']) for (const failed of [true, false]) {
  test(kind + ' opening uses the same workbench barrier: ' + failed, async () => {
    const h = setup({ failed })
    const coordinator = createLocalOpenCoordinator({ openFile: async () => ({ data: { projectId: 27, file: { id: 2 } } }),
      navigate: () => { throw Error('must use active workbench') }, ready() {}, failedMessage: () => 'failed' })
    const target = { projectId: 27, openFile() {} }
    const launch = h.uni.reLaunch
    h.uni.reLaunch = options => { launch(options); queueMicrotask(() => coordinator.register(target)) }
    coordinator.register({ projectId: 1, leaveWorkbench: h.vm.leaveWorkbench })
    await (kind === 'folder' ? coordinator.enter(27, false) : coordinator.open('/synthetic.docx'))
    assert.equal(h.effects.saved, 1); assert.equal(h.effects.navigations.length, failed ? 0 : 1)
    assert.equal(h.editor.dirty, failed); assert.equal(h.effects.dialogs.length, failed ? 1 : 0)
  })
}
