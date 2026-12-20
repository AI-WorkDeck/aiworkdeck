// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { flushDirtyEditors } from '../../src/pages/project-overview/flushDirtyEditors.js'

const dialogSrc = readFileSync(new URL('../../src/components/version/MatterArchiveDialog.vue', import.meta.url), 'utf8')
const panelSrc = readFileSync(new URL('../../src/components/version/VersionPanel.vue', import.meta.url), 'utf8')
const overviewSrc = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')

const script = dialogSrc.slice(dialogSrc.indexOf('<script>') + 8, dialogSrc.indexOf('</script>'))
const body = script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return')

function mountDialog(overrides = {}) {
  const overlayEvents = []
  const mocks = {
    getMatterArchiveSigningStatus: overrides.getSigningStatus || (async () => ({ data: { configured: false } })),
    generateMatterArchiveSigningKey: overrides.generateKey || (async () => ({
      data: { configured: true, keyId: '1122334455667788', publicKeyPem: '-----BEGIN PUBLIC KEY-----\nTEST\n-----END PUBLIC KEY-----' },
    })),
    exportMatterArchive: overrides.exportArchive || (async () => ({
      blob: { size: 128 },
      fileName: 'matter-archive.zip',
      manifestDigest: 'a'.repeat(64),
      signed: true,
      keyId: '1122334455667788',
      fileCount: 3,
    })),
    verifyMatterArchive: overrides.verifyArchive || (async () => ({
      status: 'verified',
      valid: true,
      signed: true,
      signatureValid: true,
      keyId: '1122334455667788',
      manifestDigest: 'a'.repeat(64),
      matterName: 'Acme Dispute',
      checkedFileCount: 3,
      softDeletedFileCount: 1,
      historyDeletedFileCount: 0,
      versionCommitCount: 4,
      activityEventCount: 5,
      issues: [],
    })),
    setGlobalOverlay: (active, holder) => overlayEvents.push({ active, holder }),
  }
  const options = new Function(
    'getMatterArchiveSigningStatus', 'generateMatterArchiveSigningKey', 'exportMatterArchive', 'verifyMatterArchive', 'setGlobalOverlay',
    body,
  )(mocks.getMatterArchiveSigningStatus, mocks.generateMatterArchiveSigningKey, mocks.exportMatterArchive, mocks.verifyMatterArchive, mocks.setGlobalOverlay)

  const props = {
    projectId: overrides.projectId !== undefined ? overrides.projectId : 42,
    matterName: overrides.matterName || 'Acme Dispute',
    initialMode: overrides.initialMode || 'export',
    beforeExport: overrides.beforeExport || null,
  }
  const vm = {
    ...props,
    ...options.data.call(props),
    $t: (k, params) => (params && params.path ? `${k}:${params.path}` : k),
    $emit() {},
    $nextTick(fn) { if (fn) fn() },
    $refs: {},
  }
  for (const [k, fn] of Object.entries(options.computed || {})) {
    Object.defineProperty(vm, k, { get: () => fn.call(vm) })
  }
  for (const [k, fn] of Object.entries(options.methods || {})) {
    vm[k] = fn.bind(vm)
  }
  options.mounted.call(vm)
  return { vm, options, overlayEvents }
}

test('MatterArchiveDialog exports after flushing editors, supports local key generation, and manages overlay holder', async () => {
  let flushed = false
  let exportSignArg = null
  const { vm, options, overlayEvents } = mountDialog({
    beforeExport: async () => { flushed = true },
    exportArchive: async (_pid, opts) => {
      exportSignArg = opts.sign
      return {
        blob: { size: 512 },
        fileName: 'Acme-archive.zip',
        manifestDigest: 'b'.repeat(64),
        signed: opts.sign,
        keyId: opts.sign ? '1122334455667788' : '',
        fileCount: 2,
      }
    },
  })

  assert.equal(overlayEvents.length, 1)
  assert.equal(overlayEvents[0].active, true)

  await vm.onGenerateKey()
  assert.equal(vm.signingStatus.configured, true)
  assert.equal(vm.signArchive, true)

  await vm.onExport()
  assert.equal(flushed, true)
  assert.equal(exportSignArg, true)
  assert.equal(vm.exportDone.fileName, 'Acme-archive.zip')
  assert.equal(vm.exportDone.signed, true)
  assert.equal(vm.exportDone.manifestDigest, 'b'.repeat(64))

  options.beforeUnmount.call(vm)
  assert.equal(overlayEvents.length, 2)
  assert.equal(overlayEvents[1].active, false)
})

