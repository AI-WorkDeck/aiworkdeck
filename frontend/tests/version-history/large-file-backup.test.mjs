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
    assert.match(read(p), /showLargeFileBackupBlock\(e, \(k\) => this\.\$t\(k\)[,)]/, p)
  }
  assert.match(read('components/MobileBackupConsent.vue'), /uni\.\$on\(OPEN_BACKUP_CONSENT_EVENT, this\._openFromElsewhere\)/)
  const page = read('pages/project-overview/project-overview.vue')
  assert.match(page, /v-if="collabLargeFilesBlocked && !collabMemberBlocked && !largeFilesBarDismissed"/)
  assert.match(page, /@tap="openBackupConsent"/)
})

// C41 (D2 audit 11-29): 放进团队案件库 with a large/AV file and backup off put the backend refusal in red text
// (「…开启后再点交稿即可…」) with no button, above a generic 「案件库服务暂时没能完成…请稍后再试」 hint that
// contradicted it. Sharing now gets the same lasting dialog as 交稿, titled for the share, and the dialog that
// opened it closes first: the backup consent overlay (z-index 2200) would otherwise open behind it (9999).
test('C41: the share variant has its own title, and closes the opener before opening backup consent', () => {
  const calls = []
  const ui = { showModal: (o) => calls.push(['modal', o]), $emit: (e) => calls.push(['emit', e]) }
  const t = (k) => k
  assert.equal(showLargeFileBackupBlock({ kind: 'LARGE_FILES_NEED_BACKUP', message: 'm' }, t, ui,
    { share: true, beforeOpen: () => calls.push(['close']) }), true)
  assert.equal(calls[0][1].title, 'version.largeFilesNeedBackupShareTitle')
  calls[0][1].success({ confirm: true })
  assert.deepEqual(calls.slice(1).map(c => c[0] + (c[1] && typeof c[1] === 'string' ? ':' + c[1] : '')), ['close', 'emit:' + OPEN_BACKUP_CONSENT_EVENT])
  calls.length = 0
  showLargeFileBackupBlock({ kind: 'LARGE_FILES_NEED_BACKUP' }, t, ui, { beforeOpen: () => calls.push(['close']) })
  assert.equal(calls[0][1].title, 'version.largeFilesNeedBackupTitle', '交稿 keeps its title')
  calls[0][1].success({ confirm: false })
  assert.equal(calls.length, 1, 'cancel: nothing closes, nothing opens')
})

function methodOf(src, name) {
  const start = src.search(new RegExp('^    async ' + name + '\\(', 'm'))
  assert.ok(start >= 0, name)
  const end = src.indexOf('\n    },', start)
  return src.slice(start, end + 7).trim().replace(/,$/, '')
}

test('C41: 放进团队案件库 (collab dialog, rebind, invite dialog) shows the backup dialog instead of red text', async () => {
  const read = (p) => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
  const refusal = Object.assign(new Error('这份案卷里有大文件或音视频（庭审录像.mp4）…'), { kind: 'LARGE_FILES_NEED_BACKUP' })
  const cases = [
    ['components/collab/CollabDialog.vue', 'onShare', 'shareError', { connections: [{ id: 1 }], official: { available: true } }],
    ['components/collab/CollabDialog.vue', 'onRebindCaseFile', 'shareError', { connections: [{ id: 1 }] }],
    ['components/InviteMemberDialog.vue', 'onShareToLibrary', 'errorMessage', { connections: [{ id: 1 }], officialAvailable: true }],
  ]
  for (const [file, name, errorField, state] of cases) {
    const blocks = []
    const deps = {
      requireAccount: async () => true,
      shareProjectToLibrary: async () => { throw refusal },
      rebindProjectToLibrary: async () => { throw refusal },
      shareProjectToCloud: async () => {}, unbindCloudProject: async () => {}, checkCloud: async () => ({}),
      needsCloudReconnect: () => false, reconnectRequiredMessage: () => 'reconnect',
      showLargeFileBackupBlock: (e, t, ui, opts) => { blocks.push(opts); return e && e.kind === 'LARGE_FILES_NEED_BACKUP' },
      uni: { showToast() {}, showModal() {} },
    }
    const fn = new Function(...Object.keys(deps), `return ({${methodOf(read(file), name)}}).${name}`)(...Object.values(deps))
    const v = { busy: false, sharing: false, projectId: 5, reconnectAttempted: false, [errorField]: '', $t: (k) => k,
      $emit() {}, closed: 0, close() { this.closed++ }, resolveTrackState: async () => {}, ...state }
    await fn.call(v)
    assert.equal(blocks.length, 1, file + ' ' + name + ' asks for the dialog')
    assert.equal(blocks[0].share, true, file + ' ' + name + ' uses the share title')
    blocks[0].beforeOpen()
    assert.equal(v.closed, 1, file + ' ' + name + ' closes itself before backup consent opens')
    assert.equal(v[errorField], '', file + ' ' + name + ': no red text under the dialog')
  }
})

test('C41: the 交稿 button in the collab dialog also closes it before backup consent opens', () => {
  const src = readFileSync(new URL('../../src/components/collab/CollabDialog.vue', import.meta.url), 'utf8')
  // #1849 (0.91.3) landed first with the same effect: onUpload closes 协作 as soon as the lasting dialog shows
  assert.match(src, /else if \(showLargeFileBackupBlock\(e, \(k\) => this\.\$t\(k\)\)\) this\.close\(\)/)
})

test('C41: the share title exists in every locale', async () => {
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.ok(locales.length >= 20)
  for (const l of locales) {
    const src = readFileSync(new URL(l + '/version.js', dir), 'utf8')
    assert.match(src, /largeFilesNeedBackupShareTitle/, l)
  }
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
