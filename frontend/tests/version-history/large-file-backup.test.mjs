// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// C12 (lane C S2): large/AV files need file cloud backup before 交稿. The refusal must be a dialog that
// stays (with the switch), and the workbench warns before submit, not a vanishing toast.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { showLargeFileBackupBlock, OPEN_BACKUP_CONSENT_EVENT } from '../../src/utils/largeFileBackup.js'

test('C12: the large-file refusal opens a persistent dialog whose button opens backup consent', () => {
  let modal = null, emitted = null
  const ui = { showModal: (o) => { modal = o }, $emit: (e) => { emitted = e } }
  const t = (k) => k
  assert.equal(showLargeFileBackupBlock({ kind: 'LARGE_FILES_NEED_BACKUP', message: '这份案卷里有大文件或音视频（庭审录像.mp4）…' }, t, ui), true)
  assert.match(modal.content, /庭审录像\.mp4/)
  assert.equal(modal.confirmText, 'version.largeFilesEnableBackup')
  modal.success({ confirm: true })
  assert.equal(emitted, OPEN_BACKUP_CONSENT_EVENT)
  assert.equal(showLargeFileBackupBlock({ kind: 'VERSION_BUSY' }, t, ui), false, 'other errors keep their toast')
  assert.equal(showLargeFileBackupBlock(null, t, ui), false)
})

test('C12: every 交稿 path uses it, and backup consent opens on the event', () => {
  const read = (p) => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
  for (const p of ['components/collab/CollabDialog.vue', 'components/collab/SubmitDraftGuide.vue', 'components/version/CommitHistoryTab.vue', 'pages/project-overview/project-overview.vue']) {
    assert.match(read(p), /showLargeFileBackupBlock\(e, \(k\) => this\.\$t\(k\)\)/, p)
  }
  assert.match(read('components/MobileBackupConsent.vue'), /uni\.\$on\(OPEN_BACKUP_CONSENT_EVENT, this\._openFromElsewhere\)/)
  const page = read('pages/project-overview/project-overview.vue')
  assert.match(page, /v-if="collabLargeFilesBlocked && !collabMemberBlocked && !largeFilesBarDismissed"/)
  assert.match(page, /@tap="openBackupConsent"/)
})

// 0.91.3 (found in C41, D2 11-29): inside 协作 the refusal's 「开启文件云端备份」 button seemed to do nothing. The
// backup consent overlay (z-index 2200) opened behind the still-open collab dialog (9999). The collab dialog
// closes when the lasting dialog takes over, as SubmitDraftGuide already does.
test('0.91.3: 交稿 from 协作 refused for large files closes the collab dialog so backup consent shows on top', async () => {
  const dialog = readFileSync(new URL('../../src/components/collab/CollabDialog.vue', import.meta.url), 'utf8')
  const start = dialog.indexOf('    async onUpload() {')
  const method = dialog.slice(start, dialog.indexOf('    async onUpdate()', start)).trim().replace(/,$/, '')
  const modals = []
  const uni = { showModal: (o) => modals.push(o), showToast: () => {}, $emit: () => {} }
  const refusal = Object.assign(new Error('这份案卷里有大文件或音视频（庭审录像.mp4）…'), { kind: 'LARGE_FILES_NEED_BACKUP' })
  const onUpload = new Function('uni', 'submitNeedsGuide', 'uploadToCloud', 'needsCloudReconnect', 'showLargeFileBackupBlock',
    'submitFailedOffline', 'getVersionStatus', 'checkCloud', 'errorText', 'reconnectRequiredMessage', `return ({${method}}).onUpload`)(
    uni, async () => false, async () => { throw refusal }, () => false,
    (e, t) => showLargeFileBackupBlock(e, t, { showModal: uni.showModal, $emit: uni.$emit }),
    async () => false, null, null, String, String)
  let closed = 0
  await onUpload.call({ busy: false, projectId: 7, $t: (k) => k, $emit: () => {}, close() { closed++ } })
  assert.equal(modals.length, 1, 'the lasting dialog is shown')
  assert.equal(closed, 1, 'the collab dialog is closed, so the consent overlay is not hidden behind it')
})
