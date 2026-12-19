// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 表格审阅 film round 2 #11：从引文「在原文中打开」一份数据室原件，什么都没改，保存栏却写「已保存」，
// 律师以为原件被动过。打开定位只看不写（consumeLocator 只发 find_navigate，见 consume-locator-readonly /
// lowa-e2e locator-no-write）；保存栏原来按「文件非空」就说已保存。现在只有本次打开后真存过才说「已保存」，
// 否则说「无待保存更改」。Word / Excel / PPT 共用 LibreOfficeEditor 的同一个 saveStateText。
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl',
  'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', body)(...Object.values(barriers),
  null, null, null, id => '/upload/' + id, async (bytes) => bytes, async () => null, observeLocalContentBackend, { $emit() {} })

function vmFor(name) {
  const vm = {
    ready: true, file: { id: 7, name, fileSize: 48213 }, statusKey: 'ready', dirty: false, saving: false,
    appendLog() {}, scheduleAnchorCheck() {}, noteViewPosition() {}, $t: k => k,
    executor: { executeCommand: async () => ({ success: true, bytes: [1, 2, 3] }) },
    uploadBytes: async () => {},
  }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, noteViewPosition() {}, uploadBytes: async () => {} })
  vm.state = () => options.computed.saveStateText.call(vm)
  return vm
}

for (const name of ['数据室原件.docx', '财务数据.xlsx', '路演材料.pptx']) {
  test(`${name}：打开后什么都没改，保存栏不说「已保存」；本次真存过之后才说`, async () => {
    const vm = vmFor(name)
    assert.equal(vm.state(), 'editor.status.noPendingChanges', 'opened, untouched: no save claimed')
    vm.dirty = true
    assert.equal(vm.state(), 'editor.status.pendingSave')
    // 走真实保存路径（导出 → 上传 → 落盘确认）
    const ok = await vm.saveDocument({ trackSnapshot: true })
    vm.dirty = false
    assert.equal(ok, true)
    assert.equal(vm.state(), 'editor.status.saved', 'after a real save in this session')
  })
}
