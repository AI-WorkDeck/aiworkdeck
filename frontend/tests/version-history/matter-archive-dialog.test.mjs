// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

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
    $t: (k) => k,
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

test('MatterArchiveDialog maps all four verification statuses to distinct tones and copy keys', async () => {
  const { vm } = mountDialog({ initialMode: 'verify' })
  assert.equal(vm.activeTab, 'verify')

  const cases = [
    ['verified', 'archive-result-ok', 'version.archiveStatusVerified'],
    ['unsigned-hashes-ok', 'archive-result-warn', 'version.archiveStatusUnsignedOk'],
    ['tampered', 'archive-result-danger', 'version.archiveStatusTampered'],
    ['unverifiable-legacy', 'archive-result-muted', 'version.archiveStatusUnverifiable'],
  ]
  for (const [status, expectedClass, expectedKey] of cases) {
    vm.verifyReport = { status, issues: [] }
    assert.equal(vm.reportToneClass, expectedClass)
    assert.equal(vm.reportHeadline, expectedKey)
  }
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
    for (const key of ['archiveMenuExport', 'archiveMenuVerify', 'archiveStatusVerified', 'archiveStatusTampered']) {
      assert.ok(text.includes(key), `${l} is missing ${key}`)
    }
  }
})