test('MatterArchiveDialog aborts export when flushDirtyEditors fails (both false-returning and throwing flushSave)', async () => {
  // 1. Real flushDirtyEditors with false-returning flushSave()
  let exportCalls = 0
  const { vm: vmFalse } = mountDialog({
    beforeExport: async () => {
      const res = await flushDirtyEditors({
        doc1: { ready: true, docLoadFailed: false, file: { id: 1 }, dirty: true, flushSave: async () => false },
      })
      if (res && res.failed > 0) throw new Error('version.archiveSaveBeforeExportFailed')
      return res
    },
    exportArchive: async () => {
      exportCalls++
      return { blob: { size: 1 }, fileName: 'x.zip' }
    },
  })
  await vmFalse.onExport()
  assert.equal(exportCalls, 0, 'Export must NOT proceed when flushSave returns false')
  assert.equal(vmFalse.exportError, 'version.archiveSaveBeforeExportFailed')
  assert.equal(vmFalse.exportDone, null)

  // 2. Real flushDirtyEditors with throwing flushSave()
  const { vm: vmThrow } = mountDialog({
    beforeExport: async () => {
      return flushDirtyEditors(
        {},
        [{ left: { file: { id: 2 }, dirty: true, flushSave: async () => { throw new Error('disk full') } } }],
      )
    },
    exportArchive: async () => {
      exportCalls++
      return { blob: { size: 1 }, fileName: 'x.zip' }
    },
  })
  await vmThrow.onExport()
  assert.equal(exportCalls, 0, 'Export must NOT proceed when flushSave throws')
  assert.equal(vmThrow.exportError, 'version.archiveSaveBeforeExportFailed')

  // 3. Direct boolean false return from beforeExport
  const { vm: vmBool } = mountDialog({
    beforeExport: async () => false,
    exportArchive: async () => {
      exportCalls++
      return { blob: { size: 1 }, fileName: 'x.zip' }
    },
  })
  await vmBool.onExport()
  assert.equal(exportCalls, 0)
  assert.equal(vmBool.exportError, 'version.archiveSaveBeforeExportFailed')

  // Verify project-overview.vue actually checks result.failed > 0
  assert.match(overviewSrc, /result\s*&&\s*result\.failed\s*>\s*0/)
})

test('MatterArchiveDialog preserves pinned public key when field is collapsed and distinguishes pinned vs embedded trust', async () => {
  const capturedPubKeys = []
  const pinnedPem = '-----BEGIN PUBLIC KEY-----\nPINNED_TEST\n-----END PUBLIC KEY-----'
  const { vm } = mountDialog({
    initialMode: 'verify',
    verifyArchive: async (_file, opts) => {
      capturedPubKeys.push(opts.publicKeyPem)
      return {
        status: 'verified',
        valid: true,
        signed: true,
        signatureValid: true,
        pinnedKeyChecked: Boolean(opts.publicKeyPem),
        issues: [],
      }
    },
  })

  vm.selectedFile = { name: 'matter.zip' }
  vm.showExpectedPubKey = true
  vm.expectedPublicKeyPem = pinnedPem
  // Collapse the textarea — pinned key MUST remain active!
  vm.showExpectedPubKey = false
  assert.equal(vm.hasExpectedKey, true)

  await vm.onVerify()
  assert.equal(capturedPubKeys[0], pinnedPem)
  assert.equal(vm.reportHeadline, 'version.archiveStatusVerifiedPinned')
  assert.equal(vm.reportDescription, 'version.archiveStatusVerifiedPinnedDesc')

  // Explicit clear removes the pinned key
  vm.clearExpectedKey()
  assert.equal(vm.hasExpectedKey, false)
  await vm.onVerify()
  assert.equal(capturedPubKeys[1], '')
  assert.equal(vm.reportHeadline, 'version.archiveStatusVerifiedEmbedded')
  assert.equal(vm.reportDescription, 'version.archiveStatusVerifiedEmbeddedDesc')
})

