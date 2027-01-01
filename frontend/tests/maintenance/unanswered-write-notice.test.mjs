// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A write whose answer was lost (502) may have been done: the notice must say so, not "failed",
// and nothing may do it a second time (dev-board#3198).
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { errorTextFor } from '../../src/utils/userMessage.js'

const src = (path) => readFileSync(new URL(`../../src/${path}`, import.meta.url), 'utf8')
const lost = () => Object.assign(new Error('MAYBE'), { name: 'MaybeProcessedError', status: 502, maybeProcessed: true })
const errorText = (e, fallback) => errorTextFor(e, fallback, (key) => key)

function removeFromStaging(fail) {
  const s = src('pages/project-overview/stagingArea.js')
  const body = s.slice(s.indexOf('async handleStagingRemove(id) {'), s.indexOf('handleStagingCompare(files)')).trim().replace(/,$/, '')
  const moves = [], toasts = []
  const { handleStagingRemove } = new Function('batchMoveFiles', 'uni', 'errorText', 'console', `return { ${body} }`)(
    async (project, ids, target) => { moves.push(target); if (moves.length === 1) throw fail },
    { showToast: ({ title }) => toasts.push(title) }, errorText, { error() {} })
  const page = {
    projectId: 1, stagingFolderId: 9, stagingOriginalParents: { 5: 7 }, $t: (key) => key,
    loadStagingFiles: async () => {}, $refs: { fileTree: { loadFiles() {} } },
  }
  return handleStagingRemove.call(page, 5).then(() => ({ moves, toasts }))
}

test('taking a file out of staging: a lost answer is not followed by a second move', async () => {
  assert.deepEqual(await removeFromStaging(lost()), { moves: [7], toasts: ['MAYBE'] })
})

test('taking a file out of staging: a refusal still falls back to the root folder', async () => {
  const { moves, toasts } = await removeFromStaging(new Error('gone'))
  assert.deepEqual(moves, [7, null])
  assert.deepEqual(toasts, ['workbenchOps.movedToRootFallback'])
})

// file: the fixed sentences its writes used to show whatever had happened
const WRITES = {
  'utils/visibleLabel.js': ['account.visibleLabelSaveFailed'],
  'components/PlainTextEditor.vue': ['editor.planReview.openFailed', 'editor.planReview.commentFailed', 'editor.planReview.submitFailed', 'editor.planReview.discardFailed'],
  'components/ChatInterface.vue': ['chat.reviewStartFailed', 'chat.reviewExportFailed'],
  'components/DrawioEditor.vue': ['editor.drawio.unmountSaveFailed'],
  'components/FileTree.vue': ['fileTree.restoreFailed', 'fileTree.newFolderFailed'],
  'components/MobileBackupConsent.vue': ['workbench.mobileBackup.error'],
  'components/BuiltinWorkflowEditor.vue': ['chat.builtinWorkflowSaveFailed'],
  'components/ProjectFavoritesPanel.vue': ['panels.pfDeleteFailed'],
  'components/TagManager.vue': ['files.deleteFailed'],
  'components/settings/DocGeneratorSetting.vue': ['account.visibleLabelSaveFailed', 'account.docGeneratorSaveFailed'],
  'components/project-list/ProjectListPane.vue': ['projects.renameFailed'],
  'components/calendar/TaskDialog.vue': ['calendar.deleteFailed'],
  'components/calendar/CalendarPane.vue': ['calendar.saveFailed', 'calendar.deleteFailed'],
  'components/admin/AdminPane.vue': ['onboarding.unlock.consentFailed'],
  'components/welcome/FolderCatalog.vue': ['projects.renameFailed'],
  'components/userprofile/PersonalFavoritesPanel.vue': ['account.deleteFailedToast'],
  'components/userprofile/PersonalTodosPanel.vue': ['account.todoUpdateFailed', 'account.deleteFailedToast'],
  'components/tmeet/TencentMeetingPanel.vue': ['tmeet.connectFailed', 'tmeet.disconnectFailed', 'tmeet.syncFailed', 'tmeet.exportDocFailed'],
  'components/tmeet/TencentMeetingTranscriptPane.vue': ['tmeet.exportDocFailed'],
  'pages/project-overview/stagingArea.js': ['workbenchOps.removeFromStagingFailed'],
  'pages/project-overview/clipboardBridge.js': ['workbenchOps.imageCaptureFailed', 'workbenchOps.fileCaptureFailed', 'workbenchOps.clipboardRecordFailed'],
  'pages/project-overview/project-overview.vue': ['fileTree.aiAccessFailed', 'workbench.renameFailed', 'workbench.renameSyncFailed'],
  'pages/variable-library/variable-library.vue': ['panels.vlDeleteFailed'],
}

test('writes hand their error to errorText, the fixed sentence is only the fallback', () => {
  for (const [file, keys] of Object.entries(WRITES)) {
    const s = src(file)
    assert.match(s, /import \{[^}]*\berrorText\b[^}]*\} from/, file)
    for (const key of keys) {
      assert.ok(new RegExp(`errorText\\(\\w+, (this\\.\\$)?t\\('${key.replaceAll('.', '\\.')}'`).test(s), `${file} ${key}`)
      if (key === 'tmeet.connectFailed') continue // also shown when the service answers without a sign-in link
      assert.ok(!new RegExp(`(title: |[eE]rror = )(this\\.\\$)?t\\('${key.replaceAll('.', '\\.')}'`).test(s), `${file} still shows only ${key}`)
    }
  }
})

test('a place with its own failure sentence keeps it, except for maintenance and a lost answer', async () => {
  const { errorTextFor } = await import('../../src/utils/userMessage.js')
  const say = (err) => errorTextFor(err, 'Rename failed', (k) => k, { fixed: true })
  for (const err of [new Error('文件夹已存在'), new TypeError('Failed to fetch'), Object.assign(new Error('x'), { status: 500 }), null]) assert.equal(say(err), 'Rename failed')
  assert.equal(say(Object.assign(new Error('Under maintenance'), { name: 'MaintenanceError' })), 'Under maintenance')
  assert.equal(say(Object.assign(new Error('May have been processed'), { name: 'MaybeProcessedError' })), 'May have been processed')
})

test('a lost answer keeps a readable sentence of the server, never technical text', () => {
  const say = (message) => errorTextFor(Object.assign(new Error(message), { name: 'MaybeProcessedError', status: 502, maybeProcessed: true }), 'Save failed', (k) => k)
  assert.equal(say('The case library can not be reached'), 'The case library can not be reached')
  for (const raw of ['java.net.ConnectException: Connection reset', '{"error":"x"}', '<html>502</html>']) assert.equal(say(raw), 'errors.maybeProcessed', raw)
})