test('MatterArchiveDialog maps verification statuses and localizes every issue code without raw English copy', async () => {
  const { vm } = mountDialog({ initialMode: 'verify' })
  assert.equal(vm.activeTab, 'verify')

  const cases = [
    [{ status: 'verified', pinnedKeyChecked: true, issues: [] }, 'archive-result-ok', 'version.archiveStatusVerifiedPinned'],
    [{ status: 'verified', pinnedKeyChecked: false, issues: [] }, 'archive-result-ok', 'version.archiveStatusVerifiedEmbedded'],
    [{ status: 'unsigned-hashes-ok', issues: [] }, 'archive-result-warn', 'version.archiveStatusUnsignedOk'],
    [{ status: 'tampered', issues: [] }, 'archive-result-danger', 'version.archiveStatusTampered'],
    [{ status: 'unverifiable-legacy', issues: [] }, 'archive-result-muted', 'version.archiveStatusUnverifiable'],
  ]
  for (const [report, expectedClass, expectedKey] of cases) {
    vm.verifyReport = report
    assert.equal(vm.reportToneClass, expectedClass)
    assert.equal(vm.reportHeadline, expectedKey)
  }

  assert.equal(
    vm.formatIssue({ code: 'FILE_HASH_MISMATCH', path: 'files/SPA.docx', message: 'File content hash does not match' }),
    'version.archiveIssueFileModified:files/SPA.docx',
  )
  assert.equal(
    vm.formatIssue({ code: 'MANIFEST_DIGEST_MISMATCH', path: 'manifest.json', message: 'Manifest metadata altered' }),
    'version.archiveIssueManifestAltered:manifest.json',
  )
  assert.equal(
    vm.formatIssue({ code: 'SIGNATURE_KEY_MISMATCH', path: 'manifest.json', message: 'Different key' }),
    'version.archiveIssueSignatureKeyMismatch:manifest.json',
  )
  assert.equal(
    vm.formatIssue({ code: 'ZIP_ENTRY_SIZE_MISMATCH', path: 'files/a.txt', message: 'Size mismatch' }),
    'version.archiveIssueArchiveLimit:files/a.txt',
  )
})

test('MatterArchiveDialog is wired into project menu and VersionPanel and translated across all 20 locales', () => {
  assert.match(overviewSrc, /openMatterArchive\('export'\)/)
  assert.match(overviewSrc, /openMatterArchive\('verify'\)/)
  assert.match(overviewSrc, /<MatterArchiveDialog/)
  assert.match(panelSrc, /\$emit\('open-archive', 'export'\)/)

  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => d.name)
  assert.ok(locales.length >= 20)
  for (const l of locales) {
    const text = readFileSync(new URL(`${l}/version.js`, dir), 'utf8')
    for (const key of [
      'archiveMenuExport',
      'archiveMenuVerify',
      'archiveSaveBeforeExportFailed',
      'archiveStatusVerifiedPinned',
      'archiveStatusVerifiedEmbedded',
      'archiveStatusTampered',
      'archiveIssueFileModified',
      'archiveIssueManifestAltered',
      'archiveIssueSignatureKeyMismatch',
      'archiveShowTechDetails',
    ]) {
      assert.ok(text.includes(key), `${l} is missing ${key}`)
    }
  }
})
